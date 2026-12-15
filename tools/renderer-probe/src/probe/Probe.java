package probe;

import alkaline.platform.sdl.SdlWindow;
import alkaline.renderer.asset.AssetSource;
import alkaline.renderer.image.ImageSampling;
import alkaline.renderer.image.RgbaImage;
import alkaline.renderer.math.Mat4;
import alkaline.renderer.model.CuboidModel;
import alkaline.renderer.model.EntityModels;
import alkaline.renderer.model.ModelPose;
import alkaline.renderer.vulkan.model.ModelRenderer;
import alkaline.renderer.vulkan.resource.PresentMode;
import alkaline.renderer.vulkan.resource.TextureOptions;
import alkaline.renderer.vulkan.resource.VulkanFrame;
import alkaline.renderer.vulkan.resource.VulkanRenderer;
import alkaline.renderer.vulkan.resource.VulkanTexture;
import alkaline.renderer.vulkan.world.SectionStreamer;
import alkaline.renderer.vulkan.world.WorldRenderer;
import alkaline.renderer.world.BlockPalette;
import alkaline.renderer.world.BlockSource;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.lang.management.ManagementFactory;
import java.lang.management.ThreadMXBean;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import javax.imageio.ImageIO;
import org.lwjgl.sdl.SDLEvents;
import org.lwjgl.sdl.SDL_Event;

/**
 * Measurements of the Alkaline renderer on a synthetic 16-section-high stone world, with no Minecraft jar. Not part
 * of the Gradle build: {@code tools/renderer-probe/run.sh <mode> [radius]} compiles it against the project's built
 * classes. Reports per frame: render-thread CPU time (thread CPU clock, so fence waits do not count) and its split
 * by phase, the time inside WorldRenderer.prepare, GPU time (timestamps) and wall time.
 *
 * <p>Modes: {@code walk} (still against turning camera), {@code gamma} (extra gamma-space pass restarts),
 * {@code track} and {@code trackbuf} (live textures or buffers nobody draws), {@code models} (players sharing a skin
 * against a skin each), {@code copies} (extra stream-to-device copies), {@code fill} (an all-terrain view, for
 * shader variants).
 */
public final class Probe {
    static final ThreadMXBean THREADS = ManagementFactory.getThreadMXBean();
    static final int WARMUP = 150;
    static final int MEASURED = 600;

    public static void main(String[] args) throws Exception {
        String mode = args.length > 0 ? args[0] : "walk";
        int radius = args.length > 1 ? Integer.parseInt(args[1]) : 12;
        int width = Integer.getInteger("probe.width", 1280);
        int height = Integer.getInteger("probe.height", 720);
        try (AssetSource assets = new StoneAssets();
             SdlWindow window = SdlWindow.openVisible("Alkaline renderer probe", width, height);
             VulkanRenderer renderer = new VulkanRenderer(window, PresentMode.IMMEDIATE, false)) {
            BlockPalette palette = BlockPalette.load(assets);
            Hills world = new Hills();
            try (WorldRenderer terrain = new WorldRenderer(renderer, assets, palette.textures(), null);
                 SectionStreamer streamer = new SectionStreamer(world, palette, terrain);
                 ModelRenderer models = new ModelRenderer(renderer)) {
                Loop loop = new Loop(renderer, terrain, streamer, models, radius);
                System.out.printf("mode %s, radius %d, %dx%d, present %s, srgb %b, indirect %b%n", mode, radius,
                        width, height, renderer.activePresentMode(), renderer.presentsSrgb(),
                        renderer.supportsMultiDrawIndirect());
                loop.eye(8.5, Hills.height(8, 8) + 2.62, 8.5);
                loop.look(0f, -0.15f);
                if (!loop.settle()) {
                    return;
                }
                System.out.println(terrain.stats());
                switch (mode) {
                    case "walk" -> walk(loop, terrain);
                    case "gamma" -> gamma(loop);
                    case "track" -> track(loop, renderer);
                    case "models" -> models(loop, renderer, models);
                    case "fill" -> fill(loop, terrain);
                    case "copies" -> copies(loop, renderer);
                    case "trackbuf" -> trackBuffers(loop, renderer);
                    default -> System.err.println("unknown mode " + mode);
                }
            }
        }
    }

