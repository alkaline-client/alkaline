package alkaline.renderer.vulkan.model;

import alkaline.renderer.model.BakedModel;
import alkaline.renderer.model.CuboidModel;
import alkaline.renderer.model.ModelMesher;
import alkaline.renderer.model.ModelPose;
import alkaline.renderer.model.PoseMath;
import alkaline.renderer.model.SkeletonMatch;
import alkaline.renderer.vulkan.resource.PipelineSpec;
import alkaline.renderer.vulkan.resource.RenderTargetFormat;
import alkaline.renderer.vulkan.resource.VertexFormat;
import alkaline.renderer.vulkan.resource.VulkanFrame;
import alkaline.renderer.vulkan.resource.VulkanPipeline;
import alkaline.renderer.vulkan.resource.VulkanRenderer;
import alkaline.renderer.vulkan.resource.VulkanSampledImage;
import alkaline.renderer.vulkan.resource.VulkanStaticBuffer;
import alkaline.renderer.vulkan.resource.VulkanTexture;
import it.unimi.dsi.fastutil.Hash;
import it.unimi.dsi.fastutil.objects.Object2IntOpenCustomHashMap;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import org.lwjgl.system.MemoryUtil;

/**
 * GPU-instanced renderer for every model that is not terrain: posed cuboid models (entities, and later chests,
 * signs and skulls) and rigid baked models (held, dropped and framed items).
 *
 * <p>Vanilla 1.8.9 re-tessellates (or replays a display list for) every box of every entity, and every quad of
 * every item, each frame with matrix-stack calls in between. Here a model's geometry is uploaded once
 * ({@link BakedModel}); per frame, each submitted instance costs one pass over its part hierarchy on the CPU (12
 * floats per part written straight into mapped memory), a 16-byte header row and one 16-byte instance record.
 * Instances sharing a model and texture become a single instanced draw.
 *
 * <p>Layers drawn over a body with the body's pose (the four armor pieces, the emissive pass, a sheep's wool)
 * share its skeleton: when a posed submit has the same parent chain, rotations, pivots and root as the skeleton
 * written just before, its header points at those matrices instead of new ones, and the header's 64-bit mask
 * hides the parts it does not draw. A fully armored player costs one skeleton instead of five. Like vanilla's item rendering, texels with alpha at or
 * below 0.1 are discarded and the rest blend over the scene.
 *
 * <p>Usage per frame: {@link #begin}, any number of {@link #submit}, then {@link #flush} inside the main pass
 * with the viewport already set (normally flipped, y-up).
 */
public final class ModelRenderer implements AutoCloseable {
    private static final int PUSH_BYTES = 120;
    private static final int FOG_BYTES = 32;
    private static final int INSTANCE_BYTES = 16;
    private static final int MATRIX_ROW_BYTES = 16;
    private static final int MAX_INSTANCES = 16_384;

    private final VulkanRenderer renderer;
    private static final int GLINT_PUSH_BYTES = 128;
    private static final int DUAL_GLINT_PUSH_BYTES = 88;
    private static final int DUAL_GLINT_PARAMS_BYTES = 96;

    private final VulkanPipeline pipeline;
    private final VulkanPipeline arrayPipeline;
    private final VulkanPipeline[] dualGlintPipelines;
    /** The same shaders with additive blending and no depth writes, for models uploaded with {@link #uploadAdditive}. */
    private VulkanPipeline additivePipeline;
    private final RenderTargetFormat target;
    /**
     * Glint pipelines by blend: [0] on the color attachment's UNORM alias (vanilla's blend), [1] the linear
     * fallback without one. Vanilla's are built up front, a pack's other blends by {@link #prepare}.
     */
    private final java.util.EnumMap<PipelineSpec.Blend, VulkanPipeline[]> glintPipelines =
            new java.util.EnumMap<>(PipelineSpec.Blend.class);
    private final GlintEffect[] instanceGlint = new GlintEffect[MAX_INSTANCES];
    private final float[] instanceGlintTime = new float[MAX_INSTANCES];
    /** This frame's distinct glint effects; a glinted record's sort key carries its index here. */
    private final List<GlintEffect> frameGlints = new ArrayList<>();
    /** Distinct glint effects one frame draws; the sort key has 7 bits for them. */
    private static final int MAX_FRAME_GLINTS = 127;
    private VulkanSampledImage glintTexture;
    private long glintTime;
    private final ByteBuffer push;
    private final long pushAddress;
    private final float[] matrices = new float[CuboidModel.MAX_PARTS * PoseMath.FLOATS_PER_PART];
    private final List<GpuModel> models = new ArrayList<>();
    private final List<VulkanSampledImage> frameTextures = new ArrayList<>();
    /** Identity lookup into {@link #frameTextures}; slots keep first-use order, so sort keys and groups match. */
    private final Object2IntOpenCustomHashMap<VulkanSampledImage> frameTextureSlots = slotMap();
    /** Sort keys of this frame's instances, then (for the glint pass) of its glinted instances. */
    private final long[] sortKeys = new long[MAX_INSTANCES * 2];
    private final int[] instanceModel = new int[MAX_INSTANCES];
    private final int[] instanceMatrixRow = new int[MAX_INSTANCES];
    private final int[] instanceTint = new int[MAX_INSTANCES];
    private final int[] instanceOverlay = new int[MAX_INSTANCES];
    private final int[] instanceLight = new int[MAX_INSTANCES];
    private final float[] light0 = {0.2f, 1.0f, -0.7f};
    private final float[] light1 = {-0.2f, 1.0f, 0.7f};
    private float ambient = 0.4f;
    private final float[] viewProjection = new float[16];
    private VulkanFrame frame;
    /** The skeleton written last this frame: its first matrix row (-1 for none) and what produced it. */
    private int skeletonRow = -1;
    private final SkeletonMatch skeleton = new SkeletonMatch();
    private int instanceCount;
    private int droppedInstances;
    private boolean hasAdditive;
    private int glintedCount;
    private boolean sortNeeded;
    private long lastSortKey;
    /** Whether the models submitted now ignore the two lights (flat color, like fixed-function with lighting off). */
    private boolean unlit;

