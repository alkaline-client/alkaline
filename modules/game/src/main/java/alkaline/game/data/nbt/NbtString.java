package alkaline.game.data.nbt;

import java.util.Objects;

/** A string tag. Its text form is quoted, with inner quotes escaped. */
public record NbtString(String value) implements Nbt {
    public NbtString {
        Objects.requireNonNull(value, "value");
    }

    @Override
    public byte type() {
        return STRING;
    }

    @Override
    public Nbt copy() {
        return this;
    }

    @Override
    public String toString() {
        return "\"" + value.replace("\"", "\\\"") + "\"";
    }
}
