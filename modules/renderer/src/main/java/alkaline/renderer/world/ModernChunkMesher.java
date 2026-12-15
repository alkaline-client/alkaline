package alkaline.renderer.world;

import alkaline.renderer.world.vanilla.BlockModels189;
import alkaline.version.BlockTable;
import alkaline.version.StateTable;
import java.util.Arrays;
import java.util.Objects;

/**
 * Meshes a 16x16x16 section of Minecraft 26.3+ global block states (read with a two-block halo from a
 * {@link BlockSource}) into {@link ChunkMesh} quads for Alkaline's Vulkan {@code WorldRenderer} (decision 0029,
 * phase 4).
 *
 * <p>Uses {@link StateTable} flags, fluid columns and random offsets together with {@link ModernBlockPalette}'s
 * compiled variants, multipart models and per-texture transparency passes ({@code OPAQUE}, {@code CUTOUT},
 * {@code TRANSLUCENT}). Handles both plain blocks, multipart models, waterlogged blocks and fluids (water/lava),
 * builds the section's 6x6 face-connectivity occlusion graph, and orders static translucent sections.
 *
 * <p>Not thread-safe: use one instance per worker thread.
 */
public final class ModernChunkMesher {
    public static final int SIZE = 16;
    private static final int PADDED = BlockSource.PADDED;
    private static final int HALO = BlockSource.HALO;
    private static final int SX = 1;
    private static final int SY = PADDED;
    private static final int SZ = PADDED * PADDED;
    private static final int[] STRIDE = {SX, SY, SZ};
    private static final int[] U_AXIS = {2, 0, 0};
    private static final int[] V_AXIS = {1, 2, 1};
    private static final int[] CORNER_U = {0, 1, 1, 0};
    private static final int[] CORNER_V = {0, 0, 1, 1};
    private static final int[] NATURAL = {0, 1, 2, 3};
    private static final int[] REVERSED = {0, 3, 2, 1};
    private static final int[] ROTATE = {1, 0, 1, 0, 0, 1};
    private static final long PRESENT = 1L << 63;
    private static final long MERGEABLE = 1L << 62;
    private static final int TEXTURE_OFFSET_TILES = 8;
    // Neighbor offset per face code (0 WEST, 1 EAST, 2 DOWN, 3 UP, 4 NORTH, 5 SOUTH)
    private static final int[] FACE_OFFSET = {-SX, SX, -SY, SY, -SZ, SZ};
    // Tangent axes per face code for smooth AO corner sampling (uOffset, vOffset)
    private static final int[] FACE_U = {SZ, SZ, SX, SX, SX, SX};
    private static final int[] FACE_V = {SY, SY, SZ, SZ, SY, SY};
    private static final int[] SHADE = {153, 153, 127, 255, 204, 204};
    private static final MaterialPass[] PASSES = MaterialPass.values();
    private static final float[] AO_MULT = {1.0F, 0.8F, 0.6F, 0.4F};
    private static final int[][] UNCOLORED_SHADE = new int[256][4];

    static {
        for (int shade = 0; shade < 256; shade++) {
            for (int occ = 0; occ < 4; occ++) {
                UNCOLORED_SHADE[shade][occ] = bakeColor(shade, AO_MULT[occ], ModernBlockPalette.NO_TINT);
            }
        }
    }

    private int occludingCells;

    private final int[][] buckets = new int[ChunkMesh.RANGES][];
    private final int[] bucketWords = new int[ChunkMesh.RANGES];
    private short[] cells = new short[256];
    private byte[] translucentDirection = new byte[256];
    private int cellCount;
    private final long[] visited = new long[SIZE * SIZE * SIZE / 64];
    private final int[] queue = new int[SIZE * SIZE * SIZE];
    /** Packed light per padded cell: sky*16 (0..240) in bits 8..15, block*16 (0..240) in bits 0..7. */
    private final int[] packedLight = new int[BlockSource.VOLUME];
    private final int[] translucentStarts = new int[2 * SIZE + 1];
    /** Resolved plain-cube model per section cell, or -1 for non-cube / empty cells. */
    private final int[] cellCubeModel = new int[SIZE * SIZE * SIZE];
    private final int[] cubePlaneMask = new int[3];
    private final long[] mask = new long[SIZE * SIZE];
    private final int[] cornerColor = new int[SIZE * SIZE * 4];
    private final int[] cornerLight = new int[SIZE * SIZE * 4];
    private final int[] pos = new int[3];

    private ModernBlockPalette palette;
    private BlockTable blocks;
    private StateTable states;
    private int stateCount;
    private char[] ids;
    private byte[] light;
    private byte[] biomes;
    private boolean smooth;
    private LeafCulling leaves = LeafCulling.OFF;
    private int originX;
    private int originY;
    private int originZ;

    public ModernChunkMesher() {
        for (int range = 0; range < buckets.length; range++) {
            buckets[range] = new int[512];
        }
    }

