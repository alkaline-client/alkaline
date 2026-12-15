package alkaline.renderer.vulkan.world;

import static org.junit.jupiter.api.Assertions.assertEquals;

import alkaline.renderer.asset.AssetSource;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.util.List;
import java.util.Map;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.Test;

/** Review finding B1: a pack whose art does not divide evenly into the largest texture once crashed loading. */
class LoadTexturesTest {
    private static byte[] png(int size) {
        BufferedImage image = new BufferedImage(size, size, BufferedImage.TYPE_INT_ARGB);
        for (int y = 0; y < size; y++) {
            for (int x = 0; x < size; x++) {
                image.setRGB(x, y, 0xFF000000 | x << 16 | y << 8);
            }
        }
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try {
            ImageIO.write(image, "png", bytes);
        } catch (IOException impossible) {
            throw new UncheckedIOException(impossible);
        }
        return bytes.toByteArray();
    }

    private static AssetSource pack(Map<String, byte[]> files) {
        return new AssetSource() {
            @Override
            public InputStream open(String path) {
                byte[] bytes = files.get(path);
                return bytes == null ? null : new ByteArrayInputStream(bytes);
            }

            @Override
            public String describe() {
                return "test pack";
            }
        };
    }

    @Test
    void mixedSizesLoadAtACommonMultiple() {
        AssetSource assets = pack(Map.of(
                "assets/minecraft/textures/blocks/stone.png", png(48),
                "assets/minecraft/textures/blocks/water_flow.png", png(32),
                "assets/minecraft/textures/blocks/dirt.png", png(24)));
        WorldRenderer.Textures textures = WorldRenderer.loadTextures(assets,
                List.of("blocks/stone", "blocks/water_flow", "blocks/dirt", "blocks/missing"));
        assertEquals(96, textures.blockArray().width());
        assertEquals(4, textures.blockArray().layers());
    }

    @Test
    void oneHugeTextureDoesNotEnlargeEveryLayer() {
        AssetSource assets = pack(Map.of("assets/minecraft/textures/blocks/stone.png", png(2048)));
        WorldRenderer.Textures textures = WorldRenderer.loadTextures(assets, List.of("blocks/stone", "blocks/dirt"));
        assertEquals(LayerSizing.MAX_LAYER_SIZE, textures.blockArray().width());
    }
}
