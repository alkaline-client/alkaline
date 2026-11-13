package alkaline.renderer.particle;

import java.nio.ByteBuffer;
import java.util.SplittableRandom;

/**
 * The per-frame particle path before 2026-11-06, kept as the benchmark's baseline: ParticleRenderer drew four
 * families, and for each ParticleSystem counted its particles in one pass and then interpolated, sized, mapped and
 * lit them into the stream in another, through {@code ByteBuffer.put*}. The state is a random fill of the same
 * arrays the system keeps.
 */
final class BaselineParticleFrame {
    private static final int INSTANCE_BYTES = 32;
    private final ParticleType[] types;
    private final int count;
    private final double[] x;
    private final double[] y;
    private final double[] z;
    private final double[] previousX;
    private final double[] previousY;
    private final double[] previousZ;
    private final float[] size;
    private final int[] age;
    private final int[] maxAge;
    private final int[] color;
    private final short[] type;
    private final short[] cell;
    private final int[] layer;
    private final float[] jitterU;
    private final float[] jitterV;
    private final short[] light;

    BaselineParticleFrame(int count, ParticleType[] types, long seed) {
        this.count = count;
        this.types = types;
        x = new double[count];
        y = new double[count];
        z = new double[count];
        previousX = new double[count];
        previousY = new double[count];
        previousZ = new double[count];
        size = new float[count];
        age = new int[count];
        maxAge = new int[count];
        color = new int[count];
        type = new short[count];
        cell = new short[count];
        layer = new int[count];
        jitterU = new float[count];
        jitterV = new float[count];
        light = new short[count];
        SplittableRandom random = new SplittableRandom(seed);
        for (int index = 0; index < count; index++) {
            previousX[index] = 1_000_000 + random.nextDouble() * 32;
            previousY[index] = 70 + random.nextDouble() * 8;
            previousZ[index] = -2_000_000 + random.nextDouble() * 32;
            x[index] = previousX[index] + random.nextDouble() * 0.2;
            y[index] = previousY[index] + random.nextDouble() * 0.2;
            z[index] = previousZ[index] + random.nextDouble() * 0.2;
            size[index] = 1f + random.nextFloat();
            maxAge[index] = 4 + random.nextInt(20);
            age[index] = random.nextInt(maxAge[index]);
            color[index] = random.nextInt();
            type[index] = (short) (index & 3);
            cell[index] = (short) types[index & 3].firstCell();
            layer[index] = index & 255;
            jitterU[index] = random.nextFloat() * 3f;
            jitterV[index] = random.nextFloat() * 3f;
            light[index] = (short) random.nextInt(256);
        }
    }

    /** One frame: the four families ParticleRenderer drew, each counted and then written. */
    int write(ByteBuffer target, float partialTick, double cameraX, double cameraY, double cameraZ, int[] lightmap) {
        int offset = 0;
        int written = 0;
        ParticleType.Sheet[] sheets = {ParticleType.Sheet.PARTICLES, ParticleType.Sheet.PARTICLES,
                ParticleType.Sheet.EXPLOSION, ParticleType.Sheet.BLOCKS};
        for (int family = 0; family < 4; family++) {
            int matching = count(sheets[family], family == 1);
            int done = writeInstances(target, offset, matching, partialTick, cameraX, cameraY, cameraZ,
                    sheets[family], family == 1, lightmap);
            offset += done * INSTANCE_BYTES;
            written += done;
        }
        return written;
    }

    private int count(ParticleType.Sheet sheet, boolean additive) {
        int matching = 0;
        for (int index = 0; index < count; index++) {
            ParticleType particle = types[type[index]];
            if (particle.sheet() == sheet && particle.additive() == additive) {
                matching++;
            }
        }
        return matching;
    }

    private int writeInstances(ByteBuffer target, int offset, int maxInstances, float partialTick,
                               double cameraX, double cameraY, double cameraZ, ParticleType.Sheet sheet,
                               boolean additive, int[] lightmap) {
        int written = 0;
        for (int index = 0; index < count && written < maxInstances; index++) {
            ParticleType particle = types[type[index]];
            if (particle.additive() != additive || particle.sheet() != sheet) {
                continue;
            }
            float life = (age[index] + partialTick) / maxAge[index];
            float scale = size[index] * curve(particle.sizeCurve(), life) * 0.1f;
            if (sheet == ParticleType.Sheet.BLOCKS) {
                scale *= 0.5f;
            }
            if (scale <= 0f) {
                continue;
            }
            int position = offset + written * INSTANCE_BYTES;
            target.putFloat(position, (float) (previousX[index] + (x[index] - previousX[index]) * partialTick - cameraX));
            target.putFloat(position + 4, (float) (previousY[index] + (y[index] - previousY[index]) * partialTick - cameraY));
            target.putFloat(position + 8, (float) (previousZ[index] + (z[index] - previousZ[index]) * partialTick - cameraZ));
            target.putFloat(position + 12, scale);
            float u0;
            float v0;
            float u1;
            float v1;
            if (sheet == ParticleType.Sheet.BLOCKS) {
                u0 = jitterU[index] / 4f;
                v0 = jitterV[index] / 4f;
                u1 = u0 + 0.249f;
                v1 = v0 + 0.249f;
            } else {
                int grid = sheet.grid();
                float span = 1f / grid;
                int cellIndex = cell[index];
                u0 = (cellIndex % grid) * span;
                v0 = (cellIndex / grid) * span;
                u1 = u0 + span * 0.999f;
                v1 = v0 + span * 0.999f;
            }
            target.putInt(position + 16, unorm16(u0) | unorm16(v0) << 16);
            target.putInt(position + 20, unorm16(u1) | unorm16(v1) << 16);
            int rgba = color[index];
            if (!particle.fullBright() && lightmap != null) {
                rgba = modulate(rgba, lightmap[(light[index] >> 4 & 15) * 16 + (light[index] & 15)]);
            }
            target.putInt(position + 24, rgba);
            target.putInt(position + 28, layer[index]);
            written++;
        }
        return written;
    }

    private static float curve(ParticleType.SizeCurve curve, float life) {
        return switch (curve) {
            case CONSTANT -> 1f;
            case POP_IN -> Math.min(1f, Math.max(0f, life * 32f));
            case SHRINK -> 1f - life * life * 0.5f;
            case FADE_OUT -> {
                float remaining = 1f - Math.min(1f, life);
                yield 1f - (1f - remaining) * (1f - remaining);
            }
        };
    }

    private static int modulate(int rgba, int rgb) {
        int red = (rgba & 0xFF) * (rgb >>> 16 & 0xFF) / 255;
        int green = (rgba >>> 8 & 0xFF) * (rgb >>> 8 & 0xFF) / 255;
        int blue = (rgba >>> 16 & 0xFF) * (rgb & 0xFF) / 255;
        return red | green << 8 | blue << 16 | rgba & 0xFF000000;
    }

    private static int unorm16(float value) {
        return Math.round(Math.max(0f, Math.min(1f, value)) * 65535f) & 0xFFFF;
    }
}
