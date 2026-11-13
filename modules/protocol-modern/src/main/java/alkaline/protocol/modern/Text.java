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
