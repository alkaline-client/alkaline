package alkaline.game.world;

import alkaline.game.net.PacketBuffer;
import java.util.SplittableRandom;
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
import org.openjdk.jmh.annotations.Threads;
import org.openjdk.jmh.annotations.Warmup;

/**
 * Filling a mesher's padded section (20^3 states and light) and its biome columns from a loaded 5x5 column world,
 * as the meshing workers do through GameView's block source. {@code threads} > 1 runs concurrent fills of
 * different sections, as the worker pool does, which also contends on the shared column lookup cache.
 *
 * <p>Run: {@code ./gradlew :modules:game:jmh -PjmhArgs="alkaline.game.world.ClientWorldCopyBenchmark -prof gc"}.
 */
@State(Scope.Benchmark)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
@Warmup(iterations = 4, time = 1)
@Measurement(iterations = 5, time = 1)
@Fork(value = 2, jvmArgsAppend = {"-Xms1g", "-Xmx1g"})
public class ClientWorldCopyBenchmark {
    static final int HALO = 2;
    static final int PADDED = 16 + 2 * HALO;
    static final int RADIUS = 2;

    private ClientWorld world;

    @Setup(Level.Trial)
    public void setup() throws Exception {
        world = world(42L);
    }

    /** A world of (2 * RADIUS + 1)^2 overworld columns with sections 0..7 filled with random states and light. */
    static ClientWorld world(long seed) throws Exception {
        ClientWorld world = new ClientWorld(true);
        SplittableRandom random = new SplittableRandom(seed);
        int mask = 0xFF;
        int count = Integer.bitCount(mask);
        for (int cz = -RADIUS; cz <= RADIUS; cz++) {
            for (int cx = -RADIUS; cx <= RADIUS; cx++) {
                byte[] data = new byte[count * (4096 * 2 + 2048 + 2048) + 256];
                for (int i = 0; i < count * 4096; i++) {
                    int state = random.nextInt(4) == 0 ? 0 : (1 + random.nextInt(200)) << 4 | random.nextInt(16);
                    data[i * 2] = (byte) state;
                    data[i * 2 + 1] = (byte) (state >> 8);
                }
                for (int i = count * 4096 * 2; i < data.length; i++) {
                    data[i] = (byte) random.nextInt(256);
                }
                world.applyChunk(cx, cz, true, mask, PacketBuffer.wrap(data));
            }
        }
        return world;
    }

    @State(Scope.Thread)
    public static class Buffers {
        final char[] ids = new char[PADDED * PADDED * PADDED];
        final byte[] light = new byte[PADDED * PADDED * PADDED];
        final byte[] biomes = new byte[PADDED * PADDED];
        int section;
    }

    /** Sections inside the loaded area (chunks -1..1 so the halo stays loaded), y 0 (halo below the world) to 8. */
    private static int sectionX(int section) {
        return (section % 3) - 1;
    }

    private static int sectionZ(int section) {
        return (section / 3 % 3) - 1;
    }

    private static int sectionY(int section) {
        return section / 9 % 9;
    }

    @Benchmark
    @Threads(1)
    public int copySection(Buffers buffers) {
        return copy(buffers);
    }

    @Benchmark
    @Threads(4)
    public int copySection4Threads(Buffers buffers) {
        return copy(buffers);
    }

    private int copy(Buffers buffers) {
        int section = buffers.section++;
        int x = sectionX(section);
        int y = sectionY(section);
        int z = sectionZ(section);
        world.copy(x * 16 - HALO, y * 16 - HALO, z * 16 - HALO, PADDED, PADDED, PADDED, buffers.ids, buffers.light);
        return buffers.ids[section & 4095] + buffers.light[section & 4095];
    }

    /** GameView's previous biome fill: one world lookup per padded column. */
    @Benchmark
    public int biomesPerColumn(Buffers buffers) {
        int section = buffers.section++;
        int sectionX = sectionX(section);
        int sectionZ = sectionZ(section);
        for (int z = -HALO; z < 16 + HALO; z++) {
            for (int x = -HALO; x < 16 + HALO; x++) {
                buffers.biomes[(x + HALO) + (z + HALO) * PADDED] = (byte) world.biome(sectionX * 16 + x, sectionZ * 16 + z);
            }
        }
        return buffers.biomes[section & 255];
    }
}
