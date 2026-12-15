package alkaline.client.hardware;

/**
 * Vulkan-free snapshot of host CPU, heap, and GPU capabilities used by {@link HardwareClassifier}.
 */
public record HardwareSpec(
        int logicalCores,
        long maxHeapBytes,
        String gpuName,
        GpuClass gpuClass,
        long vramBytes,
        boolean unifiedMemory,
        boolean multiDrawIndirect,
        boolean occlusionSupported,
        boolean hostImageCopy) {

    public enum GpuClass {
        DISCRETE, INTEGRATED, VIRTUAL, SOFTWARE, UNKNOWN
    }
}
