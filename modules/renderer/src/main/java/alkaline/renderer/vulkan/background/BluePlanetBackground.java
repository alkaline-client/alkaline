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
 * "Blue Planet": deep space, a procedurally generated Earth with a scattering atmosphere, the Moon, the bright
 * planets, and a large satellite in the foreground. Needs no game assets. The Earth and Moon are first baked into
 * one 2048x2560 map, a strip per frame so no single draw runs long (the menu's loading screen stays up until it is
 * done); afterwards each frame is one full-screen pass of analytic ray tracing, a few texture reads, an 8-sample
 * atmosphere, and a 4x-supersampled satellite near its silhouette.
 *
 * <p>Composition: the menu sits in the middle, so the planet fills the lower right, the satellite floats above its
 * limb, and the Moon hangs in the empty lower left. The sun is behind the camera, up and to the left: the
 * satellite's wings turn their cells toward it and so toward the viewer, and the Earth shows its day side with
 * the terminator and city lights at its right edge. The Moon shows today's real
 * phase, and Venus, Mars, Jupiter and Saturn sit at today's real elongations from the sun ({@link SkyEphemeris}).
 */
public final class BluePlanetBackground implements MenuBackground {
    public static final String ID = "blue_planet";
    private static final int MAP_WIDTH = 2048;
    private static final int MAP_HEIGHT = 2560;
    /** Rows baked per frame: about 1/40 of the map, a few milliseconds on a mid-range GPU. */
    private static final int BAKE_ROWS = 64;
    /** Seconds the Earth and Moon take to fade in when the background was switched to after the menu opened. */
    private static final float REVEAL_SECONDS = 1.2f;
    /** How often the sky's real-time positions are recomputed; they move by well under a pixel in this time. */
    private static final long EPHEMERIS_MILLIS = 60_000L;
    private static final int PUSH_BYTES = 128;
    private static final float TAN_HALF_FOV = (float) Math.tan(Math.toRadians(25.0));
    private static final float EARTH_RADIUS = 3.4f;
    private static final float EARTH_DISTANCE = 8.2f;
    private static final float SATELLITE_DISTANCE = 4.2f;
    private static final float SATELLITE_SCALE = 0.62f;
    /** Direction toward the sun in view space (normalized below): behind the camera, up and to the left. */
    private static final float SUN_X = -0.80f;
    private static final float SUN_Y = 0.36f;
    private static final float SUN_Z = 0.42f;

    private final VulkanRenderTarget surface;
    private final VulkanPipeline bake;
    private final VulkanPipeline scene;
    private final ByteBuffer push = MemoryUtil.memCalloc(PipelineSpec.MAX_PUSH_CONSTANT_BYTES);
    private final float[] sun = new float[3];
    private final float[] earth = new float[3];
    private final float[] satellite = new float[16];
    private final float[] axisX = new float[3];
    private final float[] axisY = new float[3];
    private final float[] axisZ = new float[3];
    private final float[] north = new float[3];
    private final float[] planets = new float[SkyEphemeris.PLANETS];
    private int bakedRows;
    private float revealStart = -1f;
    private long ephemerisMillis = Long.MIN_VALUE;
    private float moonPhase;
    private long ticks;

    public BluePlanetBackground(VulkanRenderer renderer) {
        Objects.requireNonNull(renderer, "renderer");
        surface = renderer.createRenderTarget(MAP_WIDTH, MAP_HEIGHT, RenderTargetFormat.RGBA8_UNORM, true, true);
        VulkanPipeline createdBake = null;
        try {
            createdBake = renderer.createPipeline(PipelineSpec.builder("fullscreen.vert", "blue_planet_bake.frag")
                    .offscreen(RenderTargetFormat.RGBA8_UNORM).pushConstants(4).build());
            scene = renderer.createPipeline(PipelineSpec.builder("fullscreen.vert", "blue_planet.frag")
                    .offscreen(SCENE_FORMAT).sampledImage(true).pushConstants(PUSH_BYTES).build());
        } catch (RuntimeException | Error failure) {
            if (createdBake != null) {
                createdBake.close();
            }
            surface.close();
            MemoryUtil.memFree(push);
            throw failure;
        }
        bake = createdBake;
    }

    @Override
    public String id() {
        return ID;
    }

    @Override
    public boolean ready() {
        return bakedRows >= MAP_HEIGHT;
    }

    @Override
    public void tick() {
        ticks++;
    }

