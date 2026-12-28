package nl.pim16aap2.lightkeeper.provisioning.serverprovider;

import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Active reservation of a local TCP/UDP port pair ({@code server-port} and {@code query.port}) for a server session.
 *
 * <p>Holding this reservation until the owning session stops prevents concurrent sessions in the same JVM or sharing
 * the same lock file from assigning the same ephemeral port before Minecraft binds it.
 */
public final class ServerPortReservation implements AutoCloseable
{
    private final int port;
    private final Runnable releaseAction;
    private final AtomicBoolean closed = new AtomicBoolean();

    ServerPortReservation(int port, Runnable releaseAction)
    {
        if (port <= 0 || port > 65_535)
        {
            throw new IllegalArgumentException("Reserved port must be in range 1..65535, got " + port + ".");
        }
        this.port = port;
        this.releaseAction = Objects.requireNonNull(releaseAction, "releaseAction may not be null.");
    }

    /**
     * Returns the reserved local port number.
     *
     * @return Reserved port in range {@code 1..65535}.
     */
    public int port()
    {
        return port;
    }

    /**
     * Releases the port reservation idempotently.
     */
    @Override
    public void close()
    {
        if (closed.compareAndSet(false, true))
        {
            releaseAction.run();
        }
    }
}
