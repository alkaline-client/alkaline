package alkaline.protocol.modern;

import alkaline.version.ItemTable;
import alkaline.version.VersionData;

/**
 * Local player combat, attack cooldown, item use, shield blocking and spear attacks for 26.x, ported from 26.3
 * {@code Player.getAttackStrengthScale}, {@code Player.cannotAttackWithItem}, {@code LivingEntity.isBlocking},
 * {@code MultiPlayerGameMode.attack} / {@code piercingAttack} and {@code Minecraft.startAttack} / {@code startUseItem}.
 *
 * <p>Game-thread state: tick once per 20 Hz client tick and feed the active item-use state to
 * {@link ModernMovement#usingItem(boolean, float, boolean)}.
 */
public final class ModernCombat {
    /** Outcome of a left-click attack press. */
    public enum AttackKind {
        /** Blocked by {@code minimum_attack_charge} or an item cooldown on a piercing weapon. */
        BLOCKED,
        /** Spear jab ({@code piercing_weapon}): send {@link ModernSession#sendStab()}. */
        STAB,
        /** Ordinary melee hit on an entity: send {@link ModernSession#sendAttack(int)}. */
        ENTITY,
        /** Missed / air punch: send {@link ModernSession#sendPunch()}. */
        PUNCH
    }

    private final ItemTable items;
    private final String[] itemNames;
    private int attackStrengthTicker;
    private int itemSwapTicker;
    private int lastHeldItem = -1;
    private int lastHeldSlot = -1;
    private int missTime;
    private int rightClickDelay;

    // Active right-click item use (eating, drinking, shield blocking, bow drawing, spear charging)
    private boolean using;
    private int useHand = ModernSession.HAND_MAIN;
    private int useSlot = -1;
    private int useItemId = -1;
    private int useDuration;
    private int useTicks;
    private String useAnimation = "none";
    private float useSpeedMultiplier = 0.2F;
    private boolean useCanSprint;
    private float blockDelaySeconds = Float.NaN;

    // Visual hand swing state (0..1 progress over swingDuration ticks)
    private int swingTicks;
    private int swingDuration = 6;
    private int swingHand = ModernSession.HAND_MAIN;
    private float prevSwingProgress;

    public ModernCombat(VersionData version) {
        this.items = version.items();
        this.itemNames = version.registries().get("item").names().toArray(String[]::new);
    }

    /** Advances attack charge, item-use timer, click delays and hand swing by one 20 Hz client tick. */
    public void tick(ModernInventory inventory, ModernAttributes attributes, ModernMovement movement) {
        tickInputDelays();
        tickEntity(inventory, attributes, movement);
    }

    /**
     * Decrements {@code missTime} and {@code rightClickDelay} before keybind handling, matching 26.3/26.4
     * {@code Minecraft.tick()} so held right-click repeats every 4 ticks rather than 3.
     */
    public void tickInputDelays() {
        if (missTime > 0) {
            missTime--;
        }
        if (rightClickDelay > 0) {
            rightClickDelay--;
        }
    }

    /**
     * Advances {@code LivingEntity.tick()} combat state (attack strength, swap ticker, swing animation and
     * item-use state) after keybind handling and before {@link ModernMovement#tick}.
     */
    public void tickEntity(ModernInventory inventory, ModernAttributes attributes, ModernMovement movement) {
        attackStrengthTicker++;
        itemSwapTicker++;
        prevSwingProgress = swingProgress();
        if (swingTicks > 0) {
            swingTicks--;
        }

        int heldSlot = inventory.heldSlot();
        ModernItemStack held = inventory.heldItem();
        int heldId = held == null ? -1 : held.item();
        if (lastHeldSlot == -1) {
            lastHeldSlot = heldSlot;
            lastHeldItem = heldId;
        } else if (heldSlot != lastHeldSlot || heldId != lastHeldItem) {
            lastHeldSlot = heldSlot;
            lastHeldItem = heldId;
            resetAttackStrengthTicker();
        }

        if (using) {
            boolean slotSwitched = useHand == ModernSession.HAND_MAIN && useSlot >= 0 && heldSlot != useSlot;
            ModernItemStack active = useHand == ModernSession.HAND_MAIN ? held
                    : inventory.playerSlot(ModernInventory.OFFHAND);
            if (slotSwitched || active == null || active.item() != useItemId) {
                stopUsingItem();
            } else {
                // LivingEntity.updateUsingItem does not complete item use on the client: wait for server
                // EntityEvent(9) or DATA_LIVING_ENTITY_FLAGS so item-use slowdown stays synced under latency.
                useTicks++;
            }
        }
        movement.usingItem(using, useSpeedMultiplier, useCanSprint);
    }

