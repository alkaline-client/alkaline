package alkaline.renderer.particle;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.SplittableRandom;
import java.util.concurrent.TimeUnit;
import org.lwjgl.system.MemoryUtil;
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
import org.openjdk.jmh.annotations.TearDown;
import org.openjdk.jmh.annotations.Warmup;

/**
 * The render thread's per-frame particle cost. {@code baseline} is the path before 2026-11-06: per family, a pass
 * counting its particles and a pass interpolating and lighting them into the stream through {@code ByteBuffer.put*}
 * ({@link BaselineParticleFrame}). {@code copy} is a frame now when nothing changed since the last: one block copy
 * of the records and the 1 KiB lightmap. {@code rebuild} is a frame right after a tick or a spawn: the records are
 * rebuilt first. The stream is a direct buffer standing in for mapped memory.
 */
@State(Scope.Thread)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
@Warmup(iterations = 3, time = 1)
@Measurement(iterations = 5, time = 1)
@Fork(1)
public class ParticleFrameBenchmark {
    @Param({"1000", "4000", "16000"})
    public int particles;

    private ParticleSystem system;
    private BaselineParticleFrame baseline;
    private ByteBuffer stream;
    private ByteBuffer records;
    private final int[] counts = new int[ParticleSystem.FAMILIES];
    private final int[] lightmap = new int[256];
    private int recordCount;

    @Setup(Level.Trial)
    public void setUp() {
        ParticleType[] types = {
                ParticleType.builder("bench:smoke").cell(0).life(8f, 0.8f, 0.2f, 0).build(),
                ParticleType.builder("bench:crit").cell(65).size(ParticleType.SizeCurve.POP_IN).life(6f, 0.6f, 0.4f, 0).build(),
                ParticleType.builder("bench:spark").cell(160).additive().life(10f, 0.5f, 0.5f, 0).build(),
                ParticleType.builder("bench:debris").sheet(ParticleType.Sheet.BLOCKS).cell(0).life(4f, 0.9f, 0.1f, 0).build()};
        system = new ParticleSystem(particles, 7);
        SplittableRandom random = new SplittableRandom(11);
        for (int index = 0; index < particles; index++) {
            system.spawn(types[index & 3], 1_000_000 + random.nextDouble() * 32, 70 + random.nextDouble() * 8,
                    -2_000_000 + random.nextDouble() * 32, 0.1, 0.1, 0.1, ParticleSystem.TYPE_COLOR, index & 255);
        }
        system.tick();
        baseline = new BaselineParticleFrame(particles, types, 13);
        for (int index = 0; index < 256; index++) {
            lightmap[index] = 0x101010 * (index & 15) + 0x0F0F0F;
        }
        stream = MemoryUtil.memAlloc(particles * 64 + 4096).order(ByteOrder.nativeOrder());
        records = MemoryUtil.memAlloc(particles * ParticleSystem.RECORD_BYTES);
        recordCount = system.writeRecords(records, 0, particles, 1_000_016, 74, -1_999_984, counts);
    }

    @TearDown(Level.Trial)
    public void tearDown() {
        MemoryUtil.memFree(stream);
        MemoryUtil.memFree(records);
    }

    @Benchmark
    public int baseline() {
        return baseline.write(stream, 0.37f, 1_000_016.3, 74.6, -1_999_984.2, lightmap);
    }

    @Benchmark
    public int copy() {
        long bytes = (long) recordCount * ParticleSystem.RECORD_BYTES;
        long target = MemoryUtil.memAddress(stream);
        MemoryUtil.memCopy(MemoryUtil.memAddress(records), target, bytes);
        long texels = target + bytes;
        for (int index = 0; index < 256; index++) {
            MemoryUtil.memPutInt(texels + (long) index * Integer.BYTES, lightmap[index]);
        }
        return recordCount;
    }

    @Benchmark
    public int rebuild() {
        recordCount = system.writeRecords(records, 0, particles, 1_000_016.3, 74.6, -1_999_984.2, counts);
        return copy();
    }
}
