package alkaline.clientapp;

import alkaline.renderer.asset.AssetSource;
import alkaline.renderer.font.VanillaFont;
import alkaline.renderer.image.ImageDecoder;
import alkaline.renderer.image.ImageSampling;
import alkaline.renderer.image.RgbaImage;
import alkaline.renderer.vulkan.model.QuadRenderer;
import alkaline.renderer.vulkan.resource.TextureOptions;
import alkaline.renderer.vulkan.resource.VulkanFrame;
import alkaline.renderer.vulkan.resource.VulkanRenderer;
import alkaline.renderer.vulkan.resource.VulkanTexture;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayDeque;

/**
 * Render.renderLivingLabel: a name tag as a camera-facing sheet of text on a translucent black plate, in the vanilla
 * font. Standing tags are drawn twice, first faint through everything and then in full where nothing covers them;
 * sneaking tags only faint and only where visible. The font and its textures come from the active assets.
 *
 * <p>Usage inside the world pass: {@link #begin}, any number of {@link #label}, then {@link #end}. Textures load in
 * {@link #beforeFrame}, outside frames; a tag whose font is not loaded yet is skipped.
 */
final class NameTagRenderer implements AutoCloseable {
    /** Render.renderLivingLabel's scale: 0.016666668 * 1.6. */
    static final float SCALE = 0.02666667F;
    private static final int PLATE = 0x40000000;
    private static final int FAINT = 0x20FFFFFF;
    private static final int UNICODE_PAGES_PER_FRAME = 2;

    private final VulkanRenderer renderer;
    private final AssetSource assets;
    private final QuadRenderer quads;
    /** Unicode pages by high byte, null until loaded: arrays, so a glyph's page lookup does not box its number. */
    private final VulkanTexture[] pageTextures = new VulkanTexture[256];
    private final RgbaImage[] pageImages = new RgbaImage[256];
    private final ArrayDeque<Integer> pending = new ArrayDeque<>();
    private final boolean[] failed = new boolean[256];
    private VulkanTexture ascii;
    private VulkanTexture white;
    private VanillaFont font;
    private boolean loaded;

    // The label being drawn: its origin and the right and down vectors of one pixel, camera-relative.
    private float originX;
    private float originY;
    private float originZ;
    private float rightX;
    private float rightY;
    private float rightZ;
    private float downX;
    private float downY;
    private float downZ;

    /** The glyph page and color being drawn (one texture per draw), and the underline and strike bars to follow. */
    private int page;
    private int pageGlyphs;
    private float[] bars = new float[64];
    private int[] barColors = new int[16];
    private int barCount;

    private final VanillaFont.Sink sink = new VanillaFont.Sink() {
        @Override
        public void glyph(int glyphPage, float x0, float y0, float x1, float y1, float x2, float y2, float x3,
                          float y3, float u0, float v0, float u1, float v1, int argb) {
            if (glyphPage != page) {
                seen[glyphPage + 1] = true;
                return;
            }
            pageGlyphs++;
            quads.quad(wx(x0, y0), wy(x0, y0), wz(x0, y0), u0, v0, wx(x1, y1), wy(x1, y1), wz(x1, y1), u1, v0,
                    wx(x2, y2), wy(x2, y2), wz(x2, y2), u1, v1, wx(x3, y3), wy(x3, y3), wz(x3, y3), u0, v1, argb);
        }

        @Override
        public void rect(float left, float top, float right, float bottom, int argb) {
            if (page != VanillaFont.ASCII_PAGE) {
                return;
            }
            if (barCount * 4 + 4 > bars.length) {
                bars = java.util.Arrays.copyOf(bars, bars.length * 2);
                barColors = java.util.Arrays.copyOf(barColors, barColors.length * 2);
            }
            bars[barCount * 4] = left;
            bars[barCount * 4 + 1] = top;
            bars[barCount * 4 + 2] = right;
            bars[barCount * 4 + 3] = bottom;
            barColors[barCount++] = argb;
        }
    };
    /** Glyph pages the text uses, by page number plus one (the ASCII atlas is entry 0). */
    private final boolean[] seen = new boolean[257];

    private static final class QueuedLabel {
        String text;
        Tag tag;
        float x;
        float y;
        float z;
        float left;
        float right;
        float textY;
        boolean sneaking;
        Layout faint;
        Layout solid;
    }

    private final java.util.ArrayList<QueuedLabel> queued = new java.util.ArrayList<>();
    private int queuedCount;
    private final boolean[] queuedUnicodePages = new boolean[256];
    private final int[] unicodePageList = new int[256];
    private int unicodePageCount;

