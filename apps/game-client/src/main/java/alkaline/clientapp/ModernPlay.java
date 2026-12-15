package alkaline.clientapp;

import alkaline.audio.AudioEngine;
import alkaline.client.settings.ClientSettings;
import alkaline.config.ConfigSnapshot;
import alkaline.game.data.nbt.Nbt;
import alkaline.protocol.modern.ChunkColumn;
import alkaline.protocol.modern.ClientOptions;
import alkaline.protocol.modern.ModernAttributes;
import alkaline.protocol.modern.ModernBlockEntities;
import alkaline.protocol.modern.ModernBossBars;
import alkaline.protocol.modern.ModernCombat;
import alkaline.protocol.modern.ModernCooldowns;
import alkaline.protocol.modern.ModernDigging;
import alkaline.protocol.modern.ModernEntities;
import alkaline.protocol.modern.ModernInventory;
import alkaline.protocol.modern.ModernItemStack;
import alkaline.protocol.modern.ModernMovement;
import alkaline.protocol.modern.ModernPicker;
import alkaline.protocol.modern.ModernPlayerList;
import alkaline.protocol.modern.ModernScoreboard;
import alkaline.protocol.modern.ModernSession;
import alkaline.protocol.modern.Text;
import alkaline.renderer.world.Dimension;
import java.io.IOException;
import java.util.ArrayDeque;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;

/**
 * A 26.3+ server session in play (decision 0029): the session, ported 26.3 movement, voxel/entity crosshair picking,
 * combat (attack cooldown, spear stabs, shield blocking, item use), block breaking with prediction sequences, sounds,
 * chat, and the HUD state 26.3's {@code Hud} keeps. Paired with {@link ModernGameView} when a 26.3 client jar is
 * available, otherwise falls back to HUD preview over the menu background. Render thread only.
 */
public final class ModernPlay implements AutoCloseable {
    /** A chat line (section-formatted text), optional raw NBT component for click/hover actions, tick and serial. */
    record ChatLine(String text, Nbt component, long tick, long serial) {
    }

    /** Callback for local block breaking and hitting visual feedback (debris particles). */
    interface DigFeedback {
        void blockBroken(int x, int y, int z, int state);

        void blockHit(int x, int y, int z, int state, int direction);
    }

    /** Active mob effect on the local player for HUD display. */
    record Effect(int id, int amplifier, int ticksLeft) {
    }

    /** What the death screen needs: called when the player dies, and when they are alive again. */
    interface Life {
        void died(boolean hardcore);

        void alive();
    }

    private static final int MAX_CHAT = 100;
    // Hud.setOverlayMessage and Hud.resetTitleTimes
    private static final int ACTION_BAR_TICKS = 60;
    private static final int TITLE_FADE_IN = 10;
    private static final int TITLE_STAY = 70;
    private static final int TITLE_FADE_OUT = 20;
    /** BossHealthOverlay's segment counts by overlay (progress, notched 6, 10, 12 and 20). */
    private static final int[] NOTCHES = {0, 6, 10, 12, 20};

    private final ModernSession session;
    private final ModernMovement movement;
    private final ModernPicker picker;
    private final ModernCombat combat;
    private final ModernDigging digging;
    private final ModernCooldowns cooldowns = new ModernCooldowns();
    private final ModernPlayerList players = new ModernPlayerList();
    private final ModernScoreboard scoreboard = new ModernScoreboard();
    private final ModernBossBars bossBars = new ModernBossBars();
    private final Consumer<String> ended;
    private final Life life;
    private final ModernSounds sounds;
    private final int elytraItem;
    private final int leatherBootsItem;
    private final int poisonEffectId;
    private final int witherEffectId;
    private final int hungerEffectId;
    private final int regenerationEffectId;
    private final int nightVisionEffectId;
    private final int blindnessEffectId;
    private final int darknessEffectId;
    private final int nauseaEffectId;
    private final ArrayDeque<ChatLine> chat = new ArrayDeque<>();
    private final java.util.Map<Integer, Effect> activeEffects = new java.util.LinkedHashMap<>();
    private int chatVersion;
    private long chatSerial;
    private boolean gone;
    private int ticksFrozen;
    private int suggestionId;
    private boolean playerInventoryOpen;
    private boolean serverContainerOpen;
    private Consumer<List<String>> tabCompleted = matches -> {};
    private Runnable containerOpened = () -> {};
    private Runnable containerClosed = () -> {};
    private Consumer<ModernSession.Transfer> transferred = transfer -> {};
    private Consumer<String[]> signEditorOpened = lines -> {};
    private Consumer<UUID> resourcePackPopped = id -> {};
    private Consumer<ModernSession.Event> viewEvents = event -> {};
    private DigFeedback digFeedback;

    // Pending sign editor target
    private boolean editingSign;
    private int signX;
    private int signY;
    private int signZ;
    private boolean signFront = true;

    // Container pointer & drag state (mirrors WindowInput)
    private static final long DOUBLE_CLICK_MILLIS = 250L;
    private int hoveredSlot = -1;
    private boolean dragSplitting;
    private int dragButton;
    private int dragLimit;
    private final LinkedHashSet<Integer> dragSlots = new LinkedHashSet<>();
    private boolean ignoreMouseUp;
    private boolean doubleClick;
    private int lastClickSlot = Integer.MIN_VALUE;
    private long lastClickTime;
    private int lastClickButton = -1;
    private String anvilName = "";
    private int selectedTrade;

    /** Queued user actions collected between ticks and flushed inside {@link #tick} before movement/TickEnd. */
    private sealed interface PendingAction {
        record Attack() implements PendingAction {}
        record Use() implements PendingAction {}
        record PickItem(boolean includeData) implements PendingAction {}
        record DropHeld(boolean wholeStack) implements PendingAction {}
        record SwapOffhand() implements PendingAction {}
        record SelectSlot(int slot) implements PendingAction {}
        record ClickContainer(int containerId, int slot, int button, ModernSession.ClickType type)
                implements PendingAction {}
        record CloseContainer(int containerId) implements PendingAction {}
        record Enchant(int containerId, int option) implements PendingAction {}
        record SelectTrade(int index) implements PendingAction {}
        record Rename(String name) implements PendingAction {}
        record Beacon(Integer primary, Integer secondary) implements PendingAction {}
        record SignDone(int x, int y, int z, boolean front, String[] lines) implements PendingAction {}
        record Respawn() implements PendingAction {}
    }

    private final ArrayDeque<PendingAction> pendingActions = new ArrayDeque<>();
    // Fractional mouse count accumulator used while zooming so emitted deltas stay exact vanilla GCD steps
    private double zoomAccumX;
    private double zoomAccumY;

    // Last sent view distance so ClientOptions updates when settings change
    private int sentRenderDistance = -1;

    private long ticks;
    private long worldTime = 6000L;
    private Dimension dimension = Dimension.OVERWORLD;
    private boolean flat;
    private float rain;
    private float thunder;
    private int worldGeneration;

    private float yaw;
    private float pitch;
    private double previousX;
    private double previousY;
    private double previousZ;
    private double previousEyeY;
    private boolean placed;
    private boolean loaded;
    private boolean dead;
    private boolean hardcore;
    private boolean sprintToggles;
    private boolean sneakToggles;
    private boolean sprintToggled;
    private boolean sneakToggled;
    private float health = 20f;
    private float absorption;
    private int hurtTicks;
    private float hurtYaw;
    private int food = 20;
    private float saturation = 5f;
    private int air = 300;
    private float experience;
    private int level;
    private int gameMode;
    private int selected;
    private int vehicleId = -1;
    private int cameraEntityId = -1;
    private String deathMessage = "";
    private ModernPicker.Pick pick = ModernPicker.Pick.MISS;

    // Combat / PvP HUD tracking (reach, combo, recent target)
    private int targetEntityId = -1;
    private long targetUpdatedMillis;
    private int pendingTargetId = -1;
    private long pendingAttackMillis;
    private double lastReach;
    private long reachMillis;
    private int combo;
    private int comboTargetId = -1;
    private long comboMillis;

    private String title = "";
    private String subtitle = "";
    private int titleTicks;
    private int fadeIn = TITLE_FADE_IN;
    private int stay = TITLE_STAY;
    private int fadeOut = TITLE_FADE_OUT;
    private String actionBar = "";
    private int actionBarTicks;

    ModernPlay(ModernSession session, Consumer<String> ended, Life life) {
        this(session, ended, life, null);
    }

    ModernPlay(ModernSession session, Consumer<String> ended, Life life, AudioEngine audio) {
        this.session = session;
        this.ended = ended;
        this.life = life;
        this.sounds = audio != null ? new ModernSounds(audio, session) : null;
        this.movement = new ModernMovement(session.version(), session.registries(), session.world(),
                session.entities());
        this.movement.setEntityPushFilter(this::canPushEntity);
        this.picker = new ModernPicker(session.version());
        this.combat = new ModernCombat(session.version());
        this.digging = new ModernDigging(session.version(), session.registries());
        var itemRegistry = session.version().registries().get("item");
        this.elytraItem = itemRegistry.id("elytra");
        this.leatherBootsItem = itemRegistry.id("leather_boots");
        var effectRegistry = session.version().registries().get("mob_effect");
        this.poisonEffectId = effectRegistry.id("poison");
        this.witherEffectId = effectRegistry.id("wither");
        this.hungerEffectId = effectRegistry.id("hunger");
        this.regenerationEffectId = effectRegistry.id("regeneration");
        this.nightVisionEffectId = effectRegistry.id("night_vision");
        this.blindnessEffectId = effectRegistry.id("blindness");
        this.darknessEffectId = effectRegistry.id("darkness");
        this.nauseaEffectId = effectRegistry.id("nausea");
    }

