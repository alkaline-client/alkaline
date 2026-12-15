package alkaline.version;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Alkaline's version store: every supported release in one binary file (decision 0029, {@code
 * docs/version-store.md}). The content is a tree of maps, lists, strings, integers, doubles and booleans; the
 * root maps each release id to its version tree.
 *
 * <p>The file is a pool of distinct values. Each value is written once, after the values it contains, and
 * referred to by its index. Identical content therefore costs one reference no matter how many releases (or how
 * many states inside one release) contain it: a block unchanged between 26.3 and 26.4 is stored once, and so is
 * every shape, sound set and name. Releases are deltas over shared content without patch chains: any release
 * decodes on its own.
 *
 * <p>Layout: magic {@code AKVS}, format byte, value count (varint), the values, root reference (varint). A value
 * is a tag byte and its payload; integers are zigzag varints, doubles 8 bytes big-endian, strings UTF-8 with a
 * varint length, lists a varint count and element references, maps a varint count and (key string reference,
 * value reference) pairs in order. Decoding shares identical values as the same Java object.
 */
public final class VersionStore {
    static final int FORMAT = 1;
    private static final byte[] MAGIC = {'A', 'K', 'V', 'S'};
    private static final int MAX_VALUES = 1 << 24;

    private static final int NULL = 0;
    private static final int FALSE = 1;
    private static final int TRUE = 2;
    private static final int INTEGER = 3;
    private static final int DOUBLE = 4;
    private static final int STRING = 5;
    private static final int LIST = 6;
    private static final int MAP = 7;

    private VersionStore() {
    }

    // ---- writing -----------------------------------------------------------------------------------------------

    /** Writes {@code root} (maps with string keys, lists, strings, numbers, booleans, null). */
    public static void write(Object root, OutputStream out) throws IOException {
        Encoder encoder = new Encoder();
        int rootRef = encoder.intern(root);
        DataOutputStream data = new DataOutputStream(out);
        data.write(MAGIC);
        data.writeByte(FORMAT);
        varint(data, encoder.count);
        encoder.values.writeTo(data);
        varint(data, rootRef);
        data.flush();
    }

