package nl.pim16aap2.lightkeeper.maven.test;

import nl.pim16aap2.lightkeeper.framework.FreshServer;
import nl.pim16aap2.lightkeeper.framework.ILightkeeperFramework;
import nl.pim16aap2.lightkeeper.framework.LightkeeperExtension;
import nl.pim16aap2.lightkeeper.framework.PlayerHandle;
import nl.pim16aap2.lightkeeper.framework.ReusableServer;
import nl.pim16aap2.lightkeeper.protocol.CommandSource;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.junit.platform.engine.DiscoverySelector;
import org.junit.platform.engine.discovery.DiscoverySelectors;
import org.junit.platform.launcher.LauncherDiscoveryRequest;
import org.junit.platform.launcher.core.LauncherDiscoveryRequestBuilder;
import org.junit.platform.launcher.core.LauncherFactory;
import org.junit.platform.launcher.listeners.SummaryGeneratingListener;
import org.junit.platform.launcher.listeners.TestExecutionSummary;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Comparator;
import java.util.Objects;
import java.util.stream.Stream;

import static nl.pim16aap2.lightkeeper.framework.assertions.LightkeeperAssertions.assertThat;
import static nl.pim16aap2.lightkeeper.framework.assertions.LightkeeperAssertions.eventually;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * End-to-end verification of {@link ReusableServer} across multiple test classes in a single JUnit launch.
 *
 * <p>Uses an embedded JUnit Platform launch so all fixture classes stay together regardless of CI IT sharding and so
 * post-launch root-store shutdown (session deletion on success vs preservation on failure) is directly observable.
 */
class LightkeeperReusableServerIT
{
    private static final String PROVOKED_WARNING_MARKER = "LK_TEST_ERROR provoked warning";
    private static final String PROBE_PERMISSION = "lightkeeper.reusable.probe";

    private static volatile @Nullable ILightkeeperFramework firstReusableFramework;
    private static volatile @Nullable Path firstReusableServerDirectory;
    private static volatile @Nullable PlayerHandle classScopedPlayer;
    private static volatile @Nullable PlayerHandle methodOnePlayer;
    private static volatile @Nullable ILightkeeperFramework secondReusableFramework;
    private static volatile @Nullable ILightkeeperFramework isolatedClassFramework;
    private static volatile @Nullable Path isolatedClassServerDirectory;
    private static volatile @Nullable Path failingReusableServerDirectory;

    @Test
    void reusableServer_shouldShareProcessCleanScopesIsolateFreshMethodAndDeleteSessionOnSuccess()
    {
        // setup
        resetState();

        // execute
        final TestExecutionSummary summary = executeClasses(
            ReusableFirstFixture.class,
            IsolatedClassFixture.class,
            ReusableSecondFixture.class
        );

        // verify — every fixture test passed, shared classes used one server, unannotated class stayed isolated,
        // and the launch-scoped reusable session directory was cleaned up after the launch closed
        assertThat(summary.getTotalFailureCount())
            .as("Embedded reusable-server launch failures: %s", summary.getFailures())
            .isZero();
        assertThat(summary.getTestsSucceededCount()).isEqualTo(5L);
        assertThat(firstReusableFramework).isNotNull();
        assertThat(secondReusableFramework).isSameAs(firstReusableFramework);
        assertThat(isolatedClassFramework)
            .isNotNull()
            .isNotSameAs(firstReusableFramework);
        assertThat(firstReusableServerDirectory).isNotNull();
        assertThat(isolatedClassServerDirectory)
            .isNotNull()
            .isNotEqualTo(firstReusableServerDirectory);
        assertThat(Objects.requireNonNull(firstReusableServerDirectory)).doesNotExist();
    }

