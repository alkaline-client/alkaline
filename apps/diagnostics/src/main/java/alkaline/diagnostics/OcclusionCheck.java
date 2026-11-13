package alkaline.diagnostics;

import alkaline.platform.sdl.SdlWindow;
import alkaline.renderer.asset.AssetSource;
import alkaline.renderer.image.RgbaImage;
import alkaline.renderer.vulkan.resource.PresentMode;
import alkaline.renderer.vulkan.resource.VulkanFrame;
import alkaline.renderer.vulkan.resource.VulkanRenderer;
import alkaline.renderer.vulkan.world.SectionStreamer;
import alkaline.renderer.vulkan.world.WorldRenderer;
import alkaline.renderer.world.BlockPalette;
import alkaline.renderer.world.BlockSource;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import javax.imageio.ImageIO;
import org.lwjgl.sdl.SDLEvents;
import org.lwjgl.sdl.SDL_Event;
import org.lwjgl.system.MemoryStack;

/**
 * GPU occlusion culling (decision 0027) on this machine's GPU, with no Minecraft jar: a synthetic stone world, drawn
 * with culling off and on, alternately. Every capture must be byte-identical to the first one with culling off,
 * and each mode's frame times are printed.
 *
 * <p>The scene is the case the CPU visibility walk cannot reject: a long wall in front of the camera with a few
 * windows, so every section behind it stays connected to the camera, and behind it a field of dense geometry (a 3D
 * checkerboard of stone, the most faces a section can hold). Frame times are wall-clock with immediate presentation
 * and so include the CPU; they are not GPU timestamps.
 */
final class OcclusionCheck {
    private static final int FLOOR = 63;
    private static final int WALL_Z = -6;
    private static final int RADIUS = 8;
    private static final int WARMUP_FRAMES = 120;
    private static final int MEASURED_FRAMES = 600;
    private static final int ROUNDS = 2;

    private OcclusionCheck() {
    }

    static int run() {
        try (AssetSource assets = new StoneAssets();
             SdlWindow window = SdlWindow.openVisible("Alkaline occlusion check", 1280, 720);
             VulkanRenderer renderer = new VulkanRenderer(window, PresentMode.IMMEDIATE, false)) {
            BlockPalette palette = BlockPalette.load(assets);
            Field world = new Field();
            try (WorldRenderer terrain = new WorldRenderer(renderer, assets, palette.textures(), null);
                 SectionStreamer streamer = new SectionStreamer(world, palette, terrain)) {
                if (!terrain.occlusionCullingSupported()) {
                    System.err.println("This device cannot cull by occlusion (multi-draw-indirect and fragment stores).");
                    return 1;
                }
                int status = 0;
                try (Loop loop = new Loop(renderer, terrain, streamer)) {
                    // Behind the wall, where most sections the walk reaches are hidden; then above the field,
                    // where almost nothing is, so culling is pure overhead.
                    System.out.println("View 1: on the floor, facing the wall.");
                    loop.view(8.5, FLOOR + 2.62, 8.5, 0f, -0.05f, -1f);
                    status |= measure(loop, terrain, "wall");
                    System.out.println("View 2: above the field, looking down across it.");
                    loop.view(0.5, FLOOR + 48, 0.5, 0f, -0.8f, -1f);
                    status |= measure(loop, terrain, "open");
                }
                System.out.println(status == 0 ? "Every capture is identical." : "FAILED: captures differ.");
                return status;
            }
        } catch (IOException failure) {
            System.err.println("Occlusion check failed: " + failure.getMessage());
            return 1;
        }
    }

