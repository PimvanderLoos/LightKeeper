package nl.pim16aap2.lightkeeper.provisioning.session;

import nl.pim16aap2.lightkeeper.provisioning.ProvisioningException;
import nl.pim16aap2.lightkeeper.provisioning.serverprovider.ServerPortReservation;
import nl.pim16aap2.lightkeeper.provisioning.serverprovider.TargetServerPropertiesConfigurer;
import nl.pim16aap2.lightkeeper.provisioning.util.FileUtil;
import nl.pim16aap2.lightkeeper.runtime.RuntimeManifest;
import nl.pim16aap2.lightkeeper.runtime.RuntimeManifestWriter;
import nl.pim16aap2.lightkeeper.runtime.RuntimeProtocol;
import nl.pim16aap2.lightkeeper.runtime.UserOnlyDirectory;
import org.jspecify.annotations.Nullable;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * One privately copied mutable server owned by a JUnit class or standalone framework.
 * Stop its server process before closing the session. Restarting a process against {@link #manifestPath()}
 * preserves the session's world and plugin state; another session always starts from the immutable snapshot.
 */
public final class ServerSession implements AutoCloseable
{
    private static final System.Logger LOG = System.getLogger(ServerSession.class.getName());
    private static final String PORT_LOCK_FILE_NAME = ".ports.lock";
    /** Private root containing this session's server and diagnostic files. */
    private final Path directory;
    /** Manifest used for every process start within this session. */
    private final Path manifestPath;
    /** Unique socket owned by this session; its name is independent of the authentication token. */
    private final Path socketPath;
    /** Active port reservation held until this session closes so concurrent sessions never collide. */
    private final ServerPortReservation portReservation;
    /** Makes cleanup idempotent across normal callbacks and JUnit store shutdown. */
    private final AtomicBoolean closed = new AtomicBoolean();
    /** Failure retention is visible to cleanup on another thread. */
    private volatile boolean preserved;

    private ServerSession(
        Path directory,
        Path manifestPath,
        Path socketPath,
        ServerPortReservation portReservation)
    {
        this.directory = directory;
        this.manifestPath = manifestPath;
        this.socketPath = socketPath;
        this.portReservation = portReservation;
    }

    /**
     * Materializes an independent runtime from a verified immutable snapshot.
     *
     * @param snapshot
     *     Immutable prepared server inputs.
     * @param sessionsDirectory
     *     LK-owned root for mutable sessions; it must be outside the snapshot server tree.
     * @return A session whose JARs and data are ordinary file copies, with a new socket and token.
     */
    public static ServerSession create(PreparedServerSnapshot snapshot, Path sessionsDirectory)
    {
        final Path source = Path.of(snapshot.manifest().serverDirectory()).toAbsolutePath().normalize();
        final Path root = sessionsDirectory.toAbsolutePath().normalize();
        if (root.startsWith(source))
        {
            throw new IllegalArgumentException("Session output may not be inside its snapshot server directory.");
        }
        final String token = UUID.randomUUID().toString().replace("-", "");
        final String id = UUID.randomUUID().toString().replace("-", "");
        final Path directory = root.resolve(id);
        final Path server = directory.resolve("server");
        final Path socketParent = Objects.requireNonNull(
            Path.of(snapshot.manifest().udsSocketPath()).toAbsolutePath().getParent(),
            "Snapshot socket path must have a parent directory."
        );
        final Path socket = socketParent.resolve("lk-" + id + ".sock");
        if (socket.toString().getBytes(StandardCharsets.UTF_8).length > RuntimeProtocol.UNIX_SOCKET_PATH_MAX_BYTES)
        {
            throw new IllegalArgumentException(
                "Session socket path is too long: '%s'. Configure a shorter agentSocketDirectory.".formatted(socket)
            );
        }
        @Nullable ServerPortReservation portReservation = null;
        try
        {
            UserOnlyDirectory.prepare(root);
            UserOnlyDirectory.prepare(directory);
            ServerSnapshots.copyStableServer(source, server, snapshot.serverTreeSha256());
            portReservation = TargetServerPropertiesConfigurer.reservePort(root.resolve(PORT_LOCK_FILE_NAME));
            TargetServerPropertiesConfigurer.rewriteWithRuntimePort(
                LOG,
                server.resolve("server.properties"),
                portReservation.port()
            );
            final RuntimeManifest manifest = snapshot.manifest().relocate(server, socket, token);
            final Path manifestPath = directory.resolve("runtime-manifest.json");
            new RuntimeManifestWriter().write(manifest, manifestPath);
            return new ServerSession(directory, manifestPath, socket, portReservation);
        }
        catch (IOException | RuntimeException exception)
        {
            if (portReservation != null)
            {
                try
                {
                    portReservation.close();
                }
                catch (RuntimeException cleanupFailure)
                {
                    exception.addSuppressed(cleanupFailure);
                }
            }
            ServerSnapshots.cleanupFailedCopy(directory, exception);
            throw new ProvisioningException("Failed to create server session from '" + source + "'.", exception);
        }
    }

    /**
     * Returns this session's private root, including its server and diagnostics.
     *
     * @return Session directory.
     */
    public Path directory()
    {
        return directory;
    }

    /**
     * Returns the stable manifest used throughout this session's process lifecycle.
     *
     * @return Session manifest path.
     */
    public Path manifestPath()
    {
        return manifestPath;
    }

    /** Keeps this session's server and diagnostic files after a failed test or startup. */
    public void preserve()
    {
        preserved = true;
    }

    /** Deletes this owned session after its process stops, unless retained for failure diagnostics. */
    @Override
    public void close()
    {
        if (!closed.compareAndSet(false, true))
        {
            return;
        }
        RuntimeException failure = null;
        try
        {
            Files.deleteIfExists(socketPath);
        }
        catch (IOException exception)
        {
            failure = new ProvisioningException("Failed to remove session socket '" + socketPath + "'.", exception);
        }
        try
        {
            portReservation.close();
        }
        catch (RuntimeException exception)
        {
            failure = appendFailure(failure, exception);
        }
        if (!preserved)
        {
            try
            {
                FileUtil.deleteRecursively(directory, "completed LightKeeper session");
            }
            catch (RuntimeException exception)
            {
                failure = appendFailure(failure, exception);
            }
        }
        if (failure != null)
        {
            throw failure;
        }
    }

    @SuppressWarnings({"PMD.CompareObjectsWithEquals", "ReferenceEquality"})
        // Throwable forbids suppressing the same instance; exception equality may be overridden independently.
    private static RuntimeException appendFailure(@Nullable RuntimeException first, RuntimeException next)
    {
        if (first == null)
        {
            return next;
        }
        if (first != next)
        {
            first.addSuppressed(next);
        }
        return first;
    }
}
