package alkaline.clientapp;

import alkaline.client.hardware.HardwareTuning;
import alkaline.client.settings.ClientSettings;
import alkaline.config.ConfigSnapshot;
import alkaline.game.data.nbt.Nbt;
import alkaline.game.data.nbt.NbtCompound;
import alkaline.game.data.nbt.NbtNumber;
import alkaline.game.data.nbt.NbtString;
import alkaline.protocol.modern.ModernAttributes;
import alkaline.protocol.modern.ModernCombat;
import alkaline.protocol.modern.ModernEntities;
import alkaline.protocol.modern.ModernInventory;
import alkaline.protocol.modern.ModernItemStack;
import alkaline.protocol.modern.ModernMovement;
import alkaline.protocol.modern.ModernPicker;
import alkaline.protocol.modern.ModernSession;
import alkaline.protocol.modern.ModernWorld;
import alkaline.protocol.modern.ServerRegistries;
import alkaline.renderer.asset.AssetSource;
import alkaline.renderer.image.ImageSampling;
import alkaline.renderer.image.RgbaImage;
import alkaline.renderer.math.Mat4;
import alkaline.renderer.model.FirstPersonItem;
import alkaline.renderer.particle.ParticleEffects;
import alkaline.renderer.particle.ParticleSystem;
import alkaline.renderer.vulkan.background.MenuBackground;
import alkaline.renderer.vulkan.background.OverworldBackground;
import alkaline.renderer.vulkan.particle.ParticleRenderer;
import alkaline.renderer.vulkan.resource.PipelineSpec;
import alkaline.renderer.vulkan.resource.TextureOptions;
import alkaline.renderer.vulkan.resource.VulkanFrame;
import alkaline.renderer.vulkan.resource.VulkanPipeline;
import alkaline.renderer.vulkan.resource.VulkanRenderTarget;
import alkaline.renderer.vulkan.resource.VulkanRenderer;
import alkaline.renderer.vulkan.resource.VulkanTexture;
import alkaline.renderer.vulkan.world.CloudRenderer;
import alkaline.renderer.vulkan.world.SectionStreamer;
import alkaline.renderer.vulkan.world.SkyRenderer;
import alkaline.renderer.vulkan.world.WorldRenderer;
import alkaline.renderer.world.BlockSource;
import alkaline.renderer.world.ModernBlockPalette;
import alkaline.renderer.world.ModernChunkMesher;
import alkaline.renderer.world.Sky;
import alkaline.version.ShapeTable;
import alkaline.version.StateTable;
import java.io.IOException;
import java.util.List;
import java.util.Objects;
import java.util.function.Supplier;

/**
 * The modern (26.3 / 26.4) world rendered through Alkaline's Vulkan terrain pipeline ({@link WorldRenderer} +
 * {@link SectionStreamer} + {@link ModernChunkMesher}): sky (with celestial sprites, synced world clock time,
 * night vision and blindness/darkness), 3D biome-tinted opaque/cutout and translucent terrain across the
 * dimension's dynamic vertical section range, clouds, rain and snow, tracked entities with skins/armor/items/shadows,
 * billboarded team-formatted name tags, particles, block-breaking cracks, customizable block outline & hitboxes,
 * camera bobbing/hurt tilt/dynamic FOV, first-person mainhand + offhand rendering, and world border wall & vignette.
 */
final class ModernGameView implements MenuBackground {
    static final String ID = "modern-game";
    private static final boolean OCCLUSION_CULLING = Boolean.getBoolean("alkaline.occlusionCulling");
    private static final int PARTICLE_CAPACITY = 16_384;

    private final VulkanRenderer renderer;
    private final ModernBlockPalette palette;
    private final ModernPlay play;
    private final Supplier<ConfigSnapshot> config;
    private final VulkanPipeline blit;
    private final OutlineView outlines;
    private final ModernEntityRenderer entityRenderer;
    private final BorderView border;
    private final CloudRenderer clouds;
    private final ParticleSystem particles = new ParticleSystem(PARTICLE_CAPACITY, 26_4L);
    private final ParticleRenderer particleRenderer;
    private final ParticleEffects particleEffects;
    private final VulkanTexture particleSheet;
    private final VulkanTexture explosionSheet;
    private final CameraEffects camera = new CameraEffects();
    private final float[] forward = new float[3];
    private final float[] fog = new float[7];
    private final float[] right = new float[3];
    private final float[] up = new float[3];
    private final double[] cameraPosition = new double[3];
    private final float[] handProjection = new float[16];
    private final int[] lightmap = new int[256];

    private final WorldRenderer world;
    private SectionStreamer streamer;
    private ModernWeather weather;
    private HardwareTuning activeTuning;
    private ModernRainSource rainSource;
    private float[] biomeTemp = new float[0];
    private boolean[] biomePrecip = new boolean[0];
    private int biomesGeneration = -1;
    private int streamedGeneration = -1;
    private VulkanRenderTarget ownTarget;
    private boolean needsOwnTarget;
    private GameView.OutlineStyle outlineStyle = GameView.OutlineStyle.VANILLA;
    private FirstPersonItem.Style handStyle = FirstPersonItem.Style.VANILLA;
    private int perspective;
    private boolean freelook;
    private float freeYaw;
    private float freePitch;
    private float zoomTarget = 1f;
    private boolean smoothZoom = true;
    private long ticks;

    // View bobbing & first-person hand inertia
    private float prevWalkDist;
    private float walkDist;
    private float prevCameraYawBob;
    private float cameraYawBob;
    private float prevCameraPitchBob;
    private float cameraPitchBob;
    private float prevArmPitch;
    private float armPitch;
    private float prevArmYaw;
    private float armYaw;
    private float prevEquipped;
    private float equipped = 1f;
    private ModernItemStack shownMain;
    private int shownSlot = -1;
    private float prevOffEquipped;
    private float offEquipped = 1f;
    private ModernItemStack shownOff;

