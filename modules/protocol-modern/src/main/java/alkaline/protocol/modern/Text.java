package alkaline.protocol.modern;

import alkaline.config.Json;
import alkaline.game.data.nbt.Nbt;
import alkaline.game.data.nbt.NbtCompound;
import alkaline.game.data.nbt.NbtList;
import alkaline.game.data.nbt.NbtNumber;
import alkaline.game.data.nbt.NbtString;
import java.util.List;
import java.util.Map;

/**
 * Plain text of a 26.x text component. Play and configuration packets send components as NBT (a bare string, a
 * list, or a compound with {@code text}, {@code translate}, {@code extra}...); login sends them as JSON. Styling
 * and translation keys without a language table are dropped: this is for logs, disconnect reasons and the
 * diagnostics, not for rendering chat.
 */
public final class Text {
    private static final int MAX_DEPTH = 64;

    private Text() {
    }

    /** The component's text, or "" for null. */
    public static String plain(Nbt component) {
        StringBuilder out = new StringBuilder();
        append(component, out, 0);
        return out.toString();
    }

    /** The text of a component in its JSON form (login disconnects). Malformed JSON is returned as is. */
    public static String plainJson(String json) {
        try {
            StringBuilder out = new StringBuilder();
            appendJson(Json.parse(json, 262_144), out, 0);
            return out.toString();
        } catch (RuntimeException malformed) {
            return json;
        }
    }

    private static void append(Nbt component, StringBuilder out, int depth) {
        if (component == null || depth > MAX_DEPTH) {
            return;
        }
        switch (component) {
            case NbtString string -> out.append(string.value());
            case NbtNumber number -> out.append(number);
            case NbtList list -> {
                for (int index = 0; index < list.size(); index++) {
                    append(list.get(index), out, depth + 1);
                }
            }
            case NbtCompound compound -> {
                if (compound.contains("text")) {
                    out.append(compound.getString("text"));
                } else if (compound.contains("translate")) {
                    String fallback = compound.getString("fallback");
                    out.append(fallback.isEmpty() ? compound.getString("translate") : fallback);
                    if (compound.get("with") instanceof NbtList with && !with.isEmpty()) {
                        out.append(" [");
                        for (int index = 0; index < with.size(); index++) {
                            if (index > 0) {
                                out.append(", ");
                            }
                            append(with.get(index), out, depth + 1);
                        }
                        out.append(']');
                    }
                } else if (compound.contains("")) {
                    // A list of mixed types is sent as compounds that wrap each element under the empty key.
                    append(compound.get(""), out, depth + 1);
                }
                if (compound.get("extra") instanceof NbtList extra) {
                    for (int index = 0; index < extra.size(); index++) {
                        append(extra.get(index), out, depth + 1);
                    }
                }
            }
            default -> {
            }
        }
    }

    // ChatFormatting's sixteen colours, by legacy code 0..f, with their TextColor names and values
    private static final String[] COLOR_NAMES = {"black", "dark_blue", "dark_green", "dark_aqua", "dark_red",
            "dark_purple", "gold", "gray", "dark_gray", "blue", "green", "aqua", "red", "light_purple", "yellow",
            "white"};
    private static final int[] COLOR_VALUES = {0x000000, 0x0000AA, 0x00AA00, 0x00AAAA, 0xAA0000, 0xAA00AA,
            0xFFAA00, 0xAAAAAA, 0x555555, 0x5555FF, 0x55FF55, 0x55FFFF, 0xFF5555, 0xFF55FF, 0xFFFF55, 0xFFFFFF};
    // Style's decorations in the order their codes are written, as bits
    private static final String[] DECORATIONS = {"obfuscated", "bold", "strikethrough", "underlined", "italic"};
    private static final char[] DECORATION_CODES = {'k', 'l', 'm', 'n', 'o'};

    /**
     * The component as section-sign text for Alkaline's font renderer: each run carries its inherited colour and
     * decorations ({@code color}, {@code bold}, {@code italic}, {@code underlined}, {@code strikethrough},
     * {@code obfuscated}). A hex colour becomes the nearest of the sixteen named colours, which loses precision:
     * the font renderer has no other colours. Text is otherwise as {@link #plain}.
     */
    public static String legacy(Nbt component) {
        StringBuilder out = new StringBuilder();
        appendLegacy(component, -1, 0, out, new int[] {-1, 0}, 0);
        return out.toString();
    }

