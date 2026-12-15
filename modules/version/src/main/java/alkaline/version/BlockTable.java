package alkaline.version;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

/**
 * A version's blocks, indexed by block id, as resolved primitive arrays. Hot paths read these arrays (or tables
 * the renderer derives from them once); the JSON maps are discarded after loading.
 *
 * <p>The string-valued columns ({@code material}, {@code render}, {@code layer}, {@code tint}, {@code sides}) are
 * family vocabulary: the renderer maps them to its own enums when it builds its palette. A block that omits a
 * column takes the column's default.
 */
public final class BlockTable {
    /** Per-block boolean properties, stored as bits of {@link #flags(int)}. */
    public enum Flag {
        OPAQUE_CUBE, FULL_CUBE, TRANSLUCENT, NEIGHBOR_BRIGHTNESS, FLAMMABLE, POWER_SOURCE,
        STAIRS, HALF_SLAB, FENCE, FENCE_GATE, DOOR, PANE, LIQUID;

        final long bit = 1L << ordinal();

        public String key() {
            return name().toLowerCase(java.util.Locale.ROOT);
        }
    }

    private final String[] name;
    private final String[] material;
    private final String[] render;
    private final String[] layer;
    private final String[] tint;
    private final String[] sides;
    private final byte[] light;
    private final short[] opacity;
    private final byte[] offset;
    private final long[] flags;
    /** Modern family: first and default global state id per block, and its properties ({@code [name, values..]}). */
    private final int[] firstState;
    private final int[] defaultState;
    private final String[][][] properties;
    /** Modern family: global state id to block id; empty for the legacy family ({@code id << 4 | meta}). */
    private char[] stateBlock = new char[0];
    /** Modern family: probed per-state facts; null for the legacy family. */
    private StateTable states;

    private BlockTable(int count) {
        name = new String[count];
        material = new String[count];
        render = new String[count];
        layer = new String[count];
        tint = new String[count];
        sides = new String[count];
        light = new byte[count];
        opacity = new short[count];
        offset = new byte[count];
        flags = new long[count];
        firstState = new int[count];
        defaultState = new int[count];
        properties = new String[count][][];
    }

    /** Modern family: per-state light, shapes, flags and per-block physics; null for the legacy family. */
    public StateTable states() {
        return states;
    }

    /** Number of global block states (modern family); 0 for the legacy family. */
    public int stateCount() {
        return stateBlock.length;
    }

    /** Block id of a global state (modern family). */
    public int blockOfState(int state) {
        return stateBlock[state];
    }

    public int firstState(int id) {
        return firstState[id];
    }

    public int defaultState(int id) {
        return defaultState[id];
    }

    /**
     * The block's state properties in id order (modern family): each entry is {@code [name, value0, value1..]}.
     * State ids enumerate the combinations with the last property varying fastest. Never null.
     */
    public String[][] properties(int id) {
        String[][] value = properties[id];
        return value == null ? NO_PROPERTIES : value;
    }

    /** Global state id of the block's state with these value indexes, one per {@link #properties(int)} entry. */
    public int state(int id, int... valueIndexes) {
        String[][] props = properties(id);
        if (valueIndexes.length != props.length) {
            throw new IllegalArgumentException("Block " + name[id] + " has " + props.length + " properties.");
        }
        int offset = 0;
        for (int index = 0; index < props.length; index++) {
            int values = props[index].length - 1;
            if (valueIndexes[index] < 0 || valueIndexes[index] >= values) {
                throw new IllegalArgumentException("Value index out of range for " + props[index][0] + ".");
            }
            offset = offset * values + valueIndexes[index];
        }
        return firstState[id] + offset;
    }

    /** Index of {@code value} of the state's property {@code property}, or -1 if the block has no such property. */
    public int value(int state, String property) {
        int id = stateBlock[state];
        String[][] props = properties(id);
        int offset = state - firstState[id];
        for (int index = props.length - 1; index >= 0; index--) {
            int values = props[index].length - 1;
            if (props[index][0].equals(property)) {
                return offset % values;
            }
            offset /= values;
        }
        return -1;
    }

    private static final String[][] NO_PROPERTIES = new String[0][];

    /** Number of id slots (the highest id plus one, or the family's fixed range). */
    public int count() {
        return name.length;
    }

