package alkaline.protocol.modern;

import alkaline.game.data.nbt.Nbt;
import alkaline.game.net.PacketBuffer;
import alkaline.version.VersionData;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Reads 26.x item stacks (ported from 26.3 {@code ItemStack.OPTIONAL_STREAM_CODEC} and
 * {@code DataComponentPatch.STREAM_CODEC}). A stack is a count, an item id and a component patch: components
 * added over the item's defaults, then components removed. Clientbound patches carry each value with its own
 * codec and no length, so skipping a component means decoding it; every component type therefore has a reader
 * here, transcribed from the {@code STREAM_CODEC} the 26.3 class declares (named beside each entry).
 *
 * <p>Values decode into plain trees: {@code Integer}, {@code Float}, {@code Double}, {@code Long},
 * {@code Boolean}, {@code String}, {@link Nbt}, {@code List} (composites and lists) and {@code Map}; a registry
 * reference is its network id ({@code Integer}). {@link ModernItemStack} reads the components a client acts on.
 * Component ids come from the release's {@code data_component_type} registry order in the version store.
 */
final class ItemCodec {
    /** Reads one value. */
    @FunctionalInterface
    interface Reader {
        Object read(PacketBuffer in) throws IOException;
    }

    /** A component type this codec has no reader for: the release added one, so its port is incomplete. */
    static final class UnknownComponentException extends IOException {
        private static final long serialVersionUID = 1L;

        UnknownComponentException(String message) {
            super(message);
        }
    }

    private static final int MAX_LIST = 1 << 16;
    private static final Object UNIT = Boolean.TRUE;

    private final String[] componentNames;
    private final Reader[] components;
    private final Reader[] consumeEffects;
    private final Reader template;
    private final Reader profileReader;
    private final Reader paintingVariantReader;

    ItemCodec(VersionData version) {
        // ItemStackTemplate.STREAM_CODEC: item, count, patch. Set before the table, whose entries capture it.
        template = in -> {
            int item = in.readVarInt();
            int count = in.readVarInt();
            return new ModernItemStack(item, count, readPatch(in));
        };
        List<String> names = version.registries().get("data_component_type").names();
        componentNames = names.toArray(String[]::new);
        Map<String, Reader> table = table(version.protocol() >= 778);
        profileReader = table.get("profile");
        paintingVariantReader = table.get("painting/variant");
        components = new Reader[componentNames.length];
        for (int id = 0; id < componentNames.length; id++) {
            components[id] = table.get(componentNames[id]);
        }
        List<String> effectNames = version.registries().get("consume_effect_type").names();
        Map<String, Reader> effectTable = consumeEffects();
        consumeEffects = new Reader[effectNames.size()];
        for (int id = 0; id < consumeEffects.length; id++) {
            consumeEffects[id] = effectTable.get(effectNames.get(id));
        }
    }

    /** Component type names this release has but this codec cannot read (empty when the port is complete). */
    List<String> missing() {
        List<String> out = new ArrayList<>();
        for (int id = 0; id < components.length; id++) {
            if (components[id] == null) {
                out.add(componentNames[id]);
            }
        }
        return out;
    }

    /** ItemStackTemplate.STREAM_CODEC: an item that is always present (item, count, patch). */
    ModernItemStack readTemplate(PacketBuffer in) throws IOException {
        return (ModernItemStack) template.read(in);
    }

    /** {@code ItemStack.OPTIONAL_STREAM_CODEC}: null for an empty stack. */
    ModernItemStack readStack(PacketBuffer in) throws IOException {
        int count = in.readVarInt();
        if (count <= 0) {
            return null;
        }
        int item = in.readVarInt();
        return new ModernItemStack(item, count, readPatch(in));
    }

    /** A list of optional stacks ({@code OPTIONAL_LIST_STREAM_CODEC}). */
    List<ModernItemStack> readStacks(PacketBuffer in) throws IOException {
        int size = count(in);
        List<ModernItemStack> out = new ArrayList<>(size);
        for (int index = 0; index < size; index++) {
            out.add(readStack(in));
        }
        return out;
    }

    /** {@code ItemCost.STREAM_CODEC}: item id, count, exact predicate (list of typed components). */
    ModernItemStack readItemCost(PacketBuffer in) throws IOException {
        int item = in.readVarInt();
        int count = in.readVarInt();
        int predCount = count(in);
        Map<String, Object> added = predCount == 0 ? Map.of() : new LinkedHashMap<>(predCount * 2);
        for (int i = 0; i < predCount; i++) {
            int type = in.readVarInt();
            added.put(name(type), component(type).read(in));
        }
        return new ModernItemStack(item, count, added.isEmpty() ? ModernItemStack.Patch.EMPTY
                : new ModernItemStack.Patch(added, Set.of()));
    }

