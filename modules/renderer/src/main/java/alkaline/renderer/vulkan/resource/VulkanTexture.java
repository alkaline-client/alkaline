package alkaline.renderer.vulkan.resource;

import alkaline.renderer.image.ImageSampling;
import alkaline.renderer.image.RgbaImage;
import java.util.Objects;
import org.lwjgl.vulkan.VkDevice;
import org.lwjgl.vulkan.VkPhysicalDevice;

import static org.lwjgl.vulkan.VK10.VK_FORMAT_R8G8B8A8_SRGB;
import static org.lwjgl.vulkan.VK10.VK_FORMAT_R8G8B8A8_UNORM;
import static org.lwjgl.vulkan.VK10.VK_IMAGE_ASPECT_COLOR_BIT;
import static org.lwjgl.vulkan.VK10.VK_IMAGE_USAGE_SAMPLED_BIT;
import static org.lwjgl.vulkan.VK10.VK_IMAGE_USAGE_TRANSFER_DST_BIT;
import static org.lwjgl.vulkan.VK10.VK_IMAGE_USAGE_TRANSFER_SRC_BIT;

/** Immutable sampled RGBA texture (optionally a same-size 2D array) owned by one Vulkan renderer. */
public final class VulkanTexture extends VulkanSampledImage implements AutoCloseable {
    /** Usage of every static texture image; host image copy adds VK_IMAGE_USAGE_HOST_TRANSFER_BIT. */
    static final int STATIC_USAGE = VK_IMAGE_USAGE_TRANSFER_SRC_BIT | VK_IMAGE_USAGE_TRANSFER_DST_BIT
            | VK_IMAGE_USAGE_SAMPLED_BIT;
    /**
     * The largest texture (level 0, all layers) written by host image copy. Host-transfer images may need the
     * small host-visible device heap (246 MiB on a GTX 1660 SUPER without resizable BAR), so only the textures
     * created during play (skins, items, maps, font pages, animation frames) take that path; atlases and sky
     * images loaded with the assets keep the staging copy.
     */
    private static final long HOST_COPY_MAX_BYTES = 1L << 20;
    private final VulkanRenderer owner;
    private final VkDevice device;
    private final VulkanTextureDescriptors descriptors;
    private final VulkanTextureDescriptors.Allocation descriptor;
    private final VulkanImage image;
    private final VulkanUploader uploader;
    private final boolean hostTransfer;
    private final int width;
    private final int height;
    private final int layers;
    private final TextureOptions options;

    VulkanTexture(VulkanRenderer owner, VkPhysicalDevice physicalDevice, VkDevice device,
                  VulkanTextureDescriptors descriptors, long descriptorSetLayout, TextureData data,
                  VulkanUploader uploader) {
        this.owner = Objects.requireNonNull(owner, "owner");
        this.device = Objects.requireNonNull(device, "device");
        this.descriptors = Objects.requireNonNull(descriptors, "descriptors");
        this.uploader = Objects.requireNonNull(uploader, "uploader");
        Objects.requireNonNull(data, "data");
        options = data.options();
        int format = options.srgb() ? VK_FORMAT_R8G8B8A8_SRGB : VK_FORMAT_R8G8B8A8_UNORM;
        int mipLevels = data.mipLevels();

        VulkanImage createdImage = null;
        long createdSampler = 0;
        VulkanTextureDescriptors.Allocation createdDescriptor = null;
        boolean host = uploader.hostImageCopy() && data.levelZeroBytes() <= HOST_COPY_MAX_BYTES;
        try {
            if (host) {
                try {
                    createdImage = VulkanImage.create(physicalDevice, device, data.width(), data.height(),
                            data.layers(), mipLevels, format,
                            STATIC_USAGE | org.lwjgl.vulkan.VK14.VK_IMAGE_USAGE_HOST_TRANSFER_BIT,
                            VK_IMAGE_ASPECT_COLOR_BIT, data.array());
                } catch (IllegalStateException full) {
                    host = false; // its memory heap is full: the staging copy needs none of it
                }
            }
            if (!host) {
                createdImage = VulkanImage.create(physicalDevice, device, data.width(), data.height(),
                        data.layers(), mipLevels, format, STATIC_USAGE, VK_IMAGE_ASPECT_COLOR_BIT, data.array());
            }
            createdSampler = owner.sharedSampler(options.sampling() == ImageSampling.LINEAR,
                    options.repeat(), mipLevels);
            createdDescriptor = descriptors.allocate(descriptorSetLayout);
            writeDescriptor(device, createdDescriptor.descriptorSet(), createdSampler, createdImage.view());
            if (host) {
                uploader.uploadImageFromHost(createdImage.image(), data.width(), data.height(), data.layers(),
                        mipLevels, data.pixels());
            } else {
                uploader.uploadImage(createdImage.image(), data.width(), data.height(), data.layers(), mipLevels,
                        data.pixels());
            }
        } catch (RuntimeException | Error failure) {
            if (createdDescriptor != null) {
                try {
                    descriptors.free(createdDescriptor);
                } catch (RuntimeException | Error cleanupFailure) {
                    failure.addSuppressed(cleanupFailure);
                }
            }
            if (createdImage != null) {
                createdImage.destroy(device);
            }
            throw failure;
        }

        image = createdImage;
        descriptor = createdDescriptor;
        hostTransfer = host;
        width = data.width();
        height = data.height();
        layers = data.layers();
    }

