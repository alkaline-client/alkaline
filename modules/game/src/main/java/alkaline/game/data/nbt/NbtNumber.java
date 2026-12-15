package alkaline.game.data.nbt;

/**
 * A numeric tag. Any number reads as any width: integers narrow by keeping their low bits, and floating-point
 * values round toward negative infinity first, as the game reads them. Records give each type value equality
 * (floating-point by bit pattern, so all NaNs are equal and 0.0 differs from -0.0).
 */
public sealed interface NbtNumber extends Nbt {
    long longValue();

    int intValue();

    double doubleValue();

    default float floatValue() {
        return (float) doubleValue();
    }

    default short shortValue() {
        return (short) intValue();
    }

    default byte byteValue() {
        return (byte) intValue();
    }

    @Override
    default Nbt copy() {
        return this;
    }

    record OfByte(byte value) implements NbtNumber {
        public byte type() { return BYTE; }
        public long longValue() { return value; }
        public int intValue() { return value; }
        public double doubleValue() { return value; }
        @Override public String toString() { return value + "b"; }
    }

    record OfShort(short value) implements NbtNumber {
        public byte type() { return SHORT; }
        public long longValue() { return value; }
        public int intValue() { return value; }
        public double doubleValue() { return value; }
        @Override public String toString() { return value + "s"; }
    }

    record OfInt(int value) implements NbtNumber {
        public byte type() { return INT; }
        public long longValue() { return value; }
        public int intValue() { return value; }
        public double doubleValue() { return value; }
        @Override public String toString() { return Integer.toString(value); }
    }

    record OfLong(long value) implements NbtNumber {
        public byte type() { return LONG; }
        public long longValue() { return value; }
        public int intValue() { return (int) value; }
        public double doubleValue() { return value; }
        @Override public String toString() { return value + "L"; }
    }

    record OfFloat(float value) implements NbtNumber {
        public byte type() { return FLOAT; }
        public long longValue() { return (long) Math.floor(value); }
        public int intValue() { return (int) Math.floor(value); }
        public double doubleValue() { return value; }
        @Override public float floatValue() { return value; }
        @Override public String toString() { return value + "f"; }
    }

    record OfDouble(double value) implements NbtNumber {
        public byte type() { return DOUBLE; }
        public long longValue() { return (long) Math.floor(value); }
        public int intValue() { return (int) Math.floor(value); }
        public double doubleValue() { return value; }
        @Override public String toString() { return value + "d"; }
    }
}
