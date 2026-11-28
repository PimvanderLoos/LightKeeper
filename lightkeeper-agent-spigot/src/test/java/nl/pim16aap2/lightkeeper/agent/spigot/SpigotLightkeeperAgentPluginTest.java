package nl.pim16aap2.lightkeeper.agent.spigot;

import nl.pim16aap2.lightkeeper.nms.api.ServerCompatibility;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.channels.ServerSocketChannel;
import java.util.concurrent.ExecutorService;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class SpigotLightkeeperAgentPluginTest
{
    @Test
    void extractCraftBukkitRevision_shouldReturnRevisionForValidPackage()
    {
        // setup
        final String packageName = "org.bukkit.craftbukkit.v1_21_R7";

        // execute
        final String revision = SpigotLightkeeperAgentPlugin.extractCraftBukkitRevision(packageName);

        // verify
        assertThat(revision).isEqualTo("v1_21_R7");
    }

    @Test
    void extractCraftBukkitRevision_shouldReturnRevisionForR7Package()
    {
        // setup
        final String packageName = "org.bukkit.craftbukkit.v1_21_R7";

        // execute
        final String revision = SpigotLightkeeperAgentPlugin.extractCraftBukkitRevision(packageName);

        // verify
        assertThat(revision).isEqualTo("v1_21_R7");
    }

    @Test
    void extractCraftBukkitRevision_shouldReturnNullForUnversionedCraftBukkitPackage()
    {
        // setup
        final String packageName = "org.bukkit.craftbukkit";

        // execute
        final String revision = SpigotLightkeeperAgentPlugin.extractCraftBukkitRevision(packageName);

        // verify
        assertThat(revision).isNull();
    }

    @Test
    void extractCraftBukkitRevision_shouldReturnNullWhenRevisionSuffixEqualsCraftBukkit()
    {
        // setup
        final String packageName = "org.bukkit.craftbukkit.craftbukkit";

        // execute
        final String revision = SpigotLightkeeperAgentPlugin.extractCraftBukkitRevision(packageName);

        // verify
        assertThat(revision).isNull();
    }

    @Test
    void extractCraftBukkitRevision_shouldTrimInputBeforeResolving()
    {
        // setup
        final String packageName = "  org.bukkit.craftbukkit.v1_21_R7   ";

        // execute
        final String revision = SpigotLightkeeperAgentPlugin.extractCraftBukkitRevision(packageName);

        // verify
        assertThat(revision).isEqualTo("v1_21_R7");
    }

    @Test
    void extractCraftBukkitRevision_shouldThrowExceptionForUnexpectedPackagePrefix()
    {
        // setup
        final String packageName = "org.bukkit.server.v1_21_R7";

        // execute + verify
        assertThatThrownBy(() -> SpigotLightkeeperAgentPlugin.extractCraftBukkitRevision(packageName))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("Unexpected CraftBukkit package");
    }

    @Test
    void extractCraftBukkitRevision_shouldThrowExceptionWhenRevisionCannotBeResolved()
    {
        // setup
        final String packageName = "org.bukkit.craftbukkit.";

        // execute + verify
        assertThatThrownBy(() -> SpigotLightkeeperAgentPlugin.extractCraftBukkitRevision(packageName))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("Unable to resolve CraftBukkit NMS revision");
    }

    @Test
    void onDisable_shouldCleanupDispatcherExecutorsAndSocketPath()
        throws Exception
    {
        // setup
        final SpigotLightkeeperAgentPlugin plugin = allocatePlugin();
        final AgentRequestDispatcher dispatcher = mock(AgentRequestDispatcher.class);
        final ExecutorService requestExecutor = mock(ExecutorService.class);
        final ExecutorService acceptExecutor = mock(ExecutorService.class);
        final ServerSocketChannel serverSocketChannel = mock(ServerSocketChannel.class);
        final Path socketPath = Files.createTempFile("lk-agent-test", ".sock");

        setField(plugin, "requestDispatcher", dispatcher);
        setField(plugin, "requestExecutor", requestExecutor);
        setField(plugin, "acceptExecutor", acceptExecutor);
        setField(plugin, "serverSocketChannel", serverSocketChannel);
        setField(plugin, "socketPath", socketPath);

        // execute
        plugin.onDisable();

        // verify
        verify(dispatcher).cleanupSyntheticPlayers();
        verify(requestExecutor).shutdownNow();
        verify(acceptExecutor).shutdownNow();
        verify(serverSocketChannel).close();
        assertThat(socketPath).doesNotExist();
    }

    @Test
    void onDisable_shouldUninstallServerErrorCaptureWhenPresent()
        throws Exception
    {
        // setup
        final SpigotLightkeeperAgentPlugin plugin = allocatePlugin();
        final AgentServerErrorCapture serverErrorCapture = mock(AgentServerErrorCapture.class);
        final Path socketPath = Files.createTempFile("lk-agent-test", ".sock");

        setField(plugin, "requestExecutor", mock(ExecutorService.class));
        setField(plugin, "acceptExecutor", mock(ExecutorService.class));
        setField(plugin, "socketPath", socketPath);
        setField(plugin, "serverErrorCapture", serverErrorCapture);

        // execute
        plugin.onDisable();

        // verify
        verify(serverErrorCapture).uninstall();
    }

    @ParameterizedTest
    @CsvSource({
        "Paper, 1.21.11-R0.1-SNAPSHOT, org.bukkit.craftbukkit, V1_21_R7",
        "CraftBukkit, 1.21.11-R0.2-SNAPSHOT, org.bukkit.craftbukkit.v1_21_R7, V1_21_R7",
        "Paper, 26.3.build.255-stable, org.bukkit.craftbukkit, V26_3",
        "Spigot, 26.3-R0.1-SNAPSHOT, org.bukkit.craftbukkit, V26_3"
    })
    void resolveNmsCompatibility_shouldResolveTheSameReleaseOnBothBackends(
        String backend,
        String version,
        String packageName,
        ServerCompatibility expected)
    {
        // setup is supplied by the parameterized case.

        // execute
        final var release = SpigotLightkeeperAgentPlugin.resolveNmsCompatibility(backend, version, packageName);

        // verify
        assertThat(release).isEqualTo(expected);
    }

    @ParameterizedTest
    @CsvSource({
        "Paper, 1.21.11, org.bukkit.other, Unexpected CraftBukkit package",
        "Spigot, 26.30, org.bukkit.craftbukkit, Unsupported Bukkit version",
        "Paper, 26.3.build.255-stable, org.bukkit.craftbukkit.v1_21_R7, Unsupported CraftBukkit revision",
        "Other, 26.3, org.bukkit.craftbukkit, Unsupported Bukkit backend"
    })
    void resolveNmsCompatibility_shouldRejectAnUnsupportedRuntime(
        String backend,
        String version,
        String packageName,
        String expectedMessage)
    {
        // setup is supplied by the parameterized case.

        // execute
        final Throwable failure = catchThrowable(
            () -> SpigotLightkeeperAgentPlugin.resolveNmsCompatibility(backend, version, packageName)
        );

        // verify
        assertThat(failure).isInstanceOf(IllegalStateException.class).hasMessageContaining(expectedMessage);
    }

    @SuppressWarnings("unchecked")
    private static SpigotLightkeeperAgentPlugin allocatePlugin()
        throws Exception
    {
        final Class<?> unsafeClass = Class.forName("sun.misc.Unsafe");
        final Field theUnsafeField = unsafeClass.getDeclaredField("theUnsafe");
        theUnsafeField.setAccessible(true);
        final Object unsafe = theUnsafeField.get(null);
        final Method allocateInstance = unsafeClass.getMethod("allocateInstance", Class.class);
        return (SpigotLightkeeperAgentPlugin) allocateInstance.invoke(unsafe, SpigotLightkeeperAgentPlugin.class);
    }

    private static void setField(Object target, String fieldName, Object value)
        throws Exception
    {
        final Field field = SpigotLightkeeperAgentPlugin.class.getDeclaredField(fieldName);
        field.setAccessible(true);
        field.set(target, value);
    }
}