    ModernGameView(VulkanRenderer renderer, AssetSource assets, ModernBlockPalette palette,
                   WorldRenderer.Textures textures, ModernPlay play, Skins skins,
                   ModernItemCatalog catalog, Supplier<ConfigSnapshot> config) throws IOException {
        this.renderer = Objects.requireNonNull(renderer, "renderer");
        Objects.requireNonNull(assets, "assets");
        this.palette = Objects.requireNonNull(palette, "palette");
        this.play = Objects.requireNonNull(play, "play");
        this.config = Objects.requireNonNull(config, "config");
        this.blit = renderer.createPipeline(PipelineSpec.builder("fullscreen.vert", "blit.frag")
                .offscreen(SCENE_FORMAT).sampledImage(true).build());
        try {
            this.world = new WorldRenderer(renderer, textures, SCENE_FORMAT);
            this.world.setOcclusionCulling(OCCLUSION_CULLING);
        } catch (RuntimeException | Error failure) {
            this.blit.close();
            throw failure;
        }
        OutlineView createdOutlines = null;
        ModernEntityRenderer createdEntities = null;
        BorderView createdBorder = null;
        ParticleRenderer createdParticles = null;
        VulkanTexture createdParticleSheet = null;
        VulkanTexture createdExplosionSheet = null;
        try {
            createdOutlines = new OutlineView(renderer, SCENE_FORMAT);
            createdEntities = new ModernEntityRenderer(renderer, assets, SCENE_FORMAT, skins,
                    play.session().version(), catalog);
            createdBorder = new BorderView(renderer, assets, SCENE_FORMAT);
            createdParticles = new ParticleRenderer(renderer, SCENE_FORMAT);
            TextureOptions nearest = new TextureOptions(ImageSampling.NEAREST, false, false, 1);
            RgbaImage pImg = ModernParticleAtlas.buildParticleSheet(assets);
            if (pImg != null) {
                createdParticleSheet = renderer.createTexture(pImg, nearest);
            }
            RgbaImage eImg = ModernParticleAtlas.buildExplosionSheet(assets);
            if (eImg != null) {
                createdExplosionSheet = renderer.createTexture(eImg, nearest);
            }
        } catch (RuntimeException | Error failure) {
            if (createdExplosionSheet != null) {
                createdExplosionSheet.close();
            }
            if (createdParticleSheet != null) {
                createdParticleSheet.close();
            }
            if (createdParticles != null) {
                createdParticles.close();
            }
            if (createdBorder != null) {
                createdBorder.close();
            }
            if (createdEntities != null) {
                createdEntities.close();
            }
            if (createdOutlines != null) {
                createdOutlines.close();
            }
            this.world.close();
            this.blit.close();
            throw failure;
        }
        this.outlines = createdOutlines;
        this.entityRenderer = createdEntities;
        this.border = createdBorder;
        this.particleRenderer = createdParticles;
        this.particleSheet = createdParticleSheet;
        this.explosionSheet = createdExplosionSheet;
        CloudRenderer createdClouds = null;
        try {
            createdClouds = new CloudRenderer(renderer, assets, SCENE_FORMAT);
        } catch (IOException missing) {
            System.err.println("Modern clouds unavailable: " + missing.getMessage());
        }
        this.clouds = createdClouds;
        this.particleEffects = new ParticleEffects(particles, new ParticleEffects.Blocks() {
            @Override
            public int particleLayer(int state) {
                return palette.particleLayer(state);
            }

            @Override
            public int particleTint(int state) {
                return palette.particleTint(state);
            }

            @Override
            public void bounds(int state, float[] out) {
                palette.bounds(state, out);
            }
        });
        this.particleEffects.water(this::waterParticleTint);
        play.onViewEvent(event -> ModernParticleAtlas.handleEvent(event, play, particleEffects, particles));
        play.digFeedback(new ModernPlay.DigFeedback() {
            @Override
            public void blockBroken(int x, int y, int z, int state) {
                particleEffects.blockDestroyed(x, y, z, state);
            }

            @Override
            public void blockHit(int x, int y, int z, int state, int direction) {
                particleEffects.blockHit(x, y, z, state, direction);
            }
        });
        this.armPitch = play.pitch();
        this.prevArmPitch = this.armPitch;
        this.armYaw = play.yaw();
        this.prevArmYaw = this.armYaw;
    }

    private int waterParticleTint(double x, double y, double z) {
        int biome = play.session().world().biome((int) Math.floor(x), (int) Math.floor(y), (int) Math.floor(z));
        return palette.waterTint(biome);
    }

    void outlineStyle(GameView.OutlineStyle style) {
        this.outlineStyle = Objects.requireNonNull(style, "style");
    }

    void handStyle(FirstPersonItem.Style style) {
        this.handStyle = Objects.requireNonNull(style, "style");
    }

    void cyclePerspective() {
        perspective = (perspective + 1) % 3;
    }

    boolean freelooking() {
        return freelook;
    }

    void freelook(boolean active) {
        if (active != freelook) {
            freelook = active;
            freeYaw = 0f;
            freePitch = 0f;
        }
    }

    void freeLook(float yawDegrees, float pitchDegrees) {
        freeYaw += yawDegrees;
        freePitch = Math.max(-90f - play.pitch(), Math.min(90f - play.pitch(), freePitch + pitchDegrees));
    }

    void zoom(float factor, boolean smooth) {
        zoomTarget = Math.max(1f, factor);
        smoothZoom = smooth;
    }

    float magnification() {
        return camera.magnification();
    }

