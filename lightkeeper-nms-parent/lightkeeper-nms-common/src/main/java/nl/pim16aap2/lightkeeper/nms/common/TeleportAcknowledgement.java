package nl.pim16aap2.lightkeeper.nms.common;

import java.lang.reflect.Method;
import java.util.function.Supplier;

/** Constructs the acknowledgement for a position packet received by a bot login session. */
@FunctionalInterface
public interface TeleportAcknowledgement
{
    /**
     * Builds the packet the client must send in response to a teleport.
     *
     * @param packet
     *     The position packet received from the server.
     * @return The acknowledgement to send on the connection.
     * @throws ReflectiveOperationException
     *     If the packet cannot be read or the acknowledgement constructed.
     */
    Object createPacket(Object packet)
        throws ReflectiveOperationException;

    /** Resolves packet handles once and creates a handler for each login session. */
    @FunctionalInterface
    interface Resolver
    {
        /**
         * Resolves acknowledgement packet handles for the running server.
         *
         * @param loader
         *     The running server's class loader.
         * @param teleportId
         *     The incoming position packet's ID accessor.
         * @return A supplier of session handlers.
         * @throws ReflectiveOperationException
         *     If the server does not expose the expected packet types.
         */
        Supplier<TeleportAcknowledgement> resolve(ClassLoader loader, Method teleportId)
            throws ReflectiveOperationException;
    }
}
