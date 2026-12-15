package alkaline.protocol.modern;

import alkaline.version.BlockTable;
import alkaline.version.ItemTable;
import alkaline.version.StateTable;
import alkaline.version.VersionData;
import java.io.IOException;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 26.x block breaking state machine and remote block destruction tracker, ported from 26.3
 * {@code MultiPlayerGameMode} ({@code startDestroyBlock}, {@code continueDestroyBlock}, {@code stopDestroyBlock}),
 * {@code BlockBehaviour.getDestroyProgress} and {@code Player.getDestroySpeed}.
 *
 * <p>Tracks prediction sequence numbers (for {@code ServerboundPlayerActionPacket}, {@code ServerboundUseItemOnPacket}
 * and {@code ServerboundUseItemPacket}), sends {@code CHANGE_DESTROY_DIRECTION} when the crosshair shifts to another
 * face of the same block, and exposes the 0..9 crack stage for both local digging and remote players'
 * {@link ModernSession.BlockDestruction} packets.
 */
public final class ModernDigging {
    /** One active block crack overlay (stage 0..9). */
    public record Crack(int x, int y, int z, int stage) {
    }

    /** One locally predicted block state change awaiting {@code BlockChangedAck} (BlockStatePredictionHandler). */
    private static final class PendingPrediction {
        final int x;
        final int y;
        final int z;
        int sequence;
        int serverState;

        PendingPrediction(int x, int y, int z, int sequence, int serverState) {
            this.x = x;
            this.y = y;
            this.z = z;
            this.sequence = sequence;
            this.serverState = serverState;
        }
    }

    private final VersionData version;
    private final BlockTable blocks;
    private final StateTable states;
    private final ServerRegistries registries;
    private final int hasteId;
    private final int conduitPowerId;
    private final int miningFatigueId;
    private final int waterSourceState;

    private int sequence;
    private int acknowledgedSequence;
    private final Map<Long, PendingPrediction> predictions = new LinkedHashMap<>();

    private boolean destroying;
    private int destroyX;
    private int destroyY;
    private int destroyZ;
    private int destroyDirection;
    private int destroyingItemId = -1;
    private int destroyingSlot = -1;
    private float destroyProgress;
    private float destroySoundTicks;
    private int destroyDelay;
    private int brokenState;
    private int brokenX;
    private int brokenY;
    private int brokenZ;
    private boolean hitSoundReady;

    /** Amplifier + 1 of mining effects on the local player, 0 when absent. */
    private int hasteLevel;
    private int conduitPowerLevel;
    private int miningFatigueLevel;

    /** Remote block cracks by breaker entity id. */
    private final Map<Integer, Crack> remoteCracks = new HashMap<>();

    public ModernDigging(VersionData version, ServerRegistries registries) {
        this.version = version;
        this.blocks = version.blocks();
        this.states = blocks.states();
        this.registries = registries;
        alkaline.version.Registries.Registry effects = version.registries().get("mob_effect");
        this.hasteId = effects.id("haste");
        this.conduitPowerId = effects.id("conduit_power");
        this.miningFatigueId = effects.id("mining_fatigue");
        int waterBlock = version.registries().get("block").id("water");
        this.waterSourceState = waterBlock >= 0 && blocks.known(waterBlock) ? blocks.defaultState(waterBlock) : 0;
    }

    /** Allocates the next prediction sequence number (1, 2, 3, ...), matching {@code BlockStatePredictionHandler}. */
    public int nextSequence() {
        return ++sequence;
    }

    public void acknowledged(int seq) {
        acknowledged(seq, null);
    }

    /**
     * Commits or rolls back locally predicted block breaks up through {@code seq} (26.3/26.4
     * {@code BlockStatePredictionHandler.endPredictionsUpTo}).
     */
    public void acknowledged(int seq, ModernWorld world) {
        acknowledgedSequence = Math.max(acknowledgedSequence, seq);
        if (predictions.isEmpty()) {
            return;
        }
        Iterator<PendingPrediction> it = predictions.values().iterator();
        while (it.hasNext()) {
            PendingPrediction pending = it.next();
            if (pending.sequence <= seq) {
                if (world != null) {
                    world.setState(pending.x, pending.y, pending.z, pending.serverState);
                }
                it.remove();
            }
        }
    }