    // ---- the tick -------------------------------------------------------------------------------------------

    /**
     * One client tick: the server's events in order, then HUD/combat/cooldown timers, then (once the server has
     * placed the player) one tick of movement, held digging/use handling, movement packets and Client Tick End.
     */
    void tick(boolean controls, ConfigSnapshot settings, boolean[] keys, boolean[] buttons) {
        session.drainEvents(this::apply);
        if (gone) {
            return;
        }
        boolean active = controls && !dead && !containerOpen();
        ModernMovement.Input moveInput = active ? input(settings, keys, buttons) : ModernMovement.Input.NONE;
        boolean attackHeld = active && PlaySession.held(settings.get(ClientSettings.KEY_ATTACK), keys, buttons);
        boolean useHeld = active && PlaySession.held(settings.get(ClientSettings.KEY_USE), keys, buttons);
        tickAfterDrain(controls, settings, moveInput, attackHeld, useHeld);
    }

    /** Headless tick entry point for unit tests (avoids native SDL scancode lookup). */
    void tick(boolean controls, ConfigSnapshot settings, ModernMovement.Input moveInput,
              boolean attackHeld, boolean useHeld) {
        session.drainEvents(this::apply);
        if (gone) {
            return;
        }
        tickAfterDrain(controls, settings, moveInput, attackHeld, useHeld);
    }

    private void tickAfterDrain(boolean controls, ConfigSnapshot settings, ModernMovement.Input moveInput,
                                boolean attackHeld, boolean useHeld) {
        ticks++;
        worldTime++;
        cooldowns.tick();
        if (!activeEffects.isEmpty()) {
            var it = activeEffects.values().iterator();
            while (it.hasNext()) {
                Effect e = it.next();
                if (e.ticksLeft() > 0) {
                    int remaining = e.ticksLeft() - 1;
                    if (remaining <= 0) {
                        it.remove();
                    } else {
                        activeEffects.put(e.id(), new Effect(e.id(), e.amplifier(), remaining));
                    }
                }
            }
        }
        if (hurtTicks > 0) {
            hurtTicks--;
        }
        if (actionBarTicks > 0) {
            actionBarTicks--;
        }
        if (titleTicks > 0 && --titleTicks <= 0) {
            title = "";
            subtitle = "";
        }
        if (!placed) {
            return;
        }
        try {
            if (!loaded && session.world().isLoaded(Math.floorDiv((int) Math.floor(movement.x()), 16),
                    Math.floorDiv((int) Math.floor(movement.z()), 16))) {
                loaded = true;
                session.sendPlayerLoaded();
            }
            int renderDistance = settings.get(ClientSettings.WORLD_RENDER_DISTANCE);
            if (sentRenderDistance < 0) {
                sentRenderDistance = renderDistance;
            } else if (renderDistance != sentRenderDistance) {
                sentRenderDistance = renderDistance;
                session.sendClientInformation(ClientOptions.defaults(renderDistance));
            }
            if (!loaded) {
                // Vanilla skips LocalPlayer.tick and sendChanges until hasClientLoaded(), but still ends the tick.
                pendingActions.clear();
                session.sendTickEnd();
                session.entities().tick();
                return;
            }

            // 1. Minecraft.tick: decrement click delays, flush carried slot, raycast, then handle actions BEFORE movement.
            combat.tickInputDelays();
            session.ensureCarriedItemSent();
            boolean active = controls && !dead && !containerOpen();
            pick = picker.pick(session.world(), session.entities(),
                    movement.x(), movement.eyeY(), movement.z(), yaw, pitch,
                    movement.attributes(), session.inventory().heldItem(), gameMode == 1);

            boolean effectiveAttackHeld = active && attackHeld;
            boolean effectiveUseHeld = active && useHeld;
            boolean attackedBlock = flushActions(active, effectiveUseHeld);

            if (!effectiveAttackHeld) {
                combat.clearMissTime();
            }
            if (active && !attackedBlock && effectiveAttackHeld && !combat.isUsingItem()
                    && !combat.isPiercingWeapon(session.inventory().heldItem()) && pick.hitBlock()) {
                ModernPicker.BlockHit b = pick.block();
                if (digging.continueDestroyBlock(session, session.world(), session.inventory(),
                        movement.attributes(), movement, b.x(), b.y(), b.z(), b.direction(), gameMode)) {
                    session.sendPunch();
                    combat.startSwing(ModernSession.HAND_MAIN, 6);
                }
            } else if (digging.isDestroying()) {
                digging.stopDestroyBlock(session);
                combat.resetAttackStrengthTicker();
            }
            session.ensureCarriedItemSent();

            // 2. Advance LivingEntity combat/item-use state and push active item-use slowdown before physics runs.
            combat.tickEntity(session.inventory(), movement.attributes(), movement);

            // 3. LocalPlayer.tick + sendChanges (strictly before ClientTickEnd).
            previousX = movement.x();
            previousY = movement.y();
            previousZ = movement.z();
            previousEyeY = movement.eyeY();
            updateEquipment();
            ModernMovement.Input effectiveInput = active ? moveInput : ModernMovement.Input.NONE;
            if (vehicleId >= 0) {
                ModernEntities.Entity vehicle = session.entities().get(vehicleId);
                movement.tickRiding(effectiveInput, yaw, pitch, vehicle);
                boolean authoritativeBoat = vehicle != null && isControllingBoat(vehicle);
                session.sendRidingMovement(movement, authoritativeBoat,
                        vehicle != null ? vehicle.x() : 0.0,
                        vehicle != null ? vehicle.y() : 0.0,
                        vehicle != null ? vehicle.z() : 0.0,
                        vehicle != null ? vehicle.yaw() : 0.0F,
                        vehicle != null ? vehicle.pitch() : 0.0F,
                        vehicle != null && vehicle.onGround());
            } else {
                movement.tick(effectiveInput, yaw, pitch);
                session.sendMovement(movement);
            }

            // 4. ClientTickEnd is strictly the final packet of the tick.
            session.sendTickEnd();
            session.entities().tick();

            // 5. Client-only audio and debris particles (never sends packets).
            int brokenState = digging.consumeBrokenState();
            if (brokenState > 0) {
                if (sounds != null) {
                    sounds.blockBroken(digging.brokenX(), digging.brokenY(), digging.brokenZ(), brokenState);
                }
                if (digFeedback != null) {
                    digFeedback.blockBroken(digging.brokenX(), digging.brokenY(), digging.brokenZ(), brokenState);
                }
            }
            boolean hitNow = digging.isDestroying() && digging.consumeHitSound();
            if (hitNow) {
                int hitState = session.world().state(digging.destroyX(), digging.destroyY(), digging.destroyZ());
                if (sounds != null) {
                    sounds.blockHit(digging.destroyX(), digging.destroyY(), digging.destroyZ(), hitState);
                }
                if (digFeedback != null) {
                    digFeedback.blockHit(digging.destroyX(), digging.destroyY(), digging.destroyZ(),
                            hitState, digging.destroyDirection());
                }
            }
            if (sounds != null) {
                sounds.tick(this);
            }
        } catch (IOException failure) {
            end(failure.getMessage());
        }
    }