    /** Clears combat, cooldown and item-use state (JoinGame / Reconfigured). */
    public void reset() {
        attackStrengthTicker = 0;
        itemSwapTicker = 0;
        lastHeldItem = -1;
        lastHeldSlot = -1;
        missTime = 0;
        rightClickDelay = 0;
        swingTicks = 0;
        swingDuration = 6;
        swingHand = ModernSession.HAND_MAIN;
        prevSwingProgress = 0.0F;
        stopUsingItem();
    }

    /**
     * Synchronizes item-use state from {@code DATA_LIVING_ENTITY_FLAGS} (26.4 {@code LocalPlayer.onSyncedDataUpdated}):
     * bit 0 is using item, bit 1 selects offhand over main hand.
     */
    public void syncLivingFlags(int flags, ModernInventory inventory, ModernMovement movement) {
        boolean serverUsing = (flags & 1) != 0;
        int serverHand = (flags & 2) != 0 ? ModernSession.HAND_OFF : ModernSession.HAND_MAIN;
        if (serverUsing && !using) {
            ModernItemStack active = serverHand == ModernSession.HAND_MAIN ? inventory.heldItem()
                    : inventory.playerSlot(ModernInventory.OFFHAND);
            if (active != null) {
                beginUsing(serverHand, serverHand == ModernSession.HAND_MAIN ? inventory.heldSlot() : -1, active);
                movement.usingItem(using, useSpeedMultiplier, useCanSprint);
            }
        } else if (!serverUsing && using) {
            stopUsingItem();
            movement.usingItem(false, 0.2F, false);
        }
    }

    /**
     * Whether {@code target} is a legal melee attack target (26.4 {@code ServerGamePacketListenerImpl.handleAttack}
     * disconnects the client if it attacks self or a non-attackable entity such as an item or experience orb).
     */
    public static boolean canAttack(ModernEntities.Entity target, int selfEntityId) {
        if (target == null || target.id() == selfEntityId) {
            return false;
        }
        alkaline.version.EntityTable.Facts facts = target.facts();
        return facts != null && !Boolean.FALSE.equals(facts.attackable());
    }

    /**
     * Whether a melee hit on {@code target} triggers 26.3/26.4 {@code Player.causeExtraKnockback} (0.6x horizontal
     * velocity and ending sprint) on the client. Must be evaluated BEFORE resetting {@code attackStrengthTicker}.
     *
     * <p>In 26.3/26.4 {@code Player.attack}, {@code target.hurtOrSimulate} delegates on the client to
     * {@code Entity.hurtClient}, which returns true for {@code RemotePlayer} (PvP), {@code VehicleEntity},
     * {@code EndCrystal}, {@code BlockAttachedEntity}/{@code ItemFrame}, and {@code ShulkerBullet}, and false for
     * ordinary mobs ({@code LivingEntity} does not override {@code hurtClient}).
     */
    public boolean shouldApplyAttackSlowdown(ModernItemStack held, ModernEntities.Entity target,
                                             ModernAttributes attributes, ModernMovement movement,
                                             ServerRegistries registries) {
        if (target == null || target.facts() == null) {
            return false;
        }
        if (!target.isPlayer() && !target.facts().hurtClient()) {
            return false;
        }
        if (attributes.value(ModernAttributes.ATTACK_DAMAGE) <= 0.0) {
            return false;
        }
        boolean strong = attackStrengthScale(attributes, 0.5F) > 0.9F;
        boolean sprintKnockback = movement.sprinting() && strong;
        double knockback = attributes.value(ModernAttributes.ATTACK_KNOCKBACK)
                + knockbackEnchantment(held, registries);
        return sprintKnockback || knockback > 0.0;
    }

