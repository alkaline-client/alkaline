package alkaline.game.replay;

import alkaline.game.net.PacketBuffer;
import alkaline.game.net.ServerSession;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.zip.Deflater;

/**
 * Records a play session into a {@link ReplayFormat replay file}. Producers (the network thread through
 * {@link #received}, the game thread through {@link #self} and {@link #marker}) only copy the bytes and queue them;
 * one virtual thread encodes, compresses and writes, so neither the network nor the render thread waits on the disk
 * or on deflate.
 *
 * <p>Records keep the order they were queued in. Times come from the producer and are kept monotonic by the writer
 * (a record queued a microsecond late by another thread takes its predecessor's time).
 */
public final class ReplayWriter implements ServerSession.PacketTap, AutoCloseable {
    /** Raw record bytes per block: big enough to compress well, small enough that seeking inflates little. */
    static final int BLOCK_BYTES = 128 << 10;
    /** A block is closed after this long even when small, so a crash loses at most this much. */
    static final long BLOCK_MICROS = 5_000_000L;
    /** Queued records the writer may fall behind by before new ones are dropped (and counted). */
    private static final int QUEUE_LIMIT = 1 << 16;

    private record Pending(int kind, long nanos, byte[] payload) {
    }

    private static final Pending CLOSE = new Pending(-1, 0L, new byte[0]);

    private final long startNanos;
    private final OutputStream file;
    private final LinkedBlockingQueue<Pending> queue = new LinkedBlockingQueue<>(QUEUE_LIMIT);
    private final Thread worker;
    private volatile boolean closed;
    private volatile IOException failure;
    private final java.util.concurrent.atomic.AtomicLong dropped = new java.util.concurrent.atomic.AtomicLong();

    // Writer thread only.
    private final ByteArrayOutputStream raw = new ByteArrayOutputStream(BLOCK_BYTES + (16 << 10));
    private final Deflater deflater = new Deflater(Deflater.BEST_SPEED);
    private byte[] compressed = new byte[BLOCK_BYTES];
    private long offset;
    private long lastMicros;
    private long blockFirst = -1;
    private final List<long[]> blocks = new ArrayList<>();
    private final List<Object[]> markers = new ArrayList<>();

    /**
     * Creates {@code path} (replacing it) and starts recording.
     *
     * @param startNanos the {@link System#nanoTime} that is time zero
     */
    public ReplayWriter(Path path, long startNanos, long startEpochMillis, String server, String player)
            throws IOException {
        this.startNanos = startNanos;
        file = new java.io.BufferedOutputStream(Files.newOutputStream(path, StandardOpenOption.CREATE,
                StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE), 64 << 10);
        try {
            ByteArrayOutputStream header = new ByteArrayOutputStream();
            DataOutputStream out = new DataOutputStream(header);
            out.writeInt(ReplayFormat.HEADER_MAGIC);
            out.writeShort(ReplayFormat.VERSION);
            out.writeShort(ReplayFormat.PROTOCOL);
            out.writeLong(startEpochMillis);
            writeString(out, server);
            writeString(out, player);
            header.writeTo(file);
            offset = header.size();
        } catch (IOException | RuntimeException failed) {
            file.close();
            throw failed;
        }
        worker = Thread.ofVirtual().name("alkaline-replay-writer").start(this::drain);
    }

    @Override
    public void received(long nanos, PacketBuffer packet) {
        offer(ReplayFormat.SERVER_PACKET, nanos, packet.copyRemaining());
    }

    /** Records the local player at the end of a tick. */
    public void self(long nanos, SelfState state) {
        offer(ReplayFormat.SELF_STATE, nanos, state.encode());
    }

    /** Records a marker the player set, shown on the timeline. */
    public void marker(long nanos, String label) {
        offer(ReplayFormat.MARKER, nanos, label.getBytes(StandardCharsets.UTF_8));
    }

    /** Records dropped because the writer fell behind or had failed. */
    public long dropped() {
        return dropped.get();
    }

    /** Why writing stopped, or null while it works. */
    public IOException failure() {
        return failure;
    }

