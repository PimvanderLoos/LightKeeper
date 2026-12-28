package nl.pim16aap2.lightkeeper.framework;

import nl.pim16aap2.lightkeeper.framework.internal.DefaultLightkeeperFramework;
import nl.pim16aap2.lightkeeper.framework.internal.ExplicitManifestSnapshot;
import nl.pim16aap2.lightkeeper.framework.internal.NativeMavenPreparation;
import nl.pim16aap2.lightkeeper.framework.internal.PreparedTestRuntime;
import nl.pim16aap2.lightkeeper.framework.internal.ReusableServerSession;
import nl.pim16aap2.lightkeeper.framework.internal.RuntimePreparation;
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
            ignored -> new ReusableServerSession(sessionSupplier, runtimeSupport::startFramework),
            ReusableServerSession.class
        );
    }

    IsolatedMethodRuntime startIsolatedFreshMethod(ExtensionContext context)
    {
        final LightkeeperRuntimeResolver.ResolvedRuntime resolved =
            runtimeSupport.resolveRuntime(context.getRequiredTestClass());
        final ServerSession methodSession = createSessionSupplier(context, resolved).get();
        try
        {
            final ILightkeeperFramework framework = runtimeSupport.startFramework(methodSession.manifestPath());
            return new IsolatedMethodRuntime(methodSession, framework);
        }
        catch (RuntimeException exception)
        {
            methodSession.preserve();
            closeSessionSuppressing(methodSession, exception);
            throw exception;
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
        final ServerSession session = classStore.computeIfAbsent(
            sessionKey,
            ignored -> runtimeSupport.createModuleSession(preparation),
            ServerSession.class
        );
        try
        {
            return runtimeSupport.startFramework(session.manifestPath());
        }
        catch (RuntimeException exception)
        {
            session.preserve();
            throw exception;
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
