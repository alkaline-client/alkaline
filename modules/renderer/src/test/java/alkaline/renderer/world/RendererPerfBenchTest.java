package alkaline.renderer.world;

import alkaline.renderer.asset.ZipAssetSource;
import alkaline.renderer.model.EntityModels;
import alkaline.renderer.model.ModelPose;
import alkaline.renderer.model.PoseMath;
import alkaline.version.BlockTable;
import alkaline.version.VersionData;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.lwjgl.system.MemoryUtil;

/**
 * Controlled paired benchmarks for Compose F05 pixel diff/copy and 26.3 ModernChunkMesher throughput.
 * Skipped unless {@code ALKALINE_RUN_BENCH=1} is set.
 */
class RendererPerfBenchTest {
    @Test
    void benchmarkComposeDiffAndModernMesher() throws Exception {
        Assumptions.assumeTrue("1".equals(System.getenv("ALKALINE_RUN_BENCH")),
                "Set ALKALINE_RUN_BENCH=1 to execute renderer microbenchmarks");

        benchmarkComposeF05(1920, 1080, 0, "1080p-unchanged");
        benchmarkComposeF05(1920, 1080, 40, "1080p-40-hud-rows");
        benchmarkComposeF05(3840, 2160, 0, "4K-unchanged");
        benchmarkComposeF05(3840, 2160, 80, "4K-80-hud-rows");
        benchmarkLegacyChunkMesherAndPoseMath();

        Path jar = Files.isRegularFile(Path.of(".version-cache/26.3/client.jar"))
                ? Path.of(".version-cache/26.3/client.jar")
                : Path.of("../../.version-cache/26.3/client.jar");
        if (Files.isRegularFile(jar)) {
            benchmarkModernMesher(jar);
        }
    }

    private static void benchmarkComposeF05(int width, int height, int dirtyRows, String label) {
        int rowBytes = width * 4;
        int bytes = rowBytes * height;
        ByteBuffer pixmap = MemoryUtil.memCalloc(bytes);
        ByteBuffer lastPixels = MemoryUtil.memCalloc(bytes);
        ByteBuffer framePixels = MemoryUtil.memCalloc(bytes);
        boolean[] pending = new boolean[height];
        try {
            long pixAddr = MemoryUtil.memAddress(pixmap);
            long lastAddr = MemoryUtil.memAddress(lastPixels);
            long frameAddr = MemoryUtil.memAddress(framePixels);
            // Seed identical non-zero background
            for (int r = 0; r < height; r++) {
                MemoryUtil.memPutInt(pixAddr + (long) r * rowBytes, 0xFF112233);
                MemoryUtil.memPutInt(lastAddr + (long) r * rowBytes, 0xFF112233);
            }

            int warmup = 12;
            int iters = 30;
            long sink = 0;
            for (int i = 0; i < warmup; i++) {
                mutateRows(pixAddr, rowBytes, dirtyRows, i + 1);
                sink += baselinePublish(pixAddr, lastAddr, frameAddr, width, height, pending);
                mutateRows(pixAddr, rowBytes, dirtyRows, i + 100);
                sink += optimizedPublish(pixAddr, lastAddr, frameAddr, width, height, pending);
            }
            long baseNs = 0;
            long optNs = 0;
            for (int round = 0; round < 4; round++) {
                if ((round & 1) == 0) {
                    long t0 = System.nanoTime();
                    for (int i = 0; i < iters; i++) {
                        mutateRows(pixAddr, rowBytes, dirtyRows, round * 1000 + i + 1);
                        sink += baselinePublish(pixAddr, lastAddr, frameAddr, width, height, pending);
                    }
                    baseNs += System.nanoTime() - t0;
                    long t1 = System.nanoTime();
                    for (int i = 0; i < iters; i++) {
                        mutateRows(pixAddr, rowBytes, dirtyRows, round * 1000 + i + 5000);
                        sink += optimizedPublish(pixAddr, lastAddr, frameAddr, width, height, pending);
                    }
                    optNs += System.nanoTime() - t1;
                } else {
                    long t1 = System.nanoTime();
                    for (int i = 0; i < iters; i++) {
                        mutateRows(pixAddr, rowBytes, dirtyRows, round * 1000 + i + 5000);
                        sink += optimizedPublish(pixAddr, lastAddr, frameAddr, width, height, pending);
                    }
                    optNs += System.nanoTime() - t1;
                    long t0 = System.nanoTime();
                    for (int i = 0; i < iters; i++) {
                        mutateRows(pixAddr, rowBytes, dirtyRows, round * 1000 + i + 1);
                        sink += baselinePublish(pixAddr, lastAddr, frameAddr, width, height, pending);
                    }
                    baseNs += System.nanoTime() - t0;
                }
            }
            double total = 4.0 * iters;
            System.out.printf("BENCH Compose F05 [%s]: baseline=%.3f ms/frame, optimized=%.3f ms/frame, speedup=%.2fx (sink=%d)%n",
                    label, baseNs / 1e6 / total, optNs / 1e6 / total, (double) baseNs / optNs, sink);
        } finally {
            MemoryUtil.memFree(pixmap);
            MemoryUtil.memFree(lastPixels);
            MemoryUtil.memFree(framePixels);
        }
    }