    /** Carries visual state across an in-game modern resource pack reload. */
    void inherit(ModernGameView previous) {
        ticks = previous.ticks;
        perspective = previous.perspective;
        zoomTarget = previous.zoomTarget;
        smoothZoom = previous.smoothZoom;
        handStyle = previous.handStyle;
        outlineStyle = previous.outlineStyle;
        shownMain = previous.shownMain;
        shownSlot = previous.shownSlot;
        equipped = previous.equipped;
        prevEquipped = previous.prevEquipped;
        shownOff = previous.shownOff;
        offEquipped = previous.offEquipped;
        prevOffEquipped = previous.prevOffEquipped;
    }

    /** Records section uploads reserved in {@link #beforeFrame} while the loading screen still covers the world. */
    void preload(VulkanFrame frame) {
        world.upload(frame);
    }

    @Override
    public String id() {
        return ID;
    }

    @Override
    public boolean needsDepth() {
        return true;
    }

    @Override
    public boolean rendersToSwapchain() {
        return true;
    }

    @Override
    public void tick() {
        ticks++;
        ConfigSnapshot values = config.get();
        ModernMovement movement = play.movement();
        ModernWorld current = play.session().world();
        int bx = (int) Math.floor(movement.x());
        int by = (int) Math.floor(movement.y());
        int bz = (int) Math.floor(movement.z());
        int light = current.light(bx, by, bz);
        int skyLevel = Math.max(0, (light >> 4) - Sky.skylightSubtracted(play.worldTime(), play.rain(), play.thunder()));
        int level = Math.max(skyLevel, light & 15);
        world.sky().tick(play.dimension().levelBrightness(level), values.get(ClientSettings.WORLD_RENDER_DISTANCE));

        // Walk bobbing & fall tilt (Player.aiStep)
        prevWalkDist = walkDist;
        walkDist = movement.walkDistance();
        prevCameraYawBob = cameraYawBob;
        prevCameraPitchBob = cameraPitchBob;
        float horizSpeed = movement.onGround() && !movement.flying()
                ? Math.min(0.1f, (float) Math.hypot(movement.motionX(), movement.motionZ())) : 0f;
        float fallPitch = movement.onGround() || movement.flying()
                ? 0f : (float) Math.atan(-movement.motionY() * 0.2) * 15f;
        cameraYawBob += (horizSpeed - cameraYawBob) * 0.4f;
        cameraPitchBob += (fallPitch - cameraPitchBob) * 0.8f;

        // First-person arm look inertia (LocalPlayer.aiStep)
        prevArmPitch = armPitch;
        prevArmYaw = armYaw;
        armPitch += (play.pitch() - armPitch) * 0.5f;
        armYaw += (play.yaw() - armYaw) * 0.5f;

        // Camera effects (FOV sprint/speed/flight/bow + zoom + nausea)
        ModernCombat combat = play.combat();
        boolean drawingBow = combat.isUsingItem() && "bow".equals(combat.useAnimation());
        double groundSpeed = movement.attributes().value(ModernAttributes.MOVEMENT_SPEED);
        int nauseaTicks = play.hasNausea() ? 100 : -1;
        camera.tick(movement.flying(), 0.1f, groundSpeed, drawingBow, combat.useTicks(),
                zoomTarget, smoothZoom, nauseaTicks);

        // Equip raise/lower for mainhand and offhand
        prevEquipped = equipped;
        ModernItemStack held = play.session().inventory().heldItem();
        int slot = play.selected();
        boolean mainChanged = slot != shownSlot || !sameStack(shownMain, held);
        float mainTarget = mainChanged ? 0f : 1f;
        equipped += Math.clamp(mainTarget - equipped, -0.4f, 0.4f);
        if (equipped < 0.1f) {
            shownMain = held;
            shownSlot = slot;
        }
        prevOffEquipped = offEquipped;
        ModernItemStack off = play.session().inventory().playerSlot(ModernInventory.OFFHAND);
        boolean offChanged = !sameStack(shownOff, off);
        float offTarget = offChanged ? 0f : 1f;
        offEquipped += Math.clamp(offTarget - offEquipped, -0.4f, 0.4f);
        if (offEquipped < 0.1f) {
            shownOff = off;
        }

        // Particles & rain splashes
        particleEffects.level(switch (values.get(ClientSettings.WORLD_PARTICLES)) {
            case ALL -> ParticleEffects.Level.ALL;
            case DECREASED -> ParticleEffects.Level.DECREASED;
            case MINIMAL -> ParticleEffects.Level.MINIMAL;
        });
        particleEffects.camera(movement.x(), movement.eyeY(), movement.z());
        if (weather != null) {
            weather.tick();
            if (rainSource != null && values.get(ClientSettings.WORLD_RAIN)) {
                particleEffects.rain(rainSource, play.rain(), ticks, movement.x(), movement.y(), movement.z());
            }
        }
        particleEffects.tick();
        particles.tick();
    }

    private static boolean sameStack(ModernItemStack a, ModernItemStack b) {
        return a == null ? b == null : b != null && a.item() == b.item();
    }

    @Override
    public boolean ready() {
        if (!play.placed() || streamer == null) {
            return false;
        }
        ModernWorld current = play.session().world();
        int cx = Math.floorDiv((int) Math.floor(play.movement().x()), 16);
        int cz = Math.floorDiv((int) Math.floor(play.movement().z()), 16);
        if (!current.isLoaded(cx, cz)) {
            return false;
        }
        int playerSecY = Math.floorDiv((int) Math.floor(play.movement().y()), 16);
        int minSec = Math.max(current.minSection(), playerSecY - 1);
        int maxSec = Math.min(current.maxSection(), playerSecY + 1);
        for (int sy = minSec; sy <= maxSec; sy++) {
            if (!streamer.settled(cx, sy, cz)) {
                return false;
            }
        }
        return true;
    }

