package alkaline.version;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Items' default components that combat and item use read, by item network id (decision 0029). The release probe
 * writes every value explicitly, so nothing here knows a codec default. A server may patch an item stack's
 * components; these are the item's own defaults, which the patch overrides.
 */
public final class ItemTable {
    /** An attribute modifier an item grants while in {@code slot} ({@code mainhand}, {@code any}, ...). */
    public record Modifier(String attribute, double amount, String operation, String slot) {
    }

    /** {@code use_effects}: whether the user may sprint and how much of its movement input remains. */
    public record UseEffects(boolean canSprint, float speedMultiplier) {
    }

    /** {@code weapon}: durability per hit and how long a hit disables a blocking shield. */
    public record Weapon(int itemDamagePerAttack, float disableBlockingSeconds) {
    }

    /** {@code blocks_attacks}: blocking starts this long into use; a disabling hit's cooldown is scaled. */
    public record BlocksAttacks(float blockDelaySeconds, float disableCooldownScale) {
    }

    /** {@code piercing_weapon}: a jab that hits every entity along the view (the spear). */
    public record PiercingWeapon(boolean dealsKnockback, boolean dismounts) {
    }

    /** One {@code kinetic_weapon} condition; null in {@link KineticWeapon} where the item has none. */
    public record Condition(int maxDurationTicks, float minSpeed, float minRelativeSpeed) {
    }

    /** {@code kinetic_weapon}: a held charge that hits what it runs into (the spear's charge). */
    public record KineticWeapon(int contactCooldownTicks, int delayTicks, float forwardMovement,
                                float damageMultiplier, Condition dismount, Condition knockback, Condition damage) {
    }

    /** {@code attack_range}: reach limits and the hitbox margin for this item's attacks. */
    public record AttackRange(float minReach, float maxReach, float minCreativeReach, float maxCreativeReach,
                              float hitboxMargin, float mobFactor) {
    }

    /** A swing: {@code none}, {@code whack} or {@code stab}, over {@code duration} ticks. */
    public record Swing(String type, int duration) {
    }

    /** {@code use_cooldown}: seconds, and the cooldown group (null: the item's own). */
    public record UseCooldown(float seconds, String group) {
    }

    /** One {@code tool} component rule: either a block {@code tag} or direct {@code blocks} list, with optional speed/drop override. */
    public record ToolRule(String tag, List<String> blocks, Float speed, Boolean correctForDrops) {
    }

    /** {@code tool}: default mining speed plus ordered matching rules. */
    public record Tool(float defaultMiningSpeed, List<ToolRule> rules) {
    }

    /**
     * One item's facts. Component fields are null where the item lacks the component; {@code useAnimation} is
     * {@code none} and {@code useDuration} 0 for an item that cannot be used, -1 where the user decides it.
     */
    public record Facts(List<Modifier> modifiers, String useAnimation, int useDuration, UseEffects useEffects,
                        Weapon weapon, BlocksAttacks blocksAttacks, PiercingWeapon piercingWeapon,
                        KineticWeapon kineticWeapon, AttackRange attackRange, Swing attackAnimation,
                        Swing interactAnimation, float minimumAttackCharge, UseCooldown useCooldown, boolean glider,
                        String equipSlot, Tool tool, int maxDamage) {
        /** Sum of the {@code add_value} modifiers to {@code attribute} for the main hand. */
        public double mainHandAddition(String attribute) {
            double sum = 0.0;
            for (Modifier modifier : modifiers) {
                if (modifier.attribute.equals(attribute) && modifier.operation.equals("add_value")
                        && (modifier.slot.equals("mainhand") || modifier.slot.equals("hand")
                        || modifier.slot.equals("any"))) {
                    sum += modifier.amount;
                }
            }
            return sum;
        }
    }

    /** A release without item data (the legacy family): no item has facts, and swings are {@code none}. */
    private static final ItemTable EMPTY = new ItemTable(new Facts[0], new Facts(List.of(), "none", 0, null, null,
            null, null, null, null, new Swing("none", 0), new Swing("none", 0), 0.0F, null, false, null, null, 0));

    private final Facts[] facts;
    private final Facts none;

    private ItemTable(Facts[] facts, Facts none) {
        this.facts = facts;
        this.none = none;
    }

    public static ItemTable empty() {
        return EMPTY;
    }

    /** Builds the table from the version tree's {@code items} against the {@code item} registry's id order. */
    static ItemTable fromJson(Object tree, Registries.Registry itemRegistry) {
        Map<String, Object> items = Bundle.object(tree, "items");
        Swing defaultSwing = swing(items.get("defaultSwing"));
        Facts none = new Facts(List.of(), "none", 0, null, null, null, null, null, null, defaultSwing, defaultSwing,
                0.0F, null, false, null, null, 0);
        Facts[] facts = new Facts[itemRegistry.size()];
        java.util.Arrays.fill(facts, none);
        for (Map.Entry<String, Object> entry : Bundle.object(items.get("entries"), "items.entries").entrySet()) {
            int id = itemRegistry.id(entry.getKey());
            if (id < 0) {
                throw new IllegalArgumentException("items names unknown item " + entry.getKey() + ".");
            }
            facts[id] = facts(Bundle.object(entry.getValue(), entry.getKey()), defaultSwing);
        }
        return new ItemTable(facts, none);
    }

    /** The item's facts; an id outside the table has none. */
    public Facts facts(int item) {
        return item >= 0 && item < facts.length ? facts[item] : none;
    }