    /** Creates an initially blank 2D texture array whose layers can be replaced individually via {@link #uploadLayer}. */
    VulkanTexture(VulkanRenderer owner, VkPhysicalDevice physicalDevice, VkDevice device,
                  VulkanTextureDescriptors descriptors, long descriptorSetLayout,
                  int width, int height, int layers, TextureOptions options, VulkanUploader uploader) {
        this.owner = Objects.requireNonNull(owner, "owner");
        this.device = Objects.requireNonNull(device, "device");
        this.descriptors = Objects.requireNonNull(descriptors, "descriptors");
        this.uploader = Objects.requireNonNull(uploader, "uploader");
        this.options = Objects.requireNonNull(options, "options");
        if (width <= 0 || height <= 0 || layers <= 0 || options.mipLevels() != 1) {
            throw new IllegalArgumentException("Mutable array textures require positive dimensions, layers, and mipLevels=1.");
        }
        int format = options.srgb() ? VK_FORMAT_R8G8B8A8_SRGB : VK_FORMAT_R8G8B8A8_UNORM;
        VulkanImage createdImage = null;
        VulkanTextureDescriptors.Allocation createdDescriptor = null;
        long bytes = (long) width * height * layers * 4L;
        boolean host = uploader.hostImageCopy() && bytes <= (8L << 20);
        try {
            if (host) {
                try {
                    createdImage = VulkanImage.create(physicalDevice, device, width, height, layers, 1, format,
                            STATIC_USAGE | org.lwjgl.vulkan.VK14.VK_IMAGE_USAGE_HOST_TRANSFER_BIT,
                            VK_IMAGE_ASPECT_COLOR_BIT, true);
                } catch (IllegalStateException full) {
                    host = false;
                }
            }
            if (!host) {
                createdImage = VulkanImage.create(physicalDevice, device, width, height, layers, 1, format,
                        STATIC_USAGE, VK_IMAGE_ASPECT_COLOR_BIT, true);
            }
            long createdSampler = owner.sharedSampler(options.sampling() == ImageSampling.LINEAR,
                    options.repeat(), 1);
            createdDescriptor = descriptors.allocate(descriptorSetLayout);
            writeDescriptor(device, createdDescriptor.descriptorSet(), createdSampler, createdImage.view());
            uploader.transitionEmptyArray(createdImage.image(), layers, host);
        } catch (RuntimeException | Error failure) {
            if (createdDescriptor != null) {
                try {
                    descriptors.free(createdDescriptor);
                } catch (RuntimeException | Error cleanupFailure) {
                    failure.addSuppressed(cleanupFailure);
                }
            }
            if (createdImage != null) {
                createdImage.destroy(device);
            }
            throw failure;
        }
        this.image = createdImage;
        this.descriptor = createdDescriptor;
        this.hostTransfer = host;
        this.width = width;
        this.height = height;
        this.layers = layers;
    }

    /** Uploads pixels into one layer of this 2D texture array; must be called on the render thread outside frames. */
    public void uploadLayer(int layer, RgbaImage source) {
        ensureResourceOpen();
        Objects.requireNonNull(source, "source");
        if (layer < 0 || layer >= layers) {
            throw new IllegalArgumentException("Layer out of range: " + layer + " for " + layers);
        }
        if (source.width() != width || source.height() != height) {
            throw new IllegalArgumentException("Layer dimensions " + source.width() + "x" + source.height()
                    + " do not match " + width + "x" + height);
        }
        owner.uploadTextureLayer(this, layer, source);
    }

    void recordLayerUpload(int layer, RgbaImage source) {
        uploader.uploadImageLayer(image.image(), width, height, layer, hostTransfer, source.pixels());
    }

    @Override
    public int width() {
        ensureResourceOpen();
        return width;
    }

    @Override
    public int height() {
        ensureResourceOpen();
        return height;
    }

    public int layers() {
        ensureResourceOpen();
        return layers;
    }

    public ImageSampling sampling() {
        ensureResourceOpen();
        return options.sampling();
    }

    public TextureOptions options() {
        ensureResourceOpen();
        return options;
    }

    VulkanImage image() {
        ensureResourceOpen();
        return image;
    }

    @Override
    long descriptorSet() {
        ensureResourceOpen();
        return descriptor.descriptorSet();
    }

    @Override
    boolean belongsTo(VulkanRenderer renderer) {
        return owner == renderer;
    }

    @Override
    public void close() {
        owner.closeSampled(this);
    }

    @Override
    void releaseNative() {
        descriptors.free(descriptor);
        image.destroy(device);
    }
}
