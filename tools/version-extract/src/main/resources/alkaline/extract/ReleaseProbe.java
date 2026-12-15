import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockBehaviour;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.VoxelShape;

import java.io.Writer;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

/**
 * Alkaline's generation-time release probe (decision 0029). Not part of Alkaline's build or runtime:
 * tools/version-extract compiles this file against a fetched release's server jar and runs it in a child JVM, so facts
 * the data generator's reports lack come from the release itself instead of hand-written overlays: per block state
 * light, opacity, occlusion, shapes, physics factors, sounds and fluids; per item the default components that combat
 * and item use read; per entity type its size, interpolation and how a client may hit it. Output is Alkaline's
 * bundle vocabulary with every value explicit (no codec defaults left for the reader to know). It uses public API,
 * except that entity facts come from instances allocated without a level (see {@link #entities}).
 *
 * <p>Usage: {@code java -cp <probe>:<server jars> ReleaseProbe <out.json>}
 */
public final class ReleaseProbe {
    /** State flag names in bit order; the bundle carries this list so the loader can map names to bits. */
    static final List<String> FLAGS = List.of(
            "can_occlude", "solid_render", "propagates_skylight", "shape_for_light_occlusion", "replaceable",
            "solid", "liquid", "air", "collision_full_block", "large_collision", "emissive", "light_permeable",
            "ignited_by_lava", "requires_tool", "has_offset", "suffocating", "sturdy_down", "sturdy_up",
            "sturdy_north", "sturdy_south", "sturdy_west", "sturdy_east");

    private final Map<String, Integer> shapeIds = new HashMap<>();
    private final JsonArray shapes = new JsonArray();
    private final Map<String, Integer> soundIds = new HashMap<>();
    private final JsonArray sounds = new JsonArray();

    public static void main(String[] args) throws Exception {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        // 26.3 binds default components during a server resource reload, which a bare bootstrap never runs. Bind
        // them as the data generator's RegistryComponentsReport computes them: against the vanilla world lookup.
        BuiltInRegistries.DATA_COMPONENT_INITIALIZERS
                .build(net.minecraft.data.registries.VanillaRegistries.createWorldLookup())
                .forEach(net.minecraft.core.component.DataComponentInitializers.PendingComponents::apply);
        new ReleaseProbe().run(Path.of(args[0]));
    }