    @Override
    public void beforeFrame(int width, int height) {
        if (needsOwnTarget && width > 0 && height > 0
                && (ownTarget == null || ownTarget.width() != width || ownTarget.height() != height)) {
            if (ownTarget != null) {
                ownTarget.close();
            }
            ownTarget = renderer.createRenderTarget(width, height, SCENE_FORMAT, true, false, true);
        }
        ModernWorld current = play.session().world();
        int gen = play.worldGeneration();
        if (biomesGeneration != gen) {
            biomesGeneration = gen;
            installBiomes();
        }
        if (streamer == null || gen != streamedGeneration) {
            if (streamer != null) {
                streamer.close();
                world.clearSections();
            }
            streamer = new SectionStreamer(new ModernSource(current), true, () -> {
                ModernChunkMesher mesher = new ModernChunkMesher();
                return (sx, sy, sz, ids, light, biomes, ao, leaf) ->
                        mesher.mesh(sx, sy, sz, ids, light, biomes, palette, ao, leaf);
            }, world);
            applyTuningToWorld();
            weather = new ModernWeather(current, palette.states(), biomeTemp, biomePrecip);
            rainSource = new ModernRainSource(current, weather);
            particles.clear();
            particles.world(new ModernParticleWorld(current, palette.states()));
            streamedGeneration = gen;
        }
        OverworldBackground.Settings options = ClientApp.worldSettings(config.get());
        int cx = Math.floorDiv((int) Math.floor(play.movement().x()), 16);
        int cz = Math.floorDiv((int) Math.floor(play.movement().z()), 16);
        streamer.update(cx, cz, options.renderDistanceChunks(), options.ambientOcclusion(), options.leaves());
        current.drainChanged(key -> streamer.invalidate(
                ModernWorld.sectionKeyX(key), ModernWorld.sectionKeyY(key), ModernWorld.sectionKeyZ(key)));
        entityRenderer.beforeFrame();
        world.prepareUploads();
        particleRenderer.reserve(particles, renderer.framesInFlight());
    }

    @Override
    public void render(VulkanFrame frame, VulkanRenderTarget scene, float partialTick) {
        renderScene(frame, scene, partialTick);
    }

    @Override
    public void renderToSwapchain(VulkanFrame frame, float partialTick) {
        renderScene(frame, null, partialTick);
    }

