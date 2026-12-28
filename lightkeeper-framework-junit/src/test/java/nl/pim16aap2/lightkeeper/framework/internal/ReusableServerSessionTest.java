package nl.pim16aap2.lightkeeper.framework.internal;

import nl.pim16aap2.lightkeeper.framework.ILightkeeperFramework;
import nl.pim16aap2.lightkeeper.provisioning.session.ServerSession;
import nl.pim16aap2.lightkeeper.runtime.RuntimeManifest;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class ReusableServerSessionTest
{
    @Test
    void acquireForClass_shouldReuseRunningHealthyFrameworkAcrossClassesAndCloseOnShutdown()
    {
        // setup
        final ServerSession session = mock(ServerSession.class);
        final Path manifestPath = Path.of("/tmp/reusable/manifest.json");
        when(session.manifestPath()).thenReturn(manifestPath);

        final MinecraftServerProcess serverProcess = mock(MinecraftServerProcess.class);
        when(serverProcess.isRunning()).thenReturn(true);
        final UdsAgentClient agentClient = mock(UdsAgentClient.class);
        final PlayerScopeRegistry registry = new PlayerScopeRegistry();
        final DefaultLightkeeperFramework framework =
            new DefaultLightkeeperFramework(runtimeManifest(), serverProcess, agentClient, registry);

        final AtomicInteger starts = new AtomicInteger();
        final ReusableServerSession reusable = new ReusableServerSession(
            () -> session,
            path ->
            {
                starts.incrementAndGet();
                return framework;
            }
        );

        // execute
        final ILightkeeperFramework first = reusable.acquireForClass("class-1");
        final UUID classOnePlayer = UUID.randomUUID();
        registry.register(classOnePlayer);
        reusable.releaseAfterClass("class-1", false);

        final ILightkeeperFramework second = reusable.acquireForClass("class-2");
        reusable.releaseAfterClass("class-2", false);
        reusable.close();
        reusable.close();

        // verify
        assertThat(first).isSameAs(framework);
        assertThat(second).isSameAs(framework);
        assertThat(starts.get()).isEqualTo(1);
        verify(agentClient, times(1)).removePlayer(classOnePlayer);
        verify(agentClient, times(2)).clearServerErrors();
        verify(agentClient, times(1)).close();
        verify(serverProcess, times(1)).stop(DefaultLightkeeperFramework.SHUTDOWN_TIMEOUT);
        verify(session, never()).preserve();
        verify(session, times(1)).close();
    }

    @Test
    void releaseAfterClass_shouldPreserveAndEvictUnhealthyFrameworkSoNextClassStartsFresh()
    {
        // setup
        final ServerSession firstSession = mock(ServerSession.class);
        final ServerSession secondSession = mock(ServerSession.class);
        final Path firstManifestPath = Path.of("/tmp/reusable/first.json");
        final Path secondManifestPath = Path.of("/tmp/reusable/second.json");
        when(firstSession.manifestPath()).thenReturn(firstManifestPath);
        when(secondSession.manifestPath()).thenReturn(secondManifestPath);

        final MinecraftServerProcess firstProcess = mock(MinecraftServerProcess.class);
        when(firstProcess.isRunning()).thenReturn(true);
        final UdsAgentClient firstClient = mock(UdsAgentClient.class);
        final DefaultLightkeeperFramework firstFramework =
            new DefaultLightkeeperFramework(runtimeManifest(), firstProcess, firstClient, new PlayerScopeRegistry());

        final MinecraftServerProcess secondProcess = mock(MinecraftServerProcess.class);
        when(secondProcess.isRunning()).thenReturn(true);
        final UdsAgentClient secondClient = mock(UdsAgentClient.class);
        final DefaultLightkeeperFramework secondFramework =
            new DefaultLightkeeperFramework(runtimeManifest(), secondProcess, secondClient, new PlayerScopeRegistry());

        final AtomicInteger sessionIndex = new AtomicInteger();
        final ReusableServerSession reusable = new ReusableServerSession(
            () -> sessionIndex.getAndIncrement() == 0 ? firstSession : secondSession,
            path -> path.equals(firstManifestPath) ? firstFramework : secondFramework
        );

        // execute
        final ILightkeeperFramework acquiredFirst = reusable.acquireForClass("class-1");
        acquiredFirst.server().crash();
        reusable.releaseAfterClass("class-1", false);
        final ILightkeeperFramework acquiredSecond = reusable.acquireForClass("class-2");
        reusable.close();

        // verify
        assertThat(acquiredFirst).isSameAs(firstFramework);
        assertThat(acquiredSecond).isSameAs(secondFramework);
        verify(firstSession, times(1)).preserve();
        verify(firstSession, times(1)).close();
        verify(secondSession, never()).preserve();
        verify(secondSession, times(1)).close();
    }

    @Test
    void acquireForClass_shouldPreserveAndCloseSessionWhenStartupFails()
    {
        // setup
        final ServerSession session = mock(ServerSession.class);
        when(session.manifestPath()).thenReturn(Path.of("/tmp/reusable/failing.json"));
        final RuntimeException startupFailure = new IllegalStateException("boot failed");
        final ReusableServerSession reusable = new ReusableServerSession(
            () -> session,
            path ->
            {
                throw startupFailure;
            }
        );

        // execute
        final Throwable thrown = catchThrowable(() -> reusable.acquireForClass("class-1"));

        // verify
        assertThat(thrown).isSameAs(startupFailure);
        verify(session, times(1)).preserve();
        verify(session, times(1)).close();
    }

    @Test
    void close_shouldPreserveSessionWhenFrameworkCloseFails()
    {
        // setup
        final ServerSession session = mock(ServerSession.class);
        when(session.manifestPath()).thenReturn(Path.of("/tmp/reusable/close-fail.json"));
        final ILightkeeperFramework framework = mock(ILightkeeperFramework.class);
        final RuntimeException closeFailure = new IllegalStateException("stop failed");
        doThrow(closeFailure).when(framework).close();

        final ReusableServerSession reusable = new ReusableServerSession(() -> session, path -> framework);
        reusable.acquireForClass("class-1");

        // execute
        final Throwable thrown = catchThrowable(reusable::close);

        // verify
        assertThat(thrown).isSameAs(closeFailure);
        verify(session, times(1)).preserve();
        verify(session, times(1)).close();
    }

    private static RuntimeManifest runtimeManifest()
    {
        return new RuntimeManifest(
            "paper",
            "1.21.11",
            1L,
            "cache-key",
            "/tmp/lightkeeper/server",
            "/tmp/lightkeeper/server/server.jar",
            1024,
            "/tmp/lightkeeper/agent.sock",
            "auth-token",
            "/tmp/lightkeeper/agent.jar",
            "agent-sha256",
            1,
            "agent-cache-identity",
            null,
            List.of()
        );
    }
}