    /**
     * Runs queued discrete actions inside {@link #tick} in vanilla {@code Minecraft.handleKeybinds} order so no
     * gameplay packet leaks between ticks or after {@code ClientTickEnd}. Returns whether a block dig started.
     */
    private boolean flushActions(boolean active, boolean useHeld) throws IOException {
        java.util.List<PendingAction> interactionQueue = null;
        boolean heldChanged = false;
        while (!pendingActions.isEmpty()) {
            PendingAction action = pendingActions.poll();
            switch (action) {
                case PendingAction.SelectSlot s -> {
                    if (s.slot() != session.inventory().heldSlot()) {
                        // Minecraft.handleKeybinds switches slots via SetCarriedItem without sending RELEASE_USE_ITEM.
                        if (combat.isUsingItem() && combat.useHand() == ModernSession.HAND_MAIN) {
                            combat.stopUsingItem();
                        }
                        heldChanged = true;
                    }
                    session.selectHotbar(s.slot());
                }
                case PendingAction.CloseContainer c -> session.closeContainer(c.containerId());
                case PendingAction.ClickContainer c -> {
                    if (!dead && gameMode != 3 && isValidContainerClick(c.containerId(), c.slot())) {
                        session.click(c.containerId(), c.slot(), c.button(), c.type());
                    }
                }
                case PendingAction.Enchant e -> {
                    if (!dead && e.containerId() == session.inventory().openId()) {
                        session.sendContainerButtonClick(e.containerId(), e.option());
                    }
                }
                case PendingAction.SelectTrade t -> {
                    if (!dead && session.inventory().openId() >= 0) {
                        session.sendSelectTrade(t.index());
                    }
                }
                case PendingAction.Rename r -> {
                    if (!dead && session.inventory().openId() >= 0) {
                        session.sendRenameItem(r.name());
                    }
                }
                case PendingAction.Beacon b -> {
                    if (!dead && session.inventory().openId() >= 0) {
                        session.sendSetBeacon(b.primary(), b.secondary());
                    }
                }
                case PendingAction.SignDone s -> session.sendSignUpdate(s.x(), s.y(), s.z(), s.front(), s.lines());
                case PendingAction.Respawn ignored -> {
                    if (dead) {
                        session.sendRespawn();
                    }
                }
                case PendingAction.SwapOffhand ignored -> {
                    if (active && gameMode != 3) {
                        session.ensureCarriedItemSent();
                        session.swapOffhand();
                        heldChanged = true;
                    }
                }
                case PendingAction.DropHeld d -> {
                    if (active && gameMode != 3) {
                        session.ensureCarriedItemSent();
                        session.dropHeld(d.wholeStack());
                    }
                }
                case PendingAction.Attack _, PendingAction.Use _, PendingAction.PickItem _ -> {
                    if (interactionQueue == null) {
                        interactionQueue = new java.util.ArrayList<>(4);
                    }
                    interactionQueue.add(action);
                }
            }
        }
        if (heldChanged) {
            pick = picker.pick(session.world(), session.entities(),
                    movement.x(), movement.eyeY(), movement.z(), yaw, pitch,
                    movement.attributes(), session.inventory().heldItem(), gameMode == 1);
        }
        if (combat.isUsingItem()) {
            if (!useHeld || !active) {
                int usedHand = combat.useHand();
                int usedTicks = combat.useTicks();
                ModernItemStack usedStack = usedHand == ModernSession.HAND_MAIN
                        ? session.inventory().heldItem()
                        : session.inventory().playerSlot(ModernInventory.OFFHAND);
                session.ensureCarriedItemSent();
                session.releaseUseItem();
                combat.stopUsingItem();
                int riptide = combat.riptideLevelForRelease(usedStack, usedTicks, isInWaterOrRain(),
                        vehicleId >= 0, session.registries());
                if (riptide > 0) {
                    movement.startRiptide(riptide);
                }
            }
            return false;
        }
        boolean attackedBlock = false;
        if (interactionQueue != null && active) {
            for (PendingAction action : interactionQueue) {
                if (combat.isUsingItem()) {
                    break;
                }
                switch (action) {
                    case PendingAction.Attack ignored -> attackedBlock |= performAttack();
                    case PendingAction.Use ignored -> performUse();
                    case PendingAction.PickItem p -> performPickItem(p.includeData());
                    default -> {
                    }
                }
            }
        }
        if (active && useHeld && !combat.isUsingItem() && combat.rightClickDelay() == 0) {
            performUse();
        }
        return attackedBlock;
    }

    private boolean isValidContainerClick(int containerId, int slot) {
        int openId = session.inventory().openId();
        if (containerId == ModernInventory.PLAYER_MENU) {
            if (openId >= 0) {
                return false;
            }
        } else if (containerId != openId) {
            return false;
        }
        if (slot == -999 || slot == -1) {
            return true;
        }
        return slot >= 0 && slot < session.inventory().slotCount(containerId);
    }

    private boolean isControllingBoat(ModernEntities.Entity vehicle) {
        alkaline.version.EntityTable.Facts facts = vehicle.facts();
        if (facts == null) {
            return false;
        }
        String name = facts.name();
        if (!name.endsWith("_boat") && !name.endsWith("_raft")) {
            return false;
        }
        int[] passengers = vehicle.passengers();
        return passengers.length > 0 && passengers[0] == session.playerEntityId();
    }

    private boolean canPushEntity(ModernEntities.Entity other) {
        if (!other.isPlayer()) {
            return true;
        }
        ModernPlayerList.Player info = players.get(other.uuid());
        if (info == null || info.gameMode() == 3) {
            return false;
        }
        ModernScoreboard.Team selfTeam = scoreboard.teamOf(session.profile().name());
        ModernScoreboard.Team otherTeam = info.name() != null ? scoreboard.teamOf(info.name()) : null;
        int selfRule = selfTeam != null ? selfTeam.collisionRule() : 0;
        int otherRule = otherTeam != null ? otherTeam.collisionRule() : 0;
        if (selfRule == 1 || otherRule == 1) {
            return false;
        }
        boolean sameTeam = selfTeam != null && selfTeam == otherTeam;
        if ((selfRule == 2 || otherRule == 2) && sameTeam) {
            return false;
        }
        return !((selfRule == 3 || otherRule == 3) && !sameTeam);
    }

    /** The toggle sprint & sneak module's options, read each tick by the client. */
    void movementToggles(boolean sprint, boolean sneak) {
        if (!sprint) {
            sprintToggled = false;
        }
        if (!sneak) {
            sneakToggled = false;
        }
        sprintToggles = sprint;
        sneakToggles = sneak;
    }

    /** The sprint key was pressed: flips the toggle when toggling is on. */
    void sprintPressed() {
        if (sprintToggles) {
            sprintToggled = !sprintToggled;
        }
    }

    /** The sneak key was pressed: flips the toggle when toggling is on. */
    void sneakPressed() {
        if (sneakToggles) {
            sneakToggled = !sneakToggled;
        }
    }

    /** How the player moves, for the toggle sprint & sneak readout. */
    String movementStatus(ConfigSnapshot settings, boolean[] keys, boolean[] buttons) {
        return formatMovementStatus(movement.flying(), movement.crouching(), movement.sprinting(),
                PlaySession.held(settings.get(ClientSettings.KEY_SPRINT), keys, buttons),
                sprintToggled, sneakToggled);
    }

    static String formatMovementStatus(boolean flying, boolean sneaking, boolean sprinting,
                                       boolean sprintKey, boolean sprintToggled, boolean sneakToggled) {
        if (flying) {
            return sprinting ? "Flying (Boost)" : "Flying";
        }
        if (sneaking) {
            return sneakToggled ? "Sneaking (Toggled)" : "Sneaking (Key held)";
        }
        if (sneakToggled) {
            return "Sneaking (Toggled)";
        }
        if (sprinting) {
            return sprintToggled ? "Sprinting (Toggled)" : sprintKey ? "Sprinting (Key held)" : "Sprinting";
        }
        return sprintToggled ? "Sprinting (Toggled)" : "";
    }

    /** The Controls bindings as 26.3 movement keys; Toggle/Auto sprint and Toggle sneak apply here. */
    private ModernMovement.Input input(ConfigSnapshot settings, boolean[] keys, boolean[] buttons) {
        boolean forward = PlaySession.held(settings.get(ClientSettings.KEY_FORWARD), keys, buttons);
        boolean sprint = PlaySession.held(settings.get(ClientSettings.KEY_SPRINT), keys, buttons)
                || sprintToggled
                || settings.get(ClientSettings.AUTO_SPRINT) && forward;
        boolean sneak = PlaySession.held(settings.get(ClientSettings.KEY_SNEAK), keys, buttons) || sneakToggled;
        return new ModernMovement.Input(forward, PlaySession.held(settings.get(ClientSettings.KEY_BACK), keys, buttons),
                PlaySession.held(settings.get(ClientSettings.KEY_LEFT), keys, buttons),
                PlaySession.held(settings.get(ClientSettings.KEY_RIGHT), keys, buttons),
                PlaySession.held(settings.get(ClientSettings.KEY_JUMP), keys, buttons),
                sneak, sprint);
    }

    /**
     * Relative mouse motion turns the player using 26.3/26.4 {@code MouseHandler.turnPlayer} double precision.
     * When zoomed ({@code magnification > 1}), fractional mouse counts are accumulated and emitted as whole counts
     * so every rotation delta remains an exact vanilla mouse GCD step.
     */
    void look(float dx, float dy, ConfigSnapshot settings) {
        look(dx, dy, settings, 1f);
    }

    void look(float dx, float dy, ConfigSnapshot settings, float magnification) {
        if (!Float.isFinite(dx) || !Float.isFinite(dy)) {
            return;
        }
        double sensitivity = settings.get(ClientSettings.MOUSE_SENSITIVITY);
        double d = sensitivity * 0.6000000238418579 + 0.20000000298023224;
        double factor = d * d * d * 8.0;
        double countX;
        double countY;
        if (magnification > 1.0F && Float.isFinite(magnification)) {
            zoomAccumX += dx / magnification;
            zoomAccumY += dy / magnification;
            long stepX = (long) zoomAccumX;
            long stepY = (long) zoomAccumY;
            zoomAccumX -= stepX;
            zoomAccumY -= stepY;
            countX = stepX;
            countY = stepY;
        } else {
            zoomAccumX = 0.0;
            zoomAccumY = 0.0;
            countX = dx;
            countY = dy;
        }
        if (countX == 0.0 && countY == 0.0) {
            return;
        }
        int invert = settings.get(ClientSettings.INVERT_MOUSE) ? -1 : 1;
        float dYaw = (float) (countX * factor) * 0.15F;
        float dPitch = (float) (countY * factor) * 0.15F * invert;
        if (Float.isFinite(dYaw) && Float.isFinite(dPitch)) {
            yaw += dYaw;
            pitch = Math.clamp(pitch + dPitch, -90f, 90f);
        }
    }

