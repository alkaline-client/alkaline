package alkaline.game.replay;

import java.nio.ByteBuffer;

/**
 * The local player as a replay needs it to draw them again: the server sends everyone's movement except the
 * viewer's own, so each tick records where the viewer was, where they looked and what their arm and item did.
 *
 * @param flags {@link #ON_GROUND}, {@link #SNEAKING}, {@link #SPRINTING}, {@link #USING_ITEM}
 */
public record SelfState(double x, double y, double z, float yaw, float pitch, float swingProgress, int heldSlot,
                        int flags) {
    public static final int ON_GROUND = 1;
    public static final int SNEAKING = 2;
    public static final int SPRINTING = 4;
    public static final int USING_ITEM = 8;
    /** Payload bytes of one state. */
    public static final int BYTES = 3 * Double.BYTES + 3 * Float.BYTES + 2;

    public byte[] encode() {
        return ByteBuffer.allocate(BYTES).putDouble(x).putDouble(y).putDouble(z).putFloat(yaw).putFloat(pitch)
                .putFloat(swingProgress).put((byte) heldSlot).put((byte) flags).array();
    }

    public static SelfState decode(byte[] payload) {
        if (payload.length != BYTES) {
            throw new IllegalArgumentException("A self state is " + BYTES + " bytes, not " + payload.length + ".");
        }
        ByteBuffer in = ByteBuffer.wrap(payload);
        return new SelfState(in.getDouble(), in.getDouble(), in.getDouble(), in.getFloat(), in.getFloat(),
                in.getFloat(), in.get(), in.get() & 0xFF);
    }
}
