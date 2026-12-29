package nl.pim16aap2.lightkeeper.framework.internal;

import nl.pim16aap2.lightkeeper.framework.ILightkeeperFramework;
import nl.pim16aap2.lightkeeper.provisioning.session.ServerSession;
import nl.pim16aap2.lightkeeper.runtime.RuntimeManifest;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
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

    @Test
    void acquireForClass_shouldSerializeConcurrentClassesAndLeaveRemainingConcurrencySlotsFree()
        throws Exception
    {
        // setup
        final ServerSession session = mock(ServerSession.class);
        when(session.manifestPath()).thenReturn(Path.of("/tmp/reusable/parallel.json"));
        final ServerConcurrencyLimiter limiter = new ServerConcurrencyLimiter(2);
        final ILightkeeperFramework framework = mock(ILightkeeperFramework.class);
        final AtomicInteger starts = new AtomicInteger();
        final AtomicInteger concurrentClasses = new AtomicInteger();
        final AtomicInteger peakConcurrentClasses = new AtomicInteger();
        final CountDownLatch firstEntered = new CountDownLatch(1);
        final CountDownLatch releaseFirst = new CountDownLatch(1);

        final ReusableServerSession reusable = new ReusableServerSession(
            () -> session,
            () -> limiter.acquire(true),
            (manifestPath, permit) ->
            {
                starts.incrementAndGet();
                doAnswer(invocation ->
                {
                    permit.close();
                    return null;
                }).when(framework).close();
                return framework;
            }
        );

        // execute
        try (var executor = Executors.newFixedThreadPool(2))
        {
            final Future<ILightkeeperFramework> first = executor.submit(() ->
            {
                final ILightkeeperFramework acquired = reusable.acquireForClass("class-1");
                try
                {
                    peakConcurrentClasses.accumulateAndGet(concurrentClasses.incrementAndGet(), Math::max);
                    firstEntered.countDown();
                    assertThat(releaseFirst.await(5, TimeUnit.SECONDS)).isTrue();
                    concurrentClasses.decrementAndGet();
                    return acquired;
                }
                finally
                {
                    reusable.releaseAfterClass("class-1", false);
                }
            });
            assertThat(firstEntered.await(5, TimeUnit.SECONDS)).isTrue();

            final Future<ILightkeeperFramework> second = executor.submit(() ->
            {
                final ILightkeeperFramework acquired = reusable.acquireForClass("class-2");
                try
                {
                    peakConcurrentClasses.accumulateAndGet(concurrentClasses.incrementAndGet(), Math::max);
                    concurrentClasses.decrementAndGet();
                    return acquired;
                }
                finally
                {
                    reusable.releaseAfterClass("class-2", false);
                }
            });

            Thread.sleep(50L);
            assertThat(second.isDone()).isFalse();
            assertThat(limiter.activeCount()).isEqualTo(1);

            // An isolated class can concurrently take the remaining permit while class-2 waits on the reusable lease.
            try (ServerConcurrencyLimiter.Permit isolatedPermit = limiter.acquire(false))
            {
                assertThat(isolatedPermit).isNotNull();
                assertThat(limiter.activeCount()).isEqualTo(2);
            }

            releaseFirst.countDown();
            assertThat(first.get(5, TimeUnit.SECONDS)).isSameAs(framework);
            assertThat(second.get(5, TimeUnit.SECONDS)).isSameAs(framework);
        }
        reusable.close();

        // verify
        assertThat(peakConcurrentClasses).hasValue(1);
        assertThat(starts).hasValue(1);
        assertThat(limiter.activeCount()).isZero();
        verify(session, times(1)).close();
    }

    @Test
    void acquireForClass_shouldReleasePermitAndClassLeaseOnStartupFailure()
    {
        // setup
        final Path failingManifestPath = Path.of("/tmp/reusable/fail.json");
        final ServerSession failingSession = mock(ServerSession.class);
        final ServerSession recoveredSession = mock(ServerSession.class);
        when(failingSession.manifestPath()).thenReturn(failingManifestPath);
        when(recoveredSession.manifestPath()).thenReturn(Path.of("/tmp/reusable/ok.json"));
        final ServerConcurrencyLimiter limiter = new ServerConcurrencyLimiter(1);
        final ILightkeeperFramework recoveredFramework = mock(ILightkeeperFramework.class);
        final AtomicInteger attempts = new AtomicInteger();

        final ReusableServerSession reusable = new ReusableServerSession(
            () -> attempts.getAndIncrement() == 0 ? failingSession : recoveredSession,
            () -> limiter.acquire(true),
            (manifestPath, permit) ->
            {
                if (manifestPath.equals(failingManifestPath))
                {
                    throw new IllegalStateException("boot failed");
                }
                doAnswer(invocation ->
                {
                    permit.close();
                    return null;
                }).when(recoveredFramework).close();
                return recoveredFramework;
            }
        );

        // execute
        final Throwable failure = catchThrowable(() -> reusable.acquireForClass("class-1"));
        final ILightkeeperFramework recovered = reusable.acquireForClass("class-2");
        reusable.releaseAfterClass("class-2", false);
        reusable.close();

        // verify
        assertThat(failure).isInstanceOf(IllegalStateException.class).hasMessage("boot failed");
        assertThat(recovered).isSameAs(recoveredFramework);
        assertThat(limiter.activeCount()).isZero();
        verify(failingSession, times(1)).preserve();
        verify(failingSession, times(1)).close();
        verify(recoveredSession, times(1)).close();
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