    private void run(Path out) throws Exception {
        shape(net.minecraft.world.phys.shapes.Shapes.empty());
        shape(net.minecraft.world.phys.shapes.Shapes.block());
        Method maxHorizontal = BlockBehaviour.class.getDeclaredMethod("getMaxHorizontalOffset");
        Method maxVertical = BlockBehaviour.class.getDeclaredMethod("getMaxVerticalOffset");
        maxHorizontal.setAccessible(true);
        maxVertical.setAccessible(true);

        JsonObject blocks = new JsonObject();
        for (Block block : BuiltInRegistries.BLOCK) {
            String name = BuiltInRegistries.BLOCK.getKey(block).getPath();
            List<BlockState> states = new ArrayList<>(block.getStateDefinition().getPossibleStates());
            states.sort(Comparator.comparingInt(Block::getId));
            JsonObject entry = new JsonObject();
            BlockState first = states.getFirst();
            entry.addProperty("friction", block.getFriction());
            entry.addProperty("speedFactor", block.getSpeedFactor());
            entry.addProperty("jumpFactor", block.getJumpFactor());
            entry.addProperty("explosionResistance", block.getExplosionResistance());
            if (block.getBounceRestitution() != 0.0F) {
                entry.addProperty("bounceRestitution", block.getBounceRestitution());
            }
            if (block.hasDynamicShape()) {
                entry.addProperty("dynamicShape", true);
            }
            if (first.hasOffsetFunction()) {
                boolean vertical = false;
                for (int sample = 0; sample < 64 && !vertical; sample++) {
                    Vec3 offset = first.getOffset(new BlockPos(sample * 7, 0, sample * 13));
                    vertical = offset.y != 0.0;
                }
                JsonObject offset = new JsonObject();
                offset.addProperty("type", vertical ? "xyz" : "xz");
                offset.addProperty("maxHorizontal", (Float) maxHorizontal.invoke(block));
                offset.addProperty("maxVertical", (Float) maxVertical.invoke(block));
                entry.add("offsetFunction", offset);
            }
            column(entry, "light", states, s -> new JsonPrimitive(s.getLightEmission()));
            column(entry, "dampening", states, s -> new JsonPrimitive(s.getLightDampening()));
            column(entry, "stateFlags", states, s -> new JsonPrimitive(flags(s)));
            column(entry, "collision", states, s -> new JsonPrimitive(
                    shape(withoutOffset(s, s.getCollisionShape(EmptyBlockGetter.INSTANCE, BlockPos.ZERO)))));
            column(entry, "outline", states, s -> new JsonPrimitive(
                    shape(withoutOffset(s, s.getShape(EmptyBlockGetter.INSTANCE, BlockPos.ZERO)))));
            column(entry, "occlusion", states, s -> new JsonPrimitive(shape(s.getOcclusionShape())));
            column(entry, "renderShape", states, s -> new JsonPrimitive(s.getRenderShape().name().toLowerCase()));
            column(entry, "destroyTime", states, s -> new JsonPrimitive(
                    s.getDestroySpeed(EmptyBlockGetter.INSTANCE, BlockPos.ZERO)));
            if (GET_SOUND_TYPE != null) {
                column(entry, "soundType", states, s -> new JsonPrimitive(sound(call(GET_SOUND_TYPE, s))));
            } else {
                column(entry, "soundSet", states, s -> new JsonPrimitive(soundSet(s)));
            }
            column(entry, "fluid", states, s -> new JsonPrimitive(fluid(s.getFluidState())));
            column(entry, "fluidAmount", states, s -> new JsonPrimitive(s.getFluidState().getAmount()));
            blocks.add(name, entry);
        }
        JsonObject root = new JsonObject();
        JsonArray flagNames = new JsonArray();
        FLAGS.forEach(flagNames::add);
        root.add("stateFlags", flagNames);
        root.add("shapes", shapes);
        root.add("soundTypes", sounds);
        root.add("blocks", blocks);
        JsonObject items = items();
        JsonObject entities = entities();
        JsonObject defaultSwing = new JsonObject();
        defaultSwing.addProperty("type", net.minecraft.world.item.component.SwingAnimation.DEFAULT.type().getSerializedName());
        defaultSwing.addProperty("duration", net.minecraft.world.item.component.SwingAnimation.DEFAULT.duration());
        root.add("defaultSwing", defaultSwing);
        root.add("items", items);
        root.add("entities", entities);
        Gson gson = new GsonBuilder().disableHtmlEscaping().create();
        try (Writer writer = Files.newBufferedWriter(out)) {
            gson.toJson(root, writer);
        }
        System.out.println("probe: " + blocks.size() + " blocks, " + shapes.size() + " shapes, "
                + sounds.size() + " sound types, " + items.size() + " items with combat or use facts, "
                + entities.size() + " entity types");
    }

