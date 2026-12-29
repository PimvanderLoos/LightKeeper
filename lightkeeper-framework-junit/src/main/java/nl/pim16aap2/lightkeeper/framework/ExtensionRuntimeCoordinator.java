package nl.pim16aap2.lightkeeper.framework;

import nl.pim16aap2.lightkeeper.framework.internal.DefaultLightkeeperFramework;
import nl.pim16aap2.lightkeeper.framework.internal.ExplicitManifestSnapshot;
import nl.pim16aap2.lightkeeper.framework.internal.NativeMavenPreparation;
import nl.pim16aap2.lightkeeper.framework.internal.PreparedTestRuntime;
import nl.pim16aap2.lightkeeper.framework.internal.ReusableServerSession;
import nl.pim16aap2.lightkeeper.framework.internal.RuntimePreparation;
import nl.pim16aap2.lightkeeper.framework.internal.ServerConcurrencyLimiter;
import nl.pim16aap2.lightkeeper.provisioning.session.ServerSession;
import nl.pim16aap2.lightkeeper.runtime.ModuleTestPlan;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.extension.ExtensionContext;

import java.nio.file.Path;
import java.util.List;
import java.util.Objects;
import java.util.function.Supplier;

/**
 * Coordinates JUnit root-store runtime preparations, explicit-manifest snapshots, launch-scoped reusable servers and
 * private sessions on behalf of {@link LightkeeperExtension}.
 */
final class ExtensionRuntimeCoordinator
{
    private final ExtensionContext.Namespace namespace;
    private final IExtensionRuntimeSupport runtimeSupport;

    ExtensionRuntimeCoordinator(ExtensionContext.Namespace namespace, IExtensionRuntimeSupport runtimeSupport)
    {
        this.namespace = Objects.requireNonNull(namespace, "namespace may not be null.");
        this.runtimeSupport = Objects.requireNonNull(runtimeSupport, "runtimeSupport may not be null.");
    }

    ReusableServerSession getOrCreateReusableSession(ExtensionContext context)
    {
        final LightkeeperRuntimeResolver.ResolvedRuntime resolved =
            runtimeSupport.resolveRuntime(context.getRequiredTestClass());
        // Register the launch-scoped snapshot/preparation resource in the root store BEFORE the reusable server so
        // JUnit closes the reusable server first (LIFO) and the shared immutable snapshot afterwards.
        final Supplier<ServerSession> sessionSupplier = createSessionSupplier(context, resolved);
        final List<Object> reusableKey = reusableServerKey(resolved);
        return context.getRoot().getStore(namespace).computeIfAbsent(
            reusableKey,
            ignored -> new ReusableServerSession(
                sessionSupplier,
                () -> runtimeSupport.acquireConcurrencyPermit(true),
                runtimeSupport::startSessionFramework
            ),
            ReusableServerSession.class
        );
    }

    IsolatedMethodRuntime startIsolatedFreshMethod(ExtensionContext context)
    {
        final LightkeeperRuntimeResolver.ResolvedRuntime resolved =
            runtimeSupport.resolveRuntime(context.getRequiredTestClass());
        final Supplier<ServerSession> sessionSupplier = createSessionSupplier(context, resolved);
        final ServerConcurrencyLimiter.Permit concurrencyPermit = runtimeSupport.acquireConcurrencyPermit(false);
        @Nullable ServerSession methodSession = null;
        try
        {
            methodSession = sessionSupplier.get();
            final ILightkeeperFramework framework =
                runtimeSupport.startSessionFramework(methodSession.manifestPath(), concurrencyPermit);
            return new IsolatedMethodRuntime(methodSession, framework);
        }
        catch (RuntimeException | Error failure)
        {
            concurrencyPermit.close();
            if (methodSession != null)
            {
                methodSession.preserve();
                closeSessionSuppressing(methodSession, failure);
            }
            throw failure;
        }
    }

    ILightkeeperFramework startClassFramework(
        ExtensionContext context,
        ExtensionContext.Store classStore,
        String sessionKey)
    {
        final LightkeeperRuntimeResolver.ResolvedRuntime resolved =
            runtimeSupport.resolveRuntime(context.getRequiredTestClass());
        final @Nullable ModuleTestPlan plan = resolved.modulePlan();
        if (plan == null)
        {
            return runtimeSupport.startFramework(Objects.requireNonNull(resolved.manifestPath()));
        }
        final RuntimePreparation preparation = getOrCreateRuntimePreparation(context, plan);
        final ServerConcurrencyLimiter.Permit concurrencyPermit = runtimeSupport.acquireConcurrencyPermit(false);
        @Nullable ServerSession session = null;
        try
        {
            session = classStore.computeIfAbsent(
                sessionKey,
                ignored -> runtimeSupport.createModuleSession(preparation),
                ServerSession.class
            );
            return runtimeSupport.startSessionFramework(session.manifestPath(), concurrencyPermit);
        }
        catch (RuntimeException | Error failure)
        {
            concurrencyPermit.close();
            if (session != null)
            {
                session.preserve();
            }
            throw failure;
        }
    }

