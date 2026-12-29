package nl.pim16aap2.lightkeeper.framework.internal;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.*;

class ServerConcurrencyLimiterTest
{
    private final @Nullable String previousLimit =
        System.getProperty(ServerConcurrencyLimiter.MAX_CONCURRENT_SERVERS_PROPERTY);

    @AfterEach
    void restoreConfiguredLimit()
    {
        if (previousLimit == null)
        {
            System.clearProperty(ServerConcurrencyLimiter.MAX_CONCURRENT_SERVERS_PROPERTY);
        }
        else
        {
            System.setProperty(ServerConcurrencyLimiter.MAX_CONCURRENT_SERVERS_PROPERTY, previousLimit);
        }
    }

    @Test
    void configuredLimit_shouldDefaultToTwoWhenUnsetOrBlank()
    {
        // setup + execute
        System.clearProperty(ServerConcurrencyLimiter.MAX_CONCURRENT_SERVERS_PROPERTY);
        final int whenUnset = ServerConcurrencyLimiter.configuredLimit();
        System.setProperty(ServerConcurrencyLimiter.MAX_CONCURRENT_SERVERS_PROPERTY, "   ");
        final int whenBlank = ServerConcurrencyLimiter.configuredLimit();

        // verify
        assertThat(whenUnset).isEqualTo(ServerConcurrencyLimiter.DEFAULT_MAX_CONCURRENT_SERVERS);
        assertThat(whenBlank).isEqualTo(ServerConcurrencyLimiter.DEFAULT_MAX_CONCURRENT_SERVERS);
    }

    @Test
    void configuredLimit_shouldParsePositiveIntegers()
    {
        // setup
        System.setProperty(ServerConcurrencyLimiter.MAX_CONCURRENT_SERVERS_PROPERTY, " 4 ");

        // execute
        final int limit = ServerConcurrencyLimiter.configuredLimit();

        // verify
        assertThat(limit).isEqualTo(4);
    }

    @Test
    void configuredLimit_shouldRejectZeroNegativeAndNonNumericValues()
    {
        // setup + execute
        System.setProperty(ServerConcurrencyLimiter.MAX_CONCURRENT_SERVERS_PROPERTY, "0");
        final Throwable zeroFailure = catchThrowable(ServerConcurrencyLimiter::configuredLimit);

        System.setProperty(ServerConcurrencyLimiter.MAX_CONCURRENT_SERVERS_PROPERTY, "-3");
        final Throwable negativeFailure = catchThrowable(ServerConcurrencyLimiter::configuredLimit);

        System.setProperty(ServerConcurrencyLimiter.MAX_CONCURRENT_SERVERS_PROPERTY, "two");
        final Throwable nonNumericFailure = catchThrowable(ServerConcurrencyLimiter::configuredLimit);

        // verify
        assertThat(zeroFailure)
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining(ServerConcurrencyLimiter.MAX_CONCURRENT_SERVERS_PROPERTY)
            .hasMessageContaining("0");
        assertThat(negativeFailure)
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("-3");
        assertThat(nonNumericFailure)
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("two");
    }

    @Test
    void constructor_shouldRejectNonPositiveLimit()
    {
        // execute
        final Throwable failure = catchThrowable(() -> new ServerConcurrencyLimiter(0));

        // verify
        assertThat(failure).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void acquire_shouldEnforceConcurrencyCapAndCloseIdempotently()
        throws Exception
    {
        // setup
        final ServerConcurrencyLimiter limiter = new ServerConcurrencyLimiter(2);
        final int tasks = 5;
        final AtomicInteger running = new AtomicInteger();
        final AtomicInteger peakRunning = new AtomicInteger();
        final CountDownLatch firstWaveStarted = new CountDownLatch(2);
        final CountDownLatch releaseFirstWave = new CountDownLatch(1);

        // execute
        try (var executor = Executors.newFixedThreadPool(tasks))
        {
            final List<Future<?>> futures = new ArrayList<>(tasks);
            for (int index = 0; index < tasks; index++)
            {
                futures.add(executor.submit(() ->
                {
                    final ServerConcurrencyLimiter.Permit permit = limiter.acquire();
                    try
                    {
                        final int current = running.incrementAndGet();
                        peakRunning.accumulateAndGet(current, Math::max);
                        firstWaveStarted.countDown();
                        assertThat(releaseFirstWave.await(5, TimeUnit.SECONDS)).isTrue();
                        Thread.sleep(20L);
                    }
                    catch (InterruptedException exception)
                    {
                        Thread.currentThread().interrupt();
                        throw new AssertionError(exception);
                    }
                    finally
                    {
                        running.decrementAndGet();
                        permit.close();
                        permit.close();
                    }
                }));
            }

            assertThat(firstWaveStarted.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(limiter.activeCount()).isEqualTo(2);
            releaseFirstWave.countDown();
            for (final Future<?> future : futures)
            {
                future.get(10, TimeUnit.SECONDS);
            }
        }

        // verify
        assertThat(peakRunning).hasValue(2);
        assertThat(limiter.activeCount()).isZero();
    }

    @Test
    void acquire_shouldRestoreInterruptStatusWhenInterruptedWhileWaiting()
        throws Exception
    {
        // setup
        final ServerConcurrencyLimiter limiter = new ServerConcurrencyLimiter(1);
        final AtomicReference<Throwable> thrown = new AtomicReference<>();
        final AtomicBoolean interruptedAfterThrow = new AtomicBoolean();
        final CountDownLatch waiterStarted = new CountDownLatch(1);

        try (ServerConcurrencyLimiter.Permit ignored = limiter.acquire())
        {
            final Thread waiter = Thread.ofPlatform().unstarted(() ->
            {
                waiterStarted.countDown();
                thrown.set(catchThrowable(limiter::acquire));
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
            assertThat(limiter.activeCount()).isEqualTo(1);
        }
        assertThat(limiter.activeCount()).isZero();
    }

    @Test
    void acquire_shouldFailFastWhenAllSlotsArePinnedByReusableServers()
    {
        // setup
        final ServerConcurrencyLimiter limiter = new ServerConcurrencyLimiter(1);

        // execute
        final Throwable failure;
        try (ServerConcurrencyLimiter.Permit ignored = limiter.acquire(true))
        {
            failure = catchThrowable(() -> limiter.acquire(false));
        }

        // verify
        assertThat(failure)
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining(ServerConcurrencyLimiter.MAX_CONCURRENT_SERVERS_PROPERTY)
            .hasMessageContaining("@ReusableServer");
        try (ServerConcurrencyLimiter.Permit afterRelease = limiter.acquire(false))
        {
            assertThat(afterRelease).isNotNull();
            assertThat(limiter.activeCount()).isEqualTo(1);
        }
        assertThat(limiter.activeCount()).isZero();
    }
}
