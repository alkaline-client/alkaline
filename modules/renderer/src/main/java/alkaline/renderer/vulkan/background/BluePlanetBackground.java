package alkaline.renderer.vulkan.background;

import alkaline.renderer.vulkan.resource.PipelineSpec;
import alkaline.renderer.vulkan.resource.RenderTargetFormat;
import alkaline.renderer.vulkan.resource.VulkanFrame;
import alkaline.renderer.vulkan.resource.VulkanPipeline;
import alkaline.renderer.vulkan.resource.VulkanRenderTarget;
import alkaline.renderer.vulkan.resource.VulkanRenderer;
import java.nio.ByteBuffer;
import java.util.Objects;
import org.lwjgl.system.MemoryUtil;

/**
 * "Blue Planet": deep space, a procedurally generated Earth with a physical scattering atmosphere, the Moon,
 * the bright planets, and a foreground geostationary satellite.
 *
 * <p>Bake: Earth surface+clouds (2048x1024 mipped), Earth aux (2048x1024 mipped), Moon (512x256), and a 256x64
 * spherical atmosphere transmittance LUT are baked across the first 16 frames using tight strip render areas.
 *
 * <p>Runtime: renders in three scissored passes (space+Moon with inner-Earth early-out, scissored Earth+atmosphere
 * with LUT + ozone + GGX ocean glint + sub-pixel limb AA, and scissored satellite), directly into the swapchain
 * image on non-blur frames.
 */
public final class BluePlanetBackground implements MenuBackground {
    public static final String ID = "blue_planet";
    private static final int EARTH_WIDTH = 2048;
    private static final int EARTH_HEIGHT = 1024;
    private static final int EARTH_MIPS = 6;
    private static final int AUX_WIDTH = 1024;
    private static final int AUX_HEIGHT = 512;
    private static final int AUX_MIPS = 5;
    private static final int MOON_WIDTH = 512;
    private static final int MOON_HEIGHT = 256;
    private static final int LUT_WIDTH = 256;
    private static final int LUT_HEIGHT = 64;
    /** Rows baked per strip: 8 strips for Earth surface (128 rows) + 8 strips for Earth aux (64 rows). */
    private static final int SURFACE_BAKE_ROWS = 128;
    private static final int AUX_BAKE_ROWS = 64;
    private static final int EARTH_STRIPS = 8;
    private static final int TOTAL_STAGES = EARTH_STRIPS * 2;
    private static final float REVEAL_SECONDS = 1.2f;
    private static final long EPHEMERIS_MILLIS = 60_000L;
    private static final float TAN_HALF_FOV = (float) Math.tan(Math.toRadians(25.0));
    private static final float EARTH_RADIUS = 3.4f;
    private static final float ATMO_RADIUS = EARTH_RADIUS * 1.032f;
    private static final float EARTH_DISTANCE = 8.2f;
    private static final float SATELLITE_DISTANCE = 4.2f;
    private static final float SATELLITE_SCALE = 0.50f;
    private static final float SATELLITE_BOUNDS = 3.3f;
    private static final float EARTH_SPIN = 0.010f;
    private static final float CLOUD_DRIFT = 0.0035f;
    /** Grazing side-front sun lighting creates a rich crescent terminator, twilight limb, and night city lights. */
    private static final float SUN_X = -0.72f;
    private static final float SUN_Y = 0.30f;
    private static final float SUN_Z = -0.62f;
    private static final float MOON_NDC_X = -0.62f;
    private static final float MOON_NDC_Y = -0.46f;

    private final VulkanRenderTarget earthSurface;
    private final VulkanRenderTarget earthAux;
    private final VulkanRenderTarget moonMap;
    private final VulkanRenderTarget atmoLut;
    private final VulkanPipeline bake;
    private final VulkanPipeline atmoLutBake;
    private final VulkanPipeline skyOffscreen;
    private final VulkanPipeline skyDirect;
    private final VulkanPipeline earthOffscreen;
    private final VulkanPipeline earthDirect;
    private final VulkanPipeline satOffscreen;
    private final VulkanPipeline satDirect;
    private final ByteBuffer push = MemoryUtil.memCalloc(PipelineSpec.MAX_PUSH_CONSTANT_BYTES);

