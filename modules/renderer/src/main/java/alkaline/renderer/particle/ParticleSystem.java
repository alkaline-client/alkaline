package alkaline.renderer.particle;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.SplittableRandom;

/**
 * Fixed-capacity particle simulation stored as parallel primitive arrays. Ticks run at Minecraft's 20 Hz with
 * vanilla EntityFX motion (gravity, drag, collision with the block below, ground friction); rendering
 * interpolates between ticks. Dead particles are swap-removed, so nothing is allocated after construction.
 *
 * <p>Vanilla keeps one {@code EntityFX} object per particle in four lists capped at 4000 each and rebuilds
 * the vertex data through the tessellator every frame. Here a live particle costs about 100 bytes of arrays and
 * its per-frame GPU cost is one 32-byte instance record expanded to a quad by the vertex shader.
 */
public final class ParticleSystem {
    /** Bytes per record written by {@link #writeRecords}. */
    public static final int RECORD_BYTES = 48;
    /**
     * Families drawn, each one instanced draw in this order: particles.png blended, particles.png additive, the
     * explosion sheet, and block debris. Other sheet and blend pairs are never drawn.
     */
    public static final int FAMILIES = 4;
    /** Pass as the color to keep the type's own tint. */
    public static final int TYPE_COLOR = 0;
    /** Full sky and block light ({@code sky << 4 | block}). */
    public static final int FULL_LIGHT = 0xFF;

    /** The world particles move in; all queries are block coordinates. */
    public interface World {
        /** Whether the block stops particles (a solid material). */
        boolean solid(int x, int y, int z);

        /** Whether the block is water (bubbles live only there). */
        boolean water(int x, int y, int z);

        /** Light as {@code sky << 4 | block}, vanilla's getCombinedLight without emission. */
        int light(int x, int y, int z);
    }

    private final int capacity;
    private final List<ParticleType> types = new ArrayList<>();
    private final SplittableRandom random;
    private final double[] x;
    private final double[] y;
    private final double[] z;
    private final double[] previousX;
    private final double[] previousY;
    private final double[] previousZ;
    private final float[] velocityX;
    private final float[] velocityY;
    private final float[] velocityZ;
    private final float[] size;
    private final int[] age;
    private final int[] maxAge;
    private final int[] color;
    private final short[] type;
    private final short[] cell;
    /** Texture corners as the records carry them (unorm16 u | v << 16), kept current as the cell changes. */
    private final int[] uvMin;
    private final int[] uvMax;
    /** The family each particle draws in (-1 for none), and its record's last word without the light. */
    private final byte[] family;
    private final int[] recordBits;
    private final float[] jitterU;
    private final float[] jitterV;
    private final short[] light;
    private final boolean[] grounded;
    private int count;
    private int limit;
    private World world;
    private final int[] recordNext = new int[FAMILIES];
    private final int[] recordEnd = new int[FAMILIES];
    /** Bumped whenever anything a record holds may have changed (spawns, ticks, clears). */
    private long generation;

    public ParticleSystem(int capacity, long seed) {
        if (capacity < 1 || capacity > 1 << 20) {
            throw new IllegalArgumentException("Particle capacity must be between 1 and 1048576.");
        }
        this.capacity = capacity;
        this.limit = capacity;
        random = new SplittableRandom(seed);
        x = new double[capacity];
        y = new double[capacity];
        z = new double[capacity];
        previousX = new double[capacity];
        previousY = new double[capacity];
        previousZ = new double[capacity];
        velocityX = new float[capacity];
        velocityY = new float[capacity];
        velocityZ = new float[capacity];
        size = new float[capacity];
        age = new int[capacity];
        maxAge = new int[capacity];
        color = new int[capacity];
        type = new short[capacity];
        cell = new short[capacity];
        uvMin = new int[capacity];
        uvMax = new int[capacity];
        family = new byte[capacity];
        recordBits = new int[capacity];
        jitterU = new float[capacity];
        jitterV = new float[capacity];
        light = new short[capacity];
        grounded = new boolean[capacity];
    }

