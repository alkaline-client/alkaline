package alkaline.game.data.nbt;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class NbtTest {
    @TempDir
    Path folder;

    @Test
    void everyTypeRoundTrips() throws IOException {
        NbtCompound root = new NbtCompound();
        root.putByte("byte", (byte) -7);
        root.putShort("short", (short) 1234);
        root.putInt("int", 123456789);
        root.putLong("long", 123456789012345L);
        root.putFloat("float", -1.25f);
        root.putDouble("double", 9.75);
        root.putString("string", "Alkaline \"NBT\" ✓");
        root.putBoolean("boolean", true);
        root.putByteArray("bytes", new byte[]{0, -1, 7});
        root.putIntArray("ints", new int[]{Integer.MIN_VALUE, 0, Integer.MAX_VALUE});
        NbtList inventory = new NbtList();
        NbtCompound item = new NbtCompound();
        item.putString("id", "minecraft:stone");
        item.putByte("Count", (byte) 64);
        inventory.add(item);
        root.put("inventory", inventory);

        NbtCompound decoded = roundTrip(root);
        assertEquals(root, decoded);
        assertEquals(-7, decoded.getByte("byte"));
        assertEquals(1234, decoded.getShort("short"));
        assertEquals(123456789, decoded.getInt("int"));
        assertEquals(123456789012345L, decoded.getLong("long"));
        assertEquals(-1.25f, decoded.getFloat("float"));
        assertEquals(9.75, decoded.getDouble("double"));
        assertEquals("Alkaline \"NBT\" ✓", decoded.getString("string"));
        assertTrue(decoded.getBoolean("boolean"));
        assertArrayEquals(new byte[]{0, -1, 7}, decoded.getByteArray("bytes"));
        assertArrayEquals(new int[]{Integer.MIN_VALUE, 0, Integer.MAX_VALUE}, decoded.getIntArray("ints"));
        assertEquals("minecraft:stone", decoded.getList("inventory", Nbt.COMPOUND).getCompound(0).getString("id"));
        assertEquals(List.copyOf(root.keys()), List.copyOf(decoded.keys()), "children keep their order");
    }

    @Test
    void compressedAndFileFormsRoundTrip() throws IOException {
        NbtCompound root = new NbtCompound();
        root.putString("LevelName", "legacy");
        root.putLong("RandomSeed", -987654321L);
        ByteArrayOutputStream compressed = new ByteArrayOutputStream();
        NbtIo.writeCompressed(root, compressed);
        assertEquals(root, NbtIo.readCompressed(new ByteArrayInputStream(compressed.toByteArray())));

        Path file = folder.resolve("servers.dat");
        NbtIo.writeFile(root, file);
        assertEquals(root, NbtIo.readFile(file));
        assertNull(NbtIo.readFile(folder.resolve("missing.dat")));
    }

    @Test
    void typedReadsAreLenient() {
        NbtCompound compound = new NbtCompound();
        compound.putString("text", "hello");
        compound.putDouble("negative", -1.5);
        compound.putLong("wide", 0x1_0000_0102L);
        assertEquals(0, compound.getInt("missing"));
        assertEquals(0, compound.getInt("text"));
        assertEquals("", compound.getString("negative"));
        assertEquals(0, compound.getByteArray("text").length);
        // Floating-point values round down before narrowing; integers keep their low bits.
        assertEquals(-2, compound.getInt("negative"));
        assertEquals(-2, compound.getByte("negative"));
        assertEquals(0x102, compound.getInt("wide"));
        assertEquals(2, compound.getByte("wide"));
        assertTrue(compound.contains("wide", Nbt.ANY_NUMBER));
        assertFalse(compound.contains("text", Nbt.ANY_NUMBER));

        NbtCompound detached = compound.getCompound("display");
        detached.putInt("color", 1);
        assertFalse(compound.contains("display"), "a missing compound reads as a new, unattached one");
        NbtList strings = new NbtList();
        strings.add(new NbtString("lore"));
        compound.put("Lore", strings);
        assertSame(strings, compound.getList("Lore", Nbt.STRING));
        assertTrue(compound.getList("Lore", Nbt.COMPOUND).isEmpty());
        assertEquals("lore", strings.getString(0));
        assertEquals("", strings.getString(5));
        assertThrows(IllegalArgumentException.class, () -> strings.add(new NbtNumber.OfInt(3)));
    }

    @Test
    void copiesAreDeepAndMergesRecurse() {
        NbtCompound child = new NbtCompound();
        child.putInt("kept", 1);
        NbtCompound original = new NbtCompound();
        original.put("child", child);
        original.putByteArray("bytes", new byte[]{1});
        original.putString("replaced", "target");

        NbtCompound copy = original.copy();
        assertEquals(original, copy);
        assertNotSame(child, copy.getCompound("child"));
        copy.getCompound("child").putInt("kept", 2);
        copy.getByteArray("bytes")[0] = 9;
        assertEquals(1, child.getInt("kept"));
        assertEquals(1, original.getByteArray("bytes")[0]);

        NbtCompound incomingChild = new NbtCompound();
        incomingChild.putInt("added", 3);
        NbtCompound incoming = new NbtCompound();
        incoming.put("child", incomingChild);
        incoming.putString("replaced", "source");
        original.merge(incoming);
        assertEquals(1, original.getCompound("child").getInt("kept"));
        assertEquals(3, original.getCompound("child").getInt("added"));
        assertEquals("source", original.getString("replaced"));
        incomingChild.putInt("added", 99);
        assertEquals(3, original.getCompound("child").getInt("added"), "merging copies, it does not share");
    }

    @Test
    void floatingPointEqualityFollowsBitPatterns() {
        NbtNumber nanA = new NbtNumber.OfFloat(Float.intBitsToFloat(0x7fc00001));
        NbtNumber nanB = new NbtNumber.OfFloat(Float.intBitsToFloat(0x7fffffff));
        assertEquals(nanA, nanB);
        assertEquals(nanA.hashCode(), nanB.hashCode());
        assertNotEquals(new NbtNumber.OfFloat(0f), new NbtNumber.OfFloat(-0f));
        assertEquals(new NbtNumber.OfDouble(Double.NaN), new NbtNumber.OfDouble(Double.longBitsToDouble(0x7ff8000000000001L)));
        assertNotEquals(new NbtNumber.OfDouble(0.0), new NbtNumber.OfDouble(-0.0));
        assertNotEquals(new NbtNumber.OfInt(1), new NbtNumber.OfByte((byte) 1));
    }

    @Test
    void forgedLengthsFailBeforeAllocating() throws IOException {
        for (int type : new int[]{Nbt.BYTE_ARRAY, Nbt.INT_ARRAY}) {
            byte[] forged = encode(output -> {
                output.writeByte(type);
                output.writeUTF("array");
                output.writeInt(Integer.MAX_VALUE);
            });
            assertTooBig(() -> NbtIo.read(input(forged)));
        }
        byte[] list = encode(output -> {
            output.writeByte(Nbt.LIST);
            output.writeUTF("list");
            output.writeByte(Nbt.BYTE);
            output.writeInt(Integer.MAX_VALUE);
        });
        assertTooBig(() -> NbtIo.read(input(list)));
        byte[] string = encode(output -> {
            output.writeByte(Nbt.STRING);
            output.writeUTF("value");
            output.writeShort(0xFFFF);  // and no characters follow
        });
        assertTooBig(() -> NbtIo.read(input(string), 200));
        assertTooBig(() -> NbtIo.read(input(new byte[]{Nbt.COMPOUND, 0, 0}), 1));
    }

    @Test
    void stringsAreChargedByCharacterNotEncodedByte() throws IOException {
        // 1,000 three-byte characters: 2,000 bytes as characters, 3,000 encoded.
        NbtCompound root = new NbtCompound();
        root.putString("", "✓".repeat(1000));
        byte[] encoded = encode(root);
        long needed = 3 * NbtIo.TAG_COST + 2000;
        assertEquals(root, NbtIo.read(input(encoded), needed));
        assertTooBig(() -> NbtIo.read(input(encoded), needed - 1));
    }

    @Test
    void malformedInputFailsAsIoExceptions() throws IOException {
        assertThrows(IOException.class, () -> NbtIo.read(input(new byte[]{99, 0, 0})));
        assertThrows(IOException.class, () -> NbtIo.read(input(new byte[]{Nbt.LIST, 0, 0, 0, 0, 0, 0})),
                "the root must be a compound");
        byte[] untypedList = encode(output -> {
            output.writeByte(Nbt.LIST);
            output.writeUTF("list");
            output.writeByte(Nbt.END);
            output.writeInt(1);
        });
        assertThrows(IOException.class, () -> NbtIo.read(input(untypedList)));
        byte[] negative = encode(output -> {
            output.writeByte(Nbt.BYTE_ARRAY);
            output.writeUTF("bytes");
            output.writeInt(-1);
        });
        assertThrows(IOException.class, () -> NbtIo.read(input(negative)));

        ByteArrayOutputStream deep = new ByteArrayOutputStream();
        try (DataOutputStream output = new DataOutputStream(deep)) {
            output.writeByte(Nbt.COMPOUND);
            output.writeUTF("");
            for (int depth = 0; depth < NbtIo.MAX_DEPTH + 1; depth++) {
                output.writeByte(Nbt.COMPOUND);
                output.writeUTF("");
            }
        }
        IOException tooDeep = assertThrows(IOException.class, () -> NbtIo.read(input(deep.toByteArray())));
        assertTrue(tooDeep.getMessage().contains("deeper"), tooDeep.getMessage());
    }

    @Test
    void compressedReadsCheckTheTrailerAndTheInflatedSize() throws IOException {
        NbtCompound root = new NbtCompound();
        root.putString("value", "complete");
        ByteArrayOutputStream compressed = new ByteArrayOutputStream();
        NbtIo.writeCompressed(root, compressed);
        byte[] damaged = compressed.toByteArray();
        damaged[damaged.length - 8] ^= 1;  // the CRC
        assertThrows(IOException.class, () -> NbtIo.readCompressed(new ByteArrayInputStream(damaged)));

        NbtCompound large = new NbtCompound();
        large.putByteArray("payload", new byte[(int) NbtIo.DEFAULT_BUDGET]);
        ByteArrayOutputStream inflates = new ByteArrayOutputStream();
        NbtIo.writeCompressed(large, inflates);
        assertThrows(IOException.class, () -> NbtIo.readCompressed(new ByteArrayInputStream(inflates.toByteArray())));
    }

    private interface Body {
        void write(DataOutputStream output) throws IOException;
    }

    /** A root compound holding what {@code body} writes. */
    private static byte[] encode(Body body) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (DataOutputStream output = new DataOutputStream(bytes)) {
            output.writeByte(Nbt.COMPOUND);
            output.writeUTF("");
            body.write(output);
            output.writeByte(Nbt.END);
        }
        return bytes.toByteArray();
    }

    private static byte[] encode(NbtCompound root) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (DataOutputStream output = new DataOutputStream(bytes)) {
            NbtIo.write(root, output);
        }
        return bytes.toByteArray();
    }

    private static DataInputStream input(byte[] bytes) {
        return new DataInputStream(new ByteArrayInputStream(bytes));
    }

    private static NbtCompound roundTrip(NbtCompound root) throws IOException {
        return NbtIo.read(input(encode(root)));
    }

    private static void assertTooBig(org.junit.jupiter.api.function.Executable read) {
        IOException failure = assertThrows(IOException.class, read);
        assertTrue(failure.getMessage().contains("too big"), failure.getMessage());
    }
}