    public ModelRenderer(VulkanRenderer renderer) {
        this(renderer, null);
    }

    /**
     * @param target offscreen color format the models render into (with depth), or null for the main pass
     */
    public ModelRenderer(VulkanRenderer renderer, RenderTargetFormat target) {
        this.renderer = Objects.requireNonNull(renderer, "renderer");
        linearOutput = target == null ? renderer.presentsSrgb() : target != RenderTargetFormat.RGBA8_UNORM;
        pipeline = renderer.createPipeline(modelSpec("model.vert", "model.frag", target)
                .depth(true, true)
                .blend(PipelineSpec.Blend.ALPHA)
                .pushConstants(PUSH_BYTES)
                .build());
        arrayPipeline = renderer.createPipeline(modelSpec("model_array.vert", "model_array.frag", target)
                .depth(true, true)
                .blend(PipelineSpec.Blend.ALPHA)
                .pushConstants(PUSH_BYTES)
                .build());
        VulkanPipeline dualGamma = renderer.createPipeline(modelSpec("model_glint_dual.vert", "model_glint_dual.frag", target)
                .depth(true, false)
                .blend(PipelineSpec.Blend.DODGE)
                .sampledImages(2)
                .pushConstants(DUAL_GLINT_PUSH_BYTES)
                .gammaSpace()
                .build());
        VulkanPipeline dualLinear;
        try {
            dualLinear = renderer.createPipeline(modelSpec("model_glint_dual.vert", "model_glint_dual.frag", target)
                    .depth(true, false)
                    .blend(PipelineSpec.Blend.DODGE)
                    .sampledImages(2)
                    .pushConstants(DUAL_GLINT_PUSH_BYTES)
                    .build());
        } catch (RuntimeException | Error failure) {
            dualGamma.close();
            arrayPipeline.close();
            pipeline.close();
            throw failure;
        }
        dualGlintPipelines = new VulkanPipeline[]{dualGamma, dualLinear};
        this.target = target;
        prepare(GlintEffect.ITEM);
        push = MemoryUtil.memCalloc(Math.max(PUSH_BYTES, GLINT_PUSH_BYTES));
        pushAddress = MemoryUtil.memAddress(push);
        normalize(light0);
        normalize(light1);
    }

    private final boolean linearOutput;
    /** Linear fog color, start, end, enabled, exponential density (0 for linear fog). */
    private final float[] fog = new float[7];

    /**
     * Fog for models in the world, matching the terrain's: radial, linear from start to end, or exponential with
     * a density in water and lava. Values from {@link alkaline.renderer.vulkan.world.WorldRenderer#fog}; off by
     * default (held items and menus).
     */
    public void setFog(float[] values) {
        System.arraycopy(values, 0, fog, 0, fog.length);
    }

    public void clearFog() {
        java.util.Arrays.fill(fog, 0f);
    }

    private static PipelineSpec.Builder modelSpec(String vertex, String fragment, RenderTargetFormat target) {
        PipelineSpec.Builder builder = PipelineSpec.builder(vertex, fragment);
        if (target != null) {
            builder.offscreen(target, true);
        }
        return builder
                .binding(0, ModelMesher.VERTEX_BYTES, false)
                .attribute(0, 0, VertexFormat.FLOAT3, 0)
                .attribute(1, 0, VertexFormat.FLOAT2, 12)
                .attribute(2, 0, VertexFormat.SNORM8X4, 20)
                .attribute(3, 0, VertexFormat.UINT1, 24)
                .sampledImage(true);
    }

    /**
     * The enchantment glint texture ({@code textures/misc/enchanted_item_glint.png}, repeat addressing) and the
     * clock that scrolls it, in milliseconds (vanilla uses the system time). Without a texture, glint is skipped.
     */
    public void setGlint(VulkanSampledImage texture, long timeMillis) {
        glintTexture = texture;
        glintTime = timeMillis;
    }

    /** Builds the pipelines an effect's blends need; call outside a frame before submitting it. */
    public void prepare(GlintEffect effect) {
        for (GlintEffect.Layer layer : effect.layers) {
            if (!glintPipelines.containsKey(layer.blend())) {
                // Glint redraws the same geometry with the same transform: depth matches, so test without writing.
                VulkanPipeline gamma = renderer.createPipeline(glintSpec(layer.blend()).gammaSpace().build());
                VulkanPipeline linear;
                try {
                    linear = renderer.createPipeline(glintSpec(layer.blend()).build());
                } catch (RuntimeException | Error failure) {
                    gamma.close();
                    throw failure;
                }
                glintPipelines.put(layer.blend(), new VulkanPipeline[]{gamma, linear});
            }
        }
    }