    private void apply(ModernSession.Event event) {
        if (sounds != null) {
            sounds.event(event, this);
        }
        viewEvents.accept(event);
        if (players.apply(event) || scoreboard.apply(event)) {
            return;
        }
        try {
            switch (event) {
                case ModernSession.Teleport teleport -> {
                    if (vehicleId < 0) {
                        movement.teleport(teleport);
                        yaw = movement.yaw();
                        pitch = movement.pitch();
                        previousX = movement.x();
                        previousY = movement.y();
                        previousZ = movement.z();
                        previousEyeY = movement.eyeY();
                    }
                    placed = true;
                    session.acceptTeleport(teleport.id(), movement.x(), movement.y(), movement.z(), yaw, pitch);
                    digging.onTeleport(session.world());
                    if (digging.isDestroying()) {
                        digging.stopDestroyBlock(session);
                        combat.resetAttackStrengthTicker();
                    }
                }
                case ModernSession.Rotate rotate -> {
                    yaw = (rotate.relativeYaw() ? yaw : 0f) + rotate.yaw();
                    pitch = Math.clamp((rotate.relativePitch() ? pitch : 0f) + rotate.pitch(), -90f, 90f);
                    // ClientPacketListener.handleRotatePlayer acknowledges rotation with MovePlayer.Rot(false, false)
                    session.sendRotation(yaw, pitch, false, false);
                }
                case ModernSession.JoinGame join -> {
                    hardcore = join.hardcore();
                    flat = join.flat();
                    dimension = dimensionOf(join.dimension());
                    movement.attributes().reset();
                    movement.reset(false);
                    movement.setSelfEntityId(join.entityId());
                    session.resetMovementSync(false);
                    session.resetCarriedSlot();
                    gameMode(join.gameMode());
                    movement.fastLava(join.type().fastLava());
                    digging.reset();
                    combat.reset();
                    pendingActions.clear();
                    vehicleId = -1;
                    ticksFrozen = 0;
                    air = 300;
                    absorption = 0f;
                    cameraEntityId = -1;
                    deathMessage = "";
                    activeEffects.clear();
                    worldGeneration++;
                }
                case ModernSession.Respawn respawn -> {
                    flat = respawn.flat();
                    dimension = dimensionOf(respawn.dimension());
                    boolean keepAttributes = (respawn.keep() & 1) != 0;
                    boolean keepEntityData = (respawn.keep() & 2) != 0;
                    if (!keepAttributes) {
                        movement.attributes().reset();
                    }
                    movement.reset(keepEntityData);
                    session.resetMovementSync(keepEntityData);
                    if (!keepEntityData) {
                        yaw = movement.yaw();
                        pitch = movement.pitch();
                        activeEffects.clear();
                        absorption = 0f;
                    }
                    gameMode(respawn.gameMode());
                    movement.fastLava(respawn.type().fastLava());
                    digging.reset();
                    combat.stopUsingItem();
                    pendingActions.clear();
                    ticksFrozen = 0;
                    air = 300;
                    cameraEntityId = -1;
                    deathMessage = "";
                    if (containerOpen()) {
                        playerInventoryOpen = false;
                        serverContainerOpen = false;
                        resetContainerInput();
                        containerClosed.run();
                    }
                    placed = false;
                    loaded = false;
                    vehicleId = -1;
                    worldGeneration++;
                }
                case ModernSession.GameEvent game -> {
                    switch (game.type()) {
                        case 1 -> rain = 0f;
                        case 2 -> rain = 1f;
                        case 3 -> gameMode((int) game.value());
                        case 7 -> rain = Math.clamp(game.value(), 0f, 1f);
                        case 8 -> thunder = Math.clamp(game.value(), 0f, 1f);
                        default -> {
                        }
                    }
                }
                case ModernSession.Time time -> {
                    if (!time.clocks().isEmpty()) {
                        worldTime = time.clocks().values().iterator().next().totalTicks();
                    } else {
                        worldTime = time.gameTime();
                    }
                }
                case ModernSession.Health vitals -> health(vitals);
                case ModernSession.Absorption extra -> absorption = Math.max(0f, extra.absorption());
                case ModernSession.HurtAnimation hurt -> {
                    long now = System.currentTimeMillis();
                    if (hurt.entityId() == session.playerEntityId()) {
                        hurtTicks = 10;
                        hurtYaw = hurt.yaw();
                        combo = 0;
                    } else if (hurt.entityId() == pendingTargetId && now - pendingAttackMillis <= 1000L) {
                        combo = (hurt.entityId() == comboTargetId && now - comboMillis <= 5000L) ? combo + 1 : 1;
                        comboTargetId = hurt.entityId();
                        comboMillis = now;
                        targetEntityId = hurt.entityId();
                        targetUpdatedMillis = now;
                    }
                }
                case ModernSession.Damage damage -> {
                    long now = System.currentTimeMillis();
                    if (damage.entityId() == session.playerEntityId()) {
                        combo = 0;
                    } else if (damage.causeId() == session.playerEntityId()) {
                        targetEntityId = damage.entityId();
                        targetUpdatedMillis = now;
                    }
                }
                case ModernSession.CombatKill kill -> {
                    if (kill.playerId() == session.playerEntityId()) {
                        deathMessage = kill.message() != null ? Text.legacy(kill.message()) : "";
                    }
                }
                case ModernSession.Camera cam -> cameraEntityId = cam.entityId();
                case ModernSession.OpenSignEditor open -> {
                    editingSign = true;
                    signX = open.x();
                    signY = open.y();
                    signZ = open.z();
                    signFront = open.front();
                    signEditorOpened.accept(existingSignLines(open.x(), open.y(), open.z(), open.front()));
                }
                case ModernSession.ResourcePackPop pop -> resourcePackPopped.accept(pop.id());
                case ModernSession.Experience points -> {
                    experience = points.progress();
                    level = points.level();
                }
                case ModernSession.HeldSlot slot -> selected = slot.slot();
                case ModernSession.Cooldown cd -> cooldowns.apply(cd);
                case ModernSession.BlockChanged bc -> digging.onServerBlockUpdate(bc.x(), bc.y(), bc.z(), bc.state());
                case ModernSession.BlockChangedAck ack -> digging.acknowledged(ack.sequence(), session.world());
                case ModernSession.BlockDestruction crack -> digging.applyRemote(crack);
                case ModernSession.Passengers p -> {
                    boolean me = false;
                    for (int pid : p.passengerIds()) {
                        if (pid == session.playerEntityId()) {
                            me = true;
                            break;
                        }
                    }
                    if (me) {
                        vehicleId = p.vehicleId();
                        movement.setVehicleId(vehicleId);
                    } else if (p.vehicleId() == vehicleId) {
                        vehicleId = -1;
                        movement.setVehicleId(-1);
                    }
                }
                case ModernSession.EntitiesRemoved removed -> {
                    if (vehicleId >= 0) {
                        for (int rid : removed.entityIds()) {
                            if (rid == vehicleId) {
                                vehicleId = -1;
                                movement.setVehicleId(-1);
                                break;
                            }
                        }
                    }
                }
                case ModernSession.EntityEvent ev -> {
                    // LivingEntity.handleEntityEvent(9): server finished item consumption
                    if (ev.entityId() == session.playerEntityId() && ev.event() == 9) {
                        combat.stopUsingItem();
                        movement.usingItem(false, 0.2F, false);
                    }
                }
                case ModernSession.Attributes attributes -> movement.attributes().apply(attributes.snapshots());
                case ModernSession.Motion motion -> movement.setMotion(motion.x(), motion.y(), motion.z());
                case ModernSession.Knockback push -> movement.addMotion(push.x(), push.y(), push.z());
                case ModernSession.Abilities abilities ->
                        movement.abilities(abilities.flying(), abilities.mayFly(), abilities.flyingSpeed());
                case ModernSession.Effect effect -> {
                    movement.effect(effect.effect(), effect.amplifier());
                    digging.effect(effect.effect(), effect.amplifier());
                    if (effect.amplifier() < 0) {
                        activeEffects.remove(effect.effect());
                    } else {
                        activeEffects.put(effect.effect(), new Effect(
                                effect.effect(), effect.amplifier(), effect.durationTicks()));
                    }
                }
                case ModernSession.SharedFlags flags -> movement.sharedFlags(flags.flags());
                case ModernSession.LivingFlags flags -> {
                    movement.livingFlags(flags.flags());
                    combat.syncLivingFlags(flags.flags(), session.inventory(), movement);
                }
                case ModernSession.AirSupply supply -> air = supply.air();
                case ModernSession.TicksFrozen frozen -> ticksFrozen = frozen.ticks();
                case ModernSession.ContainerOpened ignored -> {
                    playerInventoryOpen = false;
                    serverContainerOpen = true;
                    anvilName = "";
                    selectedTrade = 0;
                    resetContainerInput();
                    containerOpened.run();
                }
                case ModernSession.MountScreenOpened ignored -> {
                    playerInventoryOpen = false;
                    serverContainerOpen = true;
                    anvilName = "";
                    selectedTrade = 0;
                    resetContainerInput();
                    containerOpened.run();
                }
                case ModernSession.ContainerClosed ignored -> {
                    if (serverContainerOpen) {
                        serverContainerOpen = false;
                        resetContainerInput();
                        containerClosed.run();
                    }
                }
                case ModernSession.CommandSuggestions sug -> {
                    if (sug.id() == suggestionId) {
                        java.util.List<String> matches = new java.util.ArrayList<>(sug.suggestions().size());
                        for (ModernSession.Suggestion s : sug.suggestions()) {
                            matches.add(s.text());
                        }
                        tabCompleted.accept(matches);
                    }
                }
                case ModernSession.Transfer transfer -> transferred.accept(transfer);
                case ModernSession.Border border -> border.applyTo(movement.border());
                case ModernSession.BorderWarning warning -> {
                    if (warning.blocks() >= 0) {
                        movement.border().setWarningBlocks(warning.blocks());
                    }
                    if (warning.seconds() >= 0) {
                        movement.border().setWarningTime(warning.seconds());
                    }
                }
                case ModernSession.LookAt look -> {
                    double tx = look.x(), ty = look.y(), tz = look.z();
                    if (look.entityId() >= 0) {
                        ModernEntities.Entity e = session.entities().get(look.entityId());
                        if (e != null) {
                            tx = e.x();
                            ty = e.y() + (look.toEyes() ? e.height() * 0.85 : 0.0);
                            tz = e.z();
                        }
                    }
                    double dx = tx - movement.x();
                    double dy = ty - (look.fromEyes() ? movement.eyeY() : movement.y());
                    double dz = tz - movement.z();
                    double horiz = Math.sqrt(dx * dx + dz * dz);
                    yaw = (float) Math.toDegrees(Math.atan2(-dx, dz));
                    pitch = Math.clamp((float) Math.toDegrees(-Math.atan2(dy, horiz)), -90f, 90f);
                }
                case ModernSession.SystemChat line -> {
                    String text = line.component() != null ? Text.legacy(line.component()) : line.text();
                    if (line.overlay()) {
                        actionBar(text);
                    } else {
                        addChat(text, line.component());
                    }
                }
                case ModernSession.PlayerChat line ->
                        addChat(line.senderName() == null ? line.text() : "<" + line.senderName() + "> " + line.text(), null);
                case ModernSession.ActionBar bar -> actionBar(Text.legacy(bar.text()));
                case ModernSession.Title shown -> {
                    title = Text.legacy(shown.text());
                    titleTicks = fadeIn + stay + fadeOut;
                }
                case ModernSession.Subtitle shown -> subtitle = Text.legacy(shown.text());
                case ModernSession.TitleTimes times -> {
                    fadeIn = times.fadeIn() >= 0 ? times.fadeIn() : fadeIn;
                    stay = times.stay() >= 0 ? times.stay() : stay;
                    fadeOut = times.fadeOut() >= 0 ? times.fadeOut() : fadeOut;
                    if (titleTicks > 0) {
                        titleTicks = fadeIn + stay + fadeOut;
                    }
                }
                case ModernSession.ClearTitles clear -> {
                    title = "";
                    subtitle = "";
                    titleTicks = 0;
                    if (clear.resetTimes()) {
                        fadeIn = TITLE_FADE_IN;
                        stay = TITLE_STAY;
                        fadeOut = TITLE_FADE_OUT;
                    }
                }
                case ModernSession.BossBar bar -> bossBars.apply(bar, System.currentTimeMillis());
                case ModernSession.Reconfigured ignored -> {
                    // a proxy moved the player to another server: 26.x starts a new level and HUD state
                    players.clear();
                    scoreboard.clear();
                    bossBars.clear();
                    cooldowns.clear();
                    movement.attributes().reset();
                    movement.reset(false);
                    session.resetMovementSync(false);
                    session.resetCarriedSlot();
                    digging.reset();
                    combat.reset();
                    pendingActions.clear();
                    ticksFrozen = 0;
                    absorption = 0f;
                    cameraEntityId = -1;
                    deathMessage = "";
                    activeEffects.clear();
                    placed = false;
                    loaded = false;
                    vehicleId = -1;
                    worldGeneration++;
                }
                case ModernSession.Disconnected disconnected -> end(disconnected.reason());
                case ModernSession.Unreadable unreadable ->
                        System.err.println("Alkaline: unreadable " + session.version().displayName() + " packet "
                                + unreadable.packet() + ": " + unreadable.reason());
                default -> {
                }
            }
        } catch (IOException failure) {
            end(failure.getMessage());
        }
    }