    /** Records authoritative server block updates for any active prediction at (x, y, z). */
    public void onServerBlockUpdate(int x, int y, int z, int serverState) {
        PendingPrediction pending = predictions.get(ModernSession.packBlockPos(x, y, z));
        if (pending != null) {
            pending.serverState = serverState;
        }
    }

    /** Restores unconfirmed predicted block states on server teleport ({@code BlockStatePredictionHandler.onTeleport}). */
    public void onTeleport(ModernWorld world) {
        if (predictions.isEmpty()) {
            return;
        }
        if (world != null) {
            for (PendingPrediction pending : predictions.values()) {
                world.setState(pending.x, pending.y, pending.z, pending.serverState);
            }
        }
        predictions.clear();
    }

    public int acknowledgedSequence() {
        return acknowledgedSequence;
    }

    /** Tracks haste, conduit power and mining fatigue for {@link #destroyProgressPerTick}. */
    public void effect(int effectId, int amplifier) {
        int level = amplifier >= 0 ? amplifier + 1 : 0;
        if (effectId == hasteId) {
            hasteLevel = level;
        } else if (effectId == conduitPowerId) {
            conduitPowerLevel = level;
        } else if (effectId == miningFatigueId) {
            miningFatigueLevel = level;
        }
    }

    /** Applies a remote {@link ModernSession.BlockDestruction} packet (stage 0..9 sets, outside 0..9 clears). */
    public void applyRemote(ModernSession.BlockDestruction event) {
        if (event.stage() >= 0 && event.stage() < 10) {
            remoteCracks.put(event.breakerId(), new Crack(event.x(), event.y(), event.z(), event.stage()));
        } else {
            remoteCracks.remove(event.breakerId());
        }
    }

    /** Active remote cracks, plus the local crack when digging. */
    public Map<Integer, Crack> remoteCracks() {
        return Map.copyOf(remoteCracks);
    }

    public boolean isDestroying() {
        return destroying;
    }

    public int destroyX() {
        return destroyX;
    }

    public int destroyY() {
        return destroyY;
    }

    public int destroyZ() {
        return destroyZ;
    }

    public int destroyDirection() {
        return destroyDirection;
    }

    /** Current local crack stage 0..9, or -1 when not digging. */
    public int destroyStage() {
        return destroying && destroyProgress > 0.0F ? Math.min(9, (int) (destroyProgress * 10.0F)) : -1;
    }

    /** Returns true once every fourth tick while actively damaging a block, for the hit sound and particles. */
    public boolean consumeHitSound() {
        boolean ready = hitSoundReady;
        hitSoundReady = false;
        return ready;
    }

    /** Returns the state of a block finished breaking this tick (and clears it), or 0 when none broke. */
    public int consumeBrokenState() {
        int state = brokenState;
        brokenState = 0;
        return state;
    }

    public int brokenX() {
        return brokenX;
    }

    public int brokenY() {
        return brokenY;
    }

    public int brokenZ() {
        return brokenZ;
    }

    /** Clears all digging state (respawn / reconfigure). */
    public void reset() {
        destroying = false;
        destroyProgress = 0.0F;
        destroySoundTicks = 0.0F;
        destroyDelay = 0;
        brokenState = 0;
        hitSoundReady = false;
        remoteCracks.clear();
        predictions.clear();
    }

