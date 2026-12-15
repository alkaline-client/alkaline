package alkaline.renderer.vulkan;

/**
 * Hardware properties and optional Vulkan capability flags of the selected physical device.
 */
public record GpuInfo(
        String deviceName,
        DeviceType deviceType,
        int vendorId,
        int deviceId,
        int apiVersion,
        long deviceLocalMemoryBytes,
        long hostVisibleMemoryBytes,
        boolean unifiedMemory,
        boolean multiDrawIndirect,
        boolean fragmentStores,
        boolean depthClamp,
        boolean hostImageCopy,
        boolean presentWait,
        boolean swapchainMutableFormat) {

    public enum DeviceType {
        DISCRETE, INTEGRATED, VIRTUAL, CPU, OTHER
    }
}
