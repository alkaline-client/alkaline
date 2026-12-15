package alkaline.clientapp;

import alkaline.renderer.image.ImageSampling;
import alkaline.renderer.image.RgbaImage;
import alkaline.renderer.vulkan.resource.TextureOptions;
import alkaline.renderer.vulkan.resource.VulkanRenderer;
import alkaline.renderer.vulkan.resource.VulkanTexture;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * Shared 256-layer 64x64 player skin texture array so crowds of players with distinct skins render in a single
 * instanced draw call per arm model.
 */
final class SkinAtlas implements AutoCloseable {
    static final int SKIN_WIDTH = 64;
    static final int SKIN_HEIGHT = 64;
    static final int LAYERS = 256;
    private static final int RESERVED_DEFAULT_SLOTS = 2;
    private static final TextureOptions OPTIONS = new TextureOptions(ImageSampling.NEAREST, false, false, 1);

    private final VulkanRenderer renderer;
    private final LinkedHashMap<String, Integer> slots = new LinkedHashMap<>(LAYERS, 0.75f, true);
    private final boolean[] defaultLoaded = new boolean[RESERVED_DEFAULT_SLOTS];
    private final long[] lastUsedFrame = new long[LAYERS];
    private VulkanTexture texture;
    private int nextFreeSlot = RESERVED_DEFAULT_SLOTS;
    private long frameCounter = 10L;

    SkinAtlas(VulkanRenderer renderer) {
        this.renderer = Objects.requireNonNull(renderer, "renderer");
    }

    static boolean supports(RgbaImage image) {
        return image != null && image.width() == SKIN_WIDTH && image.height() == SKIN_HEIGHT;
    }

    void beginFrame() {
        frameCounter++;
    }

    VulkanTexture texture() {
        return texture;
    }

    int lookup(String key) {
        if (key == null || texture == null) {
            return -1;
        }
        Integer slot = slots.get(key);
        if (slot == null) {
            return -1;
        }
        lastUsedFrame[slot] = frameCounter;
        return slot;
    }

    int defaultLayer(boolean slim) {
        int slot = slim ? 1 : 0;
        if (!defaultLoaded[slot] || texture == null) {
            return -1;
        }
        lastUsedFrame[slot] = frameCounter;
        return slot;
    }

    boolean needsDefault(boolean slim) {
        return !defaultLoaded[slim ? 1 : 0];
    }

    void uploadDefault(boolean slim, RgbaImage image) {
        if (!supports(image)) {
            return;
        }
        int slot = slim ? 1 : 0;
        ensureTexture().uploadLayer(slot, image);
        defaultLoaded[slot] = true;
        lastUsedFrame[slot] = frameCounter;
    }

    /**
     * Uploads a 64x64 skin into the array and returns its layer index, or {@code -1} if all slots are currently in use
     * so the caller can fall back to an individual texture without thrashing active players.
     */
    int upload(String key, RgbaImage image) {
        if (key == null || !supports(image)) {
            return -1;
        }
        Integer existing = slots.get(key);
        if (existing != null) {
            lastUsedFrame[existing] = frameCounter;
            return existing;
        }
        int slot;
        if (nextFreeSlot < LAYERS) {
            slot = nextFreeSlot++;
        } else {
            Map.Entry<String, Integer> eldest = slots.entrySet().iterator().next();
            int candidate = eldest.getValue();
            if (lastUsedFrame[candidate] + 2 >= frameCounter) {
                return -1;
            }
            slots.remove(eldest.getKey());
            slot = candidate;
        }
        ensureTexture().uploadLayer(slot, image);
        slots.put(key, slot);
        lastUsedFrame[slot] = frameCounter;
        return slot;
    }

    private VulkanTexture ensureTexture() {
        if (texture == null) {
            texture = renderer.createMutableTextureArray(SKIN_WIDTH, SKIN_HEIGHT, LAYERS, OPTIONS);
        }
        return texture;
    }

    @Override
    public void close() {
        if (texture != null) {
            texture.close();
            texture = null;
        }
        slots.clear();
        nextFreeSlot = RESERVED_DEFAULT_SLOTS;
        defaultLoaded[0] = false;
        defaultLoaded[1] = false;
    }
}
