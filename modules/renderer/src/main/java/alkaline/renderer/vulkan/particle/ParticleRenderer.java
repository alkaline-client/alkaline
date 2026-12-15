package alkaline.renderer.vulkan.particle;

import alkaline.renderer.particle.ParticleSystem;
import alkaline.renderer.vulkan.resource.PipelineSpec;
import alkaline.renderer.vulkan.resource.RenderTargetFormat;
import alkaline.renderer.vulkan.resource.VertexFormat;
import alkaline.renderer.vulkan.resource.VulkanFrame;
import alkaline.renderer.vulkan.resource.VulkanPipeline;
import alkaline.renderer.vulkan.resource.VulkanRenderer;
import alkaline.renderer.vulkan.resource.VulkanSampledImage;
import alkaline.renderer.vulkan.resource.VulkanStaticBuffer;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import org.lwjgl.system.MemoryUtil;

/**
 * Draws a {@link ParticleSystem} as instanced billboards: one instanced draw per texture sheet and blend
 * family. Depth-tested without depth writes, like vanilla's particle layers. Call inside a pass after setting the
 * scene viewport.
 *
 * <p>The records are rebuilt only when the system changes (a tick or a spawn, so at most a few times per tick)
 * and copied into a device buffer per frame slot ({@link #reserve}, {@link #prepare}); other frames draw that copy
 * and write no record bytes. Interpolation, the size curve and this
 * frame's lightmap are applied by the vertex shader, so a frame does no work per particle on the CPU.
 */
public final class ParticleRenderer implements AutoCloseable {
    private static final int PUSH_BYTES = 120;
    private static final int LIGHTMAP_BYTES = 256 * Integer.BYTES;

    private final VulkanPipeline alpha;
    private final VulkanPipeline additive;
    private final VulkanPipeline blocks;
    private final boolean linearOutput;
    private final ByteBuffer push;
    /** The system's records as last built (off-heap), and what they were built from. */
    private ByteBuffer records;
    private final int[] familyCounts = new int[ParticleSystem.FAMILIES];
    private int recordCount;
    private ParticleSystem builtFrom;
    private long builtGeneration;
    private double originX;
    private double originY;
    private double originZ;
    /** Bumped by every rebuild: what a slot buffer's copy is compared against. */
    private long builtSerial;
    private final VulkanRenderer renderer;
    /**
     * Device-local copies of the records, one per frame-in-flight slot (a slot's buffer is read only by its own
     * frames, so rewriting it never races an earlier frame). Each is refreshed only when the records change, so a
     * frame without a change copies nothing; a slot without a current copy falls back to the stream.
     */
    private VulkanStaticBuffer[] slotBuffers = new VulkanStaticBuffer[0];
    private long[] slotSerials = new long[0];

    public ParticleRenderer(VulkanRenderer renderer) {
        this(renderer, null);
    }

    /** @param target offscreen color format (with depth) the particles render into, or null for the main pass */
    public ParticleRenderer(VulkanRenderer renderer, RenderTargetFormat target) {
        this.renderer = Objects.requireNonNull(renderer, "renderer");
        linearOutput = target == null ? renderer.presentsSrgb() : target != RenderTargetFormat.RGBA8_UNORM;
        List<VulkanPipeline> created = new ArrayList<>();
        try {
            alpha = track(created, renderer.createPipeline(spec("particle.frag", PipelineSpec.Blend.ALPHA, target)));
            additive = track(created, renderer.createPipeline(spec("particle.frag", PipelineSpec.Blend.ADDITIVE, target)));
            blocks = track(created, renderer.createPipeline(spec("particle_block.frag", PipelineSpec.Blend.ALPHA, target)));
        } catch (RuntimeException | Error failure) {
            for (VulkanPipeline pipeline : created) {
                pipeline.close();
            }
            throw failure;
        }
        push = MemoryUtil.memCalloc(PUSH_BYTES);
    }

    private static VulkanPipeline track(List<VulkanPipeline> created, VulkanPipeline pipeline) {
        created.add(pipeline);
        return pipeline;
    }

