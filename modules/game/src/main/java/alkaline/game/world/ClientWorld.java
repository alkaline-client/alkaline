package alkaline.game.world;

import alkaline.game.net.PacketBuffer;
import java.io.IOException;
import java.util.Arrays;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.LongConsumer;

/**
 * The blocks and light the server has sent, by chunk column: 16 sections of 16x16x16 block states ({@code id << 4
 * | metadata}, vanilla's 1.8 chunk storage) with block and sky light nibbles.
 *
 * <p>Thread safety: the network thread applies chunk data and block changes; meshing workers read concurrently.
 * Sections are never modified in place: a change copies the section and publishes the copy, so a reader always
 * sees one consistent section. Changed sections are queued for re-meshing ({@link #drainChanged}).
 */
public final class ClientWorld {
    public static final int SECTIONS = 16;
    private static final int SECTION_CELLS = 4096;

    /** One immutable section snapshot. Light arrays hold one nibble per cell, the even cell in the low nibble. */
    record Section(char[] states, byte[] blockLight, byte[] skyLight) {
        static final byte[] ZERO_LIGHT = new byte[2048];
        static final byte[] FULL_LIGHT = filled((byte) 0xFF);
        static final Section EMPTY_LIT = new Section(new char[SECTION_CELLS], ZERO_LIGHT, FULL_LIGHT);
        static final Section EMPTY_DARK = new Section(new char[SECTION_CELLS], ZERO_LIGHT, ZERO_LIGHT);

        private static byte[] filled(byte value) {
            byte[] light = new byte[2048];
            Arrays.fill(light, value);
            return light;
        }

        static byte[] internLight(byte[] raw) {
            if (raw == null || raw.length != 2048) {
                return raw;
            }
            byte first = raw[0];
            if (first != 0 && first != (byte) 0xFF) {
                return raw;
            }
            for (int i = 1; i < raw.length; i++) {
                if (raw[i] != first) {
                    return raw;
                }
            }
            return first == 0 ? ZERO_LIGHT : FULL_LIGHT;
        }
    }

    private static final class Column {
        final Section[] sections = new Section[SECTIONS];
        /** Biome id per (z << 4 | x); plains until the server sends biomes. */
        volatile byte[] biomes = DEFAULT_BIOMES;
        /**
         * Bumped after every change to the sections' blocks. A height cache is valid only at the version it was
         * computed from: a reader computing from old sections while the network thread changes them stores a
         * cache that is already stale, and the version tells the next reader so.
         */
        final AtomicInteger blocksVersion = new AtomicInteger();
        /** Cached precipitation heights per (z << 4 | x). */
        volatile Heights precipitation;
        /** Cached light heights per (z << 4 | x): one above the top block with any opacity. */
        volatile Heights heights;

        /** Call after publishing changed sections. */
        void blocksChanged() {
            blocksVersion.incrementAndGet();
        }
    }

    /** A per-column height table and the {@link Column#blocksVersion} it was computed from. */
    private record Heights(int version, short[] values, Object rule) {
    }

    /** 1.8.9's light properties of a block id, for relighting: Block.getLightOpacity (0..255) and getLightValue. */
    public interface LightRules {
        int opacity(int id);

        int emission(int id);
    }

    private static final byte[] DEFAULT_BIOMES = filledBiomes();

    private static byte[] filledBiomes() {
        byte[] biomes = new byte[256];
        Arrays.fill(biomes, (byte) 1);
        return biomes;
    }

    private final ConcurrentHashMap<Long, Column> columns = new ConcurrentHashMap<>();
    /**
     * A column looked up, so repeated lookups (the render thread asks about the same few columns many times a
     * frame) neither box a key nor search the map. The version guards against keeping a column that was replaced
     * or unloaded while it was being looked up.
     */
    private record Cached(long key, Column column, int version) {
    }

