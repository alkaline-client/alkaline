package alkaline.protocol.modern;

import alkaline.game.net.PacketBuffer;
import alkaline.version.BlockTable;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.LongConsumer;

/**
 * The columns a 26.x server has sent for the current dimension, with their block entities. The session applies
 * chunk, block, block entity and light packets as its events drain; other threads may read it concurrently under
 * a read/write lock until the version-neutral {@code ClientWorld} (decision 0029, phase 2) takes over.
 */
public final class ModernWorld {
    private final Long2ObjectOpenHashMap<ChunkColumn> columns = new Long2ObjectOpenHashMap<>();
    private final LongOpenHashSet dirtySections = new LongOpenHashSet();
    private final ReentrantReadWriteLock lock = new ReentrantReadWriteLock();
    private final BlockTable blocks;
    private int minSection;
    private int sections;

    ModernWorld(int minSection, int sections, BlockTable blocks) {
        this.minSection = minSection;
        this.sections = sections;
        this.blocks = blocks;
    }

    public int minSection() {
        lock.readLock().lock();
        try {
            return minSection;
        } finally {
            lock.readLock().unlock();
        }
    }

    public int maxSection() {
        lock.readLock().lock();
        try {
            return minSection + sections - 1;
        } finally {
            lock.readLock().unlock();
        }
    }

    public int minY() {
        lock.readLock().lock();
        try {
            return minSection << 4;
        } finally {
            lock.readLock().unlock();
        }
    }

    /** Height in blocks. */
    public int height() {
        lock.readLock().lock();
        try {
            return sections << 4;
        } finally {
            lock.readLock().unlock();
        }
    }

    public int loadedColumns() {
        lock.readLock().lock();
        try {
            return columns.size();
        } finally {
            lock.readLock().unlock();
        }
    }

    public boolean isLoaded(int chunkX, int chunkZ) {
        lock.readLock().lock();
        try {
            return columns.containsKey(key(chunkX, chunkZ));
        } finally {
            lock.readLock().unlock();
        }
    }

    /** The column, or null when it is not loaded. */
    public ChunkColumn column(int chunkX, int chunkZ) {
        lock.readLock().lock();
        try {
            return columns.get(key(chunkX, chunkZ));
        } finally {
            lock.readLock().unlock();
        }
    }

    public List<ChunkColumn> columns() {
        lock.readLock().lock();
        try {
            return new ArrayList<>(columns.values());
        } finally {
            lock.readLock().unlock();
        }
    }

    /** Global block state id at a world position; 0 (air) where nothing is loaded. */
    public int state(int x, int y, int z) {
        lock.readLock().lock();
        try {
            ChunkColumn column = columns.get(key(x >> 4, z >> 4));
            return column == null ? 0 : column.state(x & 15, y, z & 15);
        } finally {
            lock.readLock().unlock();
        }
    }

    public int skyLight(int x, int y, int z) {
        lock.readLock().lock();
        try {
            ChunkColumn column = columns.get(key(x >> 4, z >> 4));
            return column == null ? 0 : column.skyLight(x & 15, y, z & 15);
        } finally {
            lock.readLock().unlock();
        }
    }

    public int blockLight(int x, int y, int z) {
        lock.readLock().lock();
        try {
            ChunkColumn column = columns.get(key(x >> 4, z >> 4));
            return column == null ? 0 : column.blockLight(x & 15, y, z & 15);
        } finally {
            lock.readLock().unlock();
        }
    }

    /** Packed light ({@code sky << 4 | block}) at a world position. */
    public int light(int x, int y, int z) {
        lock.readLock().lock();
        try {
            ChunkColumn column = columns.get(key(x >> 4, z >> 4));
            if (column == null) {
                return 0xF0;
            }
            return (column.skyLight(x & 15, y, z & 15) << 4) | column.blockLight(x & 15, y, z & 15);
        } finally {
            lock.readLock().unlock();
        }
    }

    /** Biome id at a world position; -1 where nothing is loaded. */
    public int biome(int x, int y, int z) {
        lock.readLock().lock();
        try {
            ChunkColumn column = columns.get(key(x >> 4, z >> 4));
            return column == null ? -1 : column.biome(x & 15, y, z & 15);
        } finally {
            lock.readLock().unlock();
        }
    }

    /** Writes column biome ids at y=64 into a {@code sizeX * sizeZ} array (x fastest), clamping to 0..255. */
    public void copyBiomes(int originX, int originZ, int sizeX, int sizeZ, byte[] out) {
        copyBiomes(originX, 64, originZ, sizeX, sizeZ, out);
    }

