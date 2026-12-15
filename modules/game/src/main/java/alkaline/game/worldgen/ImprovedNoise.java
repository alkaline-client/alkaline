package alkaline.game.worldgen;

import java.util.Arrays;
import java.util.Random;

/**
 * One layer of Ken Perlin's improved gradient noise (2002), sampled on regular grids the way 1.8.9's terrain
 * generator samples it, so a seed yields the same values bit for bit.
 *
 * <p>Two of 1.8.9's quirks are part of that contract and are kept on purpose. A three-dimensional grid reuses
 * the gradients of a column's previous sample while the sample stays in the same lattice cell along y, even though
 * the y offset inside the cell has moved (the column cache never compares the offset). A single-layer grid ignores
 * the y origin and the y lattice coordinate, so it is a slice through hash row zero.
 */
public final class ImprovedNoise {
    /** Gradient directions by hash: the twelve cube-edge midpoints, four of them repeated to make sixteen. */
    private static final double[] GRADIENT_X = {1, -1, 1, -1, 1, -1, 1, -1, 0, 0, 0, 0, 1, 0, -1, 0};
    private static final double[] GRADIENT_Y = {1, 1, -1, -1, 0, 0, 0, 0, 1, -1, 1, -1, 1, -1, 1, -1};
    private static final double[] GRADIENT_Z = {0, 0, 0, 0, 1, 1, -1, -1, 1, 1, -1, -1, 0, 1, 0, -1};

    /** The shuffled lattice hash, doubled so a lookup of an index plus one needs no wrap. */
    private final int[] hash;
    private final double originX;
    private final double originY;
    private final double originZ;

    public ImprovedNoise(Random random) {
        originX = random.nextDouble() * 256.0;
        originY = random.nextDouble() * 256.0;
        originZ = random.nextDouble() * 256.0;
        hash = shuffledHash(random);
    }

    /**
     * The permutation both noise kinds hash lattice points with: 0..255 shuffled by a forward Fisher–Yates pass
     * that draws from {@code random} once per entry, then repeated once.
     */
    static int[] shuffledHash(Random random) {
        int[] table = new int[512];
        for (int i = 0; i < 256; i++) {
            table[i] = i;
        }
        for (int i = 0; i < 256; i++) {
            int pick = random.nextInt(256 - i) + i;
            int swapped = table[i];
            table[i] = table[pick];
            table[pick] = swapped;
            table[i + 256] = table[i];
        }
        return table;
    }

    /**
     * Adds this layer to {@code out}, a grid of {@code width} by {@code height} by {@code depth} samples stored x,
     * then z, then y fastest. Sample (i, j, k) is taken at the origin plus {@code (x + i·xStep, y + j·yStep,
     * z + k·zStep)}, and its value is divided by {@code amplitude}.
     */
    public void add(double[] out, double x, double y, double z, int width, int height, int depth,
                    double xStep, double yStep, double zStep, double amplitude) {
        if (height == 1) {
            addSlice(out, x, z, width, depth, xStep, zStep, amplitude);
            return;
        }
        double scale = 1.0 / amplitude;
        int index = 0;
        int cachedCell = -1;
        double nearLow = 0, nearHigh = 0, farLow = 0, farHigh = 0;
        for (int i = 0; i < width; i++) {
            double px = x + i * xStep + originX;
            int cellX = floor(px);
            int hx = cellX & 255;
            double fx = px - cellX;
            double ux = fade(fx);
            for (int k = 0; k < depth; k++) {
                double pz = z + k * zStep + originZ;
                int cellZ = floor(pz);
                int hz = cellZ & 255;
                double fz = pz - cellZ;
                double uz = fade(fz);
                for (int j = 0; j < height; j++) {
                    double py = y + j * yStep + originY;
                    int cellY = floor(py);
                    int hy = cellY & 255;
                    double fy = py - cellY;
                    double uy = fade(fy);
                    if (j == 0 || hy != cachedCell) {
                        cachedCell = hy;
                        int a = hash[hx] + hy;
                        int aa = hash[a] + hz;
                        int ab = hash[a + 1] + hz;
                        int b = hash[hx + 1] + hy;
                        int ba = hash[b] + hz;
                        int bb = hash[b + 1] + hz;
                        nearLow = lerp(ux, gradient(hash[aa], fx, fy, fz), gradient(hash[ba], fx - 1, fy, fz));
                        nearHigh = lerp(ux, gradient(hash[ab], fx, fy - 1, fz), gradient(hash[bb], fx - 1, fy - 1, fz));
                        farLow = lerp(ux, gradient(hash[aa + 1], fx, fy, fz - 1),
                                gradient(hash[ba + 1], fx - 1, fy, fz - 1));
                        farHigh = lerp(ux, gradient(hash[ab + 1], fx, fy - 1, fz - 1),
                                gradient(hash[bb + 1], fx - 1, fy - 1, fz - 1));
                    }
                    double near = lerp(uy, nearLow, nearHigh);
                    double far = lerp(uy, farLow, farHigh);
                    out[index++] += lerp(uz, near, far) * scale;
                }
            }
        }
    }