    /**
     * Direct-mapped by the chunk's low coordinate bits, so lookups that alternate between nearby columns (entities
     * spread over several chunks) keep hitting. Entries are immutable, so a racing reader sees a whole one.
     */
    private final Cached[] cached = new Cached[64];
    private volatile int columnVersion;
    /**
     * Sections changed since the last drain, once each: a column load touches 27 sections per section and
     * relighting touches the same few sections cell after cell, so a queue would hand most of them out many times.
     */
    private final java.util.Set<Long> changed = java.util.concurrent.ConcurrentHashMap.newKeySet();
    /**
     * Sections whose block states changed (not their light, not a neighbor's halo), for consumers that read only
     * a section's own blocks, such as chest discovery ({@link #drainBlockChanges}).
     */
    private final java.util.Set<Long> blockChanged = java.util.concurrent.ConcurrentHashMap.newKeySet();
    private final boolean skyLight;
    private final WorldBorder border = new WorldBorder();
    /** Relights after block changes once {@link #lightRules} are set; null until then. */
    private volatile Relighter relighter;

    /** @param skyLight whether the dimension has sky light (the overworld; not the nether or end) */
    public ClientWorld(boolean skyLight) {
        this.skyLight = skyLight;
    }

    /** The border of this world; a new dimension starts with a new one, which the server then initializes. */
    public WorldBorder border() {
        return border;
    }

    public boolean hasSkyLight() {
        return skyLight;
    }

    /** Relight around block changes with these rules from now on, as vanilla's client does; null stops it. */
    public void lightRules(LightRules rules) {
        relighter = rules == null ? null : new Relighter(this, rules);
    }

    /**
     * The column map key: x and z packed, then multiplied by an odd constant. The multiply is a bijection on 64-bit
     * values, so keys stay unique, and it spreads both coordinates over Long.hashCode's {@code high ^ low}: the plain
     * packing hashes to {@code x ^ z}, which collides for every column on a diagonal and turned the map's buckets
     * into trees around the player.
     */
    private static long columnKey(int chunkX, int chunkZ) {
        return ((long) chunkX << 32 | chunkZ & 0xFFFFFFFFL) * 0x9E3779B97F4A7C15L;
    }

    /** Section key for change notifications: x and z (22 bits each) and y (8 bits). */
    public static long sectionKey(int x, int y, int z) {
        return ((long) x & 0x3FFFFF) << 30 | ((long) z & 0x3FFFFF) << 8 | y & 0xFF;
    }

    public static int sectionKeyX(long key) {
        return (int) (key << 12 >> 42);
    }

    public static int sectionKeyZ(long key) {
        return (int) (key << 34 >> 42);
    }

    public static int sectionKeyY(long key) {
        return (int) (key & 0xFF);
    }

    /** The column at chunk coordinates, or null; see {@link Cached}. */
    private Column column(int chunkX, int chunkZ) {
        long key = columnKey(chunkX, chunkZ);
        int version = columnVersion;
        int slot = (chunkX & 7) | (chunkZ & 7) << 3;
        Cached hit = cached[slot];
        if (hit != null && hit.key == key && hit.version == version) {
            return hit.column;
        }
        Column column = columns.get(key);
        if (column != null) {
            cached[slot] = new Cached(key, column, version);
        }
        return column;
    }

    public boolean isLoaded(int chunkX, int chunkZ) {
        return columns.containsKey(columnKey(chunkX, chunkZ));
    }

    public int loadedColumns() {
        return columns.size();
    }

    // ---- reading -------------------------------------------------------------------------------------------

    /** The block state at a position; air outside loaded columns and the 0..255 height range. */
    public int state(int x, int y, int z) {
        if (y < 0 || y > 255) {
            return 0;
        }
        Column column = column(x >> 4, z >> 4);
        if (column == null) {
            return 0;
        }
        Section section = column.sections[y >> 4];
        return section == null ? 0 : section.states[cell(x, y, z)];
    }