    /** Still camera against a camera that turns a full circle over the measured frames. */
    static void walk(Loop loop, WorldRenderer terrain) {
        for (int round = 0; round < 2; round++) {
            loop.turnPerFrame = 0f;
            loop.look(0.6f, -0.15f);
            loop.run("still   ");
            System.out.println("    " + brief(terrain.stats()));
            loop.turnPerFrame = (float) (2 * Math.PI / MEASURED);
            loop.run("turning ");
            System.out.println("    " + brief(terrain.stats()));
        }
        // Looking down from high up: the frustum holds few sections, the walk is short.
        loop.turnPerFrame = (float) (2 * Math.PI / MEASURED);
        loop.eye(8.5, 200, 8.5);
        loop.look(0f, -1.2f);
        loop.run("turning, from y=200 looking down");
        System.out.println("    " + brief(terrain.stats()));
    }

    static String brief(WorldRenderer.Stats stats) {
        return String.format("loaded %d, walked %d, drawn %d, draws %d, quads %d", stats.loadedSections(),
                stats.visibleSections(), stats.drawnSections(), stats.draws(), stats.quads());
    }

    /** Extra gamma-space segments (each ends and restarts the render pass twice) after the terrain. */
    static void gamma(Loop loop) {
        loop.look(0.6f, -0.15f);
        for (int round = 0; round < 2; round++) {
            for (int segments : new int[]{0, 3, 6}) {
                loop.gammaSegments = segments;
                loop.run("gamma segments " + segments);
            }
        }
        System.out.println("gamma switch really happened: " + loop.gammaSwitched);
    }

    /** Live textures nobody draws: what the per-frame walk over every tracked resource costs. */
    static void track(Loop loop, VulkanRenderer renderer) {
        loop.look(0.6f, -0.15f);
        List<VulkanTexture> extra = new ArrayList<>();
        byte[] pixels = new byte[4 * 4 * 4];
        Arrays.fill(pixels, (byte) 0x80);
        for (int count : new int[]{0, 1000, 3000}) {
            int add = count - extra.size();
            renderer.batchUploads(() -> {
                for (int index = 0; index < add; index++) {
                    extra.add(renderer.createTexture(new RgbaImage(4, 4, pixels),
                            new TextureOptions(ImageSampling.NEAREST, false, false, 1)));
                }
            });
            loop.run("idle textures " + count);
            loop.run("idle textures " + count);
        }
        extra.forEach(VulkanTexture::close);
    }

    /** Live static buffers nobody draws (a buffer and its memory only: no view, sampler or descriptor). */
    static void trackBuffers(Loop loop, VulkanRenderer renderer) {
        loop.look(0.6f, -0.15f);
        List<alkaline.renderer.vulkan.resource.VulkanStaticBuffer> extra = new ArrayList<>();
        for (int count : new int[]{0, 3000}) {
            int add = count - extra.size();
            renderer.batchUploads(() -> {
                for (int index = 0; index < add; index++) {
                    java.nio.ByteBuffer data = java.nio.ByteBuffer.allocateDirect(256).order(java.nio.ByteOrder.nativeOrder());
                    extra.add(renderer.createStaticBuffer(data));
                }
            });
            loop.run("idle static buffers " + count);
            loop.run("idle static buffers " + count);
        }
        extra.forEach(alkaline.renderer.vulkan.resource.VulkanStaticBuffer::close);
    }

    /** Players in view: one skin shared by all against a skin each. */
    static void models(Loop loop, VulkanRenderer renderer, ModelRenderer models) {
        loop.look(0.6f, -0.15f);
        CuboidModel player = EntityModels.model(EntityModels.Kind.PLAYER);
        loop.playerModel = models.upload(player);
        loop.pose = new ModelPose(player);
        int max = 200;
        VulkanTexture[] skins = new VulkanTexture[max + 2];
        renderer.batchUploads(() -> {
            for (int index = 0; index < skins.length; index++) {
                byte[] pixels = new byte[64 * 64 * 4];
                for (int at = 0; at < pixels.length; at += 4) {
                    pixels[at] = (byte) (index * 37);
                    pixels[at + 1] = (byte) (at >> 4);
                    pixels[at + 2] = (byte) (index * 91);
                    pixels[at + 3] = (byte) 0xFF;
                }
                skins[index] = renderer.createTexture(new RgbaImage(64, 64, pixels),
                        new TextureOptions(ImageSampling.NEAREST, false, false, 1));
            }
        });
        loop.skins = skins;
        for (int round = 0; round < 2; round++) {
            for (int players : new int[]{0, 50, 200}) {
                loop.players = players;
                loop.uniqueSkins = false;
                loop.run(players + " players, one skin   ");
                if (players > 0) {
                    loop.uniqueSkins = true;
                    loop.run(players + " players, skin each ");
                }
            }
        }
        loop.players = 0;
    }