    /** Skips {@code ResolvableProfile.STREAM_CODEC} (EntityDataSerializers.RESOLVABLE_PROFILE). */
    void skipResolvableProfile(PacketBuffer in) throws IOException {
        profileReader.read(in);
    }

    /** Skips {@code PaintingVariant.STREAM_CODEC} (EntityDataSerializers.PAINTING_VARIANT). */
    void skipPaintingVariant(PacketBuffer in) throws IOException {
        paintingVariantReader.read(in);
    }

    private ModernItemStack.Patch readPatch(PacketBuffer in) throws IOException {
        int added = in.readVarInt();
        int removed = in.readVarInt();
        if (added == 0 && removed == 0) {
            return ModernItemStack.Patch.EMPTY;
        }
        if (added < 0 || removed < 0 || added + removed > componentNames.length * 2) {
            throw new IOException("Component patch of " + added + " + " + removed + " entries.");
        }
        Map<String, Object> values = new LinkedHashMap<>();
        for (int index = 0; index < added; index++) {
            int type = in.readVarInt();
            values.put(name(type), component(type).read(in));
        }
        Set<String> gone = new LinkedHashSet<>();
        for (int index = 0; index < removed; index++) {
            gone.add(name(in.readVarInt()));
        }
        return new ModernItemStack.Patch(values, gone);
    }

    private String name(int type) throws IOException {
        if (type < 0 || type >= componentNames.length) {
            throw new IOException("Component type " + type + " out of range " + componentNames.length + ".");
        }
        return componentNames[type];
    }

    private Reader component(int type) throws IOException {
        Reader reader = components[type];
        if (reader == null) {
            throw new UnknownComponentException("No reader for component " + componentNames[type] + ".");
        }
        return reader;
    }

    // ---- the component table ----------------------------------------------------------------------------