    private Supplier<ServerSession> createSessionSupplier(
        ExtensionContext context,
        LightkeeperRuntimeResolver.ResolvedRuntime resolved)
    {
        final @Nullable ModuleTestPlan plan = resolved.modulePlan();
        if (plan != null)
        {
            final RuntimePreparation preparation = getOrCreateRuntimePreparation(context, plan);
            return () -> runtimeSupport.createModuleSession(preparation);
        }
        final Path manifestPath = Objects.requireNonNull(resolved.manifestPath());
        final ExplicitManifestSnapshot snapshot = getOrCreateExplicitManifestSnapshot(context, manifestPath);
        return () -> runtimeSupport.createExplicitManifestSession(snapshot);
    }

    private RuntimePreparation getOrCreateRuntimePreparation(ExtensionContext context, ModuleTestPlan plan)
    {
        return context.getRoot().getStore(namespace).computeIfAbsent(
            List.of("prepared-runtime", plan.moduleDirectory(), executionIdProperty()),
            ignored -> new RuntimePreparation(plan),
            RuntimePreparation.class
        );
    }

    private ExplicitManifestSnapshot getOrCreateExplicitManifestSnapshot(ExtensionContext context, Path manifestPath)
    {
        return context.getRoot().getStore(namespace).computeIfAbsent(
            List.of("explicit-manifest-snapshot", manifestPath),
            ignored -> new ExplicitManifestSnapshot(manifestPath),
            ExplicitManifestSnapshot.class
        );
    }

    private static List<Object> reusableServerKey(LightkeeperRuntimeResolver.ResolvedRuntime resolved)
    {
        final @Nullable ModuleTestPlan plan = resolved.modulePlan();
        if (plan != null)
        {
            return List.of("reusable-server", "module", plan.moduleDirectory(), executionIdProperty());
        }
        return List.of("reusable-server", "manifest", Objects.requireNonNull(resolved.manifestPath()));
    }

    private static String executionIdProperty()
    {
        return System.getProperty(NativeMavenPreparation.EXECUTION_PROPERTY, "");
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

    record IsolatedMethodRuntime(ServerSession session, ILightkeeperFramework framework)
    {
    }

    /**
     * Package-private seam isolating JUnit extension lifecycle logic from real Maven/server startup in unit tests.
     */
    interface IExtensionRuntimeSupport
    {
        LightkeeperRuntimeResolver.ResolvedRuntime resolveRuntime(Class<?> testClass);

        ILightkeeperFramework startFramework(Path manifestPath);

        default ServerConcurrencyLimiter.Permit acquireConcurrencyPermit(boolean reusable)
        {
            return ServerConcurrencyLimiter.noOpPermit();
        }

        default ILightkeeperFramework startSessionFramework(
            Path manifestPath,
            ServerConcurrencyLimiter.Permit concurrencyPermit)
        {
            return startFramework(manifestPath);
        }

        ServerSession createModuleSession(RuntimePreparation preparation);

        ServerSession createExplicitManifestSession(ExplicitManifestSnapshot snapshot);
    }

    enum DefaultExtensionRuntimeSupport implements IExtensionRuntimeSupport
    {
        INSTANCE;

        @Override
        public LightkeeperRuntimeResolver.ResolvedRuntime resolveRuntime(Class<?> testClass)
        {
            return LightkeeperRuntimeResolver.resolveRuntime(testClass);
        }

        @Override
        public ILightkeeperFramework startFramework(Path manifestPath)
        {
            return DefaultLightkeeperFramework.start(manifestPath);
        }

        @Override
        public ServerConcurrencyLimiter.Permit acquireConcurrencyPermit(boolean reusable)
        {
            return ServerConcurrencyLimiter.acquireGlobal(reusable);
        }

        @Override
        public ILightkeeperFramework startSessionFramework(
            Path manifestPath,
            ServerConcurrencyLimiter.Permit concurrencyPermit)
        {
            return DefaultLightkeeperFramework.start(manifestPath, concurrencyPermit);
        }

        @Override
        public ServerSession createModuleSession(RuntimePreparation preparation)
        {
            final PreparedTestRuntime runtime = preparation.await();
            return Lightkeeper.createSession(runtime.snapshot(), runtime.moduleDirectory());
        }

        @Override
        public ServerSession createExplicitManifestSession(ExplicitManifestSnapshot snapshot)
        {
            return snapshot.createSession();
        }
    }
}
