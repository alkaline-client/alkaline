package alkaline.clientapp;

import alkaline.protocol.modern.ModernDigging;
import alkaline.protocol.modern.ModernEntities;
import alkaline.protocol.modern.ModernInventory;
import alkaline.protocol.modern.ModernItemStack;
import alkaline.protocol.modern.ModernPlayerList;
import alkaline.protocol.modern.ModernScoreboard;
import alkaline.protocol.modern.ModernWorld;
import alkaline.renderer.asset.AssetSource;
import alkaline.renderer.image.ImageDecoder;
import alkaline.renderer.image.ImageSampling;
import alkaline.renderer.image.RgbaImage;
import alkaline.renderer.math.Mat4;
import alkaline.renderer.model.BakedModel;
import alkaline.renderer.model.CuboidModel;
import alkaline.renderer.model.EntityModels;
import alkaline.renderer.model.FirstPersonArm;
import alkaline.renderer.model.FirstPersonItem;
import alkaline.renderer.model.ItemDefinition;
import alkaline.renderer.model.ItemModels;
import alkaline.renderer.model.ModelBox;
import alkaline.renderer.model.ModelPose;
import alkaline.renderer.model.ObjectModels;
import alkaline.renderer.model.ProjectileModels;
import alkaline.renderer.vulkan.model.GlintEffect;
import alkaline.renderer.vulkan.model.ModelRenderer;
import alkaline.renderer.vulkan.model.QuadRenderer;
import alkaline.renderer.vulkan.resource.RenderTargetFormat;
import alkaline.renderer.vulkan.resource.TextureOptions;
import alkaline.renderer.vulkan.resource.VulkanFrame;
import alkaline.renderer.vulkan.resource.VulkanRenderer;
import alkaline.renderer.vulkan.resource.VulkanTexture;
import alkaline.renderer.vulkan.world.WorldRenderer;
import alkaline.renderer.world.ModernBlockPalette;
import alkaline.version.EntityTable;
import alkaline.version.Registries;
import alkaline.version.ShapeTable;
import alkaline.version.StateTable;
import alkaline.version.VersionData;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * Renders 26.3+ / modern tracked entities (remote players with skins, armor and held items, mobs using
 * {@link EntityModels}, dropped item entities, arrows and XP orbs), entity shadows, hurt flashes, arm swings,
 * first-person mainhand and offhand rendering, team-formatted name tags + {@code BELOW_NAME} scores, and
 * block-breaking crack overlays.
 */
final class ModernEntityRenderer implements AutoCloseable {
    private static final int UPLOADS_PER_FRAME = 6;
    private int uploadCap = UPLOADS_PER_FRAME;

    void uploadCap(int cap) {
        this.uploadCap = Math.max(1, cap);
    }
    private static final int MAX_TEXTURES = 256;
    private static final int MAX_SKINS = 128;
    private static final int MAX_ITEMS = 128;
    private static final TextureOptions NEAREST = new TextureOptions(ImageSampling.NEAREST, false, false, 1);
    private static final TextureOptions LINEAR = new TextureOptions(ImageSampling.LINEAR, false, false, 1);
    private static final ItemDefinition.Display HAND_DISPLAY = new ItemDefinition.Display(
            0f, 0f, 0f, 0f, 0f, 0f, 0.85f, 0.85f, 0.85f);
    private static final String[] ARMOR_PREFIXES = {
            "leather_", "chainmail_", "iron_", "golden_", "diamond_", "netherite_", "copper_"
    };
    private static final Map<String, String[]> ARMOR_PATHS = buildArmorPaths();
    private static final int OUTER_HELMET_MASK = (1 << EntityModels.HEAD) | (1 << EntityModels.HAT);
    private static final int OUTER_CHEST_MASK =
            (1 << EntityModels.BODY) | (1 << EntityModels.RIGHT_ARM) | (1 << EntityModels.LEFT_ARM);
    private static final int OUTER_BOOTS_MASK = (1 << EntityModels.RIGHT_LEG) | (1 << EntityModels.LEFT_LEG);

    private static final class AnimState {
        double prevX;
        double prevY;
        double prevZ;
        float prevLimbSwing;
        float prevLimbAmount;
        float limbSwing;
        float limbAmount;
        long tick;

        AnimState(double prevX, double prevY, double prevZ, float limbSwing, float limbAmount, long tick) {
            this.prevX = prevX;
            this.prevY = prevY;
            this.prevZ = prevZ;
            this.prevLimbSwing = limbSwing;
            this.prevLimbAmount = limbAmount;
            this.limbSwing = limbSwing;
            this.limbAmount = limbAmount;
            this.tick = tick;
        }
    }

    private record Visual(EntityModels.Kind kind, String primaryTexture, String fallbackTexture) {
    }

    private record GpuItem(ModelRenderer.GpuModel model, VulkanTexture texture) {
    }

    private static final Visual CUBE_VISUAL = new Visual(null, null, null);

    private final VulkanRenderer renderer;
    private final AssetSource assets;
    private final Skins skins;
    private final ModernItemCatalog catalog;
    private final Registries.Registry entityTypes;
    private final Registries.Registry itemRegistry;
    private final ModelRenderer models;
    private final QuadRenderer quads;
    private final NameTagRenderer labels;

    private final Map<EntityModels.Kind, ModelRenderer.GpuModel> gpu = new EnumMap<>(EntityModels.Kind.class);
    private final Map<EntityModels.Kind, ModelPose> poses = new EnumMap<>(EntityModels.Kind.class);
    private final ModelPose armorOuter;
    private final ModelPose armorInner;
    private final ModelRenderer.GpuModel cubeModel;
    private final ModelPose cubePose;
    private final ModelRenderer.GpuModel arrowModel;
    private final ModelRenderer.GpuModel xpOrbModel;
    private final VulkanTexture white;
    private final VulkanTexture shadowTex;
    private final VulkanTexture glintTex;
    private final VulkanTexture[] destroyStages = new VulkanTexture[10];
    private boolean destroyRequested;
    private boolean destroyLoaded;