    /** Meshes one 26.3+ section into a GPU-ready {@link ChunkMesh}. */
    public ChunkMesh mesh(int sectionX, int sectionY, int sectionZ, char[] ids, byte[] light, byte[] biomes,
                          ModernBlockPalette palette, boolean smooth, LeafCulling leaves) {
        this.palette = Objects.requireNonNull(palette, "palette");
        this.blocks = palette.blocks();
        this.states = palette.states();
        this.stateCount = blocks.stateCount();
        if (ids.length != BlockSource.VOLUME || light.length != BlockSource.VOLUME) {
            throw new IllegalArgumentException("Section ids and light must be 20^3 including the halo.");
        }
        this.ids = ids;
        this.light = light;
        this.biomes = biomes;
        this.smooth = smooth;
        this.leaves = leaves == null ? LeafCulling.OFF : leaves;
        this.originX = sectionX * SIZE;
        this.originY = sectionY * SIZE;
        this.originZ = sectionZ * SIZE;

        if (interiorEmpty(ids)) {
            this.palette = null;
            return ChunkMesher.empty(sectionX, sectionY, sectionZ);
        }

        Arrays.fill(bucketWords, 0);
        cellCount = 0;
        try {
            prepareLight();
            meshBlocksAndFluids();
            orderTranslucent();
            int total = 0;
            for (int w : bucketWords) {
                total += w;
            }
            int[] words = new int[total];
            int[] start = new int[ChunkMesh.RANGES];
            int[] count = new int[ChunkMesh.RANGES];
            int cursor = 0;
            for (int r = 0; r < ChunkMesh.RANGES; r++) {
                System.arraycopy(buckets[r], 0, words, cursor, bucketWords[r]);
                start[r] = cursor / ChunkMesh.INTS_PER_QUAD;
                count[r] = bucketWords[r] / ChunkMesh.INTS_PER_QUAD;
                cursor += bucketWords[r];
            }
            boolean sorted = staticTranslucent();
            return new ChunkMesh(sectionX, sectionY, sectionZ, words, start, count,
                    sorted ? new short[0] : Arrays.copyOf(cells, cellCount), visibility());
        } finally {
            this.palette = null;
            this.blocks = null;
            this.states = null;
            this.ids = null;
            this.light = null;
            this.biomes = null;
        }
    }

    private boolean interiorEmpty(char[] ids) {
        for (int z = 0; z < SIZE; z++) {
            for (int y = 0; y < SIZE; y++) {
                int row = BlockSource.index(0, y, z);
                for (int x = 0; x < SIZE; x++) {
                    int s = ids[row + x];
                    if (s != 0 && !states.has(s, StateTable.StateFlag.AIR)) {
                        return false;
                    }
                }
            }
        }
        return true;
    }

    private void prepareLight() {
        for (int i = 0; i < BlockSource.VOLUME; i++) {
            int s = ids[i];
            int raw = light[i] & 0xFF;
            if (s == 0) {
                packedLight[i] = ((raw >>> 4) << 12) | ((raw & 15) << 4);
                continue;
            }
            int emit = s < stateCount ? states.light(s) : 0;
            int sky = (raw >>> 4) & 15;
            int blk = Math.max(raw & 15, emit);
            packedLight[i] = (sky << 12) | (blk << 4);
        }
    }

    private void meshBlocksAndFluids() {
        int stateCount = this.stateCount;
        cubePlaneMask[0] = 0;
        cubePlaneMask[1] = 0;
        cubePlaneMask[2] = 0;
        occludingCells = 0;
        Arrays.fill(visited, 0L);
        for (int z = 0; z < SIZE; z++) {
            for (int y = 0; y < SIZE; y++) {
                int row = BlockSource.index(0, y, z);
                for (int x = 0; x < SIZE; x++) {
                    int index = row + x;
                    int cell = x | (y << 4) | (z << 8);
                    int state = ids[index];
                    if (state == 0 || state >= stateCount || states.has(state, StateTable.StateFlag.AIR)) {
                        cellCubeModel[cell] = -1;
                        continue;
                    }
                    if (palette.stateOpaqueCube[state]) {
                        occludingCells++;
                        visited[cell >> 6] |= 1L << cell;
                    }
                    if (palette.stateAllCube[state]) {
                        int model = palette.stateCubeModel[state];
                        if (model < 0) {
                            int part = palette.statePartStart[state];
                            int first = palette.partFirstChoice[part];
                            int count = palette.partChoiceCount[part];
                            int choice = count <= 1 ? first
                                    : first + pickWeighted(first, count, blockSeed(originX + x, originY + y, originZ + z));
                            model = palette.choiceModel[choice];
                        }
                        cellCubeModel[cell] = model;
                        cubePlaneMask[0] |= 1 << x;
                        cubePlaneMask[1] |= 1 << y;
                        cubePlaneMask[2] |= 1 << z;
                    } else {
                        cellCubeModel[cell] = -1;
                        int partStart = palette.statePartStart[state];
                        if (partStart >= 0) {
                            meshBlockModels(state, index, cell, x, y, z, partStart, palette.statePartCount[state]);
                        }
                    }
                    byte fluid = palette.stateFluidKind[state];
                    if (fluid != 0) {
                        meshFluid(state, fluid, index, cell, x, y, z);
                    }
                }
            }
        }
        for (int face = 0; face < 6; face++) {
            meshCubeFace(face);
        }
    }

