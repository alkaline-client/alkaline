package alkaline.protocol.modern;

import alkaline.game.data.nbt.Nbt;
import alkaline.game.data.nbt.NbtCompound;
import alkaline.game.net.PacketBuffer;
import java.io.IOException;

/**
 * Decodes 26.x chunk and light data (ported from 26.3 {@code ClientboundLevelChunkPacketData},
 * {@code LevelChunkSection}, {@code PalettedContainer}, {@code Strategy} and
 * {@code ClientboundLightUpdatePacketData}).
 *
 * <p>A paletted container is a bits byte, a palette, then the packed longs <em>without</em> a length: the reader
 * derives the count from the palette configuration the bits select, as vanilla sizes its storage. That makes the
 * configuration table below part of the wire format:
 *
 * <table>
 *   <caption>Bits byte to palette and bits per entry in the data</caption>
 *   <tr><th>bits</th><th>block states (4096)</th><th>biomes (64)</th></tr>
 *   <tr><td>0</td><td colspan="2">single value, no data</td></tr>
 *   <tr><td>1–3</td><td>linear palette, 4 bits</td><td>linear palette, that many bits</td></tr>
 *   <tr><td>4</td><td>linear palette, 4 bits</td><td>global, ⌈log2 biomes⌉ bits</td></tr>
 *   <tr><td>5–8</td><td>hash palette, that many bits</td><td>global</td></tr>
 *   <tr><td>9+</td><td>global, ⌈log2 states⌉ bits</td><td>global</td></tr>
 * </table>
 *
 * Entries never span two longs; the low bits come first.
 */
final class ChunkDecoder {
    private static final int MAX_CHUNK_BUFFER = 2 * 1024 * 1024;
    private static final int MAX_BLOCK_ENTITIES = 1 << 16;

    private final int minSection;
    private final int sections;
    private final int stateCount;
    private final int stateBits;
    private final int biomeCount;
    private final int biomeBits;
    private final int biomeEntries;
    private final int biomeMaxIndirect;
    private final int[] palette = new int[256];

    /**
     * @param stateCount block states in the release (from the version store); the global palette's size
     * @param biomeCount entries of the server's biome registry, sent during configuration
     */
    ChunkDecoder(int minSection, int sections, int stateCount, int biomeCount) {
        this(minSection, sections, stateCount, biomeCount, false);
    }

    /**
     * @param perBlockBiomes true from 26.4 (protocol 778): 16x16x16 (4096) biome containers with max indirect 8;
     *                       false for 26.3: 4x4x4 (64) biome containers with max indirect 3
     */
    ChunkDecoder(int minSection, int sections, int stateCount, int biomeCount, boolean perBlockBiomes) {
        if (stateCount < 1 || stateCount > 1 << 16) {
            throw new IllegalArgumentException("State count " + stateCount + " does not fit 16-bit cells.");
        }
        this.minSection = minSection;
        this.sections = sections;
        this.stateCount = stateCount;
        this.stateBits = ceilLog2(stateCount);
        this.biomeCount = Math.max(biomeCount, 1);
        this.biomeBits = ceilLog2(this.biomeCount);
        this.biomeEntries = perBlockBiomes ? ChunkColumn.SECTION_STATES : ChunkColumn.SECTION_BIOMES;
        this.biomeMaxIndirect = perBlockBiomes ? 8 : 3;
    }

    int minSection() {
        return minSection;
    }

    int sections() {
        return sections;
    }

    /** Level Chunk With Light, after the packet id. */
    ChunkColumn readChunk(PacketBuffer packet) throws IOException {
        int x = packet.readInt();
        int z = packet.readInt();
        ChunkColumn column = new ChunkColumn(x, z, minSection, sections);
        skipHeightmaps(packet);
        int length = packet.readVarInt();
        if (length < 0 || length > MAX_CHUNK_BUFFER || length > packet.remaining()) {
            throw new IOException("Chunk buffer length " + length + " out of range.");
        }
        PacketBuffer data = packet.slice(length);
        for (int section = 0; section < sections; section++) {
            readSection(data, column, section);
        }
        if (data.remaining() != 0) {
            throw new IOException("Chunk " + x + "," + z + " has " + data.remaining() + " bytes after its "
                    + sections + " sections; the dimension's height does not match the server's.");
        }
        int blockEntities = packet.readVarInt();
        if (blockEntities < 0 || blockEntities > MAX_BLOCK_ENTITIES) {
            throw new IOException("Block entity count " + blockEntities + " out of range.");
        }
        for (int index = 0; index < blockEntities; index++) {
            int packedXZ = packet.readUnsignedByte();
            int y = packet.readShort();
            int type = packet.readVarInt();
            Nbt tag = packet.readUnnamedNbt();
            column.putBlockEntity(new ChunkColumn.BlockEntity((x << 4) + (packedXZ >> 4), y,
                    (z << 4) + (packedXZ & 15), type, tag instanceof NbtCompound compound ? compound : null));
        }
        readLight(packet, column);
        return column;
    }