    private PipelineSpec.Builder glintSpec(PipelineSpec.Blend blend) {
        return modelSpec("model_glint.vert", "model_glint.frag", target)
                .depth(true, false)
                .blend(blend)
                .sampledImages(2)
                .pushConstants(GLINT_PUSH_BYTES);
    }

    /** Uploads a cuboid model's static geometry for posed instances; call outside a frame. */
    public GpuModel upload(CuboidModel model) {
        return upload(ModelMesher.bake(Objects.requireNonNull(model, "model")), model);
    }

    /**
     * Uploads a cuboid model with pre-baked index variants for {@code commonMasks} (N01), so instances matching
     * a hot visibility mask (such as armor slots) skip hidden-part triangles before vertex processing.
     */
    public GpuModel upload(CuboidModel model, long... commonMasks) {
        return upload(ModelMesher.bake(Objects.requireNonNull(model, "model"), commonMasks), model);
    }

    /**
     * Draws the rigid instances submitted after this call at their flat color, without the two directional
     * lights; {@link #begin} turns it off again.
     */
    public void setUnlit(boolean value) {
        unlit = value;
    }

    /**
     * Uploads rigid geometry drawn additively (source * alpha + destination, no depth writes) after everything else,
     * as vanilla draws lightning with {@code blendFunc(SRC_ALPHA, ONE)}; call outside a frame.
     */
    public GpuModel uploadAdditive(BakedModel model) {
        if (model.partCount() != 1) {
            throw new IllegalArgumentException("Additive geometry is a single rigid part.");
        }
        if (additivePipeline == null) {
            additivePipeline = renderer.createPipeline(modelSpec("model.vert", "model.frag", target)
                    .depth(true, false)
                    .blend(PipelineSpec.Blend.ADDITIVE)
                    .pushConstants(PUSH_BYTES)
                    .build());
        }
        GpuModel gpu = upload(model, null);
        gpu.additive = true;
        return gpu;
    }

    /** Uploads baked geometry for rigid (single-transform) instances, such as items; call outside a frame. */
    public GpuModel upload(BakedModel model) {
        if (model.partCount() != 1) {
            throw new IllegalArgumentException("Multi-part geometry needs its cuboid model for posing.");
        }
        return upload(model, null);
    }

    private GpuModel upload(BakedModel baked, CuboidModel cuboid) {
        if (models.size() >= (1 << 13)) {
            throw new IllegalStateException("Too many uploaded models for 13-bit model + 3-bit variant sort key.");
        }
        VulkanStaticBuffer buffer = renderer.createStaticBuffer(baked.data());
        GpuModel gpu = new GpuModel(this, models.size(), cuboid, baked.partCount(), buffer, baked.vertexBytes(),
                baked.indexCount(), baked.variants());
        models.add(gpu);
        return gpu;
    }

    /**
     * Overrides the two directional lights (world space, pointing toward the light) and ambient level. Defaults
     * match Minecraft's standard item lighting.
     */
    public void setLighting(float x0, float y0, float z0, float x1, float y1, float z1, float ambientLevel) {
        light0[0] = x0;
        light0[1] = y0;
        light0[2] = z0;
        light1[0] = x1;
        light1[1] = y1;
        light1[2] = z1;
        normalize(light0);
        normalize(light1);
        ambient = ambientLevel;
    }

    public void begin(VulkanFrame target, float[] viewProjectionMatrix) {
        frame = Objects.requireNonNull(target, "target");
        System.arraycopy(viewProjectionMatrix, 0, viewProjection, 0, 16);
        instanceCount = 0;
        skeletonRow = -1;
        skeleton.clear();
        frameTextures.clear();
        frameTextureSlots.clear();
        hasAdditive = false;
        glintedCount = 0;
        sortNeeded = false;
        lastSortKey = 0L;
        unlit = false;
    }

    /**
     * Queues one entity. {@code root} is the column-major model-to-world matrix; colors are ARGB. The overlay's
     * alpha blends its color over the texture (vanilla's hurt flash is 0x4CFF0000); light is a 0xRRGGBB
     * brightness multiplier, 0xFFFFFF for full bright.
     *
     * @return false when this frame's instance or stream budget is exhausted
     */
    public boolean submit(GpuModel model, VulkanSampledImage texture, ModelPose pose, float[] root,
                          int tintArgb, int overlayArgb, int lightRgb) {
        if (frame == null) {
            throw new IllegalStateException("Call begin() before submitting entities.");
        }
        return submit(model, texture, pose, root, tintArgb, overlayArgb, lightRgb, null, 0f);
    }

    /**
     * A posed entity with a glint over it (enchanted armor), or none when {@code glint} is null. {@code glintTime}
     * drives the effect's per-instance scroll: vanilla armor uses the wearer's ticksExisted plus the partial tick.
     */
    public boolean submit(GpuModel model, VulkanSampledImage texture, ModelPose pose, float[] root,
                          int tintArgb, int overlayArgb, int lightRgb, GlintEffect glint, float glintTime) {
        return submitInternal(model, texture, 0, pose, root, tintArgb, overlayArgb, lightRgb, glint, glintTime);
    }

