package alkaline.renderer.world;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import alkaline.renderer.asset.ZipAssetSource;
import alkaline.version.BlockTable;
import alkaline.version.VersionData;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

/**
 * Verifies compiling the full 26.3 block palette (all 35,723 states, variants + multipart + Euler/axis rotations +
 * texture transparency classification) and meshing real 26.3 terrain, multipart fences and waterlogged sections.
 */
class ModernWorldMeshingTest {
    private static Path clientJar() {
        Path direct = Path.of(".version-cache/26.3/client.jar");
        if (Files.isRegularFile(direct)) {
            return direct;
        }
        return Path.of("../../.version-cache/26.3/client.jar");
    }

    @Test
    void compiles263PaletteAndMeshesSections() throws Exception {
        Path jar = clientJar();
        Assumptions.assumeTrue(Files.isRegularFile(jar), "26.3 client jar not cached locally");
        VersionData v263 = VersionData.load("26.3");
        BlockTable blocks = v263.blocks();
        try (ZipAssetSource assets = new ZipAssetSource(jar)) {
            ModernBlockPalette palette = ModernBlockPalette.load(assets, v263);

            assertTrue(palette.resolvedStateCount() > 30_000,
                    "Expected >30k resolved 26.3 states, got " + palette.resolvedStateCount());
            assertTrue(palette.textures().size() > 500 && palette.textures().size() < 4096,
                    "Unexpected 26.3 texture count: " + palette.textures().size());

            int stone = defaultState(blocks, "stone");
            int grass = defaultState(blocks, "grass_block");
            int oakFence = defaultState(blocks, "oak_fence");
            int glass = defaultState(blocks, "blue_stained_glass");
            int water = defaultState(blocks, "water");
            int shortGrass = defaultState(blocks, "short_grass");

            assertTrue(palette.hasModel(stone));
            assertTrue(palette.hasModel(grass));
            assertTrue(palette.hasModel(oakFence));
            assertTrue(palette.hasModel(glass));
            assertTrue(palette.hasModel(shortGrass));

            // Transparency classification: stone opaque, short_grass cutout, blue_stained_glass translucent
            int stoneLayer = palette.quadLayer[palette.modelQuadStart[palette.choiceModel[palette.partFirstChoice[palette.statePartStart[stone]]]]];
            int grassLayer = palette.quadLayer[palette.modelQuadStart[palette.choiceModel[palette.partFirstChoice[palette.statePartStart[shortGrass]]]]];
            int glassLayer = palette.quadLayer[palette.modelQuadStart[palette.choiceModel[palette.partFirstChoice[palette.statePartStart[glass]]]]];
            assertEquals(MaterialPass.OPAQUE, palette.texturePass(stoneLayer));
            assertEquals(MaterialPass.CUTOUT, palette.texturePass(grassLayer));
            assertEquals(MaterialPass.TRANSLUCENT, palette.texturePass(glassLayer));

            ModernChunkMesher mesher = new ModernChunkMesher();
            char[] ids = new char[BlockSource.VOLUME];
            byte[] light = new byte[BlockSource.VOLUME];
            Arrays.fill(light, (byte) 0xF0);

            // Empty section fast path
            ChunkMesh empty = mesher.mesh(0, -4, 0, ids, light, null, palette, true, LeafCulling.OFF);
            assertTrue(empty.isEmpty());
            assertEquals(ChunkMesh.ALL_CONNECTED, empty.visibility());

            // Mixed section at negative Y (-4): stone floor, grass, multipart oak_fence, short_grass, stained glass, water
            ids[BlockSource.index(4, 0, 4)] = (char) stone;
            ids[BlockSource.index(4, 1, 4)] = (char) grass;
            ids[BlockSource.index(4, 2, 4)] = (char) oakFence;
            ids[BlockSource.index(5, 1, 4)] = (char) shortGrass;
            ids[BlockSource.index(6, 1, 4)] = (char) glass;
            ids[BlockSource.index(7, 1, 4)] = (char) water;

            ChunkMesh mesh = mesher.mesh(0, -4, 0, ids, light, null, palette, true, LeafCulling.OFF);
            assertFalse(mesh.isEmpty());
            assertEquals(-4, mesh.sectionY());
            // Should have opaque quads (stone, grass, fence), cutout quads (short_grass), and translucent quads (glass + water)
            int opaqueQuads = 0;
            int cutoutQuads = 0;
            for (int slot = 0; slot < ChunkMesh.SLOTS_PER_PASS; slot++) {
                opaqueQuads += mesh.rangeCount(ChunkMesh.range(MaterialPass.OPAQUE, slot));
                cutoutQuads += mesh.rangeCount(ChunkMesh.range(MaterialPass.CUTOUT, slot));
            }
            int translucentQuads = mesh.rangeCount(ChunkMesh.TRANSLUCENT_RANGE);
            assertTrue(opaqueQuads > 0, "Expected opaque quads");
            assertTrue(cutoutQuads > 0, "Expected cutout quads");
            assertTrue(translucentQuads > 0, "Expected translucent quads");

            // Greedy merging: a 16x16 flat floor of oak_planks (single-choice plain cube) should merge 256 top faces
            // into a single UP quad and 256 bottom faces into a single DOWN quad (6 total quads for the whole 16x1x16 slab).
            int planks = defaultState(blocks, "oak_planks");
            assertTrue(palette.stateCubeModel[planks] >= 0, "Expected oak_planks to be a plain mergeable cube");
            Arrays.fill(ids, (char) 0);
            for (int z = 0; z < 16; z++) {
                for (int x = 0; x < 16; x++) {
                    ids[BlockSource.index(x, 0, z)] = (char) planks;
                }
            }
            ChunkMesh merged = mesher.mesh(0, 0, 0, ids, light, null, palette, true, LeafCulling.OFF);
            assertEquals(1, merged.rangeCount(ChunkMesh.range(MaterialPass.OPAQUE, 3)), "Expected 256 UP faces merged to 1");
            assertEquals(1, merged.rangeCount(ChunkMesh.range(MaterialPass.OPAQUE, 2)), "Expected 256 DOWN faces merged to 1");
            int totalMergedQuads = 0;
            for (int slot = 0; slot < ChunkMesh.SLOTS_PER_PASS; slot++) {
                totalMergedQuads += merged.rangeCount(ChunkMesh.range(MaterialPass.OPAQUE, slot));
            }
            assertEquals(6, totalMergedQuads, "Expected 16x1x16 plank slab to greedy-merge to 6 quads");
        }
    }

    private static int defaultState(BlockTable blocks, String name) {
        for (int id = 0; id < blocks.count(); id++) {
            if (blocks.known(id) && name.equals(blocks.name(id))) {
                return blocks.defaultState(id);
            }
        }
        throw new AssertionError("Unknown 26.3 block: " + name);
    }
}