    private void offer(int kind, long nanos, byte[] payload) {
        if (closed || failure != null || !queue.offer(new Pending(kind, nanos, payload))) {
            dropped.incrementAndGet();
        }
    }

    private void drain() {
        try {
            while (true) {
                Pending next = queue.take();
                if (next == CLOSE) {
                    break;
                }
                append(next);
            }
            endBlock();
            writeIndex();
        } catch (IOException failed) {
            failure = failed;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } finally {
            deflater.end();
            try {
                file.close();
            } catch (IOException failed) {
                if (failure == null) {
                    failure = failed;
                }
            }
        }
    }

    private void append(Pending record) throws IOException {
        long micros = Math.max(lastMicros, Math.max(0L, (record.nanos - startNanos) / 1_000L));
        if (blockFirst >= 0 && (raw.size() >= BLOCK_BYTES || micros - blockFirst >= BLOCK_MICROS)) {
            endBlock();
        }
        if (blockFirst < 0) {
            blockFirst = micros;
            lastMicros = micros; // a block's first delta is from its own first time
        }
        raw.write(record.kind);
        writeVarLong(raw, micros - lastMicros);
        writeVarLong(raw, record.payload.length);
        raw.write(record.payload);
        lastMicros = micros;
        if (record.kind == ReplayFormat.MARKER) {
            markers.add(new Object[]{micros, new String(record.payload, StandardCharsets.UTF_8)});
        }
    }

    private void endBlock() throws IOException {
        if (blockFirst < 0) {
            return;
        }
        byte[] input = raw.toByteArray();
        deflater.reset();
        deflater.setInput(input);
        deflater.finish();
        int length = 0;
        while (!deflater.finished()) {
            if (length == compressed.length) {
                compressed = java.util.Arrays.copyOf(compressed, compressed.length * 2);
            }
            length += deflater.deflate(compressed, length, compressed.length - length);
        }
        DataOutputStream out = new DataOutputStream(file);
        out.writeInt(length);
        out.writeInt(input.length);
        out.writeLong(blockFirst);
        out.writeLong(lastMicros);
        out.write(compressed, 0, length);
        blocks.add(new long[]{offset, blockFirst, lastMicros});
        offset += ReplayFormat.BLOCK_HEADER_BYTES + length;
        raw.reset();
        blockFirst = -1;
    }

    private void writeIndex() throws IOException {
        DataOutputStream out = new DataOutputStream(file);
        long indexOffset = offset;
        out.writeInt(ReplayFormat.INDEX_MAGIC);
        out.writeInt(blocks.size());
        for (long[] block : blocks) {
            out.writeLong(block[0]);
            out.writeLong(block[1]);
            out.writeLong(block[2]);
        }
        out.writeInt(markers.size());
        for (Object[] marker : markers) {
            out.writeLong((Long) marker[0]);
            writeString(out, (String) marker[1]);
        }
        out.writeLong(indexOffset);
        out.writeInt(ReplayFormat.TRAILER_MAGIC);
        out.flush();
    }

    /** Stops recording: everything queued so far is written, then the index. Blocks until the file is complete. */
    @Override
    public void close() throws IOException {
        if (closed) {
            return;
        }
        closed = true;
        try {
            queue.put(CLOSE);
            worker.join();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted while finishing the replay.", interrupted);
        }
        if (failure != null) {
            throw failure;
        }
    }

    static void writeString(DataOutputStream out, String value) throws IOException {
        byte[] bytes = (value == null ? "" : value).getBytes(StandardCharsets.UTF_8);
        if (bytes.length > 0xFFFF) {
            throw new IOException("Replay strings are at most 65535 bytes.");
        }
        out.writeShort(bytes.length);
        out.write(bytes);
    }

    private static void writeVarLong(ByteArrayOutputStream out, long value) {
        while ((value & ~0x7FL) != 0) {
            out.write((int) (value & 0x7F) | 0x80);
            value >>>= 7;
        }
        out.write((int) value);
    }
}