    /** Light at a position as {@code sky << 4 | block}. */
    public int light(int x, int y, int z) {
        if (y > 255) {
            return skyLight ? 0xF0 : 0;
        }
        if (y < 0) {
            return 0;
        }
        Column column = column(x >> 4, z >> 4);
        if (column == null) {
            return skyLight ? 0xF0 : 0;
        }
        Section section = column.sections[y >> 4];
        if (section == null) {
            return skyLight ? 0xF0 : 0;
        }
        int cell = cell(x, y, z);
        return nibble(section.skyLight, cell) << 4 | nibble(section.blockLight, cell);
    }

    /**
     * Copies a box of states and light into flat arrays (x fastest, then y, then z), resolving each column
     * once. Used by section meshing.
     */
    public void copy(int minX, int minY, int minZ, int sizeX, int sizeY, int sizeZ, char[] states, byte[] light) {
        byte openSky = (byte) (skyLight ? 0xF0 : 0);
        for (int dz = 0; dz < sizeZ; dz++) {
            int z = minZ + dz;
            for (int dx = 0; dx < sizeX; dx++) {
                int x = minX + dx;
                Column column = column(x >> 4, z >> 4);
                for (int dy = 0; dy < sizeY; dy++) {
                    int y = minY + dy;
                    int index = dx + dy * sizeX + dz * sizeX * sizeY;
                    if (y < 0) {
                        states[index] = 0;
                        light[index] = 0;
                        continue;
                    }
                    Section section = column == null || y > 255 ? null : column.sections[y >> 4];
                    if (section == null) {
                        states[index] = 0;
                        light[index] = openSky;
                        continue;
                    }
                    int cell = cell(x, y, z);
                    states[index] = section.states[cell];
                    light[index] = (byte) (nibble(section.skyLight, cell) << 4 | nibble(section.blockLight, cell));
                }
            }
        }
    }

    /**
     * Copies one section's block states (index {@code y << 8 | z << 4 | x}) into {@code states}; false when the
     * column is not loaded or the section is empty (all air), leaving {@code states} untouched.
     */
    public boolean sectionStates(int sectionX, int sectionY, int sectionZ, char[] states) {
        if (sectionY < 0 || sectionY >= SECTIONS) {
            return false;
        }
        Column column = column(sectionX, sectionZ);
        Section section = column == null ? null : column.sections[sectionY];
        if (section == null) {
            return false;
        }
        System.arraycopy(section.states, 0, states, 0, section.states.length);
        return true;
    }

    /** Whether a section holds no blocks at all: outside 0..15, in an unloaded column, or never sent. */
    public boolean sectionAbsent(int sectionX, int sectionY, int sectionZ) {
        if (sectionY < 0 || sectionY >= SECTIONS) {
            return true;
        }
        Column column = column(sectionX, sectionZ);
        return column == null || column.sections[sectionY] == null;
    }

    static int cell(int x, int y, int z) {
        return (y & 15) << 8 | (z & 15) << 4 | x & 15;
    }

    static int nibble(byte[] array, int cell) {
        int value = array[cell >> 1];
        return (cell & 1) == 0 ? value & 15 : value >> 4 & 15;
    }

    /** The biome id of a column (plains where none is known). */
    public int biome(int x, int z) {
        Column column = column(x >> 4, z >> 4);
        return column == null ? 1 : column.biomes[(z & 15) << 4 | x & 15] & 0xFF;
    }

