package alkaline.version;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Modern-family facts per global block state and per block, probed from the release's own server jar at
 * generation time (decision 0029). Per-state columns are written as a scalar when every state of a block agrees,
 * otherwise as one value per state; here they are always flat arrays indexed by global state id.
 */
public final class StateTable {
    /** State flags; the bundle lists their names in bit order and the loader maps names, not positions. */
    public enum StateFlag {
        CAN_OCCLUDE, SOLID_RENDER, PROPAGATES_SKYLIGHT, SHAPE_FOR_LIGHT_OCCLUSION, REPLACEABLE, SOLID, LIQUID, AIR,
        COLLISION_FULL_BLOCK, LARGE_COLLISION, EMISSIVE, LIGHT_PERMEABLE, IGNITED_BY_LAVA, REQUIRES_TOOL, HAS_OFFSET,
        /** Pushes players out and blocks their pose (26.3 on). */
        SUFFOCATING,
        /** The face fully supports what rests against it, by direction (26.3 on). */
        STURDY_DOWN, STURDY_UP, STURDY_NORTH, STURDY_SOUTH, STURDY_WEST, STURDY_EAST;

        final int bit = 1 << ordinal();

        static StateFlag of(String key) {
            return valueOf(key.toUpperCase(java.util.Locale.ROOT));
        }
    }

    /** A block's sound set: event names ({@code minecraft:} omitted), volume and pitch. */
    public record SoundType(String breakSound, String step, String place, String hit, String fall, float volume,
                            float pitch) {
    }

    public static final int OFFSET_NONE = 0;
    public static final int OFFSET_XZ = 1;
    public static final int OFFSET_XYZ = 2;

    private final byte[] light;
    private final byte[] dampening;
    private final int[] flags;
    private final char[] collision;
    private final char[] outline;
    private final char[] occlusion;
    private final byte[] renderShape;
    private final float[] destroyTime;
    private final char[] soundType;
    /** From 26.4: index into {@link #soundSets}, the state's {@code block_sound_set} registry entry. */
    private final char[] soundSet;
    private final byte[] fluid;
    private final byte[] fluidAmount;

    private final float[] friction;
    private final float[] speedFactor;
    private final float[] jumpFactor;
    private final float[] explosionResistance;
    private final float[] bounceRestitution;
    private final boolean[] dynamicShape;
    private final byte[] offsetType;
    private final float[] maxHorizontalOffset;
    private final float[] maxVerticalOffset;

    private final ShapeTable shapes = new ShapeTable();
    private final java.util.Map<Object, Integer> soundIds = new java.util.HashMap<>();
    private final List<String> renderShapes = new ArrayList<>();
    private final List<String> fluids = new ArrayList<>();
    private final List<SoundType> soundTypes = new ArrayList<>();
    private final List<String> soundSets = new ArrayList<>();
    private Map<String, SoundType> defaultSoundSets = Map.of();

    private StateTable(int states, int blocks) {
        light = new byte[states];
        dampening = new byte[states];
        flags = new int[states];
        collision = new char[states];
        outline = new char[states];
        occlusion = new char[states];
        renderShape = new byte[states];
        destroyTime = new float[states];
        soundType = new char[states];
        soundSet = new char[states];
        fluid = new byte[states];
        fluidAmount = new byte[states];
        friction = new float[blocks];
        speedFactor = new float[blocks];
        jumpFactor = new float[blocks];
        explosionResistance = new float[blocks];
        bounceRestitution = new float[blocks];
        dynamicShape = new boolean[blocks];
        offsetType = new byte[blocks];
        maxHorizontalOffset = new float[blocks];
        maxVerticalOffset = new float[blocks];
    }

    // ---- per state ---------------------------------------------------------------------------------------------

    public int light(int state) {
        return light[state];
    }

    /** Light the state absorbs, 0..15 (vanilla's light dampening). */
    public int dampening(int state) {
        return dampening[state];
    }

