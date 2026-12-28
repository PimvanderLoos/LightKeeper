package nl.pim16aap2.lightkeeper.maven.test;

import nl.pim16aap2.lightkeeper.framework.BlockPos;
import nl.pim16aap2.lightkeeper.framework.ILightkeeperFramework;
import nl.pim16aap2.lightkeeper.framework.LightkeeperExtension;
import nl.pim16aap2.lightkeeper.framework.LightkeeperRuntimeResolver;
import nl.pim16aap2.lightkeeper.framework.PlayerHandle;
import nl.pim16aap2.lightkeeper.framework.WorldHandle;
import nl.pim16aap2.lightkeeper.framework.internal.NativeMavenPreparation;
import nl.pim16aap2.lightkeeper.provisioning.session.ServerSnapshots;
import nl.pim16aap2.lightkeeper.runtime.EffectiveTestPlan;
import nl.pim16aap2.lightkeeper.runtime.GeneratedMetadata;
import nl.pim16aap2.lightkeeper.runtime.MavenBuildContext;
import nl.pim16aap2.lightkeeper.runtime.MavenRuntimeContext;
import nl.pim16aap2.lightkeeper.runtime.ModulePlanPaths;
import nl.pim16aap2.lightkeeper.runtime.ModuleTestPlan;
import nl.pim16aap2.lightkeeper.runtime.ProcessIdentity;
import nl.pim16aap2.lightkeeper.runtime.RuntimeManifest;
import nl.pim16aap2.lightkeeper.runtime.RuntimeManifestReader;
import nl.pim16aap2.lightkeeper.runtime.TestModuleAnchor;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.junit.platform.engine.discovery.DiscoverySelectors;
import org.junit.platform.launcher.LauncherDiscoveryRequest;
import org.junit.platform.launcher.core.LauncherDiscoveryRequestBuilder;
import org.junit.platform.launcher.core.LauncherFactory;
import org.junit.platform.launcher.listeners.SummaryGeneratingListener;
import org.junit.platform.launcher.listeners.TestExecutionSummary;

import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static nl.pim16aap2.lightkeeper.framework.assertions.LightkeeperAssertions.assertThat;

/**
 * End-to-end verification that multiple JUnit test classes using {@link LightkeeperExtension} execute safely in
 * parallel on both Paper and Spigot without port, socket, lock, or world collisions while honoring
 * {@code lightkeeper.maxConcurrentServers}.
 */
class LightkeeperParallelExecutionIT
{
    private static final String EXECUTION_ID = "parallel-it";
    private static final BlockPos SHARED_COORDINATE = new BlockPos(0, 240, 0);
    private static final AtomicReference<@Nullable ParallelRunState> CURRENT_STATE = new AtomicReference<>();