    private static int measure(Loop loop, WorldRenderer terrain, String name) throws IOException {
        terrain.setOcclusionCulling(false);
        if (!loop.settle()) {
            return 1;
        }
        System.out.println(terrain.stats());
        RgbaImage reference = null;
        boolean identical = true;
        for (int round = 0; round < ROUNDS; round++) {
            for (boolean culling : new boolean[]{false, true}) {
                terrain.setOcclusionCulling(culling);
                if (culling) {
                    // The first frame after enabling: no stamps from a previous frame, so phase 1 draws only the
                    // forced sections and phase 2 must draw every other visible one.
                    RgbaImage first = loop.capture();
                    if (first == null) {
                        return 1;
                    }
                    int differing = differingPixels(reference, first);
                    identical &= differing == 0;
                    System.out.printf("round %d, first frame with culling: %d pixels differ%n", round + 1, differing);
                }
                long[] times = loop.frames(WARMUP_FRAMES + MEASURED_FRAMES);
                if (times == null) {
                    return 1;
                }
                RgbaImage image = loop.capture();
                if (image == null) {
                    return 1;
                }
                if (reference == null) {
                    reference = image;
                    java.nio.file.Path png = java.nio.file.Path.of(System.getProperty("java.io.tmpdir"),
                            "alkaline-occlusion-" + name + ".png");
                    writePng(image, png);
                    System.out.println("Reference capture: " + png);
                }
                int differing = differingPixels(reference, image);
                identical &= differing == 0;
                long[] measured = Arrays.copyOfRange(times, WARMUP_FRAMES, times.length);
                Arrays.sort(measured);
                double mean = Arrays.stream(measured).average().orElse(0) / 1e3;
                System.out.printf("round %d, culling %-3s: mean %.0f µs, p50 %.0f, p95 %.0f, p99 %.0f;"
                                + " %d pixels differ from the reference%n", round + 1, culling ? "on" : "off",
                        mean, measured[measured.length / 2] / 1e3, measured[measured.length * 95 / 100] / 1e3,
                        measured[measured.length * 99 / 100] / 1e3, differing);
            }
        }
        terrain.setOcclusionCulling(false);
        return identical ? 0 : 1;
    }

    private static int differingPixels(RgbaImage a, RgbaImage b) {
        if (a.width() != b.width() || a.height() != b.height()) {
            return Integer.MAX_VALUE;
        }
        byte[] left = a.copyPixels();
        byte[] right = b.copyPixels();
        int differing = 0;
        for (int index = 0; index < left.length; index += 4) {
            if (left[index] != right[index] || left[index + 1] != right[index + 1] || left[index + 2] != right[index + 2]
                    || left[index + 3] != right[index + 3]) {
                differing++;
            }
        }
        return differing;
    }

    /** The frame loop at a fixed camera. */
    private static final class Loop implements AutoCloseable {
        private final VulkanRenderer renderer;
        private final WorldRenderer terrain;
        private final SectionStreamer streamer;
        private final SDL_Event event = SDL_Event.calloc();
        private final float[] forward = new float[3];
        private double eyeX;
        private double eyeY;
        private double eyeZ;
        private boolean closed;
        private RgbaImage captured;

        Loop(VulkanRenderer renderer, WorldRenderer terrain, SectionStreamer streamer) {
            this.renderer = renderer;
            this.terrain = terrain;
            this.streamer = streamer;
        }

        void view(double x, double y, double z, float forwardX, float forwardY, float forwardZ) {
            eyeX = x;
            eyeY = y;
            eyeZ = z;
            float length = (float) Math.sqrt(forwardX * forwardX + forwardY * forwardY + forwardZ * forwardZ);
            forward[0] = forwardX / length;
            forward[1] = forwardY / length;
            forward[2] = forwardZ / length;
        }

        @Override
        public void close() {
            event.free();
        }

        /** Streams and uploads every section; false when the window closed first. */
        boolean settle() {
            long started = System.nanoTime();
            while (streamer.pending() > 0 || terrain.pendingUploads() > 0 || System.nanoTime() - started < 1_000_000_000L) {
                if (!frame(false)) {
                    return false;
                }
                if (System.nanoTime() - started > 120_000_000_000L) {
                    System.err.println("Sections did not settle within two minutes.");
                    return false;
                }
            }
            return true;
        }

        long[] frames(int count) {
            long[] times = new long[count];
            long last = System.nanoTime();
            for (int index = 0; index < count; index++) {
                if (!frame(false)) {
                    return null;
                }
                long now = System.nanoTime();
                times[index] = now - last;
                last = now;
            }
            return times;
        }

