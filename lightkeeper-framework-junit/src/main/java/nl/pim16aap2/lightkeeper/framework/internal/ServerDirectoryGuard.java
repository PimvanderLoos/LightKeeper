package nl.pim16aap2.lightkeeper.framework.internal;

import org.jspecify.annotations.Nullable;

import java.io.IOException;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Serializes concurrent framework lifecycles that target the same explicit server directory.
 *
 * <p>Explicit runtime manifests ({@code -Dlightkeeper.runtimeManifestPath} and {@code Lightkeeper.start(Path)})
 * retain direct control over their server directory rather than copying into isolated per-class sessions. Without
 * serialization, concurrent test classes sharing one explicit manifest collide on {@code session.lock}, ports and
 * the UDS socket.
 *
 * <p>Backed by a fair {@link Semaphore} rather than a thread-affine lock so JUnit parallel workers may legally
 * acquire in {@code beforeAll} and release in {@code afterAll} on a different thread, while still failing fast on
 * same-thread re-entrant acquisition.
 */
public final class ServerDirectoryGuard
{
    private static final System.Logger LOG = System.getLogger(ServerDirectoryGuard.class.getName());
    private static final ServerDirectoryGuard GLOBAL = new ServerDirectoryGuard();

    private final Map<Path, DirectoryLockEntry> entries = new HashMap<>();

    ServerDirectoryGuard()
    {
    }

    /**
     * Acquires exclusive access to {@code serverDirectory} on the JVM-wide guard.
     *
     * @param serverDirectory
     *     Target server directory from an explicit runtime manifest.
     * @return Exclusive lease that must be closed after the server process stops.
     *
     * @throws IllegalStateException
     *     If the calling thread already holds this directory or is interrupted while waiting.
     */
    public static Lease acquireGlobal(Path serverDirectory)
    {
        return GLOBAL.acquire(serverDirectory);
    }

    /**
     * Acquires exclusive access to {@code serverDirectory}, serializing concurrent callers fairly.
     *
     * @param serverDirectory
     *     Target server directory.
     * @return Exclusive lease released idempotently on {@link Lease#close()}.
     *
     * @throws IllegalStateException
     *     If the calling thread already holds this directory or is interrupted while waiting.
     */
    public Lease acquire(Path serverDirectory)
    {
        final Path key = canonicalKey(serverDirectory);
        final DirectoryLockEntry entry;
        synchronized (entries)
        {
            entry = entries.computeIfAbsent(key, DirectoryLockEntry::new);
            if (Thread.currentThread().equals(entry.holderThread.get()))
            {
                throw new IllegalStateException(
                    ("LightKeeper server directory '%s' is already in use on this thread. Explicit manifests share one "
                        + "server directory and cannot run two servers concurrently; use automatic discovery for "
                        + "parallel execution.").formatted(key)
                );
            }
            entry.waitersOrHolders++;
        }

        if (!entry.semaphore.tryAcquire())
        {
            LOG.log(
                System.Logger.Level.INFO,
                "LK_PROGRESS: Waiting for exclusive access to explicit server directory ''{0}''; explicit manifests "
                    + "serialize concurrent test classes. Use automatic discovery for parallel execution.",
                key
            );
            try
            {
                entry.semaphore.acquire();
            }
            catch (InterruptedException exception)
            {
                Thread.currentThread().interrupt();
                decrementWaitersOrHolders(entry);
                throw new IllegalStateException(
                    "Interrupted while waiting for exclusive access to server directory '%s'.".formatted(key),
                    exception
                );
            }
        }
        entry.holderThread.set(Thread.currentThread());
        return new Lease(this, entry);
    }

    int trackedDirectoryCount()
    {
        synchronized (entries)
        {
            return entries.size();
        }
    }

    private void release(DirectoryLockEntry entry)
    {
        entry.holderThread.set(null);
        entry.semaphore.release();
        decrementWaitersOrHolders(entry);
    }

    private void decrementWaitersOrHolders(DirectoryLockEntry entry)
    {
        synchronized (entries)
        {
            entry.waitersOrHolders--;
            if (entry.waitersOrHolders <= 0)
            {
                entries.remove(entry.key, entry);
            }
        }
    }

    private static Path canonicalKey(Path serverDirectory)
    {
        final Path normalized = Objects.requireNonNull(serverDirectory, "serverDirectory may not be null.")
            .toAbsolutePath().normalize();
        try
        {
            return normalized.toRealPath();
        }
        catch (IOException ignored)
        {
            // Directory may not exist yet (e.g. during validation failure paths); normalized absolute path suffices.
            return normalized;
        }
    }

    private static final class DirectoryLockEntry
    {
        private final Path key;
        private final Semaphore semaphore = new Semaphore(1, true);
        private final AtomicReference<@Nullable Thread> holderThread = new AtomicReference<>();
        private int waitersOrHolders;

        private DirectoryLockEntry(Path key)
        {
            this.key = key;
        }
    }

    /**
     * Exclusive directory lease released idempotently once the server process has stopped.
     */
    public static final class Lease implements AutoCloseable
    {
        private final ServerDirectoryGuard owner;
        private final DirectoryLockEntry entry;
        private final AtomicBoolean released = new AtomicBoolean();

        private Lease(ServerDirectoryGuard owner, DirectoryLockEntry entry)
        {
            this.owner = owner;
            this.entry = entry;
        }

        @Override
        public void close()
        {
            if (released.compareAndSet(false, true))
            {
                owner.release(entry);
            }
        }
    }
}