    /** Greedy-meshes all plain full-cube faces along {@code face} where layer, orientation, color and light match. */
    private void meshCubeFace(int face) {
        int axis = face >> 1;
        int planes = cubePlaneMask[axis];
        if (planes == 0) {
            return;
        }
        int uAxis = U_AXIS[axis];
        int vAxis = V_AXIS[axis];
        int uStride = STRIDE[uAxis];
        int vStride = STRIDE[vAxis];
        int axisStride = STRIDE[axis];
        int axisShift = axis << 2;
        int cellUStride = 1 << (uAxis << 2);
        int cellVStride = 1 << (vAxis << 2);
        int haloOrigin = HALO * (SX + SY + SZ);
        int normal = FACE_OFFSET[face];
        int vPlanes = cubePlaneMask[vAxis];

        for (int plane = 0; plane < SIZE; plane++) {
            if ((planes & (1 << plane)) == 0) {
                continue;
            }
            int activeRows = 0;
            int planeBase = haloOrigin + plane * axisStride;
            int cellPlane = plane << axisShift;
            for (int v = 0; v < SIZE; v++) {
                if ((vPlanes & (1 << v)) == 0) {
                    continue;
                }
                boolean rowAny = false;
                int row = planeBase + v * vStride;
                int cellRow = cellPlane + v * cellVStride;
                int maskRow = v * SIZE;
                for (int u = 0; u < SIZE; u++) {
                    int mc = maskRow + u;
                    int cell = cellRow + u * cellUStride;
                    int model = cellCubeModel[cell];
                    if (model < 0) {
                        mask[mc] = 0L;
                        continue;
                    }
                    int index = row + u * uStride;
                    int state = ids[index];
                    int sampleIdx = index + normal;
                    if (shouldCull(state, palette.stateLeaf[state], sampleIdx)) {
                        mask[mc] = 0L;
                        continue;
                    }
                    int mFace = model * 6 + face;
                    int q = palette.modelQuadStart[model] + palette.modelCubeFaces[mFace];
                    int layer = palette.quadLayer[q];
                    int passOrd = palette.texturePass[layer] & 3;
                    int orient = palette.modelCubeOrient[mFace] & 7;
                    boolean emissive = states.has(state, StateTable.StateFlag.EMISSIVE);
                    int shade = emissive ? 255 : (palette.quadShade[q] & 0xFF);
                    int quadTint = ModernBlockPalette.NO_TINT;
                    if (palette.quadTinted[q]) {
                        int bx = axis == 0 ? plane : u;
                        int bz = axis == 0 ? u : (axis == 1 ? v : plane);
                        int biomeId = biomes != null ? (biomes[BlockSource.biomeIndex(bx, bz)] & 0xFF) : -1;
                        quadTint = palette.tint(state, biomeId);
                    }
                    boolean ao = smooth && palette.modelAo[model] && !emissive;

                    int firstCol;
                    int firstLit;
                    boolean uniform = true;
                    if (!ao) {
                        firstLit = emissive ? ((15 << 12) | (15 << 4)) : packedLight[sampleIdx];
                        firstCol = quadTint == ModernBlockPalette.NO_TINT
                                ? UNCOLORED_SHADE[shade][0]
                                : bakeColor(shade, 1.0F, quadTint);
                        if (passOrd == MaterialPass.TRANSLUCENT.ordinal()) {
                            int cBase = mc * 4;
                            for (int c = 0; c < 4; c++) {
                                cornerColor[cBase + c] = firstCol;
                                cornerLight[cBase + c] = firstLit;
                            }
                        }
                    } else {
                        int cBase = mc * 4;
                        firstCol = 0;
                        firstLit = 0;
                        for (int c = 0; c < 4; c++) {
                            int du = CORNER_U[c] == 1 ? uStride : -uStride;
                            int dv = CORNER_V[c] == 1 ? vStride : -vStride;
                            int[] aoLit = cornerAoSteps(sampleIdx, du, dv);
                            int lit = aoLit[0];
                            int occCount = aoLit[1];
                            int col = quadTint == ModernBlockPalette.NO_TINT
                                    ? UNCOLORED_SHADE[shade][occCount]
                                    : bakeColor(shade, AO_MULT[occCount], quadTint);
                            cornerColor[cBase + c] = col;
                            cornerLight[cBase + c] = lit;
                            if (c == 0) {
                                firstCol = col;
                                firstLit = lit;
                            } else if (col != firstCol || lit != firstLit) {
                                uniform = false;
                            }
                        }
                    }
                    boolean mergeable = uniform && passOrd != MaterialPass.TRANSLUCENT.ordinal() && layer < 8192;
                    long key = PRESENT
                            | (mergeable ? MERGEABLE : 0L)
                            | ((long) passOrd << 60)
                            | ((long) orient << 57)
                            | ((long) (layer & 0x1FFF) << 44)
                            | ((long) (firstCol & 0xFFFFFF) << 20)
                            | ((long) (firstLit & 0xFFFF) << 4);
                    mask[mc] = key;
                    rowAny = true;
                }
                if (rowAny) {
                    activeRows |= 1 << v;
                }
            }
            if (activeRows != 0) {
                mergeCubePlane(face, axis, uAxis, vAxis, plane, activeRows);
            }
        }
    }

