package alkaline.renderer.world;

import java.util.concurrent.TimeUnit;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Level;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.Warmup;

/**
 * The live 1.8.9 {@link ChunkMesher} against {@link BaselineChunkMesher}, a frozen copy of it from before the
 * 2026-12 optimization pass, on the same deterministic scenes and the real 1.8.9 palette. Each trial cycles
 * through 16 sections of its kind so one section's branch pattern is not memorized. Setup fails unless both
 * meshers produce identical meshes for every section.
 *
 * <p>Run: {@code ./gradlew :modules:renderer:jmh -PjmhArgs="alkaline.renderer.world.ChunkMesherBenchmark -prof gc"}.
 */
@State(Scope.Thread)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
@Warmup(iterations = 4, time = 2)
@Measurement(iterations = 5, time = 2)
@Fork(value = 2, jvmArgsAppend = {"-Xms1g", "-Xmx1g"})
public class ChunkMesherBenchmark {
    private static final int SECTIONS = 16;

    @Param({"PLAINS", "CAVES", "BUILD", "OCEAN", "CHAOS"})
    public String kind;

    @Param({"true"})
    public boolean smooth;

    private BlockPalette palette;
    private MesherScenes.Scene[] scenes;
    private final ChunkMesher optimizedMesher = new ChunkMesher();
    private final BaselineChunkMesher baselineMesher = new BaselineChunkMesher();
    private int next;

    @Setup(Level.Trial)
    public void setup() {
        palette = MesherScenes.palette();
        scenes = new MesherScenes.Scene[SECTIONS];
        long quads = 0;
        for (int i = 0; i < SECTIONS; i++) {
            scenes[i] = MesherScenes.scene(kind, 1000L * kind.hashCode() + i, palette);
            MesherScenes.Scene s = scenes[i];
            ChunkMesh expected = baselineMesher.mesh(s.sectionX(), s.sectionY(), s.sectionZ(), s.ids(), s.light(),
                    s.biomes(), palette, smooth, LeafCulling.OFF);
            ChunkMesh actual = optimizedMesher.mesh(s.sectionX(), s.sectionY(), s.sectionZ(), s.ids(), s.light(),
                    s.biomes(), palette, smooth, LeafCulling.OFF);
            String difference = MesherScenes.difference(expected, actual);
            if (difference != null) {
                throw new AssertionError(kind + " section " + i + ": " + difference);
            }
            quads += expected.quadCount();
        }
        System.out.printf("CHUNK_MESHER kind=%s smooth=%s sections=%d avgQuads=%.1f%n", kind, smooth, SECTIONS,
                quads / (double) SECTIONS);
    }

    private MesherScenes.Scene nextScene() {
        MesherScenes.Scene scene = scenes[next];
        next = (next + 1) & (SECTIONS - 1);
        return scene;
    }

    @Benchmark
    public ChunkMesh baseline() {
        MesherScenes.Scene s = nextScene();
        return baselineMesher.mesh(s.sectionX(), s.sectionY(), s.sectionZ(), s.ids(), s.light(), s.biomes(), palette,
                smooth, LeafCulling.OFF);
    }

    @Benchmark
    public ChunkMesh optimized() {
        MesherScenes.Scene s = nextScene();
        return optimizedMesher.mesh(s.sectionX(), s.sectionY(), s.sectionZ(), s.ids(), s.light(), s.biomes(), palette,
                smooth, LeafCulling.OFF);
    }
}
