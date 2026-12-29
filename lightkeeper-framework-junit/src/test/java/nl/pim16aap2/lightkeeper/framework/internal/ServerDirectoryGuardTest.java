package nl.pim16aap2.lightkeeper.framework.internal;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Objects;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.*;

class ServerDirectoryGuardTest
{
    @Test
    void acquire_shouldSerializeConcurrentCallersForSameDirectory(@TempDir Path root)
        throws Exception
    {
        // setup
        final ServerDirectoryGuard guard = new ServerDirectoryGuard();
        final Path directory = Files.createDirectories(root.resolve("server"));
        final Path alias = directory.resolve(".").resolve("..").resolve("server");
        final AtomicInteger concurrentHolders = new AtomicInteger();
        final AtomicInteger peakConcurrent = new AtomicInteger();
        final CountDownLatch firstAcquired = new CountDownLatch(1);
        final CountDownLatch releaseFirst = new CountDownLatch(1);

        // execute
        try (var executor = Executors.newFixedThreadPool(2))
        {
            final Future<?> first = executor.submit(() ->
            {
                try (ServerDirectoryGuard.Lease ignored = guard.acquire(directory))
                {
                    peakConcurrent.accumulateAndGet(concurrentHolders.incrementAndGet(), Math::max);
                    firstAcquired.countDown();
                    assertThat(releaseFirst.await(5, TimeUnit.SECONDS)).isTrue();
                    concurrentHolders.decrementAndGet();
                }
                catch (InterruptedException exception)
                {
                    Thread.currentThread().interrupt();
                    throw new AssertionError(exception);
                }
            });
            assertThat(firstAcquired.await(5, TimeUnit.SECONDS)).isTrue();

            final Future<?> second = executor.submit(() ->
            {
                try (ServerDirectoryGuard.Lease ignored = guard.acquire(alias))
                {
                    peakConcurrent.accumulateAndGet(concurrentHolders.incrementAndGet(), Math::max);
                    concurrentHolders.decrementAndGet();
                }
            });

            Thread.sleep(50L);
            assertThat(second.isDone()).isFalse();
            releaseFirst.countDown();
            first.get(5, TimeUnit.SECONDS);
            second.get(5, TimeUnit.SECONDS);
        }

        // verify
        assertThat(peakConcurrent).hasValue(1);
        assertThat(guard.trackedDirectoryCount()).isZero();
    }

    @Test
    void acquire_shouldAllowConcurrentCallersForDistinctDirectories(@TempDir Path root)
        throws Exception
    {
        // setup
        final ServerDirectoryGuard guard = new ServerDirectoryGuard();
        final Path firstDirectory = Files.createDirectories(root.resolve("server-a"));
        final Path secondDirectory = Files.createDirectories(root.resolve("server-b"));
        final CyclicBarrier bothActive = new CyclicBarrier(2);

        // execute
        try (var executor = Executors.newFixedThreadPool(2))
        {
            final Future<?> first = executor.submit(() ->
            {
                try (ServerDirectoryGuard.Lease ignored = guard.acquire(firstDirectory))
                {
                    bothActive.await(5, TimeUnit.SECONDS);
                    return true;
                }
            });
            final Future<?> second = executor.submit(() ->
            {
                try (ServerDirectoryGuard.Lease ignored = guard.acquire(secondDirectory))
                {
                    bothActive.await(5, TimeUnit.SECONDS);
                    return true;
                }
            });

            // verify
            assertThat(first.get(5, TimeUnit.SECONDS)).isEqualTo(true);
            assertThat(second.get(5, TimeUnit.SECONDS)).isEqualTo(true);
        }
        assertThat(guard.trackedDirectoryCount()).isZero();
    }

    @Test
    void acquire_shouldAllowCrossThreadRelease(@TempDir Path root)
        throws Exception
    {
        // setup
        final ServerDirectoryGuard guard = new ServerDirectoryGuard();
        final Path directory = Files.createDirectories(root.resolve("server"));
        final AtomicReference<ServerDirectoryGuard.Lease> leased = new AtomicReference<>();

        // execute
        try (var executor = Executors.newFixedThreadPool(2))
        {
            executor.submit(() -> leased.set(guard.acquire(directory))).get(5, TimeUnit.SECONDS);
            executor.submit(() ->
            {
                final ServerDirectoryGuard.Lease lease = Objects.requireNonNull(leased.get());
                lease.close();
                lease.close();
            }).get(5, TimeUnit.SECONDS);
        }

        // verify
        try (ServerDirectoryGuard.Lease reacquired = guard.acquire(directory))
        {
            assertThat(reacquired).isNotNull();
        }
        assertThat(guard.trackedDirectoryCount()).isZero();
    }

    @Test
    void acquire_shouldFailFastOnSameThreadReentry(@TempDir Path root)
        throws Exception
    {
        // setup
        final ServerDirectoryGuard guard = new ServerDirectoryGuard();
        final Path directory = Files.createDirectories(root.resolve("server"));

        // execute
        final Throwable failure;
        try (ServerDirectoryGuard.Lease ignored = guard.acquire(directory))
        {
            failure = catchThrowable(() -> guard.acquire(directory));
        }

        // verify
        assertThat(failure)
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("already in use on this thread");
        assertThat(guard.trackedDirectoryCount()).isZero();
    }

    @Test
    void acquire_shouldRestoreInterruptStatusAndCleanUpEntry(@TempDir Path root)
        throws Exception
    {
        // setup
        final ServerDirectoryGuard guard = new ServerDirectoryGuard();
        final Path directory = Files.createDirectories(root.resolve("server"));
        final AtomicReference<Throwable> thrown = new AtomicReference<>();
        final AtomicBoolean interruptedAfterThrow = new AtomicBoolean();
        final CountDownLatch waiterStarted = new CountDownLatch(1);

        try (ServerDirectoryGuard.Lease ignored = guard.acquire(directory))
        {
            final Thread waiter = Thread.ofPlatform().unstarted(() ->
            {
                waiterStarted.countDown();
                thrown.set(catchThrowable(() -> guard.acquire(directory)));
                interruptedAfterThrow.set(Thread.currentThread().isInterrupted());
            });

            // execute
            waiter.start();
            assertThat(waiterStarted.await(5, TimeUnit.SECONDS)).isTrue();
            Thread.sleep(50L);
            waiter.interrupt();
            waiter.join(5_000L);

            // verify
            assertThat(waiter.isAlive()).isFalse();
            assertThat(thrown.get())
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Interrupted");
            assertThat(interruptedAfterThrow).isTrue();
        }
        assertThat(guard.trackedDirectoryCount()).isZero();
    }
}
