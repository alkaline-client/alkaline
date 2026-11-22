package alkaline.protocol.modern;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * The local player's attributes that movement reads, ported from 26.3 {@code AttributeInstance}: a base value
 * plus modifiers, summed as add-value, then add-multiplied-base, then multiplied by each add-multiplied-total, and
 * clamped to the attribute's range. The server replaces an attribute's base and modifiers with Update Attributes;
 * sprinting adds the client's own modifier, as vanilla's {@code LivingEntity.setSprinting} does.
 */
public final class ModernAttributes {
    public static final String MOVEMENT_SPEED = "movement_speed";
    public static final String JUMP_STRENGTH = "jump_strength";
    public static final String GRAVITY = "gravity";
    public static final String STEP_HEIGHT = "step_height";
    public static final String SNEAKING_SPEED = "sneaking_speed";
    public static final String MOVEMENT_EFFICIENCY = "movement_efficiency";
    public static final String FRICTION_MODIFIER = "friction_modifier";
    public static final String AIR_DRAG_MODIFIER = "air_drag_modifier";
    public static final String BOUNCINESS = "bounciness";
    public static final String WATER_MOVEMENT_EFFICIENCY = "water_movement_efficiency";

    /** The sprint modifier: +30 % of the total, keyed {@code minecraft:sprinting}. */
    static final String SPRINTING = "sprinting";
    /** An entity's size multiplier (26.3 {@code Attributes.SCALE}, 1.0 in 0.0625..16). */
    public static final String SCALE = "scale";

    /** A modifier as the server sends it; operation 0 add value, 1 add multiplied base, 2 add multiplied total. */
    public record Modifier(String id, double amount, int operation) {
    }

    /** One attribute of Update Attributes. */
    public record Snapshot(String attribute, double base, List<Modifier> modifiers) {
    }

    private record Range(double fallback, double min, double max) {
    }

    /**
     * 26.3 {@code Attributes} defaults and ranges for what movement reads, with the player's own base values
     * ({@code Player.createAttributes}: movement speed 0.1).
     */
    private static final Map<String, Range> RANGES = Map.of(
            MOVEMENT_SPEED, new Range(0.1F, 0.0, 1024.0),
            JUMP_STRENGTH, new Range(0.42F, 0.0, 32.0),
            GRAVITY, new Range(0.08, -1.0, 1.0),
            STEP_HEIGHT, new Range(0.6, 0.0, 10.0),
            SNEAKING_SPEED, new Range(0.3, 0.0, 1.0),
            MOVEMENT_EFFICIENCY, new Range(0.0, 0.0, 1.0),
            FRICTION_MODIFIER, new Range(1.0, 0.0, 2048.0),
            AIR_DRAG_MODIFIER, new Range(1.0, 0.0, 2048.0),
            BOUNCINESS, new Range(0.0, 0.0, 1.0),
            WATER_MOVEMENT_EFFICIENCY, new Range(0.0, 0.0, 1.0));

    private static final class Instance {
        double base;
        final Map<String, Modifier> modifiers = new HashMap<>();
        double value = Double.NaN;
    }

    private final Map<String, Instance> instances = new HashMap<>();

    public ModernAttributes() {
        RANGES.forEach((name, range) -> instances.computeIfAbsent(name, key -> new Instance()).base = range.fallback);
    }

    /** The attribute's current value. */
    public double value(String attribute) {
        Instance instance = instances.get(attribute);
        if (instance == null) {
            throw new IllegalArgumentException("Movement does not track the attribute " + attribute + ".");
        }
        if (Double.isNaN(instance.value)) {
            instance.value = calculate(attribute, instance);
        }
        return instance.value;
    }

    /** Update Attributes for the local player: each named attribute's base and modifiers are replaced. */
    public void apply(List<Snapshot> snapshots) {
        for (Snapshot snapshot : snapshots) {
            Instance instance = instances.get(snapshot.attribute());
            if (instance == null) {
                continue;  // not one movement reads
            }
            instance.base = snapshot.base();
            instance.modifiers.clear();
            for (Modifier modifier : snapshot.modifiers()) {
                instance.modifiers.put(modifier.id(), modifier);
            }
            instance.value = Double.NaN;
        }
    }

    void sprinting(boolean sprinting) {
        Instance speed = instances.get(MOVEMENT_SPEED);
        speed.modifiers.remove(SPRINTING);
        if (sprinting) {
            speed.modifiers.put(SPRINTING, new Modifier(SPRINTING, 0.3F, 2));
        }
        speed.value = Double.NaN;
    }

    /** The {@code scale} value one snapshot gives (another entity's box; movement does not track it). */
    static double scale(Snapshot snapshot) {
        Instance instance = new Instance();
        instance.base = snapshot.base();
        for (Modifier modifier : snapshot.modifiers()) {
            instance.modifiers.put(modifier.id(), modifier);
        }
        return compute(instance, 0.0625, 16.0);
    }

    private static double calculate(String attribute, Instance instance) {
        Range range = RANGES.get(attribute);
        return compute(instance, range.min, range.max);
    }

    /** AttributeInstance.calculateValue: additions, then multiplied-base, then multiplied-total, sanitized. */
    private static double compute(Instance instance, double min, double max) {
        List<Modifier> modifiers = new ArrayList<>(instance.modifiers.values());
        double base = instance.base;
        for (Modifier modifier : modifiers) {
            if (modifier.operation() == 0) {
                base += modifier.amount();
            }
        }
        double result = base;
        for (Modifier modifier : modifiers) {
            if (modifier.operation() == 1) {
                result += base * modifier.amount();
            }
        }
        for (Modifier modifier : modifiers) {
            if (modifier.operation() == 2) {
                result *= 1.0 + modifier.amount();
            }
        }
        return Double.isNaN(result) ? min : Math.clamp(result, min, max);
    }
}
