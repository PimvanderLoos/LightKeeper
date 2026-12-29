package nl.pim16aap2.lightkeeper.provisioning.session;

import nl.pim16aap2.lightkeeper.provisioning.ProvisioningException;
import nl.pim16aap2.lightkeeper.runtime.RuntimeManifestReader;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.*;

class ServerSessionTest
{
    @Test
    void create_shouldIsolateFilesPortsSocketsAndTokens(@TempDir Path root)
        throws Exception
    {
        // setup
        final PreparedServerSnapshot snapshot = PreparedServerFixture.snapshot(root);
        final Path sessions = root.resolve("sessions");

        // execute
        try (var first = ServerSession.create(snapshot, sessions);
             var second = ServerSession.create(snapshot, sessions))
        {
            final var firstManifest = new RuntimeManifestReader().read(first.manifestPath());
            final var secondManifest = new RuntimeManifestReader().read(second.manifestPath());
            final Path firstJar = Path.of(firstManifest.serverDirectory()).resolve("plugins/target.jar");
            Files.writeString(firstJar, "changed-in-first-session");
            Files.writeString(Path.of(firstManifest.serverDirectory()).resolve("world/level.dat"), "dirty-world");

            // verify
            assertThat(Path.of(secondManifest.serverDirectory()).resolve("plugins/target.jar")).hasContent("plugin-v1");
            assertThat(Path.of(secondManifest.serverDirectory()).resolve("world/level.dat")).hasContent("clean-world");
            assertThat(Path.of(snapshot.manifest().serverDirectory()).resolve("world/level.dat"))
                .hasContent("clean-world");
            final Path snapshotJar = Path.of(snapshot.manifest().serverDirectory()).resolve("plugins/target.jar");
            assertThat(Files.isSameFile(firstJar, snapshotJar))
                .isFalse();
            assertThat(Files.isSymbolicLink(firstJar)).isFalse();
            assertThat(firstManifest.agentAuthToken()).isNotEqualTo(secondManifest.agentAuthToken());
            assertThat(firstManifest.udsSocketPath()).isNotEqualTo(secondManifest.udsSocketPath());
            assertThat(firstManifest.extraJvmArgs()).isEqualTo("-Dfixture=true");
            assertThat(firstManifest.javaExecutablePath()).isEqualTo(PreparedServerFixture.javaExecutable());
            final String firstPort = readServerPort(Path.of(firstManifest.serverDirectory()));
            final String secondPort = readServerPort(Path.of(secondManifest.serverDirectory()));
            assertThat(firstPort).isNotEqualTo("4242").isNotEqualTo(secondPort);
            assertThat(secondPort).isNotEqualTo("4242");
        }
    }

    @Test
    void create_shouldAssignDistinctPortsAcrossConcurrentSessions(@TempDir Path root)
        throws Exception
    {
        // setup
        final PreparedServerSnapshot snapshot = PreparedServerFixture.snapshot(root);
        final Path sessionsRoot = root.resolve("sessions");
        final int sessionCount = 8;
        final CyclicBarrier barrier = new CyclicBarrier(sessionCount);
        final List<ServerSession> createdSessions = new ArrayList<>(sessionCount);

        // execute
        try (var executor = Executors.newFixedThreadPool(sessionCount))
        {
            final List<Future<ServerSession>> futures = new ArrayList<>(sessionCount);
            for (int index = 0; index < sessionCount; index++)
            {
                futures.add(executor.submit(() ->
                {
                    barrier.await(5, TimeUnit.SECONDS);
                    return ServerSession.create(snapshot, sessionsRoot);
                }));
            }
            for (final Future<ServerSession> future : futures)
            {
                createdSessions.add(future.get(10, TimeUnit.SECONDS));
            }

            // verify
            final Set<String> ports = new HashSet<>();
            final Set<String> sockets = new HashSet<>();
            final Set<String> tokens = new HashSet<>();
            final RuntimeManifestReader reader = new RuntimeManifestReader();
            for (final ServerSession session : createdSessions)
            {
                final var manifest = reader.read(session.manifestPath());
                ports.add(readServerPort(Path.of(manifest.serverDirectory())));
                sockets.add(manifest.udsSocketPath());
                tokens.add(manifest.agentAuthToken());
            }
            assertThat(ports).hasSize(sessionCount);
            assertThat(sockets).hasSize(sessionCount);
            assertThat(tokens).hasSize(sessionCount);
        }
        finally
        {
            for (final ServerSession session : createdSessions)
            {
                session.close();
            }
        }
    }