    private void mergeCubePlane(int face, int axis, int uAxis, int vAxis, int plane, int activeRows) {
        for (int rows = activeRows; rows != 0; ) {
            int v = Integer.numberOfTrailingZeros(rows);
            rows &= rows - 1;
            int rowBase = v * SIZE;
            for (int u = 0; u < SIZE; ) {
                long key = mask[rowBase + u];
                if (key == 0L) {
                    u++;
                    continue;
                }
                int width = 1;
                int height = 1;
                if ((key & MERGEABLE) != 0L) {
                    while (u + width < SIZE && mask[rowBase + u + width] == key) {
                        width++;
                    }
                    grow:
                    while (v + height < SIZE && (activeRows & (1 << (v + height))) != 0) {
                        int nextRow = (v + height) * SIZE + u;
                        for (int across = 0; across < width; across++) {
                            if (mask[nextRow + across] != key) {
                                break grow;
                            }
                        }
                        height++;
                    }
                }
                if (width == 1 && height == 1) {
                    mask[rowBase + u] = 0L;
                } else {
                    for (int dv = 0; dv < height; dv++) {
                        Arrays.fill(mask, (v + dv) * SIZE + u, (v + dv) * SIZE + u + width, 0L);
                    }
                }
                emitCubeQuad(face, axis, uAxis, vAxis, plane, u, v, width, height, key);
                u += width;
            }
        }
    }

    private void emitCubeQuad(int face, int axis, int uAxis, int vAxis, int plane, int u, int v, int width,
                              int height, long key) {
        int passOrd = (int) ((key >>> 60) & 3L);
        int orient = (int) ((key >>> 57) & 7L);
        int layer = (int) ((key >>> 44) & 0x1FFFL);
        int uniformCol = (int) ((key >>> 20) & 0xFFFFFFL);
        int uniformLit = (int) ((key >>> 4) & 0xFFFFL);
        boolean merged = (key & MERGEABLE) != 0L;
        MaterialPass pass = PASSES[passOrd];
        int range = ChunkMesh.range(pass, face);
        int[] bucket = ensureBucket(range);
        int cursor = bucketWords[range];

        boolean positive = (face & 1) == 1;
        int facePlane = positive ? plane + 1 : plane;
        boolean reversed = axis == 2 ? !positive : positive;
        int[] order = reversed ? REVERSED : NATURAL;
        int cBase = (v * SIZE + u) * 4;

        for (int index = 0; index < 4; index++) {
            int corner = order[(index + ROTATE[face]) & 3];
            pos[axis] = facePlane;
            pos[uAxis] = u + CORNER_U[corner] * width;
            pos[vAxis] = v + CORNER_V[corner] * height;
            int nu = ChunkMesher.naturalU(face, pos[0], pos[1], pos[2], SIZE);
            int nv = ChunkMesher.naturalV(face, pos[0], pos[1], pos[2], SIZE);
            int tu = ChunkMesher.orient(orient, nu, nv, SIZE, true);
            int tv = ChunkMesher.orient(orient, nu, nv, SIZE, false);
            int col = merged ? uniformCol : cornerColor[cBase + corner];
            int lit = merged ? uniformLit : cornerLight[cBase + corner];
            cursor = writeVertex(bucket, cursor,
                    pos[0] * ChunkMesh.POSITION_SCALE,
                    pos[1] * ChunkMesh.POSITION_SCALE,
                    pos[2] * ChunkMesh.POSITION_SCALE,
                    face,
                    tu * ChunkMesh.UV_SCALE,
                    tv * ChunkMesh.UV_SCALE,
                    layer, col, lit);
        }
        bucketWords[range] = cursor;
        if (range == ChunkMesh.TRANSLUCENT_RANGE) {
            pos[axis] = plane;
            pos[uAxis] = u;
            pos[vAxis] = v;
            addCell(pos[0] | (pos[1] << 4) | (pos[2] << 8), face);
        }
    }

    /** Smooth corner AO & light given precomputed tangent offsets {@code du} and {@code dv}. */
    private int[] cornerAoSteps(int sampleIdx, int du, int dv) {
        int s1 = sampleIdx + du;
        int s2 = sampleIdx + dv;
        boolean occ1 = isOccluding(ids[s1]);
        boolean occ2 = isOccluding(ids[s2]);
        int cIdx = (occ1 && occ2) ? s1 : sampleIdx + du + dv;
        boolean occC = isOccluding(ids[cIdx]);

        int occCount = (occ1 ? 1 : 0) + (occ2 ? 1 : 0) + (occC ? 1 : 0);
        int l0 = packedLight[sampleIdx];
        int l1 = occ1 ? l0 : packedLight[s1];
        int l2 = occ2 ? l0 : packedLight[s2];
        int l3 = (occ1 && occ2) ? l0 : (occC ? l0 : packedLight[cIdx]);
        int blk = ((l0 & 255) + (l1 & 255) + (l2 & 255) + (l3 & 255)) >> 2;
        int sky = (((l0 >>> 8) & 255) + ((l1 >>> 8) & 255) + ((l2 >>> 8) & 255) + ((l3 >>> 8) & 255)) >> 2;
        aoScratch[0] = (sky << 8) | blk;
        aoScratch[1] = occCount;
        return aoScratch;
    }

