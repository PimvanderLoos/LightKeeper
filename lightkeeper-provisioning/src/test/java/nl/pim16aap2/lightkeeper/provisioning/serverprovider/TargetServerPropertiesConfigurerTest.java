package nl.pim16aap2.lightkeeper.provisioning.serverprovider;

import nl.pim16aap2.lightkeeper.provisioning.ProvisioningException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.*;

class TargetServerPropertiesConfigurerTest
{
    @Test
    void reservePort_shouldSkipAlreadyReservedPortWhileHoldingCollidedSocketOpen()
        throws Exception
    {
        // setup
        final List<ServerSocket> openedSockets = new ArrayList<>();
        final AtomicBoolean firstSocketStillOpenOnSecondAttempt = new AtomicBoolean(false);
        final AtomicInteger attempts = new AtomicInteger();

        try (ServerPortReservation first = TargetServerPropertiesConfigurer.reservePort())
        {
            final int reservedPort = first.port();

            // execute
            try (ServerPortReservation second = TargetServerPropertiesConfigurer.reservePort(
                null,
                () ->
                {
                    final int attempt = attempts.getAndIncrement();
                    if (attempt == 0)
                    {
                        final ServerSocket duplicate = new ServerSocket(
                            reservedPort,
                            0,
                            InetAddress.getByAddress(new byte[] {127, 0, 0, 1})
                        );
                        openedSockets.add(duplicate);
                        return duplicate;
                    }
                    firstSocketStillOpenOnSecondAttempt.set(!openedSockets.getFirst().isClosed());
                    final ServerSocket fresh = new ServerSocket(
                        0,
                        0,
                        InetAddress.getByAddress(new byte[] {127, 0, 0, 1})
                    );
                    openedSockets.add(fresh);
                    return fresh;
                },
                ignored -> true
            ))
            {
                // verify
                assertThat(second.port()).isNotEqualTo(reservedPort);
                assertThat(attempts).hasValue(2);
                assertThat(firstSocketStillOpenOnSecondAttempt).isTrue();
                assertThat(openedSockets).allMatch(ServerSocket::isClosed);
            }
        }
    }

    @Test
    void reservePort_shouldAllowReusingPortAfterReservationIsClosed()
        throws Exception
    {
        // setup
        final int releasedPort;
        try (ServerPortReservation first = TargetServerPropertiesConfigurer.reservePort())
        {
            releasedPort = first.port();
        }

        // execute
        try (ServerPortReservation reused = TargetServerPropertiesConfigurer.reservePort(
            null,
            () -> new ServerSocket(releasedPort, 0, InetAddress.getByAddress(new byte[] {127, 0, 0, 1})),
            ignored -> true
        ))
        {
            // verify
            assertThat(reused.port()).isEqualTo(releasedPort);
        }
    }

    @Test
    void reservePort_shouldSkipPortWhoseUdpPortIsInUse()
        throws Exception
    {
        // setup
        final InetAddress loopback = InetAddress.getByAddress(new byte[] {127, 0, 0, 1});
        try (DatagramSocket udpBlocker = new DatagramSocket(0, loopback))
        {
            final int udpBusyPort = udpBlocker.getLocalPort();
            final AtomicInteger attempts = new AtomicInteger();

            // execute
            try (ServerPortReservation reservation = TargetServerPropertiesConfigurer.reservePort(
                null,
                () ->
                {
                    if (attempts.getAndIncrement() == 0)
                    {
                        return new ServerSocket(udpBusyPort, 0, loopback);
                    }
                    return new ServerSocket(0, 0, loopback);
                },
                port ->
                {
                    try (DatagramSocket probe = new DatagramSocket(port, loopback))
                    {
                        return true;
                    }
                    catch (IOException ignored)
                    {
                        return false;
                    }
                }
            ))
            {
                // verify
                assertThat(reservation.port()).isNotEqualTo(udpBusyPort);
                assertThat(attempts).hasValue(2);
            }
        }
    }

    @Test
    void reservePort_shouldAssignDistinctPortsUnderConcurrentContention(@TempDir Path tempDirectory)
        throws Exception
    {
        // setup
        final int workersCount = 16;
        final Path lockFile = tempDirectory.resolve(".ports.lock");
        final CyclicBarrier barrier = new CyclicBarrier(workersCount);
        final List<ServerPortReservation> reservations = new ArrayList<>(workersCount);

        // execute
        try (var executor = Executors.newFixedThreadPool(workersCount))
        {
            final List<Future<ServerPortReservation>> futures = new ArrayList<>(workersCount);
            for (int index = 0; index < workersCount; index++)
            {
                futures.add(executor.submit(() ->
                {
                    barrier.await(5, TimeUnit.SECONDS);
                    return TargetServerPropertiesConfigurer.reservePort(lockFile);
                }));
            }
            for (final Future<ServerPortReservation> future : futures)
            {
                reservations.add(future.get(10, TimeUnit.SECONDS));
            }

            // verify
            final Set<Integer> ports = new HashSet<>();
            for (final ServerPortReservation reservation : reservations)
            {
                ports.add(reservation.port());
            }
            assertThat(ports).hasSize(workersCount);
        }
        finally
        {
            for (final ServerPortReservation reservation : reservations)
            {
                reservation.close();
                reservation.close();
            }
        }
    }