    private static Facts facts(Map<String, Object> entry, Swing defaultSwing) {
        List<Modifier> modifiers = new ArrayList<>();
        if (entry.get("attributes") instanceof List<?> list) {
            for (Object raw : list) {
                Map<String, Object> m = Bundle.object(raw, "attribute modifier");
                modifiers.add(new Modifier(Bundle.string(m, "attribute"), number(m, "amount"),
                        Bundle.string(m, "operation"), Bundle.string(m, "slot")));
            }
        }
        Map<String, Object> effects = optional(entry, "useEffects");
        Map<String, Object> weapon = optional(entry, "weapon");
        Map<String, Object> blocks = optional(entry, "blocksAttacks");
        Map<String, Object> piercing = optional(entry, "piercingWeapon");
        Map<String, Object> kinetic = optional(entry, "kineticWeapon");
        Map<String, Object> range = optional(entry, "attackRange");
        Map<String, Object> cooldown = optional(entry, "useCooldown");
        return new Facts(List.copyOf(modifiers),
                entry.get("useAnimation") instanceof String animation ? animation : "none",
                Bundle.integer(entry, "useDuration", 0),
                effects == null ? null : new UseEffects(bool(effects, "canSprint"),
                        (float) number(effects, "speedMultiplier")),
                weapon == null ? null : new Weapon(Bundle.integer(weapon, "itemDamagePerAttack"),
                        (float) number(weapon, "disableBlockingSeconds")),
                blocks == null ? null : new BlocksAttacks((float) number(blocks, "blockDelaySeconds"),
                        (float) number(blocks, "disableCooldownScale")),
                piercing == null ? null : new PiercingWeapon(bool(piercing, "dealsKnockback"),
                        bool(piercing, "dismounts")),
                kinetic == null ? null : new KineticWeapon(Bundle.integer(kinetic, "contactCooldownTicks"),
                        Bundle.integer(kinetic, "delayTicks"), (float) number(kinetic, "forwardMovement"),
                        (float) number(kinetic, "damageMultiplier"), condition(kinetic, "dismount"),
                        condition(kinetic, "knockback"), condition(kinetic, "damage")),
                range == null ? null : new AttackRange((float) number(range, "minReach"),
                        (float) number(range, "maxReach"), (float) number(range, "minCreativeReach"),
                        (float) number(range, "maxCreativeReach"), (float) number(range, "hitboxMargin"),
                        (float) number(range, "mobFactor")),
                entry.containsKey("attackAnimation") ? swing(entry.get("attackAnimation")) : defaultSwing,
                entry.containsKey("interactAnimation") ? swing(entry.get("interactAnimation")) : defaultSwing,
                entry.containsKey("minimumAttackCharge") ? (float) number(entry, "minimumAttackCharge") : 0.0F,
                cooldown == null ? null : new UseCooldown((float) number(cooldown, "seconds"),
                        cooldown.get("group") instanceof String group ? group : null),
                Boolean.TRUE.equals(entry.get("glider")),
                entry.get("equipSlot") instanceof String slot ? slot : null,
                tool(optional(entry, "tool")),
                Bundle.integer(entry, "maxDamage", 0));
    }

    private static Tool tool(Map<String, Object> tool) {
        if (tool == null) {
            return null;
        }
        List<ToolRule> rules = new ArrayList<>();
        if (tool.get("rules") instanceof List<?> list) {
            for (Object raw : list) {
                Map<String, Object> r = Bundle.object(raw, "tool rule");
                String tag = r.get("tag") instanceof String t ? t : null;
                List<String> blocks = List.of();
                if (r.get("blocks") instanceof List<?> blockList) {
                    List<String> names = new ArrayList<>(blockList.size());
                    for (Object b : blockList) {
                        if (b instanceof String name) {
                            names.add(name);
                        }
                    }
                    blocks = List.copyOf(names);
                }
                Float speed = r.containsKey("speed") ? (float) number(r, "speed") : null;
                Boolean correct = r.get("correctForDrops") instanceof Boolean b ? b : null;
                rules.add(new ToolRule(tag, blocks, speed, correct));
            }
        }
        return new Tool((float) number(tool, "defaultMiningSpeed"), List.copyOf(rules));
    }

    private static Condition condition(Map<String, Object> kinetic, String key) {
        Map<String, Object> c = optional(kinetic, key);
        return c == null ? null : new Condition(Bundle.integer(c, "maxDurationTicks"), (float) number(c, "minSpeed"),
                (float) number(c, "minRelativeSpeed"));
    }

    private static Swing swing(Object raw) {
        Map<String, Object> s = Bundle.object(raw, "swing animation");
        return new Swing(Bundle.string(s, "type"), Bundle.integer(s, "duration"));
    }

    private static Map<String, Object> optional(Map<String, Object> entry, String key) {
        return entry.containsKey(key) ? Bundle.object(entry.get(key), key) : null;
    }

    static double number(Map<String, Object> object, String key) {
        if (!(object.get(key) instanceof Number number)) {
            throw new IllegalArgumentException("'" + key + "' must be a number.");
        }
        return number.doubleValue();
    }

    static boolean bool(Map<String, Object> object, String key) {
        if (!(object.get(key) instanceof Boolean value)) {
            throw new IllegalArgumentException("'" + key + "' must be true or false.");
        }
        return value;
    }
}
