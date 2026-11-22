package alkaline.renderer.vulkan.resource;

import java.nio.LongBuffer;
import java.util.Objects;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VkComputePipelineCreateInfo;
import org.lwjgl.vulkan.VkDevice;
import org.lwjgl.vulkan.VkPipelineLayoutCreateInfo;
import org.lwjgl.vulkan.VkPushConstantRange;

import static org.lwjgl.vulkan.VK10.VK_NULL_HANDLE;
import static org.lwjgl.vulkan.VK10.VK_SHADER_STAGE_COMPUTE_BIT;
import static org.lwjgl.vulkan.VK10.VK_STRUCTURE_TYPE_COMPUTE_PIPELINE_CREATE_INFO;
import static org.lwjgl.vulkan.VK10.VK_STRUCTURE_TYPE_PIPELINE_LAYOUT_CREATE_INFO;
import static org.lwjgl.vulkan.VK10.VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO;
import static org.lwjgl.vulkan.VK10.VK_SUCCESS;
import static org.lwjgl.vulkan.VK10.vkCreateComputePipelines;
import static org.lwjgl.vulkan.VK10.vkCreatePipelineLayout;
import static org.lwjgl.vulkan.VK10.vkDestroyPipeline;
import static org.lwjgl.vulkan.VK10.vkDestroyPipelineLayout;
import static org.lwjgl.vulkan.VK10.vkDestroyShaderModule;

/**
 * A compute pipeline whose only inputs are push constants: shaders reach their data through buffer device
 * addresses, so there are no descriptor sets to manage. Created and owned by its {@link VulkanRenderer}; recorded with
 * {@link VulkanFrame#bindComputePipeline} and {@link VulkanFrame#dispatch} outside render passes.
 */
public final class VulkanComputePipeline implements AutoCloseable {
    private final VulkanRenderer owner;
    private final VkDevice device;
    private final int pushConstantBytes;
    private final long layout;
    private final long pipeline;
    private boolean closed;

    VulkanComputePipeline(VulkanRenderer owner, VkDevice device, String shader, int pushConstantBytes) {
        this.owner = Objects.requireNonNull(owner, "owner");
        this.device = Objects.requireNonNull(device, "device");
        if (pushConstantBytes <= 0 || pushConstantBytes > 128 || pushConstantBytes % 4 != 0) {
            throw new IllegalArgumentException("Compute push constants are 4 to 128 bytes, in whole words.");
        }
        this.pushConstantBytes = pushConstantBytes;
        long createdLayout = VK_NULL_HANDLE;
        long module = VK_NULL_HANDLE;
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkPipelineLayoutCreateInfo layoutInfo = VkPipelineLayoutCreateInfo.calloc(stack)
                    .sType(VK_STRUCTURE_TYPE_PIPELINE_LAYOUT_CREATE_INFO)
                    .pPushConstantRanges(VkPushConstantRange.calloc(1, stack)
                            .stageFlags(VK_SHADER_STAGE_COMPUTE_BIT).offset(0).size(pushConstantBytes));
            LongBuffer address = stack.mallocLong(1);
            requireSuccess(vkCreatePipelineLayout(device, layoutInfo, null, address), "vkCreatePipelineLayout");
            createdLayout = address.get(0);
            module = VulkanShaders.createModule(device, stack, shader);
            VkComputePipelineCreateInfo.Buffer info = VkComputePipelineCreateInfo.calloc(1, stack)
                    .sType(VK_STRUCTURE_TYPE_COMPUTE_PIPELINE_CREATE_INFO)
                    .layout(createdLayout);
            info.stage().sType(VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO)
                    .stage(VK_SHADER_STAGE_COMPUTE_BIT).module(module).pName(stack.UTF8("main"));
            requireSuccess(vkCreateComputePipelines(device, owner.pipelineCache(), info, null, address),
                    "vkCreateComputePipelines " + shader);
            pipeline = address.get(0);
            layout = createdLayout;
        } catch (RuntimeException | Error failure) {
            if (createdLayout != VK_NULL_HANDLE) {
                vkDestroyPipelineLayout(device, createdLayout, null);
            }
            throw failure;
        } finally {
            if (module != VK_NULL_HANDLE) {
                vkDestroyShaderModule(device, module, null);
            }
        }
    }

    int pushConstantBytes() {
        return pushConstantBytes;
    }

    long handle() {
        ensureOpen();
        return pipeline;
    }

    long layout() {
        ensureOpen();
        return layout;
    }

    boolean belongsTo(VulkanRenderer renderer) {
        return owner == renderer;
    }

    @Override
    public void close() {
        owner.closeComputePipeline(this);
    }

    /** Destroys native objects; the renderer guarantees no frame still references them. */
    void destroy() {
        if (!closed) {
            closed = true;
            vkDestroyPipeline(device, pipeline, null);
            vkDestroyPipelineLayout(device, layout, null);
        }
    }

    private void ensureOpen() {
        if (closed) {
            throw new IllegalStateException("Vulkan compute pipeline is closed.");
        }
    }

    private static void requireSuccess(int result, String operation) {
        if (result != VK_SUCCESS) {
            throw new IllegalStateException(operation + " failed with VkResult " + result);
        }
    }
}
