package nl.pim16aap2.lightkeeper.provisioning.serverprovider;

import nl.pim16aap2.lightkeeper.provisioning.ProvisioningException;
import nl.pim16aap2.lightkeeper.runtime.RuntimeProtocol;
import org.jspecify.annotations.Nullable;

import java.io.IOException;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.IntPredicate;

/**
 * Rewrites target-server {@code server.properties} with runtime-specific networking values and coordinates port
 * reservations across concurrent server sessions.
 */
public final class TargetServerPropertiesConfigurer
{
    /** Whitelist setting for generated offline test servers. */
    static final String DEFAULT_WHITELIST = "false";

    private static final int MAX_PORT_RESERVATION_ATTEMPTS = 64;

    /** Ports currently claimed by active {@link ServerPortReservation} instances in this JVM. */
    private static final Set<Integer> ACTIVE_PORTS = ConcurrentHashMap.newKeySet();

    /**
     * Reference-counted lock channels keyed by canonical lock-file path.
     *
     * <p>A channel stays open while any byte-range lease on its file is active so closing an unrelated descriptor
     * cannot drop POSIX {@code fcntl} locks held by sibling reservations in the same JVM.
     */
    private static final Map<Path, SharedLockChannel> SHARED_LOCK_CHANNELS = new HashMap<>();

    private TargetServerPropertiesConfigurer()
    {
    }

    /**
     * Reserves a currently available local TCP/UDP port and immediately releases the reservation handle.
     *
     * <p>Callers that keep a server running should use {@link #reservePort()} or {@link #reservePort(Path)} so the
     * port stays claimed until the owning session closes.
     *
     * @return A currently available local TCP/UDP port.
     *
     * @throws ProvisioningException
     *     If no local port could be reserved.
     */
    public static int reserveAvailableTcpPort()
        throws ProvisioningException
    {
        try (ServerPortReservation reservation = reservePort())
        {
            return reservation.port();
        }
    }

    /**
     * Reserves an available local loopback TCP/UDP port until the returned handle is closed.
     *
     * @return An active port reservation that must be closed when the owning session finishes.
     *
     * @throws ProvisioningException
     *     If no available local port could be reserved.
     */
    public static ServerPortReservation reservePort()
        throws ProvisioningException
    {
        return reservePort(null);
    }

    /**
     * Reserves an available local loopback TCP/UDP port until the returned handle is closed, optionally coordinating
     * across JVMs via non-blocking byte-range locks on {@code lockFile}.
     *
     * @param lockFile
     *     Optional lock file path used for cross-process byte-range locking (one byte per port number), or
     *     {@code null} for in-JVM coordination only.
     * @return An active port reservation that must be closed when the owning session finishes.
     *
     * @throws ProvisioningException
     *     If no available local port could be reserved or the lock file cannot be accessed.
     */
    public static ServerPortReservation reservePort(@Nullable Path lockFile)
        throws ProvisioningException
    {
        return reservePort(
            lockFile,
            TargetServerPropertiesConfigurer::openLoopbackTcpSocket,
            TargetServerPropertiesConfigurer::isLoopbackUdpPortAvailable
        );
    }

    static ServerPortReservation reservePort(
        @Nullable Path lockFile,
        IServerSocketFactory socketFactory,
        IntPredicate udpPortAvailable)
        throws ProvisioningException
    {
        final List<ServerSocket> heldSockets = new ArrayList<>();
        try
        {
            for (int attempt = 0; attempt < MAX_PORT_RESERVATION_ATTEMPTS; attempt++)
            {
                final ServerSocket tcpSocket = openTcpSocket(socketFactory);
                heldSockets.add(tcpSocket);
                final int candidatePort = tcpSocket.getLocalPort();
                if (!ACTIVE_PORTS.add(candidatePort))
                {
                    // Keep tcpSocket open until the loop finishes so the OS cannot hand back the same port.
                    continue;
                }
                boolean claimed = false;
                try
                {
                    if (!udpPortAvailable.test(candidatePort))
                    {
                        continue;
                    }
                    final @Nullable CrossProcessPortLease crossProcessLease =
                        lockFile == null ? null : tryAcquireCrossProcessLease(lockFile, candidatePort);
                    if (lockFile != null && crossProcessLease == null)
                    {
                        continue;
                    }
                    claimed = true;
                    return new ServerPortReservation(
                        candidatePort,
                        () -> releaseReservation(candidatePort, crossProcessLease)
                    );
                }
                finally
                {
                    if (!claimed)
                    {
                        ACTIVE_PORTS.remove(candidatePort);
                    }
                }
            }
            throw new ProvisioningException(
                "Failed to reserve an available local TCP/UDP port after %d attempts."
                    .formatted(MAX_PORT_RESERVATION_ATTEMPTS)
            );
        }
        finally
        {
            closeAllQuietly(heldSockets);
        }
    }

