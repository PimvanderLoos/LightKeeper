package nl.pim16aap2.lightkeeper.framework.internal;

import org.jspecify.annotations.Nullable;

import java.util.Objects;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Limits the number of concurrently running Minecraft servers within one JVM launch.
 *
 * <p>Controlled by the {@value #MAX_CONCURRENT_SERVERS_PROPERTY} system property (default
 * {@value #DEFAULT_MAX_CONCURRENT_SERVERS}). Callers that also coordinate exclusive access to a shared server
 * directory or future reusable server must acquire that exclusivity lock <em>before</em> acquiring a permit here,
 * and release the permit <em>before</em> releasing the exclusivity lock so queued shared-server callers never
 * consume concurrency slots needed by isolated test classes.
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
     * Acquires a permit from the JVM-wide concurrency limiter, blocking fairly when the cap is reached.
     *
     * @return Owned permit that must be closed after the server process stops or startup fails.
     *
     * @throws IllegalStateException
     *     If the configured limit is invalid or the calling thread is interrupted while waiting.
     */
    public static Permit acquireGlobal()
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
        return limiter.acquire();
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
     * Acquires one server slot, logging progress once when waiting behind active servers.
     *
     * @return Owned permit released on {@link Permit#close()}.
     *
     * @throws IllegalStateException
     *     If the calling thread is interrupted while waiting.
     */
    public Permit acquire()
    {
        if (!semaphore.tryAcquire())
        {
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
        return new Permit(this);
    }

    private void release()
    {
        activePermits.decrementAndGet();
        semaphore.release();
    }

    /**
     * Owned concurrency slot released idempotently when a framework shuts down or fails to start.
     */
    public static final class Permit implements AutoCloseable
    {
        private final ServerConcurrencyLimiter owner;
        private final AtomicBoolean released = new AtomicBoolean();

        private Permit(ServerConcurrencyLimiter owner)
        {
            this.owner = Objects.requireNonNull(owner, "owner may not be null.");
        }

        @Override
        public void close()
        {
            if (released.compareAndSet(false, true))
            {
                owner.release();
            }
        }
    }
}