    private void renderScene(VulkanFrame frame, VulkanRenderTarget scene, float partialTick) {
        world.animate(ticks);
        boolean swapchain = scene == null;
        boolean direct = swapchain || scene.hasDepth();
        needsOwnTarget = !direct;
        VulkanRenderTarget target = swapchain ? null : direct ? scene
                : ownTarget != null && ownTarget.width() == scene.width() && ownTarget.height() == scene.height()
                ? ownTarget : null;
        if (!swapchain && target == null) {
            frame.beginRendering(scene, true, 0.52f, 0.70f, 1f, 1f);
            frame.endRendering();
            return;
        }
        int sceneWidth = swapchain ? frame.width() : target.width();
        int sceneHeight = swapchain ? frame.height() : target.height();
        ConfigSnapshot values = config.get();
        OverworldBackground.Settings options = ClientApp.worldSettings(values);
        int distance = options.renderDistanceChunks();
        float reach = distance * 16f;

        float lookYaw = play.yaw() + freeYaw;
        float lookPitch = Math.clamp(play.pitch() + freePitch, -90f, 90f);
        double yawRad = Math.toRadians(lookYaw);
        double pitchRad = Math.toRadians(lookPitch);
        forward[0] = (float) (-Math.sin(yawRad) * Math.cos(pitchRad));
        forward[1] = (float) -Math.sin(pitchRad);
        forward[2] = (float) (Math.cos(yawRad) * Math.cos(pitchRad));

        double eyeX = play.eyeX(partialTick);
        double eyeY = play.eyeY(partialTick);
        double eyeZ = play.eyeZ(partialTick);
        double feetX = eyeX;
        double feetY = play.feetY(partialTick);
        double feetZ = eyeZ;
        float cameraYaw = lookYaw;
        float cameraPitch = lookPitch;
        int activePerspective = freelook ? Math.max(perspective, 1) : perspective;
        if (activePerspective > 0) {
            double back = thirdPersonDistance(play.session().world(), eyeX, eyeY, eyeZ,
                    activePerspective, lookYaw, lookPitch) * (activePerspective == 2 ? -1.0 : 1.0);
            eyeX -= forward[0] * back;
            eyeY -= forward[1] * back;
            eyeZ -= forward[2] * back;
            if (activePerspective == 2) {
                forward[0] = -forward[0];
                forward[1] = -forward[1];
                forward[2] = -forward[2];
                cameraYaw += 180f;
                cameraPitch = -cameraPitch;
            }
        }

        Sky sky = world.sky();
        options.applyTo(sky);
        sky.flat = play.flat();
        sky.dimension = play.dimension();
        sky.feetX = feetX;
        sky.feetY = feetY;
        sky.feetZ = feetZ;
        sky.millis = System.currentTimeMillis();
        Sky.Medium medium = play.movement().eyeInWater() ? Sky.Medium.WATER
                : play.movement().eyeInLava() ? Sky.Medium.LAVA : Sky.Medium.AIR;
        sky.update(play.worldTime(), partialTick, play.rain(), play.thunder(), 0.8f,
                forward[0], forward[1], forward[2], eyeY, distance, medium);
        float nightVision = play.nightVision(partialTick);
        sky.nightVision = nightVision;
        sky.blindness = (play.hasBlindness() || play.hasDarkness()) ? 100 : -1;
        world.setLighting(sky.dimension, sky.sunBrightness, 0f, values.get(ClientSettings.WORLD_BRIGHTNESS), nightVision);
        float weatherStrength = values.get(ClientSettings.WORLD_RAIN) ? play.rain() : 0f;
        world.setWeather(weather, weatherStrength, ticks, partialTick, feetX, feetY, feetZ);

        float[] eyeTransform = camera.update(play.hurtTicks(), play.hurtYaw(), prevWalkDist, walkDist,
                prevCameraYawBob, cameraYawBob, prevCameraPitchBob, cameraPitchBob,
                values.get(ClientSettings.WORLD_VIEW_BOBBING), values.get(ClientSettings.WORLD_HURT_SHAKE), partialTick);
        float fov = camera.fov(values.get(ClientSettings.WORLD_FOV), partialTick);
        if (medium != Sky.Medium.AIR) {
            fov = fov * 60f / 70f;
        }
        float fovRad = (float) Math.toRadians(fov);
        world.prepare(frame, sceneWidth, sceneHeight, eyeX, eyeY, eyeZ, forward, fovRad, reach + 96f, eyeTransform);
        cameraPosition[0] = eyeX;
        cameraPosition[1] = eyeY;
        cameraPosition[2] = eyeZ;
        if (particleSheet != null) {
            particleRenderer.prepare(frame, particles, cameraPosition);
        }
        world.lightmap(lightmap);

        CloudRenderer.Mode cloudMode = clouds == null || !sky.dimension.surface() ? CloudRenderer.Mode.OFF : switch (values.get(ClientSettings.WORLD_CLOUDS)) {
            case OFF -> CloudRenderer.Mode.OFF;
            case FAST -> CloudRenderer.Mode.FAST;
            case FANCY -> CloudRenderer.Mode.FANCY;
        };
        float cloudHeight = values.get(ClientSettings.WORLD_CLOUD_HEIGHT);
        boolean belowClouds = eyeY < 192.0 + cloudHeight * 128.0;

        if (swapchain) {
            frame.beginSwapchainScene(SCENE_FORMAT, 0f, 0f, 0f, 1f);
        } else {
            frame.beginRendering(target, true, 0f, 0f, 0f, 1f);
        }
        boolean cloudsBetween = belowClouds && cloudMode != CloudRenderer.Mode.OFF;
        boolean skyLast = !cloudsBetween && world.skyAfterSolid();
        if (!skyLast) {
            world.renderSky(frame);
        }
        if (cloudsBetween) {
            clouds.draw(frame, cloudMode, sky, ticks + partialTick, eyeX, eyeY, eyeZ, cloudHeight, world.viewProjection());
        }
        world.renderSolid(frame, options.fog());
        if (skyLast) {
            world.renderSky(frame);
        }
        world.fog(fog);
        int hitArgb = values.get(ClientSettings.WORLD_HIT_COLOR);
        boolean shadows = values.get(ClientSettings.WORLD_ENTITY_SHADOWS);
        entityRenderer.drawEntities(frame, world.viewProjection(), play, world, eyeX, eyeY, eyeZ,
                fog, lightmap, hitArgb, shadows, partialTick, activePerspective > 0);
        entityRenderer.drawCracks(frame, world.viewProjection(), play, palette, eyeX, eyeY, eyeZ);
        drawOutlines(frame, eyeX, eyeY, eyeZ, fovRad, sceneHeight, partialTick);
        if (particleSheet != null) {
            world.cameraBasis(right, up);
            particleRenderer.draw(frame, particles, particleSheet, explosionSheet, world.blockTextures(), lightmap,
                    partialTick, world.viewProjection(), cameraPosition, right, up);
        }
        world.renderWeather(frame);
        world.renderTranslucent(frame);
        border.drawWall(frame, world.viewProjection(), play.movement().border(), distance,
                eyeX, eyeY, eyeZ, feetX, feetZ, play.movement().x(), play.movement().z(), sky.millis);
        entityRenderer.drawNameTags(frame, world.viewProjection(), play, world, eyeX, eyeY, eyeZ,
                cameraYaw, cameraPitch, partialTick);
        if (!belowClouds && cloudMode != CloudRenderer.Mode.OFF) {
            clouds.draw(frame, cloudMode, sky, ticks + partialTick, eyeX, eyeY, eyeZ, cloudHeight, world.viewProjection());
        }
        if (activePerspective == 0 && play.gameMode() != 3) {
            drawHand(frame, partialTick, eyeX, eyeY, eyeZ, medium != Sky.Medium.AIR, reach, sceneWidth, sceneHeight);
        }
        border.drawWarning(frame, play.movement().border().warning(play.movement().x(), play.movement().z()));
        frame.endRendering();
        if (!direct) {
            frame.beginRendering(scene, false, 0f, 0f, 0f, 1f);
            frame.bindPipeline(blit);
            frame.bindImage(target);
            frame.draw(3, 1, 0, 0);
            frame.endRendering();
        }
    }