    private static int knockbackEnchantment(ModernItemStack stack, ServerRegistries registries) {
        if (stack == null || registries == null) {
            return 0;
        }
        int id = registries.id("enchantment", "knockback");
        return id >= 0 ? stack.enchantments().getOrDefault(id, 0) : 0;
    }

    /** 26.3 {@code Player.getCurrentItemAttackStrengthDelay}: ticks to reach full attack charge. */
    public float attackStrengthDelay(ModernAttributes attributes) {
        double speed = attributes.value(ModernAttributes.ATTACK_SPEED);
        return speed <= 0.0 ? Float.POSITIVE_INFINITY : (float) (20.0 / speed);
    }

    /** 26.3 {@code Player.getAttackStrengthScale(adjustTicks)}: 0..1 attack charge meter. */
    public float attackStrengthScale(ModernAttributes attributes, float adjustTicks) {
        float delay = attackStrengthDelay(attributes);
        if (!Float.isFinite(delay) || delay <= 0.0F) {
            return 1.0F;
        }
        return Math.clamp((attackStrengthTicker + adjustTicks) / delay, 0.0F, 1.0F);
    }

    /** 26.3 {@code Player.cannotAttackWithItem(stack, extraTicks)}: true when below {@code minimum_attack_charge}. */
    public boolean cannotAttackWithItem(ModernItemStack stack, ModernAttributes attributes, int extraTicks) {
        float minCharge = minimumAttackCharge(stack);
        if (minCharge <= 0.0F) {
            return false;
        }
        float delay = attackStrengthDelay(attributes);
        if (!Float.isFinite(delay) || delay <= 0.0F) {
            return false;
        }
        return (attackStrengthTicker + extraTicks) / delay < minCharge;
    }

    /** Resets both attack strength and swap animation tickers (slot/item change). */
    public void resetAttackStrengthTicker() {
        attackStrengthTicker = 0;
        itemSwapTicker = 0;
    }

    /** Resets only the attack strength ticker (on attack/punch). */
    public void resetOnlyAttackStrengthTicker() {
        attackStrengthTicker = 0;
    }

    /** Clears missTime when left-click is released (26.3/26.4 {@code Minecraft.continueAttack(!down)}). */
    public void clearMissTime() {
        missTime = 0;
    }

    /** Whether a left-click attack press is currently blocked by missTime or {@code minimum_attack_charge}. */
    public boolean isAttackBlocked(ModernItemStack held, ModernAttributes attributes) {
        return missTime > 0 || cannotAttackWithItem(held, attributes, 0);
    }

    /** Whether {@code stack} carries the 26.3/26.4 {@code piercing_weapon} component (spear jab). */
    public boolean isPiercingWeapon(ModernItemStack stack) {
        if (stack == null) {
            return false;
        }
        ItemTable.Facts facts = items.facts(stack.item());
        return !stack.components().removed().contains("piercing_weapon")
                && (stack.has("piercing_weapon") || facts.piercingWeapon() != null);
    }

    /**
     * Returns the riptide enchantment level when releasing {@code stack} after {@code ticksHeld} triggers a vanilla
     * riptide spin launch (26.3/26.4 {@code TridentItem.releaseUsing}), or 0 otherwise.
     */
    public int riptideLevelForRelease(ModernItemStack stack, int ticksHeld, boolean inWaterOrRain,
                                      boolean riding, ServerRegistries registries) {
        if (stack == null || ticksHeld < 10 || !inWaterOrRain || riding || registries == null) {
            return 0;
        }
        if (!"trident".equals(itemName(stack.item()))) {
            return 0;
        }
        ItemTable.Facts facts = items.facts(stack.item());
        int maxDamage = stack.maxDamage() >= 0 ? stack.maxDamage() : facts.maxDamage();
        if (maxDamage > 0 && stack.damage() >= maxDamage - 1) {
            return 0;
        }
        int riptideId = registries.id("enchantment", "riptide");
        return riptideId >= 0 ? stack.enchantments().getOrDefault(riptideId, 0) : 0;
    }

