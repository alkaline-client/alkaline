package alkaline.game.data.nbt;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayInputStream;
import java.io.DataInput;
import java.io.DataInputStream;
import java.io.DataOutput;
import java.io.DataOutputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

/**
 * Reads and writes NBT: a root compound with a name (always empty here), as save files hold it raw or
 * gzip-compressed and as packets carry it.
 *
 * <p>Input is untrusted (servers send it; saves can be edited), so reading is bounded twice. Each read has a
 * budget of bytes it may allocate, charged before every array or list is allocated, so a forged length fails
 * fast instead of exhausting memory; and nesting deeper than {@link #MAX_DEPTH} fails. Each tag costs
 * {@link #TAG_COST} plus its payload (a string two bytes per character, a list four bytes per element). That is
 * less than vanilla charges for the same data, so anything a vanilla client accepts under the same limit passes.
 */
public final class NbtIo {
    /** The default budget, and the most a compressed file may inflate to: vanilla's 2 MiB packet limit. */
    public static final long DEFAULT_BUDGET = 2L << 20;
    static final int MAX_DEPTH = 512;
    static final long TAG_COST = 8;

    private NbtIo() {
    }

    public static NbtCompound read(DataInput input) throws IOException {
        return read(input, DEFAULT_BUDGET);
    }

    /** Reads a root compound, allocating at most {@code budget} bytes for it. */
    public static NbtCompound read(DataInput input, long budget) throws IOException {
        if (budget < 0) {
            throw new IllegalArgumentException("Negative NBT budget " + budget);
        }
        Reader reader = new Reader(input, budget);
        byte type = input.readByte();
        if (type != Nbt.COMPOUND) {
            throw new IOException("NBT root must be a compound, not tag type " + type);
        }
        reader.string();  // the root's name
        return (NbtCompound) reader.payload(type, 0, "root");
    }

    /**
     * Reads one tag as 26.x sends it on the network: a type byte and the payload, with no root name. The root may
     * be any type (a text component is often a bare string). Returns null for the single {@code END} byte that
     * means none.
     */
    public static Nbt readUnnamed(DataInput input, long budget) throws IOException {
        if (budget < 0) {
            throw new IllegalArgumentException("Negative NBT budget " + budget);
        }
        byte type = input.readByte();
        if (type == Nbt.END) {
            return null;
        }
        return new Reader(input, budget).payload(type, 0, "root");
    }

    /** Writes {@code value} as {@link #readUnnamed} reads it; null writes the {@code END} byte. */
    public static void writeUnnamed(Nbt value, DataOutput output) throws IOException {
        if (value == null) {
            output.writeByte(Nbt.END);
            return;
        }
        output.writeByte(value.type());
        payload(value, output);
    }

    /** Reads an uncompressed file, or returns null when it does not exist. */
    public static NbtCompound readFile(Path file) throws IOException {
        try (DataInputStream input = new DataInputStream(new BufferedInputStream(Files.newInputStream(file)))) {
            return read(input);
        } catch (NoSuchFileException missing) {
            return null;
        }
    }

    /**
     * Reads a gzip-compressed root compound (level.dat, player data). The stream is read to its end so a damaged
     * gzip trailer is reported, and it may not inflate past {@link #DEFAULT_BUDGET}.
     */
    public static NbtCompound readCompressed(InputStream compressed) throws IOException {
        try (DataInputStream input = new DataInputStream(new BufferedInputStream(
                new Capped(new GZIPInputStream(compressed), DEFAULT_BUDGET)))) {
            NbtCompound root = read(input);
            input.transferTo(OutputStream.nullOutputStream());
            return root;
        }
    }

    public static void write(NbtCompound root, DataOutput output) throws IOException {
        output.writeByte(Nbt.COMPOUND);
        output.writeUTF("");
        payload(root, output);
    }

    public static void writeFile(NbtCompound root, Path file) throws IOException {
        try (DataOutputStream output = new DataOutputStream(new BufferedOutputStream(Files.newOutputStream(file)))) {
            write(root, output);
        }
    }

    /** Writes {@code root} gzip-compressed and closes {@code compressed}. */
    public static void writeCompressed(NbtCompound root, OutputStream compressed) throws IOException {
        try (DataOutputStream output = new DataOutputStream(new BufferedOutputStream(new GZIPOutputStream(compressed)))) {
            write(root, output);
        }
    }

    private static void payload(Nbt value, DataOutput output) throws IOException {
        switch (value) {
            case NbtNumber.OfByte number -> output.writeByte(number.value());
            case NbtNumber.OfShort number -> output.writeShort(number.value());
            case NbtNumber.OfInt number -> output.writeInt(number.value());
            case NbtNumber.OfLong number -> output.writeLong(number.value());
            case NbtNumber.OfFloat number -> output.writeFloat(number.value());
            case NbtNumber.OfDouble number -> output.writeDouble(number.value());
            case NbtString string -> output.writeUTF(string.value());
            case NbtByteArray array -> {
                output.writeInt(array.value().length);
                output.write(array.value());
            }
            case NbtIntArray array -> {
                output.writeInt(array.value().length);
                for (int element : array.value()) {
                    output.writeInt(element);
                }
            }
            case NbtLongArray array -> {
                output.writeInt(array.value().length);
                for (long element : array.value()) {
                    output.writeLong(element);
                }
            }
            case NbtList list -> {
                output.writeByte(list.elementType());
                output.writeInt(list.size());
                for (Nbt element : list.elements()) {
                    payload(element, output);
                }
            }
            case NbtCompound compound -> {
                for (Map.Entry<String, Nbt> child : compound.children().entrySet()) {
                    output.writeByte(child.getValue().type());
                    output.writeUTF(child.getKey());
                    payload(child.getValue(), output);
                }
                output.writeByte(Nbt.END);
            }
        }
    }

