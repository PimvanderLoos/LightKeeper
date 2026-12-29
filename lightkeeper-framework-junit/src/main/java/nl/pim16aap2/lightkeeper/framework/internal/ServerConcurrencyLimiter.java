package nl.pim16aap2.lightkeeper.framework.internal;

import org.jspecify.annotations.Nullable;

import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Limits the number of concurrently running Minecraft servers within one JVM launch.
 *
 * <p>Controlled by the {@value #MAX_CONCURRENT_SERVERS_PROPERTY} system property (default
 * {@value #DEFAULT_MAX_CONCURRENT_SERVERS}). Callers that also coordinate exclusive access to a shared server
 * directory ({@link ServerDirectoryGuard}) or launch-scoped reusable server ({@link ReusableServerSession}) must
 * acquire that exclusivity lock <em>before</em> acquiring a permit here, and release the permit <em>before</em>
 * releasing the exclusivity lock so queued shared-server callers never consume concurrency slots needed by isolated
 * test classes.
 */
public final class ServerConcurrencyLimiter
{
    /** System property configuring the maximum number of concurrently running servers per JVM. */
    public static final String MAX_CONCURRENT_SERVERS_PROPERTY = "lightkeeper.maxConcurrentServers";

    /** Conservative default cap (~5 GB total RSS with the default 2 GB server heap). */
    public static final int DEFAULT_MAX_CONCURRENT_SERVERS = 2;

    private static final System.Logger LOG = System.getLogger(ServerConcurrencyLimiter.class.getName());
    private static final Object GLOBAL_LOCK = new Object();
    private static @Nullable ServerConcurrencyLimiter globalLimiter;

    private final int maxConcurrentServers;
    private final Semaphore semaphore;
    private final AtomicInteger activePermits = new AtomicInteger();
    private final AtomicInteger activeReusablePermits = new AtomicInteger();

    ServerConcurrencyLimiter(int maxConcurrentServers)
    {
        if (maxConcurrentServers < 1)
        {
            throw new IllegalArgumentException(
                "maxConcurrentServers must be at least 1, got " + maxConcurrentServers + "."
            );
        }
        this.maxConcurrentServers = maxConcurrentServers;
        this.semaphore = new Semaphore(maxConcurrentServers, true);
    }

    /**
     * Reads and validates the configured concurrency limit from {@value #MAX_CONCURRENT_SERVERS_PROPERTY}.
     *
     * @return Positive concurrency cap ({@code >= 1}), defaulting to {@value #DEFAULT_MAX_CONCURRENT_SERVERS}.
     *
     * @throws IllegalStateException
     *     If the configured system property is not a positive integer.
     */
    public static int configuredLimit()
    {
        final @Nullable String raw = System.getProperty(MAX_CONCURRENT_SERVERS_PROPERTY);
        if (raw == null || raw.isBlank())
        {
            return DEFAULT_MAX_CONCURRENT_SERVERS;
        }
        final String trimmed = raw.trim();
        final int parsed;
        try
        {
            parsed = Integer.parseInt(trimmed);
        }
        catch (NumberFormatException exception)
        {
            throw new IllegalStateException(
                "Invalid value '%s' for system property '%s'; expected a positive integer (>= 1)."
                    .formatted(trimmed, MAX_CONCURRENT_SERVERS_PROPERTY),
                exception
            );
        }
        if (parsed < 1)
        {
            throw new IllegalStateException(
                "Invalid value '%s' for system property '%s'; expected a positive integer (>= 1)."
                    .formatted(trimmed, MAX_CONCURRENT_SERVERS_PROPERTY)
            );
        }
        return parsed;
    }

    /**
     * Acquires a standard (non-reusable) permit from the JVM-wide concurrency limiter, blocking fairly when the cap is
     * reached.
     *
     * @return Owned permit that must be closed after the server process stops or startup fails.
     *
     * @throws IllegalStateException
     *     If the configured limit is invalid, all slots are pinned by launch-scoped reusable servers, or the calling
     *     thread is interrupted while waiting.
     */
    public static Permit acquireGlobal()
    {
        return acquireGlobal(false);
    }

    /**
     * Acquires a permit from the JVM-wide concurrency limiter, blocking fairly when the cap is reached.
     *
     * @param reusable
     *     Whether the acquired slot is held by a launch-scoped {@code @ReusableServer} instance that remains running
     *     until the JUnit launch closes.
     * @return Owned permit that must be closed after the server process stops or startup fails.
     *
     * @throws IllegalStateException
     *     If the configured limit is invalid, all slots are pinned by launch-scoped reusable servers, or the calling
     *     thread is interrupted while waiting.
     */
    public static Permit acquireGlobal(boolean reusable)
    {
        final int configured = configuredLimit();
        final ServerConcurrencyLimiter limiter;
        synchronized (GLOBAL_LOCK)
        {
            if (globalLimiter == null ||
                (globalLimiter.activeCount() == 0 && globalLimiter.maxConcurrentServers() != configured))
            {
                globalLimiter = new ServerConcurrencyLimiter(configured);
            }
            limiter = globalLimiter;
        }
        return limiter.acquire(reusable);
    }

    /**
     * Returns an unbounded no-op permit for unit-test harnesses that do not launch real server processes.
     *
     * @return No-op permit whose {@link Permit#close()} does nothing.
     */
    public static Permit noOpPermit()
    {
        return new Permit(null, false);
    }

    /**
     * Returns the configured maximum number of concurrent servers for this limiter.
     *
     * @return Positive concurrency cap.
     */
    public int maxConcurrentServers()
    {
        return maxConcurrentServers;
    }

    /**
     * Returns the number of currently leased server slots.
     *
     * @return Active permit count.
     */
    public int activeCount()
    {
        return activePermits.get();
    }

    /**
     * Acquires one non-reusable server slot, logging progress once when waiting behind active servers.
     *
     * @return Owned permit released on {@link Permit#close()}.
     *
     * @throws IllegalStateException
     *     If all slots are pinned by launch-scoped reusable servers or the calling thread is interrupted while waiting.
     */
    public Permit acquire()
    {
        return acquire(false);
    }

    /**
     * Acquires one server slot, logging progress once when waiting behind active servers.
     *
     * <p>When every slot in this limiter is already held by launch-scoped {@code @ReusableServer} instances (which stay
     * running until the JUnit launch closes), fails fast with an actionable error instead of deadlocking.
     *
     * @param reusable
     *     Whether the acquired slot belongs to a launch-scoped {@code @ReusableServer}.
     * @return Owned permit released on {@link Permit#close()}.
     *
     * @throws IllegalStateException
     *     If all slots are pinned by launch-scoped reusable servers or the calling thread is interrupted while waiting.
     */
    public Permit acquire(boolean reusable)
    {
        if (!semaphore.tryAcquire())
        {
            if (activeReusablePermits.get() >= maxConcurrentServers)
            {
                throw new IllegalStateException(
                    ("All %d LightKeeper server slot(s) (%s=%d) are held by launch-scoped @ReusableServer instance(s). "
                        + "Increase -D%s to at least %d to run isolated classes or @FreshServer methods alongside "
                        + "@ReusableServer.").formatted(
                            maxConcurrentServers,
                            MAX_CONCURRENT_SERVERS_PROPERTY,
                            maxConcurrentServers,
                            MAX_CONCURRENT_SERVERS_PROPERTY,
                            maxConcurrentServers + 1
                        )
                );
            }
            LOG.log(
                System.Logger.Level.INFO,
                "LK_PROGRESS: Waiting for an available server slot (maxConcurrentServers={0}).",
                maxConcurrentServers
            );
            try
            {
                semaphore.acquire();
            }
            catch (InterruptedException exception)
            {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(
                    "Interrupted while waiting for an available LightKeeper server slot.",
                    exception
                );
            }
        }
        activePermits.incrementAndGet();
        if (reusable)
        {
            activeReusablePermits.incrementAndGet();
        }
        return new Permit(this, reusable);
    }

    private void release(boolean reusable)
    {
        if (reusable)
        {
            activeReusablePermits.decrementAndGet();
        }
        activePermits.decrementAndGet();
        semaphore.release();
    }

    /**
     * Owned concurrency slot released idempotently when a framework shuts down or fails to start.
     */
    public static final class Permit implements AutoCloseable
    {
        private final @Nullable ServerConcurrencyLimiter owner;
        private final boolean reusable;
        private final AtomicBoolean released = new AtomicBoolean();

        private Permit(@Nullable ServerConcurrencyLimiter owner, boolean reusable)
        {
            this.owner = owner;
            this.reusable = reusable;
        }

        @Override
        public void close()
        {
            if (released.compareAndSet(false, true) && owner != null)
            {
                owner.release(reusable);
            }
        }
    }
}
