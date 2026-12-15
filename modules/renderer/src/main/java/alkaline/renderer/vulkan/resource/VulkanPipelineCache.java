package alkaline.renderer.vulkan.resource;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.LongBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.zip.CRC32;
import org.lwjgl.PointerBuffer;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.VkDevice;
import org.lwjgl.vulkan.VkPhysicalDevice;
import org.lwjgl.vulkan.VkPhysicalDeviceProperties;
import org.lwjgl.vulkan.VkPipelineCacheCreateInfo;

import static org.lwjgl.vulkan.VK10.VK_STRUCTURE_TYPE_PIPELINE_CACHE_CREATE_INFO;
import static org.lwjgl.vulkan.VK10.VK_SUCCESS;
import static org.lwjgl.vulkan.VK10.vkCreatePipelineCache;
import static org.lwjgl.vulkan.VK10.vkDestroyPipelineCache;
import static org.lwjgl.vulkan.VK10.vkGetPhysicalDeviceProperties;
import static org.lwjgl.vulkan.VK10.vkGetPipelineCacheData;

/**
 * The driver's compiled pipelines, kept across runs in one file so pipeline creation after the first launch can skip
 * driver compilation (Khronos pipeline cache guide). The file is the driver's cache data followed by a CRC32 of it.
 * Data is loaded only when its version-one header names this device's vendor, device and pipeline-cache UUID, as the
 * specification's header layout defines; a missing, corrupt or foreign file starts an empty cache. Saving happens
 * once, at shutdown, outside the render loop.
 */
final class VulkanPipelineCache implements AutoCloseable {
    private static final int HEADER_BYTES = 32;

    private final VkDevice device;
    private final Path file;
    private final byte[] identity;
    private long handle;

    private VulkanPipelineCache(VkDevice device, Path file, byte[] identity, long handle) {
        this.device = device;
        this.file = file;
        this.identity = identity;
        this.handle = handle;
    }

    /** @param file where the cache lives, or null for a cache held only for this run */
    static VulkanPipelineCache open(VkPhysicalDevice physicalDevice, VkDevice device, Path file) {
        byte[] identity = identity(physicalDevice);
        byte[] data = file == null ? null : read(file, identity);
        try (MemoryStack stack = MemoryStack.stackPush()) {
            ByteBuffer initial = data == null ? null : MemoryUtil.memAlloc(data.length).put(data).flip();
            try {
                VkPipelineCacheCreateInfo info = VkPipelineCacheCreateInfo.calloc(stack)
                        .sType(VK_STRUCTURE_TYPE_PIPELINE_CACHE_CREATE_INFO);
                if (initial != null) {
                    info.pInitialData(initial);
                }
                LongBuffer address = stack.mallocLong(1);
                int result = vkCreatePipelineCache(device, info, null, address);
                if (result != VK_SUCCESS && initial != null) {
                    // A driver refusing its own old data: start over empty.
                    info.pInitialData(null);
                    result = vkCreatePipelineCache(device, info, null, address);
                }
                if (result != VK_SUCCESS) {
                    throw new IllegalStateException("vkCreatePipelineCache failed with VkResult " + result);
                }
                return new VulkanPipelineCache(device, file, identity, address.get(0));
            } finally {
                if (initial != null) {
                    MemoryUtil.memFree(initial);
                }
            }
        }
    }

    long handle() {
        return handle;
    }

    /** Writes the cache to its file (replacing it whole); failures are reported, never fatal. */
    void save() {
        if (file == null || handle == 0) {
            return;
        }
        try (MemoryStack stack = MemoryStack.stackPush()) {
            PointerBuffer size = stack.mallocPointer(1);
            if (vkGetPipelineCacheData(device, handle, size, null) != VK_SUCCESS || size.get(0) <= HEADER_BYTES
                    || size.get(0) > Integer.MAX_VALUE - 8) {
                return;
            }
            ByteBuffer data = MemoryUtil.memAlloc((int) size.get(0));
            try {
                if (vkGetPipelineCacheData(device, handle, size, data) != VK_SUCCESS) {
                    return;
                }
                byte[] bytes = new byte[(int) size.get(0)];
                data.get(0, bytes);
                if (!matches(bytes, identity)) {
                    return;
                }
                CRC32 crc = new CRC32();
                crc.update(bytes);
                byte[] out = ByteBuffer.allocate(bytes.length + 8).order(ByteOrder.LITTLE_ENDIAN)
                        .put(bytes).putLong(crc.getValue()).array();
                Files.createDirectories(file.toAbsolutePath().getParent());
                Path temporary = file.resolveSibling(file.getFileName() + ".tmp");
                Files.write(temporary, out);
                Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } finally {
                MemoryUtil.memFree(data);
            }
        } catch (IOException | RuntimeException failure) {
            System.err.println("Saving the pipeline cache failed: " + failure);
        }
    }

    @Override
    public void close() {
        if (handle != 0) {
            vkDestroyPipelineCache(device, handle, null);
            handle = 0;
        }
    }

    /** The header bytes 8..31 this device writes: vendor id, device id, pipeline-cache UUID. */
    private static byte[] identity(VkPhysicalDevice physicalDevice) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkPhysicalDeviceProperties properties = VkPhysicalDeviceProperties.malloc(stack);
            vkGetPhysicalDeviceProperties(physicalDevice, properties);
            ByteBuffer identity = ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN)
                    .putInt(properties.vendorID()).putInt(properties.deviceID());
            for (int index = 0; index < 16; index++) {
                identity.put(properties.pipelineCacheUUID(index));
            }
            return identity.array();
        }
    }

    /** The file's cache data when its checksum holds and its header is this device's; otherwise null. */
    static byte[] read(Path file, byte[] identity) {
        byte[] bytes;
        try {
            if (!Files.isRegularFile(file)) {
                return null;
            }
            bytes = Files.readAllBytes(file);
        } catch (IOException | RuntimeException failure) {
            return null;
        }
        if (bytes.length < HEADER_BYTES + 8) {
            return null;
        }
        int length = bytes.length - 8;
        CRC32 crc = new CRC32();
        crc.update(bytes, 0, length);
        if (ByteBuffer.wrap(bytes, length, 8).order(ByteOrder.LITTLE_ENDIAN).getLong() != crc.getValue()) {
            return null;
        }
        byte[] data = java.util.Arrays.copyOf(bytes, length);
        return matches(data, identity) ? data : null;
    }

    /**
     * Whether cache data starts with a version-one header (length at least 32, version 1; host byte order, which
     * is little-endian on Alkaline's platforms) followed by this device's identity.
     */
    static boolean matches(byte[] data, byte[] identity) {
        if (data.length < HEADER_BYTES) {
            return false;
        }
        ByteBuffer header = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN);
        if (header.getInt(0) < HEADER_BYTES || header.getInt(4) != 1) {
            return false;
        }
        return java.util.Arrays.equals(data, 8, HEADER_BYTES, identity, 0, identity.length);
    }
}
