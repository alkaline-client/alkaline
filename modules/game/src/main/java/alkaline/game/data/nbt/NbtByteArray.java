package alkaline.game.data.nbt;

import java.util.Arrays;
import java.util.Objects;

/** A byte array tag (chunk block ids, light). The array is shared, not copied, except by {@link #copy()}. */
public record NbtByteArray(byte[] value) implements Nbt {
    public NbtByteArray {
        Objects.requireNonNull(value, "value");
    }

    @Override
    public byte type() {
        return BYTE_ARRAY;
    }

    @Override
    public Nbt copy() {
        return new NbtByteArray(value.clone());
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof NbtByteArray array && Arrays.equals(value, array.value);
    }

    @Override
    public int hashCode() {
        return Arrays.hashCode(value);
    }

    @Override
    public String toString() {
        return "[" + value.length + " bytes]";
    }
}