    private static Dimension dimensionOf(String name) {
        if ("the_nether".equals(name)) {
            return Dimension.NETHER;
        }
        if ("the_end".equals(name)) {
            return Dimension.END;
        }
        return Dimension.OVERWORLD;
    }

    private void gameMode(int mode) {
        gameMode = mode;
        movement.gameMode(mode);
    }

    /** Set Health: the death screen opens at zero, and closes when the respawned player has health again. */
    private void health(ModernSession.Health vitals) {
        if (vitals.health() < health) {
            hurtTicks = 10;
        }
        health = vitals.health();
        food = vitals.food();
        saturation = vitals.saturation();
        movement.food(food);
        if (health <= 0f && !dead) {
            dead = true;
            life.died(hardcore);
        } else if (health > 0f && dead) {
            dead = false;
            life.alive();
        }
    }

    private void actionBar(String text) {
        actionBar = text;
        actionBarTicks = ACTION_BAR_TICKS;
    }

    private void addChat(String text, Nbt component) {
        chat.addFirst(new ChatLine(text, component, ticks, chatSerial++));
        while (chat.size() > MAX_CHAT) {
            chat.removeLast();
        }
        chatVersion++;
    }

    private String[] existingSignLines(int x, int y, int z, boolean front) {
        String[] lines = {"", "", "", ""};
        ChunkColumn.BlockEntity be = session.world().blockEntity(x, y, z);
        if (be == null || be.data() == null) {
            return lines;
        }
        ModernBlockEntities.Sign sign = ModernBlockEntities.sign(be.data());
        ModernBlockEntities.SignText side = front ? sign.front() : sign.back();
        for (int i = 0; i < Math.min(4, side.lines().size()); i++) {
            lines[i] = Text.plain(side.lines().get(i));
        }
        return lines;
    }

    private void end(String reason) {
        if (!gone) {
            gone = true;
            ended.accept(reason);
        }
    }

    // ---- what the player does -------------------------------------------------------------------------------

    /** Queues a left-click attack press to execute inside the next {@link #tick} before movement. */
    void attack() {
        if (!placed || !loaded || dead) {
            return;
        }
        pendingActions.add(new PendingAction.Attack());
    }

    /** Executes one left-click press (26.3/26.4 {@code Minecraft.startAttack}); returns true when digging or stabbing. */
    private boolean performAttack() throws IOException {
        if (combat.isUsingItem()) {
            return false;
        }
        ModernItemStack held = session.inventory().heldItem();
        if (combat.isAttackBlocked(held, movement.attributes())) {
            return false;
        }
        ModernEntities.Entity target = pick.hitEntity() ? pick.entity().entity() : null;
        if (target != null && !ModernCombat.canAttack(target, session.playerEntityId())) {
            target = null;
        } else if (target != null && target.isPlayer()) {
            ModernPlayerList.Player info = players.get(target.uuid());
            if (info != null && info.gameMode() == 3) {
                target = null;
            }
        }
        // Minecraft.startAttack checks PiercingWeapon (spear jab) BEFORE block digging or melee Attack.
        if (combat.isPiercingWeapon(held)) {
            if (combat.tryAttack(held, target, movement.attributes(), cooldowns, gameMode == 1)
                    == ModernCombat.AttackKind.STAB) {
                session.ensureCarriedItemSent();
                session.sendStab();
                if (target != null) {
                    recordAttack(target.id(), pick.entity().distance());
                }
                return true;
            }
            return false;
        }
        if (pick.hitBlock()) {
            ModernPicker.BlockHit b = pick.block();
            if (digging.startDestroyBlock(session, session.world(), session.inventory(),
                    movement.attributes(), movement, b.x(), b.y(), b.z(), b.direction(), gameMode)) {
                session.sendPunch();
                combat.startSwing(ModernSession.HAND_MAIN, 6);
                return true;
            }
        }
        boolean slowdown = combat.shouldApplyAttackSlowdown(held, target, movement.attributes(), movement,
                session.registries());
        ModernCombat.AttackKind kind = combat.tryAttack(held, target, movement.attributes(),
                cooldowns, gameMode == 1);
        switch (kind) {
            case STAB -> {
                session.ensureCarriedItemSent();
                session.sendStab();
                if (target != null) {
                    recordAttack(target.id(), pick.entity().distance());
                }
                return true;
            }
            case ENTITY -> {
                session.ensureCarriedItemSent();
                session.sendAttack(target.id());
                session.sendPunch();
                if (slowdown) {
                    movement.applyAttackSlowdown();
                }
                recordAttack(target.id(), pick.entity().distance());
            }
            case PUNCH -> {
                session.ensureCarriedItemSent();
                session.sendPunch();
            }
            case BLOCKED -> {
            }
        }
        return false;
    }