    /**
     * Submits a posed entity sampling {@code layer} from a shared 2D {@link VulkanTexture} array. Instances
     * sharing the same model and array texture coalesce into one instanced draw even with distinct skins.
     */
    public boolean submitLayered(GpuModel model, VulkanTexture arrayTexture, int layer, ModelPose pose, float[] root,
                                 int tintArgb, int overlayArgb, int lightRgb) {
        if (arrayTexture.layers() <= 1) {
            return submitInternal(model, arrayTexture, 0, pose, root, tintArgb, overlayArgb, lightRgb, null, 0f);
        }
        return submitInternal(model, arrayTexture, layer, pose, root, tintArgb, overlayArgb, lightRgb, null, 0f);
    }

    private boolean submitInternal(GpuModel model, VulkanSampledImage texture, int layer, ModelPose pose, float[] root,
                                   int tintArgb, int overlayArgb, int lightRgb, GlintEffect glint, float glintTime) {
        if (frame == null) {
            throw new IllegalStateException("Call begin() before submitting entities.");
        }
        if (model.owner != this || model.model == null || pose.model() != model.model) {
            throw new IllegalArgumentException("Pose and model must match a cuboid model uploaded by this renderer.");
        }
        int headerRow;
        if (instanceCount >= MAX_INSTANCES) {
            headerRow = -1;
        } else if (skeletonRow >= 0 && skeleton.matches(pose, root)) {
            headerRow = allocateHeader(PoseMath.visibleMask(pose), skeletonRow, layer);
        } else {
            int parts = model.partCount;
            long offset = frame.allocate((1L + (long) parts * 3L) * MATRIX_ROW_BYTES, MATRIX_ROW_BYTES);
            if (offset < 0) {
                headerRow = -1;
            } else {
                headerRow = (int) (offset / MATRIX_ROW_BYTES);
                int matrixRow = headerRow + 1;
                long pointer = frame.streamPointer(offset);
                long visibleParts = PoseMath.visibleMask(pose);
                MemoryUtil.memPutInt(pointer, (int) visibleParts);
                MemoryUtil.memPutInt(pointer + 4, (int) (visibleParts >>> 32));
                MemoryUtil.memPutInt(pointer + 8, matrixRow);
                MemoryUtil.memPutInt(pointer + 12, layer);
                PoseMath.resolveAll(pose, root, matrices);
                long matrixPtr = pointer + MATRIX_ROW_BYTES;
                int floats = parts * PoseMath.FLOATS_PER_PART;
                for (int index = 0; index < floats; index++) {
                    MemoryUtil.memPutFloat(matrixPtr + (long) index * Float.BYTES, matrices[index]);
                }
                skeletonRow = matrixRow;
                skeleton.remember(pose, root);
                return queueHeader(model, texture, headerRow, visibleParts, tintArgb, overlayArgb, lightRgb, glint,
                        glintTime);
            }
        }
        return queueHeader(model, texture, headerRow, PoseMath.visibleMask(pose), tintArgb, overlayArgb, lightRgb,
                glint, glintTime);
    }

    /**
     * Writes the column-major 4x4 transform of {@code partIndex} under {@code pose} and {@code root} into
     * {@code outMat4}, reusing the already-resolved matrices from the current frame when {@code pose} and
     * {@code root} match the active skeleton.
     */
    public void skeletonPart(ModelPose pose, float[] root, int partIndex, float[] outMat4) {
        if (skeletonRow >= 0 && partIndex >= 0 && partIndex < pose.model().partCount()
                && skeleton.matches(pose, root)) {
            int base = partIndex * PoseMath.FLOATS_PER_PART;
            for (int row = 0; row < 3; row++) {
                for (int column = 0; column < 4; column++) {
                    outMat4[column * 4 + row] = matrices[base + row * 4 + column];
                }
            }
            outMat4[3] = 0f;
            outMat4[7] = 0f;
            outMat4[11] = 0f;
            outMat4[15] = 1f;
            return;
        }
        PoseMath.resolvePart(pose, root, partIndex, outMat4);
    }

    /** Allocates a standalone 16-byte header row pointing to {@code matrixRow}; returns header row or -1. */
    private int allocateHeader(long visibleParts, int matrixRow, int layer) {
        long offset = frame.allocate(MATRIX_ROW_BYTES, MATRIX_ROW_BYTES);
        if (offset < 0) {
            return -1;
        }
        long header = frame.streamPointer(offset);
        MemoryUtil.memPutInt(header, (int) visibleParts);
        MemoryUtil.memPutInt(header + 4, (int) (visibleParts >>> 32));
        MemoryUtil.memPutInt(header + 8, matrixRow);
        MemoryUtil.memPutInt(header + 12, layer);
        return (int) (offset / MATRIX_ROW_BYTES);
    }

    /**
     * Queues one rigid instance (an item): {@code root} is the column-major model-to-world (or model-to-eye)
     * matrix. Colors as for posed models.
     *
     * @return false when this frame's instance or stream budget is exhausted
     */
    public boolean submit(GpuModel model, VulkanSampledImage texture, float[] root, int tintArgb, int overlayArgb,
                          int lightRgb) {
        return submit(model, texture, root, tintArgb, overlayArgb, lightRgb, null);
    }