    /** Extra 1 KiB stream-to-device-buffer copies before the pass (what the per-frame table copy is). */
    static void copies(Loop loop, VulkanRenderer renderer) {
        loop.look(0.6f, -0.15f);
        loop.copyTarget = renderer.createAddressableDeviceBuffer(64 * 1024);
        for (int round = 0; round < 2; round++) {
            for (int copies : new int[]{0, 8, 32}) {
                loop.extraCopies = copies;
                loop.run("extra buffer copies " + copies);
            }
        }
        loop.extraCopies = 0;
        loop.run("settle");
        loop.copyTarget.close();
    }

    /** A view that is all terrain, for the fragment shader's cost (compare runs with different shader resources). */
    static void fill(Loop loop, WorldRenderer terrain) {
        loop.eye(8.5, Hills.height(8, 8) + 30, 8.5);
        loop.look(0.6f, -0.9f);
        for (int round = 0; round < 3; round++) {
            loop.run("all-terrain view");
        }
        System.out.println("    " + brief(terrain.stats()));
    }

    static final class Loop {
        final VulkanRenderer renderer;
        final WorldRenderer terrain;
        final SectionStreamer streamer;
        final ModelRenderer models;
        final int radius;
        final SDL_Event event = SDL_Event.calloc();
        final float[] forward = new float[3];
        final float[] root = new float[16];
        double eyeX;
        double eyeY;
        double eyeZ;
        float yaw;
        float pitch;
        float turnPerFrame;
        int gammaSegments;
        boolean gammaSwitched;
        int players;
        boolean uniqueSkins;
        ModelRenderer.GpuModel playerModel;
        ModelPose pose;
        VulkanTexture[] skins;
        boolean closed;
        long prepareNanos;
        long gpuNanos;
        long gpuSamples;
        final long[] phase = new long[5];
        int extraCopies;
        alkaline.renderer.vulkan.resource.VulkanStaticBuffer copyTarget;

        Loop(VulkanRenderer renderer, WorldRenderer terrain, SectionStreamer streamer, ModelRenderer models, int radius) {
            this.renderer = renderer;
            this.terrain = terrain;
            this.streamer = streamer;
            this.models = models;
            this.radius = radius;
        }

        void eye(double x, double y, double z) {
            eyeX = x;
            eyeY = y;
            eyeZ = z;
        }

        void look(float yawRadians, float pitchRadians) {
            yaw = yawRadians;
            pitch = pitchRadians;
        }

        boolean settle() {
            long started = System.nanoTime();
            while (streamer.pending() > 0 || terrain.pendingUploads() > 0 || System.nanoTime() - started < 1_000_000_000L) {
                if (!frame()) {
                    return false;
                }
                if (System.nanoTime() - started > 300_000_000_000L) {
                    System.err.println("did not settle");
                    return false;
                }
            }
            System.out.printf("settled in %.1f s%n", (System.nanoTime() - started) / 1e9);
            return true;
        }