    /**
     * Evaluates a left-click attack press (26.3 {@code Minecraft.startAttack}): checks {@code minimum_attack_charge},
     * {@code piercing_weapon} (spear jab), entity hit vs air punch, updates swing and cooldown tickers, and returns
     * which packet the caller should send.
     */
    public AttackKind tryAttack(ModernItemStack held, ModernEntities.Entity target, ModernAttributes attributes,
                                ModernCooldowns cooldowns, boolean creative) {
        if (missTime > 0) {
            return AttackKind.BLOCKED;
        }
        if (cannotAttackWithItem(held, attributes, 0)) {
            return AttackKind.BLOCKED;
        }
        if (held != null && isPiercingWeapon(held)) {
            ItemTable.Facts facts = items.facts(held.item());
            String group = cooldownGroup(held, facts);
            if (group != null && cooldowns.remaining(group, 0.0F) > 0.0F) {
                return AttackKind.BLOCKED;
            }
            startSwing(ModernSession.HAND_MAIN, facts.attackAnimation().duration());
            resetOnlyAttackStrengthTicker();
            return AttackKind.STAB;
        }
        ItemTable.Swing swing = held == null ? items.facts(-1).attackAnimation() : items.facts(held.item()).attackAnimation();
        startSwing(ModernSession.HAND_MAIN, swing.duration());
        if (target != null) {
            resetOnlyAttackStrengthTicker();
            return AttackKind.ENTITY;
        }
        if (!creative) {
            missTime = 10;
        }
        resetOnlyAttackStrengthTicker();
        return AttackKind.PUNCH;
    }

    private static final String[] USE_ANIMATIONS = {
            "none", "eat", "drink", "block", "bow", "trident", "crossbow", "spyglass", "toot_horn", "brush", "bundle",
            "spear"
    };

    /**
     * Starts using an item in {@code hand} (food, potion, shield, bow, crossbow, spear charge) if the item has a
     * positive or user-controlled use duration, and records its {@code use_effects} and {@code blocks_attacks} delay.
     * Returns true when continuous item use started (caller sends {@code ServerboundUseItemPacket}).
     */
    public boolean startUsingItem(int hand, ModernItemStack stack, ModernCooldowns cooldowns) {
        return startUsingItem(hand, stack, cooldowns, null, 0, true, true, null);
    }

    /**
     * Starts using an item in {@code hand} only when vanilla's client/server preconditions succeed (hunger for food,
     * arrows for bow/crossbow, uncharged crossbow, unbroken/wet trident), preventing client/server NoSlow desyncs.
     */
    public boolean startUsingItem(int hand, ModernItemStack stack, ModernCooldowns cooldowns, ModernInventory inventory,
                                  int food, boolean creative, boolean inWaterOrRain, ServerRegistries registries) {
        if (stack == null) {
            return false;
        }
        ItemTable.Facts facts = items.facts(stack.item());
        String group = cooldownGroup(stack, facts);
        if (group != null && cooldowns.remaining(group, 0.0F) > 0.0F) {
            return false;
        }
        if (!canBeginContinuousUse(stack, facts, inventory, food, creative, inWaterOrRain, registries)) {
            return false;
        }
        int heldSlot = hand == ModernSession.HAND_MAIN && inventory != null ? inventory.heldSlot() : -1;
        beginUsing(hand, heldSlot, stack);
        rightClickDelay = 4;
        return true;
    }

    private void beginUsing(int hand, int slot, ModernItemStack stack) {
        ItemTable.Facts facts = items.facts(stack.item());
        int patchedTicks = stack.consumableTicks();
        int duration = patchedTicks >= 0 ? patchedTicks : facts.useDuration();
        int animId = stack.consumableAnimation();
        String animation = animId >= 0 && animId < USE_ANIMATIONS.length ? USE_ANIMATIONS[animId] : facts.useAnimation();
        if ("none".equals(animation) && (stack.has("blocks_attacks") || facts.blocksAttacks() != null)) {
            animation = "block";
        }
        using = true;
        useHand = hand;
        useSlot = slot;
        useItemId = stack.item();
        useDuration = duration;
        useTicks = 0;
        useAnimation = animation != null ? animation : "none";
        ItemTable.UseEffects effects = effectiveUseEffects(stack, facts);
        useSpeedMultiplier = effects != null ? effects.speedMultiplier() : 0.2F;
        useCanSprint = effects != null && effects.canSprint();
        ItemTable.BlocksAttacks blocks = effectiveBlocksAttacks(stack, facts);
        blockDelaySeconds = blocks != null ? blocks.blockDelaySeconds() : Float.NaN;
    }