    @Test
    void parallelTestClasses_shouldRunConcurrentlyWithFullIsolationAndRespectCap(@TempDir Path tempModule)
        throws Exception
    {
        // setup
        final String manifestPathProperty = Objects.requireNonNull(
            System.getProperty(LightkeeperRuntimeResolver.RUNTIME_MANIFEST_PROPERTY),
            "Expected -Dlightkeeper.runtimeManifestPath to be set by Failsafe."
        );
        final @Nullable String previousExecutionId = System.getProperty(NativeMavenPreparation.EXECUTION_PROPERTY);
        final @Nullable String previousMaxConcurrent =
            System.getProperty(LightkeeperExtension.MAX_CONCURRENT_SERVERS_PROPERTY);
        final @Nullable String expectedServerType = System.getProperty("lightkeeper.expectedServerType");

        final RuntimeManifest originalManifest = new RuntimeManifestReader().read(Path.of(manifestPathProperty));
        // Clear inherited JaCoCo agent args for this parallel stress snapshot so concurrent server JVMs do not
        // race on lightkeeper-integration-tests/target/jacoco-classdump.
        final RuntimeManifest snapshotSourceManifest = new RuntimeManifest(
            originalManifest.serverType(),
            originalManifest.serverVersion(),
            originalManifest.paperBuildId(),
            originalManifest.cacheKey(),
            originalManifest.serverDirectory(),
            originalManifest.serverJar(),
            originalManifest.memoryMb(),
            originalManifest.udsSocketPath(),
            originalManifest.agentAuthToken(),
            originalManifest.agentJar(),
            originalManifest.agentJarSha256(),
            originalManifest.runtimeProtocolVersion(),
            originalManifest.agentCacheIdentity(),
            null,
            originalManifest.provisionedWorlds(),
            originalManifest.javaExecutablePath()
        );

        final Path canonicalModule = tempModule.toRealPath();
        final Path snapshotMetadata = ServerSnapshots.capture(
            snapshotSourceManifest,
            ModulePlanPaths.snapshotsDirectory(canonicalModule)
        );
        final Path classOutput = Path.of(
            Objects.requireNonNull(
                ParallelWorkerAlpha.class.getProtectionDomain().getCodeSource(),
                "Worker class code source is unavailable."
            ).getLocation().toURI()
        ).toRealPath();

        writeDiscoveryMetadata(canonicalModule, classOutput, snapshotSourceManifest, snapshotMetadata);

        final Path anchorFile = ModulePlanPaths.classOutputAnchor(classOutput);
        final Path anchorDirectory = Objects.requireNonNull(anchorFile.getParent());
        final ParallelRunState state = new ParallelRunState();
        CURRENT_STATE.set(state);

        // execute
        final TestExecutionSummary summary;
        try
        {
            System.clearProperty(LightkeeperRuntimeResolver.RUNTIME_MANIFEST_PROPERTY);
            System.setProperty(NativeMavenPreparation.EXECUTION_PROPERTY, EXECUTION_ID);
            System.setProperty(LightkeeperExtension.MAX_CONCURRENT_SERVERS_PROPERTY, "2");

            final LauncherDiscoveryRequest request = LauncherDiscoveryRequestBuilder.request()
                .configurationParameter("junit.jupiter.execution.parallel.enabled", "true")
                .configurationParameter("junit.jupiter.execution.parallel.mode.default", "same_thread")
                .configurationParameter("junit.jupiter.execution.parallel.mode.classes.default", "concurrent")
                .configurationParameter("junit.jupiter.execution.parallel.config.strategy", "fixed")
                .configurationParameter("junit.jupiter.execution.parallel.config.fixed.parallelism", "3")
                .selectors(
                    DiscoverySelectors.selectClass(ParallelWorkerAlpha.class),
                    DiscoverySelectors.selectClass(ParallelWorkerBeta.class),
                    DiscoverySelectors.selectClass(ParallelWorkerGamma.class)
                )
                .build();
            final SummaryGeneratingListener listener = new SummaryGeneratingListener();
            LauncherFactory.create().execute(request, listener);
            summary = listener.getSummary();
        }
        finally
        {
            CURRENT_STATE.set(null);
            restoreProperty(LightkeeperRuntimeResolver.RUNTIME_MANIFEST_PROPERTY, manifestPathProperty);
            restoreProperty(NativeMavenPreparation.EXECUTION_PROPERTY, previousExecutionId);
            restoreProperty(LightkeeperExtension.MAX_CONCURRENT_SERVERS_PROPERTY, previousMaxConcurrent);
            Files.deleteIfExists(anchorFile);
            Files.deleteIfExists(anchorDirectory);
        }

        // verify
        assertThat(summary.getTotalFailureCount())
            .as("Parallel JUnit execution failures:\n%s", formatFailures(summary))
            .isZero();
        assertThat(summary.getTestsSucceededCount()).isEqualTo(3L);
        assertThat(state.peakActiveServers.get()).isEqualTo(2);
        assertThat(state.observedServerDirectories).hasSize(3);
        assertThat(state.observedPorts).hasSize(3);
        if (expectedServerType != null)
        {
            assertThat(state.observedPlatforms)
                .allSatisfy(platform -> assertThat(platform).isEqualToIgnoringCase(expectedServerType));
        }
    }