    /** The legacy colour index (0..15) of a {@code color} value, or -1 for none or an unreadable one. */
    static int colorIndex(String color) {
        if (color == null || color.isEmpty()) {
            return -1;
        }
        if (color.charAt(0) == '#' && color.length() == 7) {
            try {
                int rgb = Integer.parseInt(color.substring(1), 16);
                int best = 0;
                long bestDistance = Long.MAX_VALUE;
                for (int index = 0; index < COLOR_VALUES.length; index++) {
                    long dr = ((rgb >> 16) & 255) - ((COLOR_VALUES[index] >> 16) & 255);
                    long dg = ((rgb >> 8) & 255) - ((COLOR_VALUES[index] >> 8) & 255);
                    long db = (rgb & 255) - (COLOR_VALUES[index] & 255);
                    long distance = dr * dr + dg * dg + db * db;
                    if (distance < bestDistance) {
                        bestDistance = distance;
                        best = index;
                    }
                }
                return best;
            } catch (NumberFormatException malformed) {
                return -1;
            }
        }
        for (int index = 0; index < COLOR_NAMES.length; index++) {
            if (COLOR_NAMES[index].equals(color)) {
                return index;
            }
        }
        return -1;
    }

    private static void appendLegacy(Nbt component, int color, int decorations, StringBuilder out, int[] written,
                                     int depth) {
        if (component == null || depth > MAX_DEPTH) {
            return;
        }
        switch (component) {
            case NbtString string -> run(string.value(), color, decorations, out, written);
            case NbtNumber number -> run(number.toString(), color, decorations, out, written);
            case NbtList list -> {
                for (int index = 0; index < list.size(); index++) {
                    appendLegacy(list.get(index), color, decorations, out, written, depth + 1);
                }
            }
            case NbtCompound compound -> {
                if (compound.get("color") instanceof NbtString value) {
                    int index = colorIndex(value.value());
                    if (index >= 0) {
                        color = index;
                    }
                }
                for (int bit = 0; bit < DECORATIONS.length; bit++) {
                    if (compound.contains(DECORATIONS[bit])) {
                        decorations = compound.getBoolean(DECORATIONS[bit]) ? decorations | 1 << bit
                                : decorations & ~(1 << bit);
                    }
                }
                if (compound.contains("text")) {
                    run(compound.getString("text"), color, decorations, out, written);
                } else if (compound.contains("translate")) {
                    String fallback = compound.getString("fallback");
                    run(fallback.isEmpty() ? compound.getString("translate") : fallback, color, decorations, out,
                            written);
                    if (compound.get("with") instanceof NbtList with && !with.isEmpty()) {
                        run(" [", color, decorations, out, written);
                        for (int index = 0; index < with.size(); index++) {
                            if (index > 0) {
                                run(", ", color, decorations, out, written);
                            }
                            appendLegacy(with.get(index), color, decorations, out, written, depth + 1);
                        }
                        run("]", color, decorations, out, written);
                    }
                } else if (compound.contains("")) {
                    appendLegacy(compound.get(""), color, decorations, out, written, depth + 1);
                }
                if (compound.get("extra") instanceof NbtList extra) {
                    for (int index = 0; index < extra.size(); index++) {
                        appendLegacy(extra.get(index), color, decorations, out, written, depth + 1);
                    }
                }
            }
            default -> {
            }
        }
    }

    /**
     * Appends a run of text, first writing the codes that turn the style already {@code written} (colour,
     * decoration bits) into this run's: a colour code clears decorations in the 1.8 font renderer, and a run
     * that drops a colour or decoration starts from a reset.
     */
    private static void run(String text, int color, int decorations, StringBuilder out, int[] written) {
        if (text.isEmpty()) {
            return;
        }
        if (written[0] != color || written[1] != decorations) {
            if ((written[1] & ~decorations) != 0 || (written[0] >= 0 && color < 0)) {
                out.append("§r");
                written[0] = -1;
                written[1] = 0;
            }
            if (color >= 0 && written[0] != color) {
                out.append('§').append(Character.forDigit(color, 16));
                written[0] = color;
                written[1] = 0;
            }
            for (int bit = 0; bit < DECORATIONS.length; bit++) {
                if ((decorations & 1 << bit) != 0 && (written[1] & 1 << bit) == 0) {
                    out.append('§').append(DECORATION_CODES[bit]);
                }
            }
            written[1] = decorations;
        }
        out.append(text);
    }

    private static void appendJson(Object component, StringBuilder out, int depth) {
        if (component == null || depth > MAX_DEPTH) {
            return;
        }
        if (component instanceof String string) {
            out.append(string);
        } else if (component instanceof List<?> list) {
            list.forEach(element -> appendJson(element, out, depth + 1));
        } else if (component instanceof Map<?, ?> map) {
            if (map.get("text") instanceof String text) {
                out.append(text);
            } else if (map.get("translate") instanceof String key) {
                out.append(map.get("fallback") instanceof String fallback ? fallback : key);
                if (map.get("with") instanceof List<?> with && !with.isEmpty()) {
                    out.append(" [");
                    for (int index = 0; index < with.size(); index++) {
                        if (index > 0) {
                            out.append(", ");
                        }
                        appendJson(with.get(index), out, depth + 1);
                    }
                    out.append(']');
                }
            }
            if (map.get("extra") instanceof List<?> extra) {
                extra.forEach(element -> appendJson(element, out, depth + 1));
            }
        } else {
            out.append(component);
        }
    }
}
