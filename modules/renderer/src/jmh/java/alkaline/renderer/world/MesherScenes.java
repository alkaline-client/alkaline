package alkaline.renderer.world;

import alkaline.renderer.asset.ZipAssetSource;
import alkaline.renderer.world.vanilla.Blocks189;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.SplittableRandom;

/**
 * Deterministic padded 1.8.9 sections for the live {@link ChunkMesher} benchmark and its equivalence sweep:
 * plains surface, caves, built structures, ocean, and random mixes of every modelled state. Light is a plausible
 * approximation (sky down each column with opacity, block light spread from emitters), not vanilla's exact light;
 * it only has to vary the way real light varies so merging and lighting paths see realistic input.
 */
final class MesherScenes {
    static final int PADDED = BlockSource.PADDED;
    static final int HALO = BlockSource.HALO;
    static final String[] KINDS = {"PLAINS", "CAVES", "BUILD", "OCEAN", "CHAOS"};

    private MesherScenes() {
    }

    /** The real 1.8.9 palette from {@code -Dalkaline.mc189=...}, the launcher install, or a Badlion cache copy. */
    static BlockPalette palette() {
        String configured = System.getProperty("alkaline.mc189");
        Path home = Path.of(System.getProperty("user.home"));
        Path[] candidates = {
                configured == null ? null : Path.of(configured),
                home.resolve(".minecraft/versions/1.8.9/1.8.9.jar"),
                home.resolve(".cache/Badlion Client/Data/1.8.9.jar"),
        };
        for (Path jar : candidates) {
            if (jar != null && Files.isRegularFile(jar)) {
                try (ZipAssetSource assets = new ZipAssetSource(jar)) {
                    return BlockPalette.load(assets);
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            }
        }
        throw new IllegalStateException("No Minecraft 1.8.9 jar found; pass -Dalkaline.mc189=/path/to/1.8.9.jar");
    }

    record Scene(String kind, int sectionX, int sectionY, int sectionZ, char[] ids, byte[] light, byte[] biomes) {
    }

    static Scene scene(String kind, long seed, BlockPalette palette) {
        SplittableRandom random = new SplittableRandom(seed);
        char[] ids = new char[BlockSource.VOLUME];
        int sectionX = random.nextInt(-200, 200);
        int sectionZ = random.nextInt(-200, 200);
        int sectionY;
        boolean openSky;
        switch (kind) {
            case "PLAINS" -> {
                sectionY = 4;
                openSky = true;
                plains(ids, random);
            }
            case "CAVES" -> {
                sectionY = 2;
                openSky = false;
                caves(ids, random);
            }
            case "BUILD" -> {
                sectionY = 4;
                openSky = true;
                build(ids, random);
            }
            case "OCEAN" -> {
                sectionY = 3;
                openSky = true;
                ocean(ids, random);
            }
            case "CHAOS" -> {
                sectionY = random.nextInt(0, 16);
                openSky = random.nextBoolean();
                chaos(ids, random, palette);
            }
            default -> throw new IllegalArgumentException(kind);
        }
        byte[] light = light(ids, openSky);
        byte[] biomes = new byte[BlockSource.COLUMNS];
        Arrays.fill(biomes, (byte) 1);
        return new Scene(kind, sectionX, sectionY, sectionZ, ids, light, biomes);
    }

    static int index(int px, int py, int pz) {
        return px + py * PADDED + pz * PADDED * PADDED;
    }

    private static char state(int id, int meta) {
        return (char) (id << 4 | meta);
    }

    /** Smooth value noise in 0..1 over padded coordinates. */
    private static double noise(long seed, double x, double y, double z) {
        int x0 = (int) Math.floor(x);
        int y0 = (int) Math.floor(y);
        int z0 = (int) Math.floor(z);
        double fx = x - x0;
        double fy = y - y0;
        double fz = z - z0;
        double result = 0;
        for (int corner = 0; corner < 8; corner++) {
            int cx = corner & 1;
            int cy = corner >> 1 & 1;
            int cz = corner >> 2 & 1;
            double weight = (cx == 1 ? fx : 1 - fx) * (cy == 1 ? fy : 1 - fy) * (cz == 1 ? fz : 1 - fz);
            result += weight * hash(seed, x0 + cx, y0 + cy, z0 + cz);
        }
        return result;
    }

    private static double hash(long seed, int x, int y, int z) {
        long h = seed ^ x * 0x9E3779B97F4A7C15L ^ y * 0xC2B2AE3D27D4EB4FL ^ z * 0x165667B19E3779F9L;
        h = (h ^ h >>> 33) * 0xFF51AFD7ED558CCDL;
        h = (h ^ h >>> 33) * 0xC4CEB9FE1A85EC53L;
        return ((h ^ h >>> 33) >>> 11) / (double) (1L << 53);
    }

    private static void plains(char[] ids, SplittableRandom random) {
        long seed = random.nextLong();
        int[] height = new int[PADDED * PADDED];
        for (int pz = 0; pz < PADDED; pz++) {
            for (int px = 0; px < PADDED; px++) {
                height[px + pz * PADDED] = 5 + (int) (noise(seed, px / 6.0, 0, pz / 6.0) * 7);
            }
        }
        int water = 7;
        for (int pz = 0; pz < PADDED; pz++) {
            for (int px = 0; px < PADDED; px++) {
                int h = height[px + pz * PADDED];
                for (int py = 0; py < PADDED; py++) {
                    char block;
                    if (py < h - 3) {
                        block = random.nextInt(40) == 0 ? state(16, 0) : state(1, 0);
                    } else if (py < h) {
                        block = h <= water ? state(12, 0) : state(3, 0);
                    } else if (py == h) {
                        block = h <= water ? state(12, 0) : state(2, 0);
                    } else if (py <= water) {
                        block = state(9, 0);
                    } else if (py == h + 1 && h > water) {
                        int roll = random.nextInt(100);
                        block = roll < 28 ? state(31, 1) : roll < 31 ? state(38, 0) : roll < 33 ? state(37, 0) : 0;
                    } else {
                        block = 0;
                    }
                    ids[index(px, py, pz)] = block;
                }
            }
        }
        int trees = 1 + random.nextInt(3);
        for (int tree = 0; tree < trees; tree++) {
            int tx = 3 + random.nextInt(PADDED - 6);
            int tz = 3 + random.nextInt(PADDED - 6);
            int base = height[tx + tz * PADDED] + 1;
            if (base <= water + 1) {
                continue;
            }
            for (int dy = -1; dy <= 2; dy++) {
                int radius = dy == 2 ? 1 : 2;
                for (int dz = -radius; dz <= radius; dz++) {
                    for (int dx = -radius; dx <= radius; dx++) {
                        int py = base + 4 + dy;
                        if (py < PADDED && (Math.abs(dx) != radius || Math.abs(dz) != radius || random.nextBoolean())) {
                            ids[index(tx + dx, py, tz + dz)] = state(18, 0);
                        }
                    }
                }
            }
            for (int dy = 0; dy < 5 && base + dy < PADDED; dy++) {
                ids[index(tx, base + dy, tz)] = state(17, 0);
            }
        }
    }

    private static void caves(char[] ids, SplittableRandom random) {
        long seed = random.nextLong();
        int[] ores = {16, 15, 14, 56, 73, 21, 13, 3};
        for (int pz = 0; pz < PADDED; pz++) {
            for (int py = 0; py < PADDED; py++) {
                for (int px = 0; px < PADDED; px++) {
                    double carve = noise(seed, px / 5.0, py / 4.0, pz / 5.0);
                    char block;
                    if (carve > 0.62) {
                        block = py < 3 ? state(11, 0) : 0;
                    } else if (random.nextInt(30) == 0) {
                        block = state(ores[random.nextInt(ores.length)], 0);
                    } else {
                        block = state(1, 0);
                    }
                    ids[index(px, py, pz)] = block;
                }
            }
        }
        // Torches on cave floors and a few flowing lava/water cells.
        for (int pz = 1; pz < PADDED - 1; pz++) {
            for (int py = 1; py < PADDED - 1; py++) {
                for (int px = 1; px < PADDED - 1; px++) {
                    int at = index(px, py, pz);
                    if (ids[at] == 0 && Blocks189.opaqueCube(ids[at - PADDED] >> 4)) {
                        int roll = random.nextInt(60);
                        if (roll == 0) {
                            ids[at] = state(50, 5);
                        } else if (roll == 1) {
                            ids[at] = state(8, 1 + random.nextInt(7));
                        }
                    }
                }
            }
        }
    }

    private static void build(char[] ids, SplittableRandom random) {
        for (int pz = 0; pz < PADDED; pz++) {
            for (int px = 0; px < PADDED; px++) {
                for (int py = 0; py < PADDED; py++) {
                    ids[index(px, py, pz)] = py < 3 ? state(1, 0) : py == 3 ? state(2, 0) : 0;
                }
            }
        }
        int houses = 2 + random.nextInt(2);
        char[] walls = {state(4, 0), state(5, 0), state(98, 0), state(45, 0), state(5, 1)};
        for (int house = 0; house < houses; house++) {
            int x0 = random.nextInt(0, PADDED - 7);
            int z0 = random.nextInt(0, PADDED - 7);
            int w = 5 + random.nextInt(3);
            int d = 5 + random.nextInt(3);
            int h = 4 + random.nextInt(3);
            char wall = walls[random.nextInt(walls.length)];
            for (int dz = 0; dz < d && z0 + dz < PADDED; dz++) {
                for (int dx = 0; dx < w && x0 + dx < PADDED; dx++) {
                    boolean edge = dx == 0 || dz == 0 || dx == w - 1 || dz == d - 1;
                    for (int dy = 0; dy <= h && 4 + dy < PADDED; dy++) {
                        int at = index(x0 + dx, 4 + dy, z0 + dz);
                        if (dy == 0) {
                            ids[at] = state(5, 0);
                        } else if (dy == h) {
                            ids[at] = random.nextInt(5) == 0 ? state(44, 8) : state(53, random.nextInt(4));
                        } else if (edge) {
                            boolean window = dy == 2 && (dx % 2 == 1 || dz % 2 == 1);
                            ids[at] = window ? (random.nextBoolean() ? state(102, 0) : state(20, 0)) : wall;
                        } else if (dy == 1) {
                            int roll = random.nextInt(30);
                            ids[at] = roll == 0 ? state(58, 0) : roll == 1 ? state(47, 0) : roll == 2 ? state(50, 5)
                                    : roll == 3 ? state(171, random.nextInt(16)) : 0;
                        }
                    }
                }
            }
        }
        // Fences, paths and decorations between the houses.
        for (int pz = 0; pz < PADDED; pz++) {
            for (int px = 0; px < PADDED; px++) {
                int at = index(px, 4, pz);
                if (ids[at] != 0) {
                    continue;
                }
                int roll = random.nextInt(40);
                if (roll < 3) {
                    ids[at] = state(85, 0);
                } else if (roll == 3) {
                    ids[at] = state(50, 5);
                } else if (roll == 4) {
                    ids[at] = state(35, random.nextInt(16));
                } else if (roll < 8) {
                    ids[at] = state(31, 1);
                } else if (roll == 8) {
                    ids[at] = state(89, 0);
                }
            }
        }
    }

    private static void ocean(char[] ids, SplittableRandom random) {
        long seed = random.nextLong();
        for (int pz = 0; pz < PADDED; pz++) {
            for (int px = 0; px < PADDED; px++) {
                int floor = 2 + (int) (noise(seed, px / 5.0, 0, pz / 5.0) * 4);
                for (int py = 0; py < PADDED; py++) {
                    char block;
                    if (py < floor) {
                        block = random.nextInt(4) == 0 ? state(13, 0) : state(12, 0);
                    } else if (py == floor && random.nextInt(12) == 0) {
                        block = state(82, 0);
                    } else if (py <= 15) {
                        block = state(9, 0);
                    } else {
                        block = 0;
                    }
                    ids[index(px, py, pz)] = block;
                }
            }
        }
    }

    private static void chaos(char[] ids, SplittableRandom random, BlockPalette palette) {
        char[] states = modelledStates(palette);
        double density = 0.2 + random.nextDouble() * 0.8;
        for (int cell = 0; cell < ids.length; cell++) {
            ids[cell] = random.nextDouble() < density ? states[random.nextInt(states.length)] : 0;
        }
    }

    private static char[] cachedStates;

    /** Every state the palette models, plus water and lava at each level. */
    static synchronized char[] modelledStates(BlockPalette palette) {
        if (cachedStates == null) {
            char[] states = new char[65536];
            int count = 0;
            for (int state = 1; state < palette.stateBase.length; state++) {
                if (palette.stateBase[state] >= 0 || Blocks189.liquid(state >> 4)) {
                    states[count++] = (char) state;
                }
            }
            cachedStates = Arrays.copyOf(states, count);
        }
        return cachedStates;
    }

    /** Sky light straight down each column through opacity, block light spread from emitters, both relaxed. */
    static byte[] light(char[] ids, boolean openSky) {
        int[] sky = new int[ids.length];
        int[] block = new int[ids.length];
        for (int pz = 0; pz < PADDED; pz++) {
            for (int px = 0; px < PADDED; px++) {
                int level = openSky ? 15 : 0;
                for (int py = PADDED - 1; py >= 0; py--) {
                    int at = index(px, py, pz);
                    int id = ids[at] >> 4;
                    level = Math.max(0, level - Blocks189.opacity(id));
                    sky[at] = Blocks189.opaqueCube(id) ? 0 : level;
                    block[at] = Blocks189.light(id);
                }
            }
        }
        int[] strides = {1, PADDED, PADDED * PADDED};
        for (int pass = 0; pass < 14; pass++) {
            for (int at = 0; at < ids.length; at++) {
                if (Blocks189.opaqueCube(ids[at] >> 4)) {
                    continue;
                }
                for (int stride : strides) {
                    for (int sign = -1; sign <= 1; sign += 2) {
                        int other = at + sign * stride;
                        if (other < 0 || other >= ids.length) {
                            continue;
                        }
                        sky[at] = Math.max(sky[at], sky[other] - 1);
                        block[at] = Math.max(block[at], block[other] - 1);
                    }
                }
            }
        }
        byte[] light = new byte[ids.length];
        for (int at = 0; at < ids.length; at++) {
            boolean opaque = Blocks189.opaqueCube(ids[at] >> 4);
            light[at] = opaque ? 0 : (byte) (sky[at] << 4 | block[at]);
        }
        return light;
    }

    /** Whether two meshes are identical in every field the renderer reads. */
    static String difference(ChunkMesh expected, ChunkMesh actual) {
        if (!Arrays.equals(expected.words(), actual.words())) {
            return "words differ (" + expected.words().length + " vs " + actual.words().length + ")";
        }
        for (int range = 0; range < ChunkMesh.RANGES; range++) {
            if (expected.rangeStart(range) != actual.rangeStart(range)
                    || expected.rangeCount(range) != actual.rangeCount(range)) {
                return "range " + range + " differs";
            }
        }
        if (!Arrays.equals(expected.translucentCells(), actual.translucentCells())) {
            return "translucent cells differ";
        }
        if (expected.visibility() != actual.visibility()) {
            return "visibility differs";
        }
        return null;
    }
}