    /**
     * Chunk.getPrecipitationHeight: one above the highest block that blocks movement or is a liquid, as
     * {@code stops} decides from a block id; 0 in unloaded columns. Cached per column until it changes.
     */
    public int precipitationHeight(int x, int z, java.util.function.IntPredicate stops) {
        Column column = column(x >> 4, z >> 4);
        if (column == null) {
            return 0;
        }
        Heights cached = column.precipitation;
        int version = column.blocksVersion.get();
        short[] heights;
        if (cached != null && cached.version() == version && cached.rule() == stops) {
            heights = cached.values();
        } else {
            // Read the version before the sections: a change racing this computation bumps it past `version`.
            heights = new short[256];
            for (int cell = 0; cell < 256; cell++) {
                int localX = cell & 15;
                int localZ = cell >> 4;
                int height = 0;
                for (int y = 255; y >= 0 && height == 0; y--) {
                    Section section = column.sections[y >> 4];
                    if (section == null) {
                        y &= ~15;
                        continue;
                    }
                    if (stops.test(section.states[(y & 15) << 8 | localZ << 4 | localX] >> 4)) {
                        height = y + 1;
                    }
                }
                heights[cell] = (short) height;
            }
            column.precipitation = new Heights(version, heights, stops);
        }
        return heights[(z & 15) << 4 | x & 15];
    }

    // ---- changes from the server ---------------------------------------------------------------------------

    /**
     * Applies one column of chunk data (protocol 47): for each section in {@code mask}, 4096 block states as
     * little-endian shorts, then each section's block light, then (with sky light) each section's sky light,
     * then 256 biome bytes when {@code groundUp}. A ground-up column with an empty mask loads an empty column (a
     * void column in the End): as vanilla's handleMapChunkBulk does, its biomes are read, so the next column in a
     * bulk packet starts where it should. A single Chunk Data packet with that shape is an unload instead, which
     * the caller handles ({@link #unload}).
     */
    public void applyChunk(int chunkX, int chunkZ, boolean groundUp, int mask, PacketBuffer data) throws IOException {
        long key = columnKey(chunkX, chunkZ);
        int count = Integer.bitCount(mask & 0xFFFF);
        char[][] states = new char[count][];
        byte[][] blockLight = new byte[count][];
        byte[][] sky = new byte[count][];
        byte[] raw = new byte[SECTION_CELLS * 2];
        for (int index = 0; index < count; index++) {
            data.readInto(raw, 0, raw.length);
            char[] section = new char[SECTION_CELLS];
            for (int cell = 0; cell < SECTION_CELLS; cell++) {
                section[cell] = (char) ((raw[cell * 2] & 0xFF) | (raw[cell * 2 + 1] & 0xFF) << 8);
            }
            states[index] = section;
        }
        for (int index = 0; index < count; index++) {
            blockLight[index] = Section.internLight(data.readBytes(2048));
        }
        for (int index = 0; index < count; index++) {
            sky[index] = skyLight ? Section.internLight(data.readBytes(2048)) : Section.ZERO_LIGHT;
        }
        byte[] biomes = groundUp && data.remaining() >= 256 ? data.readBytes(256) : null;
        Column column = groundUp ? new Column() : columns.computeIfAbsent(key, ignored -> new Column());
        if (!groundUp) {
            synchronized (column) {
                fillSections(column, mask, states, blockLight, sky);
            }
        } else {
            Column existing = columns.get(key);
            fillSections(column, mask, states, blockLight, sky);
            if (biomes != null) {
                column.biomes = biomes;
            }
            columns.put(key, column);
            columnVersion++;
            if (existing != null) {
                // Rewrites of a loaded column change every section.
                mask = 0xFFFF;
            }
        }
        for (int y = 0; y < SECTIONS; y++) {
            if (groundUp || (mask >> y & 1) != 0) {
                markAround(chunkX, y, chunkZ);
                blockChanged.add(sectionKey(chunkX, y, chunkZ));
            }
        }
    }

    private void fillSections(Column column, int mask, char[][] states, byte[][] blockLight, byte[][] sky) {
        int index = 0;
        for (int y = 0; y < SECTIONS; y++) {
            if ((mask >> y & 1) != 0) {
                column.sections[y] = new Section(states[index], blockLight[index], sky[index]);
                index++;
            }
        }
        column.blocksChanged();
    }