    /**
     * Each item's default components that the client's combat and item use read, in explicit form, plus what
     * vanilla's own {@code Item} subclass answers for its use animation and duration (bows, crossbows and tridents
     * decide those in code, not components). Items with none of these facts are left out.
     */
    private static JsonObject items() {
        JsonObject items = new JsonObject();
        for (net.minecraft.world.item.Item item : BuiltInRegistries.ITEM) {
            net.minecraft.world.item.ItemStack stack = item.getDefaultInstance();
            net.minecraft.core.component.DataComponentMap components = item.components();
            JsonObject entry = new JsonObject();
            var modifiers = components.get(net.minecraft.core.component.DataComponents.ATTRIBUTE_MODIFIERS);
            if (modifiers != null && !modifiers.modifiers().isEmpty()) {
                JsonArray list = new JsonArray();
                for (var modifier : modifiers.modifiers()) {
                    JsonObject m = new JsonObject();
                    m.addProperty("attribute", BuiltInRegistries.ATTRIBUTE.getKey(modifier.attribute().value()).getPath());
                    m.addProperty("amount", modifier.modifier().amount());
                    m.addProperty("operation", modifier.modifier().operation().getSerializedName());
                    m.addProperty("slot", modifier.slot().getSerializedName());
                    list.add(m);
                }
                entry.add("attributes", list);
            }
            String animation = item.getUseAnimation(stack).getSerializedName();
            if (!animation.equals("none")) {
                entry.addProperty("useAnimation", animation);
            }
            int duration;
            try {
                duration = item.getUseDuration(stack, null);
            } catch (RuntimeException needsUser) {
                duration = -1;  // decided by the user (a crossbow's charge); the client asks the server's timing
            }
            if (duration != 0) {
                entry.addProperty("useDuration", duration);
            }
            if (duration != 0 || !animation.equals("none")) {
                var effects = stack.getOrDefault(net.minecraft.core.component.DataComponents.USE_EFFECTS,
                        net.minecraft.world.item.component.UseEffects.DEFAULT);
                JsonObject e = new JsonObject();
                e.addProperty("canSprint", effects.canSprint());
                e.addProperty("speedMultiplier", effects.speedMultiplier());
                entry.add("useEffects", e);
            }
            var weapon = components.get(net.minecraft.core.component.DataComponents.WEAPON);
            if (weapon != null) {
                JsonObject w = new JsonObject();
                w.addProperty("itemDamagePerAttack", weapon.itemDamagePerAttack());
                w.addProperty("disableBlockingSeconds", weapon.disableBlockingForSeconds());
                entry.add("weapon", w);
            }
            var blocks = components.get(net.minecraft.core.component.DataComponents.BLOCKS_ATTACKS);
            if (blocks != null) {
                JsonObject b = new JsonObject();
                b.addProperty("blockDelaySeconds", blocks.blockDelaySeconds());
                b.addProperty("disableCooldownScale", blocks.disableCooldownScale());
                entry.add("blocksAttacks", b);
            }
            var piercing = components.get(net.minecraft.core.component.DataComponents.PIERCING_WEAPON);
            if (piercing != null) {
                JsonObject p = new JsonObject();
                p.addProperty("dealsKnockback", piercing.dealsKnockback());
                p.addProperty("dismounts", piercing.dismounts());
                entry.add("piercingWeapon", p);
            }
            var kinetic = components.get(net.minecraft.core.component.DataComponents.KINETIC_WEAPON);
            if (kinetic != null) {
                JsonObject k = new JsonObject();
                k.addProperty("contactCooldownTicks", kinetic.contactCooldownTicks());
                k.addProperty("delayTicks", kinetic.delayTicks());
                k.addProperty("forwardMovement", kinetic.forwardMovement());
                k.addProperty("damageMultiplier", kinetic.damageMultiplier());
                kinetic.dismountConditions().ifPresent(c -> k.add("dismount", condition(c)));
                kinetic.knockbackConditions().ifPresent(c -> k.add("knockback", condition(c)));
                kinetic.damageConditions().ifPresent(c -> k.add("damage", condition(c)));
                entry.add("kineticWeapon", k);
            }
            var range = components.get(net.minecraft.core.component.DataComponents.ATTACK_RANGE);
            if (range != null) {
                JsonObject r = new JsonObject();
                r.addProperty("minReach", range.minReach());
                r.addProperty("maxReach", range.maxReach());
                r.addProperty("minCreativeReach", range.minCreativeReach());
                r.addProperty("maxCreativeReach", range.maxCreativeReach());
                r.addProperty("hitboxMargin", range.hitboxMargin());
                r.addProperty("mobFactor", range.mobFactor());
                entry.add("attackRange", r);
            }
            swing(entry, "attackAnimation", stack.getAttackAnimation());
            swing(entry, "interactAnimation", stack.getInteractAnimation());
            Float charge = components.get(net.minecraft.core.component.DataComponents.MINIMUM_ATTACK_CHARGE);
            if (charge != null) {
                entry.addProperty("minimumAttackCharge", charge);
            }
            var cooldown = components.get(net.minecraft.core.component.DataComponents.USE_COOLDOWN);
            if (cooldown != null) {
                JsonObject c = new JsonObject();
                c.addProperty("seconds", cooldown.seconds());
                cooldown.cooldownGroup().ifPresent(group -> c.addProperty("group", group.toString()));
                entry.add("useCooldown", c);
            }
            if (components.has(net.minecraft.core.component.DataComponents.GLIDER)) {
                entry.addProperty("glider", true);
            }
            var equippable = components.get(net.minecraft.core.component.DataComponents.EQUIPPABLE);
            if (equippable != null) {
                entry.addProperty("equipSlot", equippable.slot().getSerializedName());
            }
            var tool = components.get(net.minecraft.core.component.DataComponents.TOOL);
            if (tool != null) {
                JsonObject t = new JsonObject();
                t.addProperty("defaultMiningSpeed", tool.defaultMiningSpeed());
                JsonArray rules = new JsonArray();
                for (var rule : tool.rules()) {
                    JsonObject r = new JsonObject();
                    var tagKey = rule.blocks().unwrapKey();
                    if (tagKey.isPresent()) {
                        r.addProperty("tag", tagKey.get().location().getPath());
                    } else {
                        JsonArray ruleBlocks = new JsonArray();
                        for (var holder : rule.blocks()) {
                            ruleBlocks.add(BuiltInRegistries.BLOCK.getKey(holder.value()).getPath());
                        }
                        r.add("blocks", ruleBlocks);
                    }
                    rule.speed().ifPresent(s -> r.addProperty("speed", s));
                    rule.correctForDrops().ifPresent(c -> r.addProperty("correctForDrops", c));
                    rules.add(r);
                }
                t.add("rules", rules);
                entry.add("tool", t);
            }
            Integer maxDamage = components.get(net.minecraft.core.component.DataComponents.MAX_DAMAGE);
            if (maxDamage != null && maxDamage > 0) {
                entry.addProperty("maxDamage", maxDamage);
            }
            if (!entry.isEmpty()) {
                items.add(BuiltInRegistries.ITEM.getKey(item).getPath(), entry);
            }
        }
        return items;
    }