        void run(String label) {
            for (int index = 0; index < WARMUP; index++) {
                if (!frame()) {
                    return;
                }
            }
            long[] wall = new long[MEASURED];
            prepareNanos = 0;
            gpuNanos = 0;
            gpuSamples = 0;
            Arrays.fill(phase, 0);
            long cpuStart = THREADS.getCurrentThreadCpuTime();
            long last = System.nanoTime();
            for (int index = 0; index < MEASURED; index++) {
                if (!frame()) {
                    return;
                }
                long now = System.nanoTime();
                wall[index] = now - last;
                last = now;
            }
            long cpu = THREADS.getCurrentThreadCpuTime() - cpuStart;
            Arrays.sort(wall);
            double mean = Arrays.stream(wall).average().orElse(0) / 1e3;
            System.out.printf("%-34s cpu %6.1f us  prepare %6.1f us  gpu %7.1f us  wall mean %7.1f p50 %7.1f p99 %7.1f us%n",
                    label, cpu / 1e3 / MEASURED, prepareNanos / 1e3 / MEASURED,
                    gpuSamples == 0 ? -1 : gpuNanos / 1e3 / gpuSamples, mean, wall[MEASURED / 2] / 1e3,
                    wall[MEASURED * 99 / 100] / 1e3);
            System.out.printf("    cpu by phase (us): update %.1f, acquire %.1f, prepare %.1f, record %.1f, end %.1f%n",
                    phase[0] / 1e3 / MEASURED, phase[1] / 1e3 / MEASURED, phase[2] / 1e3 / MEASURED,
                    phase[3] / 1e3 / MEASURED, phase[4] / 1e3 / MEASURED);
        }

        boolean frame() {
            while (SDLEvents.SDL_PollEvent(event)) {
                if (event.type() == SDLEvents.SDL_EVENT_QUIT || event.type() == SDLEvents.SDL_EVENT_WINDOW_CLOSE_REQUESTED) {
                    closed = true;
                }
            }
            if (closed) {
                return false;
            }
            long c0 = THREADS.getCurrentThreadCpuTime();
            yaw += turnPerFrame;
            forward[0] = (float) (-Math.sin(yaw) * Math.cos(pitch));
            forward[1] = (float) Math.sin(pitch);
            forward[2] = (float) (Math.cos(yaw) * Math.cos(pitch));
            streamer.update(0, 0, radius, true);
            terrain.prepareUploads();
            long c1 = THREADS.getCurrentThreadCpuTime();
            VulkanFrame frame = renderer.acquireFrame();
            if (frame == null) {
                return true;
            }
            long c2 = THREADS.getCurrentThreadCpuTime();
            long gpu = renderer.gpuFrameNanos();
            if (gpu >= 0) {
                gpuNanos += gpu;
                gpuSamples++;
            }
            long start = System.nanoTime();
            terrain.prepare(frame, frame.width(), frame.height(), eyeX, eyeY, eyeZ, forward,
                    (float) Math.toRadians(70), radius * 16f + 96f);
            prepareNanos += System.nanoTime() - start;
            for (int copy = 0; copy < extraCopies; copy++) {
                long offset = frame.allocate(1024, 16);
                frame.copyFromStream(offset, copyTarget, copy * 1024L, 1024);
            }
            long c3 = THREADS.getCurrentThreadCpuTime();
            frame.beginMainPass(0.47f, 0.65f, 1.0f, 1f);
            terrain.render(frame, false);
            for (int segment = 0; segment < gammaSegments; segment++) {
                if (frame.beginGammaSpace()) {
                    gammaSwitched |= renderer.presentsSrgb();
                    frame.endGammaSpace();
                }
            }
            if (players > 0) {
                drawPlayers(frame);
            }
            long c4 = THREADS.getCurrentThreadCpuTime();
            renderer.endFrame();
            long c5 = THREADS.getCurrentThreadCpuTime();
            phase[0] += c1 - c0;
            phase[1] += c2 - c1;
            phase[2] += c3 - c2;
            phase[3] += c4 - c3;
            phase[4] += c5 - c4;
            return true;
        }

        /** A grid of players ahead of the camera: body, and two armor-like layers on shared textures. */
        void drawPlayers(VulkanFrame frame) {
            models.begin(frame, terrain.viewProjection());
            int side = (int) Math.ceil(Math.sqrt(players));
            for (int index = 0; index < players; index++) {
                float along = 6f + (index / side) * 1.5f;
                float across = (index % side - side / 2f) * 1.2f;
                float x = forward[0] * along + forward[2] * across;
                float z = forward[2] * along - forward[0] * across;
                Mat4.identity(root);
                Mat4.translate(root, x, -1.2f, z, root);
                Mat4.scale(root, 0.0625f, -0.0625f, 0.0625f, root);
                pose.reset();
                pose.rotation(EntityModels.RIGHT_ARM, 0.3f + index * 0.01f, 0f, 0f);
                pose.rotation(EntityModels.LEFT_LEG, -0.3f - index * 0.01f, 0f, 0f);
                VulkanTexture skin = skins[uniqueSkins ? index : 0];
                models.submit(playerModel, skin, pose, root, 0xFFFFFFFF, 0, 0xFFFFFF);
                models.submit(playerModel, skins[skins.length - 2], pose, root, 0x40FFFFFF, 0, 0xFFFFFF);
                models.submit(playerModel, skins[skins.length - 1], pose, root, 0x40FFFFFF, 0, 0xFFFFFF);
            }
            models.flush();
        }
    }