    private void meshBlockModels(int state, int index, int cell, int x, int y, int z, int partStart, int partCount) {
        int blockId = blocks.blockOfState(state);
        float ox = x;
        float oy = y;
        float oz = z;
        int offType = states.offsetType(blockId);
        if (offType != StateTable.OFFSET_NONE) {
            long seed = blockSeed(originX + x, 0, originZ + z);
            float maxH = states.maxHorizontalOffset(blockId);
            ox += (float) Math.clamp(((seed & 15L) / 15.0 - 0.5) * 0.5, -maxH, maxH);
            oz += (float) Math.clamp((((seed >> 8) & 15L) / 15.0 - 0.5) * 0.5, -maxH, maxH);
            if (offType == StateTable.OFFSET_XYZ) {
                oy += (float) ((((seed >> 4) & 15L) / 15.0 - 1.0) * states.maxVerticalOffset(blockId));
            }
        }
        int biomeId = biomes != null ? (biomes[BlockSource.biomeIndex(x, z)] & 0xFF) : -1;
        int tint = palette.tint(state, biomeId);
        boolean leaf = palette.stateLeaf[state];
        boolean emissive = states.has(state, StateTable.StateFlag.EMISSIVE);
        long posSeed = blockSeed(originX + x, originY + y, originZ + z);

        for (int p = 0; p < partCount; p++) {
            int part = partStart + p;
            int first = palette.partFirstChoice[part];
            int count = palette.partChoiceCount[part];
            int choice = count <= 1 ? first : first + pickWeighted(first, count, posSeed + p * 31L);
            int model = palette.choiceModel[choice];
            boolean ao = smooth && palette.modelAo[model] && !emissive;
            int qStart = palette.modelQuadStart[model];
            int qCount = palette.modelQuadCount[model];

            for (int q = qStart; q < qStart + qCount; q++) {
                int cull = palette.quadCullFace[q];
                if (cull >= 0 && shouldCull(state, leaf, index + FACE_OFFSET[cull])) {
                    continue;
                }
                int face = palette.quadFace[q];
                int layer = palette.quadLayer[q];
                int passOrd = palette.texturePass[layer];
                MaterialPass pass = PASSES[passOrd];
                int slot = cull >= 0 ? cull : ChunkMesh.ANY_DIRECTION;
                int range = ChunkMesh.range(pass, slot);
                int quadTint = palette.quadTinted[q] ? tint : ModernBlockPalette.NO_TINT;
                int shade = emissive ? 255 : (palette.quadShade[q] & 0xFF);
                int sampleIdx = cull >= 0 ? index + FACE_OFFSET[cull] : index;

                int[] bucket = ensureBucket(range);
                int cursor = bucketWords[range];
                int pBase = q * 12;
                int uBase = q * 8;

                for (int v = 0; v < 4; v++) {
                    float vx = ox + palette.quadPositions[pBase + v * 3];
                    float vy = oy + palette.quadPositions[pBase + v * 3 + 1];
                    float vz = oz + palette.quadPositions[pBase + v * 3 + 2];
                    float u = palette.quadUvs[uBase + v * 2];
                    float vv = palette.quadUvs[uBase + v * 2 + 1];

                    int lit;
                    int occCount;
                    if (emissive) {
                        lit = (15 << 12) | (15 << 4);
                        occCount = 0;
                    } else if (ao && cull >= 0) {
                        int[] aoLit = cornerAo(sampleIdx, face,
                                palette.quadPositions[pBase + v * 3],
                                palette.quadPositions[pBase + v * 3 + 1],
                                palette.quadPositions[pBase + v * 3 + 2]);
                        lit = aoLit[0];
                        occCount = aoLit[1];
                    } else {
                        lit = packedLight[sampleIdx];
                        occCount = 0;
                    }
                    int color = quadTint == ModernBlockPalette.NO_TINT
                            ? UNCOLORED_SHADE[shade][occCount]
                            : bakeColor(shade, AO_MULT[occCount], quadTint);
                    cursor = writeVertex(bucket, cursor,
                            Math.round(vx * ChunkMesh.POSITION_SCALE),
                            Math.round(vy * ChunkMesh.POSITION_SCALE),
                            Math.round(vz * ChunkMesh.POSITION_SCALE),
                            cull >= 0 ? cull : ChunkMesh.ANY_DIRECTION,
                            Math.round((u + TEXTURE_OFFSET_TILES) * ChunkMesh.UV_SCALE),
                            Math.round((vv + TEXTURE_OFFSET_TILES) * ChunkMesh.UV_SCALE),
                            layer, color, lit);
                }
                bucketWords[range] = cursor;
                if (range == ChunkMesh.TRANSLUCENT_RANGE) {
                    addCell(cell, cull >= 0 ? cull : 7);
                }
            }
        }
    }

    private final int[] aoScratch = new int[2];