    public void unload(int chunkX, int chunkZ) {
        if (columns.remove(columnKey(chunkX, chunkZ)) != null) {
            columnVersion++;
            for (int y = 0; y < SECTIONS; y++) {
                markAround(chunkX, y, chunkZ);
                blockChanged.add(sectionKey(chunkX, y, chunkZ));
            }
        }
    }

    /** One block change, relit as vanilla's Chunk.setBlockState and World.checkLight do. */
    public void setBlock(int x, int y, int z, int state) {
        if (change(x, y, z, state, null)) {
            changedAt(x, y, z);
            Relighter light = relighter;
            if (light != null) {
                light.publish();
            }
        }
    }

    /**
     * Several changes in one column, as Multi Block Change carries them: (x | z << 4 | y << 8, state) pairs.
     * Applied in order, each relit before the next as vanilla's handleMultiBlockChange does; light is published
     * once.
     */
    public void setBlocks(int chunkX, int chunkZ, int[] positions, int[] states, int count) {
        if (columns.get(columnKey(chunkX, chunkZ)) == null) {
            return;
        }
        Batch batch = new Batch();
        for (int index = 0; index < count; index++) {
            int x = chunkX * 16 + (positions[index] & 15);
            int y = positions[index] >> 8 & 255;
            int z = chunkZ * 16 + (positions[index] >> 4 & 15);
            if (change(x, y, z, states[index], batch)) {
                changedAt(x, y, z);
            }
        }
        Relighter light = relighter;
        if (light != null) {
            light.publish();
        }
    }

    /**
     * Sets each (x, y, z) triple to air, in order, as Explosion.doExplosionB does on the client: each change is
     * relit before the next, identical states are skipped, each touched section is copied once.
     */
    public void clearBlocks(int[] positions) {
        Batch batch = new Batch();
        for (int index = 0; index + 2 < positions.length; index += 3) {
            int x = positions[index];
            int y = positions[index + 1];
            int z = positions[index + 2];
            if (change(x, y, z, 0, batch)) {
                changedAt(x, y, z);
            }
        }
        Relighter light = relighter;
        if (light != null) {
            light.publish();
        }
    }

    /**
     * Sections copied by one batch of changes. A copy is published at its first change and the batch's later
     * changes write into it in place: each is one whole char, so a reader sees the world between two of the
     * batch's changes, as it would between two packets, and the cells it reads are re-meshed afterwards.
     */
    private static final class Batch {
        private final java.util.IdentityHashMap<Section, Boolean> owned = new java.util.IdentityHashMap<>();
    }

    /**
     * Applies one change and its relighting (not published); false when nothing changed (outside the world, an
     * unloaded column, or the state it already had: Chunk.setBlockState returns before relighting then).
     */
    private boolean change(int x, int y, int z, int state, Batch batch) {
        if (y < 0 || y > 255) {
            return false;
        }
        Column column = column(x >> 4, z >> 4);
        if (column == null) {
            return false;
        }
        Relighter light = relighter;
        int cell = cell(x, y, z);
        int oldId;
        int oldHeight;
        synchronized (column) {
            Section section = column.sections[y >> 4];
            int old = section == null ? 0 : section.states[cell];
            if (old == state) {
                return false;
            }
            oldId = old >> 4;
            oldHeight = light == null ? 0 : height(x, z, light.rules());
            if (section != null && batch != null && batch.owned.containsKey(section)) {
                section.states[cell] = (char) state;
            } else {
                Section base = section == null ? empty() : section;
                char[] states = base.states.clone();
                states[cell] = (char) state;
                Section copy = new Section(states, base.blockLight, base.skyLight);
                column.sections[y >> 4] = copy;
                if (batch != null) {
                    batch.owned.put(copy, Boolean.TRUE);
                }
            }
            int version = column.blocksVersion.get();
            column.blocksChanged();
            updateHeights(column, version, x & 15, y, z & 15, state >> 4);
        }
        if (light != null) {
            light.changed(x, y, z, oldId, state >> 4, oldHeight);
        }
        return true;
    }

