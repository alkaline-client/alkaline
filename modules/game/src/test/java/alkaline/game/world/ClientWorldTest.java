package alkaline.game.world;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import alkaline.game.net.PacketBuffer;
import org.junit.jupiter.api.Test;

class ClientWorldTest {
    private static final int END_STONE = 121 << 4;
    private static final int THE_END = 9;

    /**
     * A Map Chunk Bulk from the End: a void column (no sections, only its 256 biome bytes), then a column with one
     * section (states, block light, no sky light, biomes). The void column must consume its biomes, or the next
     * column reads them as block states.
     */
    @Test
    void voidColumnInBulkKeepsTheNextColumnAligned() throws Exception {
        byte[] voidColumn = biomes();
        byte[] column = new byte[4096 * 2 + 2048 + 256];
        column[2 * 2] = (byte) END_STONE;
        column[2 * 2 + 1] = (byte) (END_STONE >> 8);
        System.arraycopy(biomes(), 0, column, column.length - 256, 256);
        byte[] bulk = new byte[voidColumn.length + column.length];
        System.arraycopy(voidColumn, 0, bulk, 0, voidColumn.length);
        System.arraycopy(column, 0, bulk, voidColumn.length, column.length);

        ClientWorld world = new ClientWorld(false);
        PacketBuffer data = PacketBuffer.wrap(bulk);
        world.applyChunk(0, 0, true, 0, data);
        world.applyChunk(1, 0, true, 1, data);

        assertTrue(world.isLoaded(0, 0));
        assertEquals(THE_END, world.biome(0, 0));
        assertEquals(0, world.state(16, 0, 0));
        assertEquals(END_STONE, world.state(18, 0, 0));
        assertEquals(THE_END, world.biome(16, 0));
        assertEquals(0, data.remaining());
    }

    /** Stone (opaque), lava (emits 15), everything else clear. */
    private static final ClientWorld.LightRules RULES = new ClientWorld.LightRules() {
        @Override
        public int opacity(int id) {
            return id == 1 ? 255 : 0;
        }

        @Override
        public int emission(int id) {
            return id == 10 || id == 11 ? 15 : 0;
        }
    };

    /** 3x3 columns around chunk 0, 0, each with one air section at y 0..15 and the given sky light. */
    private static ClientWorld airWorld(boolean sky) throws Exception {
        ClientWorld world = new ClientWorld(sky);
        for (int cz = -1; cz <= 1; cz++) {
            for (int cx = -1; cx <= 1; cx++) {
                byte[] column = new byte[4096 * 2 + 2048 + (sky ? 2048 : 0) + 256];
                if (sky) {
                    java.util.Arrays.fill(column, 4096 * 2 + 2048, 4096 * 2 + 4096, (byte) 0xFF);
                }
                world.applyChunk(cx, cz, true, 1, PacketBuffer.wrap(column));
            }
        }
        world.lightRules(RULES);
        return world;
    }

    @Test
    void lavaThatFlowsInLightsItsSurroundingsAndRemovingItDarkensThem() throws Exception {
        ClientWorld world = airWorld(false);
        world.setBlock(8, 8, 8, 10 << 4);
        assertEquals(15, world.light(8, 8, 8) & 15);
        assertEquals(14, world.light(9, 8, 8) & 15);
        assertEquals(10, world.light(8, 8, 13) & 15);
        assertEquals(11, world.light(8, 12, 8) & 15);
        // No sky in the Nether: relighting never brightens the sky channel.
        assertEquals(0, world.light(8, 8, 8) >> 4);

        world.setBlocks(0, 0, new int[]{8 | 8 << 4 | 8 << 8}, new int[]{0}, 1);
        assertEquals(0, world.light(8, 8, 8) & 15);
        assertEquals(0, world.light(8, 8, 13) & 15);
    }

    @Test
    void aPlacedBlockShadesTheSkyLightBelowIt() throws Exception {
        ClientWorld world = airWorld(true);
        world.setBlock(8, 10, 8, 1 << 4);
        assertEquals(15, world.light(8, 11, 8) >> 4);
        // Beneath it the column no longer sees the sky; light spills in from the sides, one level down.
        assertEquals(14, world.light(8, 9, 8) >> 4);
        assertEquals(14, world.light(8, 2, 8) >> 4);
        assertEquals(15, world.light(9, 9, 8) >> 4);

        world.setBlock(8, 10, 8, 0);
        assertEquals(15, world.light(8, 9, 8) >> 4);
        assertEquals(15, world.light(8, 2, 8) >> 4);
    }

    @Test
    void explosionClearsInOrderLikeSeparateChanges() throws Exception {
        ClientWorld batched = airWorld(true);
        ClientWorld separate = airWorld(true);
        java.util.Random random = new java.util.Random(7);
        for (ClientWorld world : new ClientWorld[] {batched, separate}) {
            for (int x = 2; x < 14; x++) {
                for (int z = 2; z < 14; z++) {
                    world.setBlock(x, 12, z, 1 << 4);  // a roof
                }
            }
            world.setBlock(8, 4, 8, 10 << 4);
        }
        int[] positions = new int[3 * 60];
        for (int index = 0; index < positions.length; index += 3) {
            positions[index] = 4 + random.nextInt(9);
            positions[index + 1] = 3 + random.nextInt(11);  // roof, lava and plenty of air
            positions[index + 2] = 4 + random.nextInt(9);
        }
        batched.clearBlocks(positions);
        for (int index = 0; index < positions.length; index += 3) {
            separate.setBlock(positions[index], positions[index + 1], positions[index + 2], 0);
        }
        for (int x = -4; x < 20; x++) {
            for (int z = -4; z < 20; z++) {
                assertEquals(separate.height(x, z, RULES), batched.height(x, z, RULES));
                for (int y = 0; y < 16; y++) {
                    assertEquals(separate.state(x, y, z), batched.state(x, y, z));
                    assertEquals(separate.light(x, y, z), batched.light(x, y, z), x + "," + y + "," + z);
                }
            }
        }
    }