    NameTagRenderer(VulkanRenderer renderer, AssetSource assets, QuadRenderer quads) {
        this.renderer = renderer;
        this.assets = assets;
        this.quads = quads;
    }

    // ---- assets -------------------------------------------------------------------------------------------

    /** Loads the font on first use and a couple of queued unicode pages per call; call outside frames. */
    void beforeFrame() {
        if (!loaded) {
            loaded = true;
            RgbaImage atlas = image("assets/minecraft/textures/font/ascii.png");
            if (atlas != null) {
                TextureOptions nearest = new TextureOptions(ImageSampling.NEAREST, false, false, 1);
                ascii = renderer.createTexture(atlas, nearest);
                white = renderer.createTexture(new RgbaImage(1, 1, new byte[]{-1, -1, -1, -1}), nearest);
                font = new VanillaFont(atlas, bytes("assets/minecraft/font/glyph_sizes.bin"), page -> pageImages[page]);
                layouts.clear();
            }
        }
        for (int count = 0; count < UNICODE_PAGES_PER_FRAME && !pending.isEmpty(); count++) {
            int number = pending.poll();
            RgbaImage image = image(String.format("assets/minecraft/textures/font/unicode_page_%02x.png", number));
            if (image == null || image.width() != 256 || image.height() != 256) {
                failed[number] = true;
                continue;
            }
            pageImages[number] = image;
            layouts.clear();  // glyphs of this page are laid out only once its image is here
            pageTextures[number] = renderer.createTexture(image,
                    new TextureOptions(ImageSampling.NEAREST, false, false, 1));
        }
    }

    private RgbaImage image(String path) {
        if (assets == null) {
            return null;
        }
        try (InputStream input = assets.open(path)) {
            return input == null ? null : ImageDecoder.decode(input);
        } catch (IOException | RuntimeException failure) {
            return null;
        }
    }

    private byte[] bytes(String path) {
        if (assets == null) {
            return null;
        }
        try (InputStream input = assets.open(path)) {
            return input == null ? null : input.readAllBytes();
        } catch (IOException | RuntimeException failure) {
            return null;
        }
    }

    /** Whether the font is loaded. */
    boolean ready() {
        return font != null;
    }

    /** FontRenderer.getStringWidth. */
    int width(String text) {
        return font == null ? 0 : tag(text).width;
    }

    // ---- drawing ------------------------------------------------------------------------------------------

    /**
     * @param yaw   the camera's yaw in degrees (RenderManager.playerViewY)
     * @param pitch the camera's pitch in degrees (playerViewX)
     */
    void begin(VulkanFrame frame, float[] viewProjection, float yaw, float pitch) {
        // One pixel to the right of, and below, every label as seen from the camera: the same for the whole frame.
        double yawRadians = Math.toRadians(yaw);
        double pitchRadians = Math.toRadians(pitch);
        float sinYaw = (float) Math.sin(yawRadians);
        float cosYaw = (float) Math.cos(yawRadians);
        float sinPitch = (float) Math.sin(pitchRadians);
        float cosPitch = (float) Math.cos(pitchRadians);
        rightX = -cosYaw * SCALE;
        rightY = 0f;
        rightZ = -sinYaw * SCALE;
        downX = sinYaw * sinPitch * SCALE;
        downY = -cosPitch * SCALE;
        downZ = -cosYaw * sinPitch * SCALE;
        quads.begin(frame, viewProjection);
        queuedCount = 0;
        unicodePageCount = 0;
    }

    /**
     * Queues one tag for batched drawing in {@link #end}.
     *
     * @param x        the label origin relative to the camera (above the entity's head)
     * @param sneaking the sneaking branch of RendererLivingEntity.renderName: the tag sits a quarter block lower and
     *                 is drawn only faintly, where visible
     */
    void label(String text, float x, float y, float z, boolean sneaking) {
        if (font == null || text.isEmpty()) {
            return;
        }
        int top = sneaking ? 0 : text.equals("deadmau5") ? -10 : 0;
        float lift = sneaking ? 9.374999F : 0f;
        Tag tag = tag(text);
        int half = tag.width / 2;
        int left = -half;
        float textY = top + lift;
        QueuedLabel entry;
        if (queuedCount < queued.size()) {
            entry = queued.get(queuedCount);
        } else {
            entry = new QueuedLabel();
            queued.add(entry);
        }
        queuedCount++;
        entry.text = text;
        entry.tag = tag;
        entry.x = x;
        entry.y = y;
        entry.z = z;
        entry.left = left;
        entry.right = half + 1;
        entry.textY = textY;
        entry.sneaking = sneaking;
        if (!tag.dynamic) {
            entry.faint = resolveLayout(tag, text, left, textY, FAINT);
            entry.solid = sneaking ? null : resolveLayout(tag, text, left, textY, 0xFFFFFFFF);
            recordUnicodePages(entry.faint);
            if (entry.solid != null) {
                recordUnicodePages(entry.solid);
            }
        } else {
            entry.faint = null;
            entry.solid = null;
        }
    }