    private final float[] sun = new float[3];
    private final float[] earth = new float[3];
    private final float[] satellite = new float[16];
    private final float[] axisX = new float[3];
    private final float[] axisY = new float[3];
    private final float[] axisZ = new float[3];
    private final float[] north = new float[3];
    private final float[] planets = new float[SkyEphemeris.PLANETS];
    private final float[] planetAxisRight = new float[3];
    private final float[] moonCenter = new float[3];
    private final float[] moonRight = new float[3];
    private final float[] moonUp = new float[3];
    private final float[] moonLight = new float[3];
    private final float[] planetBasisX = new float[3];
    private final float[] planetBasisY = new float[3];
    private final float[] planetBasisZ = new float[3];
    private final float[] axisBounds = new float[4];
    private final int[] scissorBox = new int[4];

    private boolean staticMapsBaked;
    private int bakeStage;
    private float revealStart = -1f;
    private long ephemerisMillis = Long.MIN_VALUE;
    private float moonPhase;
    private long ticks;

    public BluePlanetBackground(VulkanRenderer renderer) {
        Objects.requireNonNull(renderer, "renderer");
        // Precompute Earth's axial tilt basis once (matches shader AXIS = normalize(0.28, 0.70, -0.66)).
        set(planetBasisY, 0.28f, 0.70f, -0.66f);
        normalizeInPlace(planetBasisY);
        cross(planetBasisY, set(planetBasisX, 0f, 0f, 1f), planetBasisX);
        normalizeInPlace(planetBasisX);
        cross(planetBasisX, planetBasisY, planetBasisZ);

        VulkanRenderTarget createdSurface = null;
        VulkanRenderTarget createdAux = null;
        VulkanRenderTarget createdMoon = null;
        VulkanRenderTarget createdLut = null;
        VulkanPipeline createdBake = null;
        VulkanPipeline createdLutBake = null;
        VulkanPipeline createdSkyOff = null;
        VulkanPipeline createdSkyDir = null;
        VulkanPipeline createdEarthOff = null;
        VulkanPipeline createdEarthDir = null;
        VulkanPipeline createdSatOff = null;
        VulkanPipeline createdSatDir = null;
        try {
            createdSurface = renderer.createRenderTarget(EARTH_WIDTH, EARTH_HEIGHT, RenderTargetFormat.RGBA8_UNORM,
                    true, true, false, EARTH_MIPS);
            createdAux = renderer.createRenderTarget(AUX_WIDTH, AUX_HEIGHT, RenderTargetFormat.RGBA8_UNORM,
                    true, true, false, AUX_MIPS);
            createdMoon = renderer.createRenderTarget(MOON_WIDTH, MOON_HEIGHT, RenderTargetFormat.RGBA8_UNORM,
                    true, true);
            createdLut = renderer.createRenderTarget(LUT_WIDTH, LUT_HEIGHT, RenderTargetFormat.RGBA16_FLOAT,
                    true, false);

            createdBake = renderer.createPipeline(PipelineSpec.builder("fullscreen.vert", "blue_planet_bake.frag")
                    .offscreen(RenderTargetFormat.RGBA8_UNORM).pushConstants(8).build());
            createdLutBake = renderer.createPipeline(PipelineSpec.builder("fullscreen.vert", "blue_planet_atmo_lut.frag")
                    .offscreen(RenderTargetFormat.RGBA16_FLOAT).build());

            createdSkyOff = renderer.createPipeline(PipelineSpec.builder("fullscreen.vert", "blue_planet_sky.frag")
                    .offscreen(SCENE_FORMAT).sampledImage(true).pushConstants(120).build());
            createdSkyDir = renderer.createPipeline(PipelineSpec.builder("fullscreen.vert", "blue_planet_sky.frag")
                    .offscreen(SCENE_FORMAT, true).sampledImage(true).pushConstants(120).build());

            createdEarthOff = renderer.createPipeline(PipelineSpec.builder("fullscreen.vert", "blue_planet_earth.frag")
                    .offscreen(SCENE_FORMAT).sampledImages(3).blend(PipelineSpec.Blend.PREMULTIPLIED)
                    .pushConstants(96).build());
            createdEarthDir = renderer.createPipeline(PipelineSpec.builder("fullscreen.vert", "blue_planet_earth.frag")
                    .offscreen(SCENE_FORMAT, true).sampledImages(3).blend(PipelineSpec.Blend.PREMULTIPLIED)
                    .pushConstants(96).build());

            createdSatOff = renderer.createPipeline(PipelineSpec.builder("fullscreen.vert", "blue_planet_sat.frag")
                    .offscreen(SCENE_FORMAT).sampledImage(true).blend(PipelineSpec.Blend.PREMULTIPLIED)
                    .pushConstants(112).build());
            createdSatDir = renderer.createPipeline(PipelineSpec.builder("fullscreen.vert", "blue_planet_sat.frag")
                    .offscreen(SCENE_FORMAT, true).sampledImage(true).blend(PipelineSpec.Blend.PREMULTIPLIED)
                    .pushConstants(112).build());
        } catch (RuntimeException | Error failure) {
            closeQuietly(createdSatDir);
            closeQuietly(createdSatOff);
            closeQuietly(createdEarthDir);
            closeQuietly(createdEarthOff);
            closeQuietly(createdSkyDir);
            closeQuietly(createdSkyOff);
            closeQuietly(createdLutBake);
            closeQuietly(createdBake);
            closeQuietly(createdLut);
            closeQuietly(createdMoon);
            closeQuietly(createdAux);
            closeQuietly(createdSurface);
            MemoryUtil.memFree(push);
            throw failure;
        }
        earthSurface = createdSurface;
        earthAux = createdAux;
        moonMap = createdMoon;
        atmoLut = createdLut;
        bake = createdBake;
        atmoLutBake = createdLutBake;
        skyOffscreen = createdSkyOff;
        skyDirect = createdSkyDir;
        earthOffscreen = createdEarthOff;
        earthDirect = createdEarthDir;
        satOffscreen = createdSatOff;
        satDirect = createdSatDir;
    }