    /**
     * Light data as Level Chunk With Light and Light Update carry it. Returns a bitmask of touched light section
     * indices (bit {@code s} set for light section {@code s}), or {@code -1L} when more than 64 sections exist.
     */
    long readLight(PacketBuffer packet, ChunkColumn column) throws IOException {
        byte[] skyMask = bitSet(packet);
        byte[] blockMask = bitSet(packet);
        byte[] emptySkyMask = bitSet(packet);
        byte[] emptyBlockMask = bitSet(packet);
        long skyTouched = layers(packet, column, true, skyMask, emptySkyMask);
        long blockTouched = layers(packet, column, false, blockMask, emptyBlockMask);
        if (skyTouched == -1L || blockTouched == -1L) {
            return -1L;
        }
        return skyTouched | blockTouched;
    }

    private static long layers(PacketBuffer packet, ChunkColumn column, boolean sky, byte[] mask, byte[] empty)
            throws IOException {
        int count = packet.readVarInt();
        int sections = column.lightSections();
        int next = 0;
        long touched = sections > Long.SIZE ? -1L : 0L;
        for (int section = 0; section < sections; section++) {
            if (bit(mask, section)) {
                if (next++ >= count) {
                    throw new IOException("Light mask names more sections than the packet carries.");
                }
                byte[] layer = packet.readByteArray(ChunkColumn.LIGHT_BYTES);
                if (layer.length != ChunkColumn.LIGHT_BYTES) {
                    throw new IOException("Light section of " + layer.length + " bytes.");
                }
                column.light(sky, section, layer);
                if (touched != -1L) {
                    touched |= 1L << section;
                }
            } else if (bit(empty, section)) {
                column.light(sky, section, null);
                if (touched != -1L) {
                    touched |= 1L << section;
                }
            }
        }
        if (next != count) {
            throw new IOException("Light data carries " + count + " sections but its mask names " + next + ".");
        }
        return touched;
    }

    /** Replaces every section's biome container on an existing column (ClientboundChunksBiomesPacket). */
    void readColumnBiomes(PacketBuffer data, ChunkColumn column) throws IOException {
        for (int section = 0; section < sections && section < column.sections(); section++) {
            char[] biomes = readSectionContainer(data, biomeEntries, false);
            column.setBiomes(section, biomes, lastUniform);
        }
    }

    private void readSection(PacketBuffer data, ChunkColumn column, int section) throws IOException {
        data.readShort();  // non-empty block count: recomputed by whoever needs it
        data.readShort();  // fluid count
        char[] states = readSectionContainer(data, ChunkColumn.SECTION_STATES, true);
        int uniform = lastUniform;
        char[] biomes = readSectionContainer(data, biomeEntries, false);
        int biome = lastUniform;
        column.section(section, states, uniform, biomes, biome);
    }

    private int lastUniform;

    /**
     * Reads a section paletted container, allocating the output array only when the section is non-uniform.
     * Returns null and stores the single value in {@link #lastUniform} for uniform sections.
     */
    private char[] readSectionContainer(PacketBuffer data, int entries, boolean blocks) throws IOException {
        int limit = blocks ? stateCount : biomeCount;
        int bits = data.readUnsignedByte();
        if (bits == 0) {
            int value = data.readVarInt();
            if (value < 0 || value >= limit) {
                throw new IOException("Palette value " + value + " out of range " + limit + ".");
            }
            lastUniform = value;
            return null;
        }
        int memoryBits = memoryBits(bits, blocks);
        if (memoryBits == 0) {
            lastUniform = 0;
            return null;  // a global palette of one value: vanilla stores no bits for it
        }
        char[] out = new char[entries];
        readPacked(data, out, bits, memoryBits, blocks, limit);
        lastUniform = 0;
        return out;
    }

