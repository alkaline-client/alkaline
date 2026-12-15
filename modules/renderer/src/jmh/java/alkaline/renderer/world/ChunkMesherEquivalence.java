package alkaline.renderer.world;

/**
 * Exhaustive-ish equivalence sweep: meshes many generated sections of every kind, with smooth lighting on and
 * off and each leaf-culling mode, with both {@link BaselineChunkMesher} and the live {@link ChunkMesher}, and
 * fails on the first difference. Also checks single-block meshing (the destroy overlay path).
 *
 * <p>Run with the JMH runtime classpath: {@code java -cp ... alkaline.renderer.world.ChunkMesherEquivalence [count]}.
 */
public final class ChunkMesherEquivalence {
    private ChunkMesherEquivalence() {
    }

    public static void main(String[] args) {
        int count = args.length > 0 ? Integer.parseInt(args[0]) : 400;
        BlockPalette palette = MesherScenes.palette();
        ChunkMesher optimized = new ChunkMesher();
        BaselineChunkMesher baseline = new BaselineChunkMesher();
        long quads = 0;
        int meshes = 0;
        for (String kind : MesherScenes.KINDS) {
            for (int i = 0; i < count; i++) {
                MesherScenes.Scene s = MesherScenes.scene(kind, 7919L * i + kind.hashCode(), palette);
                for (LeafCulling leaves : LeafCulling.values()) {
                    for (boolean smooth : new boolean[]{true, false}) {
                        ChunkMesh expected = baseline.mesh(s.sectionX(), s.sectionY(), s.sectionZ(), s.ids(),
                                s.light(), s.biomes(), palette, smooth, leaves);
                        ChunkMesh actual = optimized.mesh(s.sectionX(), s.sectionY(), s.sectionZ(), s.ids(),
                                s.light(), s.biomes(), palette, smooth, leaves);
                        String difference = MesherScenes.difference(expected, actual);
                        if (difference != null) {
                            throw new AssertionError(kind + " #" + i + " smooth=" + smooth + " leaves=" + leaves
                                    + ": " + difference);
                        }
                        quads += expected.quadCount();
                        meshes++;
                    }
                }
                if (i % 16 == 0) {
                    int x = i & 15;
                    int y = (i >> 4) & 15;
                    int z = (i * 7) & 15;
                    ChunkMesh expected = baseline.meshBlock(s.sectionX(), s.sectionY(), s.sectionZ(), x, y, z,
                            s.ids(), s.light(), palette, true);
                    ChunkMesh actual = optimized.meshBlock(s.sectionX(), s.sectionY(), s.sectionZ(), x, y, z,
                            s.ids(), s.light(), palette, true);
                    String difference = MesherScenes.difference(expected, actual);
                    if (difference != null) {
                        throw new AssertionError(kind + " #" + i + " block " + x + "," + y + "," + z + ": "
                                + difference);
                    }
                    meshes++;
                }
            }
        }
        System.out.printf("ChunkMesher equivalence: %d meshes identical (%d quads)%n", meshes, quads);
    }
}