    @Override
    public String id() {
        return ID;
    }

    @Override
    public boolean ready() {
        return staticMapsBaked && bakeStage >= TOTAL_STAGES;
    }

    @Override
    public void tick() {
        ticks++;
    }

    @Override
    public boolean rendersToSwapchain() {
        return true;
    }

    @Override
    public void render(VulkanFrame frame, VulkanRenderTarget target, float partialTick) {
        float time = (ticks + partialTick) / 20f;
        ensureBaked(frame, time);
        long planetsAddr = prepareFrameState(frame, time, target.width(), target.height());
        boolean depth = target.hasDepth();
        frame.beginRendering(target, VulkanFrame.LoadOp.DONT_CARE, 0f, 0f, 0f, 1f);
        drawPasses(frame, target.width(), target.height(), time, planetsAddr, depth);
        frame.endRendering();
    }

    @Override
    public void renderToSwapchain(VulkanFrame frame, float partialTick) {
        float time = (ticks + partialTick) / 20f;
        ensureBaked(frame, time);
        long planetsAddr = prepareFrameState(frame, time, frame.width(), frame.height());
        frame.beginSwapchainScene(SCENE_FORMAT, 0f, 0f, 0f, 1f);
        drawPasses(frame, frame.width(), frame.height(), time, planetsAddr, true);
        frame.endRendering();
    }

