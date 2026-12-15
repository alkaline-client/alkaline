package alkaline.renderer.vulkan.world;

import alkaline.renderer.image.RgbaImage;

/**
 * The shared layer size of a block texture array, and resampling of square block art to it.
 *
 * <p>Every layer of an array has one size. Resource packs mix sizes (a pack layered over vanilla keeps vanilla's
 * 16 px art next to its own, and water and lava flow are 32 px), and a server's pack is untrusted: one 4096 px
 * texture must not make several hundred layers 64 MiB each. So the size is bounded twice: no layer is larger than
 * {@link #MAX_LAYER_SIZE}, and the whole array with its mip chain stays within {@link #ARRAY_BUDGET_BYTES}.
 * Within those bounds the size is the least common multiple of the art sizes, so every texture scales by whole
 * texels and samples exactly as it would at its own size; past them, art is resampled to the nearest texel.
 */
final class LayerSizing {
    /** No layer is larger than this; bigger art is reduced as it loads. */
    static final int MAX_LAYER_SIZE = 512;
    /** GPU memory one block texture array may take, mip chain included; the layer size shrinks to fit. */
    static final long ARRAY_BUDGET_BYTES = 256L << 20;
    /** Layers are never smaller than vanilla's art. */
    static final int MIN_LAYER_SIZE = 16;

    private LayerSizing() {
    }

    /**
     * The layer size for an array of {@code layers} layers whose art has these widths (frames are square).
     */
    static int layerSize(int[] widths, int layers) {
        int largest = MIN_LAYER_SIZE;
        long common = MIN_LAYER_SIZE;
        for (int width : widths) {
            if (width <= 0) {
                throw new IllegalArgumentException("Texture width " + width);
            }
            largest = Math.max(largest, width);
            if (common <= MAX_LAYER_SIZE) {
                common = common / gcd(common, width) * width;
            }
        }
        int size = common <= MAX_LAYER_SIZE && fits(common, layers) ? (int) common : Math.min(largest, MAX_LAYER_SIZE);
        while (size > MIN_LAYER_SIZE && !fits(size, layers)) {
            size = Math.max(MIN_LAYER_SIZE, size / 2);
        }
        return size;
    }

    /** Bytes of an array of {@code layers} square RGBA8 layers with a full mip chain (4/3 of level zero, rounded up). */
    static long arrayBytes(long size, int layers) {
        return (size * size * 4 * layers * 4 + 2) / 3;
    }

    private static boolean fits(long size, int layers) {
        return arrayBytes(size, Math.max(1, layers)) <= ARRAY_BUDGET_BYTES;
    }

    private static long gcd(long a, long b) {
        while (b != 0) {
            long next = a % b;
            a = b;
            b = next;
        }
        return a;
    }

    /**
     * Square art at {@code size}: unchanged at its own size; repeated by whole texels when {@code size} is a
     * multiple; averaged over whole blocks when its size is a multiple of {@code size}; otherwise the nearest
     * texel to each target texel's center.
     */
    static RgbaImage resample(RgbaImage image, int size) {
        int width = image.width();
        if (image.height() != width) {
            throw new IllegalArgumentException("Block texture frames are square, not " + width + "x" + image.height());
        }
        if (width == size) {
            return image;
        }
        byte[] source = image.copyPixels();
        byte[] target = new byte[size * size * 4];
        if (size % width == 0) {
            int factor = size / width;
            int row = size * 4;
            for (int y = 0; y < width; y++) {
                // Widen one source row, then repeat it factor times.
                int first = y * factor * row;
                for (int x = 0; x < size; x++) {
                    System.arraycopy(source, (y * width + x / factor) * 4, target, first + x * 4, 4);
                }
                for (int copy = 1; copy < factor; copy++) {
                    System.arraycopy(target, first, target, first + copy * row, row);
                }
            }
        } else if (width % size == 0) {
            int factor = width / size;
            int count = factor * factor;
            for (int y = 0; y < size; y++) {
                for (int x = 0; x < size; x++) {
                    int r = 0, g = 0, b = 0, a = 0;
                    for (int dy = 0; dy < factor; dy++) {
                        int offset = ((y * factor + dy) * width + x * factor) * 4;
                        for (int dx = 0; dx < factor; dx++, offset += 4) {
                            r += source[offset] & 0xFF;
                            g += source[offset + 1] & 0xFF;
                            b += source[offset + 2] & 0xFF;
                            a += source[offset + 3] & 0xFF;
                        }
                    }
                    int out = (y * size + x) * 4;
                    target[out] = (byte) ((r + count / 2) / count);
                    target[out + 1] = (byte) ((g + count / 2) / count);
                    target[out + 2] = (byte) ((b + count / 2) / count);
                    target[out + 3] = (byte) ((a + count / 2) / count);
                }
            }
        } else {
            int[] column = new int[size];
            for (int x = 0; x < size; x++) {
                column[x] = (int) ((2L * x + 1) * width / (2L * size));
            }
            for (int y = 0; y < size; y++) {
                int sourceRow = column[y] * width;
                for (int x = 0; x < size; x++) {
                    System.arraycopy(source, (sourceRow + column[x]) * 4, target, (y * size + x) * 4, 4);
                }
            }
        }
        return new RgbaImage(size, size, target);
    }
}