    /**
     * Starts breaking the block at (x, y, z) on {@code direction} (26.3/26.4 {@code MultiPlayerGameMode.startDestroyBlock}).
     * Enforces world-border and block-interaction-range checks, locally predicts instant breaks with rollback tracking,
     * and sends {@code START_DESTROY_BLOCK} with a fresh sequence number.
     */
    public boolean startDestroyBlock(ModernSession session, ModernWorld world, ModernInventory inventory,
                                     ModernAttributes attributes, ModernMovement movement,
                                     int x, int y, int z, int direction, int gameMode) throws IOException {
        if (gameMode == 2 || gameMode == 3) {
            return false; // adventure / spectator
        }
        if (!movement.border().isWithinBlockBounds(x, z)
                || !withinBlockRange(movement, attributes, x, y, z)) {
            return false;
        }
        int state = world.state(x, y, z);
        if (state == 0 || states.has(state, StateTable.StateFlag.AIR)) {
            return false;
        }
        session.ensureCarriedItemSent();
        if (gameMode == 1) {
            // Creative: instant break with local prediction
            int seq = nextSequence();
            predictBreak(world, x, y, z, state, seq);
            session.sendPlayerAction(ModernSession.ACTION_START_DESTROY_BLOCK, x, y, z, direction, seq);
            destroyDelay = 5;
            destroying = false;
            destroyProgress = 0.0F;
            destroySoundTicks = 0.0F;
            brokenState = state;
            brokenX = x;
            brokenY = y;
            brokenZ = z;
            return true;
        }
        if (destroying && sameTarget(x, y, z, inventory)) {
            return true;
        }
        if (destroying) {
            session.sendPlayerAction(ModernSession.ACTION_ABORT_DESTROY_BLOCK, destroyX, destroyY, destroyZ,
                    direction, 0);
        }
        float perTick = destroyProgressPerTick(state, inventory.heldItem(), attributes, movement);
        int seq = nextSequence();
        if (perTick >= 1.0F) {
            predictBreak(world, x, y, z, state, seq);
            session.sendPlayerAction(ModernSession.ACTION_START_DESTROY_BLOCK, x, y, z, direction, seq);
            destroyDelay = 5;
            destroying = false;
            destroyProgress = 0.0F;
            destroySoundTicks = 0.0F;
            brokenState = state;
            brokenX = x;
            brokenY = y;
            brokenZ = z;
        } else {
            session.sendPlayerAction(ModernSession.ACTION_START_DESTROY_BLOCK, x, y, z, direction, seq);
            destroying = true;
            destroyX = x;
            destroyY = y;
            destroyZ = z;
            destroyDirection = direction;
            destroyingSlot = inventory.heldSlot();
            destroyingItemId = inventory.heldItem() == null ? -1 : inventory.heldItem().item();
            destroyProgress = perTick;
            destroySoundTicks = 0.0F;
        }
        return true;
    }

    /**
     * Continues breaking a held block target on each 20 Hz tick (26.3/26.4 {@code MultiPlayerGameMode.continueDestroyBlock}).
     * Checks completion before sending {@code CHANGE_DESTROY_DIRECTION}, matching vanilla's packet order.
     */
    public boolean continueDestroyBlock(ModernSession session, ModernWorld world, ModernInventory inventory,
                                        ModernAttributes attributes, ModernMovement movement,
                                        int x, int y, int z, int direction, int gameMode) throws IOException {
        session.ensureCarriedItemSent();
        if (destroyDelay > 0) {
            destroyDelay--;
            return true;
        }
        if (!movement.border().isWithinBlockBounds(x, z)
                || !withinBlockRange(movement, attributes, x, y, z)) {
            stopDestroyBlock(session);
            return false;
        }
        if (gameMode == 1) {
            return startDestroyBlock(session, world, inventory, attributes, movement, x, y, z, direction, gameMode);
        }
        if (!destroying || !sameTarget(x, y, z, inventory)) {
            return startDestroyBlock(session, world, inventory, attributes, movement, x, y, z, direction, gameMode);
        }
        int state = world.state(x, y, z);
        if (state == 0 || states.has(state, StateTable.StateFlag.AIR)) {
            destroying = false;
            destroyProgress = 0.0F;
            return false;
        }
        destroyProgress += destroyProgressPerTick(state, inventory.heldItem(), attributes, movement);
        if (destroySoundTicks % 4.0F == 0.0F) {
            hitSoundReady = true;
        }
        destroySoundTicks++;
        if (destroyProgress >= 1.0F) {
            destroying = false;
            destroyProgress = 0.0F;
            destroySoundTicks = 0.0F;
            destroyDelay = 5;
            brokenState = state;
            brokenX = x;
            brokenY = y;
            brokenZ = z;
            int seq = nextSequence();
            predictBreak(world, x, y, z, state, seq);
            session.sendPlayerAction(ModernSession.ACTION_STOP_DESTROY_BLOCK, x, y, z, direction, seq);
        } else if (direction != destroyDirection) {
            destroyDirection = direction;
            session.sendPlayerAction(ModernSession.ACTION_CHANGE_DESTROY_DIRECTION, x, y, z, direction, 0);
        }
        return true;
    }