    private boolean canBeginContinuousUse(ModernItemStack stack, ItemTable.Facts facts, ModernInventory inventory,
                                          int food, boolean creative, boolean inWaterOrRain,
                                          ServerRegistries registries) {
        int patchedTicks = stack.consumableTicks();
        int duration = patchedTicks >= 0 ? patchedTicks : facts.useDuration();
        int animId = stack.consumableAnimation();
        String animation = animId >= 0 && animId < USE_ANIMATIONS.length ? USE_ANIMATIONS[animId] : facts.useAnimation();
        if ("none".equals(animation) && (stack.has("blocks_attacks") || facts.blocksAttacks() != null)) {
            animation = "block";
        }
        boolean usable = duration != 0 || !"none".equals(animation)
                || stack.has("consumable") || stack.has("blocks_attacks") || stack.has("kinetic_weapon");
        if (!usable) {
            return false;
        }
        String name = itemName(stack.item());
        if ("bow".equals(name)) {
            return creative || hasProjectile(inventory, false);
        }
        if ("crossbow".equals(name)) {
            if (stack.component("charged_projectiles") instanceof java.util.List<?> charged && !charged.isEmpty()) {
                return false; // fires immediately rather than entering continuous draw
            }
            return creative || hasProjectile(inventory, true);
        }
        if ("trident".equals(name)) {
            int maxDamage = stack.maxDamage() >= 0 ? stack.maxDamage() : facts.maxDamage();
            if (maxDamage > 0 && stack.damage() >= maxDamage - 1) {
                return false;
            }
            if (registries != null) {
                int riptide = registries.id("enchantment", "riptide");
                if (riptide >= 0 && stack.enchantments().getOrDefault(riptide, 0) > 0 && !inWaterOrRain) {
                    return false;
                }
            }
            return true;
        }
        if ("eat".equals(animation) || stack.has("food")) {
            boolean alwaysEat = isAlwaysEdible(stack, name);
            if (!creative && !alwaysEat && food >= 20) {
                return false;
            }
        }
        return true;
    }

    private boolean isAlwaysEdible(ModernItemStack stack, String name) {
        if (stack.component("food") instanceof java.util.List<?> foodProp && foodProp.size() >= 3
                && foodProp.get(2) instanceof Boolean canAlwaysEat) {
            return canAlwaysEat;
        }
        return "golden_apple".equals(name) || "enchanted_golden_apple".equals(name)
                || "chorus_fruit".equals(name) || "ominous_bottle".equals(name)
                || "honey_bottle".equals(name) || "milk_bucket".equals(name);
    }

    private boolean hasProjectile(ModernInventory inventory, boolean allowFirework) {
        if (inventory == null) {
            return true;
        }
        for (int slot = 9; slot < ModernInventory.PLAYER_SLOTS; slot++) {
            ModernItemStack s = inventory.playerSlot(slot);
            if (s == null) {
                continue;
            }
            String n = itemName(s.item());
            if ("arrow".equals(n) || "spectral_arrow".equals(n) || "tipped_arrow".equals(n)) {
                return true;
            }
            if (allowFirework && slot == ModernInventory.OFFHAND && "firework_rocket".equals(n)) {
                return true;
            }
        }
        return false;
    }

    private String itemName(int itemId) {
        return itemId >= 0 && itemId < itemNames.length ? itemNames[itemId] : null;
    }

    /** Whether {@code stack} has a continuous right-click use action (food, drink, shield, bow, spear, spyglass). */
    public boolean hasContinuousUse(ModernItemStack stack) {
        if (stack == null) {
            return false;
        }
        ItemTable.Facts facts = items.facts(stack.item());
        return stack.consumableTicks() >= 0 || facts.useDuration() != 0
                || !"none".equals(facts.useAnimation())
                || stack.has("consumable") || stack.has("blocks_attacks") || stack.has("kinetic_weapon");
    }

    /** Ends active item use (player released right-click or switched slots). */
    public void stopUsingItem() {
        using = false;
        useSlot = -1;
        useItemId = -1;
        useTicks = 0;
        useDuration = 0;
        useAnimation = "none";
        useSpeedMultiplier = 0.2F;
        useCanSprint = false;
        blockDelaySeconds = Float.NaN;
    }