    @Test
    void create_shouldPreserveLoginOverlayWhenAssigningSessionPorts(@TempDir Path root)
        throws Exception
    {
        // setup
        final var manifest = PreparedServerFixture.create(root);
        final Path properties = Path.of(manifest.serverDirectory()).resolve("server.properties");
        Files.writeString(properties, """
            server-port=4242
            query.port=4242
            server-ip=127.0.0.2
            white-list=true
            """);
        final var snapshot = ServerSnapshots.read(ServerSnapshots.capture(manifest, root.resolve("snapshots")));

        // execute
        try (var session = ServerSession.create(snapshot, root.resolve("sessions")))
        {
            final var relocated = new RuntimeManifestReader().read(session.manifestPath());
            final var settings = new Properties();
            final Path sessionProperties = Path.of(relocated.serverDirectory()).resolve("server.properties");
            try (var reader = Files.newBufferedReader(sessionProperties))
            {
                settings.load(reader);
            }

            // verify
            assertThat(settings.getProperty("server-ip")).isEqualTo("127.0.0.2");
            assertThat(settings.getProperty("white-list")).isEqualTo("true");
            assertThat(settings.getProperty("server-port")).isEqualTo(settings.getProperty("query.port"));
            assertThat(settings.getProperty("server-port")).isNotEqualTo("4242");
        }
    }

    @Test
    void create_shouldRejectChangedSnapshotWithoutFallback(@TempDir Path root)
        throws Exception
    {
        // setup
        final PreparedServerSnapshot snapshot = PreparedServerFixture.snapshot(root);
        Files.writeString(Path.of(snapshot.manifest().serverDirectory()).resolve("plugins/target.jar"), "tampered");

        // execute
        final var failure = catchThrowable(() -> ServerSession.create(snapshot, root.resolve("sessions")));

        // verify
        assertThat(failure).isInstanceOf(ProvisioningException.class)
            .hasRootCauseMessage(
                "Prepared server snapshot changed before copying: " + snapshot.manifest().serverDirectory()
            );
        try (var entries = Files.list(root.resolve("sessions")))
        {
            assertThat(entries).isEmpty();
        }
    }

    @Test
    void close_shouldDeleteOnlyTheOwnedSessionAndBeIdempotent(@TempDir Path root)
        throws Exception
    {
        // setup
        final PreparedServerSnapshot snapshot = PreparedServerFixture.snapshot(root);
        final ServerSession session = ServerSession.create(snapshot, root.resolve("sessions"));
        final Path other = Files.createDirectory(root.resolve("sessions/other"));

        // execute
        session.close();
        session.close();

        // verify
        assertThat(session.directory()).doesNotExist();
        assertThat(other).isDirectory();
        assertThat(Path.of(snapshot.manifest().serverDirectory())).isDirectory();
    }

    @Test
    void preserve_shouldRetainFailureDiagnosticsAndReleasePortAfterClose(@TempDir Path root)
        throws Exception
    {
        // setup
        final Path sessions = root.resolve("sessions");
        final ServerSession session = ServerSession.create(
            PreparedServerFixture.snapshot(root),
            sessions
        );
        final var manifest = new RuntimeManifestReader().read(session.manifestPath());
        final int reservedPort = Integer.parseInt(readServerPort(Path.of(manifest.serverDirectory())));
        final Path diagnostic = Files.writeString(session.directory().resolve("failure.log"), "startup failed");

        // execute
        session.preserve();
        session.close();

        // verify
        assertThat(diagnostic).hasContent("startup failed");
        try (FileChannel channel = FileChannel.open(sessions.resolve(".ports.lock"), StandardOpenOption.WRITE);
             FileLock lock = channel.tryLock(reservedPort, 1L, false))
        {
            assertThat(lock).isNotNull();
        }
    }

    private static String readServerPort(Path serverDirectory)
        throws IOException
    {
        final var settings = new Properties();
        try (var reader = Files.newBufferedReader(serverDirectory.resolve("server.properties")))
        {
            settings.load(reader);
        }
        return settings.getProperty("server-port");
    }
}