    public boolean has(int state, StateFlag flag) {
        return (flags[state] & flag.bit) != 0;
    }

    public int flags(int state) {
        return flags[state];
    }

    /** Shapes the shape columns index. */
    public ShapeTable shapes() {
        return shapes;
    }

    /** Collision shape index into {@link ShapeTable}, without the block's random offset. */
    public int collision(int state) {
        return collision[state];
    }

    /** Outline (selection) shape index, without the block's random offset. */
    public int outline(int state) {
        return outline[state];
    }

    /** Occlusion shape index, used for face culling and light occlusion. */
    public int occlusion(int state) {
        return occlusion[state];
    }

    /** Vanilla render shape name: {@code model} or {@code invisible}. */
    public String renderShape(int state) {
        return renderShapes.get(renderShape[state]);
    }

    /** Hardness; -1 for unbreakable. */
    public float destroyTime(int state) {
        return destroyTime[state];
    }

    /** The state's sound set object (releases through 26.3), or null where sounds are registry entries. */
    public SoundType soundType(int state) {
        return soundTypes.isEmpty() ? null : soundTypes.get(soundType[state]);
    }

    /**
     * The state's {@code block_sound_set} registry entry (26.4 on; {@code none} for silent blocks), or null for
     * releases that carry {@link #soundType(int)} instead. The entry's sounds arrive in the server's registry data
     * and fall back to {@link #defaultSoundSet(String)}.
     */
    public String soundSet(int state) {
        return soundSets.isEmpty() ? null : soundSets.get(soundSet[state]);
    }

    /**
     * Vanilla default sounds for a 26.4+ {@code block_sound_set} registry entry, extracted from the release's
     * built-in data pack, or null when absent.
     */
    public SoundType defaultSoundSet(String name) {
        return name == null ? null : defaultSoundSets.get(name);
    }

    /** Fluid name ({@code empty}, {@code water}, {@code flowing_water}, {@code lava}, {@code flowing_lava}). */
    public String fluid(int state) {
        return fluids.get(fluid[state]);
    }

    /** Fluid amount, 0..8 (8 for a source or a falling column). */
    public int fluidAmount(int state) {
        return fluidAmount[state];
    }

    // ---- per block ---------------------------------------------------------------------------------------------

    public float friction(int block) {
        return friction[block];
    }

    public float speedFactor(int block) {
        return speedFactor[block];
    }

    public float jumpFactor(int block) {
        return jumpFactor[block];
    }

    public float explosionResistance(int block) {
        return explosionResistance[block];
    }

    /** How much vertical speed a landing keeps (slime blocks, beds); 0 for most blocks and for stores written before the probe recorded it. */
    public float bounceRestitution(int block) {
        return bounceRestitution[block];
    }

    /** The block's shape can change without a state change (moving pistons, scaffolding). */
    public boolean dynamicShape(int block) {
        return dynamicShape[block];
    }

    /** {@link #OFFSET_NONE}, {@link #OFFSET_XZ} or {@link #OFFSET_XYZ}. */
    public int offsetType(int block) {
        return offsetType[block];
    }

    public float maxHorizontalOffset(int block) {
        return maxHorizontalOffset[block];
    }

    public float maxVerticalOffset(int block) {
        return maxVerticalOffset[block];
    }

    // ---- version tree --------------------------------------------------------------------------------------------

    /** Keys a modern block entry may carry for this table. */
    static final List<String> KEYS = List.of("light", "dampening", "stateFlags", "collision", "outline",
            "occlusion", "renderShape", "destroyTime", "soundType", "soundSet", "fluid", "fluidAmount", "friction",
            "speedFactor", "jumpFactor", "explosionResistance", "bounceRestitution", "dynamicShape", "offsetFunction");