    private static void writeDiscoveryMetadata(
        Path moduleDirectory,
        Path classOutput,
        RuntimeManifest manifest,
        Path snapshotMetadata)
        throws IOException
    {
        final Path dummyPom = Files.writeString(moduleDirectory.resolve("pom.xml"), "<project/>");
        final ModuleTestPlan modulePlan = new ModuleTestPlan(
            ModuleTestPlan.SCHEMA_VERSION,
            moduleDirectory.toString(),
            dummyPom.toString(),
            dummyPom.toString(),
            classOutput.toString(),
            List.of(EXECUTION_ID),
            EXECUTION_ID,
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
        GeneratedMetadata.write(modulePlan, ModulePlanPaths.modulePlan(moduleDirectory));
        GeneratedMetadata.write(
            new TestModuleAnchor(TestModuleAnchor.SCHEMA_VERSION, moduleDirectory.toString(), classOutput.toString()),
            ModulePlanPaths.classOutputAnchor(classOutput)
        );
        final MavenRuntimeContext runtimeContext = new MavenRuntimeContext(
            MavenRuntimeContext.SCHEMA_VERSION,
            new EffectiveTestPlan(
                moduleDirectory.toString(),
                EXECUTION_ID,
                manifest.serverType(),
                manifest.serverVersion(),
                new EffectiveTestPlan.Target(EffectiveTestPlan.TargetKind.SERVER_ONLY, null, null, null, null),
                Map.of(),
                List.of()
            ),
            snapshotMetadata.toString(),
            ProcessIdentity.current(),
            "a".repeat(32)
        );
        GeneratedMetadata.write(runtimeContext, ModulePlanPaths.runtimeContext(moduleDirectory, EXECUTION_ID));
    }

    private static void runIsolatedWorker(
        ILightkeeperFramework framework,
        String workerName,
        String blockMaterial)
        throws Exception
    {
        final ParallelRunState state = Objects.requireNonNull(
            CURRENT_STATE.get(),
            "ParallelRunState was not initialized."
        );
        final int activeNow = state.activeServers.incrementAndGet();
        state.peakActiveServers.accumulateAndGet(activeNow, Math::max);
        try
        {
            state.twoServersActive.countDown();
            assertThat(state.twoServersActive.await(90L, TimeUnit.SECONDS))
                .as("At least two parallel servers should be alive simultaneously.")
                .isTrue();

            final Path serverDirectory = framework.server().directory().toRealPath();
            final int serverPort = readServerPort(serverDirectory);
            state.observedServerDirectories.add(serverDirectory);
            state.observedPorts.add(serverPort);
            state.observedPlatforms.add(framework.server().platform().name());

            final WorldHandle world = framework.worlds().main();
            assertThat(framework).server().plugin("LightkeeperSpigotTestPlugin").isEnabled();
            assertThat(world.blockTypeAt(SHARED_COORDINATE))
                .isNotIn("minecraft:gold_block", "minecraft:diamond_block", "minecraft:emerald_block");
            world.setBlockAt(SHARED_COORDINATE, blockMaterial);

            final PlayerHandle bot = framework.bots().join(workerName, world);
            bot.permissions().grant("lightkeeper.testplugin.lktestperm");
            bot.andWaitTicks(2);

            assertThat(world).hasBlockAt(SHARED_COORDINATE).ofType(blockMaterial);
            assertThat(bot).hasName(workerName).hasPermission("lightkeeper.testplugin.lktestperm");
            assertThat(bot.tabComplete("/lktestp")).contains("/lktestperm");
        }
        finally
        {
            state.activeServers.decrementAndGet();
        }
    }

    private static int readServerPort(Path serverDirectory)
        throws IOException
    {
        final Properties properties = new Properties();
        try (var reader = Files.newBufferedReader(serverDirectory.resolve("server.properties")))
        {
            properties.load(reader);
        }
        return Integer.parseInt(Objects.requireNonNull(properties.getProperty("server-port")).trim());
    }

    private static String formatFailures(TestExecutionSummary summary)
    {
        final StringWriter writer = new StringWriter();
        summary.printFailuresTo(new PrintWriter(writer));
        return writer.toString();
    }

    private static void restoreProperty(String key, @Nullable String value)
    {
        if (value == null)
        {
            System.clearProperty(key);
        }
        else
        {
            System.setProperty(key, value);
        }
    }

    private static final class ParallelRunState
    {
        private final CountDownLatch twoServersActive = new CountDownLatch(2);
        private final AtomicInteger activeServers = new AtomicInteger();
        private final AtomicInteger peakActiveServers = new AtomicInteger();
        private final Set<Path> observedServerDirectories = ConcurrentHashMap.newKeySet();
        private final Set<Integer> observedPorts = ConcurrentHashMap.newKeySet();
        private final Set<String> observedPlatforms = ConcurrentHashMap.newKeySet();
    }

    @ExtendWith(LightkeeperExtension.class)
    static class ParallelWorkerAlpha
    {
        @Test
        void isolatedServer_shouldNotCollideWithSiblings(ILightkeeperFramework framework)
            throws Exception
        {
            runIsolatedWorker(framework, "lkpar_alpha", "minecraft:gold_block");
            assertThat(framework.server().directory()).isDirectory();
        }
    }

    @ExtendWith(LightkeeperExtension.class)
    static class ParallelWorkerBeta
    {
        @Test
        void isolatedServer_shouldNotCollideWithSiblings(ILightkeeperFramework framework)
            throws Exception
        {
            runIsolatedWorker(framework, "lkpar_beta", "minecraft:diamond_block");
            assertThat(framework.server().directory()).isDirectory();
        }
    }

    @ExtendWith(LightkeeperExtension.class)
    static class ParallelWorkerGamma
    {
        @Test
        void isolatedServer_shouldNotCollideWithSiblings(ILightkeeperFramework framework)
            throws Exception
        {
            runIsolatedWorker(framework, "lkpar_gamma", "minecraft:emerald_block");
            assertThat(framework.server().directory()).isDirectory();
        }
    }
}