    public static byte[] toBytes(Object root) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try {
            write(root, out);
        } catch (IOException impossible) {
            throw new UncheckedIOException(impossible);
        }
        return out.toByteArray();
    }

    /** Interns values by content; a value's children are always written before it. */
    private static final class Encoder {
        private final Map<Object, Integer> refs = new HashMap<>();
        private final ByteArrayOutputStream values = new ByteArrayOutputStream(1 << 20);
        private final DataOutputStream out = new DataOutputStream(values);
        private int count;

        int intern(Object value) throws IOException {
            Object key = key(value);
            Integer known = refs.get(key);
            if (known != null) {
                return known;
            }
            byte[] encoded = encode(value);
            out.write(encoded);
            int ref = count++;
            refs.put(key, ref);
            return ref;
        }

        private byte[] encode(Object value) throws IOException {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            DataOutputStream data = new DataOutputStream(bytes);
            switch (value) {
                case null -> data.writeByte(NULL);
                case Boolean flag -> data.writeByte(flag ? TRUE : FALSE);
                case Long number -> {
                    data.writeByte(INTEGER);
                    varlong(data, number << 1 ^ number >> 63);
                }
                case Integer number -> {
                    data.writeByte(INTEGER);
                    long wide = number;
                    varlong(data, wide << 1 ^ wide >> 63);
                }
                case Double number -> {
                    data.writeByte(DOUBLE);
                    data.writeDouble(number);
                }
                case Float number -> {
                    data.writeByte(DOUBLE);
                    data.writeDouble(Double.parseDouble(number.toString()));
                }
                case String text -> {
                    data.writeByte(STRING);
                    byte[] utf8 = text.getBytes(StandardCharsets.UTF_8);
                    varint(data, utf8.length);
                    data.write(utf8);
                }
                case List<?> list -> {
                    int[] children = new int[list.size()];
                    for (int index = 0; index < children.length; index++) {
                        children[index] = intern(list.get(index));
                    }
                    data.writeByte(LIST);
                    varint(data, children.length);
                    for (int child : children) {
                        varint(data, child);
                    }
                }
                case Map<?, ?> map -> {
                    int[] children = new int[map.size() * 2];
                    int index = 0;
                    for (Map.Entry<?, ?> entry : map.entrySet()) {
                        if (!(entry.getKey() instanceof String)) {
                            throw new IllegalArgumentException("Map keys must be strings: " + entry.getKey());
                        }
                        children[index++] = intern(entry.getKey());
                        children[index++] = intern(entry.getValue());
                    }
                    data.writeByte(MAP);
                    varint(data, map.size());
                    for (int child : children) {
                        varint(data, child);
                    }
                }
                default -> throw new IllegalArgumentException("Unsupported value " + value.getClass());
            }
            return bytes.toByteArray();
        }

        /**
         * Content key: integers of any boxed width are one kind, doubles another (so 1 and 1.0 stay distinct),
         * and maps compare with their key order, which is part of the content.
         */
        private static Object key(Object value) {
            return switch (value) {
                case null -> Key.NULL;
                case Integer number -> (long) number;
                case Float number -> new Key("d", Double.parseDouble(number.toString()));
                case Double number -> new Key("d", number);
                case List<?> list -> {
                    List<Object> keys = new ArrayList<>(list.size());
                    for (Object item : list) {
                        keys.add(key(item));
                    }
                    yield new Key("l", keys);
                }
                case Map<?, ?> map -> {
                    List<Object> keys = new ArrayList<>(map.size() * 2);
                    for (Map.Entry<?, ?> entry : map.entrySet()) {
                        keys.add(entry.getKey());
                        keys.add(key(entry.getValue()));
                    }
                    yield new Key("m", keys);
                }
                default -> value;
            };
        }

        private record Key(String kind, Object content) {
            static final Key NULL = new Key("n", "");
        }
    }

    // ---- reading -----------------------------------------------------------------------------------------------

    /** Decodes a store; maps keep their order and are unmodifiable, as are lists. */
    public static Object read(InputStream in) throws IOException {
        DataInputStream data = new DataInputStream(in);
        byte[] magic = new byte[MAGIC.length];
        data.readFully(magic);
        if (!java.util.Arrays.equals(magic, MAGIC)) {
            throw new IOException("Not an Alkaline version store.");
        }
        int format = data.readUnsignedByte();
        if (format != FORMAT) {
            throw new IOException("Version store format " + format + " is not supported (expected " + FORMAT + ").");
        }
        int count = readVarint(data);
        if (count < 0 || count > MAX_VALUES) {
            throw new IOException("Version store declares " + count + " values.");
        }
        Object[] pool = new Object[count];
        for (int index = 0; index < count; index++) {
            int tag = data.readUnsignedByte();
            pool[index] = switch (tag) {
                case NULL -> null;
                case FALSE -> Boolean.FALSE;
                case TRUE -> Boolean.TRUE;
                case INTEGER -> {
                    long raw = readVarlong(data);
                    yield raw >>> 1 ^ -(raw & 1);
                }
                case DOUBLE -> data.readDouble();
                case STRING -> {
                    byte[] utf8 = new byte[readVarint(data)];
                    data.readFully(utf8);
                    yield new String(utf8, StandardCharsets.UTF_8).intern();
                }
                case LIST -> {
                    int size = readVarint(data);
                    Object[] items = new Object[size];
                    for (int item = 0; item < size; item++) {
                        items[item] = pool[ref(data, index)];
                    }
                    yield Collections.unmodifiableList(java.util.Arrays.asList(items));
                }
                case MAP -> {
                    int size = readVarint(data);
                    Map<String, Object> map = new LinkedHashMap<>(size * 2);
                    for (int entry = 0; entry < size; entry++) {
                        Object key = pool[ref(data, index)];
                        if (!(key instanceof String text)) {
                            throw new IOException("Map key at value " + index + " is not a string.");
                        }
                        map.put(text, pool[ref(data, index)]);
                    }
                    yield Collections.unmodifiableMap(map);
                }
                default -> throw new IOException("Unknown value tag " + tag + " at value " + index + ".");
            };
        }
        return pool[ref(data, count)];
    }

    public static Object fromBytes(byte[] bytes) {
        try {
            return read(new java.io.ByteArrayInputStream(bytes));
        } catch (IOException exception) {
            throw new UncheckedIOException(exception);
        }
    }

    /** A reference must point at an earlier value. */
    private static int ref(DataInputStream data, int limit) throws IOException {
        int ref = readVarint(data);
        if (ref < 0 || ref >= limit) {
            throw new IOException("Reference " + ref + " points forward or out of range.");
        }
        return ref;
    }

    // ---- varints -----------------------------------------------------------------------------------------------

    private static void varint(DataOutputStream out, int value) throws IOException {
        varlong(out, value & 0xFFFFFFFFL);
    }

    private static void varlong(DataOutputStream out, long value) throws IOException {
        while ((value & ~0x7FL) != 0) {
            out.writeByte((int) (value & 0x7F) | 0x80);
            value >>>= 7;
        }
        out.writeByte((int) value);
    }

    private static int readVarint(DataInputStream in) throws IOException {
        long value = readVarlong(in);
        if (value > Integer.MAX_VALUE) {
            throw new IOException("Varint out of range.");
        }
        return (int) value;
    }

    private static long readVarlong(DataInputStream in) throws IOException {
        long value = 0;
        for (int shift = 0; shift < 64; shift += 7) {
            int b = in.read();
            if (b < 0) {
                throw new EOFException("Truncated version store.");
            }
            value |= (long) (b & 0x7F) << shift;
            if ((b & 0x80) == 0) {
                return value;
            }
        }
        throw new IOException("Varint too long.");
    }
}