    private void ensureBaked(VulkanFrame frame, float time) {
        if (!staticMapsBaked) {
            frame.beginRendering(atmoLut, VulkanFrame.LoadOp.DONT_CARE, 0f, 0f, 0f, 0f);
            frame.bindPipeline(atmoLutBake);
            frame.draw(3, 1, 0, 0);
            frame.endRendering();

            frame.beginRendering(moonMap, VulkanFrame.LoadOp.DONT_CARE, 0f, 0f, 0f, 0f);
            frame.bindPipeline(bake);
            push.clear();
            push.putFloat(0, 0.1871f).putInt(4, 2);
            push.limit(8);
            frame.pushConstants(push);
            frame.draw(3, 1, 0, 0);
            frame.endRendering();
            staticMapsBaked = true;
        }
        if (bakeStage < TOTAL_STAGES) {
            boolean auxPass = bakeStage >= EARTH_STRIPS;
            int strip = auxPass ? bakeStage - EARTH_STRIPS : bakeStage;
            int rows = auxPass ? AUX_BAKE_ROWS : SURFACE_BAKE_ROWS;
            int targetWidth = auxPass ? AUX_WIDTH : EARTH_WIDTH;
            int y = strip * rows;
            VulkanRenderTarget target = auxPass ? earthAux : earthSurface;
            if (strip == 0) {
                frame.beginRendering(target, true, 0f, 0f, 0f, 0f);
                frame.setScissor(0, 0, targetWidth, rows);
            } else {
                frame.beginRenderingArea(target, 0, y, targetWidth, rows);
            }
            frame.bindPipeline(bake);
            push.clear();
            push.putFloat(0, 0.1871f).putInt(4, auxPass ? 1 : 0);
            push.limit(8);
            frame.pushConstants(push);
            frame.draw(3, 1, 0, 0);
            frame.endRendering();
            if (strip == EARTH_STRIPS - 1) {
                frame.generateMipmaps(target);
            }
            bakeStage++;
        } else if (revealStart < 0f) {
            revealStart = time;
        }
    }

    private long prepareFrameState(VulkanFrame frame, float time, int width, int height) {
        updateEphemeris();
        float aspect = width / (float) Math.max(1, height);
        sun[0] = SUN_X;
        sun[1] = SUN_Y;
        sun[2] = SUN_Z;
        normalizeInPlace(sun);

        float drift = (float) Math.sin(time * 0.021) * 0.10f;
        earth[0] = 2.1f * aspect + drift;
        earth[1] = -2.9f + drift * 0.4f;
        earth[2] = -EARTH_DISTANCE;

        // Precompute Moon basis & phase-lit direction on CPU (constant across all pixels).
        set(moonCenter, MOON_NDC_X * aspect * TAN_HALF_FOV, MOON_NDC_Y * TAN_HALF_FOV, -1.0f);
        normalizeInPlace(moonCenter);
        set(moonUp, 0f, 1f, 0f);
        float centerY = moonCenter[1];
        moonUp[0] -= (-moonCenter[0]) * (-centerY);
        moonUp[1] -= (-moonCenter[1]) * (-centerY);
        moonUp[2] -= (-moonCenter[2]) * (-centerY);
        normalizeInPlace(moonUp);
        cross(moonUp, set(axisX, -moonCenter[0], -moonCenter[1], -moonCenter[2]), moonRight);
        float sunMoonX = dot(sun, moonRight);
        float sunMoonY = dot(sun, moonUp);
        float sunLen = (float) Math.hypot(sunMoonX, sunMoonY);
        if (sunLen > 1e-4f) {
            sunMoonX /= sunLen;
            sunMoonY /= sunLen;
        } else {
            sunMoonX = 1f;
            sunMoonY = 0f;
        }
        float sinP = (float) Math.sin(moonPhase);
        float cosP = (float) Math.cos(moonPhase);
        set(moonLight, sunMoonX * sinP, sunMoonY * sinP, cosP);
        normalizeInPlace(moonLight);

        // Precompute ecliptic planet unit directions on CPU.
        set(axisX, 0.15f * aspect * TAN_HALF_FOV, 0.62f * TAN_HALF_FOV, -1.0f);
        normalizeInPlace(axisX);
        float acrossDotSun = dot(axisX, sun);
        set(planetAxisRight, axisX[0] - sun[0] * acrossDotSun, axisX[1] - sun[1] * acrossDotSun,
                axisX[2] - sun[2] * acrossDotSun);
        normalizeInPlace(planetAxisRight);

        long offset = frame.allocate(64, 16);
        if (offset < 0) {
            throw new IllegalStateException("Frame stream buffer exhausted preparing Blue Planet uniforms.");
        }
        long ptr = frame.streamPointer(offset);
        float[] brightness = {5.0f, 1.4f, 2.6f, 1.1f};
        for (int i = 0; i < SkyEphemeris.PLANETS; i++) {
            float ce = (float) Math.cos(planets[i]);
            float se = (float) Math.sin(planets[i]);
            long base = ptr + i * 16L;
            MemoryUtil.memPutFloat(base, sun[0] * ce + planetAxisRight[0] * se);
            MemoryUtil.memPutFloat(base + 4L, sun[1] * ce + planetAxisRight[1] * se);
            MemoryUtil.memPutFloat(base + 8L, sun[2] * ce + planetAxisRight[2] * se);
            MemoryUtil.memPutFloat(base + 12L, brightness[i]);
        }
        return frame.streamAddress(offset);
    }