    /** A rigid instance, with vanilla's enchantment glint over it when {@code glint} is set. */
    public boolean submit(GpuModel model, VulkanSampledImage texture, float[] root, int tintArgb, int overlayArgb,
                          int lightRgb, boolean glint) {
        return submit(model, texture, root, tintArgb, overlayArgb, lightRgb, glint ? GlintEffect.ITEM : null);
    }

    /** A rigid instance with a glint over it, or none when {@code glint} is null. */
    public boolean submit(GpuModel model, VulkanSampledImage texture, float[] root, int tintArgb, int overlayArgb,
                          int lightRgb, GlintEffect glint) {
        if (frame == null) {
            throw new IllegalStateException("Call begin() before submitting models.");
        }
        if (model.owner != this || model.partCount != 1 || root.length != 16) {
            throw new IllegalArgumentException("Rigid instances need a single-part model and a 4x4 matrix.");
        }
        int headerRow = -1;
        if (instanceCount < MAX_INSTANCES) {
            // Coalesce the 1-row header and 3-row affine matrix into one stream allocation for rigid models.
            long offset = frame.allocate(4L * MATRIX_ROW_BYTES, MATRIX_ROW_BYTES);
            if (offset >= 0) {
                headerRow = (int) (offset / MATRIX_ROW_BYTES);
                long pointer = frame.streamPointer(offset);
                MemoryUtil.memPutInt(pointer, 1);
                MemoryUtil.memPutInt(pointer + 4, 0);
                MemoryUtil.memPutInt(pointer + 8, headerRow + 1);
                MemoryUtil.memPutInt(pointer + 12, 0);
                long m = pointer + MATRIX_ROW_BYTES;
                MemoryUtil.memPutFloat(m, root[0]);
                MemoryUtil.memPutFloat(m + 4, root[4]);
                MemoryUtil.memPutFloat(m + 8, root[8]);
                MemoryUtil.memPutFloat(m + 12, root[12]);
                MemoryUtil.memPutFloat(m + 16, root[1]);
                MemoryUtil.memPutFloat(m + 20, root[5]);
                MemoryUtil.memPutFloat(m + 24, root[9]);
                MemoryUtil.memPutFloat(m + 28, root[13]);
                MemoryUtil.memPutFloat(m + 32, root[2]);
                MemoryUtil.memPutFloat(m + 36, root[6]);
                MemoryUtil.memPutFloat(m + 40, root[10]);
                MemoryUtil.memPutFloat(m + 44, root[14]);
            }
        }
        return queueHeader(model, texture, headerRow, 1L, tintArgb, overlayArgb, lightRgb, glint, 0f);
    }

    /** Queues an instance whose header row is already written at {@code headerRow} (-1 on budget failure). */
    private boolean queueHeader(GpuModel model, VulkanSampledImage texture, int headerRow, long visibleParts,
                                int tintArgb, int overlayArgb, int lightRgb, GlintEffect glint, float glintTime) {
        if (headerRow < 0 || instanceCount >= MAX_INSTANCES) {
            droppedInstances++;
            return false;
        }
        int textureSlot = textureSlot(texture);
        int instance = instanceCount++;
        instanceModel[instance] = model.id;
        instanceMatrixRow[instance] = headerRow;
        instanceTint[instance] = abgr(tintArgb);
        instanceOverlay[instance] = abgr(overlayArgb);
        // The light word's alpha byte tells the shader to skip the directional lights (zero) or not (opaque).
        instanceLight[instance] = abgr((unlit ? 0 : 0xFF000000) | lightRgb);
        instanceGlint[instance] = glint;
        instanceGlintTime[instance] = glintTime;
        hasAdditive |= model.additive;
        if (glint != null) {
            glintedCount++;
        }
        int variant = model.variantFor(visibleParts);
        int modelVariant = (model.id << 3) | variant;
        long sortKey = ((long) modelVariant << 48) | ((long) textureSlot << 32) | instance;
        if (instance > 0 && (sortKey < lastSortKey)) {
            sortNeeded = true;
        }
        lastSortKey = sortKey;
        sortKeys[instance] = sortKey;
        return true;
    }