    private void drawHand(VulkanFrame frame, float partialTick, double eyeX, double eyeY, double eyeZ,
                          boolean submerged, float reach, int sceneWidth, int sceneHeight) {
        frame.clearDepth();
        float handFov = submerged ? 60f : 70f;
        Mat4.perspective((float) Math.toRadians(handFov), sceneWidth / (float) Math.max(1, sceneHeight),
                0.05f, reach * 2f, handProjection);
        int packed = play.session().world().light((int) Math.floor(eyeX), (int) Math.floor(eyeY), (int) Math.floor(eyeZ));
        int lightRgb = lightmap[(packed >> 4 & 15) * 16 + (packed & 15)];
        float interpArmPitch = prevArmPitch + (armPitch - prevArmPitch) * partialTick;
        float interpArmYaw = prevArmYaw + (armYaw - prevArmYaw) * partialTick;
        float mainEquip = 1f - (prevEquipped + (equipped - prevEquipped) * partialTick);
        float offEquip = 1f - (prevOffEquipped + (offEquipped - prevOffEquipped) * partialTick);
        ModernCombat combat = play.combat();
        boolean using = combat.isUsingItem();
        FirstPersonItem.Use activeUse = mapUseAnimation(combat.useAnimation());
        int maxUse = combat.useDuration() > 0 ? combat.useDuration() : 72000;
        float useLeft = Math.max(0f, maxUse - combat.useTicks() - partialTick + 1f);
        boolean usingMain = using && combat.useHand() == ModernSession.HAND_MAIN;
        boolean usingOff = using && combat.useHand() == ModernSession.HAND_OFF;
        entityRenderer.renderHand(frame, play, shownMain, shownOff, mainEquip, offEquip,
                combat.swingProgress(partialTick), combat.swingHand(),
                play.pitch(), play.yaw(), play.pitch() - interpArmPitch, play.yaw() - interpArmYaw,
                usingMain ? activeUse : FirstPersonItem.Use.NONE, usingMain, useLeft, maxUse,
                usingOff ? activeUse : FirstPersonItem.Use.NONE, usingOff, useLeft, maxUse,
                handStyle, lightRgb, camera.hand(), handProjection);
    }

    private static FirstPersonItem.Use mapUseAnimation(String name) {
        if (name == null) {
            return FirstPersonItem.Use.NONE;
        }
        return switch (name) {
            case "eat" -> FirstPersonItem.Use.EAT;
            case "drink" -> FirstPersonItem.Use.DRINK;
            case "block" -> FirstPersonItem.Use.BLOCK;
            case "bow", "spear", "crossbow" -> FirstPersonItem.Use.BOW;
            default -> FirstPersonItem.Use.NONE;
        };
    }

    private double thirdPersonDistance(ModernWorld current, double eyeX, double eyeY, double eyeZ,
                                       int activePerspective, float lookYaw, float lookPitch) {
        double distance = 4.0;
        double yawRad = Math.toRadians(lookYaw);
        double pitchRad = Math.toRadians(activePerspective == 2 ? lookPitch + 180f : lookPitch);
        double dx = -Math.sin(yawRad) * Math.cos(pitchRad);
        double dy = -Math.sin(pitchRad);
        double dz = Math.cos(yawRad) * Math.cos(pitchRad);
        StateTable states = palette.states();
        ShapeTable shapes = states.shapes();
        int maxState = palette.blocks().stateCount();
        for (int step = 1; step <= 40; step++) {
            double dist = step * 0.1;
            double px = eyeX - dx * dist;
            double py = eyeY - dy * dist;
            double pz = eyeZ - dz * dist;
            for (int corner = 0; corner < 8; corner++) {
                double cx = px + ((corner & 1) * 2 - 1) * 0.1;
                double cy = py + ((corner >> 1 & 1) * 2 - 1) * 0.1;
                double cz = pz + ((corner >> 2 & 1) * 2 - 1) * 0.1;
                int bx = (int) Math.floor(cx);
                int by = (int) Math.floor(cy);
                int bz = (int) Math.floor(cz);
                int state = current.state(bx, by, bz);
                if (state <= 0 || state >= maxState) {
                    continue;
                }
                double[] boxes = shapes.boxes(states.collision(state));
                double lx = cx - bx;
                double ly = cy - by;
                double lz = cz - bz;
                for (int i = 0; i < boxes.length; i += 6) {
                    if (lx >= boxes[i] && lx <= boxes[i + 3]
                            && ly >= boxes[i + 1] && ly <= boxes[i + 4]
                            && lz >= boxes[i + 2] && lz <= boxes[i + 5]) {
                        return Math.max(0.1, dist - 0.1);
                    }
                }
            }
        }
        return distance;
    }

    /** Draws the targeted block's voxel outline and (when Hitboxes is on) tracked entities' boxes and look vectors. */
    private void drawOutlines(VulkanFrame frame, double eyeX, double eyeY, double eyeZ, float fovRad, int height,
                              float partialTick) {
        GameView.OutlineStyle style = outlineStyle;
        ModernPicker.BlockHit block = style.block() ? play.pick().block() : null;
        var allEntities = style.hitboxes() ? play.session().entities().all() : List.<ModernEntities.Entity>of();
        if (block == null && allEntities.isEmpty()) {
            return;
        }
        outlines.begin(frame, world.viewProjection(), fovRad, height);
        if (block != null) {
            StateTable states = palette.states();
            ShapeTable shapes = states.shapes();
            int state = play.session().world().state(block.x(), block.y(), block.z());
            double[] boxes = state > 0 && state < palette.blocks().stateCount()
                    ? shapes.boxes(states.outline(state)) : shapes.boxes(ShapeTable.FULL);
            double grow = 0.002;
            for (int i = 0; i < boxes.length; i += 6) {
                outlines.box(
                        (float) (block.x() + boxes[i] - grow - eyeX),
                        (float) (block.y() + boxes[i + 1] - grow - eyeY),
                        (float) (block.z() + boxes[i + 2] - grow - eyeZ),
                        (float) (block.x() + boxes[i + 3] + grow - eyeX),
                        (float) (block.y() + boxes[i + 4] + grow - eyeY),
                        (float) (block.z() + boxes[i + 5] + grow - eyeZ),
                        style.blockArgb(), style.blockWidth());
            }
        }
        for (ModernEntities.Entity entity : allEntities) {
            if (!style.everyEntity() && !entity.isPlayer()) {
                continue;
            }
            float half = (float) (entity.width() * 0.5);
            float h = (float) entity.height();
            if (half <= 0f || h <= 0f) {
                continue;
            }
            float ex = (float) (entity.prevX() + (entity.x() - entity.prevX()) * partialTick - eyeX);
            float ey = (float) (entity.prevY() + (entity.y() - entity.prevY()) * partialTick - eyeY);
            float ez = (float) (entity.prevZ() + (entity.z() - entity.prevZ()) * partialTick - eyeZ);
            outlines.box(ex - half, ey, ez - half, ex + half, ey + h, ez + half, style.hitboxArgb(), 1.5f);
            if (style.lookLine() && entity.facts() != null && entity.facts().living()) {
                float eye = entity.isPlayer() ? ((entity.sharedFlags() & 0x02) != 0 ? 1.27f : 1.62f) : h * 0.85f;
                outlines.box(ex - half, ey + eye - 0.01f, ez - half, ex + half, ey + eye + 0.01f, ez + half,
                        0xFFFF0000, 1.5f);
                float headYaw = entity.prevHeadYaw() + (entity.headYaw() - entity.prevHeadYaw()) * partialTick;
                float headPitch = entity.prevPitch() + (entity.pitch() - entity.prevPitch()) * partialTick;
                double yr = Math.toRadians(headYaw);
                double pr = Math.toRadians(headPitch);
                float lx = (float) (-Math.sin(yr) * Math.cos(pr)) * 2f;
                float ly = (float) -Math.sin(pr) * 2f;
                float lz = (float) (Math.cos(yr) * Math.cos(pr)) * 2f;
                outlines.line(ex, ey + eye, ez, ex + lx, ey + eye + ly, ez + lz, 0xFF0000FF, 1.5f);
            }
        }
        outlines.end();
    }