    public int count() {
        return count;
    }

    public int capacity() {
        return capacity;
    }

    /** Caps live particles at or below capacity (a user setting); excess particles expire naturally. */
    public void limit(int value) {
        limit = Math.max(0, Math.min(capacity, value));
    }

    /** The world particles collide with and take light from; null for none (full light, no collision). */
    public void world(World value) {
        world = value;
    }

    public void clear() {
        count = 0;
        generation++;
    }

    /** Changes whenever {@link #writeRecords} would write something different; equal values mean equal records. */
    public long generation() {
        return generation;
    }

    /** The random source effects use for their own spawn patterns, so a seeded system stays reproducible. */
    public SplittableRandom random() {
        return random;
    }

    public boolean spawn(ParticleType particle, double px, double py, double pz, double vx, double vy, double vz) {
        return spawn(particle, px, py, pz, vx, vy, vz, TYPE_COLOR, 0);
    }

    /**
     * Spawns one particle. The velocity becomes motion as the type's {@link ParticleType#launch()} says.
     *
     * @param argb a color replacing the type's tint and gray (redstone, spells, notes), or {@link #TYPE_COLOR}
     * @param textureLayer the block texture layer, for {@link ParticleType.Sheet#BLOCKS} particles
     * @return false when the live limit is reached (vanilla drops the oldest instead; dropping new particles
     *     keeps the cost bounded without shifting arrays)
     */
    public boolean spawn(ParticleType particle, double px, double py, double pz, double vx, double vy, double vz,
                         int argb, int textureLayer) {
        Objects.requireNonNull(particle, "particle");
        if (count >= limit) {
            return false;
        }
        int index = count++;
        generation++;
        x[index] = previousX[index] = px;
        y[index] = previousY[index] = py;
        z[index] = previousZ[index] = pz;
        double mx = vx;
        double my = vy;
        double mz = vz;
        switch (particle.launch()) {
            case GIVEN -> {
                mx *= particle.velocityScale();
                my *= particle.velocityScale();
                mz *= particle.velocityScale();
            }
            case SPREAD -> {
                double jx = vx + (random.nextDouble() * 2.0 - 1.0) * 0.4;
                double jy = vy + (random.nextDouble() * 2.0 - 1.0) * 0.4;
                double jz = vz + (random.nextDouble() * 2.0 - 1.0) * 0.4;
                double speed = (random.nextDouble() + random.nextDouble() + 1.0) * 0.15;
                double length = Math.sqrt(jx * jx + jy * jy + jz * jz);
                if (length > 1e-9) {
                    double factor = speed * 0.4 / length;
                    jx *= factor;
                    jy = jy * factor + 0.1;
                    jz *= factor;
                }
                mx = jx * particle.velocityScale();
                my = jy * particle.velocityScale();
                mz = jz * particle.velocityScale();
            }
            case SPREAD_ADD -> {
                double jx = (random.nextDouble() * 2.0 - 1.0) * 0.4;
                double jy = (random.nextDouble() * 2.0 - 1.0) * 0.4;
                double jz = (random.nextDouble() * 2.0 - 1.0) * 0.4;
                double speed = (random.nextDouble() + random.nextDouble() + 1.0) * 0.15;
                double length = Math.sqrt(jx * jx + jy * jy + jz * jz);
                if (length > 1e-9) {
                    double factor = speed * 0.4 / length;
                    jx *= factor;
                    jy = jy * factor + 0.1;
                    jz *= factor;
                }
                mx = jx * particle.velocityScale() + vx * particle.inherit();
                my = jy * particle.velocityScale() + vy * particle.inherit();
                mz = jz * particle.velocityScale() + vz * particle.inherit();
            }
        }
        velocityX[index] = (float) mx;
        velocityY[index] = (float) my;
        velocityZ[index] = (float) mz;
        // EntityFX base size (random * 0.5 + 0.5) * 2, times the type's own range.
        float base = (random.nextFloat() * 0.5f + 0.5f) * 2f;
        size[index] = base * (particle.scaleMin() + random.nextFloat() * (particle.scaleMax() - particle.scaleMin()));
        age[index] = 0;
        maxAge[index] = Math.max(1, (int) (particle.lifeBase()
                / (random.nextFloat() * particle.lifeRandom() + particle.lifeMin())) + particle.lifeExtra());
        float gray = particle.grayMin() + random.nextFloat() * (particle.grayMax() - particle.grayMin());
        color[index] = argb != TYPE_COLOR ? rgba(argb) : shade(particle.tint(), gray);
        type[index] = (short) typeIndex(particle);
        cell[index] = (short) (particle.frames() == ParticleType.Frames.RANDOM
                ? particle.firstCell() + random.nextInt(particle.cellCount()) : particle.firstCell());
        jitterU[index] = random.nextFloat() * 3f;
        jitterV[index] = random.nextFloat() * 3f;
        mapCell(index, particle);
        family[index] = (byte) family(particle);
        recordBits[index] = (textureLayer & 0xFFFFF) | particle.sizeCurve().ordinal() << 28
                | (particle.fullBright() ? 0 : 1 << 30);
        light[index] = (short) sampleLight(px, py, pz);
        grounded[index] = false;
        return true;
    }