    private static PipelineSpec spec(String fragment, PipelineSpec.Blend blend, RenderTargetFormat target) {
        PipelineSpec.Builder builder = PipelineSpec.builder("particle.vert", fragment)
                .binding(0, ParticleSystem.RECORD_BYTES, true)
                .attribute(0, 0, VertexFormat.FLOAT3, 0)
                .attribute(1, 0, VertexFormat.FLOAT3, 12)
                .attribute(2, 0, VertexFormat.FLOAT1, 24)
                .attribute(3, 0, VertexFormat.UINT1, 28)
                .attribute(4, 0, VertexFormat.UNORM16X2, 32)
                .attribute(5, 0, VertexFormat.UNORM16X2, 36)
                .attribute(6, 0, VertexFormat.UINT1, 40)
                .attribute(7, 0, VertexFormat.UINT1, 44)
                .topology(PipelineSpec.Topology.TRIANGLE_STRIP)
                .blend(blend)
                .depth(true, false)
                .sampledImage(true)
                .pushConstants(PUSH_BYTES);
        if (target != null) {
            builder.offscreen(target, true);
        }
        return builder.build();
    }

    /**
     * Sizes the slot buffers for the system's capacity; call outside frames (buffer creation), before
     * {@link #prepare}. Without it every frame copies the records through the stream as before.
     */
    public void reserve(ParticleSystem system, int slots) {
        long bytes = (long) system.capacity() * ParticleSystem.RECORD_BYTES;
        if (bytes <= 0) {
            return;
        }
        if (slotBuffers.length != slots) {
            closeSlots();
            slotBuffers = new VulkanStaticBuffer[slots];
            slotSerials = new long[slots];
        }
        for (int slot = 0; slot < slots; slot++) {
            if (slotBuffers[slot] == null || slotBuffers[slot].size() < bytes) {
                if (slotBuffers[slot] != null) {
                    slotBuffers[slot].close();
                }
                slotBuffers[slot] = renderer.createDeviceBuffer(bytes);
                slotSerials[slot] = 0;
            }
        }
    }

    /**
     * Brings this frame slot's device copy of the records up to date, copying only when they changed since the
     * slot last held them. Call inside the frame, outside passes, with the camera {@link #draw} will get.
     */
    public void prepare(VulkanFrame frame, ParticleSystem system, double[] camera) {
        if (system.count() == 0) {
            return;
        }
        if (system != builtFrom || system.generation() != builtGeneration) {
            rebuild(system, camera);
        }
        int slot = frame.index();
        if (recordCount == 0 || slot >= slotBuffers.length || slotBuffers[slot] == null
                || slotSerials[slot] == builtSerial
                || (long) recordCount * ParticleSystem.RECORD_BYTES > slotBuffers[slot].size()) {
            return;
        }
        long bytes = (long) recordCount * ParticleSystem.RECORD_BYTES;
        long offset = frame.allocate(bytes, 16);
        if (offset < 0) {
            return;
        }
        MemoryUtil.memCopy(MemoryUtil.memAddress(records), frame.streamPointer(offset), bytes);
        frame.copyFromStream(offset, slotBuffers[slot], 0, bytes);
        slotSerials[slot] = builtSerial;
    }