    /** Records instanced draws for everything submitted since {@link #begin}. */
    public void flush() {
        if (frame == null) {
            throw new IllegalStateException("Call begin() before flush().");
        }
        VulkanFrame target = frame;
        frame = null;
        if (instanceCount == 0) {
            return;
        }
        long instancesOffset = target.allocate((long) instanceCount * INSTANCE_BYTES, INSTANCE_BYTES);
        if (instancesOffset < 0) {
            droppedInstances += instanceCount;
            return;
        }
        if (sortNeeded) {
            Arrays.sort(sortKeys, 0, instanceCount);
        }
        long instances = target.streamPointer(instancesOffset);
        for (int sorted = 0; sorted < instanceCount; sorted++) {
            int instance = (int) (sortKeys[sorted] & 0xFFFF_FFFFL);
            long position = instances + (long) sorted * INSTANCE_BYTES;
            MemoryUtil.memPutInt(position, instanceMatrixRow[instance]);
            MemoryUtil.memPutInt(position + 4, instanceTint[instance]);
            MemoryUtil.memPutInt(position + 8, instanceOverlay[instance]);
            MemoryUtil.memPutInt(position + 12, instanceLight[instance]);
        }

        long fogOffset = target.allocate(FOG_BYTES, 16);
        if (fogOffset < 0) {
            droppedInstances += instanceCount;
            return;
        }
        long fogPtr = target.streamPointer(fogOffset);
        for (int index = 0; index < fog.length; index++) {
            MemoryUtil.memPutFloat(fogPtr + (long) index * Float.BYTES, fog[index]);
        }
        MemoryUtil.memPutFloat(fogPtr + 28, 0f);

        push.clear();
        for (int index = 0; index < 16; index++) {
            MemoryUtil.memPutFloat(pushAddress + (long) index * Float.BYTES, viewProjection[index]);
        }
        MemoryUtil.memPutLong(pushAddress + 64, target.streamAddress(instancesOffset));
        MemoryUtil.memPutLong(pushAddress + 72, target.streamAddress(0));
        MemoryUtil.memPutFloat(pushAddress + 80, light0[0]);
        MemoryUtil.memPutFloat(pushAddress + 84, light0[1]);
        MemoryUtil.memPutFloat(pushAddress + 88, light0[2]);
        MemoryUtil.memPutFloat(pushAddress + 92, linearOutput ? 1f : 0f);
        MemoryUtil.memPutFloat(pushAddress + 96, light1[0]);
        MemoryUtil.memPutFloat(pushAddress + 100, light1[1]);
        MemoryUtil.memPutFloat(pushAddress + 104, light1[2]);
        MemoryUtil.memPutFloat(pushAddress + 108, ambient);
        MemoryUtil.memPutLong(pushAddress + 112, target.streamAddress(fogOffset));
        push.limit(PUSH_BYTES);

        // Opaque and alpha-tested models first; additive ones last, over the finished scene.
        int passes = hasAdditive ? 2 : 1;
        for (int pass = 0; pass < passes; pass++) {
            boolean additive = pass == 1;
            VulkanPipeline boundPipeline = null;
            int runStart = 0;
            while (runStart < instanceCount) {
                long groupKey = sortKeys[runStart] >>> 32;
                int runEnd = runStart + 1;
                while (runEnd < instanceCount && (sortKeys[runEnd] >>> 32) == groupKey) {
                    runEnd++;
                }
                int modelVariant = (int) (groupKey >>> 16);
                GpuModel model = models.get(modelVariant >>> 3);
                int variant = modelVariant & 7;
                if (model.additive == additive) {
                    VulkanSampledImage texture = frameTextures.get((int) (groupKey & 0xFFFF));
                    VulkanPipeline desired = additive ? additivePipeline
                            : (texture instanceof VulkanTexture vt && vt.layers() > 1 ? arrayPipeline : pipeline);
                    if (boundPipeline != desired) {
                        target.bindPipeline(desired);
                        target.pushConstants(push);
                        boundPipeline = desired;
                    }
                    target.bindImage(texture);
                    target.bindVertices(0, model.buffer, 0);
                    target.bindIndices(model.buffer, model.indexOffset(variant));
                    target.drawIndexed(model.indexCount(variant), runEnd - runStart, 0, 0, runStart);
                }
                runStart = runEnd;
            }
        }
        flushGlint(target);
    }

