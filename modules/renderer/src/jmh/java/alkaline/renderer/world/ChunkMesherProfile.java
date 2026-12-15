package alkaline.renderer.world;

/**
 * Meshes the benchmark scenes in a loop for a profiler (JFR): {@code java -XX:StartFlightRecording=... -cp ...
 * alkaline.renderer.world.ChunkMesherProfile [seconds] [kind|ALL] [baseline]}.
 */
public final class ChunkMesherProfile {
    private ChunkMesherProfile() {
    }

    public static void main(String[] args) {
        double seconds = args.length > 0 ? Double.parseDouble(args[0]) : 10;
        String only = args.length > 1 ? args[1] : "ALL";
        boolean useBaseline = args.length > 2 && args[2].equals("baseline");
        BlockPalette palette = MesherScenes.palette();
        java.util.List<MesherScenes.Scene> scenes = new java.util.ArrayList<>();
        for (String kind : MesherScenes.KINDS) {
            if (only.equals("ALL") || only.equals(kind)) {
                for (int i = 0; i < 16; i++) {
                    scenes.add(MesherScenes.scene(kind, 31L * i + kind.hashCode(), palette));
                }
            }
        }
        ChunkMesher mesher = new ChunkMesher();
        BaselineChunkMesher baseline = new BaselineChunkMesher();
        long end = System.nanoTime() + (long) (seconds * 1e9);
        long meshes = 0;
        long sink = 0;
        long start = System.nanoTime();
        while (System.nanoTime() < end) {
            for (MesherScenes.Scene s : scenes) {
                ChunkMesh mesh = useBaseline
                        ? baseline.mesh(s.sectionX(), s.sectionY(), s.sectionZ(), s.ids(), s.light(), s.biomes(),
                        palette, true, LeafCulling.OFF)
                        : mesher.mesh(s.sectionX(), s.sectionY(), s.sectionZ(), s.ids(), s.light(), s.biomes(),
                        palette, true, LeafCulling.OFF);
                sink += mesh.quadCount();
                meshes++;
            }
        }
        double elapsed = (System.nanoTime() - start) / 1e9;
        System.out.printf("%d meshes in %.1f s: %.1f us/mesh (sink %d)%n", meshes, elapsed, elapsed * 1e6 / meshes,
                sink);
    }
}