    /** Writes column biome ids at {@code sampleY} into a {@code sizeX * sizeZ} array (x fastest), clamping to 0..255. */
    public void copyBiomes(int originX, int sampleY, int originZ, int sizeX, int sizeZ, byte[] out) {
        java.util.Arrays.fill(out, (byte) 0);
        lock.readLock().lock();
        try {
            int clampedY = Math.clamp(sampleY, minSection << 4, ((minSection + sections) << 4) - 1);
            int minCx = originX >> 4;
            int maxCx = (originX + sizeX - 1) >> 4;
            int minCz = originZ >> 4;
            int maxCz = (originZ + sizeZ - 1) >> 4;
            for (int cz = minCz; cz <= maxCz; cz++) {
                int zStart = Math.max(0, (cz << 4) - originZ);
                int zEnd = Math.min(sizeZ, ((cz + 1) << 4) - originZ);
                for (int cx = minCx; cx <= maxCx; cx++) {
                    ChunkColumn col = columns.get(key(cx, cz));
                    if (col == null) {
                        continue;
                    }
                    int xStart = Math.max(0, (cx << 4) - originX);
                    int xEnd = Math.min(sizeX, ((cx + 1) << 4) - originX);
                    for (int dz = zStart; dz < zEnd; dz++) {
                        int lz = (originZ + dz) & 15;
                        int row = dz * sizeX;
                        for (int dx = xStart; dx < xEnd; dx++) {
                            int b = col.biome((originX + dx) & 15, clampedY, lz);
                            if (b > 0) {
                                out[row + dx] = (byte) Math.min(255, b);
                            }
                        }
                    }
                }
            }
        } finally {
            lock.readLock().unlock();
        }
    }

    /** The block entity at a world position, or null (none there, or its column is not loaded). */
    public ChunkColumn.BlockEntity blockEntity(int x, int y, int z) {
        lock.readLock().lock();
        try {
            ChunkColumn column = columns.get(key(x >> 4, z >> 4));
            return column == null ? null : column.blockEntity(x & 15, y, z & 15);
        } finally {
            lock.readLock().unlock();
        }
    }

    /**
     * Block Entity Data: the block entity takes the server's tag (26.3 {@code handleBlockEntityData} loads it into
     * the block entity of that type, so one of another type ignores it). Returns whether it was applied.
     */
    boolean updateBlockEntity(ChunkColumn.BlockEntity update) {
        lock.writeLock().lock();
        try {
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
        } finally {
            lock.writeLock().unlock();
        }
    }

    /** Forgets every column and takes a new dimension's range (Login and Respawn). */
    void reset(int newMinSection, int newSections) {
        lock.writeLock().lock();
        try {
            columns.clear();
            dirtySections.clear();
            minSection = newMinSection;
            sections = newSections;
        } finally {
            lock.writeLock().unlock();
        }
    }

    void put(ChunkColumn column) {
        lock.writeLock().lock();
        try {
            columns.put(key(column.x(), column.z()), column);
            markColumnAndNeighbors(column.x(), column.z());
        } finally {
            lock.writeLock().unlock();
        }
    }

    void remove(int chunkX, int chunkZ) {
        lock.writeLock().lock();
        try {
            columns.remove(key(chunkX, chunkZ));
            markColumnAndNeighbors(chunkX, chunkZ);
        } finally {
            lock.writeLock().unlock();
        }
    }

    void markLightChanged(int chunkX, int chunkZ) {
        lock.writeLock().lock();
        try {
            markColumnAndNeighbors(chunkX, chunkZ);
        } finally {
            lock.writeLock().unlock();
        }
    }

    void updateColumnBiomes(int chunkX, int chunkZ, PacketBuffer data, ChunkDecoder decoder) throws IOException {
        lock.writeLock().lock();
        try {
            ChunkColumn column = columns.get(key(chunkX, chunkZ));
            if (column != null) {
                decoder.readColumnBiomes(data, column);
                markColumnAndNeighbors(chunkX, chunkZ);
            }
        } finally {
            lock.writeLock().unlock();
        }
    }

    void updateColumnLight(int chunkX, int chunkZ, PacketBuffer data, ChunkDecoder decoder) throws IOException {
        lock.writeLock().lock();
        try {
            ChunkColumn column = columns.get(key(chunkX, chunkZ));
            if (column != null) {
                long touched = decoder.readLight(data, column);
                if (touched == -1L) {
                    markColumnAndNeighbors(chunkX, chunkZ);
                } else {
                    markLightSectionsAndNeighbors(chunkX, chunkZ, touched, column.lightSections());
                }
            }
        } finally {
            lock.writeLock().unlock();
        }
    }

