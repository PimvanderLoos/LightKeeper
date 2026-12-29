package example;

import nl.pim16aap2.lightkeeper.framework.ILightkeeperFramework;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/**
 * Optional concurrency probe enabled only when {@code -Dconsumer.expectParallelServers=true} is set.
 *
 * <p>Proves that a parallel JUnit launch keeps multiple distinct servers alive simultaneously on distinct directories
 * and ports while honoring {@code lightkeeper.maxConcurrentServers}.
 */
final class ParallelOverlapProbe
{
    static final String ENABLED_PROPERTY = "consumer.expectParallelServers";
    static final String EXPECTED_DIRECTORIES_PROPERTY = "consumer.expectedParallelDirectories";

    private static final long OVERLAP_TIMEOUT_SECONDS = 90L;
    private static final Object LOCK = new Object();
    private static final Map<Path, Integer> ACTIVE_PORTS_BY_DIR = new HashMap<>();
    private static final Set<Path> OBSERVED_DIRECTORIES = new HashSet<>();
    private static int peakActive;
    private static boolean sawTwoDistinctConcurrentServers;

    private ParallelOverlapProbe()
    {
    }

    static Scope enter(ILightkeeperFramework framework)
    {
        if (!Boolean.getBoolean(ENABLED_PROPERTY))
        {
            return () -> {};
        }

        final Path serverDirectory = resolveServerDirectory(framework);
        final int serverPort = readServerPort(serverDirectory);
        synchronized (LOCK)
        {
            if (ACTIVE_PORTS_BY_DIR.containsKey(serverDirectory))
            {
                throw new AssertionError("Server directory already active concurrently: " + serverDirectory);
            }
            if (ACTIVE_PORTS_BY_DIR.containsValue(serverPort))
            {
                throw new AssertionError(
                    "Duplicate active server port " + serverPort + " across " + ACTIVE_PORTS_BY_DIR
                );
            }
            ACTIVE_PORTS_BY_DIR.put(serverDirectory, serverPort);
            OBSERVED_DIRECTORIES.add(serverDirectory);
            final int activeNow = ACTIVE_PORTS_BY_DIR.size();
            peakActive = Math.max(peakActive, activeNow);
            if (activeNow >= 2)
            {
                sawTwoDistinctConcurrentServers = true;
                LOCK.notifyAll();
            }

            final long deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(OVERLAP_TIMEOUT_SECONDS);
            while (!sawTwoDistinctConcurrentServers)
            {
                final long remainingNanos = deadlineNanos - System.nanoTime();
                if (remainingNanos <= 0L)
                {
                    break;
                }
                try
                {
                    LOCK.wait(
                        TimeUnit.NANOSECONDS.toMillis(remainingNanos),
                        (int) (remainingNanos % 1_000_000L)
                    );
                }
                catch (InterruptedException exception)
                {
                    Thread.currentThread().interrupt();
                    ACTIVE_PORTS_BY_DIR.remove(serverDirectory);
                    throw new AssertionError("Interrupted while waiting for a sibling parallel server.", exception);
                }
            }
            if (!sawTwoDistinctConcurrentServers)
            {
                ACTIVE_PORTS_BY_DIR.remove(serverDirectory);
                throw new AssertionError("At least two parallel consumer servers should be alive simultaneously.");
            }
        }

        return () ->
        {
            synchronized (LOCK)
            {
                ACTIVE_PORTS_BY_DIR.remove(serverDirectory);
            }
        };
    }

    static void verifyAfterLaunch()
    {
        if (!Boolean.getBoolean(ENABLED_PROPERTY))
        {
            return;
        }
        final int expectedPeak = Integer.getInteger("lightkeeper.maxConcurrentServers", 2);
        final int expectedDirectories = Integer.getInteger(EXPECTED_DIRECTORIES_PROPERTY, 4);
        synchronized (LOCK)
        {
            if (!ACTIVE_PORTS_BY_DIR.isEmpty())
            {
                throw new AssertionError("Parallel probe entries still active after launch: " + ACTIVE_PORTS_BY_DIR);
            }
            if (peakActive != expectedPeak)
            {
                throw new AssertionError(
                    "Expected peak concurrent servers to be " + expectedPeak + " but was " + peakActive
                );
            }
            if (OBSERVED_DIRECTORIES.size() != expectedDirectories)
            {
                throw new AssertionError(
                    "Expected " + expectedDirectories + " distinct server directories but observed "
                        + OBSERVED_DIRECTORIES.size() + ": " + OBSERVED_DIRECTORIES
                );
            }
            System.out.println(
                "SESSION_PROOF parallel-peak-servers=" + peakActive
                    + " distinct-directories=" + OBSERVED_DIRECTORIES.size()
                    + " distinct-concurrent-ports=true"
            );
        }
    }

    private static Path resolveServerDirectory(ILightkeeperFramework framework)
    {
        try
        {
            return framework.server().directory().toRealPath();
        }
        catch (IOException exception)
        {
            throw new UncheckedIOException("Failed to resolve server directory.", exception);
        }
    }

    private static int readServerPort(Path serverDirectory)
    {
        final Properties properties = new Properties();
        try (var reader = Files.newBufferedReader(serverDirectory.resolve("server.properties")))
        {
            properties.load(reader);
        }
        catch (IOException exception)
        {
            throw new UncheckedIOException("Failed to read server.properties in " + serverDirectory, exception);
        }
        final String rawPort = Objects.requireNonNull(
            properties.getProperty("server-port"),
            "Missing server-port in " + serverDirectory
        ).trim();
        return Integer.parseInt(rawPort);
    }

    @FunctionalInterface
    interface Scope extends AutoCloseable
    {
        @Override
        void close();
    }
}
