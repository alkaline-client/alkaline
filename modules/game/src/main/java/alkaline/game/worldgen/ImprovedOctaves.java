package alkaline.game.worldgen;

import java.util.Random;

/**
 * Layers of {@link ImprovedNoise}, each at twice the frequency of the last and contributing twice as much
 * (1.8.9's terrain density octaves, which sum rather than attenuate).
 */
public final class ImprovedOctaves {
    /** Lattice coordinates wrap at this period before sampling so large offsets keep double precision. */
    private static final long WRAP = 1L << 24;

    private final ImprovedNoise[] layers;

    public ImprovedOctaves(Random random, int octaves) {
        layers = new ImprovedNoise[octaves];
        for (int i = 0; i < octaves; i++) {
            layers[i] = new ImprovedNoise(random);
        }
    }

    /**
     * Fills a grid of {@code width} by {@code height} by {@code depth} samples into {@code out} (cleared first;
     * null allocates), ordered as {@link ImprovedNoise#add} orders them. The grid starts at the given whole
     * coordinates and advances by the given steps; layer n samples at 2⁻ⁿ of the frequency and weighs 2ⁿ.
     */
    public double[] fill(double[] out, int x, int y, int z, int width, int height, int depth,
                         double xStep, double yStep, double zStep) {
        double[] grid = ImprovedNoise.cleared(out, ImprovedNoise.sampleCount(width, height, depth));
        double frequency = 1.0;
        for (ImprovedNoise layer : layers) {
            double px = wrap((double) x * frequency * xStep);
            double py = (double) y * frequency * yStep;
            double pz = wrap((double) z * frequency * zStep);
            layer.add(grid, px, py, pz, width, height, depth,
                    xStep * frequency, yStep * frequency, zStep * frequency, frequency);
            frequency /= 2.0;
        }
        return grid;
    }

    /** A single-layer grid (y fixed at 10, one sample high), as 1.8.9 samples its two-dimensional octaves. */
    public double[] fill(double[] out, int x, int z, int width, int depth, double xStep, double zStep) {
        return fill(out, x, 10, z, width, 1, depth, xStep, 1.0, zStep);
    }

    /** The coordinate with its whole part reduced modulo {@link #WRAP} (keeping its sign) and its fraction kept. */
    private static double wrap(double value) {
        long whole = (long) value;
        if (value < whole) {
            whole--;
        }
        return value - whole + whole % WRAP;
    }
}
