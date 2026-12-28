package nl.pim16aap2.lightkeeper.framework;

import nl.pim16aap2.lightkeeper.framework.internal.ExplicitManifestSnapshot;
import nl.pim16aap2.lightkeeper.framework.internal.RuntimePreparation;
import nl.pim16aap2.lightkeeper.provisioning.session.ServerSession;
import nl.pim16aap2.lightkeeper.runtime.MavenBuildContext;
import nl.pim16aap2.lightkeeper.runtime.ModuleTestPlan;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.io.TempDir;
import org.junit.platform.engine.DiscoverySelector;
import org.junit.platform.engine.discovery.DiscoverySelectors;
import org.junit.platform.launcher.LauncherDiscoveryRequest;
import org.junit.platform.launcher.core.LauncherDiscoveryRequestBuilder;
import org.junit.platform.launcher.core.LauncherFactory;
import org.junit.platform.launcher.listeners.SummaryGeneratingListener;
import org.junit.platform.launcher.listeners.TestExecutionSummary;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class LightkeeperExtensionLifecycleTest
{
    private static @Nullable FakeRuntimeHarness harness;

    @BeforeEach
    void resetHarness()
    {
        harness = null;
    }

    @Test
    void reusableServer_shouldShareOneProcessAcrossCompatibleClassesAndIsolateUnannotatedClass()
    {
        // setup
        final FakeRuntimeHarness currentHarness = new FakeRuntimeHarness(Path.of("/tmp/manifest-a.json"), null);
        harness = currentHarness;

        // execute
        final TestExecutionSummary summary = executeClasses(
            ReusableAlphaFixture.class,
            IsolatedFixture.class,
            ReusableBetaFixture.class
        );

        // verify
        assertThat(summary.getTotalFailureCount()).isZero();
        assertThat(summary.getTestsSucceededCount()).isEqualTo(3L);
        assertThat(currentHarness.observedFrameworks("ReusableAlphaFixture")).hasSize(1);
        assertThat(currentHarness.observedFrameworks("ReusableBetaFixture")).hasSize(1);
        assertThat(currentHarness.observedFrameworks("IsolatedFixture")).hasSize(1);

        final ILightkeeperFramework alphaFramework = currentHarness.observedFrameworks("ReusableAlphaFixture").get(0);
        final ILightkeeperFramework betaFramework = currentHarness.observedFrameworks("ReusableBetaFixture").get(0);
        final ILightkeeperFramework isolatedFramework = currentHarness.observedFrameworks("IsolatedFixture").get(0);

        assertThat(alphaFramework).isSameAs(betaFramework);
        assertThat(isolatedFramework).isNotSameAs(alphaFramework);
        assertThat(currentHarness.startedManifests).hasSize(2);
        verify(alphaFramework, times(1)).close();
        verify(isolatedFramework, times(1)).close();
        assertThat(currentHarness.createdSessions).hasSize(1);
        verify(currentHarness.createdSessions.get(0), never()).preserve();
        verify(currentHarness.createdSessions.get(0), times(1)).close();
    }

    @Test
    void reusableServer_shouldSeparateDifferentModuleExecutionKeys()
    {
        // setup
        final ModuleTestPlan modulePlan = modulePlan(Path.of("/tmp/lk-module"));
        final FakeRuntimeHarness currentHarness = new FakeRuntimeHarness(null, modulePlan);
        harness = currentHarness;

        // execute
        final String previousExecutionId = System.getProperty("lightkeeper.executionId");
        try
        {
            System.setProperty("lightkeeper.executionId", "paper");
            final TestExecutionSummary paperSummary = executeClasses(ReusableAlphaFixture.class);
            System.setProperty("lightkeeper.executionId", "spigot");
            final TestExecutionSummary spigotSummary = executeClasses(ReusableBetaFixture.class);

            // verify
            assertThat(paperSummary.getTotalFailureCount()).isZero();
            assertThat(spigotSummary.getTotalFailureCount()).isZero();
            assertThat(currentHarness.observedFrameworks("ReusableAlphaFixture").get(0))
                .isNotSameAs(currentHarness.observedFrameworks("ReusableBetaFixture").get(0));
            assertThat(currentHarness.createdSessions).hasSize(2);
            for (final ServerSession session : currentHarness.createdSessions)
            {
                verify(session, never()).preserve();
                verify(session, times(1)).close();
            }
        }
        finally
        {
            restoreProperty("lightkeeper.executionId", previousExecutionId);
        }
    }

    @Test
    void freshServerMethodInsideReusableClass_shouldUseIsolatedSessionWithoutStoppingReusableServer()
    {
        // setup
        final FakeRuntimeHarness currentHarness = new FakeRuntimeHarness(Path.of("/tmp/manifest-fresh.json"), null);
        harness = currentHarness;

        // execute
        final TestExecutionSummary summary = executeClasses(ReusableWithFreshMethodFixture.class);

        // verify
        assertThat(summary.getTotalFailureCount()).isZero();
        assertThat(summary.getTestsSucceededCount()).isEqualTo(3L);
        final List<ILightkeeperFramework> observed =
            currentHarness.observedFrameworks("ReusableWithFreshMethodFixture");
        assertThat(observed).hasSize(3);
        assertThat(observed.get(0)).isSameAs(observed.get(2));
        assertThat(observed.get(1)).isNotSameAs(observed.get(0));
        assertThat(currentHarness.createdSessions).hasSize(2);
        verify(observed.get(1), times(1)).close();
        verify(observed.get(0), times(1)).close();
        verify(currentHarness.createdSessions.get(0), never()).preserve();
        verify(currentHarness.createdSessions.get(0), times(1)).close();
        verify(currentHarness.createdSessions.get(1), never()).preserve();
        verify(currentHarness.createdSessions.get(1), times(1)).close();
    }

    @Test
    void freshServerMethodFailureInsideReusableClass_shouldPreserveOnlyMethodSession(@TempDir Path reports)
    {
        // setup
        final FakeRuntimeHarness currentHarness = new FakeRuntimeHarness(Path.of("/tmp/manifest-fail.json"), null);
        harness = currentHarness;
        final String previousDir = System.getProperty("lightkeeper.diagnosticsDirectory");
        System.setProperty("lightkeeper.diagnosticsDirectory", reports.toString());

        // execute
        final TestExecutionSummary summary;
        try
        {
            summary = executeClasses(ReusableWithFailingFreshMethodFixture.class);
        }
        finally
        {
            restoreProperty("lightkeeper.diagnosticsDirectory", previousDir);
        }

        // verify
        assertThat(summary.getTestsSucceededCount()).isEqualTo(2L);
        assertThat(summary.getTestsFailedCount()).isEqualTo(1L);
        assertThat(currentHarness.createdSessions).hasSize(2);
        final ServerSession reusableSession = currentHarness.createdSessions.get(0);
        final ServerSession freshMethodSession = currentHarness.createdSessions.get(1);
        verify(reusableSession, never()).preserve();
        verify(reusableSession, times(1)).close();
        verify(freshMethodSession, times(1)).preserve();
        verify(freshMethodSession, times(1)).close();
    }

    @Test
    void failureInReusableServerClass_shouldWriteDiagnosticsPreserveSessionAndKeepServerReusable(@TempDir Path reports)
        throws Exception
    {
        // setup
        final FakeRuntimeHarness currentHarness = new FakeRuntimeHarness(Path.of("/tmp/manifest-diag.json"), null);
        harness = currentHarness;
        final String previousMode = System.getProperty("lightkeeper.diagnostics");
        final String previousDir = System.getProperty("lightkeeper.diagnosticsDirectory");
        System.setProperty("lightkeeper.diagnostics", "on-failure");
        System.setProperty("lightkeeper.diagnosticsDirectory", reports.toString());

        // execute
        final TestExecutionSummary summary;
        try
        {
            summary = executeClasses(ReusableFailingMethodFixture.class, ReusableBetaFixture.class);
        }
        finally
        {
            restoreProperty("lightkeeper.diagnostics", previousMode);
            restoreProperty("lightkeeper.diagnosticsDirectory", previousDir);
        }

        // verify
        assertThat(summary.getTestsFailedCount()).isEqualTo(1L);
        assertThat(summary.getTestsSucceededCount()).isEqualTo(1L);
        final ILightkeeperFramework failingFramework =
            currentHarness.observedFrameworks("ReusableFailingMethodFixture").get(0);
        final ILightkeeperFramework betaFramework =
            currentHarness.observedFrameworks("ReusableBetaFixture").get(0);
        assertThat(betaFramework).isSameAs(failingFramework);
        assertThat(currentHarness.createdSessions).hasSize(1);
        verify(currentHarness.createdSessions.get(0), times(1)).preserve();
        verify(currentHarness.createdSessions.get(0), times(1)).close();

        final Path classReportDirectory = reports.resolve("ReusableFailingMethodFixture");
        assertThat(classReportDirectory).isDirectory();
        try (Stream<Path> bundles = Files.list(classReportDirectory))
        {
            final List<Path> bundleDirectories = bundles.toList();
            assertThat(bundleDirectories).hasSize(1);
            assertThat(Files.readString(bundleDirectories.get(0).resolve("outcome.txt")))
                .contains("outcome: FAILED")
                .contains("intentional reusable failure");
        }
    }

    @Test
    void reusableServerWithOnlyFreshMethods_shouldNeverBootReusableServer()
    {
        // setup
        final FakeRuntimeHarness currentHarness = new FakeRuntimeHarness(Path.of("/tmp/manifest-only-fresh.json"), null);
        harness = currentHarness;

        // execute
        final TestExecutionSummary summary = executeClasses(ReusableOnlyFreshMethodFixture.class);

        // verify
        assertThat(summary.getTotalFailureCount()).isZero();
        assertThat(summary.getTestsSucceededCount()).isEqualTo(1L);
        assertThat(currentHarness.createdSessions).hasSize(1);
        verify(currentHarness.createdSessions.get(0), never()).preserve();
        verify(currentHarness.createdSessions.get(0), times(1)).close();
    }

    @Test
    void nestedClassInsideReusableOuterClass_shouldReuseOuterServer()
    {
        // setup
        final FakeRuntimeHarness currentHarness = new FakeRuntimeHarness(Path.of("/tmp/manifest-nested.json"), null);
        harness = currentHarness;

        // execute
        final TestExecutionSummary summary = executeClasses(ReusableOuterWithNestedFixture.class);

        // verify
        assertThat(summary.getTotalFailureCount()).isZero();
        assertThat(summary.getTestsSucceededCount()).isEqualTo(2L);
        assertThat(currentHarness.createdSessions).hasSize(1);
        assertThat(currentHarness.observedFrameworks("ReusableOuterWithNestedFixture").get(0))
            .isSameAs(currentHarness.observedFrameworks("NestedReusableFixture").get(0));
    }

    @Test
    void freshServerStartupFailureInsideReusableClass_shouldNeitherPreserveReusableSessionNorWriteReusableDiagnostics(
        @TempDir Path reports)
    {
        // setup
        final FakeRuntimeHarness currentHarness = new FakeRuntimeHarness(Path.of("/tmp/manifest-boot-fail.json"), null);
        currentHarness.failOnStartCall = 2;
        harness = currentHarness;
        final String previousMode = System.getProperty("lightkeeper.diagnostics");
        final String previousDir = System.getProperty("lightkeeper.diagnosticsDirectory");
        System.setProperty("lightkeeper.diagnostics", "on-failure");
        System.setProperty("lightkeeper.diagnosticsDirectory", reports.toString());

        // execute
        final TestExecutionSummary summary;
        try
        {
            summary = executeClasses(ReusableWithFreshMethodFixture.class);
        }
        finally
        {
            restoreProperty("lightkeeper.diagnostics", previousMode);
            restoreProperty("lightkeeper.diagnosticsDirectory", previousDir);
        }

        // verify
        assertThat(summary.getTestsSucceededCount()).isEqualTo(2L);
        assertThat(summary.getTestsFailedCount()).isEqualTo(1L);
        assertThat(currentHarness.createdSessions).hasSize(2);
        verify(currentHarness.createdSessions.get(0), never()).preserve();
        verify(currentHarness.createdSessions.get(0), times(1)).close();
        verify(currentHarness.createdSessions.get(1), times(1)).preserve();
        verify(currentHarness.createdSessions.get(1), times(1)).close();
        assertThat(reports.resolve("ReusableWithFreshMethodFixture")).doesNotExist();
    }

    @Test
    void beforeAllInjectionOnReusableServer_shouldShareFrameworkWithMethodsAndNextClass()
    {
        // setup
        final FakeRuntimeHarness currentHarness = new FakeRuntimeHarness(Path.of("/tmp/manifest-beforeall.json"), null);
        harness = currentHarness;

        // execute
        final TestExecutionSummary summary = executeClasses(
            ReusableWithBeforeAllFixture.class,
            ReusableBetaFixture.class
        );

        // verify
        assertThat(summary.getTotalFailureCount()).isZero();
        assertThat(summary.getTestsSucceededCount()).isEqualTo(2L);
        final List<ILightkeeperFramework> beforeAllObserved =
            currentHarness.observedFrameworks("ReusableWithBeforeAllFixture");
        assertThat(beforeAllObserved).hasSize(2);
        assertThat(beforeAllObserved.get(0)).isSameAs(beforeAllObserved.get(1));
        assertThat(beforeAllObserved.get(0))
            .isSameAs(currentHarness.observedFrameworks("ReusableBetaFixture").get(0));
        assertThat(currentHarness.createdSessions).hasSize(1);
    }

    @Test
    void ordinaryClassWithFreshMethod_shouldKeepSameClassSessionAcrossProcessRestart()
    {
        // setup
        final ModuleTestPlan modulePlan = modulePlan(Path.of("/tmp/lk-ordinary-module"));
        final FakeRuntimeHarness currentHarness = new FakeRuntimeHarness(null, modulePlan);
        harness = currentHarness;

        // execute
        final TestExecutionSummary summary = executeClasses(OrdinaryWithFreshMethodFixture.class);

        // verify
        assertThat(summary.getTotalFailureCount()).isZero();
        assertThat(summary.getTestsSucceededCount()).isEqualTo(2L);
        assertThat(currentHarness.createdSessions).hasSize(1);
        final List<ILightkeeperFramework> observed =
            currentHarness.observedFrameworks("OrdinaryWithFreshMethodFixture");
        assertThat(observed).hasSize(2);
        assertThat(observed.get(0)).isNotSameAs(observed.get(1));
        verify(observed.get(0), times(1)).close();
        verify(observed.get(1), times(1)).close();
        verify(currentHarness.createdSessions.get(0), never()).preserve();
        verify(currentHarness.createdSessions.get(0), times(1)).close();
    }

    private static TestExecutionSummary executeClasses(Class<?>... testClasses)
    {
        final DiscoverySelector[] selectors = Stream.of(testClasses)
            .map(DiscoverySelectors::selectClass)
            .toArray(DiscoverySelector[]::new);
        final LauncherDiscoveryRequest request = LauncherDiscoveryRequestBuilder.request()
            .selectors(selectors)
            .build();
        final SummaryGeneratingListener listener = new SummaryGeneratingListener();
        LauncherFactory.create().execute(request, listener);
        return listener.getSummary();
    }

    private static ModuleTestPlan modulePlan(Path moduleDirectory)
    {
        return new ModuleTestPlan(
            ModuleTestPlan.SCHEMA_VERSION,
            moduleDirectory.toString(),
            moduleDirectory.resolve("pom.xml").toString(),
            moduleDirectory.resolve("pom.xml").toString(),
            moduleDirectory.resolve("target/test-classes").toString(),
            List.of("paper", "spigot"),
            "paper",
            new MavenBuildContext(
                "mvn",
                System.getProperty("java.home"),
                List.of(),
                List.of(),
                Map.of(),
                null,
                null,
                null,
                null
            )
        );
    }

    private static void restoreProperty(String key, @Nullable String previousValue)
    {
        if (previousValue == null)
        {
            System.clearProperty(key);
        }
        else
        {
            System.setProperty(key, previousValue);
        }
    }

    private static FakeRuntimeHarness activeHarness()
    {
        final FakeRuntimeHarness current = harness;
        if (current == null)
        {
            throw new IllegalStateException("Test harness is not initialized.");
        }
        return current;
    }

    private static LightkeeperExtension createTestExtension()
    {
        return new LightkeeperExtension(new ExtensionRuntimeCoordinator.IExtensionRuntimeSupport()
        {
            @Override
            public LightkeeperRuntimeResolver.ResolvedRuntime resolveRuntime(Class<?> testClass)
            {
                return activeHarness().resolve();
            }

            @Override
            public ILightkeeperFramework startFramework(Path manifestPath)
            {
                return activeHarness().start(manifestPath);
            }

            @Override
            public ServerSession createModuleSession(RuntimePreparation preparation)
            {
                return activeHarness().newSession("module");
            }

            @Override
            public ServerSession createExplicitManifestSession(ExplicitManifestSnapshot snapshot)
            {
                return activeHarness().newSession("explicit");
            }
        });
    }

    private static final class FakeRuntimeHarness
    {
        private final @Nullable Path explicitManifest;
        private final @Nullable ModuleTestPlan modulePlan;
        private final AtomicInteger sessionCounter = new AtomicInteger();
        private final AtomicInteger startCounter = new AtomicInteger();
        private int failOnStartCall = -1;
        private final List<Path> startedManifests = new CopyOnWriteArrayList<>();
        private final List<ServerSession> createdSessions = new CopyOnWriteArrayList<>();
        private final List<Observation> observations = new CopyOnWriteArrayList<>();

        private FakeRuntimeHarness(@Nullable Path explicitManifest, @Nullable ModuleTestPlan modulePlan)
        {
            this.explicitManifest = explicitManifest;
            this.modulePlan = modulePlan;
        }

        private LightkeeperRuntimeResolver.ResolvedRuntime resolve()
        {
            return new LightkeeperRuntimeResolver.ResolvedRuntime(explicitManifest, modulePlan);
        }

        private ServerSession newSession(String kind)
        {
            final int id = sessionCounter.incrementAndGet();
            final ServerSession session = mock(ServerSession.class);
            when(session.manifestPath()).thenReturn(Path.of("/tmp/fake-session-" + kind + "-" + id + ".json"));
            createdSessions.add(session);
            return session;
        }

        private ILightkeeperFramework start(Path manifestPath)
        {
            if (startCounter.incrementAndGet() == failOnStartCall)
            {
                throw new IllegalStateException("simulated fresh server startup failure");
            }
            startedManifests.add(manifestPath);
            final ILightkeeperFramework framework = mock(ILightkeeperFramework.class);
            final IServerControl serverControl = mock(IServerControl.class);
            final ServerErrorsHandle errorsHandle = mock(ServerErrorsHandle.class);
            when(framework.server()).thenReturn(serverControl);
            when(serverControl.errors()).thenReturn(errorsHandle);
            when(errorsHandle.getCaptured()).thenReturn(List.of());
            when(serverControl.output()).thenReturn(List.of("Done (1.0s)! For help, type \"help\""));
            return framework;
        }

        private void record(String fixtureName, ILightkeeperFramework framework)
        {
            observations.add(new Observation(fixtureName, framework));
        }

        private List<ILightkeeperFramework> observedFrameworks(String fixtureName)
        {
            final List<ILightkeeperFramework> result = new ArrayList<>();
            for (final Observation observation : observations)
            {
                if (observation.fixtureName().equals(fixtureName))
                {
                    result.add(observation.framework());
                }
            }
            return result;
        }

        private record Observation(String fixtureName, ILightkeeperFramework framework)
        {
        }
    }

    @ReusableServer
    static class ReusableAlphaFixture
    {
        @RegisterExtension
        static final LightkeeperExtension EXTENSION = createTestExtension();

        @Test
        void alpha(ILightkeeperFramework framework)
        {
            activeHarness().record("ReusableAlphaFixture", framework);
        }
    }

    @ReusableServer
    static class ReusableBetaFixture
    {
        @RegisterExtension
        static final LightkeeperExtension EXTENSION = createTestExtension();

        @Test
        void beta(ILightkeeperFramework framework)
        {
            activeHarness().record("ReusableBetaFixture", framework);
        }
    }

    static class IsolatedFixture
    {
        @RegisterExtension
        static final LightkeeperExtension EXTENSION = createTestExtension();

        @Test
        void isolated(ILightkeeperFramework framework)
        {
            activeHarness().record("IsolatedFixture", framework);
        }
    }

    @ReusableServer
    @TestMethodOrder(MethodOrderer.OrderAnnotation.class)
    static class ReusableWithFreshMethodFixture
    {
        @RegisterExtension
        static final LightkeeperExtension EXTENSION = createTestExtension();

        @Test
        @Order(1)
        void firstReusable(ILightkeeperFramework framework)
        {
            activeHarness().record("ReusableWithFreshMethodFixture", framework);
        }

        @Test
        @Order(2)
        @FreshServer
        void isolatedFresh(ILightkeeperFramework framework)
        {
            activeHarness().record("ReusableWithFreshMethodFixture", framework);
        }

        @Test
        @Order(3)
        void secondReusable(ILightkeeperFramework framework)
        {
            activeHarness().record("ReusableWithFreshMethodFixture", framework);
        }
    }

    @ReusableServer
    @TestMethodOrder(MethodOrderer.OrderAnnotation.class)
    static class ReusableWithFailingFreshMethodFixture
    {
        @RegisterExtension
        static final LightkeeperExtension EXTENSION = createTestExtension();

        @Test
        @Order(1)
        void passingReusableBefore(ILightkeeperFramework framework)
        {
            activeHarness().record("ReusableWithFailingFreshMethodFixture", framework);
        }

        @Test
        @Order(2)
        @FreshServer
        void failingFreshMethod(ILightkeeperFramework framework)
        {
            activeHarness().record("ReusableWithFailingFreshMethodFixture", framework);
            throw new AssertionError("fresh method failure");
        }

        @Test
        @Order(3)
        void passingReusableAfter(ILightkeeperFramework framework)
        {
            activeHarness().record("ReusableWithFailingFreshMethodFixture", framework);
        }
    }

    @ReusableServer
    static class ReusableFailingMethodFixture
    {
        @RegisterExtension
        static final LightkeeperExtension EXTENSION = createTestExtension();

        @Test
        void failingReusable(ILightkeeperFramework framework)
        {
            activeHarness().record("ReusableFailingMethodFixture", framework);
            throw new AssertionError("intentional reusable failure");
        }
    }

    @ReusableServer
    static class ReusableOnlyFreshMethodFixture
    {
        @RegisterExtension
        static final LightkeeperExtension EXTENSION = createTestExtension();

        @Test
        @FreshServer
        void onlyFresh(ILightkeeperFramework framework)
        {
            activeHarness().record("ReusableOnlyFreshMethodFixture", framework);
        }
    }

    @ReusableServer
    static class ReusableOuterWithNestedFixture
    {
        @RegisterExtension
        static final LightkeeperExtension EXTENSION = createTestExtension();

        @Test
        void outer(ILightkeeperFramework framework)
        {
            activeHarness().record("ReusableOuterWithNestedFixture", framework);
        }

        @Nested
        class NestedReusableFixture
        {
            @Test
            void inner(ILightkeeperFramework framework)
            {
                activeHarness().record("NestedReusableFixture", framework);
            }
        }
    }

    @ReusableServer
    static class ReusableWithBeforeAllFixture
    {
        @RegisterExtension
        static final LightkeeperExtension EXTENSION = createTestExtension();

        @BeforeAll
        static void beforeAll(ILightkeeperFramework framework)
        {
            activeHarness().record("ReusableWithBeforeAllFixture", framework);
        }

        @Test
        void test(ILightkeeperFramework framework)
        {
            activeHarness().record("ReusableWithBeforeAllFixture", framework);
        }
    }

    @TestMethodOrder(MethodOrderer.OrderAnnotation.class)
    static class OrdinaryWithFreshMethodFixture
    {
        @RegisterExtension
        static final LightkeeperExtension EXTENSION = createTestExtension();

        @Test
        @Order(1)
        void ordinaryFirst(ILightkeeperFramework framework)
        {
            activeHarness().record("OrdinaryWithFreshMethodFixture", framework);
        }

        @Test
        @Order(2)
        @FreshServer
        void freshSecond(ILightkeeperFramework framework)
        {
            activeHarness().record("OrdinaryWithFreshMethodFixture", framework);
        }
    }
}
