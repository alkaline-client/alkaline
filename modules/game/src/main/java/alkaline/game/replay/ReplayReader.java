package alkaline.game.replay;

import java.io.EOFException;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.DataFormatException;
import java.util.zip.Inflater;

/**
 * Reads a {@link ReplayFormat replay file}: its header, its blocks (from the index, or by scanning when the recording
 * never finished) and the records in them. Seeking is by block: {@link #records(long, Visitor)} starts at the first
 * block that reaches the asked time, and the caller replays from there (a player rebuilding the world replays from
 * the start, or from a snapshot, up to that time).
 */
public final class ReplayReader implements AutoCloseable {
    /** One compressed block: where it is and the times of its first and last records (microseconds). */
    public record Block(long offset, long firstMicros, long lastMicros) {
    }

    public record Marker(long micros, String label) {
    }

    /** One record: its {@link ReplayFormat} kind, time in microseconds, and payload. */
    public record Record(int kind, long micros, byte[] payload) {
    }

    @FunctionalInterface
    public interface Visitor {
        /** Returns false to stop reading. */
        boolean visit(Record record) throws IOException;
    }

    private final RandomAccessFile file;
    private final int version;
    private final long startEpochMillis;
    private final String server;
    private final String player;
    private final List<Block> blocks;
    private final List<Marker> markers;
    private final boolean finished;

    public ReplayReader(Path path) throws IOException {
        file = new RandomAccessFile(path.toFile(), "r");
        try {
            if (file.readInt() != ReplayFormat.HEADER_MAGIC) {
                throw new IOException("Not an Alkaline replay.");
            }
            version = file.readUnsignedShort();
            if (version != ReplayFormat.VERSION) {
                throw new IOException("Replay version " + version + " is not supported.");
            }
            int protocol = file.readUnsignedShort();
            if (protocol != ReplayFormat.PROTOCOL) {
                throw new IOException("Replay of protocol " + protocol + ", not 47.");
            }
            startEpochMillis = file.readLong();
            server = readString(file);
            player = readString(file);
            long firstBlock = file.getFilePointer();
            List<Block> indexed = new ArrayList<>();
            List<Marker> marked = new ArrayList<>();
            finished = readIndex(indexed, marked);
            if (finished) {
                blocks = List.copyOf(indexed);
                markers = List.copyOf(marked);
            } else {
                blocks = List.copyOf(scan(firstBlock));
                markers = List.copyOf(scanMarkers());
            }
        } catch (IOException | RuntimeException failure) {
            file.close();
            throw failure;
        }
    }

    public long startEpochMillis() {
        return startEpochMillis;
    }

    public String server() {
        return server;
    }

    public String player() {
        return player;
    }

    public List<Block> blocks() {
        return blocks;
    }

    public List<Marker> markers() {
        return markers;
    }

    /** Whether the writer closed the file (it has an index); false for a recording cut short. */
    public boolean finished() {
        return finished;
    }

    /** The time of the last record, in microseconds. */
    public long durationMicros() {
        return blocks.isEmpty() ? 0L : blocks.getLast().lastMicros();
    }

    /** Reads every record from the first block that reaches {@code fromMicros} on, in order, until told to stop. */
    public void records(long fromMicros, Visitor visitor) throws IOException {
        Inflater inflater = new Inflater();
        try {
            for (Block block : blocks) {
                if (block.lastMicros() < fromMicros) {
                    continue;
                }
                byte[] raw = inflate(block, inflater);
                long micros = block.firstMicros();
                long[] value = new long[1];
                int at = 0;
                while (at < raw.length) {
                    int kind = raw[at++] & 0xFF;
                    at = readVarLong(raw, at, value);
                    micros += value[0];
                    at = readVarLong(raw, at, value);
                    if (value[0] < 0 || value[0] > raw.length - at) {
                        throw new IOException("A replay record runs past its block.");
                    }
                    int length = (int) value[0];
                    byte[] payload = java.util.Arrays.copyOfRange(raw, at, at + length);
                    at += length;
                    if (!visitor.visit(new Record(kind, micros, payload))) {
                        return;
                    }
                }
            }
        } finally {
            inflater.end();
        }
    }