    /**
     * @param sheet          {@code particles.png}
     * @param explosion      {@code entity/explosion.png}, or null to skip explosion particles
     * @param blockTextures  the world's block texture array, or null to skip block fragments
     * @param lightmap       256 lightmap texels (0xRRGGBB, sky * 16 + block), or null for full light
     * @param viewProjection column-major matrix for camera-relative positions
     * @param camera         world position subtracted from particle positions
     * @param right          camera right vector (world space)
     * @param up             camera up vector (world space)
     * @return particles drawn
     */
    public int draw(VulkanFrame frame, ParticleSystem system, VulkanSampledImage sheet, VulkanSampledImage explosion,
                    VulkanSampledImage blockTextures, int[] lightmap, float partialTick, float[] viewProjection,
                    double[] camera, float[] right, float[] up) {
        if (system.count() == 0) {
            return 0;
        }
        if (system != builtFrom || system.generation() != builtGeneration) {
            rebuild(system, camera);
        }
        if (recordCount == 0) {
            return 0;
        }
        int slot = frame.index();
        VulkanStaticBuffer resident = slot < slotBuffers.length && slotSerials[slot] == builtSerial
                ? slotBuffers[slot] : null;
        long bytes = (long) recordCount * ParticleSystem.RECORD_BYTES;
        long offset = resident != null ? 0L : frame.allocate(bytes, 16);
        long lightmapOffset = lightmap == null ? 0L : frame.allocate(LIGHTMAP_BYTES, 16);
        if (offset < 0 || lightmapOffset < 0) {
            return 0;
        }
        if (resident == null) {
            MemoryUtil.memCopy(MemoryUtil.memAddress(records), frame.streamPointer(offset), bytes);
        }
        if (lightmap != null) {
            long texels = frame.streamPointer(lightmapOffset);
            for (int index = 0; index < 256; index++) {
                MemoryUtil.memPutInt(texels + (long) index * Integer.BYTES, lightmap[index]);
            }
        }
        push.clear();
        for (int index = 0; index < 16; index++) {
            push.putFloat(index * 4, viewProjection[index]);
        }
        push.putFloat(64, right[0]);
        push.putFloat(68, right[1]);
        push.putFloat(72, right[2]);
        push.putFloat(76, partialTick);
        push.putFloat(80, up[0]);
        push.putFloat(84, up[1]);
        push.putFloat(88, up[2]);
        push.putFloat(92, linearOutput ? 1f : 0f);
        push.putFloat(96, (float) (originX - camera[0]));
        push.putFloat(100, (float) (originY - camera[1]));
        push.putFloat(104, (float) (originZ - camera[2]));
        push.putFloat(108, lightmap == null ? 0f : 1f);
        push.putLong(112, lightmap == null ? 0L : frame.streamAddress(lightmapOffset));
        push.limit(PUSH_BYTES);
        // Family order: particles.png blended, additive, the explosion sheet, block debris.
        int first = 0;
        int drawn = 0;
        for (int family = 0; family < ParticleSystem.FAMILIES; family++) {
            int count = familyCounts[family];
            VulkanPipeline pipeline = family == 1 ? additive : family == 3 ? blocks : alpha;
            VulkanSampledImage texture = family == 2 ? explosion : family == 3 ? blockTextures : sheet;
            if (count > 0 && texture != null) {
                frame.bindPipeline(pipeline);
                frame.bindImage(texture);
                frame.pushConstants(push);
                if (resident != null) {
                    frame.bindVertices(0, resident, (long) first * ParticleSystem.RECORD_BYTES);
                } else {
                    frame.bindStreamVertices(0, offset + (long) first * ParticleSystem.RECORD_BYTES);
                }
                frame.draw(4, count, 0, 0);
                drawn += count;
            }
            first += count;
        }
        return drawn;
    }

    /** Rebuilds the records around the camera of this frame, growing their buffer to the system's capacity. */
    private void rebuild(ParticleSystem system, double[] camera) {
        int needed = system.capacity() * ParticleSystem.RECORD_BYTES;
        if (records == null || records.capacity() < needed) {
            if (records != null) {
                MemoryUtil.memFree(records);
            }
            records = MemoryUtil.memAlloc(needed);
        }
        originX = camera[0];
        originY = camera[1];
        originZ = camera[2];
        recordCount = system.writeRecords(records, 0, system.capacity(), originX, originY, originZ, familyCounts);
        builtFrom = system;
        builtGeneration = system.generation();
        builtSerial++;
    }

    private void closeSlots() {
        for (VulkanStaticBuffer buffer : slotBuffers) {
            if (buffer != null) {
                buffer.close();
            }
        }
        slotBuffers = new VulkanStaticBuffer[0];
        slotSerials = new long[0];
    }

    @Override
    public void close() {
        closeSlots();
        blocks.close();
        additive.close();
        alpha.close();
        MemoryUtil.memFree(push);
        if (records != null) {
            MemoryUtil.memFree(records);
            records = null;
        }
    }
}