    private void recordAttack(int entityId, double reach) {
        long now = System.currentTimeMillis();
        pendingTargetId = entityId;
        pendingAttackMillis = now;
        targetEntityId = entityId;
        targetUpdatedMillis = now;
        lastReach = reach;
        reachMillis = now;
    }

    /** Queues a right-click use press to execute inside the next {@link #tick} before movement. */
    void use() {
        if (!placed || !loaded || dead) {
            return;
        }
        pendingActions.add(new PendingAction.Use());
    }

    /** Executes one right-click interact / block place / item use (26.3/26.4 {@code Minecraft.startUseItem}). */
    private void performUse() throws IOException {
        if (digging.isDestroying()) {
            return;
        }
        session.ensureCarriedItemSent();
        combat.setRightClickDelay(4);
        ModernItemStack main = session.inventory().heldItem();
        ModernItemStack off = session.inventory().playerSlot(ModernInventory.OFFHAND);
        boolean wet = isInWaterOrRain();
        for (int hand = ModernSession.HAND_MAIN; hand <= ModernSession.HAND_OFF; hand++) {
            ModernItemStack stack = hand == ModernSession.HAND_MAIN ? main : off;
            if (pick.hitEntity()) {
                ModernPicker.EntityHit e = pick.entity();
                ModernEntities.Entity entity = e.entity();
                if (!movement.border().isWithinBlockBounds((int) Math.floor(entity.x()), (int) Math.floor(entity.z()))) {
                    return;
                }
                double interactRange = movement.attributes().value(ModernAttributes.ENTITY_INTERACTION_RANGE);
                if (e.distance() <= interactRange) {
                    session.sendInteract(entity.id(), hand,
                            e.relativeX(), e.relativeY(), e.relativeZ(), movement.crouching());
                    if (isInteractiveEntity(entity)) {
                        return;
                    }
                }
                // Non-interactive entities (e.g. RemotePlayer, ordinary mobs) return PASS in Minecraft.startUseItem
                // and fall through to gameMode.useItem(player, hand) for shields, food, spears, wind charges, etc.
                if (stack != null) {
                    boolean started = combat.startUsingItem(hand, stack, cooldowns, session.inventory(), food,
                            gameMode == 1, wet, session.registries());
                    if (started || fallsThroughBlockUseToAirUse(stack)
                            || (movement.fallFlying() && isFireworkRocket(stack))) {
                        session.sendUseItem(hand, digging.nextSequence(), yaw, pitch);
                        return;
                    }
                }
                if (hand == ModernSession.HAND_OFF) {
                    return;
                }
                continue;
            }
            if (pick.hitBlock()) {
                ModernPicker.BlockHit b = pick.block();
                if (!movement.border().isWithinBlockBounds(b.x(), b.z())
                        || !ModernDigging.withinBlockRange(movement, movement.attributes(), b.x(), b.y(), b.z())) {
                    return;
                }
                session.sendUseItemOn(hand, b.x(), b.y(), b.z(), b.direction(),
                        b.clickX(), b.clickY(), b.clickZ(), b.inside(), false, digging.nextSequence());
                // FireworkRocketItem.useOn returns PASS while gliding, so vanilla falls through to UseItem boost.
                if (movement.fallFlying() && stack != null && isFireworkRocket(stack)) {
                    session.sendUseItem(hand, digging.nextSequence(), yaw, pitch);
                    return;
                }
                if (stack != null && !isBlockItem(stack)
                        && (movement.crouching() || !isInteractiveBlock(b.x(), b.y(), b.z()))) {
                    boolean started = combat.hasContinuousUse(stack) && combat.startUsingItem(hand, stack, cooldowns,
                            session.inventory(), food, gameMode == 1, wet, session.registries());
                    if (started || fallsThroughBlockUseToAirUse(stack)) {
                        // Item.useOn returns PASS for continuous-use items, throwables, and charged crossbows.
                        session.sendUseItem(hand, digging.nextSequence(), yaw, pitch);
                        return;
                    }
                }
                if (stack != null && (isBlockItem(stack) || isInteractiveBlock(b.x(), b.y(), b.z()) || off == null)) {
                    return;
                }
                continue;
            }
            if (stack != null) {
                boolean started = combat.startUsingItem(hand, stack, cooldowns, session.inventory(), food,
                        gameMode == 1, wet, session.registries());
                session.sendUseItem(hand, digging.nextSequence(), yaw, pitch);
                if (started || hand == ModernSession.HAND_OFF
                        || off == null || !combat.hasContinuousUse(off) || isInstantAirUse(stack)) {
                    return;
                }
            }
        }
    }

    private boolean isBlockItem(ModernItemStack stack) {
        String name = session.version().registries().get("item").name(stack.item());
        return name != null && session.version().registries().get("block").id(name) > 0;
    }

    private boolean isInteractiveBlock(int x, int y, int z) {
        int state = session.world().state(x, y, z);
        if (state <= 0) {
            return false;
        }
        String name = session.version().blocks().name(session.version().blocks().blockOfState(state));
        if (name == null) {
            return false;
        }
        return name.contains("chest") || name.contains("door") || name.contains("gate") || name.contains("button")
                || name.contains("lever") || name.contains("furnace") || name.contains("smoker")
                || name.contains("crafting_table") || name.contains("anvil") || name.contains("enchanting_table")
                || name.contains("brewing_stand") || name.contains("beacon") || name.contains("barrel")
                || name.contains("shulker_box") || name.contains("hopper") || name.contains("dispenser")
                || name.contains("dropper") || name.contains("crafter") || name.contains("loom")
                || name.contains("grindstone") || name.contains("stonecutter") || name.contains("smithing_table")
                || name.contains("cartography_table") || name.contains("lectern") || name.contains("bed")
                || name.contains("sign") || name.contains("note_block") || name.contains("jukebox")
                || name.contains("repeater") || name.contains("comparator") || name.contains("bell")
                || name.contains("composter") || name.contains("respawn_anchor") || name.contains("decorated_pot");
    }

    private boolean isInteractiveEntity(ModernEntities.Entity entity) {
        if (entity.isPlayer() || entity.facts() == null) {
            return false;
        }
        String name = entity.facts().name();
        return name.endsWith("_boat") || name.endsWith("_raft") || name.endsWith("minecart")
                || name.equals("villager") || name.equals("wandering_trader") || name.equals("armor_stand")
                || name.equals("item_frame") || name.equals("glow_item_frame") || name.equals("interaction")
                || name.equals("horse") || name.equals("donkey") || name.equals("mule") || name.equals("camel")
                || name.equals("llama") || name.equals("trader_llama") || name.equals("strider")
                || name.equals("happy_ghast") || name.equals("pig");
    }

    /** Items whose {@code Item.useOn} returns PASS on non-interactive blocks and therefore fall through to {@code useItem}. */
    private boolean fallsThroughBlockUseToAirUse(ModernItemStack stack) {
        String name = session.version().registries().get("item").name(stack.item());
        if (name == null) {
            return false;
        }
        if ("crossbow".equals(name)) {
            return stack.component("charged_projectiles") instanceof java.util.List<?> charged && !charged.isEmpty();
        }
        return name.equals("wind_charge") || name.equals("ender_pearl") || name.equals("ender_eye")
                || name.equals("snowball") || name.equals("ice_ball") || name.equals("egg")
                || name.equals("experience_bottle")
                || name.equals("splash_potion") || name.equals("lingering_potion") || name.equals("fishing_rod")
                || name.equals("written_book") || name.equals("writable_book") || name.equals("map")
                || name.equals("filled_map");
    }

    private boolean isInstantAirUse(ModernItemStack stack) {
        String name = session.version().registries().get("item").name(stack.item());
        if (name == null) {
            return false;
        }
        return name.equals("ender_pearl") || name.equals("ender_eye") || name.equals("snowball")
                || name.equals("ice_ball") || name.equals("egg") || name.equals("wind_charge")
                || name.equals("experience_bottle")
                || name.equals("splash_potion") || name.equals("lingering_potion") || name.equals("fishing_rod")
                || name.equals("firework_rocket") || name.equals("written_book") || name.equals("writable_book")
                || name.equals("filled_map") || name.equals("map") || name.endsWith("_spawn_egg")
                || name.endsWith("_boat") || name.endsWith("_raft");
    }

    /** Queues middle-click pick block or entity for the next tick. */
    void pickItem(boolean includeData) {
        if (!placed || !loaded || dead) {
            return;
        }
        pendingActions.add(new PendingAction.PickItem(includeData));
    }

