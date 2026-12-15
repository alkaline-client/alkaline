package alkaline.game.data.nbt;

/**
 * A value in Minecraft's binary tag format (NBT): a typed tree whose leaves are numbers, strings and arrays, and
 * whose branches are {@link NbtCompound}s (named children) and {@link NbtList}s (children of one type).
 * {@link NbtIo} reads and writes it.
 *
 * <p>The type constants are the format's own tag ids, as they appear on the wire and in save files.
 */
public sealed interface Nbt permits NbtNumber, NbtString, NbtByteArray, NbtIntArray, NbtLongArray, NbtList,
        NbtCompound {
    /** Marks the end of a compound's children; never a value. */
    byte END = 0;
    byte BYTE = 1;
    byte SHORT = 2;
    byte INT = 3;
    byte LONG = 4;
    byte FLOAT = 5;
    byte DOUBLE = 6;
    byte BYTE_ARRAY = 7;
    byte STRING = 8;
    byte LIST = 9;
    byte COMPOUND = 10;
    byte INT_ARRAY = 11;
    byte LONG_ARRAY = 12;
    /** Not a tag id: matches any of the six number types in {@link NbtCompound#contains(String, int)}. */
    int ANY_NUMBER = 99;

    /** This value's tag id. */
    byte type();

    /** A deep copy: changing the copy never changes this value. Immutable values return themselves. */
    Nbt copy();
}
