package alkaline.protocol.modern;

import alkaline.game.data.nbt.Nbt;
import alkaline.game.data.nbt.NbtCompound;
import alkaline.game.data.nbt.NbtIntArray;
import alkaline.game.data.nbt.NbtList;
import alkaline.game.data.nbt.NbtString;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * The block entity data a 26.3 client renders, read from the update tags in {@link ChunkColumn.BlockEntity}:
 * signs ({@code SignBlockEntity.loadAdditional} with {@code SignText.CODEC}), banners
 * ({@code BannerBlockEntity} with {@code BannerPatternLayers.CODEC}) and skulls ({@code SkullBlockEntity} with
 * {@code ResolvableProfile.CODEC}). Missing or malformed fields take vanilla's defaults, as its lenient codecs
 * do. Types that send no data (chests, beds, ender chests) render from their block state alone.
 */
public final class ModernBlockEntities {
    /** One side of a sign: four lines (text components), the dye colour name, and whether the text glows. */
    public record SignText(List<Nbt> lines, String color, boolean glowing) {
        static final SignText EMPTY = new SignText(emptyLines(), "black", false);
    }

    /** A sign's front and back, and whether it is waxed against editing. */
    public record Sign(SignText front, SignText back, boolean waxed) {
    }

    /** A banner pattern layer: the pattern's asset id ({@code minecraft:stripe_bottom}...) and its dye colour. */
    public record Layer(String pattern, String color) {
    }

    /** A banner's layers, bottom first, and its custom name (null when none). */
    public record Banner(List<Layer> layers, Nbt customName) {
    }

    /**
     * A skull's owner profile (fields null where the tag has none; {@code textures} the base64 property), the
     * sound a note block above it plays, and its custom name.
     */
    public record Skull(String ownerName, UUID ownerId, String textures, String noteBlockSound, Nbt customName) {
    }

    private static final int SIGN_LINES = 4;

    private ModernBlockEntities() {
    }

    /** A sign's text from its update tag (null data reads as a blank sign). */
    public static Sign sign(NbtCompound data) {
        if (data == null) {
            return new Sign(SignText.EMPTY, SignText.EMPTY, false);
        }
        return new Sign(signText(data.get("front_text")), signText(data.get("back_text")),
                data.getBoolean("is_waxed"));
    }

    /** SignText.CODEC: {@code messages} (exactly four), {@code color} (black), {@code has_glowing_text}. */
    private static SignText signText(Nbt tag) {
        if (!(tag instanceof NbtCompound text)) {
            return SignText.EMPTY;
        }
        List<Nbt> lines = emptyLines();
        if (text.get("messages") instanceof NbtList messages && messages.size() == SIGN_LINES) {
            lines = new ArrayList<>(SIGN_LINES);
            for (int index = 0; index < SIGN_LINES; index++) {
                lines.add(unwrap(messages.get(index)));
            }
            lines = List.copyOf(lines);
        }
        String color = text.get("color") instanceof NbtString name ? name.value() : "black";
        return new SignText(lines, color, text.getBoolean("has_glowing_text"));
    }

    /** A banner's layers and name from its update tag. A layer without a pattern or colour is skipped. */
    public static Banner banner(NbtCompound data) {
        List<Layer> layers = new ArrayList<>();
        Nbt customName = null;
        if (data != null) {
            if (data.get("patterns") instanceof NbtList patterns) {
                for (int index = 0; index < patterns.size(); index++) {
                    if (patterns.get(index) instanceof NbtCompound layer
                            && layer.get("color") instanceof NbtString color) {
                        String pattern = pattern(layer.get("pattern"));
                        if (pattern != null) {
                            layers.add(new Layer(pattern, color.value()));
                        }
                    }
                }
            }
            customName = data.get("CustomName");
        }
        return new Banner(List.copyOf(layers), customName);
    }

    /** BannerPattern.CODEC, a registry holder: a pattern id, or an inline pattern with its {@code asset_id}. */
    private static String pattern(Nbt holder) {
        if (holder instanceof NbtString id) {
            return id.value();
        }
        if (holder instanceof NbtCompound inline && inline.get("asset_id") instanceof NbtString asset) {
            return asset.value();
        }
        return null;
    }

    /** A skull's owner, note block sound and name from its update tag. */
    public static Skull skull(NbtCompound data) {
        if (data == null) {
            return new Skull(null, null, null, null, null);
        }
        String name = null;
        UUID id = null;
        String textures = null;
        Nbt profile = data.get("profile");
        if (profile instanceof NbtString plainName) {  // ResolvableProfile's alternative: a bare player name
            name = plainName.value();
        } else if (profile instanceof NbtCompound full) {
            if (full.get("name") instanceof NbtString value) {
                name = value.value();
            }
            if (full.get("id") instanceof NbtIntArray uuid && uuid.value().length == 4) {
                int[] parts = uuid.value();  // UUIDUtil.CODEC: four ints, most significant first
                id = new UUID((long) parts[0] << 32 | parts[1] & 0xFFFFFFFFL,
                        (long) parts[2] << 32 | parts[3] & 0xFFFFFFFFL);
            }
            textures = textures(full.get("properties"));
        }
        String sound = data.get("note_block_sound") instanceof NbtString value ? value.value() : null;
        return new Skull(name, id, textures, sound, data.get("custom_name"));
    }

    /**
     * ExtraCodecs.PROPERTY_MAP's {@code textures} value: either a list of {@code {name, value, signature}} or a
     * map of name to a list of values.
     */
    private static String textures(Nbt properties) {
        if (properties instanceof NbtList list) {
            for (int index = 0; index < list.size(); index++) {
                if (list.get(index) instanceof NbtCompound property
                        && "textures".equals(property.getString("name"))
                        && property.get("value") instanceof NbtString value) {
                    return value.value();
                }
            }
        } else if (properties instanceof NbtCompound map && map.get("textures") instanceof NbtList values
                && values.get(0) instanceof NbtString value) {
            return value.value();
        }
        return null;
    }

    /** NbtOps writes a list of mixed tag types as compounds holding each element under the empty key. */
    private static Nbt unwrap(Nbt element) {
        if (element instanceof NbtCompound wrapper && wrapper.size() == 1 && wrapper.contains("")) {
            return wrapper.get("");
        }
        return element;
    }

    private static List<Nbt> emptyLines() {
        NbtString empty = new NbtString("");
        return List.of(empty, empty, empty, empty);
    }
}