    private Map<String, Reader> table(boolean v778) {
        Map<String, Reader> t = new HashMap<>();
        Reader text = NBT;  // ComponentSerialization.STREAM_CODEC: fromCodecWithRegistries, an NBT tag
        Reader sound = holder(composite(STRING, optional(FLOAT)));  // SoundEvent.STREAM_CODEC
        Reader effectDetails = effectDetails();
        Reader effect = composite(VAR_INT, effectDetails);  // MobEffectInstance
        Reader enchantments = map(VAR_INT, VAR_INT);  // ItemEnchantments
        Reader profileProperties = list(composite(STRING, STRING, optional(STRING)), 16);
        Reader blockPredicate = composite(optional(HOLDER_SET), optional(list(composite(STRING,  // BlockPredicate
                        either(STRING, composite(optional(STRING), optional(STRING)))))), optional(NBT),
                composite(list(this::typedComponent), list(composite(either(VAR_INT, VAR_INT), NBT), 64)));
        Reader templates = list(template);
        Reader resolvableInt = either(INT, STRING);
        Reader resolvableFloat = either(FLOAT, STRING);
        Reader filterableString = composite(STRING, optional(STRING));
        Reader filterableText = composite(text, optional(text));
        Reader effects = list(in -> {
            int type = in.readVarInt();
            if (type < 0 || type >= consumeEffects.length || consumeEffects[type] == null) {
                throw new UnknownComponentException("No reader for consume effect " + type + ".");
            }
            return List.of(type, consumeEffects[type].read(in));
        });

        t.put("custom_data", NBT);                                                   // CustomData.CODEC (NBT)
        t.put("max_stack_size", VAR_INT);
        t.put("max_damage", VAR_INT);
        t.put("damage", VAR_INT);
        t.put("unbreakable", UNIT_READER);
        t.put("use_effects", composite(BOOL, BOOL, FLOAT));                          // UseEffects
        t.put("custom_name", text);
        t.put("minimum_attack_charge", FLOAT);
        t.put("damage_type", VAR_INT);                                               // DamageType holderRegistry
        t.put("item_name", text);
        t.put("item_model", STRING);
        t.put("lore", list(text, 256));                                              // ItemLore
        t.put("rarity", VAR_INT);
        t.put("enchantments", enchantments);
        t.put("can_place_on", list(blockPredicate));                                 // AdventureModePredicate
        t.put("can_break", list(blockPredicate));
        t.put("attribute_modifiers", list(composite(VAR_INT,                         // ItemAttributeModifiers.Entry
                composite(STRING, DOUBLE, VAR_INT), VAR_INT, in -> {                 // AttributeModifier, slot group
                    int display = in.readVarInt();                                   // Display.Type: default, hidden,
                    return display == 2 ? List.of(display, text.read(in)) : display; // override (a text)
                })));
        t.put("custom_model_data", composite(list(FLOAT), list(BOOL), list(STRING), list(INT)));
        t.put("tooltip_display", v778 ? composite(BOOL, BOOL, list(VAR_INT))          // 26.4: splitLines, hideTooltip
                : composite(BOOL, list(VAR_INT)));                                   // 26.3: hideTooltip, hidden
        t.put("repair_cost", VAR_INT);
        t.put("creative_slot_lock", UNIT_READER);
        t.put("enchantment_glint_override", BOOL);
        t.put("intangible_projectile", NBT);                                         // Unit.CODEC (NBT)
        t.put("food", composite(VAR_INT, FLOAT, BOOL));                              // FoodProperties
        t.put("consumable", composite(FLOAT, VAR_INT, v778 ? optional(sound) : sound, BOOL, effects)); // Consumable
        t.put("use_remainder", template);                                            // UseRemainder
        t.put("use_cooldown", composite(FLOAT, optional(STRING)));                   // UseCooldown
        t.put("damage_resistant", HOLDER_SET);                                       // DamageResistant
        t.put("tool", composite(list(composite(HOLDER_SET, optional(FLOAT), optional(BOOL))), FLOAT, VAR_INT,
                BOOL));                                                              // Tool, Tool.Rule
        t.put("weapon", composite(VAR_INT, FLOAT));                                  // Weapon
        t.put("attack_range", composite(FLOAT, FLOAT, FLOAT, FLOAT, FLOAT, FLOAT));  // AttackRange
        t.put("enchantable", VAR_INT);
        t.put("equippable", composite(VAR_INT, sound, optional(STRING), optional(STRING), optional(HOLDER_SET),
                BOOL, BOOL, BOOL, BOOL, BOOL, sound));                               // Equippable
        t.put("repairable", HOLDER_SET);                                             // Repairable
        t.put("glider", UNIT_READER);
        t.put("tooltip_style", STRING);
        t.put("death_protection", effects);                                   // DeathProtection
        t.put("blocks_attacks", composite(FLOAT, FLOAT,                              // BlocksAttacks
                list(composite(FLOAT, optional(HOLDER_SET), FLOAT, FLOAT)),          // DamageReduction
                composite(FLOAT, FLOAT, FLOAT),                                      // ItemDamageFunction
                optional(HOLDER_SET), optional(sound), optional(sound)));
        t.put("piercing_weapon", composite(BOOL, BOOL, optional(sound), optional(sound)));
        Reader condition = composite(VAR_INT, FLOAT, FLOAT);                         // KineticWeapon.Condition
        t.put("kinetic_weapon", composite(VAR_INT, VAR_INT, optional(condition), optional(condition),
                optional(condition), FLOAT, FLOAT, optional(sound), optional(sound)));
        t.put("attack_animation", composite(VAR_INT, VAR_INT));                      // SwingAnimation
        t.put("interact_animation", composite(VAR_INT, VAR_INT));
        t.put("additional_trade_cost", VAR_INT);
        t.put("block_transformer", VAR_INT);                                         // holderRegistry
        t.put("villager_food", VAR_INT);                                             // VillagerFood
        t.put("dispense_behavior", NBT);                                             // persistent-only in 26.4
        t.put("stored_enchantments", enchantments);
        t.put("dye", VAR_INT);                                                       // DyeColor
        t.put("dyed_color", INT);                                                    // DyedItemColor
        t.put("map_id", VAR_INT);
        t.put("map_decorations", NBT);                                               // MapDecorations.CODEC (NBT)
        t.put("map_post_processing", VAR_INT);
        t.put("charged_projectiles", list(template, 1024));                          // ChargedProjectiles
        t.put("bundle_contents", templates);                                         // BundleContents
        t.put("potion_contents", composite(optional(VAR_INT), optional(INT), list(effect),
                optional(STRING)));                                                  // PotionContents
        t.put("potion_duration_scale", FLOAT);
        t.put("suspicious_stew_effects", list(composite(VAR_INT, VAR_INT)));         // SuspiciousStewEffects
        t.put("writable_book_content", list(filterableString, 100));                 // WritableBookContent
        t.put("written_book_content", composite(filterableString, STRING, VAR_INT, list(filterableText),
                BOOL));                                                              // WrittenBookContent
        t.put("trim", composite(holder(composite(STRING, text)),                     // ArmorTrim: TrimMaterial,
                holder(composite(STRING, text, BOOL))));                             // TrimPattern
        t.put("debug_stick_state", NBT);                                             // DebugStickState.CODEC (NBT)
        t.put("entity_data", composite(VAR_INT, COMPOUND));                          // TypedEntityData
        t.put("bucket_entity_data", COMPOUND);                                       // CustomData
        t.put("block_entity_data", composite(VAR_INT, COMPOUND));
        t.put("instrument", holder(composite(sound, FLOAT, FLOAT, VAR_INT, text)));  // Instrument
        t.put("provides_trim_material", holder(composite(STRING, text)));            // TrimMaterial
        t.put("ominous_bottle_amplifier", VAR_INT);
        t.put("jukebox_playable", holder(composite(sound, text, FLOAT, VAR_INT)));   // JukeboxSong
        t.put("provides_banner_patterns", HOLDER_SET);
        t.put("recipes", NBT);                                                       // Recipe.KEY_CODEC list (NBT)
        t.put("lodestone_tracker", composite(optional(composite(STRING, LONG)), BOOL)); // LodestoneTracker
        Reader explosion = composite(VAR_INT, list(INT), list(INT), BOOL, BOOL);     // FireworkExplosion
        t.put("firework_explosion", explosion);
        t.put("fireworks", composite(VAR_INT, list(explosion, 256)));                // Fireworks
        t.put("profile", composite(either(composite(UUID, STRING, profileProperties), // ResolvableProfile
                        composite(optional(STRING), optional(UUID), profileProperties)),
                composite(optional(STRING), optional(STRING), optional(STRING), optional(BOOL)))); // PlayerSkin.Patch
        t.put("note_block_sound", STRING);
        t.put("banner_patterns", list(composite(holder(composite(STRING, STRING)), VAR_INT))); // BannerPatternLayers
        t.put("base_color", VAR_INT);
        t.put("pot_decorations", composite(optional(template), optional(template), optional(template),
                optional(template)));                                                // PotDecorations
        t.put("container", list(optional(template), 256));                           // ItemContainerContents
        t.put("block_state", map(STRING, STRING));                                   // BlockItemStateProperties
        t.put("bees", list(composite(composite(VAR_INT, COMPOUND), VAR_INT, VAR_INT))); // Bees, Occupant
        t.put("sulfur_cube_content", template);                                      // SulfurCubeContent
        t.put("lock", NBT);                                                          // LockCode.CODEC (NBT)
        t.put("container_loot", NBT);                                                // SeededContainerLoot (NBT)
        t.put("break_sound", sound);
        t.put("compostable", resolvableInt);                                         // Compostable
        t.put("cooking_fuel", composite(resolvableInt, resolvableFloat));            // CookingFuel
        t.put("brewing_fuel", composite(resolvableInt, resolvableFloat));            // BrewingFuel
        t.put("mob_visibility", composite(HOLDER_SET, FLOAT));                       // MobVisibility
        t.put("painting/variant", holder(composite(VAR_INT, VAR_INT, STRING, optional(text), optional(text))));
        for (String registryVariant : List.of("villager/variant", "wolf/variant", "wolf/sound_variant",
                "pig/variant", "pig/sound_variant", "cow/variant", "cow/sound_variant", "chicken/variant",
                "chicken/sound_variant", "zombie_nautilus/variant", "frog/variant", "cat/variant",
                "cat/sound_variant")) {
            t.put(registryVariant, VAR_INT);                                         // holderRegistry
        }
        for (String enumVariant : List.of("wolf/collar", "fox/variant", "salmon/size", "parrot/variant",
                "tropical_fish/pattern", "tropical_fish/base_color", "tropical_fish/pattern_color",
                "mooshroom/variant", "rabbit/variant", "horse/variant", "llama/variant", "axolotl/variant",
                "cat/collar", "sheep/color", "shulker/color", "cushion/color")) {
            t.put(enumVariant, VAR_INT);                                             // idMapper
        }
        t.put("provides_pottery_pattern", VAR_INT);                                  // DecoratedPotPatterns
        Reader sign = composite(fixedList(text, 4), optional(fixedList(text, 4)), VAR_INT, BOOL); // SignText
        t.put("sign_text_front", sign);
        t.put("sign_text_back", sign);
        t.put("waxed", UNIT_READER);
        return t;
    }