    @Test
    void reusableServer_shouldWriteDiagnosticsAndPreserveSessionOnFailure(@TempDir Path reportsRoot)
        throws IOException
    {
        // setup
        resetState();
        final String previousMode = System.getProperty("lightkeeper.diagnostics");
        final String previousDirectory = System.getProperty("lightkeeper.diagnosticsDirectory");
        System.setProperty("lightkeeper.diagnostics", "on-failure");
        System.setProperty("lightkeeper.diagnosticsDirectory", reportsRoot.toString());

        // execute
        final TestExecutionSummary summary;
        try
        {
            summary = executeClasses(ReusableFailingFixture.class);
        }
        finally
        {
            restoreProperty("lightkeeper.diagnostics", previousMode);
            restoreProperty("lightkeeper.diagnosticsDirectory", previousDirectory);
        }

        // verify — failure wrote a diagnostics bundle and preserved the reusable session directory on disk
        try
        {
            assertThat(summary.getTestsFailedCount()).isEqualTo(1L);
            assertThat(summary.getTestsSucceededCount()).isZero();
            assertThat(failingReusableServerDirectory).isNotNull();
            assertThat(Objects.requireNonNull(failingReusableServerDirectory)).isDirectory();

            final Path classReportDir = reportsRoot.resolve(ReusableFailingFixture.class.getSimpleName());
            assertThat(classReportDir).isDirectory();
            final Path bundleDirectory;
            try (Stream<Path> bundles = Files.list(classReportDir))
            {
                bundleDirectory = bundles
                    .max(Comparator.comparing(path -> path.getFileName().toString()))
                    .orElseThrow(() -> new AssertionError("No diagnostics bundle written under " + classReportDir));
            }
            assertThat(Files.readString(bundleDirectory.resolve("outcome.txt")))
                .contains("outcome: FAILED")
                .contains("reusable failure diagnostics check");
            assertThat(bundleDirectory.resolve("server-errors.txt")).exists();
            assertThat(Files.readString(bundleDirectory.resolve("server-output.log"))).contains("Done");
        }
        finally
        {
            final Path preservedServerDir = failingReusableServerDirectory;
            if (preservedServerDir != null && preservedServerDir.getParent() != null)
            {
                deleteRecursivelyBestEffort(preservedServerDir.getParent());
            }
        }
    }

