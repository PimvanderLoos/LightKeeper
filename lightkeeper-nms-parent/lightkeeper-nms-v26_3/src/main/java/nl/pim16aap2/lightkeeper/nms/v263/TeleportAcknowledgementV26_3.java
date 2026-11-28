package nl.pim16aap2.lightkeeper.nms.v263;

import nl.pim16aap2.lightkeeper.nms.common.TeleportAcknowledgement;

import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.util.Set;
import java.util.function.Supplier;

/** Builds position-bearing teleport acknowledgements for Minecraft 26.3. */
public final class TeleportAcknowledgementV26_3 implements TeleportAcknowledgement
{
    /** Incoming teleport ID accessor. */
    private final Method teleportId;
    /** Outgoing packet constructor accepting an ID and absolute position. */
    private final Constructor<?> acknowledgement;
    /** Reflection surface used to compute the client position. */
    private final PositionHandles handles;

    /** Last position, confined to the session's Netty event loop. */
    private Object position;

    private TeleportAcknowledgementV26_3(Method teleportId, Constructor<?> acknowledgement, PositionHandles handles)
    {
        this.teleportId = teleportId;
        this.acknowledgement = acknowledgement;
        this.handles = handles;
        this.position = handles.origin();
    }

    /**
     * Resolves the position-bearing packet constructor and position handles.
     *
     * @param loader
     *     The running server's class loader.
     * @param teleportId
     *     The incoming position packet's ID accessor.
     * @return A supplier of independent session handlers.
     * @throws ReflectiveOperationException
     *     If the runtime lacks the 26.3 teleport packet API.
     */
    public static Supplier<TeleportAcknowledgement> resolve(ClassLoader loader, Method teleportId)
        throws ReflectiveOperationException
    {
        final Class<?> packet = Class.forName(
            "net.minecraft.network.protocol.game.ServerboundAcceptTeleportationPacket", false, loader
        );
        final Constructor<?> constructor = packet.getConstructor(
            int.class, double.class, double.class, double.class, float.class, float.class
        );
        final PositionHandles handles = PositionHandles.resolve(loader, teleportId.getDeclaringClass());
        return () -> new TeleportAcknowledgementV26_3(teleportId, constructor, handles);
    }

    /** {@inheritDoc} */
    @Override
    public Object createPacket(Object packet)
        throws ReflectiveOperationException
    {
        position = handles.calculateAbsolute().invoke(
            null, position, handles.change().invoke(packet), handles.relatives().invoke(packet)
        );
        final Object coordinates = handles.coordinates().invoke(position);
        return acknowledgement.newInstance(
            teleportId.invoke(packet),
            handles.x().invoke(coordinates),
            handles.y().invoke(coordinates),
            handles.z().invoke(coordinates),
            handles.yRot().invoke(position),
            handles.xRot().invoke(position)
        );
    }

    /** Reflective handles shared by the sessions of one driver. */
    private record PositionHandles(
        Method change,
        Method relatives,
        Method calculateAbsolute,
        Method coordinates,
        Method x,
        Method y,
        Method z,
        Method yRot,
        Method xRot,
        Object origin
    )
    {
        private static PositionHandles resolve(ClassLoader loader, Class<?> positionPacket)
            throws ReflectiveOperationException
        {
            final Class<?> change = Class.forName("net.minecraft.world.entity.PositionMoveRotation", false, loader);
            final Class<?> vector = Class.forName("net.minecraft.world.phys.Vec3", false, loader);
            final Object zero = vector.getField("ZERO").get(null);
            return new PositionHandles(
                positionPacket.getMethod("change"),
                positionPacket.getMethod("relatives"),
                change.getMethod("calculateAbsolute", change, change, Set.class),
                change.getMethod("position"),
                vector.getMethod("x"),
                vector.getMethod("y"),
                vector.getMethod("z"),
                change.getMethod("yRot"),
                change.getMethod("xRot"),
                change.getConstructor(vector, vector, float.class, float.class).newInstance(zero, zero, 0F, 0F)
            );
        }
    }
}
