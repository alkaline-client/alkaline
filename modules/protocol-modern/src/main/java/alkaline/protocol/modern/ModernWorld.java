package alkaline.protocol.modern;

import alkaline.version.BlockTable;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import java.util.ArrayList;
import java.util.List;

/**
 * The columns a 26.x server has sent for the current dimension, with their block entities. The session applies
 * chunk, block, block entity and light packets as its events drain; other threads may read it. Access is
 * synchronized: this is the protocol's own store until the version-neutral {@code ClientWorld} (decision 0029, phase 2) takes over, and nothing renders
 * from it yet.
 */
public final class ModernWorld {
    private final Long2ObjectOpenHashMap<ChunkColumn> columns = new Long2ObjectOpenHashMap<>();
    private final BlockTable blocks;
    private int minSection;
    private int sections;

    ModernWorld(int minSection, int sections, BlockTable blocks) {
        this.minSection = minSection;
        this.sections = sections;
        this.blocks = blocks;
    }

    public synchronized int minY() {
        return minSection << 4;
    }

    /** Height in blocks. */
    public synchronized int height() {
        return sections << 4;
    }

    public synchronized int loadedColumns() {
        return columns.size();
    }

    public synchronized boolean isLoaded(int chunkX, int chunkZ) {
        return columns.containsKey(key(chunkX, chunkZ));
    }

    /** The column, or null when it is not loaded. */
    public synchronized ChunkColumn column(int chunkX, int chunkZ) {
        return columns.get(key(chunkX, chunkZ));
    }

    public synchronized List<ChunkColumn> columns() {
        return new ArrayList<>(columns.values());
    }

    /** Global block state id at a world position; 0 (air) where nothing is loaded. */
    public synchronized int state(int x, int y, int z) {
        ChunkColumn column = columns.get(key(x >> 4, z >> 4));
        return column == null ? 0 : column.state(x & 15, y, z & 15);
    }

    public synchronized int skyLight(int x, int y, int z) {
        ChunkColumn column = columns.get(key(x >> 4, z >> 4));
        return column == null ? 0 : column.skyLight(x & 15, y, z & 15);
    }

    public synchronized int blockLight(int x, int y, int z) {
        ChunkColumn column = columns.get(key(x >> 4, z >> 4));
        return column == null ? 0 : column.blockLight(x & 15, y, z & 15);
    }

    /** Biome id at a world position; -1 where nothing is loaded. */
    public synchronized int biome(int x, int y, int z) {
        ChunkColumn column = columns.get(key(x >> 4, z >> 4));
        return column == null ? -1 : column.biome(x & 15, y, z & 15);
    }

    /** The block entity at a world position, or null (none there, or its column is not loaded). */
    public synchronized ChunkColumn.BlockEntity blockEntity(int x, int y, int z) {
        ChunkColumn column = columns.get(key(x >> 4, z >> 4));
        return column == null ? null : column.blockEntity(x & 15, y, z & 15);
    }

    /**
     * Block Entity Data: the block entity takes the server's tag (26.3 {@code handleBlockEntityData} loads it into
     * the block entity of that type, so one of another type ignores it). Returns whether it was applied.
     */
    synchronized boolean updateBlockEntity(ChunkColumn.BlockEntity update) {
        ChunkColumn column = columns.get(key(update.x() >> 4, update.z() >> 4));
        if (column == null) {
            return false;
        }
        ChunkColumn.BlockEntity current = column.blockEntity(update.x() & 15, update.y(), update.z() & 15);
        if (current != null && current.type() != update.type()) {
            return false;
        }
        column.putBlockEntity(update);
        return true;
    }

    /** Forgets every column and takes a new dimension's range (Login and Respawn). */
    synchronized void reset(int newMinSection, int newSections) {
        columns.clear();
        minSection = newMinSection;
        sections = newSections;
    }

    synchronized void put(ChunkColumn column) {
        columns.put(key(column.x(), column.z()), column);
    }

    synchronized void remove(int chunkX, int chunkZ) {
        columns.remove(key(chunkX, chunkZ));
    }

    /** Sets a block where its column is loaded; returns whether it was. */
    synchronized boolean setState(int x, int y, int z, int state) {
        ChunkColumn column = columns.get(key(x >> 4, z >> 4));
        if (column == null) {
            return false;
        }
        // LevelChunk.setBlockState: a different block drops the old block's entity
        int old = column.state(x & 15, y, z & 15);
        if (old != state && blocks.blockOfState(old) != blocks.blockOfState(state)) {
            column.removeBlockEntity(x & 15, y, z & 15);
        }
        column.setState(x & 15, y, z & 15, state);
        return true;
    }

    static long key(int chunkX, int chunkZ) {
        return chunkX & 0xFFFFFFFFL | (chunkZ & 0xFFFFFFFFL) << 32;
    }
}