    public boolean known(int id) {
        return id >= 0 && id < name.length && name[id] != null;
    }

    /** Registry name without {@code minecraft:}, or null for an unused id. */
    public String name(int id) {
        return name[id];
    }

    public String material(int id) {
        return material[id];
    }

    public String render(int id) {
        return render[id];
    }

    public String layer(int id) {
        return layer[id];
    }

    public String tint(int id) {
        return tint[id];
    }

    public String sides(int id) {
        return sides[id];
    }

    public int light(int id) {
        return light[id];
    }

    public int opacity(int id) {
        return opacity[id];
    }

    public int offset(int id) {
        return offset[id];
    }

    public long flags(int id) {
        return flags[id];
    }

    public boolean has(int id, Flag flag) {
        return (flags[id] & flag.bit) != 0;
    }

    // ---- JSON ------------------------------------------------------------------------------------------------

    private static final String DEFAULT_RENDER = "model";
    private static final String DEFAULT_LAYER = "solid";
    private static final String DEFAULT_TINT = "none";
    private static final String DEFAULT_SIDES = "default";

    /**
     * Reads {@code {"count": n, "blocks": [{"id": .., "name": .., ...}, ...]}}, plus {@code "states": total} and
     * per-block {@code firstState}, {@code defaultState} and {@code properties} for the modern family. Unknown
     * keys and flags are errors, so a typo in hand-maintained data fails loudly instead of silently taking a
     * default.
     */
    static BlockTable fromJson(Object root) {
        Map<String, Object> top = Bundle.object(root, "blocks");
        int count = Bundle.integer(top, "count");
        int states = Bundle.integer(top, "states", 0);
        boolean modern = states > 0;
        BlockTable table = new BlockTable(count);
        List<?> entries = Bundle.list(top, "blocks");
        int[] entryIds = new int[entries.size()];
        int position = 0;
        for (Object entry : entries) {
            Map<String, Object> block = Bundle.object(entry, "block");
            // Modern entries are dense and carry no id (it is their position); legacy ids are sparse.
            int id = block.containsKey("id") ? Bundle.integer(block, "id") : position;
            entryIds[position++] = id;
            if (id < 0 || id >= count || table.name[id] != null) {
                throw new IllegalArgumentException("Block id " + id + " is out of range or repeated.");
            }
            for (String key : block.keySet()) {
                if (!KEYS.contains(key) && !(modern && StateTable.KEYS.contains(key))) {
                    throw new IllegalArgumentException("Block " + id + " has unknown key '" + key + "'.");
                }
            }
            table.name[id] = Bundle.string(block, "name").intern();
            table.material[id] = optional(block, "material", null);
            table.render[id] = optional(block, "render", DEFAULT_RENDER);
            table.layer[id] = optional(block, "layer", DEFAULT_LAYER);
            table.tint[id] = optional(block, "tint", DEFAULT_TINT);
            table.sides[id] = optional(block, "sides", DEFAULT_SIDES);
            if (!modern) {
                table.light[id] = (byte) Bundle.integer(block, "light", 0);
            }
            table.opacity[id] = (short) Bundle.integer(block, "opacity", 0);
            table.offset[id] = (byte) Bundle.integer(block, "offset", 0);
            long bits = 0;
            if (block.containsKey("flags")) {
                for (Object flag : Bundle.list(block, "flags")) {
                    bits |= flag((String) flag).bit;
                }
            }
            table.flags[id] = bits;
            // The default state's offset in the block's range; made absolute once ranges are known.
            table.defaultState[id] = Bundle.integer(block, "default", 0);
            if (block.containsKey("properties")) {
                List<?> props = Bundle.list(block, "properties");
                String[][] resolved = new String[props.size()][];
                for (int index = 0; index < resolved.length; index++) {
                    List<?> values = (List<?>) props.get(index);
                    if (values.size() < 3) {
                        throw new IllegalArgumentException("Block " + id + " has a property with fewer than 2 values.");
                    }
                    resolved[index] = new String[values.size()];
                    for (int value = 0; value < values.size(); value++) {
                        resolved[index][value] = ((String) values.get(value)).intern();
                    }
                }
                table.properties[id] = resolved;
            }
        }
        if (modern) {
            int next = 0;
            for (int id = 0; id < count; id++) {
                if (table.name[id] == null) {
                    throw new IllegalArgumentException("Modern block ids must be dense; " + id + " is missing.");
                }
                table.firstState[id] = next;
                table.defaultState[id] += next;
                int stateCount = 1;
                for (String[] property : table.properties(id)) {
                    stateCount *= property.length - 1;
                }
                next += stateCount;
            }
            table.stateBlock = table.resolveStates(states);
            if (top.containsKey("stateFlags")) {
                int[] stateCount = new int[count];
                for (int id = 0; id < count; id++) {
                    stateCount[id] = id + 1 < count ? table.firstState[id + 1] - table.firstState[id]
                            : states - table.firstState[id];
                }
                table.states = StateTable.fromJson(top, entries, entryIds, states, table.firstState, stateCount);
            }
        }
        return table;
    }