    /**
     * Redraws glinted instances with each layer of their effect: grouped by effect, then model, so every layer of
     * every effect is a few instanced draws.
     */
    private void flushGlint(VulkanFrame target) {
        if (glintTexture == null || glintedCount == 0) {
            return;
        }
        frameGlints.clear();
        int glinted = 0;
        for (int sorted = 0; sorted < instanceCount; sorted++) {
            int instance = (int) (sortKeys[sorted] & 0xFFFF_FFFFL);
            GlintEffect effect = instanceGlint[instance];
            if (effect == null) {
                continue;
            }
            int slot = frameGlints.indexOf(effect);
            if (slot < 0) {
                if (frameGlints.size() == MAX_FRAME_GLINTS) {
                    continue;
                }
                slot = frameGlints.size();
                frameGlints.add(effect);
            }
            // The spare half of sortKeys holds each glinted instance as effect, model, texture, and its index.
            sortKeys[instanceCount + glinted] = (long) slot << 56 | (sortKeys[sorted] >>> 32) << 24 | instance;
            glinted++;
        }
        if (glinted == 0) {
            return;
        }
        long offset = target.allocate((long) glinted * INSTANCE_BYTES, INSTANCE_BYTES);
        if (offset < 0) {
            return;
        }
        Arrays.sort(sortKeys, instanceCount, instanceCount + glinted);
        long glintPtr = target.streamPointer(offset);
        for (int index = 0; index < glinted; index++) {
            int instance = (int) (sortKeys[instanceCount + index] & 0xFF_FFFFL);
            long position = glintPtr + (long) index * INSTANCE_BYTES;
            MemoryUtil.memPutInt(position, instanceMatrixRow[instance]);
            MemoryUtil.memPutFloat(position + 4, instanceGlintTime[instance]);
            MemoryUtil.memPutInt(position + 8, instanceTint[instance]);
            MemoryUtil.memPutInt(position + 12, instanceLight[instance]);
        }
        boolean gamma = target.beginGammaSpace();
        push.clear();
        push.limit(GLINT_PUSH_BYTES);
        MemoryUtil.memPutLong(pushAddress + 64, target.streamAddress(offset));
        int effectStart = 0;
        while (effectStart < glinted) {
            long slot = sortKeys[instanceCount + effectStart] >>> 56;
            int effectEnd = effectStart + 1;
            while (effectEnd < glinted && sortKeys[instanceCount + effectEnd] >>> 56 == slot) {
                effectEnd++;
            }
            GlintEffect effect = frameGlints.get((int) slot);
            if (isDualSquared(effect)) {
                long paramsOffset = target.allocate(DUAL_GLINT_PARAMS_BYTES, 16);
                if (paramsOffset >= 0) {
                    GlintEffect.Layer layer0 = effect.layers[0];
                    GlintEffect.Layer layer1 = effect.layers[1];
                    float scroll0 = layer0.scroll(glintTime);
                    float scroll1 = layer1.scroll(glintTime);
                    int flags = (gamma ? 0 : 1) | (effect.modelUv ? 2 : 0);
                    long paramsPtr = target.streamPointer(paramsOffset);
                    writeGlintLayerParams(paramsPtr, layer0, scroll0, flags);
                    writeGlintLayerParams(paramsPtr + 48, layer1, scroll1, 0f);
                    target.bindPipeline(dualGlintPipelines[gamma ? 0 : 1]);
                    target.bindImage(layer0.texture() == null ? glintTexture : layer0.texture());
                    push.limit(DUAL_GLINT_PUSH_BYTES);
                    MemoryUtil.memPutLong(pushAddress + 80, target.streamAddress(paramsOffset));
                    target.pushConstants(push);
                    drawGlintGroups(target, effectStart, effectEnd);
                    push.limit(GLINT_PUSH_BYTES);
                    effectStart = effectEnd;
                    continue;
                }
            }
            // Vanilla or custom multi-pass fallback.
            for (GlintEffect.Layer layer : effect.layers) {
                VulkanPipeline[] pipelines = glintPipelines.get(layer.blend());
                if (pipelines == null) {
                    continue;
                }
                target.bindPipeline(pipelines[gamma ? 0 : 1]);
                target.bindImage(layer.texture() == null ? glintTexture : layer.texture());
                float scroll = layer.scroll(glintTime);
                int flags = (gamma ? 0 : 1) | (effect.modelUv ? 2 : 0)
                        | (layer.blend() == PipelineSpec.Blend.SOURCE_SQUARED ? 4 : 0);
                MemoryUtil.memPutFloat(pushAddress + 80, layer.m00());
                MemoryUtil.memPutFloat(pushAddress + 84, layer.m10());
                MemoryUtil.memPutFloat(pushAddress + 88, layer.m01());
                MemoryUtil.memPutFloat(pushAddress + 92, layer.m11());
                MemoryUtil.memPutFloat(pushAddress + 96, layer.scrollX() * scroll);
                MemoryUtil.memPutFloat(pushAddress + 100, layer.scrollY() * scroll);
                MemoryUtil.memPutFloat(pushAddress + 104, layer.driftX());
                MemoryUtil.memPutFloat(pushAddress + 108, layer.driftY());
                MemoryUtil.memPutFloat(pushAddress + 112, layer.tint()[0]);
                MemoryUtil.memPutFloat(pushAddress + 116, layer.tint()[1]);
                MemoryUtil.memPutFloat(pushAddress + 120, layer.tint()[2]);
                MemoryUtil.memPutFloat(pushAddress + 124, flags);
                // Push constants and base instance address once per layer; per-group draws select via firstInstance.
                target.pushConstants(push);
                drawGlintGroups(target, effectStart, effectEnd);
            }
            effectStart = effectEnd;
        }
        if (gamma) {
            target.endGammaSpace();
        }
        push.limit(PUSH_BYTES);
    }

    private void drawGlintGroups(VulkanFrame target, int effectStart, int effectEnd) {
        int runStart = effectStart;
        while (runStart < effectEnd) {
            long group = sortKeys[instanceCount + runStart] >>> 24 & 0xFFFF_FFFFL;
            int runEnd = runStart + 1;
            while (runEnd < effectEnd && (sortKeys[instanceCount + runEnd] >>> 24 & 0xFFFF_FFFFL) == group) {
                runEnd++;
            }
            int modelVariant = (int) (group >>> 16);
            GpuModel gpu = models.get(modelVariant >>> 3);
            int variant = modelVariant & 7;
            target.bindImage(1, frameTextures.get((int) (group & 0xFFFF)));
            target.bindVertices(0, gpu.buffer, 0);
            target.bindIndices(gpu.buffer, gpu.indexOffset(variant));
            target.drawIndexed(gpu.indexCount(variant), runEnd - runStart, 0, 0, runStart);
            runStart = runEnd;
        }
    }

    static boolean isDualSquared(GlintEffect effect) {
        return effect != null
                && effect.layers.length == 2
                && effect.layers[0].blend() == PipelineSpec.Blend.SOURCE_SQUARED
                && effect.layers[1].blend() == PipelineSpec.Blend.SOURCE_SQUARED
                && effect.layers[0].texture() == effect.layers[1].texture();
    }