    private void recordUnicodePages(Layout layout) {
        for (int number : layout.pages) {
            if (number != VanillaFont.ASCII_PAGE && !queuedUnicodePages[number]) {
                queuedUnicodePages[number] = true;
                unicodePageList[unicodePageCount++] = number;
            }
        }
    }

    private Layout resolveLayout(Tag tag, String text, float x, float y, int argb) {
        for (Layout candidate : tag.layouts) {
            if (candidate.x == x && candidate.y == y && candidate.argb == argb) {
                return candidate;
            }
        }
        Layout layout = record(text, x, y, argb);
        Layout[] grown = java.util.Arrays.copyOf(tag.layouts, tag.layouts.length + 1);
        grown[tag.layouts.length] = layout;
        tag.layouts = grown;
        return layout;
    }

    private void plate(float left, float top, float right, float bottom) {
        quads.quad(wx(left, top), wy(left, top), wz(left, top), 0f, 0f, wx(right, top), wy(right, top),
                wz(right, top), 1f, 0f, wx(right, bottom), wy(right, bottom), wz(right, bottom), 1f, 1f,
                wx(left, bottom), wy(left, bottom), wz(left, bottom), 0f, 1f, PLATE);
    }

    /**
     * One label text's width and its laid-out glyphs per position and color: the layout is a pure function of
     * those and the loaded pages, so static tags parse their text once instead of once per page per pass.
     * Obfuscated text (a {@code §k} run picks random glyphs each layout) is laid out live every time.
     */
    private static final class Tag {
        final int width;
        final boolean dynamic;
        Layout[] layouts = new Layout[0];

        Tag(int width, boolean dynamic) {
            this.width = width;
            this.dynamic = dynamic;
        }
    }

    /**
     * Glyphs grouped for batched drawing: the ASCII page first, then each unicode page in ascending
     * order, each glyph as 12 floats (four corners, then u0 v0 u1 v1) and a color; bars follow the ASCII page.
     */
    private record Layout(float x, float y, int argb, int[] pages, int[] pageEnds, float[] glyphs, int[] colors,
                          float[] bars, int[] barColors) {
    }

    private static final int MAX_TAGS = 512;
    private final java.util.LinkedHashMap<String, Tag> layouts = new java.util.LinkedHashMap<>(64, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(java.util.Map.Entry<String, Tag> eldest) {
            return size() > MAX_TAGS;
        }
    };

    private Tag tag(String text) {
        Tag tag = layouts.get(text);
        if (tag == null) {
            tag = new Tag(font.width(text), obfuscated(text));
            layouts.put(text, tag);
        }
        return tag;
    }

    /** Whether a style code in the text turns on VanillaFont's random glyphs (k, or a letter lower-casing to it). */
    static boolean obfuscated(String text) {
        for (int index = text.indexOf('§'); index >= 0 && index + 1 < text.length();
                index = text.indexOf('§', index + 1)) {
            if (Character.toLowerCase(text.charAt(index + 1)) == 'k') {
                return true;
            }
        }
        return false;
    }

    /** Lays the text out once, grouping its glyphs by page in drawing order. */
    private Layout record(String text, float x, float y, int argb) {
        record Shape(float[] corners, int color) {
        }
        java.util.TreeMap<Integer, java.util.ArrayList<Shape>> byPage = new java.util.TreeMap<>();
        byPage.put(VanillaFont.ASCII_PAGE, new java.util.ArrayList<>());
        java.util.ArrayList<Shape> barList = new java.util.ArrayList<>();
        font.layout(text, x, y, argb, new VanillaFont.Sink() {
            @Override
            public void glyph(int glyphPage, float x0, float y0, float x1, float y1, float x2, float y2, float x3,
                              float y3, float u0, float v0, float u1, float v1, int color) {
                byPage.computeIfAbsent(glyphPage, ignored -> new java.util.ArrayList<>()).add(new Shape(
                        new float[]{x0, y0, x1, y1, x2, y2, x3, y3, u0, v0, u1, v1}, color));
            }

            @Override
            public void rect(float left, float top, float right, float bottom, int color) {
                barList.add(new Shape(new float[]{left, top, right, bottom}, color));
            }
        });
        int count = 0;
        for (java.util.ArrayList<Shape> list : byPage.values()) {
            count += list.size();
        }
        int[] pages = new int[byPage.size()];
        int[] pageEnds = new int[byPage.size()];
        float[] glyphs = new float[count * 12];
        int[] colors = new int[count];
        int index = 0;
        int glyph = 0;
        for (java.util.Map.Entry<Integer, java.util.ArrayList<Shape>> entry : byPage.entrySet()) {
            pages[index] = entry.getKey();
            for (Shape shape : entry.getValue()) {
                System.arraycopy(shape.corners(), 0, glyphs, glyph * 12, 12);
                colors[glyph++] = shape.color();
            }
            pageEnds[index++] = glyph;
        }
        float[] bars = new float[barList.size() * 4];
        int[] barColors = new int[barList.size()];
        for (int bar = 0; bar < barList.size(); bar++) {
            System.arraycopy(barList.get(bar).corners(), 0, bars, bar * 4, 4);
            barColors[bar] = barList.get(bar).color();
        }
        return new Layout(x, y, argb, pages, pageEnds, glyphs, colors, bars, barColors);
    }