    /**
     * Reads one paletted container into {@code out}. Returns the value when the container holds a single one
     * (and leaves {@code out} untouched), or -1 after filling {@code out}.
     */
    int readContainer(PacketBuffer data, char[] out, boolean blocks) throws IOException {
        int limit = blocks ? stateCount : biomeCount;
        int bits = data.readUnsignedByte();
        if (bits == 0) {
            int value = data.readVarInt();
            if (value < 0 || value >= limit) {
                throw new IOException("Palette value " + value + " out of range " + limit + ".");
            }
            return value;
        }
        int memoryBits = memoryBits(bits, blocks);
        if (memoryBits == 0) {
            return 0;  // a global palette of one value: vanilla stores no bits for it
        }
        readPacked(data, out, bits, memoryBits, blocks, limit);
        return -1;
    }

    private int memoryBits(int bits, boolean blocks) {
        if (blocks) {
            return bits > 8 ? stateBits : Math.max(bits, 4);
        }
        return bits > biomeMaxIndirect ? biomeBits : bits;
    }

    private void readPacked(PacketBuffer data, char[] out, int bits, int memoryBits, boolean blocks, int limit)
            throws IOException {
        boolean global = blocks ? bits > 8 : bits > biomeMaxIndirect;
        int paletteSize = 0;
        if (!global) {
            paletteSize = data.readVarInt();
            if (paletteSize < 1 || paletteSize > 1 << memoryBits) {
                throw new IOException("Palette of " + paletteSize + " entries for " + memoryBits + " bits.");
            }
            for (int index = 0; index < paletteSize; index++) {
                int value = data.readVarInt();
                if (value < 0 || value >= limit) {
                    throw new IOException("Palette value " + value + " out of range " + limit + ".");
                }
                palette[index] = value;
            }
        }
        int perLong = 64 / memoryBits;
        long mask = (1L << memoryBits) - 1;
        int entries = out.length;
        int longs = (entries + perLong - 1) / perLong;
        if (data.remaining() < longs * 8) {
            throw new IOException("Paletted container needs " + longs + " longs, " + data.remaining() / 8 + " left.");
        }
        int entry = 0;
        for (int index = 0; index < longs; index++) {
            long word = data.readLong();
            for (int slot = 0; slot < perLong && entry < entries; slot++, entry++) {
                int value = (int) (word >>> slot * memoryBits & mask);
                if (global) {
                    if (value >= limit) {
                        throw new IOException("Global id " + value + " out of range " + limit + ".");
                    }
                } else {
                    if (value >= paletteSize) {
                        throw new IOException("Palette index " + value + " of " + paletteSize + ".");
                    }
                    value = palette[value];
                }
                out[entry] = (char) value;
            }
        }
    }

    private static void skipHeightmaps(PacketBuffer packet) throws IOException {
        int count = packet.readVarInt();
        if (count < 0 || count > 16) {
            throw new IOException("Heightmap count " + count + " out of range.");
        }
        for (int index = 0; index < count; index++) {
            packet.readVarInt();  // heightmap type
            int length = packet.readVarInt();
            if (length < 0 || length > packet.remaining() / 8) {
                throw new IOException("Heightmap of " + length + " longs.");
            }
            packet.skip(length * 8);
        }
    }

    /**
     * A BitSet as 26.3 writes it ({@code ByteBufCodecs.BIT_SET}): {@code BitSet.toByteArray()} with a VarInt
     * length, bit {@code i} in byte {@code i / 8} at position {@code i % 8}. (Before 1.20.5 it was a long array.)
     */
    static byte[] bitSet(PacketBuffer packet) throws IOException {
        return packet.readByteArray(1024);
    }

    static boolean bit(byte[] bytes, int index) {
        int at = index >> 3;
        return at < bytes.length && (bytes[at] >> (index & 7) & 1) != 0;
    }

    static int ceilLog2(int value) {
        return value <= 1 ? 0 : 32 - Integer.numberOfLeadingZeros(value - 1);
    }
}
