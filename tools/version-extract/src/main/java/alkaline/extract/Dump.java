package alkaline.extract;

import java.util.List;
import java.util.Map;

/**
 * The store's text form, for review and for hand-maintained sources: JSON in which every block (or other object
 * inside a list) sits on its own line and long name lists put one name per line, so a release-to-release
 * comparison of two dumps reads one line per changed block, packet or registry entry.
 */
final class Dump {
    private static final int INLINE_SCALARS = 8;

    private Dump() {
    }

    static String write(Object value) {
        StringBuilder out = new StringBuilder(1 << 20);
        pretty(out, value, 0);
        return out.append('\n').toString();
    }

    private static void pretty(StringBuilder out, Object value, int depth) {
        switch (value) {
            case Map<?, ?> map when !map.isEmpty() -> {
                out.append("{\n");
                int index = 0;
                for (Map.Entry<?, ?> entry : map.entrySet()) {
                    indent(out, depth + 1);
                    string(out, (String) entry.getKey());
                    out.append(": ");
                    pretty(out, entry.getValue(), depth + 1);
                    out.append(++index < map.size() ? ",\n" : "\n");
                }
                indent(out, depth);
                out.append('}');
            }
            case List<?> list when !list.isEmpty() && (list.getFirst() instanceof Map
                    || list.size() > INLINE_SCALARS && !(list.getFirst() instanceof List)) -> {
                out.append("[\n");
                for (int item = 0; item < list.size(); item++) {
                    indent(out, depth + 1);
                    inline(out, list.get(item));
                    out.append(item + 1 < list.size() ? ",\n" : "\n");
                }
                indent(out, depth);
                out.append(']');
            }
            default -> inline(out, value);
        }
    }

    static void inline(StringBuilder out, Object value) {
        switch (value) {
            case null -> out.append("null");
            case String text -> string(out, text);
            case Long number -> out.append(number);
            case Integer number -> out.append(number);
            case Double number -> out.append(number == Math.rint(number) && Math.abs(number) < 1e15
                    ? (long) (double) number + ".0" : Double.toString(number));
            case Boolean flag -> out.append(flag);
            case Map<?, ?> map -> {
                out.append('{');
                boolean first = true;
                for (Map.Entry<?, ?> entry : map.entrySet()) {
                    if (!first) {
                        out.append(", ");
                    }
                    first = false;
                    string(out, (String) entry.getKey());
                    out.append(": ");
                    inline(out, entry.getValue());
                }
                out.append('}');
            }
            case List<?> list -> {
                out.append('[');
                for (int item = 0; item < list.size(); item++) {
                    if (item > 0) {
                        out.append(", ");
                    }
                    inline(out, list.get(item));
                }
                out.append(']');
            }
            default -> throw new IllegalArgumentException("Unsupported value " + value.getClass());
        }
    }

    private static void indent(StringBuilder out, int depth) {
        out.append("  ".repeat(depth));
    }

    private static void string(StringBuilder out, String text) {
        out.append('"');
        for (int index = 0; index < text.length(); index++) {
            char c = text.charAt(index);
            switch (c) {
                case '"' -> out.append("\\\"");
                case '\\' -> out.append("\\\\");
                case '\n' -> out.append("\\n");
                default -> {
                    if (c < 0x20) {
                        out.append(String.format("\\u%04x", (int) c));
                    } else {
                        out.append(c);
                    }
                }
            }
        }
        out.append('"');
    }
}