    /**
     * Reads the per-state columns of every modern block entry. A column is either one value for all of the
     * block's states or {@code {"each": [one value per state]}}. Shapes ({@code collision}, {@code outline},
     * {@code occlusion}) and {@code soundType} are written inline and interned here.
     */
    static StateTable fromJson(Map<String, Object> top, List<?> entries, int[] entryIds, int states,
                               int[] firstState, int[] stateCount) {
        StateTable table = new StateTable(states, firstState.length);
        int[] flagBits = flagBits(Bundle.list(top, "stateFlags"));
        for (int entry = 0; entry < entries.size(); entry++) {
            Map<String, Object> block = Bundle.object(entries.get(entry), "block");
            int id = entryIds[entry];
            int first = firstState[id];
            int count = stateCount[id];
            String at = "block " + Bundle.string(block, "name");
            List<?> values = column(block, "light", count, at);
            for (int i = 0; i < count; i++) {
                table.light[first + i] = (byte) check(integer(values.get(i)), 0, 15, at, "light");
            }
            values = column(block, "dampening", count, at);
            for (int i = 0; i < count; i++) {
                table.dampening[first + i] = (byte) check(integer(values.get(i)), 0, 15, at, "dampening");
            }
            values = column(block, "stateFlags", count, at);
            for (int i = 0; i < count; i++) {
                table.flags[first + i] = remap(integer(values.get(i)), flagBits);
            }
            values = column(block, "collision", count, at);
            for (int i = 0; i < count; i++) {
                table.collision[first + i] = (char) table.shapes.intern(values.get(i));
            }
            values = column(block, "outline", count, at);
            for (int i = 0; i < count; i++) {
                table.outline[first + i] = (char) table.shapes.intern(values.get(i));
            }
            values = column(block, "occlusion", count, at);
            for (int i = 0; i < count; i++) {
                table.occlusion[first + i] = (char) table.shapes.intern(values.get(i));
            }
            names(column(block, "renderShape", count, at), table.renderShape, table.renderShapes, first);
            names(column(block, "fluid", count, at), table.fluid, table.fluids, first);
            values = column(block, "fluidAmount", count, at);
            for (int i = 0; i < count; i++) {
                table.fluidAmount[first + i] = (byte) check(integer(values.get(i)), 0, 8, at, "fluidAmount");
            }
            if (block.containsKey("soundSet")) {
                values = column(block, "soundSet", count, at);
                for (int i = 0; i < count; i++) {
                    table.soundSet[first + i] = (char) index(table.soundSets, (String) values.get(i));
                }
            } else {
                values = column(block, "soundType", count, at);
                for (int i = 0; i < count; i++) {
                    table.soundType[first + i] = (char) table.sound(values.get(i));
                }
            }
            values = column(block, "destroyTime", count, at);
            for (int i = 0; i < count; i++) {
                table.destroyTime[first + i] = number(values.get(i));
            }
            table.friction[id] = number(required(block, "friction", at));
            table.speedFactor[id] = number(required(block, "speedFactor", at));
            table.jumpFactor[id] = number(required(block, "jumpFactor", at));
            table.explosionResistance[id] = number(required(block, "explosionResistance", at));
            if (block.containsKey("bounceRestitution")) {
                table.bounceRestitution[id] = number(block.get("bounceRestitution"));
            }
            table.dynamicShape[id] = Boolean.TRUE.equals(block.get("dynamicShape"));
            if (block.get("offsetFunction") instanceof Map<?, ?>) {
                Map<String, Object> offset = Bundle.object(block.get("offsetFunction"), "offsetFunction");
                table.offsetType[id] = switch (Bundle.string(offset, "type")) {
                    case "xz" -> OFFSET_XZ;
                    case "xyz" -> OFFSET_XYZ;
                    default -> throw new IllegalArgumentException(at + ": unknown offset type.");
                };
                table.maxHorizontalOffset[id] = number(offset.get("maxHorizontal"));
                table.maxVerticalOffset[id] = number(offset.get("maxVertical"));
            }
        }
        if (top.get("soundSets") instanceof Map<?, ?> rawSets && !rawSets.isEmpty()) {
            Map<String, SoundType> defaults = new java.util.HashMap<>(rawSets.size() * 2);
            for (Map.Entry<?, ?> entry : rawSets.entrySet()) {
                Map<String, Object> sound = Bundle.object(entry.getValue(), "sound set");
                defaults.put(((String) entry.getKey()).intern(), new SoundType(
                        Bundle.string(sound, "break"), Bundle.string(sound, "step"),
                        Bundle.string(sound, "place"), Bundle.string(sound, "hit"), Bundle.string(sound, "fall"),
                        number(sound.get("volume")), number(sound.get("pitch"))));
            }
            table.defaultSoundSets = Map.copyOf(defaults);
        }
        return table;
    }