    private static void mutateRows(long pixAddr, int rowBytes, int dirtyRows, int stamp) {
        for (int r = 0; r < dirtyRows; r++) {
            MemoryUtil.memPutInt(pixAddr + (long) r * rowBytes + 16, stamp);
        }
    }

    /** Old path: unconditional full-frame copy into framePixels, then scan & copy changed rows into lastPixels. */
    private static int baselinePublish(long pixAddr, long lastAddr, long frameAddr, int w, int h, boolean[] pending) {
        int rowBytes = w * 4;
        MemoryUtil.memCopy(pixAddr, frameAddr, (long) rowBytes * h);
        Arrays.fill(pending, false);
        int longs = rowBytes / 8;
        int changed = 0;
        for (int row = 0; row < h; row++) {
            long base = (long) row * rowBytes;
            boolean differs = false;
            for (int i = 0; i < longs; i++) {
                if (MemoryUtil.memGetLong(frameAddr + base + i * 8L) != MemoryUtil.memGetLong(lastAddr + base + i * 8L)) {
                    differs = true;
                    break;
                }
            }
            if (differs) {
                pending[row] = true;
                MemoryUtil.memCopy(frameAddr + base, lastAddr + base, rowBytes);
                changed++;
            }
        }
        return changed;
    }

    /** New F05 path: SIMD ByteBuffer.mismatch jump-ahead directly on pixmap vs lastPixels; copy ONLY dirty rows. */
    private static int optimizedPublish(long pixAddr, long lastAddr, long frameAddr, int w, int h, boolean[] pending) {
        int rowBytes = w * 4;
        int bytes = rowBytes * h;
        Arrays.fill(pending, false);
        ByteBuffer srcBuf = MemoryUtil.memByteBuffer(pixAddr, bytes);
        ByteBuffer dstBuf = MemoryUtil.memByteBuffer(lastAddr, bytes);
        int changed = 0;
        int pos = 0;
        while (pos < bytes) {
            srcBuf.limit(bytes).position(pos);
            dstBuf.limit(bytes).position(pos);
            int diff = srcBuf.mismatch(dstBuf);
            if (diff < 0) {
                break;
            }
            int row = (pos + diff) / rowBytes;
            long base = (long) row * rowBytes;
            pending[row] = true;
            MemoryUtil.memCopy(pixAddr + base, lastAddr + base, rowBytes);
            changed++;
            pos = (row + 1) * rowBytes;
        }
        if (changed == 0) {
            return 0;
        }
        int row = 0;
        while (row < h) {
            if (!pending[row]) {
                row++;
                continue;
            }
            int start = row;
            while (row < h && pending[row]) row++;
            long off = (long) start * rowBytes;
            MemoryUtil.memCopy(lastAddr + off, frameAddr + off, (long) (row - start) * rowBytes);
        }
        return changed;
    }

    private static void benchmarkModernMesher(Path jar) throws Exception {
        VersionData v263 = VersionData.load("26.3");
        BlockTable blocks = v263.blocks();
        try (ZipAssetSource assets = new ZipAssetSource(jar)) {
            long tPal = System.nanoTime();
            ModernBlockPalette palette = ModernBlockPalette.load(assets, v263);
            double palMs = (System.nanoTime() - tPal) / 1e6;

            int planks = stateOf(blocks, "oak_planks");
            int stone = stateOf(blocks, "stone");
            int grass = stateOf(blocks, "grass_block");
            int fence = stateOf(blocks, "oak_fence");
            int glass = stateOf(blocks, "blue_stained_glass");

            char[] flatIds = new char[BlockSource.VOLUME];
            char[] mixedIds = new char[BlockSource.VOLUME];
            byte[] light = new byte[BlockSource.VOLUME];
            Arrays.fill(light, (byte) 0xF0);
            for (int z = 0; z < 16; z++) {
                for (int x = 0; x < 16; x++) {
                    flatIds[BlockSource.index(x, 0, z)] = (char) planks;
                    flatIds[BlockSource.index(x, 1, z)] = (char) planks;
                    mixedIds[BlockSource.index(x, 0, z)] = (char) stone;
                    mixedIds[BlockSource.index(x, 1, z)] = (char) grass;
                    if (((x + z) & 3) == 0) {
                        mixedIds[BlockSource.index(x, 2, z)] = (char) fence;
                    } else if (((x + z) & 7) == 1) {
                        mixedIds[BlockSource.index(x, 2, z)] = (char) glass;
                    }
                }
            }

            ModernChunkMesher mesher = new ModernChunkMesher();
            ChunkMesh flatMesh = null;
            ChunkMesh mixedMesh = null;
            for (int i = 0; i < 400; i++) {
                flatMesh = mesher.mesh(0, 0, 0, flatIds, light, null, palette, true, LeafCulling.OFF);
                mixedMesh = mesher.mesh(0, 0, 0, mixedIds, light, null, palette, true, LeafCulling.OFF);
            }
            int iters = 1_500;
            long tFlat = System.nanoTime();
            int flatQuads = 0;
            for (int i = 0; i < iters; i++) {
                flatMesh = mesher.mesh(0, 0, 0, flatIds, light, null, palette, true, LeafCulling.OFF);
                flatQuads += totalQuads(flatMesh);
            }
            long flatNs = System.nanoTime() - tFlat;

            long tMixed = System.nanoTime();
            int mixedQuads = 0;
            for (int i = 0; i < iters; i++) {
                mixedMesh = mesher.mesh(0, 0, 0, mixedIds, light, null, palette, true, LeafCulling.OFF);
                mixedQuads += totalQuads(mixedMesh);
            }
            long mixedNs = System.nanoTime() - tMixed;

            System.out.printf("BENCH ModernBlockPalette.load (26.3, %d states, %d textures): %.1f ms%n",
                    palette.resolvedStateCount(), palette.textures().size(), palMs);
            System.out.printf("BENCH ModernChunkMesher [flat 16x2x16 planks]: %.1f us/section, quads=%d (unmerged=576, -%.1f%%)%n",
                    flatNs / 1000.0 / iters, flatQuads / iters, 100.0 * (1.0 - (flatQuads / (double) iters) / 576.0));
            System.out.printf("BENCH ModernChunkMesher [mixed stone+grass+fence+glass]: %.1f us/section, quads=%d%n",
                    mixedNs / 1000.0 / iters, mixedQuads / iters);
        }
    }