    @Override
    public void render(VulkanFrame frame, VulkanRenderTarget target, float partialTick) {
        float time = (ticks + partialTick) / 20f;
        if (bakedRows < MAP_HEIGHT) {
            // One strip per frame: the full map in one draw takes seconds on integrated GPUs, past the watchdog.
            frame.beginRendering(surface, false, 0f, 0f, 0f, 0f);
            frame.setScissor(0, bakedRows, MAP_WIDTH, Math.min(BAKE_ROWS, MAP_HEIGHT - bakedRows));
            frame.bindPipeline(bake);
            push.clear();
            push.putFloat(0, 0.1871f);
            push.limit(4);
            frame.pushConstants(push);
            frame.draw(3, 1, 0, 0);
            frame.endRendering();
            bakedRows += BAKE_ROWS;
        } else if (revealStart < 0f) {
            revealStart = time;
        }
        float reveal = revealStart < 0f ? 0f : Math.min(1f, (time - revealStart) / REVEAL_SECONDS);
        reveal = reveal * reveal * (3f - 2f * reveal);
        updateEphemeris();
        float aspect = target.width() / (float) target.height();

        sun[0] = SUN_X;
        sun[1] = SUN_Y;
        sun[2] = SUN_Z;
        normalizeInPlace(sun);
        // The planet's center sits below and right of the frame; a slow drift keeps the scene alive.
        float drift = (float) Math.sin(time * 0.021) * 0.10f;
        earth[0] = 2.1f * aspect + drift;
        earth[1] = -2.9f + drift * 0.4f;
        earth[2] = -EARTH_DISTANCE;
        float wingAngle = writeSatellite(time, aspect);
        satellite[3] = reveal;
        satellite[7] = moonPhase;

        push.clear();
        for (int index = 0; index < 16; index++) {
            push.putFloat(index * 4, satellite[index]);
        }
        push.putFloat(64, sun[0]).putFloat(68, sun[1]).putFloat(72, sun[2]).putFloat(76, time);
        push.putFloat(80, earth[0]).putFloat(84, earth[1]).putFloat(88, earth[2]).putFloat(92, EARTH_RADIUS);
        push.putFloat(96, aspect).putFloat(100, TAN_HALF_FOV).putFloat(104, 1f / target.height())
                .putFloat(108, wingAngle);
        for (int index = 0; index < SkyEphemeris.PLANETS; index++) {
            push.putFloat(112 + index * 4, planets[index]);
        }
        push.limit(PUSH_BYTES);

        frame.beginRendering(target, false, 0f, 0f, 0f, 1f);
        frame.bindPipeline(scene);
        frame.bindImage(surface);
        frame.pushConstants(push);
        frame.draw(3, 1, 0, 0);
        frame.endRendering();
    }

    /**
     * Refreshes the Moon's phase and the planets' elongations from the wall clock. With the sun behind the camera,
     * the visible stretch of the ecliptic is the one far from the sun, where planets near opposition stand; when
     * more of them are west of the sun today, the ecliptic is turned half a turn about the sun so they show
     * (a rotation about the sun changes no angle between bodies).
     */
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

    /**
     * Satellite pose, as a geostationary satellite holds it: the Earth deck (+Z) points at the planet's center,
     * north (+Y, the wing axis) leans up the screen, with a slow sway about the Earth axis. Writes the rotation
     * columns and position/scale, and returns the wing angle about +Y that turns the cells toward the sun.
     */
    private float writeSatellite(float time, float aspect) {
        float halfHeight = TAN_HALF_FOV * SATELLITE_DISTANCE;
        float x = 0.52f * aspect * halfHeight + 0.03f * (float) Math.sin(time * 0.07);
        float y = 0.30f * halfHeight + 0.04f * (float) Math.sin(time * 0.11);
        float z = -SATELLITE_DISTANCE;
        // Scratch vectors, reused: this runs every frame and allocates nothing.
        float[] axisZ = set(this.axisZ, earth[0] - x, earth[1] - y, earth[2] - z);
        normalizeInPlace(axisZ);
        float sway = 0.12f * (float) Math.sin(time * 0.045);
        float[] north = set(this.north, -0.55f + sway, 1f, 0.35f);
        normalizeInPlace(north);
        float[] axisX = cross(north, axisZ, this.axisX);
        normalizeInPlace(axisX);
        float[] axisY = cross(axisZ, axisX, this.axisY);
        float[] m = satellite;
        m[0] = axisX[0];
        m[1] = axisX[1];
        m[2] = axisX[2];
        m[3] = 0f;
        m[4] = axisY[0];
        m[5] = axisY[1];
        m[6] = axisY[2];
        m[7] = 0f;
        m[8] = axisZ[0];
        m[9] = axisZ[1];
        m[10] = axisZ[2];
        m[11] = 0f;
        m[12] = x;
        m[13] = y;
        m[14] = z;
        m[15] = SATELLITE_SCALE;
        float sunX = sun[0] * axisX[0] + sun[1] * axisX[1] + sun[2] * axisX[2];
        float sunZ = sun[0] * axisZ[0] + sun[1] * axisZ[1] + sun[2] * axisZ[2];
        return (float) Math.atan2(sunX, sunZ);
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

    @Override
    public void close() {
        scene.close();
        bake.close();
        surface.close();
        MemoryUtil.memFree(push);
    }
}