    /** The column's value for each of the block's states. */
    private static List<?> column(Map<String, Object> block, String key, int count, String at) {
        Object value = required(block, key, at);
        if (value instanceof Map<?, ?> map && map.containsKey("each")) {
            if (map.size() != 1 || !(map.get("each") instanceof List<?> each) || each.size() != count) {
                throw new IllegalArgumentException(at + ": '" + key + "' must list one value for each of its "
                        + count + " states.");
            }
            return each;
        }
        return java.util.Collections.nCopies(count, value);
    }

    private int sound(Object value) {
        Integer known = soundIds.get(value);
        if (known != null) {
            return known;
        }
        Map<String, Object> sound = Bundle.object(value, "sound type");
        soundTypes.add(new SoundType(Bundle.string(sound, "break"), Bundle.string(sound, "step"),
                Bundle.string(sound, "place"), Bundle.string(sound, "hit"), Bundle.string(sound, "fall"),
                number(sound.get("volume")), number(sound.get("pitch"))));
        int id = soundTypes.size() - 1;
        soundIds.put(value, id);
        return id;
    }

    private static void names(List<?> values, byte[] target, List<String> names, int first) {
        for (int i = 0; i < values.size(); i++) {
            target[first + i] = (byte) index(names, (String) values.get(i));
        }
    }

    private static int index(List<String> names, String text) {
        int index = names.indexOf(text);
        if (index < 0) {
            index = names.size();
            names.add(text.intern());
        }
        return index;
    }

    /** Maps the tree's bit positions to {@link StateFlag} bits; unknown names fail. */
    private static int[] flagBits(List<?> names) {
        int[] bits = new int[names.size()];
        for (int index = 0; index < bits.length; index++) {
            bits[index] = StateFlag.of((String) names.get(index)).bit;
        }
        return bits;
    }

    private static int remap(int treeBits, int[] flagBits) {
        if (treeBits >>> flagBits.length != 0) {
            throw new IllegalArgumentException("State flags set a bit the tree does not name.");
        }
        int value = 0;
        for (int bit = 0; bit < flagBits.length; bit++) {
            if ((treeBits & 1 << bit) != 0) {
                value |= flagBits[bit];
            }
        }
        return value;
    }

    private static Object required(Map<String, Object> block, String key, String at) {
        Object value = block.get(key);
        if (value == null) {
            throw new IllegalArgumentException(at + " lacks '" + key + "'.");
        }
        return value;
    }

    private static int integer(Object value) {
        if (!(value instanceof Long number)) {
            throw new IllegalArgumentException("Expected an integer, found " + value + ".");
        }
        return Math.toIntExact(number);
    }

    private static int check(int value, int min, int max, String at, String key) {
        if (value < min || value > max) {
            throw new IllegalArgumentException(at + ": '" + key + "' value " + value + " is out of range.");
        }
        return value;
    }

    private static float number(Object value) {
        if (value instanceof Long whole) {
            return whole;
        }
        if (value instanceof Double real) {
            return (float) (double) real;
        }
        throw new IllegalArgumentException("Expected a number, found " + value + ".");
    }
}
