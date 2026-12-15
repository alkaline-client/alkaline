package alkaline.game.worldgen;

import java.util.Random;

/** Layers of {@link SimplexNoise}, each at twice the frequency and half the amplitude of the last (1.8.9's). */
public final class SimplexOctaves {
    private final SimplexNoise[] layers;

    public SimplexOctaves(Random random, int octaves) {
        layers = new SimplexNoise[octaves];
        for (int i = 0; i < octaves; i++) {
            layers[i] = new SimplexNoise(random);
        }
    }

    /** The noise at a point: the first layer at full size, each next one at half the scale and half the weight. */
    public double sample(double x, double z) {
        double sum = 0.0;
        double frequency = 1.0;
        for (SimplexNoise layer : layers) {
            sum += layer.sample(x * frequency, z * frequency) / frequency;
            frequency /= 2.0;
        }
        return sum;
    }

    /** {@link #fill(double[], double, double, int, int, double, double, double, double)} with weights halving. */
    public double[] fill(double[] out, double x, double z, int width, int depth, double xStep, double zStep,
                         double stepGrowth) {
        return fill(out, x, z, width, depth, xStep, zStep, stepGrowth, 0.5);
    }

    /**
     * Fills a grid of {@code width} by {@code depth} samples, x fastest, into {@code out} (cleared first; null
     * allocates). Layer n's steps are the given ones scaled by {@code stepGrowth}ⁿ and {@code weightGrowth}ⁿ, and
     * its weight is 0.55 / {@code weightGrowth}ⁿ.
     */
    public double[] fill(double[] out, double x, double z, int width, int depth, double xStep, double zStep,
                         double stepGrowth, double weightGrowth) {
        double[] grid = ImprovedNoise.cleared(out, ImprovedNoise.sampleCount(width, depth, 1));
        double weight = 1.0;
        double step = 1.0;
        for (SimplexNoise layer : layers) {
            layer.add(grid, x, z, width, depth, xStep * step * weight, zStep * step * weight, 0.55 / weight);
            step *= stepGrowth;
            weight *= weightGrowth;
        }
        return grid;
    }
}