    /** {@code MobEffectInstance.Details}: amplifier, duration, ambient, particles, icon, hidden details. */
    private static Reader effectDetails() {
        Reader[] self = new Reader[1];
        self[0] = composite(VAR_INT, VAR_INT, BOOL, BOOL, BOOL, in -> in.readBoolean() ? self[0].read(in) : null);
        return self[0];
    }

    private static Map<String, Reader> consumeEffects() {
        Reader sound = holder(composite(STRING, optional(FLOAT)));
        Map<String, Reader> t = new HashMap<>();
        t.put("apply_effects", composite(list(composite(VAR_INT, effectDetails())), FLOAT));
        t.put("remove_effects", HOLDER_SET);
        t.put("clear_all_effects", UNIT_READER);
        t.put("teleport_randomly", composite(FLOAT, BOOL));
        t.put("play_sound", sound);
        return t;
    }

    /** {@code TypedDataComponent.STREAM_CODEC}: a component type and its value (exact-match predicates). */
    private Object typedComponent(PacketBuffer in) throws IOException {
        int type = in.readVarInt();
        return List.of(name(type), component(type).read(in));
    }

    // ---- combinators, after ByteBufCodecs ---------------------------------------------------------------

    static final Reader VAR_INT = PacketBuffer::readVarInt;
    static final Reader INT = PacketBuffer::readInt;
    static final Reader LONG = PacketBuffer::readLong;
    static final Reader FLOAT = PacketBuffer::readFloat;
    static final Reader DOUBLE = PacketBuffer::readDouble;
    static final Reader BOOL = PacketBuffer::readBoolean;
    static final Reader STRING = PacketBuffer::readString;
    static final Reader UUID = PacketBuffer::readUuid;
    static final Reader UNIT_READER = in -> UNIT;