    private static JsonObject condition(net.minecraft.world.item.component.KineticWeapon.Condition condition) {
        JsonObject c = new JsonObject();
        c.addProperty("maxDurationTicks", condition.maxDurationTicks());
        c.addProperty("minSpeed", condition.minSpeed());
        c.addProperty("minRelativeSpeed", condition.minRelativeSpeed());
        return c;
    }

    /** A swing animation, always written (the item's own or vanilla's default) so readers need no default. */
    private static void swing(JsonObject entry, String key, net.minecraft.world.item.component.SwingAnimation swing) {
        if (swing.equals(net.minecraft.world.item.component.SwingAnimation.DEFAULT) && entry.isEmpty()) {
            return;  // an item with no other facts keeps no entry; readers use the top-level default
        }
        JsonObject s = new JsonObject();
        s.addProperty("type", swing.type().getSerializedName());
        s.addProperty("duration", swing.duration());
        entry.add(key, s);
    }

    /**
     * Each entity type's size, tracking, interpolation and how a client may hit it. Entities need a level to be
     * constructed, so the class behind each type comes from the generic type of its {@code EntityTypes} field and
     * the hit facts from an instance allocated without running a constructor: {@code isPickable} and
     * {@code isAttackable} are asked of it, and a fact that needs initialized state is written as "dynamic".
     */
    private static JsonObject entities() throws ReflectiveOperationException {
        Map<Object, Class<?>> classes = new HashMap<>();
        Class<?> holder;
        try {
            holder = Class.forName("net.minecraft.world.entity.EntityTypes");
        } catch (ClassNotFoundException olderRelease) {
            holder = net.minecraft.world.entity.EntityType.class;
        }
        for (java.lang.reflect.Field field : holder.getFields()) {
            if (java.lang.reflect.Modifier.isStatic(field.getModifiers())
                    && field.getGenericType() instanceof java.lang.reflect.ParameterizedType generic
                    && generic.getRawType() == net.minecraft.world.entity.EntityType.class
                    && generic.getActualTypeArguments()[0] instanceof Class<?> type) {
                classes.put(field.get(null), type);
            }
        }
        java.lang.reflect.Field theUnsafe = Class.forName("sun.misc.Unsafe").getDeclaredField("theUnsafe");
        theUnsafe.setAccessible(true);
        Object unsafe = theUnsafe.get(null);
        Method allocate = unsafe.getClass().getMethod("allocateInstance", Class.class);
        JsonObject entities = new JsonObject();
        for (net.minecraft.world.entity.EntityType<?> type : BuiltInRegistries.ENTITY_TYPE) {
            String name = BuiltInRegistries.ENTITY_TYPE.getKey(type).getPath();
            Class<?> type0 = classes.get(type);
            if (type0 == null) {
                throw new IllegalStateException("No entity class for " + name);
            }
            net.minecraft.world.entity.EntityDimensions size = type.getDimensions();
            JsonObject entry = new JsonObject();
            entry.addProperty("width", size.width());
            entry.addProperty("height", size.height());
            entry.addProperty("eyeHeight", size.eyeHeight());
            if (size.fixed()) {
                entry.addProperty("fixed", true);
            }
            entry.addProperty("category", type.getCategory().getSerializedName());
            entry.addProperty("updateInterval", type.updateInterval());
            entry.addProperty("trackingRange", type.clientTrackingRange());
            entry.addProperty("living", net.minecraft.world.entity.LivingEntity.class.isAssignableFrom(type0));
            entry.addProperty("interpolation", interpolation(type0, name));
            entry.addProperty("hurtClient", declaredBelowEntity(type0, "hurtClient",
                    net.minecraft.world.damagesource.DamageSource.class));
            Object instance = null;
            try {
                instance = allocate.invoke(unsafe, type0);
            } catch (ReflectiveOperationException abstractOrHidden) {
                // stays null: both facts are dynamic
            }
            entry.add("pickable", ask(instance, "isPickable"));
            entry.add("attackable", ask(instance, "isAttackable"));
            entities.add(name, entry);
        }
        return entities;
    }