    /** One read: its input and what is left of its budget. */
    private static final class Reader {
        private final DataInput input;
        private long budget;

        Reader(DataInput input, long budget) {
            this.input = input;
            this.budget = budget;
        }

        private void charge(long bytes) throws IOException {
            if (bytes > budget) {
                throw new IOException("NBT data too big: it needs more than the " + budget + " bytes left");
            }
            budget -= bytes;
        }

        /** The payload of a tag of {@code type}, read at nesting {@code depth}; {@code path} names it in errors. */
        Nbt payload(byte type, int depth, String path) throws IOException {
            charge(TAG_COST);
            return switch (type) {
                case Nbt.BYTE -> new NbtNumber.OfByte(input.readByte());
                case Nbt.SHORT -> new NbtNumber.OfShort(input.readShort());
                case Nbt.INT -> new NbtNumber.OfInt(input.readInt());
                case Nbt.LONG -> new NbtNumber.OfLong(input.readLong());
                case Nbt.FLOAT -> new NbtNumber.OfFloat(input.readFloat());
                case Nbt.DOUBLE -> new NbtNumber.OfDouble(input.readDouble());
                case Nbt.STRING -> new NbtString(string());
                case Nbt.BYTE_ARRAY -> {
                    byte[] array = new byte[length(1, path)];
                    input.readFully(array);
                    yield new NbtByteArray(array);
                }
                case Nbt.INT_ARRAY -> {
                    int[] array = new int[length(4, path)];
                    for (int index = 0; index < array.length; index++) {
                        array[index] = input.readInt();
                    }
                    yield new NbtIntArray(array);
                }
                case Nbt.LONG_ARRAY -> {
                    long[] array = new long[length(8, path)];
                    for (int index = 0; index < array.length; index++) {
                        array[index] = input.readLong();
                    }
                    yield new NbtLongArray(array);
                }
                case Nbt.LIST -> list(depth, path);
                case Nbt.COMPOUND -> compound(depth, path);
                default -> throw new IOException("Unknown NBT tag type " + type + " at " + path);
            };
        }

        private NbtList list(int depth, String path) throws IOException {
            nest(depth, path);
            byte elementType = input.readByte();
            if (elementType < Nbt.END || elementType > Nbt.LONG_ARRAY) {
                throw new IOException("Unknown NBT list element type " + elementType + " at " + path);
            }
            int size = length(4, path);
            if (elementType == Nbt.END && size > 0) {
                throw new IOException("NBT list of " + size + " elements has no element type at " + path);
            }
            NbtList list = new NbtList(elementType, size);
            List<Nbt> elements = list.elements();
            for (int index = 0; index < size; index++) {
                elements.add(payload(elementType, depth + 1, path + "[" + index + "]"));
            }
            return list;
        }

        private NbtCompound compound(int depth, String path) throws IOException {
            nest(depth, path);
            NbtCompound compound = new NbtCompound();
            Map<String, Nbt> children = compound.children();
            for (byte type; (type = input.readByte()) != Nbt.END; ) {
                charge(TAG_COST);
                String key = string();
                children.put(key, payload(type, depth + 1, path + "." + key));
            }
            return compound;
        }

        private static void nest(int depth, String path) throws IOException {
            if (depth > MAX_DEPTH) {
                throw new IOException("NBT nested deeper than " + MAX_DEPTH + " at " + path);
            }
        }

        /** An array or list length, with {@code elementBytes} per element charged before anything is allocated. */
        private int length(int elementBytes, String path) throws IOException {
            int length = input.readInt();
            if (length < 0) {
                throw new IOException("Negative NBT length " + length + " at " + path);
            }
            charge((long) length * elementBytes);
            return length;
        }

        /**
         * A string in Java's modified UTF-8, charged two bytes per character. Its character count is unknown
         * until decoded, so the least it can be (a third of its encoded length) is charged first.
         */
        String string() throws IOException {
            int encoded = input.readUnsignedShort();
            long least = (encoded + 2) / 3;
            charge(2 * least);
            byte[] bytes = new byte[encoded + 2];
            bytes[0] = (byte) (encoded >>> 8);
            bytes[1] = (byte) encoded;
            input.readFully(bytes, 2, encoded);
            String text = new DataInputStream(new ByteArrayInputStream(bytes)).readUTF();
            charge(2 * (text.length() - least));
            return text;
        }
    }

    /** Passes at most {@code limit} bytes through, and fails rather than end early when the source has more. */
    private static final class Capped extends FilterInputStream {
        private long left;

        Capped(InputStream source, long limit) {
            super(source);
            left = limit;
        }

        @Override
        public int read() throws IOException {
            byte[] one = new byte[1];
            return read(one, 0, 1) < 0 ? -1 : one[0] & 0xFF;
        }

        @Override
        public int read(byte[] buffer, int offset, int length) throws IOException {
            if (length == 0) {
                return 0;
            }
            if (left == 0) {
                if (super.read() >= 0) {
                    throw new IOException("Compressed NBT inflates past " + DEFAULT_BUDGET + " bytes");
                }
                return -1;
            }
            int count = super.read(buffer, offset, (int) Math.min(length, left));
            if (count > 0) {
                left -= count;
            }
            return count;
        }

        @Override
        public long skip(long count) throws IOException {
            if (count <= 0) {
                return 0;
            }
            int chunk = (int) Math.min(count, 8192);
            return Math.max(read(new byte[chunk], 0, chunk), 0);
        }
    }
}