    @Test
    void heightsFollowEachChange() throws Exception {
        ClientWorld world = airWorld(true);
        java.util.function.IntPredicate stops = id -> id == 1 || id == 10;
        java.util.Random random = new java.util.Random(11);
        for (int step = 0; step < 400; step++) {
            int x = random.nextInt(3);
            int z = random.nextInt(3);
            int y = random.nextInt(16);
            int id = switch (random.nextInt(3)) {
                case 0 -> 1;
                case 1 -> 10;
                default -> 0;
            };
            world.height(x, z, RULES);  // keep both caches warm, so each change carries them
            world.precipitationHeight(x, z, stops);
            world.setBlock(x, y, z, id << 4);
            assertEquals(scan(world, x, z, value -> RULES.opacity(value) != 0), world.height(x, z, RULES));
            assertEquals(scan(world, x, z, stops), world.precipitationHeight(x, z, stops));
        }
    }

    private static java.util.Set<Long> drain(ClientWorld world, boolean blocksOnly) {
        java.util.Set<Long> keys = new java.util.HashSet<>();
        if (blocksOnly) {
            world.drainBlockChanges(keys::add);
        } else {
            world.drainChanged(keys::add);
        }
        return keys;
    }

    /** Light that spreads into a neighbor re-meshes it, but only the changed section needs a chest scan. */
    @Test
    void lightOnlyChangesReachMeshesButNotBlockChanges() throws Exception {
        ClientWorld world = airWorld(false);
        drain(world, false);
        drain(world, true);
        world.setBlock(8, 8, 8, 10 << 4);
        assertEquals(java.util.Set.of(ClientWorld.sectionKey(0, 0, 0)), drain(world, true));
        java.util.Set<Long> meshes = drain(world, false);
        assertTrue(meshes.contains(ClientWorld.sectionKey(-1, 0, 0)), "lit neighbor re-meshes");
        assertTrue(meshes.contains(ClientWorld.sectionKey(0, 0, 1)), "lit neighbor re-meshes");
        assertTrue(drain(world, true).isEmpty());
        assertTrue(drain(world, false).isEmpty());
    }

    /**
     * Relit sections mark only the neighbors whose two-block halo reaches a cell whose light changed (they used
     * to mark all 26 around them): lava walled in by stone relights only its shell, well inside one section.
     */
    @Test
    void relightingMarksOnlyNeighborsWhoseHaloReachesTheChangedCells() throws Exception {
        assertEquals(java.util.Set.of(ClientWorld.sectionKey(0, 0, 0)), walledLava(8, 8, 8));
        assertEquals(java.util.Set.of(ClientWorld.sectionKey(0, 0, 0)), walledLava(5, 4, 11));
    }

    /** The sections re-meshed after lava is placed at (x, y, z) inside a closed stone shell. */
    private static java.util.Set<Long> walledLava(int x, int y, int z) throws Exception {
        ClientWorld world = airWorld(false);
        for (int dx = -1; dx <= 1; dx++) {
            for (int dy = -1; dy <= 1; dy++) {
                for (int dz = -1; dz <= 1; dz++) {
                    if (dx != 0 || dy != 0 || dz != 0) {
                        world.setBlock(x + dx, y + dy, z + dz, 1 << 4);
                    }
                }
            }
        }
        drain(world, false);
        world.setBlock(x, y, z, 10 << 4);
        assertEquals(15, world.light(x, y, z) & 15);
        assertEquals(0, world.light(x + 2, y, z) & 15);  // the shell holds the light in
        return drain(world, false);
    }

    @Test
    void absentSectionsAreKnownEmpty() throws Exception {
        ClientWorld world = airWorld(true);
        assertEquals(false, world.sectionAbsent(0, 0, 0));
        assertEquals(false, world.sectionAbsent(-1, 0, 1));
        assertTrue(world.sectionAbsent(0, 1, 0));  // never sent
        assertTrue(world.sectionAbsent(2, 0, 0));  // unloaded column
        assertTrue(world.sectionAbsent(0, -1, 0));
        assertTrue(world.sectionAbsent(0, 16, 0));
        world.setBlock(0, 20, 0, 1 << 4);  // a block set where no section was creates one
        assertEquals(false, world.sectionAbsent(0, 1, 0));
    }

    private static int scan(ClientWorld world, int x, int z, java.util.function.IntPredicate stops) {
        for (int y = 255; y >= 0; y--) {
            if (stops.test(world.state(x, y, z) >> 4)) {
                return y + 1;
            }
        }
        return 0;
    }

    private static byte[] biomes() {
        byte[] biomes = new byte[256];
        java.util.Arrays.fill(biomes, (byte) THE_END);
        return biomes;
    }
}