    /** Sets a block where its column is loaded; returns whether it was. */
    boolean setState(int x, int y, int z, int state) {
        lock.writeLock().lock();
        try {
            ChunkColumn column = columns.get(key(x >> 4, z >> 4));
            if (column == null) {
                return false;
            }
            // LevelChunk.setBlockState: a different block drops the old block's entity
            int old = column.state(x & 15, y, z & 15);
            if (old == state) {
                return true;
            }
            if (blocks.blockOfState(old) != blocks.blockOfState(state)) {
                column.removeBlockEntity(x & 15, y, z & 15);
            }
            column.setState(x & 15, y, z & 15, state);
            markBlockNeighborhood(x, y, z);
            return true;
        } finally {
            lock.writeLock().unlock();
        }
    }

    /** True when the section's column is unloaded or holds only air (0), so meshing can skip filling the halo. */
    public boolean sectionAbsent(int sectionX, int sectionY, int sectionZ) {
        lock.readLock().lock();
        try {
            ChunkColumn col = columns.get(key(sectionX, sectionZ));
            if (col == null) {
                return true;
            }
            int idx = sectionY - col.minSection();
            if (idx < 0 || idx >= col.sections()) {
                return true;
            }
            return col.sectionStates(idx) == null && col.uniformState(idx) == 0;
        } finally {
            lock.readLock().unlock();
        }
    }

    /**
     * Copies a padded section volume (x fastest, then y, then z) of global state ids and packed light
     * ({@code sky << 4 | block}) for {@code BlockSource.fill}.
     */
    public void copy(int originX, int originY, int originZ, int sizeX, int sizeY, int sizeZ,
                     char[] ids, byte[] light) {
        java.util.Arrays.fill(ids, (char) 0);
        java.util.Arrays.fill(light, (byte) 0xF0);
        lock.readLock().lock();
        try {
            int minCx = originX >> 4;
            int maxCx = (originX + sizeX - 1) >> 4;
            int minCz = originZ >> 4;
            int maxCz = (originZ + sizeZ - 1) >> 4;
            int minSy = originY >> 4;
            int maxSy = (originY + sizeY - 1) >> 4;
            int planeStride = sizeY * sizeX;
            for (int cz = minCz; cz <= maxCz; cz++) {
                int zStart = Math.max(0, (cz << 4) - originZ);
                int zEnd = Math.min(sizeZ, ((cz + 1) << 4) - originZ);
                for (int cx = minCx; cx <= maxCx; cx++) {
                    ChunkColumn col = columns.get(key(cx, cz));
                    if (col == null) {
                        continue;
                    }
                    int xStart = Math.max(0, (cx << 4) - originX);
                    int xEnd = Math.min(sizeX, ((cx + 1) << 4) - originX);
                    int xLen = xEnd - xStart;
                    int srcX0 = (originX + xStart) & 15;
                    int colMinSec = col.minSection();
                    int colSecCount = col.sections();
                    for (int sy = minSy; sy <= maxSy; sy++) {
                        int yStart = Math.max(0, (sy << 4) - originY);
                        int yEnd = Math.min(sizeY, ((sy + 1) << 4) - originY);
                        int sIdx = sy - colMinSec;
                        boolean validStateSec = sIdx >= 0 && sIdx < colSecCount;
                        char[] secStates = validStateSec ? col.sectionStates(sIdx) : null;
                        char uniform = validStateSec ? (char) col.uniformState(sIdx) : 0;
                        int lIdx = sIdx + 1;
                        byte[] skyArr = col.skyLightSection(lIdx);
                        byte[] blkArr = col.blockLightSection(lIdx);

                        for (int dz = zStart; dz < zEnd; dz++) {
                            int localZShift = ((originZ + dz) & 15) << 4;
                            int zBase = dz * planeStride;
                            for (int dy = yStart; dy < yEnd; dy++) {
                                int yzBase = (((originY + dy) & 15) << 8) | localZShift;
                                int dstStart = zBase + dy * sizeX + xStart;
                                if (secStates != null) {
                                    int srcOff = yzBase | srcX0;
                                    if (xLen >= 8) {
                                        System.arraycopy(secStates, srcOff, ids, dstStart, xLen);
                                    } else {
                                        for (int i = 0; i < xLen; i++) {
                                            ids[dstStart + i] = secStates[srcOff + i];
                                        }
                                    }
                                } else if (uniform != 0) {
                                    for (int i = 0; i < xLen; i++) {
                                        ids[dstStart + i] = uniform;
                                    }
                                }
                                if (skyArr == null && blkArr == null) {
                                    for (int i = 0; i < xLen; i++) {
                                        light[dstStart + i] = 0;
                                    }
                                } else if (blkArr == null) {
                                    int cell = yzBase | srcX0;
                                    for (int i = 0; i < xLen; i++, cell++) {
                                        int sky = (skyArr[cell >> 1] >> ((cell & 1) << 2)) & 15;
                                        light[dstStart + i] = (byte) (sky << 4);
                                    }
                                } else if (skyArr == null) {
                                    int cell = yzBase | srcX0;
                                    for (int i = 0; i < xLen; i++, cell++) {
                                        light[dstStart + i] = (byte) ((blkArr[cell >> 1] >> ((cell & 1) << 2)) & 15);
                                    }
                                } else {
                                    int cell = yzBase | srcX0;
                                    for (int i = 0; i < xLen; i++, cell++) {
                                        int nibbleIdx = cell >> 1;
                                        int shift = (cell & 1) << 2;
                                        int sky = (skyArr[nibbleIdx] >> shift) & 15;
                                        int blk = (blkArr[nibbleIdx] >> shift) & 15;
                                        light[dstStart + i] = (byte) ((sky << 4) | blk);
                                    }
                                }
                            }
                        }
                    }
                }
            }
        } finally {
            lock.readLock().unlock();
        }
    }

