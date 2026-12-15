package alkaline.protocol.modern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import alkaline.game.net.PacketBuffer;
import java.io.IOException;
import java.util.Random;
import org.junit.jupiter.api.Test;

/** Paletted containers and chunk layout as 26.3 writes them (PalettedContainer.write, Strategy). */
class ChunkDecoderTest {
    private static final int STATES = 35723;   // 26.3's block state count: 16-bit global palette
    private static final int BIOMES = 65;      // vanilla's biome registry size: 7-bit global palette

    private final ChunkDecoder decoder = new ChunkDecoder(-4, 24, STATES, BIOMES);

    @Test
    void singleValue() throws IOException {
        PacketBuffer data = new PacketBuffer().writeByte(0).writeVarInt(1234);
        assertEquals(1234, decoder.readContainer(read(data), new char[4096], true));
    }

    @Test
    void everyBlockConfiguration() throws IOException {
        // Bits 1-4 use a 4-bit linear palette, 5-8 a palette of that many bits, 9+ the 16-bit global ids.
        for (int bits = 1; bits <= 16; bits++) {
            int memoryBits = bits <= 4 ? 4 : bits <= 8 ? bits : 16;
            int paletteSize = bits <= 8 ? Math.min(1 << bits, 1 << memoryBits) : 0;
            int[] values = values(4096, bits <= 8 ? paletteSize : STATES, bits);
            int[] palette = new int[paletteSize];
            for (int index = 0; index < paletteSize; index++) {
                palette[index] = (index * 977 + 13) % STATES;
            }
            PacketBuffer data = new PacketBuffer();
            container(data, bits, memoryBits, palette, values);
            char[] out = new char[4096];
            assertEquals(-1, decoder.readContainer(read(data), out, true), "bits " + bits);
            for (int index = 0; index < 4096; index++) {
                int expected = bits <= 8 ? palette[values[index]] : values[index];
                assertEquals(expected, out[index], "bits " + bits + " entry " + index);
            }
        }
    }

    @Test
    void everyBiomeConfiguration() throws IOException {
        for (int bits = 1; bits <= 7; bits++) {
            int memoryBits = bits <= 3 ? bits : 7;
            int paletteSize = bits <= 3 ? 1 << bits : 0;
            int[] values = values(64, bits <= 3 ? paletteSize : BIOMES, bits);
            int[] palette = new int[paletteSize];
            for (int index = 0; index < paletteSize; index++) {
                palette[index] = index * 7 % BIOMES;
            }
            PacketBuffer data = new PacketBuffer();
            container(data, bits, memoryBits, palette, values);
            char[] out = new char[64];
            assertEquals(-1, decoder.readContainer(read(data), out, false), "bits " + bits);
            for (int index = 0; index < 64; index++) {
                assertEquals(bits <= 3 ? palette[values[index]] : values[index], out[index], "bits " + bits);
            }
        }
    }

    @Test
    void rejectsOutOfRangeIds() {
        PacketBuffer single = new PacketBuffer().writeByte(0).writeVarInt(STATES);
        assertThrows(IOException.class, () -> decoder.readContainer(read(single), new char[4096], true));
        PacketBuffer index = new PacketBuffer();
        int[] values = new int[4096];
        values[100] = 3;  // palette of 2 entries, index 3
        container(index, 4, 4, new int[] {0, 1}, values);
        assertThrows(IOException.class, () -> decoder.readContainer(read(index), new char[4096], true));
    }