    /** {@code createInterpolationHandler}'s owner decides how a client moves the entity between updates. */
    private static String interpolation(Class<?> type, String name) {
        for (Class<?> c = type; c != null; c = c.getSuperclass()) {
            try {
                c.getDeclaredMethod("createInterpolationHandler");
            } catch (NoSuchMethodException notHere) {
                continue;
            }
            return switch (c.getSimpleName()) {
                case "LivingEntity", "Player" -> "stepped";
                case "AbstractBoat", "AbstractMinecart", "ExperienceOrb", "FishingHook" -> "linear";
                // Display starts linear over 0 steps (a snap) until its data sets an interpolation duration.
                case "Entity", "Shulker", "Display" -> "none";
                default -> throw new IllegalStateException(name + ": unknown interpolation owner " + c.getName());
            };
        }
        throw new IllegalStateException(name + " has no createInterpolationHandler");
    }

    private static boolean declaredBelowEntity(Class<?> type, String method, Class<?>... parameters) {
        for (Class<?> c = type; c != null && c != net.minecraft.world.entity.Entity.class; c = c.getSuperclass()) {
            try {
                c.getDeclaredMethod(method, parameters);
                return true;
            } catch (NoSuchMethodException notHere) {
                // keep looking upward
            }
        }
        return false;
    }

    private static JsonElement ask(Object instance, String method) {
        if (instance == null) {
            return new JsonPrimitive("dynamic");
        }
        try {
            return new JsonPrimitive((Boolean) instance.getClass().getMethod(method).invoke(instance));
        } catch (ReflectiveOperationException | RuntimeException needsState) {
            return new JsonPrimitive("dynamic");
        }
    }

    /** A scalar when every state agrees, otherwise one value per state in id order. */
    private static void column(JsonObject entry, String key, List<BlockState> states,
                               Function<BlockState, JsonElement> value) {
        JsonArray values = new JsonArray();
        boolean same = true;
        JsonElement firstValue = null;
        for (BlockState state : states) {
            JsonElement element = value.apply(state);
            if (firstValue == null) {
                firstValue = element;
            } else if (!firstValue.equals(element)) {
                same = false;
            }
            values.add(element);
        }
        entry.add(key, same ? firstValue : values);
    }

    private static int flags(BlockState s) {
        boolean[] bits = {
                s.canOcclude(), s.isSolidRender(), s.propagatesSkylightDown(), s.useShapeForLightOcclusion(),
                s.canBeReplaced(), s.isSolid(), s.liquid(), s.isAir(),
                s.isCollisionShapeFullBlock(EmptyBlockGetter.INSTANCE, BlockPos.ZERO), s.hasLargeCollisionShape(),
                s.emissiveRendering(), s.isLightPermeable(), s.ignitedByLava(), s.requiresCorrectToolForDrops(),
                s.hasOffsetFunction(), s.isSuffocating(EmptyBlockGetter.INSTANCE, BlockPos.ZERO),
                sturdy(s, net.minecraft.core.Direction.DOWN), sturdy(s, net.minecraft.core.Direction.UP),
                sturdy(s, net.minecraft.core.Direction.NORTH), sturdy(s, net.minecraft.core.Direction.SOUTH),
                sturdy(s, net.minecraft.core.Direction.WEST), sturdy(s, net.minecraft.core.Direction.EAST)};
        int value = 0;
        for (int bit = 0; bit < bits.length; bit++) {
            if (bits[bit]) {
                value |= 1 << bit;
            }
        }
        return value;
    }