        RgbaImage capture() {
            captured = null;
            for (int attempt = 0; attempt < 8 && captured == null; attempt++) {
                if (!frame(true)) {
                    return null;
                }
            }
            if (captured == null) {
                System.err.println("The surface could not be captured.");
            }
            return captured;
        }

        private boolean frame(boolean capture) {
            while (SDLEvents.SDL_PollEvent(event)) {
                if (event.type() == SDLEvents.SDL_EVENT_QUIT || event.type() == SDLEvents.SDL_EVENT_WINDOW_CLOSE_REQUESTED) {
                    closed = true;
                }
            }
            if (closed) {
                return false;
            }
            streamer.update(0, 0, RADIUS, true);
            terrain.prepareUploads();
            VulkanFrame frame = renderer.acquireFrame();
            if (frame == null) {
                return true;
            }
            terrain.prepare(frame, frame.width(), frame.height(), eyeX, eyeY, eyeZ, forward,
                    (float) Math.toRadians(70), 160f);
            frame.beginMainPass(0.47f, 0.65f, 1.0f, 1f);
            terrain.render(frame, false);
            if (capture) {
                renderer.captureNextFrame(image -> captured = image);
            }
            renderer.endFrame();
            return true;
        }
    }

    /**
     * Solid stone up to the floor; a wall across the view at {@link #WALL_Z} with a 1x2 window every 24 blocks; north
     * of it, from y 64 to 79, a checkerboard of stone blocks over x -64..64 and z -96..-10.
     */
    private static final class Field implements BlockSource {
        private static final char STONE = 1 << 4;

        private static char state(int x, int y, int z) {
            if (y <= FLOOR) {
                return y < FLOOR - 3 ? 0 : STONE;
            }
            if (z == WALL_Z || z == WALL_Z - 1) {
                boolean window = Math.floorMod(x, 24) == 8 && (y == FLOOR + 2 || y == FLOOR + 3);
                return y <= FLOOR + 40 && !window ? STONE : 0;
            }
            if (z <= -10 && z >= -96 && x >= -64 && x <= 64 && y <= FLOOR + 16) {
                return ((x + y + z) & 1) == 0 ? STONE : 0;
            }
            return 0;
        }

        @Override
        public int minSectionY() {
            return 3;
        }

        @Override
        public int maxSectionY() {
            return 6;
        }

        @Override
        public void fill(int sectionX, int sectionY, int sectionZ, char[] ids, byte[] light) {
            int originX = sectionX * 16;
            int originY = sectionY * 16;
            int originZ = sectionZ * 16;
            for (int z = -HALO; z < 16 + HALO; z++) {
                for (int y = -HALO; y < 16 + HALO; y++) {
                    for (int x = -HALO; x < 16 + HALO; x++) {
                        char state = state(originX + x, originY + y, originZ + z);
                        int index = BlockSource.index(x, y, z);
                        ids[index] = state;
                        light[index] = (byte) (state == 0 ? 15 << 4 : 0);
                    }
                }
            }
        }
    }

    /** Stone only, in vanilla's model formats, with a noisy texture so a misplaced texel shows. */
    private static final class StoneAssets implements AssetSource {
        private final Map<String, byte[]> files = new HashMap<>();

        StoneAssets() {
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
            try {
                ImageIO.write(image, "png", out);
            } catch (IOException failure) {
                throw new UncheckedIOException(failure);
            }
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
            return "occlusion check stone";
        }
    }

    private static void writePng(RgbaImage image, java.nio.file.Path destination) throws IOException {
        BufferedImage buffered = new BufferedImage(image.width(), image.height(), BufferedImage.TYPE_INT_ARGB);
        byte[] pixels = image.copyPixels();
        for (int index = 0; index < image.width() * image.height(); index++) {
            int offset = index * 4;
            buffered.setRGB(index % image.width(), index / image.width(), (pixels[offset + 3] & 0xFF) << 24
                    | (pixels[offset] & 0xFF) << 16 | (pixels[offset + 1] & 0xFF) << 8 | (pixels[offset + 2] & 0xFF));
        }
        ImageIO.write(buffered, "png", destination.toFile());
    }
}