    /**
     * Carries the column's height caches across one block change instead of letting the next reader rebuild all
     * 256 entries: a block at or above the top raises it; removing the top block scans only that column down.
     * Runs under the column's lock, right after the change moved the version from {@code version}.
     */
    private void updateHeights(Column column, int version, int localX, int y, int localZ, int newId) {
        Heights heights = column.heights;
        if (heights != null && heights.version() == version && heights.rule() instanceof LightRules rules) {
            column.heights = moved(column, heights, version + 1, localX, y, localZ,
                    rules.opacity(newId) != 0, id -> rules.opacity(id) != 0);
        }
        Heights precipitation = column.precipitation;
        if (precipitation != null && precipitation.version() == version
                && precipitation.rule() instanceof java.util.function.IntPredicate stops) {
            column.precipitation = moved(column, precipitation, version + 1, localX, y, localZ, stops.test(newId),
                    stops);
        }
    }

    private static Heights moved(Column column, Heights heights, int version, int localX, int y, int localZ,
                                 boolean stopsHere, java.util.function.IntPredicate stops) {
        int cell = localZ << 4 | localX;
        int height = heights.values()[cell];
        int moved = height;
        if (stopsHere && y + 1 > height) {
            moved = y + 1;
        } else if (!stopsHere && y + 1 == height) {
            moved = 0;
            for (int below = y - 1; below >= 0; below--) {
                Section section = column.sections[below >> 4];
                if (section == null) {
                    below &= ~15;
                    continue;
                }
                if (stops.test(section.states[(below & 15) << 8 | cell] >> 4)) {
                    moved = below + 1;
                    break;
                }
            }
        }
        if (moved == height) {
            return new Heights(version, heights.values(), heights.rule());
        }
        short[] values = heights.values().clone();
        values[cell] = (short) moved;
        return new Heights(version, values, heights.rule());
    }

    /** A section of air for a block set where none was: lit by the sky where the dimension has one. */
    private Section empty() {
        return skyLight ? Section.EMPTY_LIT : Section.EMPTY_DARK;
    }

    // ---- relighting (see Relighter) -----------------------------------------------------------------------------

    /** Whether every column within {@code radius} blocks of (x, z) is loaded (World.isAreaLoaded). */
    boolean isAreaLoaded(int x, int z, int radius) {
        for (int cz = (z - radius) >> 4; cz <= (z + radius) >> 4; cz++) {
            for (int cx = (x - radius) >> 4; cx <= (x + radius) >> 4; cx++) {
                if (column(cx, cz) == null) {
                    return false;
                }
            }
        }
        return true;
    }

    /**
     * Chunk.getHeightValue: one above the column's top block whose light opacity is not 0, 0 in unloaded or empty
     * columns. Sky light is full from there up. Cached per column until it changes.
     */
    int height(int x, int z, LightRules rules) {
        Column column = column(x >> 4, z >> 4);
        if (column == null) {
            return 0;
        }
        Heights cached = column.heights;
        int version = column.blocksVersion.get();
        short[] heights;
        if (cached != null && cached.version() == version && cached.rule() == rules) {
            heights = cached.values();
        } else {
            heights = new short[256];
            for (int cell = 0; cell < 256; cell++) {
                int height = 0;
                for (int y = 255; y >= 0 && height == 0; y--) {
                    Section section = column.sections[y >> 4];
                    if (section == null) {
                        y &= ~15;
                        continue;
                    }
                    if (rules.opacity(section.states[(y & 15) << 8 | cell] >> 4) != 0) {
                        height = y + 1;
                    }
                }
                heights[cell] = (short) height;
            }
            column.heights = new Heights(version, heights, rules);
        }
        return heights[(z & 15) << 4 | x & 15];
    }

    /** The section light is written into, created as air where none is; null in unloaded columns. */
    Section sectionForLight(int chunkX, int sectionY, int chunkZ) {
        Column column = column(chunkX, chunkZ);
        if (column == null) {
            return null;
        }
        Section section = column.sections[sectionY];
        return section != null ? section : empty();
    }