    @Test
    void columnWithLight() throws IOException {
        PacketBuffer packet = new PacketBuffer().writeInt(-3).writeInt(5);
        chunk(packet);
        ChunkColumn column = decoder.readChunk(read(packet));
        assertEquals(-3, column.x());
        assertEquals(5, column.z());
        assertEquals(1, column.state(0, 0, 0));
        assertEquals(9, column.state(15, 0, 15));
        assertEquals(0, column.state(0, 1, 0));
        assertEquals(0, column.state(0, -64, 0));
        assertNull(column.sectionStates(0));
        assertEquals(3, column.biome(0, 0, 0));
        assertEquals(15, column.skyLight(7, 5, 7));
        assertEquals(0, column.blockLight(7, 5, 7));
        assertEquals(1, column.blockEntities().size());
        assertEquals(-48 + 2, column.blockEntities().getFirst().x());
        assertEquals(80 + 1, column.blockEntities().getFirst().z());

        // Verify section-level ModernWorld.copy matches per-voxel column reads across chunk and section boundaries.
        ModernWorld world = new ModernWorld(-4, 24, alkaline.version.VersionData.load("26.3").blocks());
        world.put(column);
        char[] ids = new char[20 * 20 * 20];
        byte[] light = new byte[20 * 20 * 20];
        world.copy(-48 - 2, -2, 80 - 2, 20, 20, 20, ids, light);
        for (int dz = 0; dz < 20; dz++) {
            for (int dy = 0; dy < 20; dy++) {
                for (int dx = 0; dx < 20; dx++) {
                    int wx = -48 - 2 + dx;
                    int wy = -2 + dy;
                    int wz = 80 - 2 + dz;
                    int idx = dz * 400 + dy * 20 + dx;
                    assertEquals(world.state(wx, wy, wz), ids[idx], "state at " + wx + "," + wy + "," + wz);
                    int expectedLight = world.isLoaded(wx >> 4, wz >> 4)
                            ? ((world.skyLight(wx, wy, wz) << 4) | world.blockLight(wx, wy, wz))
                            : 0xF0;
                    assertEquals((byte) expectedLight, light[idx], "light at " + wx + "," + wy + "," + wz);
                }
            }
        }
    }

    /** A column whose section 4 (y 0..15) has stone at (0,0,0) and state 9 at (15,0,15); sky light 15 at y 0..15. */
    static void chunk(PacketBuffer packet) {
        packet.writeVarInt(1).writeVarInt(4).writeVarInt(2).writeLong(-1).writeLong(-1);  // one heightmap, 2 longs
        PacketBuffer sections = new PacketBuffer();
        for (int section = 0; section < 24; section++) {
            sections.writeShort(section == 4 ? 2 : 0).writeShort(0);
            if (section == 4) {
                int[] values = new int[4096];
                values[0] = 1;
                values[ChunkColumn.index(15, 0, 15)] = 2;
                container(sections, 2, 4, new int[] {0, 1, 9}, values);
            } else {
                sections.writeByte(0).writeVarInt(0);
            }
            sections.writeByte(0).writeVarInt(3);  // biome 3 everywhere
        }
        packet.writeVarInt(sections.size()).writeBytes(sections.toByteArray());
        packet.writeVarInt(1).writeByte(2 << 4 | 1).writeShort(70).writeVarInt(7).writeByte(0);  // a block entity
        // Light: sky in light section 5 (block section 4), block light empty there.
        // BitSets as BitSet.toByteArray with a VarInt length: bit 5 is byte 0, value 1 << 5.
        packet.writeVarInt(1).writeByte(1 << 5);
        packet.writeVarInt(0);
        packet.writeVarInt(0);
        packet.writeVarInt(1).writeByte(1 << 5);
        byte[] full = new byte[2048];
        java.util.Arrays.fill(full, (byte) 0xFF);
        packet.writeVarInt(1).writeByteArray(full);
        packet.writeVarInt(0);
    }

    /** Writes a paletted container as PalettedContainer.Data.write does: bits, palette, unprefixed longs. */
    static void container(PacketBuffer out, int bits, int memoryBits, int[] palette, int[] values) {
        out.writeByte(bits);
        if (palette.length > 0) {
            out.writeVarInt(palette.length);
            for (int value : palette) {
                out.writeVarInt(value);
            }
        }
        int perLong = 64 / memoryBits;
        int longs = (values.length + perLong - 1) / perLong;
        for (int index = 0; index < longs; index++) {
            long word = 0;
            for (int slot = 0; slot < perLong; slot++) {
                int entry = index * perLong + slot;
                if (entry < values.length) {
                    word |= (long) values[entry] << slot * memoryBits;
                }
            }
            out.writeLong(word);
        }
    }

    private static int[] values(int count, int bound, long seed) {
        Random random = new Random(seed);
        int[] values = new int[count];
        for (int index = 0; index < count; index++) {
            values[index] = random.nextInt(bound);
        }
        return values;
    }

    private static PacketBuffer read(PacketBuffer written) {
        return PacketBuffer.wrap(written.toByteArray());
    }
}