    private static ServerSocket openTcpSocket(IServerSocketFactory socketFactory)
        throws ProvisioningException
    {
        try
        {
            return socketFactory.open();
        }
        catch (IOException exception)
        {
            throw new ProvisioningException("Failed to reserve an available TCP port for server startup.", exception);
        }
    }

    private static ServerSocket openLoopbackTcpSocket()
        throws IOException
    {
        return new ServerSocket(0, 0, ipv4Loopback());
    }

    private static boolean isLoopbackUdpPortAvailable(int port)
    {
        try (DatagramSocket ignored = new DatagramSocket(port, ipv4Loopback()))
        {
            return true;
        }
        catch (IOException ignored)
        {
            // UDP query port is currently bound; caller will probe another ephemeral port.
            return false;
        }
    }

    private static InetAddress ipv4Loopback()
        throws IOException
    {
        return InetAddress.getByAddress(new byte[] {127, 0, 0, 1});
    }

    private static void closeAllQuietly(List<ServerSocket> sockets)
    {
        for (final ServerSocket socket : sockets)
        {
            try
            {
                socket.close();
            }
            catch (IOException ignored)
            {
                // Best-effort cleanup of probe sockets; Minecraft must be able to bind the chosen port.
            }
        }
    }

    private static @Nullable CrossProcessPortLease tryAcquireCrossProcessLease(Path lockFile, int port)
        throws ProvisioningException
    {
        final Path canonical = canonicalizeLockFile(lockFile);
        synchronized (SHARED_LOCK_CHANNELS)
        {
            final SharedLockChannel entry = openOrGetLockChannel(canonical);
            try
            {
                final @Nullable FileLock lock = tryLockRange(entry.channel, port);
                if (lock == null)
                {
                    closeChannelIfUnused(entry);
                    return null;
                }
                entry.activeLeases++;
                return new CrossProcessPortLease(entry, lock);
            }
            catch (IOException exception)
            {
                closeChannelIfUnused(entry);
                throw new ProvisioningException(
                    "Failed to lock port %d in '%s'.".formatted(port, canonical),
                    exception
                );
            }
        }
    }

    private static void releaseReservation(int port, @Nullable CrossProcessPortLease crossProcessLease)
    {
        try
        {
            if (crossProcessLease != null)
            {
                releaseCrossProcessLease(crossProcessLease);
            }
        }
        finally
        {
            ACTIVE_PORTS.remove(port);
        }
    }

    private static void releaseCrossProcessLease(CrossProcessPortLease lease)
    {
        synchronized (SHARED_LOCK_CHANNELS)
        {
            IOException releaseFailure = null;
            try
            {
                if (lease.lock.isValid())
                {
                    lease.lock.release();
                }
            }
            catch (IOException exception)
            {
                releaseFailure = exception;
            }
            lease.entry.activeLeases--;
            final IOException closeFailure = closeChannelIfUnused(lease.entry);
            if (releaseFailure != null)
            {
                if (closeFailure != null)
                {
                    releaseFailure.addSuppressed(closeFailure);
                }
                throw new ProvisioningException(
                    "Failed to release cross-process port lock in '%s'.".formatted(lease.entry.path),
                    releaseFailure
                );
            }
            if (closeFailure != null)
            {
                throw new ProvisioningException(
                    "Failed to close port lock channel '%s'.".formatted(lease.entry.path),
                    closeFailure
                );
            }
        }
    }

    private static Path canonicalizeLockFile(Path lockFile)
        throws ProvisioningException
    {
        try
        {
            final Path absolute = lockFile.toAbsolutePath().normalize();
            final Path parent = Objects.requireNonNull(absolute.getParent(), "lockFile must have a parent.");
            Files.createDirectories(parent);
            return parent.toRealPath().resolve(absolute.getFileName());
        }
        catch (IOException exception)
        {
            throw new ProvisioningException(
                "Failed to prepare port lock file '%s'.".formatted(lockFile),
                exception
            );
        }
    }