    /**
     * Publishes relit light for a section, keeping its current states. {@code box} is the local box of changed
     * cells (min x, y, z, max x, y, z, four bits each): only sections whose two-block halo reaches it re-mesh.
     */
    void publishLight(int chunkX, int sectionY, int chunkZ, Section lit, int box) {
        Column column = column(chunkX, chunkZ);
        if (column == null) {
            return;
        }
        synchronized (column) {
            Section current = column.sections[sectionY];
            column.sections[sectionY] = new Section(current != null ? current.states : lit.states, lit.blockLight,
                    lit.skyLight);
        }
        int x = chunkX * 16;
        int y = sectionY * 16;
        int z = chunkZ * 16;
        markRange(x + (box & 15) - 2, y + (box >> 4 & 15) - 2, z + (box >> 8 & 15) - 2,
                x + (box >> 12 & 15) + 2, y + (box >> 16 & 15) + 2, z + (box >> 20 & 15) + 2);
    }

    /** Every section holding a cell of the box (block coordinates, inclusive), for re-meshing. */
    private void markRange(int minX, int minY, int minZ, int maxX, int maxY, int maxZ) {
        int lowY = Math.max(0, minY >> 4);
        int highY = Math.min(SECTIONS - 1, maxY >> 4);
        for (int cz = minZ >> 4; cz <= maxZ >> 4; cz++) {
            for (int cy = lowY; cy <= highY; cy++) {
                for (int cx = minX >> 4; cx <= maxX >> 4; cx++) {
                    changed.add(sectionKey(cx, cy, cz));
                }
            }
        }
    }

    public void clear() {
        columns.clear();
        changed.clear();
        blockChanged.clear();
    }

    /** Sections whose meshes depend on a cell: its own, and neighbors whose halo (two blocks) reaches it. */
    private void changedAt(int x, int y, int z) {
        int sectionX = x >> 4;
        int sectionY = y >> 4;
        int sectionZ = z >> 4;
        blockChanged.add(sectionKey(sectionX, sectionY, sectionZ));
        int lowX = (x - 2) >> 4;
        int highX = (x + 2) >> 4;
        int lowY = Math.max(0, (y - 2) >> 4);
        int highY = Math.min(SECTIONS - 1, (y + 2) >> 4);
        int lowZ = (z - 2) >> 4;
        int highZ = (z + 2) >> 4;
        for (int cz = lowZ; cz <= highZ; cz++) {
            for (int cy = lowY; cy <= highY; cy++) {
                for (int cx = lowX; cx <= highX; cx++) {
                    changed.add(sectionKey(cx, cy, cz));
                }
            }
        }
    }

    /** A section and every section around it (column loads change their neighbors' halos). */
    private void markAround(int chunkX, int sectionY, int chunkZ) {
        for (int dz = -1; dz <= 1; dz++) {
            for (int dy = -1; dy <= 1; dy++) {
                int y = sectionY + dy;
                if (y < 0 || y >= SECTIONS) {
                    continue;
                }
                for (int dx = -1; dx <= 1; dx++) {
                    changed.add(sectionKey(chunkX + dx, y, chunkZ + dz));
                }
            }
        }
    }

    /** Hands every section whose own block states changed since the last call to {@code consumer}, once each. */
    public void drainBlockChanges(LongConsumer consumer) {
        for (Long key : blockChanged) {
            if (blockChanged.remove(key)) {
                consumer.accept(key);
            }
        }
    }

    /** Hands every section changed since the last call to {@code consumer}, once each. */
    public void drainChanged(LongConsumer consumer) {
        for (Long key : changed) {
            // Removed before it is handed out: a change made meanwhile marks it again for the next drain.
            if (changed.remove(key)) {
                consumer.accept(key);
            }
        }
    }
}
