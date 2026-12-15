package alkaline.protocol.modern;

import static org.junit.jupiter.api.Assertions.assertEquals;

import alkaline.game.net.PacketBuffer;
import alkaline.version.VersionData;
import java.io.IOException;
import java.util.Arrays;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

/**
 * Controlled paired A/B microbenchmarks for 26.3 chunk decoding and padded section copying.
 * Skipped unless {@code ALKALINE_RUN_BENCH=1} is set.
 */
class ModernPerfBenchTest {
    private static final int STATES = 35723;
    private static final int BIOMES = 65;

    @Test
    void benchmarkChunkDecodeAndWorldCopy() throws Exception {
        Assumptions.assumeTrue("1".equals(System.getenv("ALKALINE_RUN_BENCH")),
                "Set ALKALINE_RUN_BENCH=1 to execute microbenchmarks");

        // Build a realistic 24-section overworld chunk: 18 uniform (air/deepslate) + 6 terrain paletted sections.
        PacketBuffer built = new PacketBuffer().writeInt(0).writeInt(0);
        built.writeVarInt(1).writeVarInt(4).writeVarInt(2).writeLong(-1).writeLong(-1);
        PacketBuffer secBuf = new PacketBuffer();
        int[] varied = new int[4096];
        for (int i = 0; i < 4096; i++) {
            varied[i] = i % 7;
        }
        int[] palette = {0, 1, 9, 10, 14, 15, 20};
        for (int s = 0; s < 24; s++) {
            secBuf.writeShort(s >= 3 && s < 9 ? 2048 : 0).writeShort(0);
            if (s >= 3 && s < 9) {
                ChunkDecoderTest.container(secBuf, 4, 4, palette, varied);
            } else {
                secBuf.writeByte(0).writeVarInt(s < 3 ? 1 : 0);
            }
            secBuf.writeByte(0).writeVarInt(3);
        }
        built.writeVarInt(secBuf.size()).writeBytes(secBuf.toByteArray());
        built.writeVarInt(0); // 0 block entities
        built.writeVarInt(1).writeByte(1 << 5);
        built.writeVarInt(0);
        built.writeVarInt(0);
        built.writeVarInt(0);
        byte[] sky = new byte[2048];
        Arrays.fill(sky, (byte) 0xFF);
        built.writeVarInt(1).writeByteArray(sky);
        built.writeVarInt(0);
        byte[] rawPacket = built.toByteArray();

        ChunkDecoder optimized = new ChunkDecoder(-4, 24, STATES, BIOMES);
        ChunkColumn ref = optimized.readChunk(PacketBuffer.wrap(rawPacket));

        // 1. Interleaved A/B: baseline (readBytes copy + eager char[4096]/char[64] per section) vs optimized
        int warmup = 1_500;
        int iters = 4_000;
        long sink = 0;
        for (int i = 0; i < warmup; i++) {
            sink += baselineDecode(rawPacket, optimized).state(0, 0, 0);
            sink += optimized.readChunk(PacketBuffer.wrap(rawPacket)).state(0, 0, 0);
        }
        long baseDecodeNs = 0;
        long optDecodeNs = 0;
        for (int round = 0; round < 5; round++) {
            if ((round & 1) == 0) {
                long t0 = System.nanoTime();
                for (int i = 0; i < iters; i++) {
                    sink += baselineDecode(rawPacket, optimized).state(0, 0, 0);
                }
                baseDecodeNs += System.nanoTime() - t0;
                long t1 = System.nanoTime();
                for (int i = 0; i < iters; i++) {
                    sink += optimized.readChunk(PacketBuffer.wrap(rawPacket)).state(0, 0, 0);
                }
                optDecodeNs += System.nanoTime() - t1;
            } else {
                long t1 = System.nanoTime();
                for (int i = 0; i < iters; i++) {
                    sink += optimized.readChunk(PacketBuffer.wrap(rawPacket)).state(0, 0, 0);
                }
                optDecodeNs += System.nanoTime() - t1;
                long t0 = System.nanoTime();
                for (int i = 0; i < iters; i++) {
                    sink += baselineDecode(rawPacket, optimized).state(0, 0, 0);
                }
                baseDecodeNs += System.nanoTime() - t0;
            }
        }
        double totalRuns = 5.0 * iters;
        System.out.printf("BENCH ChunkDecoder (24 sections, 18 uniform / 6 varied): baseline=%.2f us/chunk, optimized=%.2f us/chunk, speedup=%.2fx (sink=%d)%n",
                baseDecodeNs / 1000.0 / totalRuns, optDecodeNs / 1000.0 / totalRuns,
                (double) baseDecodeNs / optDecodeNs, sink);

        // 2. Interleaved A/B: baseline per-voxel ModernWorld.copy vs section-level ModernWorld.copy
        ModernWorld world = new ModernWorld(-4, 24, VersionData.load("26.3").blocks());
        for (int cz = -1; cz <= 1; cz++) {
            for (int cx = -1; cx <= 1; cx++) {
                PacketBuffer p = new PacketBuffer().writeInt(cx).writeInt(cz);
                p.writeBytes(rawPacket, 8, rawPacket.length - 8);
                world.put(optimized.readChunk(PacketBuffer.wrap(p.toByteArray())));
            }
        }
        char[] idsA = new char[8000];
        byte[] lightA = new byte[8000];
        char[] idsB = new char[8000];
        byte[] lightB = new byte[8000];
        baselineCopy(world, -2, -2, -2, 20, 20, 20, idsA, lightA);
        world.copy(-2, -2, -2, 20, 20, 20, idsB, lightB);
        assertEquals(Arrays.hashCode(idsA), Arrays.hashCode(idsB));
        assertEquals(Arrays.hashCode(lightA), Arrays.hashCode(lightB));

        for (int i = 0; i < 3_000; i++) {
            baselineCopy(world, -2, -2, -2, 20, 20, 20, idsA, lightA);
            world.copy(-2, -2, -2, 20, 20, 20, idsB, lightB);
            sink += idsA[i & 7999] + idsB[i & 7999];
        }
        int copyIters = 10_000;
        long baseCopyNs = 0;
        long optCopyNs = 0;
        for (int round = 0; round < 5; round++) {
            if ((round & 1) == 0) {
                long t0 = System.nanoTime();
                for (int i = 0; i < copyIters; i++) {
                    baselineCopy(world, -2, -2, -2, 20, 20, 20, idsA, lightA);
                    sink += idsA[0];
                }
                baseCopyNs += System.nanoTime() - t0;
                long t1 = System.nanoTime();
                for (int i = 0; i < copyIters; i++) {
                    world.copy(-2, -2, -2, 20, 20, 20, idsB, lightB);
                    sink += idsB[0];
                }
                optCopyNs += System.nanoTime() - t1;
            } else {
                long t1 = System.nanoTime();
                for (int i = 0; i < copyIters; i++) {
                    world.copy(-2, -2, -2, 20, 20, 20, idsB, lightB);
                    sink += idsB[0];
                }
                optCopyNs += System.nanoTime() - t1;
                long t0 = System.nanoTime();
                for (int i = 0; i < copyIters; i++) {
                    baselineCopy(world, -2, -2, -2, 20, 20, 20, idsA, lightA);
                    sink += idsA[0];
                }
                baseCopyNs += System.nanoTime() - t0;
            }
        }
        double totalCopy = 5.0 * copyIters;
        System.out.printf("BENCH ModernWorld.copy (20^3 halo across 3x3 chunks): baseline=%.2f us/sec, optimized=%.2f us/sec, speedup=%.2fx (sink=%d)%n",
                baseCopyNs / 1000.0 / totalCopy, optCopyNs / 1000.0 / totalCopy,
                (double) baseCopyNs / optCopyNs, sink + ref.x());
    }