    /**
     * EntityFX.multiplyVelocity and multipleParticleScaleBy on the particle just spawned: the motion is scaled
     * about the 0.1 upward launch and the size scaled (block hit debris uses 0.2 and 0.6). Does nothing when the
     * last spawn was dropped.
     */
    public void shrinkLast(float velocity, float scale) {
        if (count == 0) {
            return;
        }
        int index = count - 1;
        generation++;
        velocityX[index] *= velocity;
        velocityY[index] = (velocityY[index] - 0.1f) * velocity + 0.1f;
        velocityZ[index] *= velocity;
        size[index] *= scale;
    }

    /**
     * Advances every particle by one 20 Hz tick.
     */
    public void tick() {
        if (count > 0) {
            generation++;
        }
        int index = 0;
        while (index < count) {
            ParticleType particle = types.get(type[index]);
            previousX[index] = x[index];
            previousY[index] = y[index];
            previousZ[index] = z[index];
            if (age[index]++ >= maxAge[index]) {
                removeAt(index);
                continue;
            }
            velocityY[index] -= particle.gravity();
            double nextY = y[index] + velocityY[index];
            x[index] += velocityX[index];
            z[index] += velocityZ[index];
            grounded[index] = false;
            if (world != null && particle.collides() && velocityY[index] < 0f) {
                int bx = (int) Math.floor(x[index]);
                int by = (int) Math.floor(nextY);
                int bz = (int) Math.floor(z[index]);
                if (world.solid(bx, by, bz) && !world.solid(bx, by + 1, bz) && y[index] >= by + 1) {
                    nextY = by + 1;
                    velocityY[index] = 0f;
                    grounded[index] = true;
                }
            }
            y[index] = nextY;
            velocityX[index] *= particle.drag();
            velocityY[index] *= particle.drag();
            velocityZ[index] *= particle.drag();
            if (grounded[index]) {
                velocityX[index] *= 0.7f;
                velocityZ[index] *= 0.7f;
                if (particle.groundDeath() > 0f && random.nextFloat() < particle.groundDeath()) {
                    removeAt(index);
                    continue;
                }
            }
            if (particle.needsWater() && world != null && !world.water((int) Math.floor(x[index]),
                    (int) Math.floor(y[index]), (int) Math.floor(z[index]))) {
                removeAt(index);
                continue;
            }
            if (particle.frames() == ParticleType.Frames.AGE_REVERSED) {
                int frame = particle.cellCount() - 1 - age[index] * particle.cellCount() / maxAge[index];
                cell[index] = (short) (particle.firstCell() + Math.max(0, frame));
                mapCell(index, particle);
            } else if (particle.frames() == ParticleType.Frames.AGE) {
                int frame = Math.min(particle.cellCount() - 1, age[index] * particle.cellCount() / maxAge[index]);
                cell[index] = (short) (particle.firstCell() + frame);
                mapCell(index, particle);
            }
            if (!particle.fullBright()) {
                light[index] = (short) sampleLight(x[index], y[index], z[index]);
            }
            index++;
        }
    }

