package nl.pim16aap2.lightkeeper.framework.internal;

import nl.pim16aap2.lightkeeper.provisioning.session.PreparedServerSnapshot;
import nl.pim16aap2.lightkeeper.provisioning.session.ServerSession;
import nl.pim16aap2.lightkeeper.provisioning.session.ServerSnapshots;
import nl.pim16aap2.lightkeeper.provisioning.util.FileUtil;
import nl.pim16aap2.lightkeeper.runtime.RuntimeManifest;
import nl.pim16aap2.lightkeeper.runtime.RuntimeManifestReader;
import nl.pim16aap2.lightkeeper.runtime.RuntimeManifestValidator;
import nl.pim16aap2.lightkeeper.runtime.RuntimeProtocol;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Objects;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Lazily captures one immutable snapshot of an explicit runtime manifest's server directory for a JUnit launch.
 *
 * <p>Allows {@code @ReusableServer} classes (and {@code @FreshServer} methods inside them) to materialize private
 * {@link ServerSession} copies with independent directories, ports and UDS sockets so they never contend with
 * unannotated classes or direct {@code Lightkeeper.start(...)} calls using the explicit manifest directory.
 */
public final class ExplicitManifestSnapshot implements AutoCloseable
{
    private final FutureTask<CapturedSnapshot> task;
    private final AtomicBoolean closed = new AtomicBoolean();

    /**
     * Creates a lazy snapshot holder without performing I/O while the root-store entry is being computed.
     *
     * @param manifestPath
     *     Explicit runtime manifest path.
     */
    public ExplicitManifestSnapshot(Path manifestPath)
    {
        final Path normalizedPath =
            Objects.requireNonNull(manifestPath, "manifestPath may not be null.").toAbsolutePath().normalize();
        task = new FutureTask<>(() -> capture(normalizedPath));
    }

    /**
     * Materializes an independent mutable session from the captured explicit-manifest snapshot.
     *
     * @return A new private server session owned by the caller.
     */
    public ServerSession createSession()
    {
        final CapturedSnapshot captured = await();
        return ServerSession.create(captured.snapshot(), captured.sessionsDirectory());
    }

    @SuppressWarnings("PMD.PreserveStackTrace")
        // Unwrap FutureTask's transport exception while preserving the original capture failure and stack trace.
    private CapturedSnapshot await()
    {
        task.run();
        try
        {
            return task.get();
        }
        catch (InterruptedException exception)
        {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(
                "Interrupted while waiting for explicit-manifest snapshot capture.",
                exception
            );
        }
        catch (ExecutionException exception)
        {
            final Throwable failure = exception.getCause();
            if (failure instanceof RuntimeException runtime)
            {
                throw runtime;
            }
            if (failure instanceof Error error)
            {
                throw error;
            }
            throw new IllegalStateException("Explicit-manifest snapshot capture failed.", failure);
        }
    }

    /** Deletes the launch-owned immutable snapshot after all derived sessions have finished. */
    @Override
    public void close()
    {
        if (closed.compareAndSet(false, true) && task.state() == Future.State.SUCCESS)
        {
            FileUtil.deleteRecursively(
                task.resultNow().ownedSnapshotDirectory(),
                "completed explicit-manifest reusable snapshot"
            );
        }
    }

    private static CapturedSnapshot capture(Path manifestPath)
    {
        final RuntimeManifest manifest = readManifest(manifestPath);
        RuntimeManifestValidator.validateForRuntimeStartup(manifest, RuntimeProtocol.VERSION);
        final Path serverDirectory = Path.of(manifest.serverDirectory()).toAbsolutePath().normalize();
        final Path stateRoot = resolveStateRoot(manifestPath, serverDirectory);
        final Path metadataPath = ServerSnapshots.capture(manifest, stateRoot.resolve("snapshots"));
        final PreparedServerSnapshot snapshot = ServerSnapshots.read(metadataPath);
        final Path ownedSnapshot = Objects.requireNonNull(
            metadataPath.getParent(),
            "Snapshot metadata must have a parent directory."
        );
        return new CapturedSnapshot(snapshot, stateRoot.resolve("sessions"), ownedSnapshot);
    }

    static Path resolveStateRoot(Path manifestPath, Path serverDirectory)
    {
        final Path normalizedServerDirectory = serverDirectory.toAbsolutePath().normalize();
        final Path manifestParent = manifestPath.toAbsolutePath().normalize().getParent();
        if (manifestParent != null && !manifestParent.startsWith(normalizedServerDirectory))
        {
            return manifestParent.resolve("reusable-runtime");
        }
        return normalizedServerDirectory.resolveSibling("lightkeeper-reusable");
    }

    private static RuntimeManifest readManifest(Path manifestPath)
    {
        try
        {
            return new RuntimeManifestReader().read(manifestPath);
        }
        catch (IOException exception)
        {
            throw new IllegalStateException(
                "Failed to read runtime manifest at '%s'.".formatted(manifestPath),
                exception
            );
        }
    }

    private record CapturedSnapshot(
        PreparedServerSnapshot snapshot,
        Path sessionsDirectory,
        Path ownedSnapshotDirectory
    )
    {
    }
}
