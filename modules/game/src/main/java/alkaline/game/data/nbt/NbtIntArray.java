package alkaline.game.data.nbt;

import java.util.Arrays;
import java.util.Objects;

/** An int array tag (height maps, firework colors). The array is shared, not copied, except by {@link #copy()}. */
public record NbtIntArray(int[] value) implements Nbt {
    public NbtIntArray {
        Objects.requireNonNull(value, "value");
    }

    @Override
    public byte type() {
        return INT_ARRAY;
    }

    @Override
    public Nbt copy() {
        return new NbtIntArray(value.clone());
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof NbtIntArray array && Arrays.equals(value, array.value);
    }

    @Override
    public int hashCode() {
        return Arrays.hashCode(value);
    }

    @Override
    public String toString() {
        StringBuilder text = new StringBuilder("[");
        for (int element : value) {
            text.append(element).append(',');
        }
        return text.append(']').toString();
    }
}