    private int sampleLight(double px, double py, double pz) {
        return world == null ? FULL_LIGHT
                : world.light((int) Math.floor(px), (int) Math.floor(py), (int) Math.floor(pz));
    }

    /**
     * The family a type draws in (see {@link #FAMILIES}), or -1 when it is never drawn.
     */
    private static int family(ParticleType particle) {
        return switch (particle.sheet()) {
            case PARTICLES -> particle.additive() ? 1 : 0;
            case EXPLOSION -> particle.additive() ? -1 : 2;
            case BLOCKS -> particle.additive() ? -1 : 3;
        };
    }

    /**
     * Writes every drawn particle as a record the vertex shader interpolates and lights itself, grouped by family,
     * so a frame needs no per-particle work: rebuild only when {@link #generation} changes, and otherwise copy the
     * same bytes again. Positions are relative to {@code origin}, a point near the camera, to keep float precision far
     * from 0,0,0; the shader adds the origin's offset from the frame's camera.
     *
     * <p>Record ({@value #RECORD_BYTES} bytes): previous position xyz f32, motion to the current position xyz
     * f32, size f32 (the type's scale times 0.1, halved for block debris), age u16 and lifetime u16, uv min and
     * max unorm16x2, color rgba8 before light, then one word: texture layer (20 bits), light {@code sky << 4 |
     * block} (8 bits), size curve (2 bits) and whether the lightmap applies (bit 30).
     *
     * @param target       direct buffer receiving the records from {@code offset}
     * @param familyCounts receives the number of records of each family, written one family after another
     * @return records written, at most {@code maxRecords}
     */
    public int writeRecords(ByteBuffer target, int offset, int maxRecords, double originX, double originY,
                            double originZ, int[] familyCounts) {
        if (!target.isDirect() || familyCounts.length < FAMILIES) {
            throw new IllegalArgumentException("Records need a direct buffer and a count per family.");
        }
        java.util.Arrays.fill(familyCounts, 0, FAMILIES, 0);
        for (int index = 0; index < count; index++) {
            int drawn = family[index];
            if (drawn >= 0) {
                familyCounts[drawn]++;
            }
        }
        int room = Math.max(0, Math.min(maxRecords, (target.capacity() - offset) / RECORD_BYTES));
        int[] next = recordNext;
        int[] end = recordEnd;
        int total = 0;
        for (int family = 0; family < FAMILIES; family++) {
            familyCounts[family] = Math.min(familyCounts[family], room - total);
            next[family] = total;
            total += familyCounts[family];
        }
        for (int family = 0; family < FAMILIES; family++) {
            end[family] = next[family] + familyCounts[family];
        }
        long base = org.lwjgl.system.MemoryUtil.memAddress(target) + offset;
        for (int index = 0; index < count; index++) {
            int drawn = family[index];
            if (drawn < 0 || next[drawn] == end[drawn]) {
                continue;
            }
            long at = base + (long) next[drawn]++ * RECORD_BYTES;
            float fromX = (float) (previousX[index] - originX);
            float fromY = (float) (previousY[index] - originY);
            float fromZ = (float) (previousZ[index] - originZ);
            org.lwjgl.system.MemoryUtil.memPutFloat(at, fromX);
            org.lwjgl.system.MemoryUtil.memPutFloat(at + 4, fromY);
            org.lwjgl.system.MemoryUtil.memPutFloat(at + 8, fromZ);
            org.lwjgl.system.MemoryUtil.memPutFloat(at + 12, (float) (x[index] - previousX[index]));
            org.lwjgl.system.MemoryUtil.memPutFloat(at + 16, (float) (y[index] - previousY[index]));
            org.lwjgl.system.MemoryUtil.memPutFloat(at + 20, (float) (z[index] - previousZ[index]));
            float scale = size[index] * 0.1f;
            if (drawn == 3) {
                scale *= 0.5f; // EntityDiggingFX halves particleScale.
            }
            org.lwjgl.system.MemoryUtil.memPutFloat(at + 24, scale);
            org.lwjgl.system.MemoryUtil.memPutInt(at + 28, Math.min(age[index], 0xFFFF) | Math.min(maxAge[index], 0xFFFF) << 16);
            org.lwjgl.system.MemoryUtil.memPutInt(at + 32, uvMin[index]);
            org.lwjgl.system.MemoryUtil.memPutInt(at + 36, uvMax[index]);
            org.lwjgl.system.MemoryUtil.memPutInt(at + 40, color[index]);
            org.lwjgl.system.MemoryUtil.memPutInt(at + 44, recordBits[index] | (light[index] & 0xFF) << 20);
        }
        return total;
    }