    private void drawPasses(VulkanFrame frame, int width, int height, float time, long planetsAddr,
                            boolean depth) {
        float aspect = width / (float) Math.max(1, height);
        float invH = 1f / Math.max(1, height);
        float reveal = revealStart < 0f ? 0f : Math.min(1f, (time - revealStart) / REVEAL_SECONDS);
        reveal = reveal * reveal * (3f - 2f * reveal);
        float earthshine = 0.5f * (1f - (float) Math.cos(moonPhase));

        // 1. Deep space + stars + Milky Way + planets + Moon (early-outs behind Earth's opaque inner disk).
        frame.setScissor(0, 0, width, height);
        frame.bindPipeline(depth ? skyDirect : skyOffscreen);
        frame.bindImage(0, moonMap);
        push.clear();
        push.putFloat(sun[0]).putFloat(sun[1]).putFloat(sun[2]).putFloat(time);
        push.putFloat(aspect).putFloat(TAN_HALF_FOV).putFloat(invH).putFloat(reveal);
        push.putFloat(earth[0]).putFloat(earth[1]).putFloat(earth[2]).putFloat(EARTH_RADIUS);
        push.putFloat(moonCenter[0]).putFloat(moonCenter[1]).putFloat(moonCenter[2]).putFloat(moonPhase);
        push.putFloat(moonRight[0]).putFloat(moonRight[1]).putFloat(moonRight[2]).putFloat(earthshine);
        push.putFloat(moonUp[0]).putFloat(moonUp[1]).putFloat(moonUp[2]).putFloat(0f);
        push.putFloat(moonLight[0]).putFloat(moonLight[1]).putFloat(moonLight[2]).putFloat(0f);
        push.putLong(planetsAddr);
        push.flip();
        frame.pushConstants(push);
        frame.draw(3, 1, 0, 0);

        if (reveal <= 0f) {
            return;
        }

        // 2. Earth + physical atmosphere (scissored strictly to Earth + atmosphere shell screen bounds).
        if (projectSphereScissor(earth[0], earth[1], earth[2], ATMO_RADIUS, aspect, width, height, axisBounds,
                scissorBox)) {
            float spin = time * EARTH_SPIN;
            float cs = (float) Math.cos(spin);
            float sn = (float) Math.sin(spin);
            float cloudDelta = time * CLOUD_DRIFT;
            float ccs = (float) Math.cos(cloudDelta);
            float csn = (float) Math.sin(cloudDelta);
            // Combine axial tilt and spin into row-major 3x3 toPlanet matrix:
            // r0 = c * x - s * z, r1 = y, r2 = s * x + c * z.
            frame.setScissor(scissorBox[0], scissorBox[1], scissorBox[2], scissorBox[3]);
            frame.bindPipeline(depth ? earthDirect : earthOffscreen);
            frame.bindImage(0, earthSurface);
            frame.bindImage(1, earthAux);
            frame.bindImage(2, atmoLut);
            push.clear();
            push.putFloat(cs * planetBasisX[0] - sn * planetBasisZ[0]);
            push.putFloat(cs * planetBasisX[1] - sn * planetBasisZ[1]);
            push.putFloat(cs * planetBasisX[2] - sn * planetBasisZ[2]);
            push.putFloat(ccs);
            push.putFloat(planetBasisY[0]).putFloat(planetBasisY[1]).putFloat(planetBasisY[2]).putFloat(csn);
            push.putFloat(sn * planetBasisX[0] + cs * planetBasisZ[0]);
            push.putFloat(sn * planetBasisX[1] + cs * planetBasisZ[1]);
            push.putFloat(sn * planetBasisX[2] + cs * planetBasisZ[2]);
            push.putFloat(reveal);
            push.putFloat(sun[0]).putFloat(sun[1]).putFloat(sun[2]).putFloat(time);
            push.putFloat(earth[0]).putFloat(earth[1]).putFloat(earth[2]).putFloat(EARTH_RADIUS);
            push.putFloat(aspect).putFloat(TAN_HALF_FOV).putFloat(invH).putFloat(0f);
            push.flip();
            frame.pushConstants(push);
            frame.draw(3, 1, 0, 0);
        }

        // 3. Foreground geostationary satellite (scissored strictly to its tiny screen bounding box).
        float wingAngle = writeSatellite(time, aspect);
        float satRadius = SATELLITE_BOUNDS * SATELLITE_SCALE * 1.06f;
        if (projectSphereScissor(satellite[12], satellite[13], satellite[14], satRadius, aspect, width, height,
                axisBounds, scissorBox)) {
            satellite[3] = reveal;
            satellite[7] = (float) Math.cos(wingAngle);
            satellite[11] = (float) Math.sin(wingAngle);
            frame.setScissor(scissorBox[0], scissorBox[1], scissorBox[2], scissorBox[3]);
            frame.bindPipeline(depth ? satDirect : satOffscreen);
            frame.bindImage(0, earthSurface);
            push.clear();
            for (int i = 0; i < 16; i++) {
                push.putFloat(satellite[i]);
            }
            push.putFloat(sun[0]).putFloat(sun[1]).putFloat(sun[2]).putFloat(time);
            push.putFloat(earth[0]).putFloat(earth[1]).putFloat(earth[2]).putFloat(EARTH_RADIUS);
            push.putFloat(aspect).putFloat(TAN_HALF_FOV).putFloat(invH).putFloat(0f);
            push.flip();
            frame.pushConstants(push);
            frame.draw(3, 1, 0, 0);
        }
        frame.setScissor(0, 0, width, height);
    }

