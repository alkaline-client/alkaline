package alkaline.game.worldgen;

import java.util.Random;

/**
 * One layer of two-dimensional simplex noise, matching 1.8.9's bit for bit for a given seed.
 *
 * <p>The input is skewed onto a triangular lattice; each sample sums the radial falloff (0.5 − r²)⁴ of the three
 * corners of its triangle, each weighted by a gradient picked from twelve cube-edge directions (only their x and y
 * are used), and the sum is scaled by 70. The lattice floor rounds a whole, non-positive coordinate down by one
 * more than a true floor would; 1.8.9 does the same, and the values depend on it.
 */
public final class SimplexNoise {
    private static final int[][] GRADIENTS = {
            {1, 1, 0}, {-1, 1, 0}, {1, -1, 0}, {-1, -1, 0},
            {1, 0, 1}, {-1, 0, 1}, {1, 0, -1}, {-1, 0, -1},
            {0, 1, 1}, {0, -1, 1}, {0, 1, -1}, {0, -1, -1},
    };
    private static final double SQRT_3 = Math.sqrt(3.0);
    /** Skews a point onto the lattice. */
    private static final double SKEW = 0.5 * (SQRT_3 - 1.0);
    /** Unskews a lattice point back. */
    private static final double UNSKEW = (3.0 - SQRT_3) / 6.0;

    private final int[] hash;
    private final double originX;
    private final double originZ;

    public SimplexNoise(Random random) {
        originX = random.nextDouble() * 256.0;
        originZ = random.nextDouble() * 256.0;
        random.nextDouble();  // 1.8.9 draws a third origin it never uses; the hash depends on the draw
        hash = ImprovedNoise.shuffledHash(random);
    }

    /** The noise at a point, without this layer's origin. */
    public double sample(double x, double y) {
        return 70.0 * corners(x, y);
    }

    /**
     * Adds this layer to {@code out}, a grid of {@code width} by {@code depth} samples with x fastest. Sample
     * (i, k) is taken at {@code ((x + i)·xStep, (z + k)·zStep)} past this layer's origin and multiplied by
     * {@code amplitude}.
     */
    public void add(double[] out, double x, double z, int width, int depth, double xStep, double zStep,
                    double amplitude) {
        int index = 0;
        for (int k = 0; k < depth; k++) {
            double pz = (z + k) * zStep + originZ;
            for (int i = 0; i < width; i++) {
                double px = (x + i) * xStep + originX;
                out[index++] += 70.0 * corners(px, pz) * amplitude;
            }
        }
    }

    /** The three corner contributions' sum, before the final scale. */
    private double corners(double x, double y) {
        double skew = (x + y) * SKEW;
        int cellX = lowerCell(x + skew);
        int cellY = lowerCell(y + skew);
        double unskew = (cellX + cellY) * UNSKEW;
        double x0 = x - (cellX - unskew);
        double y0 = y - (cellY - unskew);
        // The triangle: below the diagonal the middle corner is one step along x, above it one along y.
        int stepX = x0 > y0 ? 1 : 0;
        int stepY = 1 - stepX;
        double x1 = x0 - stepX + UNSKEW;
        double y1 = y0 - stepY + UNSKEW;
        double x2 = x0 - 1.0 + 2.0 * UNSKEW;
        double y2 = y0 - 1.0 + 2.0 * UNSKEW;
        int hx = cellX & 255;
        int hy = cellY & 255;
        int g0 = hash[hx + hash[hy]] % 12;
        int g1 = hash[hx + stepX + hash[hy + stepY]] % 12;
        int g2 = hash[hx + 1 + hash[hy + 1]] % 12;
        return corner(g0, x0, y0) + corner(g1, x1, y1) + corner(g2, x2, y2);
    }

    private static double corner(int gradient, double x, double y) {
        double falloff = 0.5 - x * x - y * y;
        if (falloff < 0.0) {
            return 0.0;
        }
        falloff *= falloff;
        int[] g = GRADIENTS[gradient];
        return falloff * falloff * (g[0] * x + g[1] * y);
    }

    private static int lowerCell(double value) {
        return value > 0.0 ? (int) value : (int) value - 1;
    }
}