    /** Checks that blocks tile the state range in id order without gaps and builds the state-to-block index. */
    private char[] resolveStates(int states) {
        if (states > 1 << 16) {
            throw new IllegalArgumentException(states + " states do not fit 16-bit cells.");
        }
        char[] index = new char[states];
        int next = 0;
        for (int id = 0; id < name.length; id++) {
            if (name[id] == null) {
                throw new IllegalArgumentException("Modern block ids must be dense; " + id + " is missing.");
            }
            if (firstState[id] != next) {
                throw new IllegalArgumentException("Block " + name[id] + " starts at state " + firstState[id]
                        + ", expected " + next + ".");
            }
            int count = 1;
            for (String[] property : properties(id)) {
                count *= property.length - 1;
            }
            if (defaultState[id] < next || defaultState[id] >= next + count) {
                throw new IllegalArgumentException("Block " + name[id] + "'s default state is outside its range.");
            }
            java.util.Arrays.fill(index, next, next + count, (char) id);
            next += count;
        }
        if (next != states) {
            throw new IllegalArgumentException("Blocks cover " + next + " states, the file declares " + states + ".");
        }
        return index;
    }

    /** Writes the table in the form {@link #fromJson} reads, omitting defaults. */
    public static Map<String, Object> toJson(int count, List<Map<String, Object>> blocks) {
        Map<String, Object> top = new java.util.LinkedHashMap<>();
        top.put("count", (long) count);
        top.put("blocks", blocks);
        return top;
    }

    /** One block's JSON object with defaults omitted; used by exporters and generators. */
    public static Map<String, Object> block(int id, String name, String material, String render, String layer,
                                            String tint, String sides, int light, int opacity, int offset,
                                            List<Flag> flags) {
        Map<String, Object> block = new java.util.LinkedHashMap<>();
        block.put("id", (long) id);
        block.put("name", name);
        if (material != null) {
            block.put("material", material);
        }
        putUnlessDefault(block, "render", render, DEFAULT_RENDER);
        putUnlessDefault(block, "layer", layer, DEFAULT_LAYER);
        putUnlessDefault(block, "tint", tint, DEFAULT_TINT);
        putUnlessDefault(block, "sides", sides, DEFAULT_SIDES);
        if (light != 0) {
            block.put("light", (long) light);
        }
        if (opacity != 0) {
            block.put("opacity", (long) opacity);
        }
        if (offset != 0) {
            block.put("offset", (long) offset);
        }
        if (!flags.isEmpty()) {
            List<Object> keys = new ArrayList<>(flags.size());
            for (Flag flag : flags) {
                keys.add(flag.key());
            }
            block.put("flags", keys);
        }
        return block;
    }

    private static final List<String> KEYS = Arrays.asList(
            "id", "name", "material", "render", "layer", "tint", "sides", "light", "opacity", "offset", "flags",
            "default", "properties");

    private static void putUnlessDefault(Map<String, Object> block, String key, String value, String fallback) {
        if (!fallback.equals(value)) {
            block.put(key, value);
        }
    }

    private static String optional(Map<String, Object> block, String key, String fallback) {
        Object value = block.get(key);
        if (value == null) {
            return fallback;
        }
        if (!(value instanceof String text)) {
            throw new IllegalArgumentException("'" + key + "' must be a string.");
        }
        return text.intern();
    }

    private static Flag flag(String key) {
        for (Flag flag : Flag.values()) {
            if (flag.key().equals(key)) {
                return flag;
            }
        }
        throw new IllegalArgumentException("Unknown block flag '" + key + "'.");
    }
}