    private byte[] inflate(Block block, Inflater inflater) throws IOException {
        file.seek(block.offset());
        int compressedLength = file.readInt();
        int rawLength = file.readInt();
        if (compressedLength < 0 || rawLength < 0 || rawLength > 64 << 20) {
            throw new IOException("A replay block has an impossible size.");
        }
        file.skipBytes(16);
        byte[] compressed = new byte[compressedLength];
        file.readFully(compressed);
        byte[] raw = new byte[rawLength];
        inflater.reset();
        inflater.setInput(compressed);
        try {
            int done = 0;
            while (done < rawLength) {
                int read = inflater.inflate(raw, done, rawLength - done);
                if (read == 0 && (inflater.finished() || inflater.needsInput())) {
                    throw new IOException("A replay block is shorter than it says.");
                }
                done += read;
            }
        } catch (DataFormatException corrupt) {
            throw new IOException("A replay block is corrupt.", corrupt);
        }
        return raw;
    }

    private boolean readIndex(List<Block> into, List<Marker> marked) throws IOException {
        long length = file.length();
        if (length < ReplayFormat.TRAILER_BYTES) {
            return false;
        }
        file.seek(length - ReplayFormat.TRAILER_BYTES);
        long indexOffset = file.readLong();
        if (file.readInt() != ReplayFormat.TRAILER_MAGIC || indexOffset < 0 || indexOffset >= length) {
            return false;
        }
        file.seek(indexOffset);
        if (file.readInt() != ReplayFormat.INDEX_MAGIC) {
            return false;
        }
        int count = file.readInt();
        for (int index = 0; index < count; index++) {
            into.add(new Block(file.readLong(), file.readLong(), file.readLong()));
        }
        int markerCount = file.readInt();
        for (int index = 0; index < markerCount; index++) {
            marked.add(new Marker(file.readLong(), readString(file)));
        }
        return true;
    }

    /** Walks the blocks of an unfinished recording, keeping every complete one. */
    private List<Block> scan(long from) throws IOException {
        List<Block> found = new ArrayList<>();
        long at = from;
        long length = file.length();
        while (at + ReplayFormat.BLOCK_HEADER_BYTES <= length) {
            file.seek(at);
            int compressedLength = file.readInt();
            file.readInt();
            long first = file.readLong();
            long last = file.readLong();
            long end = at + ReplayFormat.BLOCK_HEADER_BYTES + (long) compressedLength;
            if (compressedLength < 0 || end > length) {
                break; // the block being written when the recording stopped
            }
            found.add(new Block(at, first, last));
            at = end;
        }
        return found;
    }

    private List<Marker> scanMarkers() throws IOException {
        List<Marker> found = new ArrayList<>();
        records(0L, record -> {
            if (record.kind() == ReplayFormat.MARKER) {
                found.add(new Marker(record.micros(), new String(record.payload(), StandardCharsets.UTF_8)));
            }
            return true;
        });
        return found;
    }

    private static String readString(java.io.DataInput in) throws IOException {
        byte[] bytes = new byte[in.readUnsignedShort()];
        in.readFully(bytes);
        return new String(bytes, StandardCharsets.UTF_8);
    }

    private static int readVarLong(byte[] data, int at, long[] out) throws IOException {
        long value = 0;
        for (int shift = 0; shift < 64; shift += 7) {
            if (at >= data.length) {
                throw new EOFException("A replay record ends inside a number.");
            }
            int b = data[at++] & 0xFF;
            value |= (long) (b & 0x7F) << shift;
            if ((b & 0x80) == 0) {
                out[0] = value;
                return at;
            }
        }
        throw new IOException("A replay number is too long.");
    }

    @Override
    public void close() throws IOException {
        file.close();
    }
}