    /** The uncached path: one layout per page met, as the font's random glyphs need. */
    private void live(String text, float x, float y, int argb, QuadRenderer.Mode mode) {
        java.util.Arrays.fill(seen, false);
        int next = VanillaFont.ASCII_PAGE;
        while (next != Integer.MAX_VALUE) {
            VulkanTexture texture = next == VanillaFont.ASCII_PAGE ? ascii : pageTextures[next];
            page = next;
            barCount = 0;
            if (texture != null) {
                quads.start(mode, texture);
                font.layout(text, x, y, argb, sink);
                quads.flush();
                if (barCount > 0) {
                    quads.start(mode, white);
                    for (int bar = 0; bar < barCount; bar++) {
                        plateBar(bars[bar * 4], bars[bar * 4 + 1], bars[bar * 4 + 2], bars[bar * 4 + 3],
                                barColors[bar]);
                    }
                    quads.flush();
                }
            } else if (next != VanillaFont.ASCII_PAGE) {
                request(next);
            }
            next = nextPage(next);
        }
    }

    private void plateBar(float left, float top, float right, float bottom, int argb) {
        quads.quad(wx(left, top), wy(left, top), wz(left, top), 0f, 0f, wx(right, top), wy(right, top),
                wz(right, top), 1f, 0f, wx(right, bottom), wy(right, bottom), wz(right, bottom), 1f, 1f,
                wx(left, bottom), wy(left, bottom), wz(left, bottom), 0f, 1f, argb);
    }

    /** The lowest glyph page above {@code after} the layouts met, or MAX_VALUE. */
    private int nextPage(int after) {
        for (int index = after + 2; index < seen.length; index++) {
            if (seen[index]) {
                return index - 1;
            }
        }
        return Integer.MAX_VALUE;
    }

    private void request(int number) {
        if (!failed[number] && !pending.contains(number)) {
            pending.add(number);
        }
    }

    void end() {
        if (queuedCount == 0) {
            quads.flush();
            return;
        }
        boolean hasStanding = false;
        boolean hasSneaking = false;
        for (int index = 0; index < queuedCount; index++) {
            if (queued.get(index).sneaking) {
                hasSneaking = true;
            } else {
                hasStanding = true;
            }
        }
        if (hasStanding) {
            quads.start(QuadRenderer.Mode.OVERLAY, white);
            for (int index = 0; index < queuedCount; index++) {
                QueuedLabel entry = queued.get(index);
                if (!entry.sneaking) {
                    originX = entry.x;
                    originY = entry.y;
                    originZ = entry.z;
                    plate(entry.left - 1f, entry.textY - 1f, entry.right, entry.textY + 8f);
                }
            }
            emitStaticGroup(false, true, QuadRenderer.Mode.OVERLAY);
            emitDynamicGroup(false, true, QuadRenderer.Mode.OVERLAY);
            emitStaticGroup(false, false, QuadRenderer.Mode.ALPHA);
            emitDynamicGroup(false, false, QuadRenderer.Mode.ALPHA);
        }
        if (hasSneaking) {
            quads.start(QuadRenderer.Mode.ALPHA, white);
            for (int index = 0; index < queuedCount; index++) {
                QueuedLabel entry = queued.get(index);
                if (entry.sneaking) {
                    originX = entry.x;
                    originY = entry.y;
                    originZ = entry.z;
                    plate(entry.left - 1f, entry.textY - 1f, entry.right, entry.textY + 8f);
                }
            }
            emitStaticGroup(true, true, QuadRenderer.Mode.ALPHA);
            emitDynamicGroup(true, true, QuadRenderer.Mode.ALPHA);
        }
        for (int index = 0; index < unicodePageCount; index++) {
            queuedUnicodePages[unicodePageList[index]] = false;
        }
        unicodePageCount = 0;
        queuedCount = 0;
        quads.flush();
    }

