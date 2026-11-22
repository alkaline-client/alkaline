package alkaline.protocol.modern;

import alkaline.game.data.nbt.NbtCompound;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * One 16-block-wide column of a 26.x world as the server sent it: global block state ids per section, biome ids
 * per 4×4×4 cell, sky and block light, and block entities. Sections are indexed from the dimension's lowest
 * ({@code minSection}); light has one extra section below and above, as vanilla's light engine does.
 *
 * <p>A section holding a single state (all air above the terrain, all stone below it) keeps no array, which
 * keeps a column of 24 sections near the memory of 1.8's 16.
 */
public final class ChunkColumn {
    /**
     * A block entity's position (world coordinates), {@code block_entity_type} id and data: its update tag, null
     * when the type sends none (a chest). {@link ModernBlockEntities} reads the data of the types that render it.
     */
    public record BlockEntity(int x, int y, int z, int type, NbtCompound data) {
    }

    static final int SECTION_STATES = 4096;
    static final int SECTION_BIOMES = 64;
    static final int LIGHT_BYTES = 2048;

    private final int x;
    private final int z;
    private final int minSection;
    private final char[][] states;
    private final int[] uniformState;
    private final char[][] biomes;
    private final int[] uniformBiome;
    private final byte[][] skyLight;
    private final byte[][] blockLight;
    // by local position (see blockEntityKey), in arrival order
    private final Map<Integer, BlockEntity> blockEntities = new LinkedHashMap<>();

    ChunkColumn(int x, int z, int minSection, int sections) {
        this.x = x;
        this.z = z;
        this.minSection = minSection;
        states = new char[sections][];
        uniformState = new int[sections];
        biomes = new char[sections][];
        uniformBiome = new int[sections];
        skyLight = new byte[sections + 2][];
        blockLight = new byte[sections + 2][];
    }

    public int x() {
        return x;
    }

    public int z() {
        return z;
    }

    public int minSection() {
        return minSection;
    }

    public int sections() {
        return states.length;
    }

    public int minY() {
        return minSection << 4;
    }

    /** Height in blocks. */
    public int height() {
        return states.length << 4;
    }

    /** The state at local x and z (0..15) and world y; 0 (air) outside the column's range. */
    public int state(int localX, int y, int localZ) {
        int section = (y >> 4) - minSection;
        if (section < 0 || section >= states.length) {
            return 0;
        }
        char[] cells = states[section];
        return cells == null ? uniformState[section] : cells[index(localX, y & 15, localZ)];
    }

    /** Sets one state, giving a uniform section its own array first when the state differs. */
    void setState(int localX, int y, int localZ, int state) {
        int section = (y >> 4) - minSection;
        if (section < 0 || section >= states.length) {
            return;
        }
        char[] cells = states[section];
        if (cells == null) {
            if (uniformState[section] == state) {
                return;
            }
            cells = new char[SECTION_STATES];
            Arrays.fill(cells, (char) uniformState[section]);
            states[section] = cells;
        }
        cells[index(localX, y & 15, localZ)] = (char) state;
    }

    /** A section's states (index {@code y << 8 | z << 4 | x}), or null when it holds only {@link #uniformState}. */
    public char[] sectionStates(int section) {
        return states[section];
    }

    public int uniformState(int section) {
        return uniformState[section];
    }

    /** Biome id (server's biome registry) of the 4×4×4 cell holding the block; -1 outside the range. */
    public int biome(int localX, int y, int localZ) {
        int section = (y >> 4) - minSection;
        if (section < 0 || section >= biomes.length) {
            return -1;
        }
        char[] cells = biomes[section];
        return cells == null ? uniformBiome[section]
                : cells[((y & 15) >> 2) << 4 | (localZ >> 2) << 2 | localX >> 2];
    }

    /** Sky light 0..15 at local x and z and world y; 0 where the server sent none. */
    public int skyLight(int localX, int y, int localZ) {
        return nibble(skyLight, localX, y, localZ);
    }

    /** Block light 0..15 at local x and z and world y; 0 where the server sent none. */
    public int blockLight(int localX, int y, int localZ) {
        return nibble(blockLight, localX, y, localZ);
    }

    /** The column's block entities, in the order the server sent them. */
    public List<BlockEntity> blockEntities() {
        return List.copyOf(blockEntities.values());
    }

    /** The block entity at local x and z and world y, or null. */
    public BlockEntity blockEntity(int localX, int y, int localZ) {
        return blockEntities.get(blockEntityKey(localX, y, localZ));
    }

    /** Adds or replaces the block entity at its position, which must lie in this column. */
    void putBlockEntity(BlockEntity entity) {
        blockEntities.put(blockEntityKey(entity.x() & 15, entity.y(), entity.z() & 15), entity);
    }

    void removeBlockEntity(int localX, int y, int localZ) {
        blockEntities.remove(blockEntityKey(localX, y, localZ));
    }

    private static int blockEntityKey(int localX, int y, int localZ) {
        return y << 8 | localZ << 4 | localX;
    }

    void section(int section, char[] cells, int uniform, char[] biomeCells, int biome) {
        states[section] = cells;
        uniformState[section] = uniform;
        biomes[section] = biomeCells;
        uniformBiome[section] = biome;
    }

    /** Light sections count {@code sections() + 2}; {@code layer} null or zero-filled clears to 0. */
    void light(boolean sky, int lightSection, byte[] layer) {
        (sky ? skyLight : blockLight)[lightSection] = layer;
    }

    int lightSections() {
        return skyLight.length;
    }

    private int nibble(byte[][] layers, int localX, int y, int localZ) {
        int section = (y >> 4) - minSection + 1;
        if (section < 0 || section >= layers.length || layers[section] == null) {
            return 0;
        }
        int index = index(localX, y & 15, localZ);
        return layers[section][index >> 1] >> ((index & 1) << 2) & 15;
    }

    static int index(int x, int y, int z) {
        return y << 8 | z << 4 | x;
    }
}
