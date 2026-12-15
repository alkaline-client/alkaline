package alkaline.version;

import java.util.Map;

/**
 * Entity types' size, tracking and hit facts by {@code entity_type} network id, from the release probe (decision
 * 0029).
 */
public final class EntityTable {
    /** How a client moves an entity between server updates. */
    public enum Interpolation {
        /** Snaps to each update (most non-living entities). */
        NONE,
        /** Moves a third of the way per tick for three ticks (boats, minecarts). */
        LINEAR,
        /** Follows the update's path over the type's update interval (living entities). */
        STEPPED
    }

    /**
     * One entity type. {@code pickable} and {@code attackable} are null where the answer depends on the entity's
     * state (an armor stand's marker flag): such a type is pickable when it is living.
     */
    public record Facts(String name, float width, float height, float eyeHeight, boolean fixed, String category,
                        int updateInterval, int trackingRange, boolean living, Interpolation interpolation,
                        boolean hurtClient, Boolean pickable, Boolean attackable) {
        /** Whether a client's crosshair can land on the entity (vanilla's {@code isPickable} for this type). */
        public boolean crosshairPickable() {
            return pickable != null ? pickable : living;
        }
    }

    private static final EntityTable EMPTY = new EntityTable(new Facts[0]);

    private final Facts[] facts;

    private EntityTable(Facts[] facts) {
        this.facts = facts;
    }

    public static EntityTable empty() {
        return EMPTY;
    }

    /** Builds the table from the version tree's {@code entities} against the {@code entity_type} registry. */
    static EntityTable fromJson(Object tree, Registries.Registry types) {
        Map<String, Object> entities = Bundle.object(tree, "entities");
        Facts[] facts = new Facts[types.size()];
        for (Map.Entry<String, Object> entry : entities.entrySet()) {
            int id = types.id(entry.getKey());
            if (id < 0) {
                throw new IllegalArgumentException("entities names unknown type " + entry.getKey() + ".");
            }
            Map<String, Object> e = Bundle.object(entry.getValue(), entry.getKey());
            facts[id] = new Facts(entry.getKey(), (float) ItemTable.number(e, "width"),
                    (float) ItemTable.number(e, "height"), (float) ItemTable.number(e, "eyeHeight"),
                    Boolean.TRUE.equals(e.get("fixed")), Bundle.string(e, "category"),
                    Bundle.integer(e, "updateInterval"), Bundle.integer(e, "trackingRange"), ItemTable.bool(e, "living"),
                    Interpolation.valueOf(Bundle.string(e, "interpolation").toUpperCase(java.util.Locale.ROOT)),
                    ItemTable.bool(e, "hurtClient"), state(e.get("pickable")), state(e.get("attackable")));
        }
        for (int id = 0; id < facts.length; id++) {
            if (facts[id] == null) {
                throw new IllegalArgumentException("entities lacks type " + types.name(id) + ".");
            }
        }
        return new EntityTable(facts);
    }

    /** The type's facts, or null for an id this release does not have. */
    public Facts facts(int type) {
        return type >= 0 && type < facts.length ? facts[type] : null;
    }

    private static Boolean state(Object value) {
        return value instanceof Boolean known ? known : null;  // "dynamic"
    }
}
