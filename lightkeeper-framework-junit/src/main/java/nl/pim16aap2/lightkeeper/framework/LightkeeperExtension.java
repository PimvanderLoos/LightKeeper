package nl.pim16aap2.lightkeeper.framework;

import nl.pim16aap2.lightkeeper.framework.internal.DefaultLightkeeperFramework;
import nl.pim16aap2.lightkeeper.framework.internal.FailureDiagnosticsWriter;
import nl.pim16aap2.lightkeeper.framework.internal.ReusableServerSession;
import nl.pim16aap2.lightkeeper.framework.internal.ServerConcurrencyLimiter;
import nl.pim16aap2.lightkeeper.provisioning.session.ServerSession;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.extension.AfterAllCallback;
import org.junit.jupiter.api.extension.AfterEachCallback;
import org.junit.jupiter.api.extension.BeforeAllCallback;
import org.junit.jupiter.api.extension.BeforeEachCallback;
import org.junit.jupiter.api.extension.ExtensionContext;
import org.junit.jupiter.api.extension.ParameterContext;
import org.junit.jupiter.api.extension.ParameterResolutionException;
import org.junit.jupiter.api.extension.ParameterResolver;
import org.junit.platform.commons.support.AnnotationSupport;

import java.lang.reflect.Modifier;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Locale;

/**
 * JUnit extension for framework lifecycle management.
 * Direct launches package current producer inputs through Maven; live Failsafe runs use their own Maven export.
 *
 * <p>By default, each test class is isolated: discovered prepared runtimes are copied into a private mutable session
 * per class so independent classes can run safely in parallel when JUnit class parallelism is enabled (keeping methods
 * within each class sequential). Ordinary methods share one process within their class, while {@link FreshServer} on a
 * method restarts the process against the same class session and retains its world state. Concurrently running
 * Minecraft servers per JVM are capped by {@value #MAX_CONCURRENT_SERVERS_PROPERTY} (default {@code 2}). An explicitly
 * configured runtime manifest retains direct control over its existing server directory for unannotated classes and
 * serializes concurrent test classes sharing that directory.
 *
 * <p>Classes annotated with {@link ReusableServer} opt into reusing a launch-scoped running server process (and its
 * private session) across compatible {@code @ReusableServer} classes in the same JUnit launch, with synthetic players
 * and captured server errors cleaned up between methods and classes. Concurrent {@code @ReusableServer} classes
 * serialize cleanly on their shared server while isolated classes run concurrently. A {@link FreshServer}-annotated
 * method inside a {@code @ReusableServer} class receives its own isolated fresh server process and session without
 * stopping or polluting the shared reusable server.
 *
 * <p>On test failure the extension writes a diagnostics bundle (test outcome, captured server errors, server
 * console output and a redacted {@code index.html} overview) before cleanup — see {@link FailureDiagnosticsWriter}.
 * Build and server-startup failures also link their retained logs and actionable report. Two system properties control
 * this: {@code lightkeeper.diagnostics} ({@code on-failure} (default) | {@code always} | {@code off}) and
 * {@code lightkeeper.diagnosticsDirectory} (default {@code target/lightkeeper-reports}, resolved against the
 * test JVM's working directory).
 */