    /** Smooth corner AO & light for an axis-aligned culled face, matching vanilla's 4-sample averaging. */
    private int[] cornerAo(int sampleIdx, int face, float lx, float ly, float lz) {
        int uAxis = FACE_U[face];
        int vAxis = FACE_V[face];
        int du = switch (face) {
            case BlockModels189.WEST, BlockModels189.EAST -> lz >= 0.5F ? uAxis : -uAxis;
            default -> lx >= 0.5F ? uAxis : -uAxis;
        };
        int dv = switch (face) {
            case BlockModels189.DOWN, BlockModels189.UP -> lz >= 0.5F ? vAxis : -vAxis;
            default -> ly >= 0.5F ? vAxis : -vAxis;
        };
        int s1 = sampleIdx + du;
        int s2 = sampleIdx + dv;
        boolean occ1 = isOccluding(ids[s1]);
        boolean occ2 = isOccluding(ids[s2]);
        int cIdx = (occ1 && occ2) ? s1 : sampleIdx + du + dv;
        boolean occC = isOccluding(ids[cIdx]);

        int occCount = (occ1 ? 1 : 0) + (occ2 ? 1 : 0) + (occC ? 1 : 0);
        int l0 = packedLight[sampleIdx];
        int l1 = occ1 ? l0 : packedLight[s1];
        int l2 = occ2 ? l0 : packedLight[s2];
        int l3 = (occ1 && occ2) ? l0 : (occC ? l0 : packedLight[cIdx]);
        int blk = ((l0 & 255) + (l1 & 255) + (l2 & 255) + (l3 & 255)) >> 2;
        int sky = (((l0 >>> 8) & 255) + ((l1 >>> 8) & 255) + ((l2 >>> 8) & 255) + ((l3 >>> 8) & 255)) >> 2;
        aoScratch[0] = (sky << 8) | blk;
        aoScratch[1] = occCount;
        return aoScratch;
    }

    private boolean shouldCull(int state, boolean leaf, int neighborIdx) {
        int neighbor = ids[neighborIdx];
        if (neighbor == 0 || neighbor >= blocks.stateCount()) {
            return false;
        }
        if (palette.stateOpaqueCube[neighbor]) {
            return true;
        }
        if (leaf && leaves != LeafCulling.OFF && palette.stateLeaf[neighbor]) {
            return true;
        }
        // Identical translucent blocks (glass, stained glass, ice) hide shared internal faces
        int sModel = palette.stateCubeModel[state];
        int nModel = palette.stateCubeModel[neighbor];
        if (sModel >= 0 && nModel >= 0 && blocks.blockOfState(state) == blocks.blockOfState(neighbor)) {
            int layer = palette.quadLayer[palette.modelQuadStart[sModel]];
            if (palette.texturePass[layer] == MaterialPass.TRANSLUCENT.ordinal()) {
                return true;
            }
        }
        return false;
    }

    /** Meshes water / lava (including waterlogged blocks) using {@link StateTable#fluidAmount(int)}. */
    private void meshFluid(int state, byte fluid, int index, int cell, int x, int y, int z) {
        boolean water = fluid == 1;
        int still = water ? palette.waterStill : palette.lavaStill;
        int flow = water ? palette.waterFlow : palette.lavaFlow;
        int biomeId = biomes != null ? (biomes[BlockSource.biomeIndex(x, z)] & 0xFF) : -1;
        int tint = water ? palette.waterTint(biomeId) : ModernBlockPalette.NO_TINT;
        int range = water ? ChunkMesh.TRANSLUCENT_RANGE : ChunkMesh.range(MaterialPass.OPAQUE, ChunkMesh.ANY_DIRECTION);

        boolean sameAbove = sameFluid(ids[index + SY], fluid);
        float topY = sameAbove ? 1.0F : Math.min(1.0F, states.fluidAmount(state) / 9.0F);
        int lit = water ? packedLight[index] : ((15 << 12) | (15 << 4));

        // Top face
        if (!sameAbove) {
            int color = bakeColor(255, 1.0F, tint);
            emitFluidQuad(range, cell, BlockModels189.UP, still, color, lit,
                    x, y + topY, z, 0, 0,
                    x, y + topY, z + 1, 0, 1,
                    x + 1, y + topY, z + 1, 1, 1,
                    x + 1, y + topY, z, 1, 0);
            if (water) {
                emitFluidQuad(range, cell, BlockModels189.DOWN, still, color, lit,
                        x, y + topY, z, 0, 0,
                        x + 1, y + topY, z, 1, 0,
                        x + 1, y + topY, z + 1, 1, 1,
                        x, y + topY, z + 1, 0, 1);
            }
        }
        // Bottom face
        if (!sameFluid(ids[index - SY], fluid) && !isOccluding(ids[index - SY])) {
            int color = bakeColor(127, 1.0F, tint);
            emitFluidQuad(range, cell, BlockModels189.DOWN, still, color, lit,
                    x, y, z + 1, 0, 1,
                    x, y, z, 0, 0,
                    x + 1, y, z, 1, 0,
                    x + 1, y, z + 1, 1, 1);
        }
        // Four horizontal sides
        float vTop = (1.0F - topY) * 0.5F;
        for (int side = 0; side < 4; side++) {
            int face = switch (side) {
                case 0 -> BlockModels189.NORTH;
                case 1 -> BlockModels189.SOUTH;
                case 2 -> BlockModels189.WEST;
                default -> BlockModels189.EAST;
            };
            int nIdx = index + FACE_OFFSET[face];
            int neighbor = ids[nIdx];
            if (sameFluid(neighbor, fluid) || isOccluding(neighbor)) {
                continue;
            }
            int color = bakeColor(SHADE[face], 1.0F, tint);
            float x0, z0, x1, z1;
            switch (face) {
                case BlockModels189.NORTH -> { x0 = x; z0 = z; x1 = x + 1; z1 = z; }
                case BlockModels189.SOUTH -> { x0 = x + 1; z0 = z + 1; x1 = x; z1 = z + 1; }
                case BlockModels189.WEST -> { x0 = x; z0 = z + 1; x1 = x; z1 = z; }
                default -> { x0 = x + 1; z0 = z; x1 = x + 1; z1 = z + 1; }
            }
            emitFluidQuad(range, cell, face, flow, color, lit,
                    x0, y + topY, z0, 0, vTop,
                    x1, y + topY, z1, 0.5F, vTop,
                    x1, y, z1, 0.5F, 0.5F,
                    x0, y, z0, 0, 0.5F);
        }
    }