    private static void resetState()
    {
        firstReusableFramework = null;
        firstReusableServerDirectory = null;
        classScopedPlayer = null;
        methodOnePlayer = null;
        secondReusableFramework = null;
        isolatedClassFramework = null;
        isolatedClassServerDirectory = null;
        failingReusableServerDirectory = null;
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

    private static void deleteRecursivelyBestEffort(Path directory)
    {
        if (!Files.exists(directory))
        {
            return;
        }
        try (Stream<Path> paths = Files.walk(directory))
        {
            for (final Path path : paths.sorted(Comparator.reverseOrder()).toList())
            {
                Files.deleteIfExists(path);
            }
        }
        catch (IOException ignored)
        {
            // Best-effort cleanup of test-created preserved session directory under target/.
        }
    }

    @ReusableServer
    @ExtendWith(LightkeeperExtension.class)
    @TestMethodOrder(MethodOrderer.OrderAnnotation.class)
    static class ReusableFirstFixture
    {
        @BeforeAll
        static void beforeAll(ILightkeeperFramework framework)
        {
            firstReusableFramework = framework;
            firstReusableServerDirectory = framework.server().directory();
            final PlayerHandle classPlayer = framework.bots().join("lkreusecls", framework.worlds().main());
            classPlayer.permissions().grant(PROBE_PERMISSION);
            classScopedPlayer = classPlayer;
        }

        @Test
        @Order(1)
        void firstReusableMethod_shouldUseSharedServerAndProvokeWarning(ILightkeeperFramework framework)
        {
            // verify — class-scoped player from @BeforeAll is active on the shared server
            assertThat(framework).isSameAs(firstReusableFramework);
            assertThat(Objects.requireNonNull(classScopedPlayer).permissions().has(PROBE_PERMISSION)).isTrue();

            // execute — spawn a method-scoped player and provoke a warning to verify afterEach cleanup
            final PlayerHandle methodPlayer = framework.bots().join("lkreusem1", framework.worlds().main());
            methodPlayer.permissions().grant(PROBE_PERMISSION);
            methodOnePlayer = methodPlayer;
            assertThat(methodPlayer.permissions().has(PROBE_PERMISSION)).isTrue();

            framework.server().executeCommand(CommandSource.CONSOLE, "lktesterror warning");
            eventually(Duration.ofSeconds(15), () ->
                assertThat(framework.server().errors().getCaptured())
                    .anyMatch(error -> error.message().contains(PROVOKED_WARNING_MARKER)));
        }

        @Test
        @Order(2)
        @FreshServer
        void freshMethodInsideReusableClass_shouldGetIsolatedServerWithoutStoppingReusableServer(
            ILightkeeperFramework framework)
        {
            // verify — completely separate framework and session directory; same player name can join cleanly
            assertThat(framework).isNotSameAs(firstReusableFramework);
            assertThat(framework.server().directory()).isNotEqualTo(firstReusableServerDirectory);
            assertThat(framework.worlds().main()).hasNonBlankName();
            final PlayerHandle freshPlayer = framework.bots().join("lkreusecls", framework.worlds().main());
            assertThat(freshPlayer.permissions().has(PROBE_PERMISSION)).isFalse();
        }

        @Test
        @Order(3)
        void thirdMethod_shouldContinueUsingOriginalReusableServerWithCleanMethodState(
            ILightkeeperFramework framework)
        {
            // verify — reusable server survived the @FreshServer method, kept @BeforeAll player, removed method player
            // and cleared captured errors
            assertThat(framework).isSameAs(firstReusableFramework);
            assertThat(framework.server().directory()).isEqualTo(firstReusableServerDirectory);
            assertThat(Objects.requireNonNull(classScopedPlayer).permissions().has(PROBE_PERMISSION)).isTrue();
            assertThatThrownBy(() -> Objects.requireNonNull(methodOnePlayer).permissions().has(PROBE_PERMISSION))
                .isInstanceOf(RuntimeException.class);
            assertThat(framework.server().errors().getCaptured())
                .noneMatch(error -> error.message().contains(PROVOKED_WARNING_MARKER));
        }
    }

    @ReusableServer
    @ExtendWith(LightkeeperExtension.class)
    static class ReusableSecondFixture
    {
        @Test
        void secondReusableClass_shouldReuseServerWithCleanedUpClassPlayersAndErrors(ILightkeeperFramework framework)
        {
            // setup
            secondReusableFramework = framework;

            // verify — same running server, but previous class's @BeforeAll player was removed in afterAll
            assertThat(framework).isSameAs(firstReusableFramework);
            assertThat(framework.server().directory()).isEqualTo(firstReusableServerDirectory);
            assertThatThrownBy(() -> Objects.requireNonNull(classScopedPlayer).permissions().has(PROBE_PERMISSION))
                .isInstanceOf(RuntimeException.class);
            assertThatThrownBy(() -> Objects.requireNonNull(methodOnePlayer).permissions().has(PROBE_PERMISSION))
                .isInstanceOf(RuntimeException.class);
            assertThat(framework).hasNoServerErrors();
        }
    }

    @ExtendWith(LightkeeperExtension.class)
    static class IsolatedClassFixture
    {
        @Test
        void unannotatedClass_shouldRemainIsolatedFromReusableServer(ILightkeeperFramework framework)
        {
            // setup
            isolatedClassFramework = framework;
            isolatedClassServerDirectory = framework.server().directory();

            // verify
            assertThat(framework).isNotSameAs(firstReusableFramework);
            assertThat(framework.server().directory()).isNotEqualTo(firstReusableServerDirectory);
            assertThat(framework.worlds().main()).hasNonBlankName();
        }
    }

    @ReusableServer
    @ExtendWith(LightkeeperExtension.class)
    static class ReusableFailingFixture
    {
        @Test
        void failingTest_shouldTriggerDiagnosticsAndSessionPreservation(ILightkeeperFramework framework)
        {
            failingReusableServerDirectory = framework.server().directory();
            assertThat(framework.worlds().main()).hasNonBlankName();
            throw new AssertionError("reusable failure diagnostics check");
        }
    }
}
