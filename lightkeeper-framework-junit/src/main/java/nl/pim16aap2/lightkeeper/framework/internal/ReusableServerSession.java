package nl.pim16aap2.lightkeeper.framework.internal;

import nl.pim16aap2.lightkeeper.framework.ILightkeeperFramework;
import nl.pim16aap2.lightkeeper.provisioning.session.ServerSession;
import org.jspecify.annotations.Nullable;

import java.nio.file.Path;
import java.util.Objects;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Owns one launch-scoped reusable server process and its private {@link ServerSession} across compatible
 * {@code @ReusableServer} test classes in a JUnit launch.
 *
 * <p>Startup is lazy so the holder can be stored in JUnit's root store via {@code computeIfAbsent} without booting
 * Minecraft while holding a store lock. When the JUnit launch ends, the root store calls {@link #close()} to stop the
 * server and clean up (or preserve on failure) the backing session.
 */
public final class ReusableServerSession implements AutoCloseable
{
    private final Supplier<ServerSession> sessionSupplier;
    private final Function<Path, ILightkeeperFramework> frameworkStarter;
    private @Nullable ServerSession activeSession;
    private @Nullable ILightkeeperFramework activeFramework;
    private boolean closed;

    /**
     * Creates a lazy launch-scoped reusable server holder.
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
        this.sessionSupplier = Objects.requireNonNull(sessionSupplier, "sessionSupplier may not be null.");
        this.frameworkStarter = Objects.requireNonNull(frameworkStarter, "frameworkStarter may not be null.");
    }

    /**
     * Acquires the running reusable framework for a test class, starting a fresh server if none is active or if the
     * previous instance became unhealthy, and enters the class's player-tracking scope.
     *
     * @param classExecutionId
     *     Unique JUnit identifier of the entering test class.
     * @return The active reusable framework.
     */
    public synchronized ILightkeeperFramework acquireForClass(String classExecutionId)
    {
        if (closed)
        {
            throw new IllegalStateException("Reusable server session is already closed.");
        }
        if (activeFramework != null && !isHealthy(activeFramework))
        {
            preserveActiveSession();
            evictActive();
        }
        if (activeFramework == null)
        {
            startFreshReusableServer();
        }
        final ILightkeeperFramework framework = Objects.requireNonNull(activeFramework);
        if (framework instanceof DefaultLightkeeperFramework defaultFramework)
        {
            defaultFramework.beginClassScope(classExecutionId);
        }
        return framework;
    }

    /**
     * Marks the currently active reusable session for preservation on disk after shutdown.
     */
    public synchronized void preserveActiveSession()
    {
        if (activeSession != null)
        {
            activeSession.preserve();
        }
    }

    /**
     * Cleans up class-scoped state after a {@code @ReusableServer} class finishes.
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
    public synchronized void releaseAfterClass(String classExecutionId, boolean classFailed)
    {
        if (classFailed)
        {
            preserveActiveSession();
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
            preserveActiveSession();
            evictActive();
            return;
        }
        try
        {
            defaultFramework.endClassScope(classExecutionId);
        }
        catch (RuntimeException exception)
        {
            preserveActiveSession();
            evictActiveAttachingFailure(exception);
            throw exception;
        }
        if (!defaultFramework.isHealthy())
        {
            preserveActiveSession();
            evictActive();
        }
    }

    /**
     * Stops the reusable server process and closes its backing session when the JUnit launch finishes.
     */
    @Override
    public synchronized void close()
    {
        if (closed)
        {
            return;
        }
        closed = true;
        evictActive();
    }

    private void startFreshReusableServer()
    {
        final ServerSession session = Objects.requireNonNull(
            sessionSupplier.get(),
            "sessionSupplier may not return null."
        );
        try
        {
            final ILightkeeperFramework framework = Objects.requireNonNull(
                frameworkStarter.apply(session.manifestPath()),
                "frameworkStarter may not return null."
            );
            activeSession = session;
            activeFramework = framework;
        }
        catch (RuntimeException exception)
        {
            session.preserve();
            closeSessionSuppressing(session, exception);
            throw exception;
        }
    }

    private void evictActive()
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
    private void evictActiveAttachingFailure(RuntimeException primaryFailure)
    {
        try
        {
            evictActive();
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
    private static void closeSessionSuppressing(ServerSession session, RuntimeException primaryFailure)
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