    private void emitFluidQuad(int range, int cell, int face, int layer, int color, int lit,
                               float x0, float y0, float z0, float u0, float v0,
                               float x1, float y1, float z1, float u1, float v1,
                               float x2, float y2, float z2, float u2, float v2,
                               float x3, float y3, float z3, float u3, float v3) {
        int[] bucket = ensureBucket(range);
        int c = bucketWords[range];
        c = writeVertex(bucket, c, Math.round(x0 * 512), Math.round(y0 * 512), Math.round(z0 * 512), 6,
                Math.round((u0 + TEXTURE_OFFSET_TILES) * 256), Math.round((v0 + TEXTURE_OFFSET_TILES) * 256), layer, color, lit);
        c = writeVertex(bucket, c, Math.round(x1 * 512), Math.round(y1 * 512), Math.round(z1 * 512), 6,
                Math.round((u1 + TEXTURE_OFFSET_TILES) * 256), Math.round((v1 + TEXTURE_OFFSET_TILES) * 256), layer, color, lit);
        c = writeVertex(bucket, c, Math.round(x2 * 512), Math.round(y2 * 512), Math.round(z2 * 512), 6,
                Math.round((u2 + TEXTURE_OFFSET_TILES) * 256), Math.round((v2 + TEXTURE_OFFSET_TILES) * 256), layer, color, lit);
        c = writeVertex(bucket, c, Math.round(x3 * 512), Math.round(y3 * 512), Math.round(z3 * 512), 6,
                Math.round((u3 + TEXTURE_OFFSET_TILES) * 256), Math.round((v3 + TEXTURE_OFFSET_TILES) * 256), layer, color, lit);
        bucketWords[range] = c;
        if (range == ChunkMesh.TRANSLUCENT_RANGE) {
            addCell(cell, face);
        }
    }

    private boolean sameFluid(int state, byte fluid) {
        return state < palette.stateFluidKind.length && palette.stateFluidKind[state] == fluid;
    }

    private boolean isOccluding(int state) {
        return state < palette.stateOpaqueCube.length && palette.stateOpaqueCube[state];
    }

    private int pickWeighted(int first, int count, long seed) {
        int total = 0;
        for (int i = 0; i < count; i++) {
            total += palette.choiceWeight[first + i];
        }
        int pick = Math.floorMod((int) (seed >> 16), total);
        for (int i = 0; i < count; i++) {
            pick -= palette.choiceWeight[first + i];
            if (pick < 0) {
                return i;
            }
        }
        return count - 1;
    }

    private static int bakeColor(int shade, float occlusion, int tint) {
        int r = Math.clamp(Math.round(((tint >> 16) & 255) * (shade / 255.0F) * occlusion), 0, 255);
        int g = Math.clamp(Math.round(((tint >> 8) & 255) * (shade / 255.0F) * occlusion), 0, 255);
        int b = Math.clamp(Math.round((tint & 255) * (shade / 255.0F) * occlusion), 0, 255);
        return r | (g << 8) | (b << 16);
    }

    private static int writeVertex(int[] bucket, int cursor, int x, int y, int z, int face, int u, int v, int layer,
                                   int color, int lit) {
        int offset = ChunkMesh.POSITION_OFFSET_BLOCKS * ChunkMesh.POSITION_SCALE;
        bucket[cursor] = (x + offset) | (y + offset) << 14 | face << 28;
        bucket[cursor + 1] = (z + offset) | (u & 0x1FFF) << 14 | (layer >> 11) << 27;
        bucket[cursor + 2] = (v & 0x1FFF) | (layer & 0x7FF) << 13 | (lit & 255) << 24;
        bucket[cursor + 3] = color | (lit >> 8 & 255) << 24;
        return cursor + ChunkMesh.INTS_PER_VERTEX;
    }

    private static long blockSeed(int x, int y, int z) {
        long s = (long) (x * 3129871) ^ (long) z * 116129781L ^ (long) y;
        s = s * s * 42317861L + s * 11L;
        return s >> 16;
    }

    // ---- visibility graph ----