    private void removeAt(int index) {
        int last = --count;
        if (index == last) {
            return;
        }
        x[index] = x[last];
        y[index] = y[last];
        z[index] = z[last];
        previousX[index] = previousX[last];
        previousY[index] = previousY[last];
        previousZ[index] = previousZ[last];
        velocityX[index] = velocityX[last];
        velocityY[index] = velocityY[last];
        velocityZ[index] = velocityZ[last];
        size[index] = size[last];
        age[index] = age[last];
        maxAge[index] = maxAge[last];
        color[index] = color[last];
        type[index] = type[last];
        cell[index] = cell[last];
        jitterU[index] = jitterU[last];
        jitterV[index] = jitterV[last];
        uvMin[index] = uvMin[last];
        uvMax[index] = uvMax[last];
        family[index] = family[last];
        recordBits[index] = recordBits[last];
        light[index] = light[last];
        grounded[index] = grounded[last];
    }

    private int typeIndex(ParticleType particle) {
        for (int index = 0; index < types.size(); index++) {
            if (types.get(index) == particle) {
                return index;
            }
        }
        if (types.size() == Short.MAX_VALUE) {
            throw new IllegalStateException("Too many particle types.");
        }
        types.add(particle);
        return types.size() - 1;
    }

    /** ARGB tint scaled by gray, packed as little-endian RGBA8. */
    private static int shade(int argb, float gray) {
        int red = Math.round(((argb >>> 16) & 0xFF) * gray);
        int green = Math.round(((argb >>> 8) & 0xFF) * gray);
        int blue = Math.round((argb & 0xFF) * gray);
        return red | green << 8 | blue << 16 | (argb >>> 24) << 24;
    }

    private static int rgba(int argb) {
        return (argb >>> 16 & 0xFF) | (argb & 0xFF00) | (argb & 0xFF) << 16 | (argb >>> 24) << 24;
    }

    /** Maps particle {@code index}'s current cell (or, for block debris, its random quarter) to {@link #uvMin}/{@link #uvMax}. */
    private void mapCell(int index, ParticleType particle) {
        float u0;
        float v0;
        float u1;
        float v1;
        if (particle.sheet() == ParticleType.Sheet.BLOCKS) {
            // A quarter of the block texture at the particle's random offset.
            u0 = jitterU[index] / 4f;
            v0 = jitterV[index] / 4f;
            u1 = u0 + 0.249f;
            v1 = v0 + 0.249f;
        } else {
            int grid = particle.sheet().grid();
            float span = 1f / grid;
            int cellIndex = cell[index];
            u0 = (cellIndex % grid) * span;
            v0 = (cellIndex / grid) * span;
            u1 = u0 + span * 0.999f;
            v1 = v0 + span * 0.999f;
        }
        uvMin[index] = unorm16(u0) | unorm16(v0) << 16;
        uvMax[index] = unorm16(u1) | unorm16(v1) << 16;
    }

    private static int unorm16(float value) {
        return Math.round(Math.max(0f, Math.min(1f, value)) * 65535f) & 0xFFFF;
    }
}