    private static void writeGlintLayerParams(long ptr, GlintEffect.Layer layer, float scroll, float wTint) {
        MemoryUtil.memPutFloat(ptr, layer.m00());
        MemoryUtil.memPutFloat(ptr + 4, layer.m10());
        MemoryUtil.memPutFloat(ptr + 8, layer.m01());
        MemoryUtil.memPutFloat(ptr + 12, layer.m11());
        MemoryUtil.memPutFloat(ptr + 16, layer.scrollX() * scroll);
        MemoryUtil.memPutFloat(ptr + 20, layer.scrollY() * scroll);
        MemoryUtil.memPutFloat(ptr + 24, layer.driftX());
        MemoryUtil.memPutFloat(ptr + 28, layer.driftY());
        MemoryUtil.memPutFloat(ptr + 32, layer.tint()[0]);
        MemoryUtil.memPutFloat(ptr + 36, layer.tint()[1]);
        MemoryUtil.memPutFloat(ptr + 40, layer.tint()[2]);
        MemoryUtil.memPutFloat(ptr + 44, wTint);
    }

    /** Entities skipped because a frame's instance or stream budget ran out (diagnostic counter). */
    public int droppedInstances() {
        return droppedInstances;
    }

    /**
     * Frees one uploaded model outside a frame (its buffer goes once the GPU is done with it); its id is not reused.
     * Drawing it afterwards is an error.
     */
    public void release(GpuModel model) {
        if (model.owner != this || models.get(model.id) != model) {
            throw new IllegalArgumentException("Model was not uploaded by this renderer or is already released.");
        }
        models.set(model.id, null);
        model.buffer.close();
    }

    @Override
    public void close() {
        for (GpuModel model : models) {
            if (model != null) {
                model.buffer.close();
            }
        }
        models.clear();
        for (VulkanPipeline[] pipelines : glintPipelines.values()) {
            pipelines[0].close();
            pipelines[1].close();
        }
        dualGlintPipelines[0].close();
        dualGlintPipelines[1].close();
        arrayPipeline.close();
        pipeline.close();
        if (additivePipeline != null) {
            additivePipeline.close();
        }
        MemoryUtil.memFree(push);
    }

    private int textureSlot(VulkanSampledImage texture) {
        Objects.requireNonNull(texture, "texture");
        int slot = frameTextureSlots.getInt(texture);
        if (slot >= 0) {
            return slot;
        }
        if (frameTextures.size() == 0xFFFF) {
            throw new IllegalStateException("Too many distinct entity textures in one frame.");
        }
        slot = frameTextures.size();
        frameTextures.add(texture);
        frameTextureSlots.put(texture, slot);
        return slot;
    }

    private static final Hash.Strategy<VulkanSampledImage> IDENTITY = new Hash.Strategy<>() {
        @Override
        public int hashCode(VulkanSampledImage image) {
            return System.identityHashCode(image);
        }

        @Override
        public boolean equals(VulkanSampledImage a, VulkanSampledImage b) {
            return a == b;
        }
    };

    private static Object2IntOpenCustomHashMap<VulkanSampledImage> slotMap() {
        Object2IntOpenCustomHashMap<VulkanSampledImage> map = new Object2IntOpenCustomHashMap<>(64, IDENTITY);
        map.defaultReturnValue(-1);
        return map;
    }

    /** ARGB to the little-endian RGBA8 word that unpackUnorm4x8 reads as (r, g, b, a). */
    private static int abgr(int argb) {
        return (argb & 0xFF00FF00) | ((argb >>> 16) & 0xFF) | ((argb & 0xFF) << 16);
    }

    private static void normalize(float[] vector) {
        float length = (float) Math.sqrt(vector[0] * vector[0] + vector[1] * vector[1] + vector[2] * vector[2]);
        if (length > 0f) {
            vector[0] /= length;
            vector[1] /= length;
            vector[2] /= length;
        }
    }

    /** A model uploaded to one {@link ModelRenderer}. */
    public static final class GpuModel {
        private final ModelRenderer owner;
        private final int id;
        private final CuboidModel model;
        private final int partCount;
        private final VulkanStaticBuffer buffer;
        private final int vertexBytes;
        private final int indexCount;
        private final long[] variantMasks;
        private final int[] variantOffsets;
        private final int[] variantCounts;
        private boolean additive;

        private GpuModel(ModelRenderer owner, int id, CuboidModel model, int partCount, VulkanStaticBuffer buffer,
                         int vertexBytes, int indexCount, List<BakedModel.IndexVariant> variants) {
            this.owner = owner;
            this.id = id;
            this.model = model;
            this.partCount = partCount;
            this.buffer = buffer;
            this.vertexBytes = vertexBytes;
            this.indexCount = indexCount;
            int n = variants.size();
            this.variantMasks = new long[n];
            this.variantOffsets = new int[n + 1];
            this.variantCounts = new int[n + 1];
            this.variantOffsets[0] = vertexBytes;
            this.variantCounts[0] = indexCount;
            for (int i = 0; i < n; i++) {
                BakedModel.IndexVariant v = variants.get(i);
                this.variantMasks[i] = v.visibleMask();
                this.variantOffsets[i + 1] = v.indexByteOffset();
                this.variantCounts[i + 1] = v.indexCount();
            }
        }

        int variantFor(long visibleMask) {
            for (int i = 0; i < variantMasks.length; i++) {
                if (variantMasks[i] == visibleMask) {
                    return i + 1;
                }
            }
            return 0;
        }

        int indexOffset(int variant) {
            return variantOffsets[variant];
        }

        int indexCount(int variant) {
            return variantCounts[variant];
        }

        /** The cuboid model instances are posed with, or null for rigid geometry. */
        public CuboidModel model() {
            return model;
        }
    }
}