    private long visibility() {
        int occluding = occludingCells;
        if (occluding == 0) return ChunkMesh.ALL_CONNECTED;
        if (occluding == SIZE * SIZE * SIZE) return 0;
        long result = 0;
        // Flood only from the six outer faces: interior pockets cannot join any two outer faces.
        for (int z = 0; z < SIZE; z++) {
            for (int y = 0; y < SIZE; y++) {
                boolean borderYZ = z == 0 || z == SIZE - 1 || y == 0 || y == SIZE - 1;
                if (borderYZ) {
                    for (int x = 0; x < SIZE; x++) {
                        result = connectBoundary(x | (y << 4) | (z << 8), result);
                        if (result == ChunkMesh.ALL_CONNECTED) return result;
                    }
                } else {
                    result = connectBoundary((y << 4) | (z << 8), result);
                    if (result == ChunkMesh.ALL_CONNECTED) return result;
                    result = connectBoundary((SIZE - 1) | (y << 4) | (z << 8), result);
                    if (result == ChunkMesh.ALL_CONNECTED) return result;
                }
            }
        }
        return result;
    }

    private long connectBoundary(int start, long result) {
        if (isVisited(start)) {
            return result;
        }
        int faces = flood(start);
        for (int a = 0; a < 6; a++) {
            if ((faces >> a & 1) == 0) continue;
            for (int b = 0; b < 6; b++) {
                if ((faces >> b & 1) != 0) result |= 1L << (a * 6 + b);
            }
        }
        return result;
    }

    private int flood(int start) {
        int head = 0, tail = 0;
        queue[tail++] = start;
        markVisited(start);
        int faces = 0;
        while (head < tail) {
            int cell = queue[head++];
            int x = cell & 15, y = cell >> 4 & 15, z = cell >> 8;
            faces |= x == 0 ? 1 : x == 15 ? 2 : 0;
            faces |= y == 0 ? 4 : y == 15 ? 8 : 0;
            faces |= z == 0 ? 16 : z == 15 ? 32 : 0;
            if (x > 0) tail = visit(cell - 1, tail);
            if (x < 15) tail = visit(cell + 1, tail);
            if (y > 0) tail = visit(cell - 16, tail);
            if (y < 15) tail = visit(cell + 16, tail);
            if (z > 0) tail = visit(cell - 256, tail);
            if (z < 15) tail = visit(cell + 256, tail);
        }
        return faces;
    }

    private int visit(int cell, int tail) {
        if (!isVisited(cell)) {
            markVisited(cell);
            queue[tail++] = cell;
        }
        return tail;
    }

    private boolean isVisited(int cell) { return (visited[cell >> 6] >>> cell & 1L) != 0; }
    private void markVisited(int cell) { visited[cell >> 6] |= 1L << cell; }

    // ---- static translucent ordering ----

    private boolean staticTranslucent() {
        if (cellCount == 0) return true;
        int axis = translucentDirection[0] >> 1;
        if (translucentDirection[0] > 5) return false;
        for (int q = 1; q < cellCount; q++) {
            if (translucentDirection[q] > 5 || translucentDirection[q] >> 1 != axis) return false;
        }
        return true;
    }

    private void orderTranslucent() {
        if (!staticTranslucent() || cellCount < 2) return;
        int axis = translucentDirection[0] >> 1;
        int shift = axis == 0 ? 0 : axis == 1 ? 4 : 8;
        int[] bucket = buckets[ChunkMesh.TRANSLUCENT_RANGE];
        Arrays.fill(translucentStarts, 0);
        for (int q = 0; q < cellCount; q++) {
            translucentStarts[translucentKey(q, shift) + 1]++;
        }
        for (int k = 0; k < 2 * SIZE; k++) {
            translucentStarts[k + 1] += translucentStarts[k];
        }
        int[] sorted = new int[cellCount * ChunkMesh.INTS_PER_QUAD];
        for (int q = 0; q < cellCount; q++) {
            int target = translucentStarts[translucentKey(q, shift)]++;
            System.arraycopy(bucket, q * ChunkMesh.INTS_PER_QUAD, sorted, target * ChunkMesh.INTS_PER_QUAD,
                    ChunkMesh.INTS_PER_QUAD);
        }
        System.arraycopy(sorted, 0, bucket, 0, sorted.length);
    }

    private int translucentKey(int quad, int shift) {
        int plane = cells[quad] >> shift & 15;
        return (translucentDirection[quad] & 1) == 1 ? plane : SIZE + (SIZE - 1 - plane);
    }

    private int[] ensureBucket(int range) {
        int[] bucket = buckets[range];
        if (bucketWords[range] + ChunkMesh.INTS_PER_QUAD > bucket.length) {
            bucket = Arrays.copyOf(bucket, bucket.length * 2);
            buckets[range] = bucket;
        }
        return bucket;
    }

    private void addCell(int cell, int direction) {
        if (cellCount == cells.length) {
            cells = Arrays.copyOf(cells, cells.length * 2);
            translucentDirection = Arrays.copyOf(translucentDirection, translucentDirection.length * 2);
        }
        translucentDirection[cellCount] = (byte) direction;
        cells[cellCount++] = (short) cell;
    }
}
