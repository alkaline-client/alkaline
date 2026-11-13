package alkaline.protocol.modern;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Which signed chat messages the client has seen (ported from 26.3 {@code LastSeenMessagesTracker} and
 * {@code LastSeenMessages}). The server validates this state with every chat message and command, signed or
 * not, and disconnects a client whose acknowledgements drift; it also counts unacknowledged signed messages and
 * disconnects past 4096, so a client that never signs still has to acknowledge what others sign.
 *
 * <p>Reader thread for {@link #addPending}, any thread for {@link #update}: synchronized.
 */
final class LastSeenTracker {
    /** {@code LastSeenMessages.Update}: messages since the last update, which of the 20 slots are seen, checksum. */
    record Update(int offset, byte[] acknowledged, byte checksum, List<byte[]> lastSeen) {
    }

    static final int SIZE = 20;

    private final byte[][] tracked = new byte[SIZE][];
    private final boolean[] pending = new boolean[SIZE];
    private int tail;
    private int offset;
    private byte[] lastTracked;

    /** Records a received signature; returns whether it was new (vanilla skips repeats of the last one). */
    synchronized boolean addPending(byte[] signature) {
        if (Arrays.equals(signature, lastTracked)) {
            return false;
        }
        lastTracked = signature;
        int index = tail;
        tail = (index + 1) % SIZE;
        offset++;
        tracked[index] = signature;
        pending[index] = true;
        return true;
    }

    synchronized int offset() {
        return offset;
    }

    /** The offset to acknowledge, cleared (Chat Ack). */
    synchronized int takeOffset() {
        int value = offset;
        offset = 0;
        return value;
    }

    /** The update a chat message or signed command carries; marks every tracked message acknowledged. */
    synchronized Update update() {
        int value = takeOffset();
        byte[] acknowledged = new byte[(SIZE + 7) / 8];
        List<byte[]> seen = new ArrayList<>(SIZE);
        for (int i = 0; i < SIZE; i++) {
            int index = (tail + i) % SIZE;
            if (tracked[index] != null) {
                acknowledged[i >> 3] |= (byte) (1 << (i & 7));
                seen.add(tracked[index]);
                pending[index] = false;
            }
        }
        return new Update(value, acknowledged, checksum(seen), seen);
    }

    /** {@code LastSeenMessages.computeChecksum}: 31-based hash of each signature's Arrays.hashCode, never 0. */
    static byte checksum(List<byte[]> signatures) {
        int checksum = 1;
        for (byte[] signature : signatures) {
            checksum = 31 * checksum + Arrays.hashCode(signature);
        }
        byte value = (byte) checksum;
        return value == 0 ? 1 : value;
    }
}