    /** Aborts breaking when the player releases left-click or looks away (26.3/26.4 {@code stopDestroyBlock}). */
    public void stopDestroyBlock(ModernSession session) throws IOException {
        if (destroying) {
            session.sendPlayerAction(ModernSession.ACTION_ABORT_DESTROY_BLOCK, destroyX, destroyY, destroyZ,
                    ModernPicker.DOWN, 0);
            destroying = false;
            destroyProgress = 0.0F;
        }
    }

    private void predictBreak(ModernWorld world, int x, int y, int z, int oldState, int seq) {
        long key = ModernSession.packBlockPos(x, y, z);
        PendingPrediction existing = predictions.get(key);
        if (existing != null) {
            existing.sequence = seq;
        } else {
            predictions.put(key, new PendingPrediction(x, y, z, seq, oldState));
        }
        int replacement = isWaterlogged(oldState) ? waterSourceState : 0;
        world.setState(x, y, z, replacement);
    }

    private boolean isWaterlogged(int state) {
        if (waterSourceState <= 0) {
            return false;
        }
        int block = blocks.blockOfState(state);
        if (!blocks.known(block)) {
            return false;
        }
        int value = blocks.value(state, "waterlogged");
        if (value < 0) {
            return false;
        }
        for (String[] prop : blocks.properties(block)) {
            if (prop.length > 1 && "waterlogged".equals(prop[0])) {
                return value + 1 < prop.length && "true".equals(prop[value + 1]);
            }
        }
        return false;
    }

    /** Player.canInteractWithBlock(BlockPos, 0.0): eye-to-block-AABB distance within block_interaction_range. */
    public static boolean withinBlockRange(ModernMovement movement, ModernAttributes attributes,
                                           int x, int y, int z) {
        double range = attributes.value(ModernAttributes.BLOCK_INTERACTION_RANGE);
        double dx = Math.max(0.0, Math.max(x - movement.x(), movement.x() - (x + 1.0)));
        double dy = Math.max(0.0, Math.max(y - movement.eyeY(), movement.eyeY() - (y + 1.0)));
        double dz = Math.max(0.0, Math.max(z - movement.z(), movement.z() - (z + 1.0)));
        return dx * dx + dy * dy + dz * dz <= (range + 1.0E-5) * (range + 1.0E-5);
    }

    /**
     * 26.3 {@code BlockBehaviour.getDestroyProgress} + {@code Player.getDestroySpeed}: fraction of the block broken
     * per 20 Hz tick (0 for unbreakable blocks, >= 1 for instant break).
     */
    public float destroyProgressPerTick(int state, ModernItemStack held, ModernAttributes attributes,
                                        ModernMovement movement) {
        float hardness = states.destroyTime(state);
        if (hardness < 0.0F) {
            return 0.0F;
        }
        int blockId = blocks.blockOfState(state);
        ToolMatch match = matchTool(held, blockId);
        boolean correctTool = !states.has(state, StateTable.StateFlag.REQUIRES_TOOL) || match.correctForDrops;
        int divisor = correctTool ? 30 : 100;
        float speed = match.speed;
        if (speed > 1.0F) {
            speed += (float) attributes.value(ModernAttributes.MINING_EFFICIENCY);
        }
        int digSpeed = Math.max(hasteLevel, conduitPowerLevel);
        if (digSpeed > 0) {
            speed *= 1.0F + digSpeed * 0.2F;
        }
        if (miningFatigueLevel > 0) {
            speed *= (float) Math.pow(0.3, miningFatigueLevel);
        }
        speed *= (float) attributes.value(ModernAttributes.BLOCK_BREAK_SPEED);
        if (movement.eyeInWater()) {
            speed *= (float) attributes.value(ModernAttributes.SUBMERGED_MINING_SPEED);
        }
        if (!movement.onGround()) {
            speed /= 5.0F;
        }
        return hardness == 0.0F ? 1.0F : speed / hardness / divisor;
    }