    /** Whether the face fully supports what rests on it ({@code isFaceSturdy} with the full support type). */
    private static boolean sturdy(BlockState s, net.minecraft.core.Direction face) {
        return s.isFaceSturdy(EmptyBlockGetter.INSTANCE, BlockPos.ZERO, face);
    }

    /** Shapes at position zero include the block's random offset there; store them unoffset. */
    private static VoxelShape withoutOffset(BlockState state, VoxelShape shape) {
        if (!state.hasOffsetFunction() || shape.isEmpty()) {
            return shape;
        }
        Vec3 offset = state.getOffset(BlockPos.ZERO);
        return shape.move(-offset.x, -offset.y, -offset.z);
    }

    private int shape(VoxelShape shape) {
        List<AABB> boxes = shape.toAabbs();
        StringBuilder key = new StringBuilder();
        JsonArray list = new JsonArray();
        for (AABB box : boxes) {
            double[] v = {box.minX, box.minY, box.minZ, box.maxX, box.maxY, box.maxZ};
            JsonArray array = new JsonArray();
            for (double d : v) {
                double rounded = Math.round(d * 1e6) / 1e6;
                array.add(rounded);
                key.append(rounded).append(',');
            }
            list.add(array);
            key.append(';');
        }
        Integer id = shapeIds.get(key.toString());
        if (id == null) {
            id = shapes.size();
            shapeIds.put(key.toString(), id);
            shapes.add(list);
        }
        return id;
    }

    /**
     * Block sounds changed shape between releases: through 26.3 a state has a {@code SoundType} object; from 26.4
     * it names an entry of the data-driven {@code block_sound_set} registry. Reflection keeps one probe source
     * compiling against both.
     */
    private static final Method GET_SOUND_TYPE = method(BlockState.class, "getSoundType");
    private static final Method GET_SOUNDS = method(BlockState.class, "getSounds");

    private static Method method(Class<?> type, String name) {
        try {
            return type.getMethod(name);
        } catch (NoSuchMethodException absent) {
            return null;
        }
    }

    private static Object call(Method method, Object target) {
        try {
            return method.invoke(target);
        } catch (ReflectiveOperationException exception) {
            throw new IllegalStateException(exception);
        }
    }

    private static Object call(Object target, String name) {
        Method method = method(target.getClass(), name);
        if (method == null) {
            throw new IllegalStateException(target.getClass() + " has no " + name + "()");
        }
        return call(method, target);
    }

    private static String eventName(Object soundEvent) {
        return ((net.minecraft.resources.Identifier) call(soundEvent, "location")).getPath();
    }

    /** The state's sound set registry entry, or {@code none}. */
    private static String soundSet(BlockState state) {
        java.util.Optional<?> key = (java.util.Optional<?>) call(GET_SOUNDS, state);
        return key.map(k -> ((net.minecraft.resources.Identifier) call(k, "identifier")).getPath()).orElse("none");
    }

    private int sound(Object type) {
        JsonObject entry = new JsonObject();
        entry.addProperty("break", eventName(call(type, "getBreakSound")));
        entry.addProperty("step", eventName(call(type, "getStepSound")));
        entry.addProperty("place", eventName(call(type, "getPlaceSound")));
        entry.addProperty("hit", eventName(call(type, "getHitSound")));
        entry.addProperty("fall", eventName(call(type, "getFallSound")));
        entry.addProperty("volume", (Float) call(type, "getVolume"));
        entry.addProperty("pitch", (Float) call(type, "getPitch"));
        String key = entry.toString();
        Integer id = soundIds.get(key);
        if (id == null) {
            id = sounds.size();
            soundIds.put(key, id);
            sounds.add(entry);
        }
        return id;
    }

    private static String fluid(FluidState fluid) {
        return BuiltInRegistries.FLUID.getKey(fluid.getType()).getPath();
    }
}