    private static SharedLockChannel openOrGetLockChannel(Path canonical)
        throws ProvisioningException
    {
        final SharedLockChannel existing = SHARED_LOCK_CHANNELS.get(canonical);
        if (existing != null && existing.channel.isOpen())
        {
            return existing;
        }
        try
        {
            final FileChannel channel = FileChannel.open(
                canonical,
                StandardOpenOption.CREATE,
                StandardOpenOption.WRITE,
                LinkOption.NOFOLLOW_LINKS
            );
            final SharedLockChannel created = new SharedLockChannel(canonical, channel);
            SHARED_LOCK_CHANNELS.put(canonical, created);
            return created;
        }
        catch (IOException exception)
        {
            throw new ProvisioningException(
                "Failed to open port lock file '%s'.".formatted(canonical),
                exception
            );
        }
    }

    private static @Nullable IOException closeChannelIfUnused(SharedLockChannel entry)
    {
        if (entry.activeLeases > 0)
        {
            return null;
        }
        SHARED_LOCK_CHANNELS.remove(entry.path, entry);
        try
        {
            entry.channel.close();
            return null;
        }
        catch (IOException exception)
        {
            return exception;
        }
    }

    private static @Nullable FileLock tryLockRange(FileChannel channel, int port)
        throws IOException
    {
        try
        {
            return channel.tryLock(port, 1L, false);
        }
        catch (OverlappingFileLockException ignored)
        {
            // Another lease in this JVM already holds this byte offset.
            return null;
        }
    }

    @FunctionalInterface
    interface IServerSocketFactory
    {
        ServerSocket open()
            throws IOException;
    }

    private static final class SharedLockChannel
    {
        private final Path path;
        private final FileChannel channel;
        private int activeLeases;

        private SharedLockChannel(Path path, FileChannel channel)
        {
            this.path = path;
            this.channel = channel;
        }
    }

    private record CrossProcessPortLease(SharedLockChannel entry, FileLock lock)
    {
    }

    /**
     * Updates only the runtime ports, preserving configuration from the prepared snapshot.
     *
     * @param log
     *     Logger for lifecycle messages.
     * @param targetServerPropertiesFile
     *     Path to target {@code server.properties}.
     * @param port
     *     Runtime port to apply.
     * @throws ProvisioningException
     *     If reading or writing properties fails.
     */
    public static void rewriteWithRuntimePort(System.Logger log, Path targetServerPropertiesFile, int port)
        throws ProvisioningException
    {
        rewriteProperties(log, targetServerPropertiesFile, port, Map.of(
            "server-port", Integer.toString(port),
            "query.port", Integer.toString(port)
        ));
    }

    /** Updates a generated target before user configuration overlays are installed. */
    static void applyPreparationDefaults(System.Logger log, Path targetServerPropertiesFile, int port)
        throws ProvisioningException
    {
        rewriteProperties(log, targetServerPropertiesFile, port, Map.of(
            "server-port", Integer.toString(port),
            "query.port", Integer.toString(port),
            "server-ip", RuntimeProtocol.LOOPBACK_HOST,
            "white-list", DEFAULT_WHITELIST
        ));
    }

    private static void rewriteProperties(
        System.Logger log,
        Path targetServerPropertiesFile,
        int port,
        Map<String, String> settings)
        throws ProvisioningException
    {
        final List<String> lines;
        try
        {
            lines = Files.readAllLines(targetServerPropertiesFile, StandardCharsets.UTF_8);
        }
        catch (IOException exception)
        {
            throw new ProvisioningException(
                "Failed to read target server properties '%s'."
                    .formatted(targetServerPropertiesFile),
                exception
            );
        }

        final List<String> updatedLines = new ArrayList<>(lines.size() + settings.size());
        for (final String line : lines)
        {
            final int separator = line.indexOf('=');
            if (separator < 0 || !settings.containsKey(line.substring(0, separator).trim()))
            {
                updatedLines.add(line);
            }
        }
        settings.entrySet().stream()
            .sorted(Map.Entry.comparingByKey())
            .forEach(entry -> updatedLines.add(entry.getKey() + "=" + entry.getValue()));

        try
        {
            Files.write(targetServerPropertiesFile, updatedLines, StandardCharsets.UTF_8);
        }
        catch (IOException exception)
        {
            throw new ProvisioningException(
                "Failed to write updated target server properties '%s'."
                    .formatted(targetServerPropertiesFile),
                exception
            );
        }

        log.log(
            System.Logger.Level.INFO,
            "Assigned target server port %d in '%s'.".formatted(port, targetServerPropertiesFile)
        );
    }
}