    /** {@code fromCodecWithRegistries} and {@code TAG}: one NBT tag, never the empty one. */
    static final Reader NBT = in -> {
        Nbt tag = in.readUnnamedNbt();
        if (tag == null) {
            throw new IOException("Expected an NBT tag, found none.");
        }
        return tag;
    };

    /** {@code COMPOUND_TAG}. */
    static final Reader COMPOUND = in -> {
        if (!(in.readUnnamedNbt() instanceof alkaline.game.data.nbt.NbtCompound compound)) {
            throw new IOException("Expected an NBT compound.");
        }
        return compound;
    };

    /** {@code holderSet}: a VarInt n; 0 names a tag (an identifier follows), otherwise n - 1 registry ids. */
    static final Reader HOLDER_SET = in -> {
        int count = in.readVarInt() - 1;
        if (count == -1) {
            return "#" + in.readString();
        }
        if (count < 0 || count > MAX_LIST || count > in.remaining()) {
            throw new IOException("Holder set of " + count + " entries.");
        }
        List<Object> ids = new ArrayList<>(count);
        for (int index = 0; index < count; index++) {
            ids.add(in.readVarInt());
        }
        return ids;
    };

    static Reader composite(Reader... parts) {
        return in -> {
            List<Object> values = new ArrayList<>(parts.length);
            for (Reader part : parts) {
                values.add(part.read(in));
            }
            return values;
        };
    }

    static Reader optional(Reader value) {
        return in -> in.readBoolean() ? value.read(in) : null;
    }

    static Reader list(Reader element) {
        return list(element, Integer.MAX_VALUE);
    }

    static Reader list(Reader element, int max) {
        return in -> {
            int size = count(in);
            if (size > max) {
                throw new IOException(size + " elements exceed the maximum of " + max + ".");
            }
            List<Object> values = new ArrayList<>(size);
            for (int index = 0; index < size; index++) {
                values.add(element.read(in));
            }
            return values;
        };
    }

    /** {@code fixedSizeList}: exactly {@code size} elements, no count on the wire. */
    static Reader fixedList(Reader element, int size) {
        return in -> {
            List<Object> values = new ArrayList<>(size);
            for (int index = 0; index < size; index++) {
                values.add(element.read(in));
            }
            return values;
        };
    }

    static Reader map(Reader key, Reader value) {
        return in -> {
            int size = count(in);
            Map<Object, Object> values = new LinkedHashMap<>();
            for (int index = 0; index < size; index++) {
                values.put(key.read(in), value.read(in));
            }
            return values;
        };
    }

    /** {@code either}: true for the left value. */
    static Reader either(Reader left, Reader right) {
        return in -> in.readBoolean() ? left.read(in) : right.read(in);
    }

    /** {@code holder}: a VarInt; 0 is followed by the value itself, otherwise it is registry id + 1. */
    static Reader holder(Reader direct) {
        return in -> {
            int id = in.readVarInt();
            return id == 0 ? direct.read(in) : (Object) (id - 1);
        };
    }

    static int count(PacketBuffer in) throws IOException {
        int size = in.readVarInt();
        if (size < 0 || size > MAX_LIST || size > in.remaining()) {
            throw new IOException("Count " + size + " out of range.");
        }
        return size;
    }
}