    private static int totalQuads(ChunkMesh mesh) {
        int sum = 0;
        for (int r = 0; r < ChunkMesh.RANGES; r++) {
            sum += mesh.rangeCount(r);
        }
        return sum;
    }

    private static void benchmarkLegacyChunkMesherAndPoseMath() {
        BlockPalette palette = BlockPalette.load(new TestBlockAssets());
        char[] ids = new char[BlockSource.VOLUME];
        byte[] light = new byte[BlockSource.VOLUME];
        Arrays.fill(light, (byte) 0xF0);
        for (int z = 0; z < 16; z++) {
            for (int x = 0; x < 16; x++) {
                ids[BlockSource.index(x, 0, z)] = VanillaBlocks.STONE;
                ids[BlockSource.index(x, 1, z)] = VanillaBlocks.GRASS;
                if (((x + z) & 3) == 0) {
                    ids[BlockSource.index(x, 2, z)] = VanillaBlocks.WATER;
                }
            }
        }
        ChunkMesher mesher = new ChunkMesher();
        for (int i = 0; i < 500; i++) {
            mesher.mesh(0, 0, 0, ids, light, null, palette, true, LeafCulling.OFF);
        }
        int iters = 2_000;
        int quads = 0;
        long tMesh = System.nanoTime();
        for (int i = 0; i < iters; i++) {
            ChunkMesh m = mesher.mesh(0, 0, 0, ids, light, null, palette, true, LeafCulling.OFF);
            quads += totalQuads(m);
        }
        long meshNs = System.nanoTime() - tMesh;
        System.out.printf("BENCH ChunkMesher 1.8.9 [terrain+water]: %.1f us/section, quads=%d%n",
                meshNs / 1000.0 / iters, quads / iters);

        ModelPose still = new ModelPose(EntityModels.model(EntityModels.Kind.PLAYER));
        ModelPose walking = new ModelPose(EntityModels.model(EntityModels.Kind.PLAYER));
        EntityModels.Motion motion = new EntityModels.Motion();
        motion.limbSwing = 1.2f;
        motion.limbSwingAmount = 0.7f;
        EntityModels.animate(EntityModels.Kind.PLAYER, motion, walking);
        float[] root = new float[16];
        root[0] = 1f;
        root[5] = 1f;
        root[10] = 1f;
        root[15] = 1f;
        float[] out = new float[still.model().partCount() * PoseMath.FLOATS_PER_PART];
        for (int i = 0; i < 10_000; i++) {
            PoseMath.resolveAll(still, root, out);
            PoseMath.resolveAll(walking, root, out);
        }
        int poseIters = 100_000;
        long tStill = System.nanoTime();
        float sink = 0f;
        for (int i = 0; i < poseIters; i++) {
            PoseMath.resolveAll(still, root, out);
            sink += out[3];
        }
        long stillNs = System.nanoTime() - tStill;
        long tWalk = System.nanoTime();
        for (int i = 0; i < poseIters; i++) {
            PoseMath.resolveAll(walking, root, out);
            sink += out[3];
        }
        long walkNs = System.nanoTime() - tWalk;
        System.out.printf("BENCH PoseMath.resolveAll [still/walking]: still=%.1f ns, walking=%.1f ns (sink=%.1f)%n",
                stillNs / (double) poseIters, walkNs / (double) poseIters, sink);
    }

    private static int stateOf(BlockTable blocks, String name) {
        for (int id = 0; id < blocks.count(); id++) {
            if (blocks.known(id) && name.equals(blocks.name(id))) {
                return blocks.defaultState(id);
            }
        }
        throw new AssertionError("Unknown block: " + name);
    }
}
