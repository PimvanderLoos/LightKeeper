package nl.pim16aap2.lightkeeper.nms.v121r7;

import nl.pim16aap2.lightkeeper.nms.common.TeleportAcknowledgement;

import java.lang.reflect.Method;
import java.util.function.Supplier;

/** Resolves the ID-only acknowledgement used by Paper and Spigot 1.21.11. */
public final class TeleportAcknowledgementV1_21_R7
{
    private TeleportAcknowledgementV1_21_R7()
    {
    }

    /**
     * Resolves the single-argument acknowledgement packet constructor.
     *
     * @param loader
     *     The running server's class loader.
     * @param teleportId
     *     The incoming position packet's ID accessor.
     * @return A supplier of ID-only acknowledgement handlers.
     * @throws ReflectiveOperationException
     *     If the packet type or constructor is unavailable.
     */
    public static Supplier<TeleportAcknowledgement> resolve(ClassLoader loader, Method teleportId)
        throws ReflectiveOperationException
    {
        Class<?> packetClass;
        try
        {
            packetClass = Class.forName(
                "net.minecraft.network.protocol.game.ServerboundAcceptTeleportationPacket", false, loader
            );
        }
        catch (ClassNotFoundException exception)
        {
            packetClass = Class.forName(
                "net.minecraft.network.protocol.game.PacketPlayInTeleportAccept", false, loader
            );
        }
        final var constructor = packetClass.getConstructor(int.class);
        final TeleportAcknowledgement handler = packet -> constructor.newInstance(teleportId.invoke(packet));
        return () -> handler;
    }
}