    private void emitStaticGroup(boolean sneaking, boolean faint, QuadRenderer.Mode mode) {
        if (ascii != null) {
            quads.start(mode, ascii);
            for (int index = 0; index < queuedCount; index++) {
                QueuedLabel entry = queued.get(index);
                if (entry.sneaking != sneaking || entry.tag.dynamic) {
                    continue;
                }
                Layout layout = faint ? entry.faint : entry.solid;
                emitLayoutPage(entry, layout, VanillaFont.ASCII_PAGE);
            }
        }
        boolean startedBars = false;
        for (int index = 0; index < queuedCount; index++) {
            QueuedLabel entry = queued.get(index);
            if (entry.sneaking != sneaking || entry.tag.dynamic) {
                continue;
            }
            Layout layout = faint ? entry.faint : entry.solid;
            if (layout.barColors.length == 0) {
                continue;
            }
            if (!startedBars) {
                quads.start(mode, white);
                startedBars = true;
            }
            originX = entry.x;
            originY = entry.y;
            originZ = entry.z;
            float[] b = layout.bars;
            for (int bar = 0; bar < layout.barColors.length; bar++) {
                plateBar(b[bar * 4], b[bar * 4 + 1], b[bar * 4 + 2], b[bar * 4 + 3], layout.barColors[bar]);
            }
        }
        for (int pageIndex = 0; pageIndex < unicodePageCount; pageIndex++) {
            int number = unicodePageList[pageIndex];
            VulkanTexture texture = pageTextures[number];
            if (texture == null) {
                request(number);
                continue;
            }
            quads.start(mode, texture);
            for (int index = 0; index < queuedCount; index++) {
                QueuedLabel entry = queued.get(index);
                if (entry.sneaking != sneaking || entry.tag.dynamic) {
                    continue;
                }
                Layout layout = faint ? entry.faint : entry.solid;
                emitLayoutPage(entry, layout, number);
            }
        }
    }

    private void emitLayoutPage(QueuedLabel entry, Layout layout, int number) {
        int start = 0;
        int end = -1;
        for (int index = 0; index < layout.pages.length; index++) {
            int endGlyph = layout.pageEnds[index];
            if (layout.pages[index] == number) {
                end = endGlyph;
                break;
            }
            start = endGlyph;
        }
        if (end <= start) {
            return;
        }
        originX = entry.x;
        originY = entry.y;
        originZ = entry.z;
        float[] g = layout.glyphs;
        for (int glyph = start; glyph < end; glyph++) {
            int o = glyph * 12;
            quads.quad(wx(g[o], g[o + 1]), wy(g[o], g[o + 1]), wz(g[o], g[o + 1]), g[o + 8], g[o + 9],
                    wx(g[o + 2], g[o + 3]), wy(g[o + 2], g[o + 3]), wz(g[o + 2], g[o + 3]), g[o + 10], g[o + 9],
                    wx(g[o + 4], g[o + 5]), wy(g[o + 4], g[o + 5]), wz(g[o + 4], g[o + 5]), g[o + 10], g[o + 11],
                    wx(g[o + 6], g[o + 7]), wy(g[o + 6], g[o + 7]), wz(g[o + 6], g[o + 7]), g[o + 8], g[o + 11],
                    layout.colors[glyph]);
        }
    }

    private void emitDynamicGroup(boolean sneaking, boolean faint, QuadRenderer.Mode mode) {
        for (int index = 0; index < queuedCount; index++) {
            QueuedLabel entry = queued.get(index);
            if (entry.sneaking != sneaking || !entry.tag.dynamic) {
                continue;
            }
            originX = entry.x;
            originY = entry.y;
            originZ = entry.z;
            live(entry.text, entry.left, entry.textY, faint ? FAINT : 0xFFFFFFFF, mode);
        }
    }

    private float wx(float px, float py) {
        return originX + rightX * px + downX * py;
    }

    private float wy(float px, float py) {
        return originY + rightY * px + downY * py;
    }

    private float wz(float px, float py) {
        return originZ + rightZ * px + downZ * py;
    }

    @Override
    public void close() {
        for (VulkanTexture texture : pageTextures) {
            if (texture != null) {
                texture.close();
            }
        }
        if (ascii != null) {
            ascii.close();
        }
        if (white != null) {
            white.close();
        }
    }
}
