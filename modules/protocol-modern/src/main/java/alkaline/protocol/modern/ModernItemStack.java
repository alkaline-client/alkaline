package alkaline.protocol.modern;

import alkaline.game.data.nbt.Nbt;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * A 26.x item stack as the server sent it: item id (built-in {@code item} registry), count, and the component
 * patch over the item's defaults. Component values are the plain trees {@link ItemCodec} decodes; the accessors
 * below read the ones a client draws or acts on. A stack is never empty: empty slots are null.
 */
public record ModernItemStack(int item, int count, Patch components) {
    /** Components set over the item's defaults ({@code minecraft:} omitted) and default components removed. */
    public record Patch(Map<String, Object> added, Set<String> removed) {
        public static final Patch EMPTY = new Patch(Map.of(), Set.of());

        public Patch {
            added = Map.copyOf(added);
            removed = Set.copyOf(removed);
        }

        public boolean isEmpty() {
            return added.isEmpty() && removed.isEmpty();
        }
    }

    /** The raw value of an added component, or null. */
    public Object component(String name) {
        return components.added().get(name);
    }

    public boolean has(String name) {
        return components.added().containsKey(name);
    }

    /** Durability used, when the patch sets it (the default is 0). */
    public int damage() {
        return component("damage") instanceof Integer damage ? damage : 0;
    }

    /** Maximum durability when the patch overrides the item's default; -1 otherwise. */
    public int maxDamage() {
        return component("max_damage") instanceof Integer max ? max : -1;
    }

    /** The custom name text component, or null. */
    public Nbt customName() {
        return component("custom_name") instanceof Nbt name ? name : null;
    }

    /** The item name override text component, or null. */
    public Nbt itemName() {
        return component("item_name") instanceof Nbt name ? name : null;
    }

    /** Lore text components, empty when absent. */
    public List<Nbt> lore() {
        if (component("lore") instanceof List<?> list && !list.isEmpty()) {
            List<Nbt> out = new java.util.ArrayList<>(list.size());
            for (Object entry : list) {
                if (entry instanceof Nbt nbt) {
                    out.add(nbt);
                }
            }
            return out;
        }
        return List.of();
    }

    /** Anvil repair cost component, or 0. */
    public int repairCost() {
        return component("repair_cost") instanceof Integer cost ? cost : 0;
    }

    /** Whether {@code tooltip_display} hides the entire tooltip (handles both 26.3 and 26.4 shapes). */
    public boolean hideTooltip() {
        if (component("tooltip_display") instanceof List<?> td && td.size() >= 2) {
            // 26.3: [hideTooltip, hiddenComponents]; 26.4: [splitLines, hideTooltip, hiddenComponents]
            int index = td.size() >= 3 ? 1 : 0;
            return td.get(index) instanceof Boolean hidden && hidden;
        }
        return false;
    }

    /** Enchantment network id to level, from {@code enchantments}; empty when the patch sets none. */
    public Map<Integer, Integer> enchantments() {
        return levels(component("enchantments"));
    }

    /** Stored enchantment network id to level, from {@code stored_enchantments}; empty when absent. */
    public Map<Integer, Integer> storedEnchantments() {
        return levels(component("stored_enchantments"));
    }

    /** Consumable duration in ticks when the patch sets {@code consumable}; -1 otherwise. */
    public int consumableTicks() {
        if (component("consumable") instanceof List<?> c && !c.isEmpty() && c.get(0) instanceof Float seconds) {
            return Math.max(1, Math.round(seconds * 20.0F));
        }
        return -1;
    }

    /** Consumable {@code ItemUseAnimation} ordinal (0 none, 1 eat, 2 drink, 3 block, 4 bow...) when patched; -1 otherwise. */
    public int consumableAnimation() {
        if (component("consumable") instanceof List<?> c && c.size() >= 2 && c.get(1) instanceof Integer anim) {
            return anim;
        }
        return -1;
    }

    /** Whether the stack renders with the enchantment glint: the override when set, else any enchantment. */
    public boolean glint() {
        if (component("enchantment_glint_override") instanceof Boolean override) {
            return override;
        }
        return !enchantments().isEmpty() || !levels(component("stored_enchantments")).isEmpty();
    }

    /** Dyed leather colour as RGB, or -1. */
    public int dyedColor() {
        return component("dyed_color") instanceof Integer color ? color : -1;
    }

    /** Potion custom colour as RGB when set, or -1 (the potion's own colour then applies). */
    public int potionColor() {
        if (component("potion_contents") instanceof List<?> contents && contents.get(1) instanceof Integer color) {
            return color;
        }
        return -1;
    }

    /** Potion network id (server's {@code potion} registry), or -1. */
    public int potion() {
        if (component("potion_contents") instanceof List<?> contents && contents.get(0) instanceof Integer potion) {
            return potion;
        }
        return -1;
    }

    private static Map<Integer, Integer> levels(Object value) {
        if (!(value instanceof Map<?, ?> map)) {
            return Map.of();
        }
        java.util.LinkedHashMap<Integer, Integer> out = new java.util.LinkedHashMap<>();
        map.forEach((key, level) -> out.put((Integer) key, (Integer) level));
        return out;
    }
}
