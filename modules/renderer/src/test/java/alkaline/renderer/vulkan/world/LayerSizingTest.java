package alkaline.renderer.vulkan.world;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import alkaline.renderer.image.RgbaImage;
import org.junit.jupiter.api.Test;

class LayerSizingTest {
    private static RgbaImage gradient(int size) {
        byte[] pixels = new byte[size * size * 4];
        for (int y = 0; y < size; y++) {
            for (int x = 0; x < size; x++) {
                int offset = (y * size + x) * 4;
                pixels[offset] = (byte) x;
                pixels[offset + 1] = (byte) y;
                pixels[offset + 2] = (byte) (x ^ y);
                pixels[offset + 3] = (byte) 0xFF;
            }
        }
        return new RgbaImage(size, size, pixels);
    }

    private static int texel(RgbaImage image, int x, int y, int channel) {
        return image.copyPixels()[(y * image.width() + x) * 4 + channel] & 0xFF;
    }

    @Test
    void vanillaSizesKeepTheirLargestArt() {
        assertEquals(16, LayerSizing.layerSize(new int[]{16, 16}, 500));
        assertEquals(32, LayerSizing.layerSize(new int[]{16, 32, 16}, 500));
        assertEquals(16, LayerSizing.layerSize(new int[0], 1));
    }

    /** Review finding B1: 48 px art beside vanilla's 32 px flow once read past the source array. */
    @Test
    void unevenSizesUseACommonMultiple() {
        assertEquals(96, LayerSizing.layerSize(new int[]{16, 32, 48}, 500));
        assertEquals(48, LayerSizing.layerSize(new int[]{16, 24, 48}, 500));
        RgbaImage flow = LayerSizing.resample(gradient(32), 96);
        assertEquals(96, flow.width());
        assertEquals(31, texel(flow, 95, 0, 0)); // the last source texel fills the last three
        assertEquals(10, texel(flow, 30, 0, 0));
    }

    @Test
    void nonIntegerRatiosResampleToTheNearestTexel() {
        RgbaImage image = LayerSizing.resample(gradient(32), 48);
        assertEquals(48, image.width());
        assertEquals(0, texel(image, 0, 0, 0));
        assertEquals(31, texel(image, 47, 47, 0));
        assertEquals(31, texel(image, 47, 47, 1));
    }

    /** Review finding S1: one 4096 px texture must not make every layer 64 MiB. */
    @Test
    void oversizedArtIsCappedAndArraysStayWithinBudget() {
        assertEquals(LayerSizing.MAX_LAYER_SIZE, LayerSizing.layerSize(new int[]{16, 4096}, 10));
        int size = LayerSizing.layerSize(new int[]{16, 512}, 2048);
        assertTrue(LayerSizing.arrayBytes(size, 2048) <= LayerSizing.ARRAY_BUDGET_BYTES, "size " + size);
        assertEquals(128, size);
        // A common multiple that would break the budget falls back to the largest art (resampled), then shrinks.
        assertEquals(LayerSizing.MAX_LAYER_SIZE, LayerSizing.layerSize(new int[]{48, 512}, 64));
        assertEquals(16, LayerSizing.layerSize(new int[]{512}, 1 << 20));
    }

    @Test
    void wholeDownscalesAverageBlocks() {
        RgbaImage image = LayerSizing.resample(gradient(64), 16);
        assertEquals(16, image.width());
        // Texels 0..3 of red average to 1.5, rounded to 2.
        assertEquals(2, texel(image, 0, 0, 0));
        assertEquals(255, texel(image, 5, 5, 3));
    }

    @Test
    void sameSizeIsUnchanged() {
        RgbaImage image = gradient(16);
        assertSame(image, LayerSizing.resample(image, 16));
        // Up by two and back down by two returns the original exactly.
        assertArrayEquals(image.copyPixels(), LayerSizing.resample(LayerSizing.resample(image, 32), 16).copyPixels());
    }
}