    /** Whether the player is currently holding right-click use on an item. */
    public boolean isUsingItem() {
        return using;
    }

    public int useHand() {
        return useHand;
    }

    public int useItemId() {
        return useItemId;
    }

    public int useDuration() {
        return useDuration;
    }

    public int useTicks() {
        return useTicks;
    }

    public String useAnimation() {
        return useAnimation;
    }

    /** Whether a shield (or {@code blocks_attacks} item) is actively blocking (past {@code blockDelaySeconds}). */
    public boolean isBlocking() {
        return using && !Float.isNaN(blockDelaySeconds) && useTicks >= Math.round(blockDelaySeconds * 20.0F);
    }

    /** Whether an attack right now satisfies 26.3 {@code Player.canCriticalAttack}. */
    public boolean wouldCritical(ModernMovement movement, ModernAttributes attributes) {
        return attackStrengthScale(attributes, 0.5F) > 0.9F
                && movement.fallDistance() > 0.0F
                && !movement.onGround()
                && !movement.inWater()
                && !movement.sprinting();
    }

    public int rightClickDelay() {
        return rightClickDelay;
    }

    public void setRightClickDelay(int ticks) {
        this.rightClickDelay = ticks;
    }

    /** Starts a hand swing animation of {@code duration} ticks (defaults to 6 if <= 0). */
    public void startSwing(int hand, int duration) {
        swingHand = hand;
        swingDuration = Math.max(1, duration > 0 ? duration : 6);
        swingTicks = swingDuration;
    }

    /** Normalized swing progress 0..1 (0 when idle). */
    public float swingProgress() {
        return swingTicks <= 0 ? 0.0F : 1.0F - (float) swingTicks / swingDuration;
    }

    /** Interpolated swing progress 0..1 for first-person hand rendering. */
    public float swingProgress(float partialTick) {
        float current = swingProgress();
        float delta = current - prevSwingProgress;
        if (delta < 0.0F) {
            delta += 1.0F;
        }
        return swingTicks <= 0 && prevSwingProgress == 0.0F ? 0.0F : Math.clamp(prevSwingProgress + delta * partialTick, 0.0F, 1.0F);
    }

    public int swingHand() {
        return swingHand;
    }

    /** Cooldown group name (without {@code minecraft:}) for a stack, or null when unmapped. */
    public String cooldownGroup(ModernItemStack stack, ItemTable.Facts facts) {
        if (stack.component("use_cooldown") instanceof java.util.List<?> list && list.size() >= 2
                && list.get(1) instanceof String group) {
            return ServerRegistries.shorten(group);
        }
        if (facts.useCooldown() != null && facts.useCooldown().group() != null) {
            return ServerRegistries.shorten(facts.useCooldown().group());
        }
        int id = stack.item();
        return id >= 0 && id < itemNames.length ? itemNames[id] : null;
    }

    private float minimumAttackCharge(ModernItemStack stack) {
        if (stack == null) {
            return 0.0F;
        }
        if (stack.components().removed().contains("minimum_attack_charge")) {
            return 0.0F;
        }
        if (stack.component("minimum_attack_charge") instanceof Number value) {
            return value.floatValue();
        }
        return items.facts(stack.item()).minimumAttackCharge();
    }

    private static ItemTable.UseEffects effectiveUseEffects(ModernItemStack stack, ItemTable.Facts facts) {
        if (stack.components().removed().contains("use_effects")) {
            return null;
        }
        if (stack.component("use_effects") instanceof java.util.List<?> list && list.size() >= 3) {
            return new ItemTable.UseEffects(Boolean.TRUE.equals(list.get(0)), ((Number) list.get(2)).floatValue());
        }
        return facts.useEffects();
    }

    private static ItemTable.BlocksAttacks effectiveBlocksAttacks(ModernItemStack stack, ItemTable.Facts facts) {
        if (stack.components().removed().contains("blocks_attacks")) {
            return null;
        }
        if (stack.component("blocks_attacks") instanceof java.util.List<?> list && list.size() >= 2) {
            return new ItemTable.BlocksAttacks(((Number) list.get(0)).floatValue(),
                    ((Number) list.get(1)).floatValue());
        }
        return facts.blocksAttacks();
    }
}