    private void performPickItem(boolean includeData) throws IOException {
        if (pick.hitEntity()) {
            session.sendPickItemFromEntity(pick.entity().entity().id(), includeData);
        } else if (pick.hitBlock()) {
            ModernPicker.BlockHit b = pick.block();
            session.sendPickItemFromBlock(b.x(), b.y(), b.z(), includeData);
        }
    }

    /** Queues swapping main hand and offhand (default F key) for the next tick. */
    void swapOffhand() {
        if (!placed || !loaded || dead) {
            return;
        }
        pendingActions.add(new PendingAction.SwapOffhand());
    }

    void requestCompletion(String text) {
        try {
            session.sendCommandSuggestion(++suggestionId, text);
        } catch (IOException failure) {
            end(failure.getMessage());
        }
    }

    void openInventory() {
        playerInventoryOpen = true;
        serverContainerOpen = false;
        resetContainerInput();
    }

    boolean containerOpen() {
        return playerInventoryOpen || serverContainerOpen || session.inventory().openId() >= 0;
    }

    void closeContainer() {
        boolean wasOpen = containerOpen();
        int openId = session.inventory().openId();
        playerInventoryOpen = false;
        serverContainerOpen = false;
        resetContainerInput();
        if (wasOpen) {
            // LocalPlayer.closeContainer sends ContainerClose(containerId), including 0 for player inventory.
            pendingActions.add(new PendingAction.CloseContainer(openId >= 0 ? openId : ModernInventory.PLAYER_MENU));
        }
    }

    void clickContainer(int containerId, int slot, int button, ModernSession.ClickType type) {
        if (!placed || !loaded || dead) {
            return;
        }
        pendingActions.add(new PendingAction.ClickContainer(containerId, slot, button, type));
    }

    void containerHover(int slot) {
        hoveredSlot = slot;
    }

    int hoveredSlot() {
        return hoveredSlot;
    }

    Set<Integer> draggedSlots() {
        return dragSplitting ? Set.copyOf(dragSlots) : Set.of();
    }

    /** Mouse press inside an open modern container (drag-split, double-click, shift-click, clone, throw). */
    void containerPress(int slot, int button, boolean shift, boolean pickBlock, long nowMillis) {
        int containerId = Math.max(0, session.inventory().openId());
        doubleClick = slot == lastClickSlot && nowMillis - lastClickTime < DOUBLE_CLICK_MILLIS
                && lastClickButton == button;
        ignoreMouseUp = false;
        if ((button == 0 || button == 1 || pickBlock) && slot != -1 && !dragSplitting) {
            ModernItemStack cursor = session.inventory().carried();
            if (cursor == null) {
                if (pickBlock) {
                    clickContainer(containerId, slot, 2, ModernSession.ClickType.CLONE);
                } else if (slot < 0) {
                    clickContainer(containerId, -999, button, ModernSession.ClickType.PICKUP);
                } else if (shift) {
                    clickContainer(containerId, slot, button, ModernSession.ClickType.QUICK_MOVE);
                } else {
                    clickContainer(containerId, slot, button, ModernSession.ClickType.PICKUP);
                }
                ignoreMouseUp = true;
            } else {
                dragSplitting = true;
                dragButton = button;
                dragSlots.clear();
                dragLimit = pickBlock ? 2 : button == 1 ? 1 : 0;
            }
        }
        lastClickSlot = slot;
        lastClickTime = nowMillis;
        lastClickButton = button;
    }

    void containerDrag(int slot) {
        ModernItemStack cursor = session.inventory().carried();
        if (dragSplitting && slot >= 0 && cursor != null && cursor.count() > dragSlots.size()) {
            dragSlots.add(slot);
        }
    }

    void containerRelease(int slot, int button, boolean shift, boolean pickBlock) {
        int containerId = Math.max(0, session.inventory().openId());
        if (doubleClick && slot >= 0 && button == 0) {
            clickContainer(containerId, slot, 0, ModernSession.ClickType.PICKUP_ALL);
            doubleClick = false;
            lastClickTime = 0L;
        } else {
            if (dragSplitting && dragButton != button) {
                dragSplitting = false;
                dragSlots.clear();
                ignoreMouseUp = true;
                return;
            }
            if (ignoreMouseUp) {
                ignoreMouseUp = false;
                return;
            }
            if (dragSplitting && !dragSlots.isEmpty()) {
                clickContainer(containerId, -999, dragLimit << 2, ModernSession.ClickType.QUICK_CRAFT);
                for (int target : dragSlots) {
                    clickContainer(containerId, target, 1 | (dragLimit << 2), ModernSession.ClickType.QUICK_CRAFT);
                }
                clickContainer(containerId, -999, 2 | (dragLimit << 2), ModernSession.ClickType.QUICK_CRAFT);
            } else if (session.inventory().carried() != null) {
                if (pickBlock) {
                    clickContainer(containerId, slot < 0 ? -999 : slot, 2, ModernSession.ClickType.CLONE);
                } else if (slot != -1) {
                    boolean quick = slot >= 0 && shift;
                    clickContainer(containerId, slot < 0 ? -999 : slot, button,
                            quick ? ModernSession.ClickType.QUICK_MOVE : ModernSession.ClickType.PICKUP);
                }
            }
        }
        if (session.inventory().carried() == null) {
            lastClickTime = 0L;
        }
        dragSplitting = false;
        dragSlots.clear();
    }

    private void resetContainerInput() {
        hoveredSlot = -1;
        dragSplitting = false;
        dragSlots.clear();
        ignoreMouseUp = false;
        doubleClick = false;
        lastClickTime = 0L;
    }

    void enchant(int option) {
        int openId = session.inventory().openId();
        if (openId < 0) {
            return;
        }
        pendingActions.add(new PendingAction.Enchant(openId, option));
    }

    void selectTrade(int index) {
        selectedTrade = Math.max(0, index);
        pendingActions.add(new PendingAction.SelectTrade(selectedTrade));
    }

    int selectedTrade() {
        return selectedTrade;
    }

    void rename(String name) {
        anvilName = name != null ? name : "";
        pendingActions.add(new PendingAction.Rename(anvilName));
    }

    String anvilName() {
        return anvilName;
    }

    void beacon(int primary, int secondary) {
        pendingActions.add(new PendingAction.Beacon(beaconEffectId(primary), beaconEffectId(secondary)));
        closeContainer();
    }

    private Integer beaconEffectId(int uiId) {
        String name = switch (uiId) {
            case 1 -> "speed";
            case 3 -> "haste";
            case 5 -> "strength";
            case 8 -> "jump_boost";
            case 10 -> "regeneration";
            case 11 -> "resistance";
            default -> null;
        };
        if (name == null) {
            return null;
        }
        int id = session.version().registries().get("mob_effect").id(name);
        return id >= 0 ? id : null;
    }

    void signDone(String[] lines) {
        if (!editingSign) {
            return;
        }
        editingSign = false;
        pendingActions.add(new PendingAction.SignDone(signX, signY, signZ, signFront,
                lines != null ? lines.clone() : new String[0]));
    }

    void onTabComplete(Consumer<List<String>> listener) {
        this.tabCompleted = listener != null ? listener : matches -> {};
    }

    void onContainerOpened(Runnable listener) {
        this.containerOpened = listener != null ? listener : () -> {};
    }

    void onContainerClosed(Runnable listener) {
        this.containerClosed = listener != null ? listener : () -> {};
    }

    void onTransfer(Consumer<ModernSession.Transfer> listener) {
        this.transferred = listener != null ? listener : transfer -> {};
    }

    void onSignEditorOpened(Consumer<String[]> listener) {
        this.signEditorOpened = listener != null ? listener : lines -> {};
    }

    void onResourcePackPopped(Consumer<UUID> listener) {
        this.resourcePackPopped = listener != null ? listener : id -> {};
    }

    void onViewEvent(Consumer<ModernSession.Event> listener) {
        this.viewEvents = listener != null ? listener : event -> {};
    }

    void digFeedback(DigFeedback feedback) {
        this.digFeedback = feedback;
    }

    private boolean isFireworkRocket(ModernItemStack stack) {
        return "firework_rocket".equals(session.version().registries().get("item").name(stack.item()));
    }

    /** 26.3/26.4 {@code Entity.isInWaterOrRain}: in water, or in rain (rainLevel > 0.2 in overworld) under open sky. */
    private boolean isInWaterOrRain() {
        if (movement.inWater()) {
            return true;
        }
        if (dimension != Dimension.OVERWORLD || rain <= 0.2F) {
            return false;
        }
        int bx = (int) Math.floor(movement.x());
        int by = (int) Math.floor(movement.y());
        int bz = (int) Math.floor(movement.z());
        alkaline.protocol.modern.ModernWorld world = session.world();
        int maxY = world.minY() + world.height();
        alkaline.version.StateTable states = session.version().blocks().states();
        for (int y = by + 1; y < maxY; y++) {
            if (states.collision(world.state(bx, y, bz)) != alkaline.version.ShapeTable.EMPTY) {
                return false;
            }
        }
        return true;
    }