    /** Computes tight pixel-space scissor bounds for a view-space sphere; returns false if completely offscreen. */
    private static boolean projectSphereScissor(float cx, float cy, float cz, float r, float aspect,
                                                int width, int height, float[] tmp, int[] out) {
        if (cz - r > 0f) {
            return false;
        }
        float minNdcX;
        float maxNdcX;
        float minNdcY;
        float maxNdcY;
        if (cz + r >= -0.05f) {
            minNdcX = -1f;
            maxNdcX = 1f;
            minNdcY = -1f;
            maxNdcY = 1f;
        } else {
            float tanX = TAN_HALF_FOV * aspect;
            projectAxisBounds(cx, cz, r, tanX, tmp, 0);
            projectAxisBounds(cy, cz, r, TAN_HALF_FOV, tmp, 2);
            minNdcX = tmp[0];
            maxNdcX = tmp[1];
            minNdcY = tmp[2];
            maxNdcY = tmp[3];
        }
        int x0 = Math.max(0, (int) Math.floor((minNdcX * 0.5f + 0.5f) * width) - 2);
        int x1 = Math.min(width, (int) Math.ceil((maxNdcX * 0.5f + 0.5f) * width) + 2);
        // NDC +1 is top (y = 0), NDC -1 is bottom (y = height).
        int y0 = Math.max(0, (int) Math.floor((0.5f - maxNdcY * 0.5f) * height) - 2);
        int y1 = Math.min(height, (int) Math.ceil((0.5f - minNdcY * 0.5f) * height) + 2);
        if (x1 <= x0 || y1 <= y0) {
            return false;
        }
        out[0] = x0;
        out[1] = y0;
        out[2] = x1 - x0;
        out[3] = y1 - y0;
        return true;
    }

    private static void projectAxisBounds(float u, float z, float r, float tanHalf, float[] out, int offset) {
        float len2 = u * u + z * z;
        if (len2 <= r * r) {
            out[offset] = -1f;
            out[offset + 1] = 1f;
            return;
        }
        float len = (float) Math.sqrt(len2);
        float a = (float) Math.sqrt(len2 - r * r);
        float cosT = a / len;
        float sinT = r / len;
        // Two tangent rays rotated by +-theta from (u, z).
        float u0 = u * cosT - z * sinT;
        float z0 = z * cosT + u * sinT;
        float u1 = u * cosT + z * sinT;
        float z1 = z * cosT - u * sinT;
        float t0 = z0 < -1e-4f ? (u0 / -z0) / tanHalf : (u0 >= 0f ? 2f : -2f);
        float t1 = z1 < -1e-4f ? (u1 / -z1) / tanHalf : (u1 >= 0f ? 2f : -2f);
        out[offset] = Math.min(t0, t1);
        out[offset + 1] = Math.max(t0, t1);
    }

