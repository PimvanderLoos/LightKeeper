package nl.pim16aap2.lightkeeper.framework.internal;

import nl.pim16aap2.lightkeeper.framework.ILightkeeperFramework;
import nl.pim16aap2.lightkeeper.provisioning.session.ServerSession;
import org.jspecify.annotations.Nullable;

import java.nio.file.Path;
import java.util.Objects;
import java.util.concurrent.Semaphore;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Owns one launch-scoped reusable server process and its private {@link ServerSession} across compatible
 * {@code @ReusableServer} test classes in a JUnit launch.
 *
 * <p>Startup is lazy so the holder can be stored in JUnit's root store via {@code computeIfAbsent} without booting
 * Minecraft while holding a store lock. Concurrent {@code @ReusableServer} test classes serialize on a fair per-holder
 * class lease acquired <em>before</em> any concurrency permit so waiting reusable classes never consume slots needed by
 * parallel isolated classes. When the JUnit launch ends, the root store calls {@link #close()} to stop the server and
 * clean up (or preserve on failure) the backing session.
 */
public final class ReusableServerSession implements AutoCloseable
{
    private static final System.Logger LOG = System.getLogger(ReusableServerSession.class.getName());

    private final Supplier<ServerSession> sessionSupplier;
    private final Supplier<ServerConcurrencyLimiter.Permit> permitAcquirer;
    private final BiFunction<Path, ServerConcurrencyLimiter.Permit, ILightkeeperFramework> frameworkStarter;
    /** Fair cross-thread class lease serializing concurrent {@code @ReusableServer} classes on this shared server. */
    private final Semaphore classLease = new Semaphore(1, true);
    private final Object stateLock = new Object();
    private @Nullable ServerSession activeSession;
    private @Nullable ILightkeeperFramework activeFramework;
    private @Nullable String activeClassId;
    private boolean closed;

    /**
     * Creates a lazy launch-scoped reusable server holder without external concurrency-permit wiring.
     *
     * @param sessionSupplier
     *     Supplies a fresh private session whenever a reusable server needs to be started.
     * @param frameworkStarter
     *     Starts a framework instance from the session's runtime manifest path.
     */
    public ReusableServerSession(
        Supplier<ServerSession> sessionSupplier,
        Function<Path, ILightkeeperFramework> frameworkStarter)
    {
        this(
            sessionSupplier,
            ServerConcurrencyLimiter::noOpPermit,
            (manifestPath, ignoredPermit) ->
                Objects.requireNonNull(frameworkStarter, "frameworkStarter may not be null.").apply(manifestPath)
        );
    }

    /**
     * Creates a lazy launch-scoped reusable server holder coordinated with {@link ServerConcurrencyLimiter}.
     *
     * @param sessionSupplier
     *     Supplies a fresh private session whenever a reusable server needs to be started.
     * @param permitAcquirer
     *     Acquires a reusable concurrency permit before materializing the session and starting the server.
     * @param frameworkStarter
     *     Starts a framework instance that takes ownership of the acquired concurrency permit.
     */
    public ReusableServerSession(
        Supplier<ServerSession> sessionSupplier,
        Supplier<ServerConcurrencyLimiter.Permit> permitAcquirer,
        BiFunction<Path, ServerConcurrencyLimiter.Permit, ILightkeeperFramework> frameworkStarter)
    {
        this.sessionSupplier = Objects.requireNonNull(sessionSupplier, "sessionSupplier may not be null.");
        this.permitAcquirer = Objects.requireNonNull(permitAcquirer, "permitAcquirer may not be null.");
        this.frameworkStarter = Objects.requireNonNull(frameworkStarter, "frameworkStarter may not be null.");
    }

    /**
     * Acquires exclusive use of the running reusable framework for a test class, serializing concurrent
     * {@code @ReusableServer} classes fairly, starting a fresh server if none is active or if the previous instance
     * became unhealthy, and entering the class's player-tracking scope.
     *
     * @param classExecutionId
     *     Unique JUnit identifier of the entering test class.
     * @return The active reusable framework.
     */
    public ILightkeeperFramework acquireForClass(String classExecutionId)
    {
        Objects.requireNonNull(classExecutionId, "classExecutionId may not be null.");
        acquireClassLease();
        boolean acquired = false;
        try
        {
            synchronized (stateLock)
            {
                if (closed)
                {
                    throw new IllegalStateException("Reusable server session is already closed.");
                }
                if (activeFramework != null && !isHealthy(activeFramework))
                {
                    preserveActiveSessionLocked();
                    evictActiveLocked();
                }
                if (activeFramework == null)
                {
                    startFreshReusableServerLocked();
                }
                final ILightkeeperFramework framework = Objects.requireNonNull(activeFramework);
                if (framework instanceof DefaultLightkeeperFramework defaultFramework)
                {
                    defaultFramework.beginClassScope(classExecutionId);
                }
                activeClassId = classExecutionId;
                acquired = true;
                return framework;
            }
        }
        finally
        {
            if (!acquired)
            {
                classLease.release();
            }
        }
    }

    /**
     * Marks the currently active reusable session for preservation on disk after shutdown.
     */
    public void preserveActiveSession()
    {
        synchronized (stateLock)
        {
            preserveActiveSessionLocked();
        }
    }

    /**
     * Cleans up class-scoped state after a {@code @ReusableServer} class finishes and releases the class lease so the
     * next queued {@code @ReusableServer} class can run.
     *
     * <p>If the class failed, the backing session is marked preserved for post-mortem inspection. If cleanup fails or
     * the server is no longer healthy (for instance after an unrecovered stop/crash or agent failure), the broken
     * server is shut down and evicted so subsequent {@code @ReusableServer} classes start cleanly.
     *
     * @param classExecutionId
     *     Unique JUnit identifier of the finished test class.
     * @param classFailed
     *     Whether the test class execution itself recorded a failure (e.g. in {@code @BeforeAll}/{@code @AfterAll}).
     */
    public void releaseAfterClass(String classExecutionId, boolean classFailed)
    {
        boolean shouldReleaseLease = false;
        try
        {
            synchronized (stateLock)
            {
                shouldReleaseLease = Objects.equals(activeClassId, classExecutionId);
                if (shouldReleaseLease)
                {
                    activeClassId = null;
                }
                if (classFailed)
                {
                    preserveActiveSessionLocked();
                }
                final ILightkeeperFramework framework = activeFramework;
                if (framework == null)
                {
                    return;
                }
                if (!(framework instanceof DefaultLightkeeperFramework defaultFramework))
                {
                    return;
                }
                if (!defaultFramework.isHealthy())
                {
                    preserveActiveSessionLocked();
                    evictActiveLocked();
                    return;
                }
                try
                {
                    defaultFramework.endClassScope(classExecutionId);
                }
                catch (RuntimeException exception)
                {
                    preserveActiveSessionLocked();
                    evictActiveAttachingFailureLocked(exception);
                    throw exception;
                }
                if (!defaultFramework.isHealthy())
                {
                    preserveActiveSessionLocked();
                    evictActiveLocked();
                }
            }
        }
        finally
        {
            if (shouldReleaseLease)
            {
                classLease.release();
            }
        }
    }

    /**
     * Stops the reusable server process and closes its backing session when the JUnit launch finishes.
     */
    @Override
    public void close()
    {
        synchronized (stateLock)
        {
            if (closed)
            {
                return;
            }
            closed = true;
            activeClassId = null;
            evictActiveLocked();
        }
    }

    private void acquireClassLease()
    {
        if (!classLease.tryAcquire())
        {
            LOG.log(
                System.Logger.Level.INFO,
                "LK_PROGRESS: Waiting for shared @ReusableServer session currently in use by another test class."
            );
            try
            {
                classLease.acquire();
            }
            catch (InterruptedException exception)
            {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(
                    "Interrupted while waiting for shared @ReusableServer session.",
                    exception
                );
            }
        }
    }

    private void preserveActiveSessionLocked()
    {
        if (activeSession != null)
        {
            activeSession.preserve();
        }
    }

    private void startFreshReusableServerLocked()
    {
        final ServerConcurrencyLimiter.Permit permit = Objects.requireNonNull(
            permitAcquirer.get(),
            "permitAcquirer may not return null."
        );
        @Nullable ServerSession session = null;
        try
        {
            session = Objects.requireNonNull(
                sessionSupplier.get(),
                "sessionSupplier may not return null."
            );
            final ILightkeeperFramework framework = Objects.requireNonNull(
                frameworkStarter.apply(session.manifestPath(), permit),
                "frameworkStarter may not return null."
            );
            activeSession = session;
            activeFramework = framework;
        }
        catch (RuntimeException | Error failure)
        {
            permit.close();
            if (session != null)
            {
                session.preserve();
                closeSessionSuppressing(session, failure);
            }
            throw failure;
        }
    }

    private void evictActiveLocked()
    {
        final ILightkeeperFramework framework = activeFramework;
        final ServerSession session = activeSession;
        activeFramework = null;
        activeSession = null;
        try (session)
        {
            if (framework != null)
            {
                try
                {
                    framework.close();
                }
                catch (RuntimeException exception)
                {
                    if (session != null)
                    {
                        session.preserve();
                    }
                    throw exception;
                }
            }
        }
    }

    @SuppressWarnings({"PMD.CompareObjectsWithEquals", "ReferenceEquality"})
        // Throwable forbids suppressing the same instance; exception equality may be overridden independently.
    private void evictActiveAttachingFailureLocked(RuntimeException primaryFailure)
    {
        try
        {
            evictActiveLocked();
        }
        catch (RuntimeException shutdownFailure)
        {
            if (shutdownFailure != primaryFailure)
            {
                primaryFailure.addSuppressed(shutdownFailure);
            }
        }
    }

    @SuppressWarnings({"PMD.CompareObjectsWithEquals", "ReferenceEquality"})
        // Throwable forbids suppressing the same instance; exception equality may be overridden independently.
    private static void closeSessionSuppressing(ServerSession session, Throwable primaryFailure)
    {
        try
        {
            session.close();
        }
        catch (RuntimeException closeFailure)
        {
            if (closeFailure != primaryFailure)
            {
                primaryFailure.addSuppressed(closeFailure);
            }
        }
    }

    private static boolean isHealthy(ILightkeeperFramework framework)
    {
        return !(framework instanceof DefaultLightkeeperFramework defaultFramework) || defaultFramework.isHealthy();
    }
}
