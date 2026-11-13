package alkaline.game.data.nbt;

import java.util.Arrays;
import java.util.Objects;

/** A long array tag (26.x height maps and packed block data). The array is shared, not copied, except by {@link #copy()}. */
public record NbtLongArray(long[] value) implements Nbt {
    public NbtLongArray {
        Objects.requireNonNull(value, "value");
    }

    @Override
    public byte type() {
        return LONG_ARRAY;
    }

    @Override
    public Nbt copy() {
        return new NbtLongArray(value.clone());
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof NbtLongArray array && Arrays.equals(value, array.value);
    }

    @Override
    public int hashCode() {
        return Arrays.hashCode(value);
    }

    @Override
    public String toString() {
        StringBuilder text = new StringBuilder("[L;");
        for (long element : value) {
            text.append(element).append(',');
        }
        return text.append(']').toString();
    }
}