    private void installBiomes() {
        List<ServerRegistries.Entry> entries = play.session().registries().entries("worldgen/biome");
        int count = entries.size();
        int[] grass = new int[count];
        int[] foliage = new int[count];
        int[] water = new int[count];
        int[] dryFoliage = new int[count];
        float[] temp = new float[count];
        boolean[] precip = new boolean[count];
        for (int i = 0; i < count; i++) {
            Nbt data = entries.get(i).data();
            float t = 0.8f;
            float d = 0.4f;
            boolean p = true;
            int gColor = -1;
            int fColor = -1;
            int wColor = -1;
            int dfColor = -1;
            String grassMod = "";
            if (data instanceof NbtCompound cmp) {
                t = floatVal(cmp.get("temperature"), 0.8f);
                d = floatVal(cmp.get("downfall"), 0.4f);
                if (cmp.get("has_precipitation") instanceof NbtNumber n) {
                    p = n.intValue() != 0;
                }
                NbtCompound effects = cmp.getCompound("effects");
                gColor = rgb(effects.get("grass_color"), -1);
                fColor = rgb(effects.get("foliage_color"), -1);
                wColor = rgb(effects.get("water_color"), -1);
                dfColor = rgb(effects.get("dry_foliage_color"), -1);
                grassMod = effects.getString("grass_color_modifier");
            }
            if (gColor < 0) {
                gColor = palette.sampleGrassColormap(t, d);
            }
            if ("swamp".equals(grassMod)) {
                gColor = 0x6A7039;
            } else if ("dark_forest".equals(grassMod)) {
                gColor = ((gColor & 0xFEFEFE) + 0x28340A) >> 1;
            }
            if (fColor < 0) {
                fColor = palette.sampleFoliageColormap(t, d);
            }
            if (wColor < 0) {
                wColor = 0x3F76E4;
            }
            if (dfColor < 0) {
                dfColor = palette.sampleDryFoliageColormap(t, d);
            }
            grass[i] = gColor;
            foliage[i] = fColor;
            water[i] = wColor;
            dryFoliage[i] = dfColor;
            temp[i] = t;
            precip[i] = p;
        }
        palette.setBiomes(grass, foliage, water, dryFoliage);
        biomeTemp = temp;
        biomePrecip = precip;
    }

    private static float floatVal(Nbt nbt, float fallback) {
        return nbt instanceof NbtNumber num ? num.floatValue() : fallback;
    }

    private static int rgb(Nbt nbt, int fallback) {
        if (nbt instanceof NbtNumber num) {
            return num.intValue() & 0xFFFFFF;
        }
        if (nbt instanceof NbtString str) {
            String s = str.value().trim();
            if (s.startsWith("#")) {
                s = s.substring(1);
            }
            if (s.length() == 6) {
                try {
                    return Integer.parseInt(s, 16) & 0xFFFFFF;
                } catch (NumberFormatException ignored) {
                }
            }
        }
        return fallback;
    }

    @Override
    public void close() {
        play.onViewEvent(null);
        play.digFeedback(null);
        if (streamer != null) {
            streamer.close();
        }
        if (clouds != null) {
            clouds.close();
        }
        particleRenderer.close();
        if (particleSheet != null) {
            particleSheet.close();
        }
        if (explosionSheet != null) {
            explosionSheet.close();
        }
        border.close();
        entityRenderer.close();
        outlines.close();
        world.close();
        blit.close();
        if (ownTarget != null) {
            ownTarget.close();
        }
    }

    /** Applies dynamic runtime budgets and effect quality from the hardware profile tuner. */
    void applyTuning(HardwareTuning tuning) {
        if (tuning == null || tuning.equals(this.activeTuning)) {
            return;
        }
        this.activeTuning = tuning;
        applyTuningToWorld();
    }

    private void applyTuningToWorld() {
        HardwareTuning tuning = this.activeTuning;
        if (tuning == null) {
            return;
        }
        if (streamer != null) {
            streamer.setWorkerCount(tuning.meshWorkers());
        }
        if (world != null) {
            world.setUploadBudgetBytes(tuning.uploadBudgetBytes());
            world.setSortBudgetQuads(tuning.sortBudgetQuads());
            world.setWeatherRange(tuning.weatherRange());
            world.setOcclusionCulling(OCCLUSION_CULLING && tuning.occlusionCulling());
        }
        particles.limit(tuning.particleLimit());
        entityRenderer.uploadCap(tuning.entityUploadCap());
    }