    private void updateEphemeris() {
        long now = System.currentTimeMillis();
        if (ephemerisMillis != Long.MIN_VALUE && now - ephemerisMillis < EPHEMERIS_MILLIS) {
            return;
        }
        ephemerisMillis = now;
        double t = SkyEphemeris.centuries(now);
        moonPhase = (float) SkyEphemeris.moonPhaseAngle(t);
        SkyEphemeris.planetElongations(t, planets);
        int east = 0;
        int west = 0;
        for (float elongation : planets) {
            float degrees = (float) Math.toDegrees(elongation);
            east += degrees > 95f ? 1 : 0;
            west += degrees < -95f ? 1 : 0;
        }
        if (west > east) {
            for (int index = 0; index < planets.length; index++) {
                planets[index] = -planets[index];
            }
        }
    }

    private float writeSatellite(float time, float aspect) {
        float halfHeight = TAN_HALF_FOV * SATELLITE_DISTANCE;
        // Framed cleanly in the upper-right sky above Earth's horizon, clear of the centered menu column.
        float x = 0.60f * aspect * halfHeight + 0.025f * (float) Math.sin(time * 0.07);
        float y = 0.34f * halfHeight + 0.03f * (float) Math.sin(time * 0.11);
        float z = -SATELLITE_DISTANCE;
        float[] az = set(this.axisZ, earth[0] - x, earth[1] - y, earth[2] - z);
        normalizeInPlace(az);
        float sway = 0.12f * (float) Math.sin(time * 0.045);
        float[] n = set(this.north, -0.55f + sway, 1f, 0.35f);
        normalizeInPlace(n);
        float[] ax = cross(n, az, this.axisX);
        normalizeInPlace(ax);
        float[] ay = cross(az, ax, this.axisY);
        float[] m = satellite;
        m[0] = ax[0];
        m[1] = ax[1];
        m[2] = ax[2];
        m[3] = 0f;
        m[4] = ay[0];
        m[5] = ay[1];
        m[6] = ay[2];
        m[7] = 0f;
        m[8] = az[0];
        m[9] = az[1];
        m[10] = az[2];
        m[11] = 0f;
        m[12] = x;
        m[13] = y;
        m[14] = z;
        m[15] = SATELLITE_SCALE;
        float sunX = sun[0] * ax[0] + sun[1] * ax[1] + sun[2] * ax[2];
        float sunZ = sun[0] * az[0] + sun[1] * az[1] + sun[2] * az[2];
        return (float) Math.atan2(sunX, sunZ);
    }

    private static float dot(float[] a, float[] b) {
        return a[0] * b[0] + a[1] * b[1] + a[2] * b[2];
    }

    private static float[] set(float[] out, float x, float y, float z) {
        out[0] = x;
        out[1] = y;
        out[2] = z;
        return out;
    }

    private static float[] cross(float[] a, float[] b, float[] out) {
        return set(out, a[1] * b[2] - a[2] * b[1], a[2] * b[0] - a[0] * b[2], a[0] * b[1] - a[1] * b[0]);
    }

    private static void normalizeInPlace(float[] vector) {
        float length = (float) Math.sqrt(vector[0] * vector[0] + vector[1] * vector[1] + vector[2] * vector[2]);
        vector[0] /= length;
        vector[1] /= length;
        vector[2] /= length;
    }

    private static void closeQuietly(AutoCloseable resource) {
        if (resource != null) {
            try {
                resource.close();
            } catch (Exception ignored) {
            }
        }
    }

    @Override
    public void close() {
        satDirect.close();
        satOffscreen.close();
        earthDirect.close();
        earthOffscreen.close();
        skyDirect.close();
        skyOffscreen.close();
        atmoLutBake.close();
        bake.close();
        atmoLut.close();
        moonMap.close();
        earthAux.close();
        earthSurface.close();
        MemoryUtil.memFree(push);
    }
}
