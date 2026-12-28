package nl.pim16aap2.lightkeeper.framework.internal;

import nl.pim16aap2.lightkeeper.provisioning.session.ServerSession;
import nl.pim16aap2.lightkeeper.runtime.RuntimeManifest;
import nl.pim16aap2.lightkeeper.runtime.RuntimeManifestReader;
import nl.pim16aap2.lightkeeper.runtime.RuntimeManifestWriter;
import nl.pim16aap2.lightkeeper.runtime.RuntimeProtocol;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.*;

class ExplicitManifestSnapshotTest
{
    @Test
    void createSession_shouldMaterializeIndependentCopiesAndCleanUpSnapshotOnClose(@TempDir Path root)
        throws Exception
    {
        // setup
        final Path manifestPath = createPreparedExplicitManifest(root);
        final Path expectedSnapshotRoot = root.resolve("manifests/reusable-runtime/snapshots");
        final Path preservedSessionDirectory;

        // execute
        try (var explicitSnapshot = new ExplicitManifestSnapshot(manifestPath))
        {
            final ServerSession first = explicitSnapshot.createSession();
            final ServerSession second = explicitSnapshot.createSession();
            final RuntimeManifest firstManifest = new RuntimeManifestReader().read(first.manifestPath());
            final RuntimeManifest secondManifest = new RuntimeManifestReader().read(second.manifestPath());

            assertThat(first.directory()).isNotEqualTo(second.directory());
            assertThat(firstManifest.serverDirectory()).isNotEqualTo(secondManifest.serverDirectory());
            assertThat(firstManifest.udsSocketPath()).isNotEqualTo(secondManifest.udsSocketPath());
            assertThat(firstManifest.agentAuthToken()).isNotEqualTo(secondManifest.agentAuthToken());
            assertThat(Path.of(firstManifest.serverDirectory()).resolve("plugins/test-plugin.jar")).isRegularFile();

            first.preserve();
            preservedSessionDirectory = first.directory();
            first.close();
            second.close();

            assertThat(preservedSessionDirectory).isDirectory();
            assertThat(second.directory()).doesNotExist();
        }

        // verify — closing the snapshot removes the captured snapshot tree while keeping preserved failed sessions
        assertThat(preservedSessionDirectory).isDirectory();
        if (Files.exists(expectedSnapshotRoot))
        {
            try (var entries = Files.list(expectedSnapshotRoot))
            {
                assertThat(entries.toList()).isEmpty();
            }
        }
    }

    @Test
    void createSession_shouldRetainOriginalFailureForMissingManifest(@TempDir Path root)
    {
        // setup
        final Path missingManifest = root.resolve("missing-manifest.json");

        // execute
        final Throwable first;
        final Throwable second;
        try (var explicitSnapshot = new ExplicitManifestSnapshot(missingManifest))
        {
            first = catchThrowable(explicitSnapshot::createSession);
            second = catchThrowable(explicitSnapshot::createSession);
        }

        // verify
        assertThat(first)
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("Failed to read runtime manifest");
        assertThat(second).isSameAs(first);
    }

    @Test
    void resolveStateRoot_shouldAvoidServerDirectoryWhenManifestLivesInsideServer(@TempDir Path root)
    {
        // setup
        final Path serverDirectory = root.resolve("server");
        final Path insideManifest = serverDirectory.resolve("runtime-manifest.json");
        final Path outsideManifest = root.resolve("manifests/runtime-manifest.json");

        // execute
        final Path fromInside = ExplicitManifestSnapshot.resolveStateRoot(insideManifest, serverDirectory);
        final Path fromOutside = ExplicitManifestSnapshot.resolveStateRoot(outsideManifest, serverDirectory);

        // verify
        assertThat(fromInside.startsWith(serverDirectory)).isFalse();
        assertThat(fromInside).isEqualTo(root.resolve("lightkeeper-reusable"));
        assertThat(fromOutside).isEqualTo(root.resolve("manifests/reusable-runtime"));
    }

    private static Path createPreparedExplicitManifest(Path root)
        throws IOException
    {
        final Path serverDirectory = root.resolve("server");
        final Path pluginsDirectory = serverDirectory.resolve("plugins");
        final Path socketDirectory = root.resolve("sockets");
        Files.createDirectories(pluginsDirectory);
        Files.createDirectories(socketDirectory);
        final Path serverJar = Files.writeString(serverDirectory.resolve("paper.jar"), "server-jar");
        final Path agentJar = Files.writeString(pluginsDirectory.resolve("lightkeeper-agent-spigot.jar"), "agent-jar");
        Files.writeString(pluginsDirectory.resolve("test-plugin.jar"), "plugin-jar");
        Files.writeString(serverDirectory.resolve("server.properties"), "server-port=25565\n");

        final RuntimeManifest manifest = new RuntimeManifest(
            "paper",
            "1.21.11",
            132L,
            "cache-key",
            serverDirectory.toString(),
            serverJar.toString(),
            1024,
            socketDirectory.resolve("lk.sock").toString(),
            "explicit-token",
            agentJar.toString(),
            null,
            RuntimeProtocol.VERSION,
            "agent-cache",
            null,
            List.of()
        );
        final Path manifestPath = root.resolve("manifests/runtime-manifest.json");
        Files.createDirectories(manifestPath.getParent());
        new RuntimeManifestWriter().write(manifest, manifestPath);
        return manifestPath;
    }
}