    /** Exact pre-optimization ChunkDecoder path: readBytes copy + eager new char[4096] & char[64] per section. */
    private static ChunkColumn baselineDecode(byte[] raw, ChunkDecoder decoder) throws IOException {
        PacketBuffer packet = PacketBuffer.wrap(raw);
        int x = packet.readInt();
        int z = packet.readInt();
        ChunkColumn column = new ChunkColumn(x, z, -4, 24);
        int hCount = packet.readVarInt();
        for (int i = 0; i < hCount; i++) {
            packet.readVarInt();
            int len = packet.readVarInt();
            packet.skip(len * 8);
        }
        int length = packet.readVarInt();
        PacketBuffer data = PacketBuffer.wrap(packet.readBytes(length));
        for (int s = 0; s < 24; s++) {
            data.readShort();
            data.readShort();
            char[] states = new char[4096];
            int uniform = decoder.readContainer(data, states, true);
            char[] biomes = new char[64];
            int biome = decoder.readContainer(data, biomes, false);
            column.section(s, uniform >= 0 ? null : states, Math.max(uniform, 0),
                    biome >= 0 ? null : biomes, Math.max(biome, 0));
        }
        int be = packet.readVarInt();
        for (int i = 0; i < be; i++) {
            packet.readUnsignedByte();
            packet.readShort();
            packet.readVarInt();
            packet.readUnnamedNbt();
        }
        decoder.readLight(packet, column);
        return column;
    }

    /** Exact pre-optimization ModernWorld.copy path: per-voxel col.state/skyLight/blockLight calls. */
    private static void baselineCopy(ModernWorld world, int originX, int originY, int originZ,
                                     int sizeX, int sizeY, int sizeZ, char[] ids, byte[] light) {
        int minCx = originX >> 4;
        int maxCx = (originX + sizeX - 1) >> 4;
        int minCz = originZ >> 4;
        int maxCz = (originZ + sizeZ - 1) >> 4;
        Arrays.fill(ids, (char) 0);
        Arrays.fill(light, (byte) 0xF0);
        for (int cz = minCz; cz <= maxCz; cz++) {
            int zStart = Math.max(0, (cz << 4) - originZ);
            int zEnd = Math.min(sizeZ, ((cz + 1) << 4) - originZ);
            for (int cx = minCx; cx <= maxCx; cx++) {
                ChunkColumn col = world.column(cx, cz);
                if (col == null) continue;
                int xStart = Math.max(0, (cx << 4) - originX);
                int xEnd = Math.min(sizeX, ((cx + 1) << 4) - originX);
                for (int dz = zStart; dz < zEnd; dz++) {
                    int localZ = (originZ + dz) & 15;
                    int zBase = dz * sizeY * sizeX;
                    for (int dy = 0; dy < sizeY; dy++) {
                        int wy = originY + dy;
                        int yBase = zBase + dy * sizeX;
                        for (int dx = xStart; dx < xEnd; dx++) {
                            int localX = (originX + dx) & 15;
                            ids[yBase + dx] = (char) col.state(localX, wy, localZ);
                            light[yBase + dx] = (byte) ((col.skyLight(localX, wy, localZ) << 4)
                                    | col.blockLight(localX, wy, localZ));
                        }
                    }
                }
            }
        }
    }
}