    private boolean sameTarget(int x, int y, int z, ModernInventory inventory) {
        int itemId = inventory.heldItem() == null ? -1 : inventory.heldItem().item();
        return x == destroyX && y == destroyY && z == destroyZ
                && inventory.heldSlot() == destroyingSlot && itemId == destroyingItemId;
    }

    private record ToolMatch(float speed, boolean correctForDrops) {
        static final ToolMatch HAND = new ToolMatch(1.0F, false);
    }

    /**
     * Evaluates the {@code tool} component patch on {@code held} (falling back to the item's default {@code tool}
     * component in {@link VersionData}) against {@code blockId} and synced block tags.
     */
    private ToolMatch matchTool(ModernItemStack held, int blockId) {
        if (held == null || held.components().removed().contains("tool")) {
            return ToolMatch.HAND;
        }
        if (held.component("tool") instanceof java.util.List<?> tool && tool.size() >= 2) {
            float defaultSpeed = tool.get(1) instanceof Number n ? n.floatValue() : 1.0F;
            float speed = defaultSpeed;
            boolean speedMatched = false;
            boolean correct = false;
            boolean correctMatched = false;
            if (tool.get(0) instanceof java.util.List<?> rules) {
                for (Object entry : rules) {
                    if (!(entry instanceof java.util.List<?> rule) || rule.size() < 3) {
                        continue;
                    }
                    if (!matchesHolderSet(rule.get(0), blockId)) {
                        continue;
                    }
                    if (!speedMatched && rule.get(1) instanceof Number ruleSpeed) {
                        speed = ruleSpeed.floatValue();
                        speedMatched = true;
                    }
                    if (!correctMatched && rule.get(2) instanceof Boolean ruleCorrect) {
                        correct = ruleCorrect;
                        correctMatched = true;
                    }
                    if (speedMatched && correctMatched) {
                        break;
                    }
                }
            }
            return new ToolMatch(speed, correct);
        }
        ItemTable.Tool defaults = version.items().facts(held.item()).tool();
        if (defaults == null) {
            return ToolMatch.HAND;
        }
        float speed = defaults.defaultMiningSpeed();
        boolean speedMatched = false;
        boolean correct = false;
        boolean correctMatched = false;
        String blockName = blocks.name(blockId);
        for (ItemTable.ToolRule rule : defaults.rules()) {
            boolean matches = false;
            if (rule.tag() != null) {
                matches = matchesBlockTag(rule.tag(), blockId);
            } else if (blockName != null) {
                matches = rule.blocks().contains(blockName);
            }
            if (!matches) {
                continue;
            }
            if (!speedMatched && rule.speed() != null && rule.speed() > 0.0F) {
                speed = rule.speed();
                speedMatched = true;
            }
            if (!correctMatched && rule.correctForDrops() != null) {
                correct = rule.correctForDrops();
                correctMatched = true;
            }
            if (speedMatched && correctMatched) {
                break;
            }
        }
        return new ToolMatch(speed, correct);
    }

    private boolean matchesBlockTag(String tag, int blockId) {
        String name = ServerRegistries.shorten(tag.startsWith("#") ? tag.substring(1) : tag);
        int[] members = registries.tags("block").get(name);
        if (members != null) {
            for (int id : members) {
                if (id == blockId) {
                    return true;
                }
            }
        }
        return false;
    }

    private boolean matchesHolderSet(Object holderSet, int blockId) {
        if (holderSet instanceof String tag && tag.startsWith("#")) {
            return matchesBlockTag(tag, blockId);
        }
        if (holderSet instanceof java.util.List<?> ids) {
            for (Object id : ids) {
                if (id instanceof Integer v && v == blockId) {
                    return true;
                }
            }
        }
        return false;
    }
}
