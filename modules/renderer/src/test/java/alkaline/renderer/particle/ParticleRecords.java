package alkaline.renderer.particle;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * The vertex shader's side of {@link ParticleSystem#writeRecords} in Java ({@code particle.vert}): expands records into
 * what each quad is drawn with at a partial tick, so tests check what reaches the screen. Instances (32 bytes):
 * center xyz f32 relative to the camera, half-size f32, uv min and max unorm16x2, lit color rgba8, texture layer.
 * Particles at or below zero size, which the shader collapses to a point, are left out.
 */
final class ParticleRecords {
    static final int INSTANCE_BYTES = 32;
    static final int PARTICLES = 0;
    static final int ADDITIVE = 1;
    static final int EXPLOSION = 2;
    static final int BLOCKS = 3;

    private ParticleRecords() {
    }

    /** Expands one family's particles into {@code out} from index 0; returns the instances written. */
    static int expand(ParticleSystem system, ByteBuffer out, float partialTick, double cameraX, double cameraY,
                      double cameraZ, int family, int[] lightmap) {
        ByteBuffer records = ByteBuffer.allocateDirect(system.capacity() * ParticleSystem.RECORD_BYTES)
                .order(ByteOrder.nativeOrder());
        int[] counts = new int[ParticleSystem.FAMILIES];
        system.writeRecords(records, 0, system.capacity(), cameraX, cameraY, cameraZ, counts);
        int first = 0;
        for (int index = 0; index < family; index++) {
            first += counts[index];
        }
        int written = 0;
        for (int record = first; record < first + counts[family]; record++) {
            int at = record * ParticleSystem.RECORD_BYTES;
            int ages = records.getInt(at + 28);
            int packed = records.getInt(at + 44);
            float life = ((ages & 0xFFFF) + partialTick) / (ages >>> 16);
            float scale = records.getFloat(at + 24) * curve(packed >>> 28 & 3, life);
            if (scale <= 0f) {
                continue;
            }
            int position = written * INSTANCE_BYTES;
            for (int axis = 0; axis < 3; axis++) {
                out.putFloat(position + axis * 4,
                        records.getFloat(at + axis * 4) + records.getFloat(at + 12 + axis * 4) * partialTick);
            }
            out.putFloat(position + 12, scale);
            out.putInt(position + 16, records.getInt(at + 32));
            out.putInt(position + 20, records.getInt(at + 36));
            int rgba = records.getInt(at + 40);
            if ((packed & 1 << 30) != 0 && lightmap != null) {
                int light = packed >>> 20 & 0xFF;
                int rgb = lightmap[(light >> 4) * 16 + (light & 15)];
                int red = (rgba & 0xFF) * (rgb >>> 16 & 0xFF) / 255;
                int green = (rgba >>> 8 & 0xFF) * (rgb >>> 8 & 0xFF) / 255;
                int blue = (rgba >>> 16 & 0xFF) * (rgb & 0xFF) / 255;
                rgba = red | green << 8 | blue << 16 | rgba & 0xFF000000;
            }
            out.putInt(position + 24, rgba);
            out.putInt(position + 28, packed & 0xFFFFF);
            written++;
        }
        return written;
    }

    /** ParticleType.SizeCurve by ordinal, as the shader evaluates it. */
    private static float curve(int kind, float life) {
        return switch (kind) {
            case 1 -> Math.min(1f, Math.max(0f, life * 32f));
            case 2 -> 1f - life * life * 0.5f;
            case 3 -> {
                float remaining = 1f - Math.min(1f, life);
                yield 1f - (1f - remaining) * (1f - remaining);
            }
            default -> 1f;
        };
    }
}
