package alkaline.game.inventory;

import alkaline.game.data.nbt.NbtCompound;

/**
 * An item as the protocol sends it: the 1.8.9 numeric id (blocks below 256, items from 256), stack size,
 * damage or variant, and the optional tag (enchantments, display name, leather color).
 */
public record ItemStack(int id, int count, int damage, NbtCompound tag) {
    /** The same item with another stack size. */
    public ItemStack withCount(int newCount) {
        return newCount == count ? this : new ItemStack(id, newCount, damage, tag);
    }

    public int maxStackSize() {
        return Items.maxStackSize(id);
    }

    /** ItemStack.isStackable: more than one fits, and it is not a worn tool. */
    public boolean stackable() {
        return maxStackSize() > 1 && (!Items.damageable(id) || damage <= 0);
    }

    /** Same item, variant and tag (ItemStack.isItemEqual plus areItemStackTagsEqual): such stacks merge. */
    public boolean sameKind(ItemStack other) {
        return other != null && other.id == id && other.damage == damage && java.util.Objects.equals(tag, other.tag);
    }

    /**
     * Item.hasEffect: enchanted, or always for enchanted and written books, bottles o' enchanting and nether stars;
     * enchanted golden apples (ItemAppleGold), and potions with an effect (ItemPotion; a standard potion's low four
     * bits brew one unless they are 0, 7 or 15).
     */
    public boolean glint() {
        switch (id) {
            case 384, 387, 399, 403 -> {
                return true;
            }
            case 322 -> {
                return damage > 0;
            }
            case 373 -> {
                if (tag != null && tag.contains("CustomPotionEffects", 9)) {
                    return tag.getList("CustomPotionEffects", 10).size() > 0;
                }
                return (0x7F7E >> (damage & 15) & 1) != 0;
            }
            default -> {
            }
        }
        return tag != null && tag.contains("ench", 9) && tag.getList("ench", 10).size() > 0;
    }

    /** The dye color of leather armor ({@code display.color}), or -1 for the default leather brown. */
    public int leatherColor() {
        if (tag == null || !tag.contains("display", 10)) {
            return -1;
        }
        NbtCompound display = tag.getCompound("display");
        return display.contains("color", 3) ? display.getInt("color") & 0xFFFFFF : -1;
    }

    /** EnchantmentHelper.getEnchantmentLevel: the level of enchantment {@code id} on this stack, 0 without it. */
    public int enchantment(int id) {
        if (tag == null) {
            return 0;
        }
        alkaline.game.data.nbt.NbtList list = tag.getList("ench", 10);
        for (int index = 0; index < list.size(); index++) {
            NbtCompound entry = list.getCompound(index);
            if (entry.getShort("id") == id) {
                return entry.getShort("lvl");
            }
        }
        return 0;
    }

    /** The custom name ({@code display.Name}), or null. */
    public String customName() {
        if (tag == null || !tag.contains("display", 10)) {
            return null;
        }
        NbtCompound display = tag.getCompound("display");
        return display.contains("Name", 8) ? display.getString("Name") : null;
    }
}