    /** Drains section keys changed since the last drain (packed with {@link #sectionKey}). */
    public void drainChanged(LongConsumer consumer) {
        lock.writeLock().lock();
        try {
            if (dirtySections.isEmpty()) {
                return;
            }
            var it = dirtySections.iterator();
            while (it.hasNext()) {
                consumer.accept(it.nextLong());
            }
            dirtySections.clear();
        } finally {
            lock.writeLock().unlock();
        }
    }

    private void markLightSectionsAndNeighbors(int cx, int cz, long lightMask, int lightSections) {
        if (lightMask == 0L) {
            return;
        }
        int maxSection = minSection + sections - 1;
        for (int ls = 0; ls < lightSections; ls++) {
            if (((lightMask >>> ls) & 1L) == 0L) {
                continue;
            }
            int sy = minSection + ls - 1;
            for (int dy = -1; dy <= 1; dy++) {
                int ny = sy + dy;
                if (ny < minSection || ny > maxSection) {
                    continue;
                }
                for (int dz = -1; dz <= 1; dz++) {
                    for (int dx = -1; dx <= 1; dx++) {
                        dirtySections.add(sectionKey(cx + dx, ny, cz + dz));
                    }
                }
            }
        }
    }

    private void markColumnAndNeighbors(int cx, int cz) {
        for (int dz = -1; dz <= 1; dz++) {
            for (int dx = -1; dx <= 1; dx++) {
                for (int sy = minSection; sy < minSection + sections; sy++) {
                    dirtySections.add(sectionKey(cx + dx, sy, cz + dz));
                }
            }
        }
    }

    private void markBlockNeighborhood(int x, int y, int z) {
        int sx = x >> 4, sy = y >> 4, sz = z >> 4;
        int lx = x & 15, ly = y & 15, lz = z & 15;
        int minDx = lx < 2 ? -1 : 0, maxDx = lx >= 14 ? 1 : 0;
        int minDy = ly < 2 ? -1 : 0, maxDy = ly >= 14 ? 1 : 0;
        int minDz = lz < 2 ? -1 : 0, maxDz = lz >= 14 ? 1 : 0;
        for (int dz = minDz; dz <= maxDz; dz++) {
            for (int dy = minDy; dy <= maxDy; dy++) {
                int ny = sy + dy;
                if (ny < minSection || ny >= minSection + sections) continue;
                for (int dx = minDx; dx <= maxDx; dx++) {
                    dirtySections.add(sectionKey(sx + dx, ny, sz + dz));
                }
            }
        }
    }

    public static long sectionKey(int sx, int sy, int sz) {
        return ((long) sx & 0x3FFFFFL) << 42 | ((long) sz & 0x3FFFFFL) << 20 | ((long) sy & 0xFFFFFL);
    }

    public static int sectionKeyX(long key) { return (int) (key >> 42); }
    public static int sectionKeyZ(long key) { return (int) (key << 22 >> 42); }
    public static int sectionKeyY(long key) { return (int) (key << 44 >> 44); }

    static long key(int chunkX, int chunkZ) {
        return chunkX & 0xFFFFFFFFL | (chunkZ & 0xFFFFFFFFL) << 32;
    }
}
