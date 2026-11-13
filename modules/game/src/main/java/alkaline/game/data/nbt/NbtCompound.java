package alkaline.game.data.nbt;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Named children, in insertion order (so a written file is deterministic). Typed reads are lenient the way the
 * game's are: a missing key, or a child of another type, reads as zero, an empty string or array, or a new empty
 * compound or list that is not attached to this one.
 */
public final class NbtCompound implements Nbt {
    private final Map<String, Nbt> children = new LinkedHashMap<>();

    @Override
    public byte type() {
        return COMPOUND;
    }

    public int size() {
        return children.size();
    }

    public boolean isEmpty() {
        return children.isEmpty();
    }

    public Set<String> keys() {
        return Collections.unmodifiableSet(children.keySet());
    }

    /** The child under {@code key}, or null. */
    public Nbt get(String key) {
        return children.get(key);
    }

    public boolean contains(String key) {
        return children.containsKey(key);
    }

    /** Whether {@code key} holds a child of {@code type}, a tag id or {@link #ANY_NUMBER}. */
    public boolean contains(String key, int type) {
        Nbt child = children.get(key);
        return child != null && (child.type() == type || type == ANY_NUMBER && child instanceof NbtNumber);
    }

    public byte getByte(String key) {
        return children.get(key) instanceof NbtNumber number ? number.byteValue() : 0;
    }

    public short getShort(String key) {
        return children.get(key) instanceof NbtNumber number ? number.shortValue() : 0;
    }

    public int getInt(String key) {
        return children.get(key) instanceof NbtNumber number ? number.intValue() : 0;
    }

    public long getLong(String key) {
        return children.get(key) instanceof NbtNumber number ? number.longValue() : 0L;
    }

    public float getFloat(String key) {
        return children.get(key) instanceof NbtNumber number ? number.floatValue() : 0f;
    }

    public double getDouble(String key) {
        return children.get(key) instanceof NbtNumber number ? number.doubleValue() : 0.0;
    }

    /** True when the key holds a nonzero number (booleans are stored as bytes). */
    public boolean getBoolean(String key) {
        return getByte(key) != 0;
    }

    public String getString(String key) {
        return children.get(key) instanceof NbtString string ? string.value() : "";
    }

    public byte[] getByteArray(String key) {
        return children.get(key) instanceof NbtByteArray array ? array.value() : new byte[0];
    }

    public int[] getIntArray(String key) {
        return children.get(key) instanceof NbtIntArray array ? array.value() : new int[0];
    }

    public long[] getLongArray(String key) {
        return children.get(key) instanceof NbtLongArray array ? array.value() : new long[0];
    }

    /** The compound under {@code key}, or a new empty one (put it to attach it). */
    public NbtCompound getCompound(String key) {
        return children.get(key) instanceof NbtCompound compound ? compound : new NbtCompound();
    }

    /** The list under {@code key} when it holds {@code elementType} (or nothing yet), else a new empty one. */
    public NbtList getList(String key, int elementType) {
        if (children.get(key) instanceof NbtList list && (list.isEmpty() || list.elementType() == elementType)) {
            return list;
        }
        return new NbtList();
    }

    /** Sets {@code key} to {@code value}, replacing what it held. */
    public void put(String key, Nbt value) {
        children.put(Objects.requireNonNull(key, "key"), Objects.requireNonNull(value, "value"));
    }

    public void putByte(String key, byte value) {
        put(key, new NbtNumber.OfByte(value));
    }

    public void putShort(String key, short value) {
        put(key, new NbtNumber.OfShort(value));
    }

    public void putInt(String key, int value) {
        put(key, new NbtNumber.OfInt(value));
    }

    public void putLong(String key, long value) {
        put(key, new NbtNumber.OfLong(value));
    }

    public void putFloat(String key, float value) {
        put(key, new NbtNumber.OfFloat(value));
    }

    public void putDouble(String key, double value) {
        put(key, new NbtNumber.OfDouble(value));
    }

    public void putBoolean(String key, boolean value) {
        putByte(key, (byte) (value ? 1 : 0));
    }

    public void putString(String key, String value) {
        put(key, new NbtString(value));
    }

    public void putByteArray(String key, byte[] value) {
        put(key, new NbtByteArray(value));
    }

    public void putIntArray(String key, int[] value) {
        put(key, new NbtIntArray(value));
    }

    public void remove(String key) {
        children.remove(key);
    }

    /**
     * Copies every child of {@code other} into this compound: compounds present on both sides merge recursively,
     * anything else is replaced by a copy. {@code other} is not changed or shared.
     */
    public void merge(NbtCompound other) {
        for (Map.Entry<String, Nbt> entry : other.children.entrySet()) {
            if (entry.getValue() instanceof NbtCompound incoming && children.get(entry.getKey()) instanceof NbtCompound own) {
                own.merge(incoming);
            } else {
                children.put(entry.getKey(), entry.getValue().copy());
            }
        }
    }

    @Override
    public NbtCompound copy() {
        NbtCompound copy = new NbtCompound();
        children.forEach((key, value) -> copy.children.put(key, value.copy()));
        return copy;
    }

    /** The children in order, for {@link NbtIo}. */
    Map<String, Nbt> children() {
        return children;
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof NbtCompound compound && children.equals(compound.children);
    }

    @Override
    public int hashCode() {
        return children.hashCode();
    }

    @Override
    public String toString() {
        StringBuilder text = new StringBuilder("{");
        children.forEach((key, value) -> {
            if (text.length() > 1) {
                text.append(',');
            }
            text.append(key).append(':').append(value);
        });
        return text.append('}').toString();
    }
}
