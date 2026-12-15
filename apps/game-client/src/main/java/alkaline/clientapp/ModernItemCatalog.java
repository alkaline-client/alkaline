package alkaline.clientapp;

import alkaline.config.Json;
import alkaline.protocol.modern.ModernItemStack;
import alkaline.renderer.asset.AssetSource;
import alkaline.renderer.image.ImageDecoder;
import alkaline.renderer.image.RgbaImage;
import alkaline.ui.hud.HudItem;
import alkaline.ui.hud.HudSprites;
import alkaline.version.Registries;
import alkaline.version.VersionData;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Maps 26.3+ / modern {@link ModernItemStack} instances to HUD {@link HudItem} values and GPU icon images for
 * {@link HudGlint} and first-person/entity item rendering. Resolves 26.x {@code assets/minecraft/items/*.json}
 * definitions and model parent chains, and composites tinted multi-layer icons (dyed leather armor, potions,
 * tipped arrows, grass/foliage blocks) into {@link HudSprites} under {@code gen:m:} keys.
 */
public final class ModernItemCatalog {
    private static final int MAX_CACHED_ICONS = 512;
    private static final int MAX_CACHED_IMAGES = 256;
    private static final int DEFAULT_LEATHER_COLOR = 0xA06540;
    private static final int DEFAULT_POTION_COLOR = 0x385DC6;
    private static final int DEFAULT_FOLIAGE_COLOR = 0x7CBD6B;

    private record ResolvedIcon(String layer0, String layer1, String defaultTint) {
        static final ResolvedIcon EMPTY = new ResolvedIcon(null, null, null);
    }

    private final VersionData version;
    private final Registries.Registry itemRegistry;
    private final AssetSource assets;
    private final HudSprites sprites;
    private int generation;
    private final Map<String, ResolvedIcon> iconCache = new LinkedHashMap<>(64, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, ResolvedIcon> eldest) {
            return size() > MAX_CACHED_ICONS;
        }
    };
    private final Map<String, RgbaImage> imageCache = new LinkedHashMap<>(64, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, RgbaImage> eldest) {
            return size() > MAX_CACHED_IMAGES;
        }
    };

    ModernItemCatalog(VersionData version, AssetSource assets) {
        this(version, assets, null);
    }

    ModernItemCatalog(VersionData version, AssetSource assets, HudSprites sprites) {
        this.version = Objects.requireNonNull(version, "version");
        this.itemRegistry = version.registries().get("item");
        this.assets = assets;
        this.sprites = sprites;
    }

    AssetSource assets() {
        return assets;
    }

    int generation() {
        return generation;
    }

    /** Converts a server stack to a HUD icon descriptor, or null when empty. */
    synchronized HudItem hudItem(ModernItemStack stack) {
        if (stack == null || stack.count() <= 0) {
            return null;
        }
        String name = stack.component("item_model") instanceof String override && !override.isEmpty()
                ? override
                : itemRegistry.name(stack.item());
        String icon = name == null ? null : iconKey(name, stack);

        boolean unbreakable = stack.has("unbreakable");
        int maxDamage = stack.maxDamage();
        if (maxDamage <= 0) {
            maxDamage = version.items().facts(stack.item()).maxDamage();
        }
        float durability = -1f;
        int usesLeft = -1;
        if (!unbreakable && maxDamage > 0) {
            int damage = Math.max(0, stack.damage());
            usesLeft = Math.max(0, maxDamage - damage);
            durability = Math.clamp(usesLeft / (float) maxDamage, 0f, 1f);
        }
        return new HudItem(icon, stack.count(), durability, stack.glint(), 0, usesLeft);
    }

    /** Resolves an item's primary texture path (without {@code textures/} or {@code .png}), for 3D item rendering. */
    synchronized String primaryTexture(ModernItemStack stack) {
        if (stack == null || stack.count() <= 0) {
            return null;
        }
        String name = stack.component("item_model") instanceof String override && !override.isEmpty()
                ? override
                : itemRegistry.name(stack.item());
        if (name == null) {
            return null;
        }
        ResolvedIcon resolved = resolve(stripNamespace(name));
        return resolved.layer0();
    }

    /** Returns the RGBA image for any icon key produced by {@link #hudItem} (for {@link HudGlint} and 3D sprites). */
    synchronized RgbaImage iconImage(String key) {
        if (key == null || key.isEmpty() || assets == null) {
            return null;
        }
        RgbaImage cached = imageCache.get(key);
        if (cached != null) {
            return cached;
        }
        if (key.startsWith("gen:")) {
            return null;
        }
        RgbaImage decoded = decodeFirstFrame(key);
        if (decoded != null) {
            imageCache.put(key, decoded);
        }
        return decoded;
    }

    /** Returns the RGBA image for a stack directly (including tinting), for first-person and dropped item rendering. */
    synchronized RgbaImage stackImage(ModernItemStack stack) {
        if (stack == null || stack.count() <= 0) {
            return null;
        }
        String name = stack.component("item_model") instanceof String override && !override.isEmpty()
                ? override
                : itemRegistry.name(stack.item());
        if (name == null) {
            return null;
        }
        String key = iconKey(name, stack);
        return key == null ? null : iconImage(key);
    }

    private String iconKey(String rawName, ModernItemStack stack) {
        String key = stripNamespace(rawName);
        ResolvedIcon resolved = resolve(key);
        if (resolved.layer0() == null) {
            return null;
        }
        int tint = resolveTint(key, stack, resolved.defaultTint());
        if (tint < 0 && resolved.layer1() == null) {
            return resolved.layer0();
        }
        String genKey = "gen:m:" + key + ":" + (tint >= 0 ? Integer.toHexString(tint & 0xFFFFFF) : "plain");
        if (!imageCache.containsKey(genKey)) {
            RgbaImage composed = composeTinted(resolved.layer0(), resolved.layer1(), tint);
            if (composed == null) {
                return resolved.layer0();
            }
            imageCache.put(genKey, composed);
            if (sprites != null) {
                sprites.put(genKey, composed);
            }
        }
        return sprites != null ? genKey : resolved.layer0();
    }

    private int resolveTint(String itemName, ModernItemStack stack, String defaultTint) {
        if (stack.component("dyed_color") instanceof Number color) {
            return color.intValue() & 0xFFFFFF;
        }
        if (stack.component("potion_contents") instanceof List<?> list && list.size() >= 2
                && list.get(1) instanceof Number color) {
            return color.intValue() & 0xFFFFFF;
        }
        if ("dye".equals(defaultTint) || itemName.startsWith("leather_")) {
            return DEFAULT_LEATHER_COLOR;
        }
        if ("potion".equals(defaultTint) || itemName.endsWith("potion") || itemName.equals("tipped_arrow")) {
            return DEFAULT_POTION_COLOR;
        }
        if ("grass".equals(defaultTint) || "foliage".equals(defaultTint)) {
            return DEFAULT_FOLIAGE_COLOR;
        }
        return -1;
    }

    private RgbaImage composeTinted(String layer0Path, String layer1Path, int tint) {
        RgbaImage base = decodeFirstFrame(layer0Path);
        if (base == null) {
            return null;
        }
        byte[] out = base.copyPixels();
        int width = base.width();
        int height = base.height();
        if (tint >= 0) {
            int tr = (tint >> 16) & 0xFF;
            int tg = (tint >> 8) & 0xFF;
            int tb = tint & 0xFF;
            for (int i = 0; i < out.length; i += 4) {
                if (out[i + 3] != 0) {
                    out[i] = (byte) (((out[i] & 0xFF) * tr) / 255);
                    out[i + 1] = (byte) (((out[i + 1] & 0xFF) * tg) / 255);
                    out[i + 2] = (byte) (((out[i + 2] & 0xFF) * tb) / 255);
                }
            }
        }
        if (layer1Path != null) {
            RgbaImage overlay = decodeFirstFrame(layer1Path);
            if (overlay != null && overlay.width() == width && overlay.height() == height) {
                byte[] ov = overlay.copyPixels();
                for (int i = 0; i < out.length; i += 4) {
                    int a = ov[i + 3] & 0xFF;
                    if (a == 255) {
                        out[i] = ov[i];
                        out[i + 1] = ov[i + 1];
                        out[i + 2] = ov[i + 2];
                        out[i + 3] = ov[i + 3];
                    } else if (a > 0) {
                        int inv = 255 - a;
                        out[i] = (byte) (((ov[i] & 0xFF) * a + (out[i] & 0xFF) * inv) / 255);
                        out[i + 1] = (byte) (((ov[i + 1] & 0xFF) * a + (out[i + 1] & 0xFF) * inv) / 255);
                        out[i + 2] = (byte) (((ov[i + 2] & 0xFF) * a + (out[i + 2] & 0xFF) * inv) / 255);
                        out[i + 3] = (byte) Math.min(255, a + ((out[i + 3] & 0xFF) * inv) / 255);
                    }
                }
            }
        }
        return new RgbaImage(width, height, out);
    }

    private RgbaImage decodeFirstFrame(String shortPath) {
        if (assets == null) {
            return null;
        }
        try (InputStream input = assets.open("assets/minecraft/textures/" + shortPath + ".png")) {
            if (input == null) {
                return null;
            }
            RgbaImage decoded = ImageDecoder.decode(input);
            if (decoded.height() > decoded.width()
                    && (shortPath.startsWith("item/") || shortPath.startsWith("block/"))) {
                int size = decoded.width();
                byte[] slice = new byte[size * size * 4];
                System.arraycopy(decoded.copyPixels(), 0, slice, 0, slice.length);
                return new RgbaImage(size, size, slice);
            }
            return decoded;
        } catch (IOException | RuntimeException ignored) {
            return null;
        }
    }

    private ResolvedIcon resolve(String name) {
        ResolvedIcon cached = iconCache.get(name);
        if (cached != null) {
            return cached;
        }
        ResolvedIcon resolved = resolveUncached(name);
        iconCache.put(name, resolved);
        return resolved;
    }

    private ResolvedIcon resolveUncached(String name) {
        if (assets == null || name.isEmpty()) {
            return ResolvedIcon.EMPTY;
        }
        // 1. Follow 26.x assets/minecraft/items/<name>.json item model definitions first.
        ItemDef def = readItemDefinition(name);
        if (def != null) {
            if (def.specialKind() != null) {
                String specialTex = specialFallbackTexture(name, def.specialKind());
                if (specialTex != null && exists(specialTex)) {
                    return new ResolvedIcon(specialTex, null, def.tint());
                }
            }
            if (def.model() != null) {
                ResolvedIcon fromModel = resolveModelTextures(def.model(), def.tint());
                if (fromModel.layer0() != null) {
                    return fromModel;
                }
            }
        }
        // 2. Direct item / block texture lookup.
        String itemCandidate = "item/" + name;
        if (exists(itemCandidate)) {
            String overlay = exists(itemCandidate + "_overlay") ? itemCandidate + "_overlay" : null;
            return new ResolvedIcon(itemCandidate, overlay, def != null ? def.tint() : null);
        }
        String blockCandidate = "block/" + name;
        if (exists(blockCandidate)) {
            return new ResolvedIcon(blockCandidate, null, def != null ? def.tint() : null);
        }
        for (String suffix : new String[]{"_front", "_side", "_top"}) {
            String oriented = "block/" + name + suffix;
            if (exists(oriented)) {
                return new ResolvedIcon(oriented, null, def != null ? def.tint() : null);
            }
        }
        // 3. Direct models/item/<name>.json fallback.
        ResolvedIcon legacy = resolveModelTextures("item/" + name, def != null ? def.tint() : null);
        if (legacy.layer0() != null) {
            return legacy;
        }
        String specialTex = specialFallbackTexture(name, name);
        if (specialTex != null && exists(specialTex)) {
            return new ResolvedIcon(specialTex, null, null);
        }
        return ResolvedIcon.EMPTY;
    }

    private record ItemDef(String model, String specialKind, String tint) {
    }

    private ItemDef readItemDefinition(String name) {
        try (InputStream input = assets.open("assets/minecraft/items/" + name + ".json")) {
            if (input == null) {
                return null;
            }
            Object parsed = Json.parse(new String(input.readAllBytes(), StandardCharsets.UTF_8));
            if (parsed instanceof Map<?, ?> root && root.get("model") instanceof Map<?, ?> modelObj) {
                return extractItemModel(modelObj, 0);
            }
        } catch (IOException | RuntimeException ignored) {
        }
        return null;
    }

    private static ItemDef extractItemModel(Map<?, ?> node, int depth) {
        if (node == null || depth > 8) {
            return null;
        }
        String type = node.get("type") instanceof String t ? stripNamespace(t) : "";
        switch (type) {
            case "model" -> {
                String model = node.get("model") instanceof String m ? stripNamespace(m) : null;
                String tint = extractTintType(node.get("tints"));
                return new ItemDef(model, null, tint);
            }
            case "special" -> {
                String base = node.get("base") instanceof String b ? stripNamespace(b) : null;
                String specialKind = null;
                if (node.get("model") instanceof Map<?, ?> special && special.get("type") instanceof String st) {
                    specialKind = stripNamespace(st);
                }
                return new ItemDef(base, specialKind, null);
            }
            case "select" -> {
                if (node.get("fallback") instanceof Map<?, ?> fb) {
                    ItemDef res = extractItemModel(fb, depth + 1);
                    if (res != null) {
                        return res;
                    }
                }
                if (node.get("cases") instanceof List<?> cases && !cases.isEmpty()
                        && cases.getFirst() instanceof Map<?, ?> first
                        && first.get("model") instanceof Map<?, ?> m) {
                    return extractItemModel(m, depth + 1);
                }
            }
            case "condition" -> {
                if (node.get("on_false") instanceof Map<?, ?> off) {
                    ItemDef res = extractItemModel(off, depth + 1);
                    if (res != null) {
                        return res;
                    }
                }
                if (node.get("on_true") instanceof Map<?, ?> on) {
                    return extractItemModel(on, depth + 1);
                }
            }
            case "range_dispatch" -> {
                if (node.get("fallback") instanceof Map<?, ?> fb) {
                    ItemDef res = extractItemModel(fb, depth + 1);
                    if (res != null) {
                        return res;
                    }
                }
                if (node.get("entries") instanceof List<?> entries && !entries.isEmpty()
                        && entries.getFirst() instanceof Map<?, ?> first
                        && first.get("model") instanceof Map<?, ?> m) {
                    return extractItemModel(m, depth + 1);
                }
            }
            case "composite" -> {
                if (node.get("models") instanceof List<?> models) {
                    for (Object m : models) {
                        if (m instanceof Map<?, ?> child) {
                            ItemDef res = extractItemModel(child, depth + 1);
                            if (res != null) {
                                return res;
                            }
                        }
                    }
                }
            }
            default -> {
            }
        }
        return null;
    }

    private static String extractTintType(Object tintsObj) {
        if (!(tintsObj instanceof List<?> list) || list.isEmpty()) {
            return null;
        }
        if (list.getFirst() instanceof Map<?, ?> first && first.get("type") instanceof String type) {
            return stripNamespace(type);
        }
        return null;
    }

    private ResolvedIcon resolveModelTextures(String modelId, String tint) {
        Map<String, String> merged = new HashMap<>();
        String current = modelId;
        for (int depth = 0; depth < 8 && current != null; depth++) {
            String path = "assets/minecraft/models/" + stripNamespace(current) + ".json";
            String parent = null;
            try (InputStream input = assets.open(path)) {
                if (input == null) {
                    break;
                }
                Object parsed = Json.parse(new String(input.readAllBytes(), StandardCharsets.UTF_8));
                if (!(parsed instanceof Map<?, ?> root)) {
                    break;
                }
                if (root.get("textures") instanceof Map<?, ?> textures) {
                    for (Map.Entry<?, ?> e : textures.entrySet()) {
                        if (e.getKey() instanceof String k && e.getValue() instanceof String v) {
                            merged.putIfAbsent(k, v);
                        }
                    }
                }
                parent = root.get("parent") instanceof String p ? p : null;
            } catch (IOException | RuntimeException ignored) {
                break;
            }
            current = parent;
        }
        if (merged.isEmpty()) {
            return ResolvedIcon.EMPTY;
        }
        String layer0 = null;
        for (String key : new String[]{"layer0", "front", "side", "top", "all", "end", "planks", "wool",
                "texture", "particle"}) {
            String candidate = dereference(merged, key);
            if (candidate != null && exists(candidate)) {
                layer0 = candidate;
                break;
            }
        }
        if (layer0 == null) {
            for (String k : merged.keySet()) {
                String candidate = dereference(merged, k);
                if (candidate != null && exists(candidate)) {
                    layer0 = candidate;
                    break;
                }
            }
        }
        if (layer0 == null) {
            return ResolvedIcon.EMPTY;
        }
        String layer1 = dereference(merged, "layer1");
        if (layer1 != null && !exists(layer1)) {
            layer1 = null;
        }
        return new ResolvedIcon(layer0, layer1, tint);
    }

    private static String dereference(Map<String, String> map, String key) {
        String val = map.get(key);
        for (int depth = 0; depth < 8 && val != null && val.startsWith("#"); depth++) {
            val = map.get(val.substring(1));
        }
        return val == null || val.startsWith("#") ? null : stripNamespace(val);
    }

    private static String specialFallbackTexture(String itemName, String specialKind) {
        if ("shield".equals(specialKind) || "shield".equals(itemName)) {
            return "gui/sprites/container/slot/shield";
        }
        if ("chest".equals(specialKind) || itemName.contains("chest")) {
            return "block/oak_planks";
        }
        if ("shulker_box".equals(specialKind) || itemName.endsWith("shulker_box")) {
            return "block/shulker_box";
        }
        if ("bed".equals(specialKind) || itemName.endsWith("_bed")) {
            String color = itemName.endsWith("_bed") ? itemName.substring(0, itemName.length() - 4) : "red";
            return "block/" + color + "_wool";
        }
        if ("banner".equals(specialKind) || itemName.endsWith("_banner")) {
            String color = itemName.endsWith("_banner") ? itemName.substring(0, itemName.length() - 7) : "white";
            return "block/" + color + "_wool";
        }
        if ("trident".equals(specialKind) || "trident".equals(itemName)) {
            return "item/trident";
        }
        if ("decorated_pot".equals(specialKind) || "decorated_pot".equals(itemName)) {
            return "block/terracotta";
        }
        if ("conduit".equals(specialKind) || "conduit".equals(itemName)) {
            return "block/prismarine_bricks";
        }
        return null;
    }

    private boolean exists(String shortPath) {
        try (InputStream input = assets.open("assets/minecraft/textures/" + shortPath + ".png")) {
            return input != null;
        } catch (IOException | RuntimeException ignored) {
            return false;
        }
    }

    private static String stripNamespace(String name) {
        int colon = name.indexOf(':');
        return colon >= 0 ? name.substring(colon + 1) : name;
    }
}