    /** Rolling stone hills between y 56 and 90 in a world sixteen sections high, like a real one. */
    static final class Hills implements BlockSource {
        static final char STONE = 1 << 4;

        static int tri(int value, int period) {
            return Math.abs(Math.floorMod(value, 2 * period) - period);
        }

        static int height(int x, int z) {
            return 56 + tri(x, 24) / 2 + tri(z, 32) / 2 + tri(x + z, 10) / 2;
        }

        @Override
        public int minSectionY() {
            return 0;
        }

        @Override
        public int maxSectionY() {
            return 15;
        }

        @Override
        public void fill(int sectionX, int sectionY, int sectionZ, char[] ids, byte[] light) {
            int originX = sectionX * 16;
            int originY = sectionY * 16;
            int originZ = sectionZ * 16;
            if (originY - HALO > 96) {
                Arrays.fill(ids, (char) 0);
                Arrays.fill(light, (byte) (15 << 4));
                return;
            }
            for (int z = -HALO; z < 16 + HALO; z++) {
                for (int x = -HALO; x < 16 + HALO; x++) {
                    int top = height(originX + x, originZ + z);
                    for (int y = -HALO; y < 16 + HALO; y++) {
                        boolean solid = originY + y <= top;
                        int index = BlockSource.index(x, y, z);
                        ids[index] = solid ? STONE : 0;
                        light[index] = (byte) (solid ? 0 : 15 << 4);
                    }
                }
            }
        }
    }

    static final class StoneAssets implements AssetSource {
        private final Map<String, byte[]> files = new HashMap<>();

        StoneAssets() throws Exception {
            put("assets/minecraft/models/block/cube.json", """
                    {"elements": [{"from": [0, 0, 0], "to": [16, 16, 16], "faces": {
                      "down":  {"texture": "#down", "cullface": "down"},
                      "up":    {"texture": "#up", "cullface": "up"},
                      "north": {"texture": "#north", "cullface": "north"},
                      "south": {"texture": "#south", "cullface": "south"},
                      "west":  {"texture": "#west", "cullface": "west"},
                      "east":  {"texture": "#east", "cullface": "east"}}}]}""");
            put("assets/minecraft/models/block/cube_all.json", """
                    {"parent": "block/cube", "textures": {"down": "#all", "up": "#all", "north": "#all",
                      "south": "#all", "west": "#all", "east": "#all"}}""");
            put("assets/minecraft/models/block/stone.json",
                    "{\"parent\": \"block/cube_all\", \"textures\": {\"all\": \"blocks/stone\"}}");
            put("assets/minecraft/blockstates/stone.json", "{\"variants\": {\"normal\": {\"model\": \"stone\"}}}");
            BufferedImage image = new BufferedImage(16, 16, BufferedImage.TYPE_INT_ARGB);
            for (int y = 0; y < 16; y++) {
                for (int x = 0; x < 16; x++) {
                    int hash = (x * 73856093) ^ (y * 19349663);
                    int gray = 96 + ((hash >>> 7) & 63);
                    image.setRGB(x, y, 0xFF000000 | gray << 16 | gray << 8 | gray);
                }
            }
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            ImageIO.write(image, "png", out);
            files.put("assets/minecraft/textures/blocks/stone.png", out.toByteArray());
        }

        private void put(String path, String text) {
            files.put(path, text.getBytes(StandardCharsets.UTF_8));
        }

        @Override
        public InputStream open(String path) {
            byte[] bytes = files.get(path);
            return bytes == null ? null : new ByteArrayInputStream(bytes);
        }

        @Override
        public String describe() {
            return "probe stone";
        }
    }
}