public final class LightkeeperExtension implements
    BeforeAllCallback,
    BeforeEachCallback,
    AfterEachCallback,
    AfterAllCallback,
    ParameterResolver
{
    /** System property limiting concurrently running Minecraft servers in this JVM (default {@code 2}). */
    public static final String MAX_CONCURRENT_SERVERS_PROPERTY =
        ServerConcurrencyLimiter.MAX_CONCURRENT_SERVERS_PROPERTY;

    private static final System.Logger LOG = System.getLogger(LightkeeperExtension.class.getName());

    private static final ExtensionContext.Namespace NAMESPACE =
        ExtensionContext.Namespace.create(LightkeeperExtension.class);
    private static final String KEY_SHARED_FRAMEWORK = "shared-framework";
    private static final String KEY_METHOD_FRAMEWORK = "method-framework";
    private static final String KEY_METHOD_SESSION = "method-server-session";
    private static final String KEY_CLASS_HAS_METHOD_FRESH_SERVERS = "class-has-method-fresh-servers";
    private static final String KEY_CLASS_USES_REUSABLE_SERVER = "class-uses-reusable-server";
    private static final String KEY_SESSION = "server-session";
    private static final String KEY_REUSABLE_SESSION = "reusable-server-session";

    private final ExtensionRuntimeCoordinator runtimeCoordinator;

    /**
     * Creates the extension with the default runtime resolution and startup behavior.
     */
    public LightkeeperExtension()
    {
        this(ExtensionRuntimeCoordinator.DefaultExtensionRuntimeSupport.INSTANCE);
    }

    LightkeeperExtension(ExtensionRuntimeCoordinator.IExtensionRuntimeSupport runtimeSupport)
    {
        runtimeCoordinator = new ExtensionRuntimeCoordinator(NAMESPACE, runtimeSupport);
    }

    /**
     * Starts a class-shared framework eagerly for ordinary classes that have no {@link FreshServer} methods.
     *
     * <p>{@link ReusableServer} classes acquire their launch-scoped server lazily when a test or {@code @BeforeAll}
     * callback first needs it. Diagnostics and concurrency configuration are always validated up front so a typo in
     * {@code lightkeeper.diagnostics} or {@value #MAX_CONCURRENT_SERVERS_PROPERTY} fails loudly before any server is
     * provisioned.
     */
    @Override
    public void beforeAll(ExtensionContext context)
    {
        diagnosticsMode();
        ServerConcurrencyLimiter.configuredLimit();
        if (isReusableServerClass(context) || hasMethodLevelFreshServers(context))
        {
            return;
        }
        final ExtensionContext.Store classStore = getClassStore(context);
        classStore.put(
            KEY_SHARED_FRAMEWORK,
            runtimeCoordinator.startClassFramework(context, classStore, KEY_SESSION)
        );
    }

    /**
     * Starts or scopes framework state before each test method.
     */
    @Override
    public void beforeEach(ExtensionContext context)
    {
        if (isFreshServerMethod(context))
        {
            if (isReusableServerClass(context))
            {
                startIsolatedFreshMethodFramework(context);
            }
            else
            {
                closeClassSharedFrameworkIfPresent(context);
                getMethodStore(context).put(
                    KEY_METHOD_FRAMEWORK,
                    runtimeCoordinator.startClassFramework(context, getClassStore(context), KEY_SESSION)
                );
            }
            return;
        }

        final ILightkeeperFramework sharedFramework = getOrStartSharedFramework(context);
        if (sharedFramework instanceof DefaultLightkeeperFramework defaultLightkeeperFramework)
        {
            if (isReusableServerClass(context))
            {
                defaultLightkeeperFramework.beginMethodScope(classExecutionId(context), context.getUniqueId());
            }
            else
            {
                defaultLightkeeperFramework.beginMethodScope(context.getUniqueId());
            }
        }
    }

    /**
     * Cleans up method-scoped framework resources after each test method.
     *
     * <p>Diagnostics are captured first: JUnit's {@code TestWatcher} hooks only run after all
     * {@code afterEach} callbacks, by which point the framework is closed (fresh mode) or its error capture
     * cleared (shared mode) — so this is the last moment the failing test's state is still observable.
     */
    @Override
    public void afterEach(ExtensionContext context)
    {
        if (context.getExecutionException().isPresent())
        {
            preserveActiveSession(context);
        }
        maybeWriteDiagnostics(context);

        if (!isFreshServerMethod(context))
        {
            final ILightkeeperFramework sharedFramework = getClassStore(context).get(
                KEY_SHARED_FRAMEWORK,
                ILightkeeperFramework.class
            );
            if (sharedFramework instanceof DefaultLightkeeperFramework defaultLightkeeperFramework)
            {
                defaultLightkeeperFramework.endMethodScope(context.getUniqueId());
            }
            return;
        }

        closeMethodFramework(context);
    }

    /**
     * Cleans up class-scoped state for {@link ReusableServer} classes, or closes the class-owned server and session
     * for ordinary classes.
     */
    @Override
    public void afterAll(ExtensionContext context)
    {
        final ExtensionContext.Store classStore = getClassStore(context);
        if (isReusableServerClass(context))
        {
            classStore.remove(KEY_SHARED_FRAMEWORK);
            final ReusableServerSession reusableSession = classStore.remove(
                KEY_REUSABLE_SESSION,
                ReusableServerSession.class
            );
            if (reusableSession != null)
            {
                reusableSession.releaseAfterClass(
                    classExecutionId(context),
                    context.getExecutionException().isPresent()
                );
            }
            return;
        }

        final ILightkeeperFramework framework = classStore.remove(KEY_SHARED_FRAMEWORK, ILightkeeperFramework.class);
        final ServerSession session = classStore.get(KEY_SESSION, ServerSession.class);
        try (session)
        {
            if (framework != null)
            {
                closeFramework(framework, context);
            }
        }
        finally
        {
            classStore.remove(KEY_SESSION);
        }
    }

    /**
     * Supports injection of {@link ILightkeeperFramework} parameters.
     */
    @Override
    public boolean supportsParameter(ParameterContext parameterContext, ExtensionContext extensionContext)
        throws ParameterResolutionException
    {
        return parameterContext.getParameter().getType().equals(ILightkeeperFramework.class);
    }

    /**
     * Resolves an active framework instance for parameter injection.
     */
    @Override
    public Object resolveParameter(ParameterContext parameterContext, ExtensionContext extensionContext)
        throws ParameterResolutionException
    {
        return getFramework(extensionContext);
    }

    private static boolean isReusableServerClass(ExtensionContext context)
    {
        final ExtensionContext.Store store = getClassStore(context);
        final Boolean cachedDecision = store.get(KEY_CLASS_USES_REUSABLE_SERVER, Boolean.class);
        if (cachedDecision != null)
        {
            return cachedDecision;
        }

        final boolean usesReusableServer = isAnnotatedWithReusableServer(context.getRequiredTestClass());
        store.put(KEY_CLASS_USES_REUSABLE_SERVER, usesReusableServer);
        return usesReusableServer;
    }

    private static boolean isAnnotatedWithReusableServer(Class<?> testClass)
    {
        Class<?> current = testClass;
        while (current != null)
        {
            if (AnnotationSupport.isAnnotated(current, ReusableServer.class))
            {
                return true;
            }
            if (Modifier.isStatic(current.getModifiers()))
            {
                break;
            }
            current = current.getEnclosingClass();
        }
        return false;
    }

    private static boolean hasMethodLevelFreshServers(ExtensionContext context)
    {
        final ExtensionContext.Store store = getClassStore(context);
        final Boolean cachedDecision = store.get(KEY_CLASS_HAS_METHOD_FRESH_SERVERS, Boolean.class);
        if (cachedDecision != null)
        {
            return cachedDecision;
        }

        final boolean hasMethodLevelFreshServers = Arrays.stream(context.getRequiredTestClass().getDeclaredMethods())
            .anyMatch(method -> AnnotationSupport.isAnnotated(method, FreshServer.class));
        store.put(KEY_CLASS_HAS_METHOD_FRESH_SERVERS, hasMethodLevelFreshServers);
        return hasMethodLevelFreshServers;
    }

    private static boolean isFreshServerMethod(ExtensionContext context)
    {
        return context.getTestMethod()
            .map(testMethod -> AnnotationSupport.isAnnotated(testMethod, FreshServer.class))
            .orElse(false);
    }

    private ILightkeeperFramework getFramework(ExtensionContext context)
    {
        final ILightkeeperFramework methodFramework = getMethodStore(context).get(
            KEY_METHOD_FRAMEWORK,
            ILightkeeperFramework.class
        );
        if (methodFramework != null)
        {
            return methodFramework;
        }

        if (isFreshServerMethod(context))
        {
            if (isReusableServerClass(context))
            {
                return startIsolatedFreshMethodFramework(context);
            }
            closeClassSharedFrameworkIfPresent(context);
            final ILightkeeperFramework startedFramework =
                runtimeCoordinator.startClassFramework(context, getClassStore(context), KEY_SESSION);
            getMethodStore(context).put(KEY_METHOD_FRAMEWORK, startedFramework);
            return startedFramework;
        }

        return getOrStartSharedFramework(context);
    }

    private ILightkeeperFramework getOrStartSharedFramework(ExtensionContext context)
    {
        final ExtensionContext.Store classStore = getClassStore(context);
        final ILightkeeperFramework sharedFramework = classStore.get(KEY_SHARED_FRAMEWORK, ILightkeeperFramework.class);
        if (sharedFramework != null)
        {
            return sharedFramework;
        }

        if (isReusableServerClass(context))
        {
            final ReusableServerSession reusableSession = runtimeCoordinator.getOrCreateReusableSession(context);
            final ILightkeeperFramework reusableFramework =
                reusableSession.acquireForClass(classExecutionId(context));
            classStore.put(KEY_REUSABLE_SESSION, reusableSession);
            classStore.put(KEY_SHARED_FRAMEWORK, reusableFramework);
            return reusableFramework;
        }

        final ILightkeeperFramework startedFramework =
            runtimeCoordinator.startClassFramework(context, classStore, KEY_SESSION);
        classStore.put(KEY_SHARED_FRAMEWORK, startedFramework);
        return startedFramework;
    }

    private ILightkeeperFramework startIsolatedFreshMethodFramework(ExtensionContext context)
    {
        final ExtensionRuntimeCoordinator.IsolatedMethodRuntime isolatedRuntime =
            runtimeCoordinator.startIsolatedFreshMethod(context);
        final ExtensionContext.Store methodStore = getMethodStore(context);
        methodStore.put(KEY_METHOD_SESSION, isolatedRuntime.session());
        methodStore.put(KEY_METHOD_FRAMEWORK, isolatedRuntime.framework());
        return isolatedRuntime.framework();
    }

    private static void closeClassSharedFrameworkIfPresent(ExtensionContext context)
    {
        final ILightkeeperFramework sharedFramework = getClassStore(context).remove(
            KEY_SHARED_FRAMEWORK,
            ILightkeeperFramework.class
        );
        if (sharedFramework != null)
        {
            closeFramework(sharedFramework, context);
        }
    }

    private static void closeMethodFramework(ExtensionContext context)
    {
        final ExtensionContext.Store methodStore = getMethodStore(context);
        final ILightkeeperFramework framework = methodStore.remove(KEY_METHOD_FRAMEWORK, ILightkeeperFramework.class);
        final ServerSession methodSession = methodStore.get(KEY_METHOD_SESSION, ServerSession.class);
        try (methodSession)
        {
            if (framework != null)
            {
                closeFramework(framework, context);
            }
        }
        finally
        {
            methodStore.remove(KEY_METHOD_SESSION);
        }
    }

    private static void closeFramework(ILightkeeperFramework framework, ExtensionContext context)
    {
        try
        {
            framework.close();
        }
        catch (RuntimeException exception)
        {
            preserveActiveSession(context);
            throw exception;
        }
    }

    private static void preserveActiveSession(ExtensionContext context)
    {
        if (isFreshServerMethod(context) && isReusableServerClass(context))
        {
            final ServerSession methodSession = getMethodStore(context).get(KEY_METHOD_SESSION, ServerSession.class);
            if (methodSession != null)
            {
                methodSession.preserve();
            }
            return;
        }
        final ReusableServerSession reusableSession =
            getClassStore(context).get(KEY_REUSABLE_SESSION, ReusableServerSession.class);
        if (reusableSession != null)
        {
            reusableSession.preserveActiveSession();
            return;
        }
        final ServerSession classSession = getClassStore(context).get(KEY_SESSION, ServerSession.class);
        if (classSession != null)
        {
            classSession.preserve();
        }
    }

    private static ExtensionContext.Store getMethodStore(ExtensionContext context)
    {
        return context.getStore(NAMESPACE);
    }

    private static ExtensionContext.Store getClassStore(ExtensionContext context)
    {
        if (context.getTestMethod().isEmpty())
        {
            return context.getStore(NAMESPACE);
        }
        return context.getParent()
            .map(parentContext -> parentContext.getStore(NAMESPACE))
            .orElseGet(() -> context.getStore(NAMESPACE));
    }

    private static String classExecutionId(ExtensionContext context)
    {
        if (context.getTestMethod().isEmpty())
        {
            return context.getUniqueId();
        }
        return context.getParent()
            .map(ExtensionContext::getUniqueId)
            .orElseGet(context::getUniqueId);
    }

    private static void maybeWriteDiagnostics(ExtensionContext context)
    {
        try
        {
            final DiagnosticsMode mode = diagnosticsMode();
            if (mode == DiagnosticsMode.OFF)
            {
                return;
            }

            final @Nullable Throwable failure = context.getExecutionException().orElse(null);
            if (!shouldWriteBundle(mode, failure))
            {
                return;
            }

            final @Nullable ILightkeeperFramework framework = findExistingFramework(context);
            if (framework == null)
            {
                return;
            }

            FailureDiagnosticsWriter.write(
                framework,
                diagnosticsDirectory(),
                context.getRequiredTestClass().getSimpleName(),
                context.getRequiredTestMethod().getName(),
                failure
            );
        }
        catch (RuntimeException exception)
        {
            LOG.log(
                System.Logger.Level.WARNING,
                "LK_DIAGNOSTICS: Skipping the diagnostics bundle because of an unexpected error.",
                exception
            );
        }
    }

    static boolean shouldWriteBundle(DiagnosticsMode mode, @Nullable Throwable failure)
    {
        if (mode == DiagnosticsMode.ALWAYS)
        {
            return true;
        }
        if (mode == DiagnosticsMode.OFF)
        {
            return false;
        }
        return failure != null && !(failure instanceof org.opentest4j.TestAbortedException);
    }

    private static @Nullable ILightkeeperFramework findExistingFramework(ExtensionContext context)
    {
        if (isFreshServerMethod(context))
        {
            return getMethodStore(context).get(KEY_METHOD_FRAMEWORK, ILightkeeperFramework.class);
        }
        final ILightkeeperFramework methodFramework = getMethodStore(context).get(
            KEY_METHOD_FRAMEWORK,
            ILightkeeperFramework.class
        );
        if (methodFramework != null)
        {
            return methodFramework;
        }
        return getClassStore(context).get(KEY_SHARED_FRAMEWORK, ILightkeeperFramework.class);
    }

    static DiagnosticsMode diagnosticsMode()
    {
        final String configuredMode = System.getProperty("lightkeeper.diagnostics", "on-failure").trim();
        return switch (configuredMode.toLowerCase(Locale.ROOT))
        {
            // An empty value (e.g. a bare -Dlightkeeper.diagnostics=) means "use the default".
            case "", "on-failure" -> DiagnosticsMode.ON_FAILURE;
            case "always" -> DiagnosticsMode.ALWAYS;
            case "off" -> DiagnosticsMode.OFF;
            default -> throw new IllegalStateException(
                ("Unknown value '%s' for system property 'lightkeeper.diagnostics'; expected 'on-failure', "
                    + "'always', or 'off'.").formatted(configuredMode));
        };
    }

    private static Path diagnosticsDirectory()
    {
        return Path.of(System.getProperty("lightkeeper.diagnosticsDirectory", "target/lightkeeper-reports"));
    }

    /**
     * When the extension captures a diagnostics bundle.
     */
    enum DiagnosticsMode
    {
        /**
         * Never write bundles.
         */
        OFF,

        /**
         * Write a bundle only for failed tests (default).
         */
        ON_FAILURE,

        /**
         * Write a bundle for every test, passed or failed.
         */
        ALWAYS,
    }
}