    private final LinkedHashMap<String, VulkanTexture> textures = new LinkedHashMap<>(64, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, VulkanTexture> eldest) {
            if (size() > MAX_TEXTURES) {
                eldest.getValue().close();
                return true;
            }
            return false;
        }
    };
    private final Set<String> failedTextures = new HashSet<>();
    private final ArrayDeque<String> pendingTextures = new ArrayDeque<>();

    private final LinkedHashMap<String, GpuItem> itemModels = new LinkedHashMap<>(64, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, GpuItem> eldest) {
            if (size() > MAX_ITEMS) {
                models.release(eldest.getValue().model());
                eldest.getValue().texture().close();
                return true;
            }
            return false;
        }
    };
    private final Set<String> failedItems = new HashSet<>();
    private final Map<String, RgbaImage> pendingItems = new LinkedHashMap<>();

    private final SkinAtlas skinAtlas;
    private final LinkedHashMap<String, VulkanTexture> skinTextures = new LinkedHashMap<>(32, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, VulkanTexture> eldest) {
            if (size() > MAX_SKINS) {
                eldest.getValue().close();
                return true;
            }
            return false;
        }
    };
    private final Map<String, Skins.Reference> references = new HashMap<>();
    private final Map<String, Skins.Skin> skinUploads = new HashMap<>();

    private final Map<Integer, AnimState> animStates = new HashMap<>();
    private final EntityModels.Motion motion = new EntityModels.Motion();
    private final float[] root = new float[16];
    private final float[] itemRoot = new float[16];
    private final float[] light0 = new float[3];
    private final float[] light1 = new float[3];
    private Visual[] visualCache = new Visual[256];
    private byte[] typeKindCache = new byte[256];
    private AnimState selfAnim;
    private boolean lastSlim;
    private int skinLayer = -1;
    private boolean needDefaultSteve;
    private boolean needDefaultAlex;
    private final java.util.ArrayList<ModernEntities.Entity> activeEntities = new java.util.ArrayList<>();
    private final VulkanTexture[] outerArmorTex = new VulkanTexture[3];
    private final int[] outerArmorTint = new int[3];
    private final GlintEffect[] outerArmorGlint = new GlintEffect[3];
    private final int[] outerArmorMask = new int[3];

    private static final byte TYPE_OTHER = 1;
    private static final byte TYPE_PLAYER = 2;
    private static final byte TYPE_ITEM = 3;
    private static final byte TYPE_ARROW = 4;
    private static final byte TYPE_XP_ORB = 5;
    private static final byte TYPE_TRIDENT = 6;
    private static final byte TYPE_SPRITE_PROJECTILE = 7;

    ModernEntityRenderer(VulkanRenderer renderer, AssetSource assets, RenderTargetFormat format,
                         Skins skins, VersionData version, ModernItemCatalog catalog) {
        this.renderer = Objects.requireNonNull(renderer, "renderer");
        this.assets = assets;
        this.skins = Objects.requireNonNull(skins, "skins");
        this.catalog = catalog;
        this.entityTypes = version.registries().get("entity_type");
        this.itemRegistry = version.registries().get("item");
        this.models = new ModelRenderer(renderer, format);
        this.skinAtlas = new SkinAtlas(renderer);
        this.quads = new QuadRenderer(renderer, format);
        this.labels = new NameTagRenderer(renderer, assets, quads);
        CuboidModel cube = CuboidModel.builder("modern_cube", 16, 16)
                .part("cube", null, 0f, 0f, 0f, new ModelBox(0, 0, -2f, -2f, -2f, 4, 4, 4, 0f, false))
                .build();
        this.cubeModel = models.upload(cube);
        this.cubePose = new ModelPose(cube);
        this.arrowModel = models.upload(ProjectileModels.arrow());
        this.xpOrbModel = models.upload(ObjectModels.experienceOrb(0));
        long helmetMask = (1L << EntityModels.HEAD) | (1L << EntityModels.HAT);
        long chestMask = (1L << EntityModels.BODY) | (1L << EntityModels.RIGHT_ARM) | (1L << EntityModels.LEFT_ARM);
        long leggingsMask = (1L << EntityModels.BODY) | (1L << EntityModels.RIGHT_LEG) | (1L << EntityModels.LEFT_LEG);
        long bootsMask = (1L << EntityModels.RIGHT_LEG) | (1L << EntityModels.LEFT_LEG);
        for (EntityModels.Kind kind : EntityModels.Kind.values()) {
            CuboidModel model = modernModel(kind);
            if (kind == EntityModels.Kind.ARMOR_OUTER) {
                gpu.put(kind, models.upload(model,
                        helmetMask, chestMask, bootsMask,
                        helmetMask | chestMask, helmetMask | bootsMask, chestMask | bootsMask,
                        helmetMask | chestMask | bootsMask));
            } else if (kind == EntityModels.Kind.ARMOR_INNER) {
                gpu.put(kind, models.upload(model, leggingsMask));
            } else {
                gpu.put(kind, models.upload(model));
            }
            poses.put(kind, new ModelPose(model));
        }
        this.armorOuter = new ModelPose(modernModel(EntityModels.Kind.ARMOR_OUTER));
        this.armorInner = new ModelPose(modernModel(EntityModels.Kind.ARMOR_INNER));
        this.white = renderer.createTexture(new RgbaImage(1, 1, new byte[]{-1, -1, -1, -1}), NEAREST);
        this.shadowTex = loadTexture("assets/minecraft/textures/misc/shadow.png", LINEAR);
        VulkanTexture loadedGlint = loadTexture("assets/minecraft/textures/misc/enchanted_glint_item.png",
                new TextureOptions(ImageSampling.LINEAR, false, true, 1));
        if (loadedGlint == null) {
            loadedGlint = loadTexture("assets/minecraft/textures/misc/enchanted_item_glint.png",
                    new TextureOptions(ImageSampling.LINEAR, false, true, 1));
        }
        this.glintTex = loadedGlint;
        this.models.prepare(GlintEffect.ITEM);
    }

    /** 26.3+ updated UV sheet sizes for several mobs relative to 1.8.9's CuboidModel defaults. */
    private static CuboidModel modernModel(EntityModels.Kind kind) {
        CuboidModel model = EntityModels.model(kind);
        return switch (kind) {
            case PIG, COW, RABBIT, MAGMA_CUBE, HORSE -> model.withTextureSize(64, 64);
            case BAT -> model.withTextureSize(32, 32);
            case BOAT -> model.withTextureSize(128, 64);
            default -> model;
        };
    }

    /** Uploads a bounded batch of newly seen textures, extruded item models, and player skins outside the render pass. */
    void beforeFrame() {
        skinAtlas.beginFrame();
        renderer.batchUploads(() -> {
            labels.beforeFrame();
            for (int i = 0; i < uploadCap && !pendingTextures.isEmpty(); i++) {
                String path = pendingTextures.poll();
                if (textures.containsKey(path) || failedTextures.contains(path)) {
                    continue;
                }
                VulkanTexture tex = loadTexture("assets/minecraft/textures/" + path + ".png", NEAREST);
                if (tex == null) {
                    failedTextures.add(path);
                } else {
                    textures.put(path, tex);
                }
            }
            if (!pendingItems.isEmpty()) {
                int uploaded = 0;
                var it = pendingItems.entrySet().iterator();
                while (it.hasNext() && uploaded < uploadCap) {
                    Map.Entry<String, RgbaImage> entry = it.next();
                    it.remove();
                    String key = entry.getKey();
                    if (itemModels.containsKey(key) || failedItems.contains(key)) {
                        continue;
                    }
                    RgbaImage img = entry.getValue();
                    if (img == null) {
                        failedItems.add(key);
                        continue;
                    }
                    try {
                        BakedModel baked = ItemModels.extrude(key, img);
                        ModelRenderer.GpuModel gpuModel = models.upload(baked);
                        VulkanTexture tex = renderer.createTexture(img, NEAREST);
                        itemModels.put(key, new GpuItem(gpuModel, tex));
                        uploaded++;
                    } catch (RuntimeException failure) {
                        failedItems.add(key);
                    }
                }
            }
            if (needDefaultSteve && skinAtlas.needsDefault(false)) {
                needDefaultSteve = false;
                RgbaImage img = decodeImage("assets/minecraft/textures/entity/player/wide/steve.png");
                if (img == null) {
                    img = decodeImage("assets/minecraft/textures/entity/steve.png");
                }
                if (SkinAtlas.supports(img)) {
                    skinAtlas.uploadDefault(false, img);
                }
            }
            if (needDefaultAlex && skinAtlas.needsDefault(true)) {
                needDefaultAlex = false;
                RgbaImage img = decodeImage("assets/minecraft/textures/entity/player/slim/alex.png");
                if (img == null) {
                    img = decodeImage("assets/minecraft/textures/entity/alex.png");
                }
                if (SkinAtlas.supports(img)) {
                    skinAtlas.uploadDefault(true, img);
                }
            }
            if (!skinUploads.isEmpty()) {
                int uploaded = 0;
                var it = skinUploads.entrySet().iterator();
                while (it.hasNext() && uploaded < uploadCap) {
                    Map.Entry<String, Skins.Skin> entry = it.next();
                    it.remove();
                    RgbaImage img = entry.getValue().image();
                    if (SkinAtlas.supports(img) && skinAtlas.upload(entry.getKey(), img) >= 0) {
                        uploaded++;
                        continue;
                    }
                    skinTextures.put(entry.getKey(), renderer.createTexture(img, NEAREST));
                    uploaded++;
                }
            }
            if (destroyRequested && !destroyLoaded && assets != null) {
                destroyLoaded = true;
                for (int stage = 0; stage < destroyStages.length; stage++) {
                    destroyStages[stage] = loadTexture("assets/minecraft/textures/block/destroy_stage_" + stage + ".png",
                            NEAREST);
                }
            }
        });
    }

    void drawEntities(VulkanFrame frame, float[] viewProjection, ModernPlay play, WorldRenderer world,
                      double eyeX, double eyeY, double eyeZ, float[] fog, int[] lightmap,
                      int hitArgb, boolean drawShadows, float partialTick, boolean drawSelf) {
        var entities = play.session().entities().all();
        if (entities.isEmpty() && (!drawSelf || !play.placed())) {
            animStates.clear();
            return;
        }
        ModernWorld sessionWorld = play.session().world();
        long tick = play.ticks();
        long nowMillis = System.currentTimeMillis();
        models.setFog(fog);
        models.setLighting(0.2f, 1.0f, -0.7f, -0.2f, 1.0f, 0.7f, 0.4f);
        if (glintTex != null) {
            models.setGlint(glintTex, nowMillis);
        }
        models.begin(frame, viewProjection);

        activeEntities.clear();
        for (ModernEntities.Entity entity : entities) {
            if ((entity.sharedFlags() & 0x20) != 0) {
                continue; // invisible
            }
            activeEntities.add(entity);
            AnimState anim = advanceAnim(entity, tick);
            double ex = entity.prevX() + (entity.x() - entity.prevX()) * partialTick;
            double ey = entity.prevY() + (entity.y() - entity.prevY()) * partialTick;
            double ez = entity.prevZ() + (entity.z() - entity.prevZ()) * partialTick;
            float rx = (float) (ex - eyeX);
            float ry = (float) (ey - eyeY);
            float rz = (float) (ez - eyeZ);
            float halfW = (float) Math.max(0.3, entity.width() * 0.5) + 0.35f;
            float height = (float) Math.max(0.5, entity.height()) + 0.35f;
            int bx = (int) Math.floor(ex);
            int by = (int) Math.floor(ey + Math.max(0.2, entity.height() * 0.5));
            int bz = (int) Math.floor(ez);
            if (!world.sectionReached(Math.floorDiv(bx, 16), Math.floorDiv(by, 16), Math.floorDiv(bz, 16))
                    || !world.boxInFrustum(rx - halfW, ry - 0.25f, rz - halfW, rx + halfW, ry + height, rz + halfW)) {
                continue;
            }
            int packedLight = sessionWorld.light(bx, by, bz);
            int lightRgb = lightmap[(packedLight >> 4 & 15) * 16 + (packedLight & 15)];
            int overlay = entity.hurtTicks() > 0 ? hitArgb : 0;

            float bodyYaw = lerpAngle(entity.prevYaw(), entity.yaw(), partialTick);
            float headYaw = lerpAngle(entity.prevHeadYaw(), entity.headYaw(), partialTick);
            float headPitch = entity.prevPitch() + (entity.pitch() - entity.prevPitch()) * partialTick;
            float swing = entity.swingProgress(partialTick);

            byte specialType = classifyType(entity.type());
            if (entity.isPlayer() || specialType == TYPE_PLAYER) {
                VulkanTexture tex = playerTexture(entity.uuid(), play.players().get(entity.uuid()));
                EntityModels.Kind kind = lastSlim ? EntityModels.Kind.PLAYER_SLIM : EntityModels.Kind.PLAYER;
                ModelPose posed = renderCuboid(kind, tex, skinLayer, entity.id(), entity.sharedFlags(),
                        entity.vehicle() >= 0, entity.onGround(), entity.scale(), bodyYaw, headYaw, headPitch, swing,
                        anim, rx, ry, rz, tick, partialTick, overlay, lightRgb);
                if (posed != null) {
                    renderHeldItem(posed, EntityModels.RIGHT_ARM, entity.equipment(0), false, lightRgb);
                    renderHeldItem(posed, EntityModels.LEFT_ARM, entity.equipment(1), true, lightRgb);
                    renderArmor(posed, entity.equipment(5), entity.equipment(4), entity.equipment(3), entity.equipment(2),
                            overlay, lightRgb);
                }
                continue;
            }
            if (specialType == TYPE_ITEM) {
                renderDroppedItem(entity.itemStack(), rx, ry, rz, tick + partialTick + entity.id() * 0.37f, lightRgb);
                continue;
            }
            if (specialType == TYPE_ARROW || specialType == TYPE_TRIDENT) {
                Mat4.identity(root);
                Mat4.translate(root, rx, ry, rz, root);
                Mat4.rotate(root, (float) Math.toRadians(bodyYaw - 90f), 0f, 1f, 0f, root);
                Mat4.rotate(root, (float) Math.toRadians(headPitch), 0f, 0f, 1f, root);
                VulkanTexture tex = specialType == TYPE_TRIDENT
                        ? texture("entity/trident", "entity/projectiles/arrow")
                        : texture("entity/projectiles/arrow", "entity/arrow");
                models.submit(arrowModel, tex != null ? tex : white, root, 0xFFFFFFFF, 0, lightRgb);
                continue;
            }
            if (specialType == TYPE_SPRITE_PROJECTILE) {
                renderProjectileSprite(entity, rx, ry, rz, tick + partialTick + entity.id() * 0.37f, lightRgb);
                continue;
            }
            if (specialType == TYPE_XP_ORB) {
                Mat4.identity(root);
                Mat4.translate(root, rx, ry + 0.1f, rz, root);
                Mat4.rotate(root, (float) Math.toRadians((tick + partialTick) * 6f), 0f, 1f, 0f, root);
                Mat4.scale(root, 0.3f, 0.3f, 0.3f, root);
                VulkanTexture tex = texture("entity/experience_orb", null);
                models.submit(xpOrbModel, tex != null ? tex : white, root, 0xFF88FF44, 0, lightRgb);
                continue;
            }
            Visual visual = cachedVisual(entity.type(), entity.facts());
            if (visual.kind() == null) {
                float scale = (float) Math.max(0.5, Math.min(2.0, entity.width() / 0.25));
                Mat4.identity(root);
                Mat4.translate(root, rx, ry + (float) (entity.height() * 0.5), rz, root);
                Mat4.rotate(root, (float) Math.toRadians(-bodyYaw), 0f, 1f, 0f, root);
                Mat4.scale(root, scale, scale, scale, root);
                VulkanTexture tex = visual.primaryTexture() != null
                        ? texture(visual.primaryTexture(), visual.fallbackTexture()) : null;
                models.submit(cubeModel, tex != null ? tex : white, cubePose, root, 0xFFFFFFFF, overlay, lightRgb);
                continue;
            }
            VulkanTexture tex = texture(visual.primaryTexture(), visual.fallbackTexture());
            VulkanTexture resolvedTex = tex != null ? tex : white;
            ModelPose posed = renderCuboid(visual.kind(), resolvedTex, entity.id(), entity.sharedFlags(),
                    entity.vehicle() >= 0, entity.onGround(), entity.scale(), bodyYaw, headYaw, headPitch, swing,
                    anim, rx, ry, rz, tick, partialTick, overlay, lightRgb);
            if (posed != null && isBiped(visual.kind())) {
                renderHeldItem(posed, EntityModels.RIGHT_ARM, entity.equipment(0), false, lightRgb);
                renderHeldItem(posed, EntityModels.LEFT_ARM, entity.equipment(1), true, lightRgb);
                renderArmor(posed, entity.equipment(5), entity.equipment(4), entity.equipment(3), entity.equipment(2),
                        overlay, lightRgb);
            }
            if (visual.kind() == EntityModels.Kind.SHEEP) {
                VulkanTexture wool = texture("entity/sheep/sheep_wool", null);
                if (wool != null) {
                    renderCuboid(EntityModels.Kind.SHEEP_WOOL, wool, entity.id(), entity.sharedFlags(),
                            entity.vehicle() >= 0, entity.onGround(), entity.scale(), bodyYaw, headYaw, headPitch,
                            swing, anim, rx, ry, rz, tick, partialTick, overlay, lightRgb);
                }
            } else if (visual.kind() == EntityModels.Kind.SLIME) {
                renderCuboid(EntityModels.Kind.SLIME_OUTER, resolvedTex, entity.id(), entity.sharedFlags(),
                        entity.vehicle() >= 0, entity.onGround(), entity.scale(), bodyYaw, headYaw, headPitch,
                        swing, anim, rx, ry, rz, tick, partialTick, overlay, lightRgb);
            }
        }
        if (drawSelf && play.placed()) {
            double sx = play.eyeX(partialTick);
            double sy = play.feetY(partialTick);
            double sz = play.eyeZ(partialTick);
            AnimState anim = advanceSelfAnim(play.movement().x(), play.movement().y(), play.movement().z(), tick);
            float rx = (float) (sx - eyeX);
            float ry = (float) (sy - eyeY);
            float rz = (float) (sz - eyeZ);
            int bx = (int) Math.floor(sx);
            int by = (int) Math.floor(sy + 0.9);
            int bz = (int) Math.floor(sz);
            int packedLight = sessionWorld.light(bx, by, bz);
            int lightRgb = lightmap[(packedLight >> 4 & 15) * 16 + (packedLight & 15)];
            VulkanTexture tex = playerTexture(play.self(), play.players().get(play.self()));
            EntityModels.Kind kind = lastSlim ? EntityModels.Kind.PLAYER_SLIM : EntityModels.Kind.PLAYER;
            int selfFlags = (play.movement().crouching() ? 0x02 : 0) | (play.movement().sprinting() ? 0x08 : 0);
            int selfOverlay = play.hurtTicks() > 0 ? hitArgb : 0;
            float selfSwing = play.combat().swingProgress(partialTick);
            ModelPose posed = renderCuboid(kind, tex, skinLayer, -1, selfFlags, play.riding(),
                    play.movement().onGround(), 1.0, play.yaw(), play.yaw(), play.pitch(), selfSwing, anim,
                    rx, ry, rz, tick, partialTick, selfOverlay, lightRgb);
            if (posed != null) {
                ModernInventory inv = play.session().inventory();
                renderHeldItem(posed, EntityModels.RIGHT_ARM, inv.heldItem(), false, lightRgb);
                renderHeldItem(posed, EntityModels.LEFT_ARM, inv.playerSlot(ModernInventory.OFFHAND), true, lightRgb);
                renderArmor(posed, inv.playerSlot(5), inv.playerSlot(6), inv.playerSlot(7), inv.playerSlot(8),
                        selfOverlay, lightRgb);
            }
        }
        models.flush();
        if (drawShadows && shadowTex != null) {
            drawEntityShadows(frame, viewProjection, play, world, eyeX, eyeY, eyeZ, partialTick, drawSelf);
        }
        animStates.values().removeIf(state -> state.tick != tick);
    }

    /** Renders the first-person mainhand (arm or held item) and offhand item (mirrored left). */
    void renderHand(VulkanFrame frame, ModernPlay play, ModernItemStack mainStack, ModernItemStack offStack,
                    float mainEquip, float offEquip, float swingProgress, int swingHand,
                    float pitch, float yaw, float armPitchLag, float armYawLag,
                    FirstPersonItem.Use mainUse, boolean usingMain, float mainUseLeft, int mainMaxUse,
                    FirstPersonItem.Use offUse, boolean usingOff, float offUseLeft, int offMaxUse,
                    FirstPersonItem.Style style, int lightRgb, float[] bob, float[] projection) {
        models.clearFog();
        FirstPersonItem.lights(pitch, yaw, light0, light1);
        models.setLighting(light0[0], light0[1], light0[2], light1[0], light1[1], light1[2], 0.4f);
        if (glintTex != null) {
            models.setGlint(glintTex, System.currentTimeMillis());
        }
        models.begin(frame, projection);

        float mainSwing = swingHand == alkaline.protocol.modern.ModernSession.HAND_MAIN ? swingProgress : 0f;
        GpuItem mainItem = mainStack != null ? gpuItem(mainStack) : null;
        if (mainItem != null) {
            FirstPersonItem.transform(HAND_DISPLAY, mainEquip, mainSwing, armPitchLag, armYawLag,
                    mainUse, usingMain, mainUseLeft, mainMaxUse, style, root);
            prepend(bob, root);
            models.submit(mainItem.model(), mainItem.texture(), root, 0xFFFFFFFF, 0, lightRgb,
                    mainStack.glint() && glintTex != null);
        } else if (mainStack == null) {
            VulkanTexture skin = playerTexture(play.self(), play.players().get(play.self()));
            if (skin != null) {
                EntityModels.Kind kind = lastSlim ? EntityModels.Kind.PLAYER_SLIM : EntityModels.Kind.PLAYER;
                ModelPose pose = poses.get(kind);
                FirstPersonArm.pose(pose);
                FirstPersonArm.transform(mainEquip, mainSwing, armPitchLag, armYawLag, root);
                prepend(bob, root);
                if (skinLayer >= 0) {
                    models.submitLayered(gpu.get(kind), skin, skinLayer, pose, root, 0xFFFFFFFF, 0, lightRgb);
                } else {
                    models.submit(gpu.get(kind), skin, pose, root, 0xFFFFFFFF, 0, lightRgb);
                }
            }
        }

        if (offStack != null) {
            GpuItem offItem = gpuItem(offStack);
            if (offItem != null) {
                float offSwing = swingHand == alkaline.protocol.modern.ModernSession.HAND_OFF ? swingProgress : 0f;
                FirstPersonItem.transform(HAND_DISPLAY, offEquip, offSwing, armPitchLag, armYawLag,
                        offUse, usingOff, offUseLeft, offMaxUse, style, root);
                // Mirror onto the left side of the screen for offhand.
                Mat4.identity(itemRoot);
                Mat4.scale(itemRoot, -1f, 1f, 1f, itemRoot);
                Mat4.multiply(itemRoot, root, root);
                prepend(bob, root);
                models.submit(offItem.model(), offItem.texture(), root, 0xFFFFFFFF, 0, lightRgb,
                        offStack.glint() && glintTex != null);
            }
        }
        models.flush();
    }

    private void drawEntityShadows(VulkanFrame frame, float[] viewProjection, ModernPlay play, WorldRenderer world,
                                   double eyeX, double eyeY, double eyeZ, float partialTick, boolean drawSelf) {
        ModernWorld sessionWorld = play.session().world();
        StateTable states = play.session().version().blocks().states();
        quads.begin(frame, viewProjection);
        quads.start(QuadRenderer.Mode.ALPHA, shadowTex);
        for (int i = 0, count = activeEntities.size(); i < count; i++) {
            ModernEntities.Entity entity = activeEntities.get(i);
            double ex = entity.prevX() + (entity.x() - entity.prevX()) * partialTick;
            double ey = entity.prevY() + (entity.y() - entity.prevY()) * partialTick;
            double ez = entity.prevZ() + (entity.z() - entity.prevZ()) * partialTick;
            float radius = (float) Math.min(1.5, Math.max(0.2, entity.width() * 0.55));
            submitShadow(sessionWorld, states, world, ex, ey, ez, radius, eyeX, eyeY, eyeZ);
        }
        if (drawSelf && play.placed()) {
            submitShadow(sessionWorld, states, world, play.eyeX(partialTick), play.feetY(partialTick),
                    play.eyeZ(partialTick), 0.35f, eyeX, eyeY, eyeZ);
        }
        quads.flush();
    }

    private void submitShadow(ModernWorld sessionWorld, StateTable states, WorldRenderer world,
                              double ex, double ey, double ez, float radius,
                              double eyeX, double eyeY, double eyeZ) {
        double distSq = (ex - eyeX) * (ex - eyeX) + (ey - eyeY) * (ey - eyeY) + (ez - eyeZ) * (ez - eyeZ);
        if (distSq > 64.0 * 64.0) {
            return;
        }
        int bx = (int) Math.floor(ex);
        int startY = (int) Math.floor(ey);
        int bz = (int) Math.floor(ez);
        float rx = (float) (ex - eyeX);
        float rz = (float) (ez - eyeZ);
        if (!world.sectionReached(Math.floorDiv(bx, 16), Math.floorDiv(startY, 16), Math.floorDiv(bz, 16))
                || !world.boxInFrustum(rx - radius, (float) (ey - 3.0 - eyeY), rz - radius,
                rx + radius, (float) (ey + 0.1 - eyeY), rz + radius)) {
            return;
        }
        int groundY = Integer.MIN_VALUE;
        for (int dy = 0; dy <= 3; dy++) {
            int state = sessionWorld.state(bx, startY - dy, bz);
            if (state > 0 && states.has(state, StateTable.StateFlag.SOLID)) {
                groundY = startY - dy + 1;
                break;
            }
        }
        if (groundY == Integer.MIN_VALUE) {
            return;
        }
        float heightAbove = (float) (ey - groundY);
        if (heightAbove < -0.1f || heightAbove > 3.0f) {
            return;
        }
        float strength = (1.0f - heightAbove / 3.5f) * 0.5f;
        int alpha = Math.clamp(Math.round(strength * 255f), 0, 255);
        if (alpha <= 2) {
            return;
        }
        float ry = (float) (groundY + 0.015 - eyeY);
        int color = (alpha << 24) | 0x00FFFFFF;
        quads.quad(rx - radius, ry, rz - radius, 0f, 0f,
                rx - radius, ry, rz + radius, 0f, 1f,
                rx + radius, ry, rz + radius, 1f, 1f,
                rx + radius, ry, rz - radius, 1f, 0f, color);
    }

    private void renderProjectileSprite(ModernEntities.Entity entity, float rx, float ry, float rz,
                                        float age, int lightRgb) {
        GpuItem item = entity.itemStack() != null ? gpuItem(entity.itemStack()) : null;
        if (item == null) {
            String raw = entityTypes.name(entity.type());
            String itemName = projectileItemName(raw == null ? "" : stripNamespace(raw));
            if (itemName != null) {
                item = gpuItemByKey("item/" + itemName);
            }
        }
        Mat4.identity(root);
        Mat4.translate(root, rx, ry + (float) (entity.height() * 0.5), rz, root);
        Mat4.rotate(root, age * 0.12f, 0f, 1f, 0f, root);
        if (item != null) {
            Mat4.scale(root, 0.5f, 0.5f, 0.5f, root);
            Mat4.translate(root, -0.5f, -0.5f, -0.5f, root);
            models.submit(item.model(), item.texture(), root, 0xFFFFFFFF, 0, lightRgb, false);
        } else {
            Mat4.scale(root, 0.4f, 0.4f, 0.4f, root);
            models.submit(cubeModel, white, cubePose, root, 0xFFFFFFFF, 0, lightRgb);
        }
    }

    private static String projectileItemName(String entityName) {
        return switch (entityName) {
            case "ice_ball", "snowball", "ender_pearl", "egg", "experience_bottle", "firework_rocket",
                 "wind_charge", "splash_potion", "lingering_potion" -> entityName;
            case "breeze_wind_charge" -> "wind_charge";
            case "potion" -> "splash_potion";
            case "eye_of_ender" -> "ender_eye";
            case "fireball", "small_fireball" -> "fire_charge";
            default -> null;
        };
    }

    private GpuItem gpuItemByKey(String key) {
        if (catalog == null || key == null) {
            return null;
        }
        GpuItem existing = itemModels.get(key);
        if (existing != null) {
            return existing;
        }
        if (!failedItems.contains(key) && !pendingItems.containsKey(key)) {
            RgbaImage img = catalog.iconImage(key);
            if (img != null) {
                pendingItems.put(key, img);
            } else {
                failedItems.add(key);
            }
        }
        return null;
    }

    private void renderDroppedItem(ModernItemStack stack, float rx, float ry, float rz, float age, int lightRgb) {
        GpuItem item = stack != null ? gpuItem(stack) : null;
        float bob = (float) Math.sin(age * 0.1f) * 0.1f + 0.25f;
        Mat4.identity(root);
        Mat4.translate(root, rx, ry + bob, rz, root);
        Mat4.rotate(root, age * 0.05f, 0f, 1f, 0f, root);
        if (item != null) {
            Mat4.scale(root, 0.5f, 0.5f, 0.5f, root);
            Mat4.translate(root, -0.5f, -0.5f, -0.5f, root);
            models.submit(item.model(), item.texture(), root, 0xFFFFFFFF, 0, lightRgb,
                    stack.glint() && glintTex != null);
        } else {
            Mat4.scale(root, 0.5f, 0.5f, 0.5f, root);
            models.submit(cubeModel, white, cubePose, root, 0xFFFFFFFF, 0, lightRgb);
        }
    }

    private void renderArmor(ModelPose wearer, ModernItemStack head, ModernItemStack chest,
                             ModernItemStack legs, ModernItemStack feet, int overlay, int lightRgb) {
        int outerCount = 0;
        outerCount = collectOuterArmor(head, 3, outerCount);
        outerCount = collectOuterArmor(chest, 2, outerCount);
        outerCount = collectOuterArmor(feet, 0, outerCount);
        if (outerCount > 0) {
            armorOuter.copyFrom(wearer, Math.min(wearer.model().partCount(), armorOuter.model().partCount()));
            ModelRenderer.GpuModel outerGpu = gpu.get(EntityModels.Kind.ARMOR_OUTER);
            for (int i = 0; i < outerCount; i++) {
                int mask = outerArmorMask[i];
                for (int part = 0; part < EntityModels.BIPED_PARTS; part++) {
                    armorOuter.visible(part, (mask & (1 << part)) != 0);
                }
                models.submit(outerGpu, outerArmorTex[i], armorOuter, root, outerArmorTint[i], overlay, lightRgb,
                        outerArmorGlint[i], 0f);
            }
        }
        if (legs != null) {
            renderLeggings(wearer, legs, overlay, lightRgb);
        }
    }

    private int collectOuterArmor(ModernItemStack stack, int slot, int count) {
        if (stack == null) {
            return count;
        }
        String name = itemRegistry.name(stack.item());
        if (name == null) {
            return count;
        }
        String mat = armorMaterial(stripNamespace(name));
        if (mat == null) {
            return count;
        }
        String[] paths = ARMOR_PATHS.get(mat);
        VulkanTexture tex = paths != null
                ? texture(paths[0], paths[1])
                : texture("entity/equipment/humanoid/" + mat, "models/armor/" + mat + "_layer_1");
        if (tex == null) {
            return count;
        }
        int tint = 0xFFFFFFFF;
        if ("leather".equals(mat)) {
            int dye = stack.component("dyed_color") instanceof Number n ? n.intValue() & 0xFFFFFF : 0xA06540;
            tint = 0xFF000000 | dye;
        }
        GlintEffect glint = stack.glint() && glintTex != null ? GlintEffect.ARMOR : null;
        int pieceMask = switch (slot) {
            case 3 -> OUTER_HELMET_MASK;
            case 2 -> OUTER_CHEST_MASK;
            default -> OUTER_BOOTS_MASK;
        };
        for (int i = 0; i < count; i++) {
            if (outerArmorTex[i] == tex && outerArmorTint[i] == tint && outerArmorGlint[i] == glint) {
                outerArmorMask[i] |= pieceMask;
                return count;
            }
        }
        outerArmorTex[count] = tex;
        outerArmorTint[count] = tint;
        outerArmorGlint[count] = glint;
        outerArmorMask[count] = pieceMask;
        return count + 1;
    }

    private void renderLeggings(ModelPose wearer, ModernItemStack stack, int overlay, int lightRgb) {
        String name = itemRegistry.name(stack.item());
        if (name == null) {
            return;
        }
        String mat = armorMaterial(stripNamespace(name));
        if (mat == null) {
            return;
        }
        String[] paths = ARMOR_PATHS.get(mat);
        VulkanTexture tex = paths != null
                ? texture(paths[2], paths[3])
                : texture("entity/equipment/humanoid_leggings/" + mat, "models/armor/" + mat + "_layer_2");
        if (tex == null) {
            return;
        }
        armorInner.copyFrom(wearer, Math.min(wearer.model().partCount(), armorInner.model().partCount()));
        armorInner.visibleAll(false);
        armorInner.visible(EntityModels.BODY, true);
        armorInner.visible(EntityModels.RIGHT_LEG, true);
        armorInner.visible(EntityModels.LEFT_LEG, true);
        int tint = 0xFFFFFFFF;
        if ("leather".equals(mat)) {
            int dye = stack.component("dyed_color") instanceof Number n ? n.intValue() & 0xFFFFFF : 0xA06540;
            tint = 0xFF000000 | dye;
        }
        GlintEffect glint = stack.glint() && glintTex != null ? GlintEffect.ARMOR : null;
        models.submit(gpu.get(EntityModels.Kind.ARMOR_INNER), tex, armorInner, root, tint, overlay, lightRgb, glint, 0f);
    }

    private void renderHeldItem(ModelPose wearer, int armPart, ModernItemStack stack, boolean leftHand, int lightRgb) {
        if (stack == null || armPart >= wearer.model().partCount()) {
            return;
        }
        GpuItem item = gpuItem(stack);
        if (item == null) {
            return;
        }
        models.skeletonPart(wearer, root, armPart, itemRoot);
        Mat4.translate(itemRoot, leftHand ? 0.0625f : -0.0625f, 0.5625f, -0.0625f, itemRoot);
        Mat4.rotate(itemRoot, (float) Math.toRadians(-90f), 1f, 0f, 0f, itemRoot);
        Mat4.rotate(itemRoot, (float) Math.toRadians(180f), 0f, 1f, 0f, itemRoot);
        Mat4.scale(itemRoot, 0.625f, 0.625f, 0.625f, itemRoot);
        Mat4.translate(itemRoot, -0.5f, -0.5f, -0.5f, itemRoot);
        models.submit(item.model(), item.texture(), itemRoot, 0xFFFFFFFF, 0, lightRgb,
                stack.glint() && glintTex != null);
    }

    private GpuItem gpuItem(ModernItemStack stack) {
        if (catalog == null || stack == null || stack.count() <= 0) {
            return null;
        }
        var hud = catalog.hudItem(stack);
        if (hud == null || hud.getIcon() == null) {
            return null;
        }
        String key = hud.getIcon();
        GpuItem existing = itemModels.get(key);
        if (existing != null) {
            return existing;
        }
        if (!failedItems.contains(key) && !pendingItems.containsKey(key)) {
            RgbaImage img = catalog.iconImage(key);
            if (img != null) {
                pendingItems.put(key, img);
            } else {
                failedItems.add(key);
            }
        }
        return null;
    }

    void drawCracks(VulkanFrame frame, float[] viewProjection, ModernPlay play, ModernBlockPalette palette,
                    double eyeX, double eyeY, double eyeZ) {
        ModernDigging digging = play.digging();
        int localStage = digging.destroyStage();
        var remote = digging.remoteCracks().values();
        if (localStage < 0 && remote.isEmpty()) {
            return;
        }
        quads.begin(frame, viewProjection);
        if (localStage >= 0) {
            drawCrackBox(play.session().world(), palette, digging.destroyX(), digging.destroyY(), digging.destroyZ(),
                    localStage, eyeX, eyeY, eyeZ);
        }
        for (ModernDigging.Crack crack : remote) {
            drawCrackBox(play.session().world(), palette, crack.x(), crack.y(), crack.z(),
                    crack.stage(), eyeX, eyeY, eyeZ);
        }
        quads.flush();
    }

    /** Draws billboarded name tags (respecting camera yaw/pitch, team formatting/visibility, custom names, and BELOW_NAME). */
    void drawNameTags(VulkanFrame frame, float[] viewProjection, ModernPlay play, WorldRenderer world,
                      double eyeX, double eyeY, double eyeZ, float cameraYaw, float cameraPitch, float partialTick) {
        if (!labels.ready()) {
            return;
        }
        ModernScoreboard board = play.scoreboard();
        ModernScoreboard.Team selfTeam = board.teamOf(play.selfName());
        ModernScoreboard.Objective belowName = board.displayed(ModernScoreboard.SLOT_BELOW_NAME);
        String belowTitle = belowName != null ? ModernPlay.legacy(belowName.displayName()) : "";

        var entities = play.session().entities().all();
        boolean begun = false;
        for (ModernEntities.Entity entity : entities) {
            if ((entity.sharedFlags() & 0x20) != 0) {
                continue;
            }
            boolean isPlayer = entity.isPlayer() || classifyType(entity.type()) == TYPE_PLAYER;
            String text = null;
            String subline = null;
            if (isPlayer) {
                ModernPlayerList.Player listed = play.players().get(entity.uuid());
                if (listed == null) {
                    continue;
                }
                ModernScoreboard.Team team = board.teamOf(listed.name());
                if (!tagVisible(team, selfTeam)) {
                    continue;
                }
                if (listed.displayName() != null) {
                    text = ModernPlay.legacy(listed.displayName());
                } else if (team != null) {
                    alkaline.game.data.nbt.NbtCompound lit = new alkaline.game.data.nbt.NbtCompound();
                    lit.putString("text", listed.name());
                    text = ModernPlay.legacy(team.format(lit));
                } else {
                    text = listed.name();
                }
                if (belowName != null) {
                    alkaline.game.data.nbt.Nbt score = board.belowNameScore(listed.name());
                    if (score != null) {
                        String scoreText = ModernPlay.legacy(score);
                        subline = belowTitle.isEmpty() ? scoreText : scoreText + " " + belowTitle;
                    }
                }
            } else if (entity.customNameVisible() && entity.customName() != null) {
                text = ModernPlay.legacy(entity.customName());
            }
            if (text == null || text.isEmpty()) {
                continue;
            }
            double ex = entity.prevX() + (entity.x() - entity.prevX()) * partialTick;
            double ey = entity.prevY() + (entity.y() - entity.prevY()) * partialTick;
            double ez = entity.prevZ() + (entity.z() - entity.prevZ()) * partialTick;
            float rx = (float) (ex - eyeX);
            boolean sneaking = (entity.sharedFlags() & 0x02) != 0;
            float ry = (float) (ey + entity.height() + 0.5 - (sneaking ? 0.25 : 0.0) - eyeY);
            float rz = (float) (ez - eyeZ);
            if (!world.sectionReached(Math.floorDiv((int) Math.floor(ex), 16),
                    Math.floorDiv((int) Math.floor(ey + entity.height()), 16),
                    Math.floorDiv((int) Math.floor(ez), 16))
                    || !world.boxInFrustum(rx - 0.5f, ry - 0.3f, rz - 0.5f, rx + 0.5f, ry + 0.7f, rz + 0.5f)) {
                continue;
            }
            if (!begun) {
                labels.begin(frame, viewProjection, cameraYaw, cameraPitch);
                begun = true;
            }
            if (subline != null && !sneaking) {
                labels.label(subline, rx, ry, rz, false);
                labels.label(text, rx, ry + NameTagRenderer.SCALE * 10f, rz, false);
            } else {
                labels.label(text, rx, ry, rz, sneaking);
            }
        }
        if (begun) {
            labels.end();
        }
    }

    /** 26.x Team.Visibility: 0 ALWAYS, 1 NEVER, 2 HIDE_FOR_OTHER_TEAMS, 3 HIDE_FOR_OWN_TEAM. */
    private static boolean tagVisible(ModernScoreboard.Team targetTeam, ModernScoreboard.Team selfTeam) {
        if (targetTeam == null) {
            return true;
        }
        boolean sameTeam = selfTeam != null && selfTeam.name().equals(targetTeam.name());
        return switch (targetTeam.nameTagVisibility()) {
            case 1 -> false;
            case 2 -> sameTeam;
            case 3 -> !sameTeam;
            default -> true;
        };
    }

    private void drawCrackBox(ModernWorld world, ModernBlockPalette palette, int bx, int by, int bz,
                              int stage, double eyeX, double eyeY, double eyeZ) {
        destroyRequested = true;
        if (stage < 0 || stage >= destroyStages.length) {
            return;
        }
        VulkanTexture tex = destroyStages[stage];
        if (tex == null) {
            return;
        }
        StateTable states = palette.states();
        ShapeTable shapes = states.shapes();
        int state = world.state(bx, by, bz);
        double[] boxes = state > 0 && state < palette.blocks().stateCount()
                ? shapes.boxes(states.outline(state)) : shapes.boxes(ShapeTable.FULL);
        quads.start(QuadRenderer.Mode.ALPHA, tex);
        float pad = 0.002f;
        for (int i = 0; i < boxes.length; i += 6) {
            float x0 = (float) (bx + boxes[i] - pad - eyeX);
            float y0 = (float) (by + boxes[i + 1] - pad - eyeY);
            float z0 = (float) (bz + boxes[i + 2] - pad - eyeZ);
            float x1 = (float) (bx + boxes[i + 3] + pad - eyeX);
            float y1 = (float) (by + boxes[i + 4] + pad - eyeY);
            float z1 = (float) (bz + boxes[i + 5] + pad - eyeZ);
            int color = 0xAAFFFFFF;
            quads.quad(x0, y0, z1, 0f, 0f, x0, y0, z0, 0f, 1f, x1, y0, z0, 1f, 1f, x1, y0, z1, 1f, 0f, color);
            quads.quad(x0, y1, z0, 0f, 0f, x0, y1, z1, 0f, 1f, x1, y1, z1, 1f, 1f, x1, y1, z0, 1f, 0f, color);
            quads.quad(x1, y1, z0, 0f, 0f, x1, y0, z0, 0f, 1f, x0, y0, z0, 1f, 1f, x0, y1, z0, 1f, 0f, color);
            quads.quad(x0, y1, z1, 0f, 0f, x0, y0, z1, 0f, 1f, x1, y0, z1, 1f, 1f, x1, y1, z1, 1f, 0f, color);
            quads.quad(x0, y1, z0, 0f, 0f, x0, y0, z0, 0f, 1f, x0, y0, z1, 1f, 1f, x0, y1, z1, 1f, 0f, color);
            quads.quad(x1, y1, z1, 0f, 0f, x1, y0, z1, 0f, 1f, x1, y0, z0, 1f, 1f, x1, y1, z0, 1f, 0f, color);
        }
    }

    private AnimState advanceAnim(ModernEntities.Entity entity, long tick) {
        AnimState state = animStates.get(entity.id());
        if (state == null) {
            state = new AnimState(entity.x(), entity.y(), entity.z(), 0f, 0f, tick);
            animStates.put(entity.id(), state);
            return state;
        }
        if (state.tick == tick) {
            return state;
        }
        double dx = entity.x() - state.prevX;
        double dz = entity.z() - state.prevZ;
        float speed = Math.min(1f, (float) Math.sqrt(dx * dx + dz * dz) * 4f);
        state.prevLimbAmount = state.limbAmount;
        state.prevLimbSwing = state.limbSwing;
        state.limbAmount += (speed - state.limbAmount) * 0.4f;
        state.limbSwing += state.limbAmount;
        state.prevX = entity.x();
        state.prevY = entity.y();
        state.prevZ = entity.z();
        state.tick = tick;
        return state;
    }

    private AnimState advanceSelfAnim(double x, double y, double z, long tick) {
        if (selfAnim == null) {
            selfAnim = new AnimState(x, y, z, 0f, 0f, tick);
            return selfAnim;
        }
        if (selfAnim.tick == tick) {
            return selfAnim;
        }
        double dx = x - selfAnim.prevX;
        double dz = z - selfAnim.prevZ;
        float speed = Math.min(1f, (float) Math.sqrt(dx * dx + dz * dz) * 4f);
        selfAnim.prevLimbAmount = selfAnim.limbAmount;
        selfAnim.prevLimbSwing = selfAnim.limbSwing;
        selfAnim.limbAmount += (speed - selfAnim.limbAmount) * 0.4f;
        selfAnim.limbSwing += selfAnim.limbAmount;
        selfAnim.prevX = x;
        selfAnim.prevY = y;
        selfAnim.prevZ = z;
        selfAnim.tick = tick;
        return selfAnim;
    }

    private ModelPose renderCuboid(EntityModels.Kind kind, VulkanTexture tex, int entityId, int sharedFlags,
                                   boolean riding, boolean onGround, double rawScale, float bodyYaw, float headYaw,
                                   float headPitch, float swingProgress, AnimState anim, float rx, float ry, float rz,
                                   long tick, float partialTick, int overlayArgb, int lightRgb) {
        return renderCuboid(kind, tex, -1, entityId, sharedFlags, riding, onGround, rawScale, bodyYaw, headYaw,
                headPitch, swingProgress, anim, rx, ry, rz, tick, partialTick, overlayArgb, lightRgb);
    }

    private ModelPose renderCuboid(EntityModels.Kind kind, VulkanTexture tex, int textureLayer, int entityId,
                                   int sharedFlags, boolean riding, boolean onGround, double rawScale, float bodyYaw,
                                   float headYaw, float headPitch, float swingProgress, AnimState anim, float rx,
                                   float ry, float rz, long tick, float partialTick, int overlayArgb, int lightRgb) {
        motion.reset();
        motion.entityId = entityId;
        motion.limbSwing = anim.prevLimbSwing + (anim.limbSwing - anim.prevLimbSwing) * partialTick;
        motion.limbSwingAmount = anim.prevLimbAmount + (anim.limbAmount - anim.prevLimbAmount) * partialTick;
        motion.ageInTicks = tick + partialTick;
        motion.headYaw = wrapDegrees(headYaw - bodyYaw);
        motion.headPitch = headPitch;
        motion.swingProgress = swingProgress;
        motion.sneaking = (sharedFlags & 0x02) != 0;
        motion.sprinting = (sharedFlags & 0x08) != 0;
        motion.riding = riding;
        motion.onGround = onGround;

        ModelPose pose = poses.get(kind);
        ModelRenderer.GpuModel gpuModel = gpu.get(kind);
        if (pose == null || gpuModel == null) {
            return null;
        }
        EntityModels.animate(kind, motion, pose);

        float scale = (float) Math.max(0.1, rawScale);
        boolean playerKind = kind == EntityModels.Kind.PLAYER || kind == EntityModels.Kind.PLAYER_SLIM;
        float modelScale = (playerKind ? 0.9375f : 1.0f) * scale;
        Mat4.identity(root);
        Mat4.translate(root, rx, ry, rz, root);
        Mat4.rotate(root, (float) Math.toRadians(180.0 - bodyYaw), 0f, 1f, 0f, root);
        Mat4.scale(root, -modelScale, -modelScale, modelScale, root);
        Mat4.translate(root, 0f, -1.5078125f, 0f, root);
        if (motion.sneaking && isBiped(kind)) {
            Mat4.translate(root, 0f, 0.2f, 0f, root);
        }
        if (textureLayer >= 0) {
            models.submitLayered(gpuModel, tex, textureLayer, pose, root, 0xFFFFFFFF, overlayArgb, lightRgb);
        } else {
            models.submit(gpuModel, tex, pose, root, 0xFFFFFFFF, overlayArgb, lightRgb);
        }
        return pose;
    }

    private static boolean isBiped(EntityModels.Kind kind) {
        return kind == EntityModels.Kind.PLAYER || kind == EntityModels.Kind.PLAYER_SLIM
                || kind == EntityModels.Kind.BIPED || kind == EntityModels.Kind.BIPED_TALL
                || kind == EntityModels.Kind.SKELETON || kind == EntityModels.Kind.ZOMBIE_VILLAGER;
    }

    private static Map<String, String[]> buildArmorPaths() {
        Map<String, String[]> map = new HashMap<>();
        String[] mats = {"turtle_scute", "leather", "chainmail", "iron", "gold", "diamond", "netherite", "copper"};
        for (String mat : mats) {
            map.put(mat, new String[]{
                    "entity/equipment/humanoid/" + mat,
                    "models/armor/" + mat + "_layer_1",
                    "entity/equipment/humanoid_leggings/" + mat,
                    "models/armor/" + mat + "_layer_2"
            });
        }
        return map;
    }

    private static String armorMaterial(String itemName) {
        if ("turtle_helmet".equals(itemName)) {
            return "turtle_scute";
        }
        for (String prefix : ARMOR_PREFIXES) {
            if (itemName.startsWith(prefix)) {
                if (itemName.endsWith("_helmet") || itemName.endsWith("_chestplate")
                        || itemName.endsWith("_leggings") || itemName.endsWith("_boots")) {
                    String mat = prefix.substring(0, prefix.length() - 1);
                    return "golden".equals(mat) ? "gold" : mat;
                }
            }
        }
        return null;
    }

    private VulkanTexture playerTexture(UUID uuid, ModernPlayerList.Player listed) {
        skinLayer = -1;
        String property = listed == null ? null : listed.textures();
        if (property != null) {
            Skins.Reference ref = references.computeIfAbsent(property, Skins::reference);
            if (ref != null) {
                int atlasLayer = skinAtlas.lookup(ref.hash());
                if (atlasLayer >= 0) {
                    lastSlim = ref.slim();
                    skinLayer = atlasLayer;
                    return skinAtlas.texture();
                }
                VulkanTexture cached = skinTextures.get(ref.hash());
                if (cached != null) {
                    lastSlim = ref.slim();
                    return cached;
                }
                Skins.Skin skin = skins.skin(ref);
                if (skin != null) {
                    skinUploads.put(ref.hash(), skin);
                }
            }
        }
        lastSlim = Skins.defaultSlim(uuid);
        int defaultLayer = skinAtlas.defaultLayer(lastSlim);
        if (defaultLayer >= 0) {
            skinLayer = defaultLayer;
            return skinAtlas.texture();
        }
        if (lastSlim) {
            needDefaultAlex = true;
        } else {
            needDefaultSteve = true;
        }
        VulkanTexture fallback = texture(
                lastSlim ? "entity/player/slim/alex" : "entity/player/wide/steve",
                lastSlim ? "entity/alex" : "entity/steve");
        return fallback != null ? fallback : white;
    }

    private RgbaImage decodeImage(String path) {
        if (assets == null) {
            return null;
        }
        try (InputStream input = assets.open(path)) {
            return input == null ? null : ImageDecoder.decode(input);
        } catch (IOException | RuntimeException failure) {
            return null;
        }
    }

    private VulkanTexture texture(String primary, String fallback) {
        if (primary == null) {
            return null;
        }
        VulkanTexture tex = textures.get(primary);
        if (tex != null) {
            return tex;
        }
        if (!failedTextures.contains(primary)) {
            if (!pendingTextures.contains(primary)) {
                pendingTextures.add(primary);
            }
            return null;
        }
        if (fallback != null && !fallback.equals(primary)) {
            VulkanTexture fb = textures.get(fallback);
            if (fb != null) {
                return fb;
            }
            if (!failedTextures.contains(fallback) && !pendingTextures.contains(fallback)) {
                pendingTextures.add(fallback);
            }
        }
        return null;
    }

    private VulkanTexture loadTexture(String path, TextureOptions opts) {
        if (assets == null) {
            return null;
        }
        try (InputStream input = assets.open(path)) {
            if (input == null) {
                return null;
            }
            return renderer.createTexture(ImageDecoder.decode(input), opts);
        } catch (IOException | RuntimeException failure) {
            return null;
        }
    }

    private byte classifyType(int typeId) {
        if (typeId < 0) {
            return TYPE_OTHER;
        }
        if (typeId >= typeKindCache.length) {
            int next = Integer.highestOneBit(Math.max(16, typeId)) << 1;
            typeKindCache = Arrays.copyOf(typeKindCache, next);
            visualCache = Arrays.copyOf(visualCache, next);
        }
        byte cached = typeKindCache[typeId];
        if (cached != 0) {
            return cached;
        }
        String raw = entityTypes.name(typeId);
        String name = raw == null ? "" : stripNamespace(raw);
        byte kind = switch (name) {
            case "player" -> TYPE_PLAYER;
            case "item" -> TYPE_ITEM;
            case "arrow", "spectral_arrow" -> TYPE_ARROW;
            case "trident" -> TYPE_TRIDENT;
            case "experience_orb" -> TYPE_XP_ORB;
            case "ice_ball", "snowball", "ender_pearl", "egg", "wind_charge", "breeze_wind_charge",
                 "experience_bottle", "splash_potion", "lingering_potion", "potion", "firework_rocket",
                 "eye_of_ender", "fireball", "small_fireball" -> TYPE_SPRITE_PROJECTILE;
            default -> TYPE_OTHER;
        };
        typeKindCache[typeId] = kind;
        return kind;
    }

    private Visual cachedVisual(int typeId, EntityTable.Facts facts) {
        if (typeId < 0) {
            return CUBE_VISUAL;
        }
        if (typeId >= visualCache.length) {
            int next = Integer.highestOneBit(Math.max(16, typeId)) << 1;
            visualCache = Arrays.copyOf(visualCache, next);
            typeKindCache = Arrays.copyOf(typeKindCache, next);
        }
        Visual cached = visualCache[typeId];
        if (cached != null) {
            return cached;
        }
        String raw = entityTypes.name(typeId);
        String name = raw == null ? "" : stripNamespace(raw);
        Visual computed = visualFor(name, facts);
        visualCache[typeId] = computed;
        return computed;
    }

    private static Visual visualFor(String name, EntityTable.Facts facts) {
        return switch (name) {
            case "zombie" -> new Visual(EntityModels.Kind.BIPED, "entity/zombie/zombie", null);
            case "frostbite" -> new Visual(EntityModels.Kind.BIPED, "entity/zombie/frostbite", "entity/zombie/zombie");
            case "husk" -> new Visual(EntityModels.Kind.BIPED, "entity/zombie/husk", "entity/zombie/zombie");
            case "drowned" -> new Visual(EntityModels.Kind.BIPED, "entity/zombie/drowned", "entity/zombie/zombie");
            case "zombie_villager" -> new Visual(EntityModels.Kind.ZOMBIE_VILLAGER, "entity/zombie_villager/zombie_villager", null);
            case "skeleton" -> new Visual(EntityModels.Kind.SKELETON, "entity/skeleton/skeleton", null);
            case "stray" -> new Visual(EntityModels.Kind.SKELETON, "entity/skeleton/stray", "entity/skeleton/skeleton");
            case "bogged" -> new Visual(EntityModels.Kind.SKELETON, "entity/skeleton/bogged", "entity/skeleton/skeleton");
            case "parched" -> new Visual(EntityModels.Kind.SKELETON, "entity/skeleton/parched", "entity/skeleton/skeleton");
            case "wither_skeleton" -> new Visual(EntityModels.Kind.SKELETON, "entity/skeleton/wither_skeleton", null);
            case "creeper" -> new Visual(EntityModels.Kind.CREEPER, "entity/creeper/creeper", null);
            case "spider" -> new Visual(EntityModels.Kind.SPIDER, "entity/spider/spider", null);
            case "cave_spider" -> new Visual(EntityModels.Kind.SPIDER, "entity/spider/cave_spider", "entity/spider/spider");
            case "pig" -> new Visual(EntityModels.Kind.PIG, "entity/pig/pig_temperate", "entity/pig/pig");
            case "cow" -> new Visual(EntityModels.Kind.COW, "entity/cow/cow_temperate", "entity/cow/cow");
            case "mooshroom" -> new Visual(EntityModels.Kind.COW, "entity/cow/mooshroom_red", "entity/cow/red_mooshroom");
            case "sheep" -> new Visual(EntityModels.Kind.SHEEP, "entity/sheep/sheep", null);
            case "chicken" -> new Visual(EntityModels.Kind.CHICKEN, "entity/chicken/chicken_temperate", "entity/chicken/chicken");
            case "wolf" -> new Visual(EntityModels.Kind.WOLF, "entity/wolf/wolf", null);
            case "fox" -> new Visual(EntityModels.Kind.WOLF, "entity/fox/fox", "entity/wolf/wolf");
            case "ocelot" -> new Visual(EntityModels.Kind.OCELOT, "entity/cat/ocelot", null);
            case "cat" -> new Visual(EntityModels.Kind.OCELOT, "entity/cat/tabby", "entity/cat/ocelot");
            case "villager", "wandering_trader" -> new Visual(EntityModels.Kind.VILLAGER, "entity/villager/villager", null);
            case "pillager" -> new Visual(EntityModels.Kind.VILLAGER, "entity/illager/pillager", "entity/villager/villager");
            case "vindicator" -> new Visual(EntityModels.Kind.VILLAGER, "entity/illager/vindicator", "entity/villager/villager");
            case "evoker" -> new Visual(EntityModels.Kind.VILLAGER, "entity/illager/evoker", "entity/villager/villager");
            case "illusioner" -> new Visual(EntityModels.Kind.VILLAGER, "entity/illager/illusioner", "entity/villager/villager");
            case "piglin" -> new Visual(EntityModels.Kind.BIPED, "entity/piglin/piglin", "entity/zombie/zombie");
            case "piglin_brute" -> new Visual(EntityModels.Kind.BIPED, "entity/piglin/piglin_brute", "entity/piglin/piglin");
            case "zombified_piglin" -> new Visual(EntityModels.Kind.BIPED, "entity/piglin/zombified_piglin", "entity/zombie/zombie");
            case "iron_golem" -> new Visual(EntityModels.Kind.IRON_GOLEM, "entity/iron_golem/iron_golem", null);
            case "slime" -> new Visual(EntityModels.Kind.SLIME, "entity/slime/slime", null);
            case "magma_cube" -> new Visual(EntityModels.Kind.MAGMA_CUBE, "entity/slime/magmacube", "entity/slime/magma_cube");
            case "blaze" -> new Visual(EntityModels.Kind.BLAZE, "entity/blaze/blaze", "entity/blaze");
            case "breeze" -> new Visual(EntityModels.Kind.BLAZE, "entity/breeze/breeze", "entity/blaze/blaze");
            case "squid" -> new Visual(EntityModels.Kind.SQUID, "entity/squid/squid", null);
            case "glow_squid" -> new Visual(EntityModels.Kind.SQUID, "entity/squid/glow_squid", "entity/squid/squid");
            case "ghast" -> new Visual(EntityModels.Kind.GHAST, "entity/ghast/ghast", null);
            case "happy_ghast" -> new Visual(EntityModels.Kind.GHAST, "entity/ghast/happy_ghast", "entity/ghast/ghast");
            case "witch" -> new Visual(EntityModels.Kind.WITCH, "entity/witch/witch", "entity/witch");
            case "bat" -> new Visual(EntityModels.Kind.BAT, "entity/bat/bat", "entity/bat");
            case "bee" -> new Visual(EntityModels.Kind.BAT, "entity/bee/bee", "entity/bat/bat");
            case "rabbit" -> new Visual(EntityModels.Kind.RABBIT, "entity/rabbit/rabbit_brown", "entity/rabbit/brown");
            case "enderman" -> new Visual(EntityModels.Kind.ENDERMAN, "entity/enderman/enderman", null);
            case "creaking" -> new Visual(EntityModels.Kind.ENDERMAN, "entity/creaking/creaking", "entity/enderman/enderman");
            case "warden" -> new Visual(EntityModels.Kind.IRON_GOLEM, "entity/warden/warden", "entity/iron_golem/iron_golem");
            case "snow_golem" -> new Visual(EntityModels.Kind.SNOW_GOLEM, "entity/snow_golem/snow_golem", "entity/snow_golem");
            case "silverfish" -> new Visual(EntityModels.Kind.SILVERFISH, "entity/silverfish", null);
            case "endermite" -> new Visual(EntityModels.Kind.ENDERMITE, "entity/endermite", null);
            case "guardian" -> new Visual(EntityModels.Kind.GUARDIAN, "entity/guardian/guardian", "entity/guardian");
            case "elder_guardian" -> new Visual(EntityModels.Kind.GUARDIAN, "entity/guardian/guardian_elder", "entity/guardian/guardian");
            case "wither" -> new Visual(EntityModels.Kind.WITHER, "entity/wither/wither", null);
            case "ender_dragon" -> new Visual(EntityModels.Kind.ENDER_DRAGON, "entity/enderdragon/dragon", null);
            case "end_crystal" -> new Visual(EntityModels.Kind.ENDER_CRYSTAL, "entity/end_crystal/end_crystal", null);
            case "vex" -> new Visual(EntityModels.Kind.BIPED, "entity/illager/vex", "entity/player/wide/steve");
            case "allay" -> new Visual(EntityModels.Kind.BIPED, "entity/allay/allay", "entity/player/wide/steve");
            case "horse", "donkey", "mule", "skeleton_horse", "zombie_horse", "camel", "llama", "trader_llama" ->
                    new Visual(EntityModels.Kind.HORSE, "entity/horse/horse_brown", null);
            case "goat" -> new Visual(EntityModels.Kind.SHEEP, "entity/goat/goat", "entity/sheep/sheep");
            case "minecart", "chest_minecart", "hopper_minecart", "tnt_minecart", "furnace_minecart" ->
                    new Visual(EntityModels.Kind.MINECART, "entity/minecart/minecart", "entity/minecart");
            case "oak_boat", "spruce_boat", "birch_boat", "jungle_boat", "acacia_boat", "dark_oak_boat",
                    "cherry_boat", "mangrove_boat", "pale_oak_boat", "bamboo_raft", "boat" ->
                    new Visual(EntityModels.Kind.BOAT, "entity/boat/oak", null);
            case "armor_stand" -> new Visual(EntityModels.Kind.ARMOR_STAND, "entity/armorstand/armorstand", "entity/armorstand/wood");
            default -> facts != null && facts.living()
                    ? new Visual(EntityModels.Kind.BIPED, "entity/player/wide/steve", "entity/steve")
                    : new Visual(null, null, null);
        };
    }

    private static void prepend(float[] left, float[] target) {
        if (left == null) {
            return;
        }
        float[] product = new float[16];
        Mat4.multiply(left, target, product);
        System.arraycopy(product, 0, target, 0, 16);
    }

    private static float lerpAngle(float prev, float next, float alpha) {
        return prev + wrapDegrees(next - prev) * alpha;
    }

    private static float wrapDegrees(float deg) {
        float value = deg % 360.0f;
        if (value >= 180.0f) {
            value -= 360.0f;
        }
        if (value < -180.0f) {
            value += 360.0f;
        }
        return value;
    }

    private static String stripNamespace(String name) {
        int colon = name.indexOf(':');
        return colon >= 0 ? name.substring(colon + 1) : name;
    }

    @Override
    public void close() {
        labels.close();
        quads.close();
        for (GpuItem item : itemModels.values()) {
            item.texture().close();
        }
        itemModels.clear();
        models.close();
        white.close();
        if (shadowTex != null) {
            shadowTex.close();
        }
        if (glintTex != null) {
            glintTex.close();
        }
        for (VulkanTexture stage : destroyStages) {
            if (stage != null) {
                stage.close();
            }
        }
        for (VulkanTexture tex : textures.values()) {
            tex.close();
        }
        textures.clear();
        for (VulkanTexture skin : skinTextures.values()) {
            skin.close();
        }
        skinTextures.clear();
        skinAtlas.close();
    }
}