    @Test
    void reservePort_shouldSkipPortLockedByAnotherProcess(@TempDir Path tempDirectory)
        throws Exception
    {
        // setup
        final Path lockFile = tempDirectory.resolve(".ports.lock");
        final InetAddress loopback = InetAddress.getByAddress(new byte[] {127, 0, 0, 1});
        final int lockedPort;
        try (ServerSocket probe = new ServerSocket(0, 0, loopback))
        {
            lockedPort = probe.getLocalPort();
        }
        final Process holder = startCrossProcessLockHolder(lockFile, lockedPort);
        final AtomicInteger attempts = new AtomicInteger();

        try
        {
            // execute
            try (ServerPortReservation reservation = TargetServerPropertiesConfigurer.reservePort(
                lockFile,
                () ->
                {
                    if (attempts.getAndIncrement() == 0)
                    {
                        return new ServerSocket(lockedPort, 0, loopback);
                    }
                    return new ServerSocket(0, 0, loopback);
                },
                ignored -> true
            ))
            {
                // verify
                assertThat(reservation.port()).isNotEqualTo(lockedPort);
                assertThat(attempts).hasValue(2);
            }
        }
        finally
        {
            holder.getOutputStream().close();
            if (!holder.waitFor(5, TimeUnit.SECONDS))
            {
                holder.destroyForcibly();
            }
        }
    }

    @Test
    void reservePort_shouldFailAndCloseSocketsWhenAllAttemptsCollide()
        throws Exception
    {
        // setup
        final List<ServerSocket> openedSockets = new ArrayList<>();
        final InetAddress loopback = InetAddress.getByAddress(new byte[] {127, 0, 0, 1});
        try (ServerPortReservation active = TargetServerPropertiesConfigurer.reservePort())
        {
            final int occupiedPort = active.port();

            // execute
            final Throwable failure = catchThrowable(() -> TargetServerPropertiesConfigurer.reservePort(
                null,
                () ->
                {
                    final ServerSocket stub = new FixedPortServerSocket(occupiedPort, loopback);
                    openedSockets.add(stub);
                    return stub;
                },
                ignored -> true
            ));

            // verify
            assertThat(failure)
                .isInstanceOf(ProvisioningException.class)
                .hasMessageContaining("Failed to reserve an available local TCP/UDP port");
            assertThat(openedSockets).isNotEmpty().allMatch(ServerSocket::isClosed);
        }
    }

    @Test
    void serverPortReservation_shouldRejectOutOfRangePortAndCloseIdempotently()
    {
        // setup
        final AtomicInteger releaseCalls = new AtomicInteger();
        final ServerPortReservation reservation = new ServerPortReservation(25_565, releaseCalls::incrementAndGet);

        // execute
        final Throwable zeroPortFailure = catchThrowable(() -> new ServerPortReservation(0, () ->
        {
        }));
        final Throwable tooLargePortFailure = catchThrowable(() -> new ServerPortReservation(65_536, () ->
        {
        }));
        reservation.close();
        reservation.close();

        // verify
        assertThat(zeroPortFailure).isInstanceOf(IllegalArgumentException.class);
        assertThat(tooLargePortFailure).isInstanceOf(IllegalArgumentException.class);
        assertThat(reservation.port()).isEqualTo(25_565);
        assertThat(releaseCalls).hasValue(1);
    }

    private static Process startCrossProcessLockHolder(Path lockFile, int port)
        throws Exception
    {
        final String javaBinary = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        final String classpath = System.getProperty("java.class.path");
        final Process process = new ProcessBuilder(
            javaBinary,
            "-cp",
            classpath,
            CrossProcessLockHolder.class.getName(),
            lockFile.toString(),
            Integer.toString(port)
        ).redirectErrorStream(true).start();

        final BufferedReader reader = new BufferedReader(
            new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8)
        );
        final String readyLine = reader.readLine();
        if (!"LOCKED".equals(readyLine))
        {
            process.destroyForcibly();
            throw new IllegalStateException("Cross-process lock holder failed to acquire lock: " + readyLine);
        }
        return process;
    }

    private static final class FixedPortServerSocket extends ServerSocket
    {
        private final int reportedPort;

        private FixedPortServerSocket(int reportedPort, InetAddress loopback)
            throws IOException
        {
            super(0, 0, loopback);
            this.reportedPort = reportedPort;
        }

        @Override
        public int getLocalPort()
        {
            return reportedPort;
        }
    }

    /** Child-process entry point used to hold a real POSIX byte-range lock in another JVM. */
    static final class CrossProcessLockHolder
    {
        private CrossProcessLockHolder()
        {
        }

        public static void main(String[] args)
            throws Exception
        {
            final Path lockFile = Path.of(args[0]);
            final long port = Long.parseLong(args[1]);
            try (FileChannel channel = FileChannel.open(lockFile, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
                 FileLock ignored = channel.lock(port, 1L, false))
            {
                System.out.println("LOCKED");
                System.out.flush();
                final CountDownLatch keepAlive = new CountDownLatch(1);
                while (System.in.read() != -1)
                {
                    keepAlive.await(10, TimeUnit.MILLISECONDS);
                }
            }
        }
    }
}