    private void addSlice(double[] out, double x, double z, int width, int depth, double xStep, double zStep,
                          double amplitude) {
        double scale = 1.0 / amplitude;
        int index = 0;
        for (int i = 0; i < width; i++) {
            double px = x + i * xStep + originX;
            int cellX = floor(px);
            int hx = cellX & 255;
            double fx = px - cellX;
            double ux = fade(fx);
            for (int k = 0; k < depth; k++) {
                double pz = z + k * zStep + originZ;
                int cellZ = floor(pz);
                int hz = cellZ & 255;
                double fz = pz - cellZ;
                double uz = fade(fz);
                int aa = hash[hash[hx]] + hz;
                int ba = hash[hash[hx + 1]] + hz;
                double near = lerp(ux, flatGradient(hash[aa], fx, fz), gradient(hash[ba], fx - 1, 0, fz));
                double far = lerp(ux, gradient(hash[aa + 1], fx, 0, fz - 1), gradient(hash[ba + 1], fx - 1, 0, fz - 1));
                out[index++] += lerp(uz, near, far) * scale;
            }
        }
    }

    /** Clears {@code out} (or allocates it) for a grid of {@code count} samples. */
    static double[] cleared(double[] out, int count) {
        if (out == null) {
            return new double[count];
        }
        if (out.length < count) {
            throw new IllegalArgumentException("Noise output needs at least " + count + " elements, not " + out.length);
        }
        Arrays.fill(out, 0.0);
        return out;
    }

    /** {@code a · b · c} for grid dimensions, rejecting negative or overflowing sizes. */
    static int sampleCount(int a, int b, int c) {
        if (a < 0 || b < 0 || c < 0) {
            throw new IllegalArgumentException("Negative noise grid " + a + "x" + b + "x" + c);
        }
        try {
            return Math.multiplyExact(Math.multiplyExact(a, b), c);
        } catch (ArithmeticException overflow) {
            throw new IllegalArgumentException("Noise grid " + a + "x" + b + "x" + c + " is too large", overflow);
        }
    }

    private static int floor(double value) {
        int truncated = (int) value;
        return value < truncated ? truncated - 1 : truncated;
    }

    /** Perlin's quintic ease, 6t⁵ − 15t⁴ + 10t³, in the evaluation order the reference values depend on. */
    private static double fade(double t) {
        return t * t * t * (t * (t * 6.0 - 15.0) + 10.0);
    }

    private static double lerp(double t, double from, double to) {
        return from + t * (to - from);
    }

    private static double gradient(int hashed, double x, double y, double z) {
        int h = hashed & 15;
        return GRADIENT_X[h] * x + GRADIENT_Y[h] * y + GRADIENT_Z[h] * z;
    }

    /** The x and z terms of {@link #gradient} alone, which 1.8.9 uses for one corner of a slice. */
    private static double flatGradient(int hashed, double x, double z) {
        int h = hashed & 15;
        return GRADIENT_X[h] * x + GRADIENT_Z[h] * z;
    }
}