    int meshPending() {
        return streamer != null ? streamer.pendingCount() : 0;
    }

    int visibleSections() {
        return world != null ? world.visibleSections() : 0;
    }

    int pendingUploads() {
        return world != null ? world.pendingUploads() : 0;
    }

    String geometryStats() {
        return world != null ? world.geometryStats() : null;
    }

    /** Adapts {@link ModernWorld} (with dynamic minSection..maxSection and 3D biomes) to {@link BlockSource}. */
    private record ModernSource(ModernWorld world) implements BlockSource {
        @Override
        public int minSectionY() {
            return world.minSection();
        }

        @Override
        public int maxSectionY() {
            return world.maxSection();
        }

        @Override
        public void fill(int sectionX, int sectionY, int sectionZ, char[] ids, byte[] light) {
            world.copy(sectionX * 16 - HALO, sectionY * 16 - HALO, sectionZ * 16 - HALO,
                    PADDED, PADDED, PADDED, ids, light);
        }

        @Override
        public boolean empty(int sectionX, int sectionY, int sectionZ) {
            return world.sectionAbsent(sectionX, sectionY, sectionZ);
        }

        @Override
        public void fillBiomes(int sectionX, int sectionZ, byte[] biomes) {
            world.copyBiomes(sectionX * 16 - HALO, sectionZ * 16 - HALO, PADDED, PADDED, biomes);
        }

        @Override
        public void fillBiomes(int sectionX, int sectionY, int sectionZ, byte[] biomes) {
            world.copyBiomes(sectionX * 16 - HALO, (sectionY << 4) + 8, sectionZ * 16 - HALO, PADDED, PADDED, biomes);
        }
    }

    /** Particle collision and light against {@link ModernWorld}. */
    private record ModernParticleWorld(ModernWorld world, StateTable states) implements ParticleSystem.World {
        @Override
        public boolean solid(int x, int y, int z) {
            int state = world.state(x, y, z);
            return state > 0 && states.has(state, StateTable.StateFlag.SOLID);
        }

        @Override
        public boolean water(int x, int y, int z) {
            int state = world.state(x, y, z);
            if (state <= 0) {
                return false;
            }
            String fluid = states.fluid(state);
            return "water".equals(fluid) || "flowing_water".equals(fluid);
        }

        @Override
        public int light(int x, int y, int z) {
            return world.light(x, y, z);
        }
    }

    /** Rain splash queries backed by {@link ModernWeather}. */
    private record ModernRainSource(ModernWorld world, ModernWeather weather) implements ParticleEffects.Rain {
        @Override
        public int precipitationHeight(int x, int z) {
            return weather.precipitationHeight(x, z);
        }

        @Override
        public boolean rains(int x, int y, int z) {
            return weather.precipitates(x, z) && weather.temperature(x, y, z) >= 0.15f;
        }

        @Override
        public int state(int x, int y, int z) {
            return world.state(x, y, z);
        }
    }

    /** Per-tick cached column lookup for rain and snow around the camera. */
    private static final class ModernWeather implements SkyRenderer.Weather {
        private static final int SIZE = 32;
        private final ModernWorld world;
        private final StateTable states;
        private final float[] biomeTemp;
        private final boolean[] biomePrecip;
        private final int[] stamp = new int[SIZE * SIZE];
        private final int[] colX = new int[SIZE * SIZE];
        private final int[] colZ = new int[SIZE * SIZE];
        private final int[] height = new int[SIZE * SIZE];
        private final int[] biome = new int[SIZE * SIZE];
        private final int[] lightY = new int[SIZE * SIZE];
        private final int[] lightVal = new int[SIZE * SIZE];
        private int generation = 1;

        ModernWeather(ModernWorld world, StateTable states, float[] biomeTemp, boolean[] biomePrecip) {
            this.world = world;
            this.states = states;
            this.biomeTemp = biomeTemp;
            this.biomePrecip = biomePrecip;
        }

        void tick() {
            generation++;
        }

        private int slot(int x, int z) {
            int slot = (x & (SIZE - 1)) | (z & (SIZE - 1)) * SIZE;
            if (stamp[slot] != generation || colX[slot] != x || colZ[slot] != z) {
                stamp[slot] = generation;
                colX[slot] = x;
                colZ[slot] = z;
                height[slot] = computeHeight(x, z);
                biome[slot] = world.biome(x, Math.max(world.minY(), height[slot]), z);
                lightY[slot] = Integer.MIN_VALUE;
            }
            return slot;
        }

        private int computeHeight(int x, int z) {
            int minY = world.minY();
            int maxY = minY + world.height() - 1;
            for (int y = maxY; y >= minY; y--) {
                int state = world.state(x, y, z);
                if (state != 0 && (states.has(state, StateTable.StateFlag.SOLID)
                        || !"empty".equals(states.fluid(state)))) {
                    return y + 1;
                }
            }
            return minY;
        }

        @Override
        public int precipitationHeight(int x, int z) {
            return height[slot(x, z)];
        }

        @Override
        public boolean precipitates(int x, int z) {
            int b = biome[slot(x, z)];
            return b < 0 || b >= biomePrecip.length || biomePrecip[b];
        }

        @Override
        public float temperature(int x, int y, int z) {
            int b = biome[slot(x, z)];
            return b >= 0 && b < biomeTemp.length ? biomeTemp[b] : 0.8f;
        }

        @Override
        public int light(int x, int y, int z) {
            int slot = slot(x, z);
            if (lightY[slot] != y) {
                lightY[slot] = y;
                lightVal[slot] = world.light(x, y, z);
            }
            return lightVal[slot];
        }
    }
}