    private void updateEquipment() {
        ModernItemStack chest = session.inventory().playerSlot(6);
        boolean glider = false;
        if (chest != null
                && !chest.components().removed().contains("glider")
                && (chest.has("glider") || (elytraItem >= 0 && chest.item() == elytraItem))) {
            int maxDamage = chest.maxDamage() >= 0
                    ? chest.maxDamage()
                    : session.version().items().facts(chest.item()).maxDamage();
            glider = maxDamage <= 0 || chest.damage() < maxDamage - 1;
        }
        ModernItemStack feet = session.inventory().playerSlot(8);
        boolean leatherBoots = feet != null && leatherBootsItem >= 0 && feet.item() == leatherBootsItem;
        movement.equipment(glider, leatherBoots);
    }

    /** Queues dropping one item or the whole stack (Q / Ctrl+Q) for the next tick. */
    void dropHeld(boolean wholeStack) {
        if (!placed || !loaded || dead) {
            return;
        }
        pendingActions.add(new PendingAction.DropHeld(wholeStack));
    }

    /** A line typed in chat; a leading slash runs a command. A refused line shows why, in red. */
    void sendChat(String line) {
        try {
            String refused = session.sendChat(line);
            if (refused != null) {
                addChat("§c" + refused, null);
            }
        } catch (IOException failure) {
            end(failure.getMessage());
        }
    }

    void select(int slot) {
        int wrapped = Math.floorMod(slot, 9);
        if (wrapped != selected) {
            selected = wrapped;
            if (placed && loaded && !dead) {
                pendingActions.add(new PendingAction.SelectSlot(wrapped));
            }
        }
    }

    void respawn() {
        pendingActions.add(new PendingAction.Respawn());
    }

    @Override
    public void close() {
        session.close();
    }

    // ---- what the HUD and ModernGameView read ---------------------------------------------------------------

    ModernSession session() {
        return session;
    }

    ModernPlayerList players() {
        return players;
    }

    ModernScoreboard scoreboard() {
        return scoreboard;
    }

    ModernBossBars bossBars() {
        return bossBars;
    }

    ModernPicker.Pick pick() {
        return pick;
    }

    ModernCombat combat() {
        return combat;
    }

    ModernDigging digging() {
        return digging;
    }

    ModernCooldowns cooldowns() {
        return cooldowns;
    }

    boolean placed() {
        return placed;
    }

    boolean loaded() {
        return loaded;
    }

    int worldGeneration() {
        return worldGeneration;
    }

    Dimension dimension() {
        return dimension;
    }

    boolean flat() {
        return flat;
    }

    long worldTime() {
        return worldTime;
    }

    float rain() {
        return rain;
    }

    float thunder() {
        return thunder;
    }

    double eyeX(float partialTick) {
        return previousX + (movement.x() - previousX) * partialTick;
    }

    double eyeY(float partialTick) {
        return previousEyeY + (movement.eyeY() - previousEyeY) * partialTick;
    }

    double eyeZ(float partialTick) {
        return previousZ + (movement.z() - previousZ) * partialTick;
    }

    double feetY(float partialTick) {
        return previousY + (movement.y() - previousY) * partialTick;
    }

    /** Kept chat lines, newest first. */
    java.util.Collection<ChatLine> chat() {
        return chat;
    }

    int chatVersion() {
        return chatVersion;
    }

    String selfName() {
        return session.profile().name();
    }

    java.util.UUID self() {
        return session.profile().uuid();
    }

    ModernMovement movement() {
        return movement;
    }

    float yaw() {
        return yaw;
    }

    float pitch() {
        return pitch;
    }

    /** Horizontal speed over the last tick, in blocks per second. */
    float speed() {
        double dx = movement.x() - previousX;
        double dz = movement.z() - previousZ;
        return placed ? (float) (Math.sqrt(dx * dx + dz * dz) * 20.0) : 0f;
    }

    long ticks() {
        return ticks;
    }

    float health() {
        return health;
    }

    float absorption() {
        return absorption;
    }

    float maxHealth() {
        return (float) movement.attributes().value(ModernAttributes.MAX_HEALTH);
    }

    boolean hardcore() {
        return hardcore;
    }

    int hurtTicks() {
        return hurtTicks;
    }

    float hurtYaw() {
        return hurtYaw;
    }

    int cameraEntityId() {
        return cameraEntityId;
    }

    String deathMessage() {
        return deathMessage;
    }

    /** Active amplifier of {@code effectId}, or -1 when absent. */
    int effectAmplifier(int effectId) {
        if (effectId < 0) {
            return -1;
        }
        Effect e = activeEffects.get(effectId);
        return e != null ? e.amplifier() : -1;
    }

    /** Night vision brightness 0..1 (fades in final 10 seconds like vanilla GameRenderer.getNightVisionScale). */
    float nightVision(float partialTick) {
        Effect e = nightVisionEffectId >= 0 ? activeEffects.get(nightVisionEffectId) : null;
        if (e == null) {
            return 0f;
        }
        int ticksLeft = e.ticksLeft();
        if (ticksLeft < 0 || ticksLeft > 200) {
            return 1f;
        }
        return 0.7f + (float) Math.sin((ticksLeft - partialTick) * Math.PI * 0.2) * 0.3f;
    }

    boolean hasBlindness() {
        return blindnessEffectId >= 0 && activeEffects.containsKey(blindnessEffectId);
    }

    boolean hasDarkness() {
        return darknessEffectId >= 0 && activeEffects.containsKey(darknessEffectId);
    }

    boolean hasNausea() {
        return nauseaEffectId >= 0 && activeEffects.containsKey(nauseaEffectId);
    }

    /** Last hit reach within {@code windowMillis}, or 0 when stale. */
    double recentReach(long nowMillis, long windowMillis) {
        return nowMillis - reachMillis <= windowMillis ? lastReach : 0.0;
    }

    /** Active hit streak within 5 seconds, or 0. */
    int recentCombo(long nowMillis) {
        return nowMillis - comboMillis <= 5000L ? combo : 0;
    }

    /** Recent combat target entity id within {@code windowMillis}, or -1. */
    int recentTargetEntityId(long nowMillis, long windowMillis) {
        return targetEntityId >= 0 && nowMillis - targetUpdatedMillis <= windowMillis ? targetEntityId : -1;
    }

    int armor() {
        return (int) Math.round(movement.attributes().value(ModernAttributes.ARMOR));
    }

    boolean riding() {
        return vehicleId >= 0;
    }

    int food() {
        return food;
    }

    float saturation() {
        return saturation;
    }

    int air() {
        return air;
    }

    int heartEffect() {
        if (witherEffectId >= 0 && activeEffects.containsKey(witherEffectId)) {
            return 2;
        }
        if (poisonEffectId >= 0 && activeEffects.containsKey(poisonEffectId)) {
            return 1;
        }
        return 0;
    }

    boolean hungerEffect() {
        return hungerEffectId >= 0 && activeEffects.containsKey(hungerEffectId);
    }

    boolean regeneration() {
        return regenerationEffectId >= 0 && activeEffects.containsKey(regenerationEffectId);
    }

    float experience() {
        return experience;
    }

    int level() {
        return level;
    }

    int gameMode() {
        return gameMode;
    }

    int selected() {
        return selected;
    }

    float attackCooldown() {
        return combat.attackStrengthScale(movement.attributes(), 0f);
    }

    float freezing() {
        return Math.clamp(ticksFrozen / 140f, 0f, 1f);
    }

    java.util.Collection<Effect> effects() {
        return List.copyOf(activeEffects.values());
    }

    String title() {
        return titleTicks > 0 ? title : "";
    }

    String subtitle() {
        return titleTicks > 0 ? subtitle : "";
    }

    /** Hud.extractTitle's alpha: fading in, holding, fading out. */
    float titleAlpha(float partialTick) {
        if (titleTicks <= 0 || title.isEmpty()) {
            return 0f;
        }
        float t = titleTicks - partialTick;
        int alpha = 255;
        if (titleTicks > fadeOut + stay) {
            alpha = (int) ((fadeIn + stay + fadeOut - t) * 255f / fadeIn);
        }
        if (titleTicks <= fadeOut) {
            alpha = (int) (t * 255f / fadeOut);
        }
        return Math.clamp(alpha, 0, 255) / 255f;
    }

    String actionBar() {
        return actionBarTicks > 0 ? actionBar : "";
    }

    /** Hud.extractOverlayMessage's alpha: full, then fading over the last 20 ticks. */
    float actionBarAlpha(float partialTick) {
        if (actionBarTicks <= 0) {
            return 0f;
        }
        return Math.clamp((int) ((actionBarTicks - partialTick) * 255f / 20f), 0, 255) / 255f;
    }

    /** The tab list's header and footer as § text, "" for none. */
    String header() {
        return legacy(players.header());
    }

    String footer() {
        return legacy(players.footer());
    }

    static String legacy(Nbt component) {
        return component == null ? "" : Text.legacy(component);
    }

    /** Segments a boss bar overlay draws. */
    static int notches(int overlay) {
        return overlay >= 0 && overlay < NOTCHES.length ? NOTCHES[overlay] : 0;
    }

    /** Boss bars in the order the server added them. */
    List<ModernBossBars.Bar> bars() {
        return List.copyOf(bossBars.all());
    }
}
