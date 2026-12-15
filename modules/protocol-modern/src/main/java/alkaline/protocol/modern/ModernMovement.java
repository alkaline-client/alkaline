package alkaline.protocol.modern;

import alkaline.version.BlockTable;
import alkaline.version.EntityTable;
import alkaline.version.ShapeTable;
import alkaline.version.StateTable;
import alkaline.version.VersionData;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;

/**
 * The local player's movement on 26.x, ported from 26.3's {@code LocalPlayer.aiStep}, {@code Player.travel},
 * {@code LivingEntity.aiStep}/{@code travelInAir}/{@code jumpFromGround} and {@code Entity.move}/{@code collide}.
 * One {@link #tick} is one client tick (50 ms). Block shapes, friction, speed, jump and bounce factors come from
 * the version store; tags (climbable, fences, walls...) come from the server.
 *
 * <p>Covered: walking, sprinting, sneaking (edge back-off, crouching box), jumping, step-up, block friction,
 * speed, jump and bounce factors, slime's step slowdown, ladders and other climbables, water and lava (fluid
 * heights and currents, swimming and its 0.6 block pose, sinking, jumping out, depth strider and dolphin's grace,
 * fast Nether lava), bubble columns, cobwebs, berry bushes, powder snow (sinking, climbing, leather boots, the
 * falling shape), honey sliding, scaffolding, elytra gliding, the world border, the push out of suffocating
 * blocks, the item-use slowdown, creative and spectator flight, knockback, and the movement attributes and
 * effects. Block effects apply along the movement's path, as 26.3 does.
 *
 * <p>Not covered, because they need the entity tracker: collisions with boats, shulkers and other solid
 * entities, riding, firework boosts while gliding, and the trident's riptide.
 */
public final class ModernMovement {
    /** One tick of movement keys (26.3 {@code Input}). */
    public record Input(boolean forward, boolean backward, boolean left, boolean right, boolean jump, boolean shift,
                        boolean sprint) {
        public static final Input NONE = new Input(false, false, false, false, false, false, false);

        /** The flags byte of Player Input. */
        int flags() {
            return (forward ? 1 : 0) | (backward ? 2 : 0) | (left ? 4 : 0) | (right ? 8 : 0) | (jump ? 16 : 0)
                    | (shift ? 32 : 0) | (sprint ? 64 : 0);
        }
    }

    private static final double EPSILON = 1.0E-7;
    private static final float BASE_WIDTH = 0.6F;

    /** The player's poses that movement uses, with 26.3/26.4 {@code Avatar.POSES} heights and eye heights. */
    public enum Pose {
        STANDING(1.8F, 1.62F), CROUCHING(1.5F, 1.27F), SWIMMING(0.6F, 0.4F), FALL_FLYING(0.6F, 0.4F),
        SPIN_ATTACK(0.6F, 0.4F);

        final float height;
        final float eyeHeight;

        Pose(float height, float eyeHeight) {
            this.height = height;
            this.eyeHeight = eyeHeight;
        }
    }

    /** One Entity.move this tick, for the block effects along the path; delta is NaN when not axis-split. */
    private record Step(double fromX, double fromY, double fromZ, double toX, double toY, double toZ,
                        double deltaX, double deltaZ) {
    }
    private static final double MIN_STEP_DOWN = -1.0E-5F;
    /** 26.3/26.4 {@code Mth.SIN}: 65536 samples, read through {@link #sin} and {@link #cos}. */
    private static final float[] SIN = new float[65536];
    private static final float[] SIN_264 = new float[65536];

    static {
        for (int index = 0; index < SIN.length; index++) {
            float s = (float) Math.sin(index / 10430.378350470453);
            SIN[index] = s;
            SIN_264[index] = s;
        }
        SIN_264[0] = 0.0F;
        SIN_264[16384] = 1.0F;
        SIN_264[32768] = 0.0F;
        SIN_264[49152] = -1.0F;
    }

    private final boolean v778;
    private final ModernWorld world;
    private final ModernEntities entities;
    private final BlockTable blocks;
    private final StateTable states;
    private final ShapeTable shapes;
    private final ServerRegistries registries;
    private final boolean[] solidEntityType;
    private final boolean[] pushableEntityType;
    private final int happyGhastType;
    private final int fireworkRocketType;
    private int selfEntityId = Integer.MIN_VALUE;
    private int vehicleId = -1;
    private Predicate<ModernEntities.Entity> entityPushFilter;
    private final ModernAttributes attributes = new ModernAttributes();
    private final ModernFluids fluids;
    private final ModernWorldBorder border = new ModernWorldBorder();
    private final BlockSteps blockSteps = new BlockSteps();
    private final List<Step> steps = new ArrayList<>();
    private final java.util.Set<Long> visitedInside = new java.util.HashSet<>();
    private final int water;
    private final int bubbleColumn;
    private final int ladder;
    private final int cobweb;
    private final int sweetBerryBush;
    private final int movingPiston;
    private final int powderSnow;
    private final int honey;
    private final int scaffolding;
    private final int slime;
    private final int jumpBoost;
    private final int slowFalling;
    private final int levitation;
    private final int dolphinsGrace;
    private final int blindness;
    private final int weaving;
    /** Per shape: some box reaches outside its block, so neighbours' shells are searched too. */
    private final boolean[] largeShape;
    private final Colliders colliders = new Colliders();
    private final Colliders stepColliders = new Colliders();

    private Map<String, int[]> tagSource;
    private boolean[] climbable;
    private boolean[] fences;
    private boolean[] walls;
    private boolean[] fenceGates;
    private boolean[] trapdoors;
    private boolean[] suppressesBounce;
    private boolean[] blocksFluidFlow;

    private double x;
    private double y;
    private double z;
    private double motionX;
    private double motionY;
    private double motionZ;
    private float yaw;
    private float pitch;
    private boolean onGround;
    private boolean horizontalCollision;
    private boolean minorHorizontalCollision;
    private boolean verticalCollision;
    private boolean verticalCollisionBelow;
    private double fallDistance;
    private boolean sprinting;
    private boolean crouching;
    private Pose pose = Pose.STANDING;
    private boolean jumping;
    private int noJumpDelay;
    private float strafe;
    private float forwardInput;
    private Input input = Input.NONE;
    private double stuckX;
    private double stuckY;
    private double stuckZ;
    private boolean flying;
    private boolean spectator;
    private boolean mayFly;
    private float flyingSpeed = 0.05F;
    /** Ticks left to double-tap jump for flight (26.3 {@code Player.jumpTriggerTime}). */
    private int jumpTriggerTime;
    /** The client turned flight on or off itself; the server is told with Player Abilities. */
    private boolean flyingChanged;
    private int food = 20;
    private boolean supported;
    private int supportX;
    private int supportY;
    private int supportZ;
    private boolean onGroundNoBlocks;
    /** Amplifier + 1 of each movement effect, 0 when absent. */
    private int jumpBoostLevel;
    private boolean slowFallingActive;
    private int levitationLevel;
    private boolean dolphinsGraceActive;
    private boolean blindnessActive;
    private boolean weavingActive;

    // fluids (Entity.fluidInteraction, wasTouchingWater, wasEyeInWater; Player.wasUnderwater)
    private double waterHeight;
    private double lavaHeight;
    private boolean eyeInWater;
    private boolean eyeInLava;
    private boolean touchingWater;
    private boolean wasEyeInWater;
    private boolean firstTick = true;
    private boolean fastLava;
    private boolean swimming;
    private boolean fallFlying;
    private boolean fallFlyingStarted;
    private int autoSpinAttackTicks;
    private boolean autoSpinAttackFlag;
    private boolean inPowderSnow;
    private boolean wasInPowderSnow;
    private double oldX;
    private double oldY;
    private double oldZ;
    // step / landing / view-bobbing counters (Entity.walkDist, nextStep, fallDistance on landing)
    private float walkDistance;
    private float nextStep = 1.0F;
    private boolean stepped;
    private float landedFall;

    // what the game says about items
    private boolean usingItem;
    private float useSpeedMultiplier = 0.2F;
    private boolean useCanSprint;
    private boolean glider;
    private boolean leatherBoots;

    public ModernMovement(VersionData version, ServerRegistries registries, ModernWorld world) {
        this(version, registries, world, null);
    }

    public ModernMovement(VersionData version, ServerRegistries registries, ModernWorld world,
                          ModernEntities entities) {
        this.v778 = version.protocol() >= 778;
        this.world = world;
        this.entities = entities;
        this.blocks = version.blocks();
        this.states = blocks.states();
        this.shapes = states.shapes();
        this.registries = registries;
        int entityTypeCount = version.registries().get("entity_type").size();
        this.solidEntityType = new boolean[entityTypeCount];
        this.pushableEntityType = new boolean[entityTypeCount];
        int ghastId = -1;
        int fireworkId = -1;
        EntityTable entityTable = version.entities();
        for (int id = 0; id < entityTypeCount; id++) {
            EntityTable.Facts facts = entityTable.facts(id);
            if (facts == null) {
                continue;
            }
            String name = facts.name();
            boolean boat = name.endsWith("_boat") || name.endsWith("_raft");
            boolean minecart = name.endsWith("minecart");
            if (boat || "shulker".equals(name)) {
                solidEntityType[id] = true;
            }
            if ("happy_ghast".equals(name)) {
                ghastId = id;
            }
            if ("firework_rocket".equals(name)) {
                fireworkId = id;
            }
            if (boat || minecart
                    || (facts.living() && !"armor_stand".equals(name) && !"bat".equals(name)
                    && !"shulker".equals(name))) {
                pushableEntityType[id] = true;
            }
        }
        this.happyGhastType = ghastId;
        this.fireworkRocketType = fireworkId;
        this.water = block("water");
        this.bubbleColumn = block("bubble_column");
        this.ladder = block("ladder");
        this.cobweb = block("cobweb");
        this.sweetBerryBush = block("sweet_berry_bush");
        this.movingPiston = block("moving_piston");
        this.powderSnow = block("powder_snow");
        this.honey = block("honey_block");
        this.scaffolding = block("scaffolding");
        this.slime = block("slime_block");
        this.fluids = new ModernFluids(blocks);
        alkaline.version.Registries.Registry effects = version.registries().get("mob_effect");
        this.jumpBoost = effects.id("jump_boost");
        this.slowFalling = effects.id("slow_falling");
        this.levitation = effects.id("levitation");
        this.dolphinsGrace = effects.id("dolphins_grace");
        this.blindness = effects.id("blindness");
        this.weaving = effects.id("weaving");
        largeShape = new boolean[shapes.size()];
        for (int shape = 0; shape < largeShape.length; shape++) {
            double[] boxes = shapes.boxes(shape);
            for (int at = 0; at < boxes.length; at += 6) {
                for (int axis = 0; axis < 3; axis++) {
                    largeShape[shape] |= boxes[at + axis] < 0.0 || boxes[at + 3 + axis] > 1.0;
                }
            }
        }
    }

    private int block(String name) {
        for (int id = 0; id < blocks.count(); id++) {
            if (blocks.known(id) && blocks.name(id).equals(name)) {
                return id;
            }
        }
        return -1;
    }

    // ---- state ----------------------------------------------------------------------------------------------

    public double x() {
        return x;
    }

    public double y() {
        return y;
    }

    public double z() {
        return z;
    }

    public float yaw() {
        return yaw;
    }

    public float pitch() {
        return pitch;
    }

    public double motionX() {
        return motionX;
    }

    public double motionY() {
        return motionY;
    }

    public double motionZ() {
        return motionZ;
    }

    public boolean onGround() {
        return onGround;
    }

    public boolean horizontalCollision() {
        return horizontalCollision;
    }

    public boolean sprinting() {
        return sprinting;
    }

    /** The crouching pose (a 1.5 block box). */
    public boolean crouching() {
        return pose == Pose.CROUCHING;
    }

    public Pose pose() {
        return pose;
    }

    /** Swimming: sprinting under water, in the 0.6 block pose. */
    public boolean swimming() {
        return isSwimming();
    }

    /** Gliding with an elytra (or another glider). */
    public boolean fallFlying() {
        return fallFlying;
    }

    /** Server-synced riptide spin-attack flag (LivingEntity DATA_LIVING_ENTITY_FLAGS bit 2). */
    public boolean autoSpinAttack() {
        return autoSpinAttackFlag;
    }

    /** Remaining client-side riptide spin-attack ticks (20 down to 0). */
    public int autoSpinAttackTicks() {
        return autoSpinAttackTicks;
    }

    public boolean inWater() {
        return touchingWater;
    }

    public boolean eyeInWater() {
        return eyeInWater;
    }

    public boolean eyeInLava() {
        return eyeInLava;
    }

    /** Horizontal walk distance accumulated (Entity.walkDist), used for view bobbing. */
    public float walkDistance() {
        return walkDistance;
    }

    /** Returns and clears whether a footstep/swim step triggered this tick. */
    public boolean consumeStepped() {
        boolean result = stepped;
        stepped = false;
        return result;
    }

    /** Returns and clears the fall distance landed this tick (0 when not landed). */
    public float consumeLandedFall() {
        float result = landedFall;
        landedFall = 0.0F;
        return result;
    }

    public boolean inLava() {
        return !firstTick && lavaHeight > 0.0;
    }

    /** The camera's height: feet plus the pose's scaled eye height. */
    public double eyeY() {
        return y + scaledEyeHeight(pose);
    }

    private float scale() {
        return (float) attributes.value(ModernAttributes.SCALE);
    }

    private float scaledWidth() {
        return BASE_WIDTH * scale();
    }

    private float scaledHalfWidth() {
        return scaledWidth() / 2.0F;
    }

    private float scaledHeight(Pose target) {
        return target.height * scale();
    }

    private float scaledEyeHeight(Pose target) {
        return target.eyeHeight * scale();
    }

    public float fallDistance() {
        return (float) fallDistance;
    }

    /** The world border, set by the server; movement ticks and collides with it. */
    public ModernWorldBorder border() {
        return border;
    }

    public boolean flying() {
        return flying;
    }

    public boolean mayFly() {
        return mayFly;
    }

    public Input input() {
        return input;
    }

    public ModernAttributes attributes() {
        return attributes;
    }

    /** Whether the client started gliding since the last call (vanilla then sends Player Command 6). */
    public boolean takeFallFlyingStarted() {
        boolean started = fallFlyingStarted;
        fallFlyingStarted = false;
        return started;
    }

    /** Whether the client changed flight since the last call (vanilla then sends Player Abilities). */
    public boolean takeFlyingChanged() {
        boolean changed = flyingChanged;
        flyingChanged = false;
        return changed;
    }

    // ---- what the server says -------------------------------------------------------------------------------

    /**
     * Player Position: places the player as 26.3 {@code PositionMoveRotation.calculateAbsolute} does. Relative
     * flags: bits 0-2 position, 3 yaw, 4 pitch, 5-7 motion, 8 rotate the current motion with the view.
     */
    public void teleport(ModernSession.Teleport teleport) {
        int relative = teleport.relative();
        double newX = ((relative & 1) != 0 ? x : 0.0) + teleport.x();
        double newY = ((relative & 2) != 0 ? y : 0.0) + teleport.y();
        double newZ = ((relative & 4) != 0 ? z : 0.0) + teleport.z();
        float newYaw = ((relative & 8) != 0 ? yaw : 0.0F) + teleport.yaw();
        float newPitch = Math.clamp(((relative & 16) != 0 ? pitch : 0.0F) + teleport.pitch(), -90.0F, 90.0F);
        double currentX = motionX;
        double currentY = motionY;
        double currentZ = motionZ;
        if ((relative & 256) != 0) {
            // Vec3.xRot then Vec3.yRot by the change in view
            float pitchTurn = (float) Math.toRadians(pitch - newPitch);
            float cosPitch = cos(pitchTurn);
            float sinPitch = sin(pitchTurn);
            double turnedY = currentY * cosPitch + currentZ * sinPitch;
            double turnedZ = currentZ * cosPitch - currentY * sinPitch;
            currentY = turnedY;
            currentZ = turnedZ;
            float yawTurn = (float) Math.toRadians(yaw - newYaw);
            float cosYaw = cos(yawTurn);
            float sinYaw = sin(yawTurn);
            double turnedX = currentX * cosYaw + currentZ * sinYaw;
            turnedZ = currentZ * cosYaw - currentX * sinYaw;
            currentX = turnedX;
            currentZ = turnedZ;
        }
        motionX = (relative & 32) != 0 ? currentX + teleport.motionX() : teleport.motionX();
        motionY = (relative & 64) != 0 ? currentY + teleport.motionY() : teleport.motionY();
        motionZ = (relative & 128) != 0 ? currentZ + teleport.motionZ() : teleport.motionZ();
        x = newX;
        y = newY;
        z = newZ;
        yaw = newYaw;
        pitch = newPitch;
    }

    /** Set Entity Motion for the local player (knockback). */
    public void setMotion(double x, double y, double z) {
        motionX = x;
        motionY = y;
        motionZ = z;
    }

    /** Explosion knockback. */
    public void addMotion(double x, double y, double z) {
        motionX += x;
        motionY += y;
        motionZ += z;
    }

    /** Player Abilities. */
    public void abilities(boolean flying, boolean mayFly, float flyingSpeed) {
        this.flying = flying;
        this.mayFly = mayFly;
        this.flyingSpeed = flyingSpeed;
    }

    /** The game mode (Login, Respawn, Game Event 3): spectators fly through blocks. */
    public void gameMode(int gameMode) {
        spectator = gameMode == 3;
    }

    /** Set Health's food level: sprinting needs more than 6, unless the player may fly. */
    public void food(int food) {
        this.food = food;
    }

    /** Update Mob Effect or Remove Mob Effect (amplifier -1) for the local player. */
    public void effect(int effect, int amplifier) {
        if (effect == jumpBoost) {
            jumpBoostLevel = amplifier + 1;
        } else if (effect == slowFalling) {
            slowFallingActive = amplifier >= 0;
        } else if (effect == levitation) {
            levitationLevel = amplifier + 1;
        } else if (effect == dolphinsGrace) {
            dolphinsGraceActive = amplifier >= 0;
        } else if (effect == blindness) {
            blindnessActive = amplifier >= 0;
        } else if (effect == weaving) {
            weavingActive = amplifier >= 0;
        }
    }

    /**
     * The local player's shared flags from Set Entity Data (index 0): syncs bit 3 (sprinting), bit 4 (swimming),
     * and bit 7 (gliding) exactly as vanilla {@code SynchedEntityData.assignValues} overwrites
     * {@code DATA_SHARED_FLAGS_ID} (without modifying attributes directly; {@code UpdateAttributes} arrives separately).
     */
    public void sharedFlags(int flags) {
        sprinting = (flags & 0x08) != 0;
        swimming = (flags & 0x10) != 0;
        fallFlying = (flags & 0x80) != 0;
    }

    /** The local player's living entity flags from Set Entity Data (index 8): bit 2 controls riptide spin pose. */
    public void livingFlags(int flags) {
        autoSpinAttackFlag = (flags & 4) != 0;
    }

    /**
     * Client-side trident riptide launch (26.3/26.4 {@code TridentItem.releaseUsing} + {@code Player.startAutoSpinAttack}):
     * adds the look-aligned spin velocity, arms {@code autoSpinAttackTicks = 20}, and lifts off ground by 1.1999999F.
     */
    public void startRiptide(int riptideLevel) {
        if (riptideLevel <= 0 || vehicleId >= 0) {
            return;
        }
        float strength = 3.0F * ((1.0F + riptideLevel) / 4.0F);
        float yawRad = yaw * ((float) Math.PI / 180.0F);
        float pitchRad = pitch * ((float) Math.PI / 180.0F);
        float xd = -sin(yawRad) * cos(pitchRad);
        float yd = -sin(pitchRad);
        float zd = cos(yawRad) * cos(pitchRad);
        float dist = (float) Math.sqrt(xd * xd + yd * yd + zd * zd);
        if (dist <= 0.0F) {
            return;
        }
        xd *= strength / dist;
        yd *= strength / dist;
        zd *= strength / dist;
        motionX += xd;
        motionY += yd;
        motionZ += zd;
        autoSpinAttackTicks = 20;
        if (onGround) {
            refreshTags();
            move(0.0, 1.1999999F, 0.0);
        }
    }

    /** Whether the dimension has fast lava (the Nether), which pushes three times harder. */
    public void fastLava(boolean fast) {
        fastLava = fast;
    }

    /**
     * The item in use (eating, drinking, blocking, drawing a bow), with its {@code use_effects}: the movement
     * multiplier (0.2 by default) and whether sprinting may continue.
     */
    public void usingItem(boolean using, float speedMultiplier, boolean canSprint) {
        usingItem = using;
        useSpeedMultiplier = speedMultiplier;
        useCanSprint = canSprint;
    }

    /**
     * Equipment movement reads: a glider (elytra) worn in its slot that will not break on the next damage, and
     * leather boots, which walk on powder snow.
     */
    public void equipment(boolean glider, boolean leatherBoots) {
        this.glider = glider;
        this.leatherBoots = leatherBoots;
    }

    /** Sets the local player's entity id so entity collisions and pushing ignore self. */
    public void setSelfEntityId(int entityId) {
        this.selfEntityId = entityId;
    }

    /** Sets the currently ridden vehicle entity id, or -1 when not riding. */
    public void setVehicleId(int entityId) {
        this.vehicleId = entityId;
    }

    /** Optional filter for entity pushing (e.g. scoreboard team collision rules between players). */
    public void setEntityPushFilter(Predicate<ModernEntities.Entity> filter) {
        this.entityPushFilter = filter;
    }

    /**
     * Melee knockback slowdown (26.3/26.4 {@code Player.causeExtraKnockback}): hitting a hurt-eligible entity
     * while sprint-attacking or with positive knockback multiplies horizontal velocity by 0.6 and ends sprinting.
     */
    public void applyAttackSlowdown() {
        motionX *= 0.6;
        motionZ *= 0.6;
        setSprinting(false);
    }

    /**
     * Resets movement physics state on JoinGame, Respawn or Reconfigured (26.4 {@code LocalPlayer.restoreFrom}).
     * When {@code keepEntityData} is true (Respawn keep bit 2), keeps sprinting, input, food, effects and abilities.
     */
    public void reset(boolean keepEntityData) {
        motionX = 0.0;
        motionY = 0.0;
        motionZ = 0.0;
        onGround = false;
        horizontalCollision = false;
        minorHorizontalCollision = false;
        verticalCollision = false;
        verticalCollisionBelow = false;
        fallDistance = 0.0;
        crouching = false;
        pose = Pose.STANDING;
        jumping = false;
        noJumpDelay = 0;
        strafe = 0.0F;
        forwardInput = 0.0F;
        stuckX = 0.0;
        stuckY = 0.0;
        stuckZ = 0.0;
        jumpTriggerTime = 0;
        flyingChanged = false;
        supported = false;
        onGroundNoBlocks = false;
        waterHeight = 0.0;
        lavaHeight = 0.0;
        eyeInWater = false;
        eyeInLava = false;
        touchingWater = false;
        wasEyeInWater = false;
        firstTick = true;
        swimming = false;
        fallFlying = false;
        fallFlyingStarted = false;
        autoSpinAttackTicks = 0;
        autoSpinAttackFlag = false;
        inPowderSnow = false;
        wasInPowderSnow = false;
        walkDistance = 0.0F;
        nextStep = 1.0F;
        stepped = false;
        landedFall = 0.0F;
        usingItem = false;
        vehicleId = -1;
        if (!keepEntityData) {
            yaw = -180.0F;
            pitch = 0.0F;
            input = Input.NONE;
            setSprinting(false);
            flying = false;
            mayFly = false;
            flyingSpeed = 0.05F;
            food = 20;
            jumpBoostLevel = 0;
            slowFallingActive = false;
            levitationLevel = 0;
            dolphinsGraceActive = false;
            blindnessActive = false;
            weavingActive = false;
        } else {
            attributes.sprinting(sprinting);
        }
    }

    /**
     * One tick while riding a vehicle ({@code LocalPlayer.rideTick}): tracks input and rotation, clears walking
     * ground/motion flags, and follows the ridden entity's position without running walking physics.
     */
    public void tickRiding(Input next, float yaw, float pitch, ModernEntities.Entity vehicle) {
        this.yaw = yaw;
        this.pitch = Math.clamp(pitch, -90.0F, 90.0F);
        this.input = next;
        border.tick();
        onGround = false;
        horizontalCollision = false;
        minorHorizontalCollision = false;
        verticalCollision = false;
        verticalCollisionBelow = false;
        fallDistance = 0.0;
        motionX = 0.0;
        motionY = 0.0;
        motionZ = 0.0;
        if (vehicle != null) {
            oldX = x;
            oldY = y;
            oldZ = z;
            x = vehicle.x();
            y = vehicle.y() + vehicle.height() * 0.75;
            z = vehicle.z();
        }
    }

    // ---- one tick ---------------------------------------------------------------------------------------------

    /**
     * One client tick in 26.3's order, skipped while the player's chunk is not loaded (the level ticks only
     * entities in loaded sections): the level ticks the border, then {@code Player.tick} records whether the
     * eyes were under water, {@code Entity.baseTick} updates the fluids and swimming, {@code LocalPlayer.aiStep}
     * and {@code LivingEntity.aiStep} move, and {@code Player.tick} ends with the pose.
     */
    public void tick(Input next, float yaw, float pitch) {
        this.yaw = yaw;
        this.pitch = Math.clamp(pitch, -90.0F, 90.0F);
        border.tick();
        if (!world.isLoaded(floor(x) >> 4, floor(z) >> 4)) {
            // ClientLevel ticks only the entities in loaded sections: until the player's chunk arrives the player
            // does not move at all (the client still reports its position, as sendChanges runs regardless)
            return;
        }
        refreshTags();
        oldX = x;
        oldY = y;
        oldZ = z;
        if (spectator) {
            onGround = false;
        }
        // Entity.baseTick
        wasInPowderSnow = inPowderSnow;
        inPowderSnow = false;
        wasEyeInWater = eyeInWater;
        updateFluidInteraction();
        updateSwimming();
        if (inLava()) {
            fallDistance *= 0.5;
        }
        firstTick = false;
        aiStep(next);
        // Player.tick
        x = Math.clamp(x, -2.9999999E7, 2.9999999E7);
        z = Math.clamp(z, -2.9999999E7, 2.9999999E7);
        updatePlayerPose();
        // ClientLevel.tickEntities ticks spawned FireworkRocketEntity after LocalPlayer.tick
        applyAttachedFireworks();
    }

    /** LocalPlayer.aiStep, then Player.aiStep and LivingEntity.aiStep. */
    private void aiStep(Input next) {
        boolean wasJumping = input.jump();
        boolean wasShiftDown = input.shift();
        crouching = !flying && !isSwimming() && fits(Pose.CROUCHING) && (wasShiftDown || !fits(Pose.STANDING));
        input = next;
        float moveStrafe = impulse(next.left(), next.right());
        float moveForward = impulse(next.forward(), next.backward());
        float length = (float) Math.sqrt(moveStrafe * moveStrafe + moveForward * moveForward);
        if (length < 1.0E-4F) {
            moveStrafe = 0.0F;
            moveForward = 0.0F;
        } else {
            moveStrafe /= length;
            moveForward /= length;
        }
        boolean forwardImpulse = moveForward > 1.0E-5F;
        if (!spectator) {
            double reach = scaledWidth() * 0.35;
            moveTowardsClosestSpace(x - reach, z + reach);
            moveTowardsClosestSpace(x - reach, z - reach);
            moveTowardsClosestSpace(x + reach, z - reach);
            moveTowardsClosestSpace(x + reach, z + reach);
        }
        if (canStartSprinting(forwardImpulse) && next.sprint()) {
            setSprinting(true);
        }
        if (sprinting) {
            if (isSwimming() ? shouldStopSwimSprinting(forwardImpulse) : shouldStopRunSprinting(forwardImpulse)) {
                setSprinting(false);
            }
        }
        boolean justToggledFlight = false;
        if (mayFly) {
            if (spectator) {
                if (!flying) {
                    flying = true;
                    justToggledFlight = true;
                    flyingChanged = true;
                }
            } else if (!wasJumping && next.jump()) {
                if (jumpTriggerTime == 0) {
                    jumpTriggerTime = 7;
                } else if (!isSwimming()) {
                    flying = !flying;
                    if (flying && onGround) {
                        jumpFromGround();
                    }
                    justToggledFlight = true;
                    flyingChanged = true;
                    jumpTriggerTime = 0;
                }
            }
        }
        if (next.jump() && !justToggledFlight && !wasJumping && !onClimbable() && tryToStartFallFlying()) {
            fallFlyingStarted = true;
        }
        if (touchingWater && next.shift() && !flying) {
            motionY += -0.04F;  // goDownInWater
        }
        if (flying) {
            int vertical = (next.jump() ? 1 : 0) - (next.shift() ? 1 : 0);
            if (vertical != 0) {
                motionY += vertical * flyingSpeed * 3.0F;
            }
        }
        // Player.aiStep
        if (jumpTriggerTime > 0) {
            jumpTriggerTime--;
        }
        if (flying) {
            fallDistance = 0.0;
        }
        // LivingEntity.aiStep
        if (noJumpDelay > 0) {
            noJumpDelay--;
        }
        if (motionX * motionX + motionZ * motionZ < 9.0E-6) {
            motionX = 0.0;
            motionZ = 0.0;
        }
        if (Math.abs(motionY) < 0.003) {
            motionY = 0.0;
        }
        applyInput(moveStrafe, moveForward);
        jumping = next.jump();
        if (jumping && !flying) {
            jumpOrSwimUp();
        } else {
            noJumpDelay = 0;
        }
        if (fallFlying && motionY > -0.5 && fallDistance > 1.0) {
            fallDistance = 1.0;  // updateFallFlying: checkFallDistanceAccumulation
        }
        if (slowFallingActive || levitationLevel > 0) {
            fallDistance = 0.0;
        }
        double[] beforeTravelBox = currentBox();
        travel();
        applyEffectsFromBlocks();
        if (autoSpinAttackTicks > 0) {
            autoSpinAttackTicks--;
            checkAutoSpinAttack(beforeTravelBox, currentBox());
        }
        pushEntities();
        // back in LocalPlayer.aiStep
        if (onGround && flying && !spectator) {
            flying = false;
            flyingChanged = true;
        }
    }

    /** LivingEntity.aiStep's jump: from the ground, or upward through water and lava. */
    private void jumpOrSwimUp() {
        double threshold = onGround ? fluidJumpThreshold() : 0.0;
        boolean jumpInWater = touchingWater && waterHeight > threshold;
        boolean jumpInLava = inLava() && lavaHeight > threshold;
        if (jumpInWater || jumpInLava) {
            motionY += 0.04F;  // jumpInLiquid
        } else if (onGround && noJumpDelay == 0) {
            jumpFromGround();
            noJumpDelay = 10;
        }
    }

    private double fluidJumpThreshold() {
        return scaledEyeHeight(pose) < 0.4 ? 0.0 : 0.4;
    }

    /**
     * 26.3/26.4 {@code LivingEntity.checkAutoSpinAttack}: hitting a living entity during riptide rebounds motion
     * by -0.2x and ends the spin; a horizontal wall collision with no overlapping entity also ends the spin.
     */
    private void checkAutoSpinAttack(double[] oldBox, double[] currentBox) {
        boolean anyEntity = false;
        if (entities != null) {
            double minX = Math.min(oldBox[0], currentBox[0]);
            double minY = Math.min(oldBox[1], currentBox[1]);
            double minZ = Math.min(oldBox[2], currentBox[2]);
            double maxX = Math.max(oldBox[3], currentBox[3]);
            double maxY = Math.max(oldBox[4], currentBox[4]);
            double maxZ = Math.max(oldBox[5], currentBox[5]);
            for (ModernEntities.Entity other : entities.all()) {
                if (other.id() == selfEntityId || other.id() == vehicleId) {
                    continue;
                }
                double half = other.width() * 0.5;
                if (half <= 0.0 || other.height() <= 0.0) {
                    continue;
                }
                if (other.x() - half < maxX && other.x() + half > minX
                        && other.y() < maxY && other.y() + other.height() > minY
                        && other.z() - half < maxZ && other.z() + half > minZ) {
                    anyEntity = true;
                    if (other.facts() != null && other.facts().living()) {
                        autoSpinAttackTicks = 0;
                        motionX *= -0.2;
                        motionY *= -0.2;
                        motionZ *= -0.2;
                        return;
                    }
                }
            }
        }
        if (!anyEntity && horizontalCollision) {
            autoSpinAttackTicks = 0;
        }
    }

    /**
     * 26.3/26.4 {@code FireworkRocketEntity.tick}: each firework rocket attached to the local player boosts
     * {@code deltaMovement} while fall-flying, taking effect on the next tick's travel.
     */
    private void applyAttachedFireworks() {
        if (!fallFlying || entities == null || fireworkRocketType < 0 || selfEntityId == Integer.MIN_VALUE) {
            return;
        }
        float pitchRad = pitch * ((float) Math.PI / 180.0F);
        float yawRad = -yaw * ((float) Math.PI / 180.0F);
        float yCos = cos(yawRad);
        float ySin = sin(yawRad);
        float xCos = cos(pitchRad);
        float xSin = sin(pitchRad);
        double lookX = ySin * xCos;
        double lookY = -xSin;
        double lookZ = yCos * xCos;
        for (ModernEntities.Entity entity : entities.all()) {
            if (entity.type() == fireworkRocketType && entity.attachedEntityId() == selfEntityId) {
                motionX += lookX * 0.1 + (lookX * 1.5 - motionX) * 0.5;
                motionY += lookY * 0.1 + (lookY * 1.5 - motionY) * 0.5;
                motionZ += lookZ * 0.1 + (lookZ * 1.5 - motionZ) * 0.5;
            }
        }
    }

    /** LivingEntity.pushEntities + Entity.push(Entity): horizontal repulsion from overlapping pushable entities. */
    private void pushEntities() {
        if (entities == null || spectator || vehicleId >= 0 || onClimbable()) {
            return;
        }
        double[] box = currentBox();
        for (ModernEntities.Entity other : entities.all()) {
            if (other.id() == selfEntityId || other.id() == vehicleId || !isPushableEntity(other)) {
                continue;
            }
            if (entityPushFilter != null && !entityPushFilter.test(other)) {
                continue;
            }
            double half = other.width() * 0.5;
            if (half <= 0.0 || other.height() <= 0.0) {
                continue;
            }
            double oMinX = other.x() - half;
            double oMinY = other.y();
            double oMinZ = other.z() - half;
            double oMaxX = other.x() + half;
            double oMaxY = other.y() + other.height();
            double oMaxZ = other.z() + half;
            if (!(oMinX < box[3] && oMaxX > box[0] && oMinY < box[4] && oMaxY > box[1]
                    && oMinZ < box[5] && oMaxZ > box[2])) {
                continue;
            }
            double dx = other.x() - x;
            double dz = other.z() - z;
            double max = Math.max(Math.abs(dx), Math.abs(dz));
            if (max >= 0.009999999776482582) {
                max = Math.sqrt(max);
                dx /= max;
                dz /= max;
                double inv = 1.0 / max;
                if (inv > 1.0) {
                    inv = 1.0;
                }
                dx *= inv;
                dz *= inv;
                dx *= 0.05000000074505806;
                dz *= 0.05000000074505806;
                motionX -= dx;
                motionZ -= dz;
            }
        }
    }

    private boolean isSolidEntity(ModernEntities.Entity entity) {
        int type = entity.type();
        if (type < 0 || type >= solidEntityType.length) {
            return false;
        }
        if (solidEntityType[type]) {
            return true;
        }
        // HappyGhast.canBeCollidedWith: adult only, when the player stands at or above the ghast's top
        return type == happyGhastType && entity.height() >= 2.0F && y >= entity.y() + entity.height();
    }

    private boolean isPushableEntity(ModernEntities.Entity entity) {
        int type = entity.type();
        return type >= 0 && type < pushableEntityType.length && pushableEntityType[type];
    }

    private static float impulse(boolean positive, boolean negative) {
        return positive == negative ? 0.0F : positive ? 1.0F : -1.0F;
    }

    /** LocalPlayer.isSprintingPossible. */
    private boolean sprintPossible(boolean allowedInShallowWater) {
        return !blindnessActive && (food > 6 || mayFly) && (allowedInShallowWater || !isInShallowWater());
    }

    private boolean canStartSprinting(boolean forwardImpulse) {
        return !sprinting && forwardImpulse && sprintPossible(flying) && !(usingItem && !useCanSprint)
                && (!fallFlying || isUnderWater()) && (!movingSlowly() || isUnderWater());
    }

    private boolean shouldStopRunSprinting(boolean forwardImpulse) {
        return !sprintPossible(flying) || !forwardImpulse || horizontalCollision && !minorHorizontalCollision;
    }

    private boolean shouldStopSwimSprinting(boolean forwardImpulse) {
        return !sprintPossible(true) || !touchingWater || !forwardImpulse && !onGround && !input.shift();
    }

    private boolean isUnderWater() {
        return wasEyeInWater && touchingWater;
    }

    private boolean isInShallowWater() {
        return touchingWater && !isUnderWater();
    }

    /** Player.isSwimming. */
    private boolean isSwimming() {
        return !flying && !spectator && swimming;
    }

    /** LocalPlayer.isMovingSlowly: crouching, or crawling in the swimming pose out of water. */
    private boolean movingSlowly() {
        return crouching || pose == Pose.SWIMMING && !touchingWater;
    }

    private void setSprinting(boolean sprinting) {
        this.sprinting = sprinting;
        attributes.sprinting(sprinting);
    }

    /**
     * LocalPlayer.applyInput/modifyInput: 0.98, the item-use factor, the sneaking factor, then stretched to the
     * unit square.
     */
    private void applyInput(float moveStrafe, float moveForward) {
        if (moveStrafe * moveStrafe + moveForward * moveForward == 0.0F) {
            strafe = 0.0F;
            forwardInput = 0.0F;
            return;
        }
        float inX = moveStrafe * 0.98F;
        float inY = moveForward * 0.98F;
        if (usingItem) {
            inX *= useSpeedMultiplier;
            inY *= useSpeedMultiplier;
        }
        if (movingSlowly()) {
            float factor = (float) attributes.value(ModernAttributes.SNEAKING_SPEED);
            inX *= factor;
            inY *= factor;
        }
        float length = (float) Math.sqrt(inX * inX + inY * inY);
        if (length <= 0.0F) {
            strafe = inX;
            forwardInput = inY;
            return;
        }
        float directionX = inX * (1.0F / length);
        float directionY = inY * (1.0F / length);
        float absX = Math.abs(directionX);
        float absY = Math.abs(directionY);
        float tan = absY > absX ? absX / absY : absY / absX;
        float toSquare = (float) Math.sqrt(1.0F + tan * tan);
        float stretched = Math.min(length * toSquare, 1.0F);
        strafe = directionX * stretched;
        forwardInput = directionY * stretched;
    }

    private void jumpFromGround() {
        float power = (float) attributes.value(ModernAttributes.JUMP_STRENGTH) * blockJumpFactor()
                + (jumpBoostLevel > 0 ? 0.1F * jumpBoostLevel : 0.0F);
        if (power <= 1.0E-5F) {
            return;
        }
        motionY = Math.max(power, motionY);
        if (sprinting) {
            float angle = yaw * ((float) Math.PI / 180.0F);
            motionX += -sin(angle) * 0.2;
            motionZ += cos(angle) * 0.2;
        }
    }

    /** Player.tryToStartFallFlying with LivingEntity.canGlide. */
    private boolean tryToStartFallFlying() {
        if (!fallFlying && glider && !flying && !onGround && vehicleId < 0
                && levitationLevel == 0 && !touchingWater && !inLava()) {
            fallFlying = true;
            return true;
        }
        return false;
    }

    // ---- travel -----------------------------------------------------------------------------------------------

    /** Player.travel: swimming steers with the view, creative flight keeps its own vertical speed. */
    private void travel() {
        if (isSwimming()) {
            double lookY = -sin(pitch * ((float) Math.PI / 180.0F));
            double multiplier = lookY < -0.2 ? 0.085 : 0.06;
            if (lookY <= 0.0 || jumping
                    || fluids.kind(world.state(floor(x), floor(y + 1.0 - 0.1), floor(z))) != ModernFluids.NONE) {
                motionY += (lookY - motionY) * multiplier;
            }
        }
        double flyingMotionY = motionY;
        if ((touchingWater || inLava()) && !flying) {
            travelInFluid();
        } else if (fallFlying) {
            travelFallFlying();
        } else {
            travelInAir();
        }
        if (flying) {
            motionY = flyingMotionY * 0.6;
        }
    }

    /** LivingEntity.travelInAir with handleRelativeFrictionAndCalculateMovement. */
    private void travelInAir() {
        int[] below = blockPosBelowAffectingMovement();
        float blockFriction = onGround ? modifiedFriction(states.friction(blocks.blockOfState(
                world.state(below[0], below[1], below[2]))), (float) attributes.value(ModernAttributes.FRICTION_MODIFIER))
                : 1.0F;
        moveRelative(frictionInfluencedSpeed(blockFriction));
        handleOnClimbable();
        move(motionX, motionY, motionZ);
        double nextX = motionX;
        double nextY = motionY;
        double nextZ = motionZ;
        if ((horizontalCollision || jumping) && (onClimbable() || wasInPowderSnow && leatherBoots)) {
            nextY = 0.2;
        }
        if (levitationLevel > 0) {
            nextY += (0.05 * levitationLevel - nextY) * 0.2;
        } else if (world.isLoaded(below[0] >> 4, below[2] >> 4)) {
            nextY -= effectiveGravity();
        } else if (y > world.minY()) {
            nextY = -0.1;
        } else {
            nextY = 0.0;
        }
        float airDragModifier = (float) attributes.value(ModernAttributes.AIR_DRAG_MODIFIER);
        float friction = blockFriction * modifiedFriction(0.91F, airDragModifier);
        float verticalFriction = modifiedFriction(0.98F, airDragModifier);
        motionX = nextX * friction;
        motionY = nextY * verticalFriction;
        motionZ = nextZ * friction;
    }

    /** LivingEntity.travelInFluid. */
    private void travelInFluid() {
        boolean falling = motionY <= 0.0;
        double startY = y;
        double gravity = effectiveGravity();
        if (touchingWater) {
            float slowDown = sprinting ? 0.9F : 0.8F;
            float speed = 0.02F;
            float waterWalker = (float) attributes.value(ModernAttributes.WATER_MOVEMENT_EFFICIENCY);
            if (!onGround) {
                waterWalker *= 0.5F;
            }
            if (waterWalker > 0.0F) {
                slowDown += (0.54600006F - slowDown) * waterWalker;
                speed += ((float) attributes.value(ModernAttributes.MOVEMENT_SPEED) - speed) * waterWalker;
            }
            if (dolphinsGraceActive) {
                slowDown = 0.96F;
            }
            moveRelative(speed);
            move(motionX, motionY, motionZ);
            double nextY = motionY;
            if (horizontalCollision && onClimbable()) {
                nextY = 0.2;
            }
            motionX *= slowDown;
            motionY = fluidFallingAdjusted(gravity, falling, nextY * 0.8F);
            motionZ *= slowDown;
        } else {
            moveRelative(0.02F);
            move(motionX, motionY, motionZ);
            if (lavaHeight <= fluidJumpThreshold()) {
                motionX *= 0.5;
                motionY = fluidFallingAdjusted(gravity, falling, motionY * 0.8F);
                motionZ *= 0.5;
            } else {
                motionX *= 0.5;
                motionY *= 0.5;
                motionZ *= 0.5;
            }
            if (gravity != 0.0) {
                motionY += -gravity / 4.0;
            }
        }
        // jumpOutOfFluid
        if (horizontalCollision && isFree(motionX, motionY + 0.6F - y + startY, motionZ)) {
            motionY = 0.3F;
        }
    }

    /** LivingEntity.getFluidFallingAdjustedMovement, the vertical part. */
    private double fluidFallingAdjusted(double gravity, boolean falling, double motion) {
        if (gravity == 0.0 || sprinting) {
            return motion;
        }
        if (falling && Math.abs(motion - 0.005) >= 0.003 && Math.abs(motion - gravity / 16.0) < 0.003) {
            return -0.003;
        }
        return motion - gravity / 16.0;
    }

    /** Entity.isFree: no collision and no liquid in the box moved by the offset. */
    private boolean isFree(double dx, double dy, double dz) {
        double[] box = offset(currentBox(), dx, dy, dz);
        return !colliders.collect(this, box[0], box[1], box[2], box[3], box[4], box[5], true, false)
                && !containsAnyLiquid(box);
    }

    /** BlockGetter.containsAnyLiquid. */
    private boolean containsAnyLiquid(double[] box) {
        int x0 = floor(box[0]);
        int x1 = (int) Math.ceil(box[3]);
        int y0 = floor(box[1]);
        int y1 = (int) Math.ceil(box[4]);
        int z0 = floor(box[2]);
        int z1 = (int) Math.ceil(box[5]);
        for (int bx = x0; bx < x1; bx++) {
            for (int by = y0; by < y1; by++) {
                for (int bz = z0; bz < z1; bz++) {
                    if (fluids.kind(world.state(bx, by, bz)) != ModernFluids.NONE) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    /** LivingEntity.travelFallFlying (the client does not take wall damage; the server does). */
    private void travelFallFlying() {
        if (onClimbable()) {
            travelInAir();
            fallFlying = false;
            return;
        }
        float yawRadians = -yaw * ((float) Math.PI / 180.0F);
        float leanAngle = pitch * ((float) Math.PI / 180.0F);
        float xCos = cos(leanAngle);
        float xSin = sin(leanAngle);
        double lookX = sin(yawRadians) * xCos;
        double lookZ = cos(yawRadians) * xCos;
        double lookHorLength = Math.sqrt(lookX * lookX + lookZ * lookZ);
        double moveHorLength = Math.sqrt(motionX * motionX + motionZ * motionZ);
        double gravity = effectiveGravity();
        double cosLean = Math.cos(leanAngle);
        double liftForce = cosLean * cosLean;
        double mx = motionX;
        double my = motionY + gravity * (-1.0 + liftForce * 0.75);
        double mz = motionZ;
        if (my < 0.0 && lookHorLength > 0.0) {
            double convert = my * -0.1 * liftForce;
            mx += lookX * convert / lookHorLength;
            my += convert;
            mz += lookZ * convert / lookHorLength;
        }
        if (leanAngle < 0.0F && lookHorLength > 0.0) {
            double convert = moveHorLength * -xSin * 0.04;
            mx += -lookX * convert / lookHorLength;
            my += convert * 3.2;
            mz += -lookZ * convert / lookHorLength;
        }
        if (lookHorLength > 0.0) {
            mx += (lookX / lookHorLength * moveHorLength - mx) * 0.1;
            mz += (lookZ / lookHorLength * moveHorLength - mz) * 0.1;
        }
        motionX = mx * 0.99F;
        motionY = my * 0.98F;
        motionZ = mz * 0.99F;
        move(motionX, motionY, motionZ);
    }

    private static float modifiedFriction(float friction, float modifier) {
        return Math.clamp(1.0F - (1.0F - friction) * modifier, 0.0F, 1.0F);
    }

    private float frictionInfluencedSpeed(float blockFriction) {
        if (onGround) {
            float speed = (float) attributes.value(ModernAttributes.MOVEMENT_SPEED);
            return blockFriction > 0.6 ? speed * (0.21600002F / (blockFriction * blockFriction * blockFriction))
                    : speed;
        }
        if (flying) {
            return sprinting ? flyingSpeed * 2.0F : flyingSpeed;
        }
        return sprinting ? 0.025999999F : 0.02F;
    }

    private double effectiveGravity() {
        double gravity = attributes.value(ModernAttributes.GRAVITY);
        return motionY <= 0.0 && slowFallingActive ? Math.min(gravity, 0.01) : gravity;
    }

    /** Entity.moveRelative / getInputVector. */
    private void moveRelative(float speed) {
        double inX = strafe;
        double inZ = forwardInput;
        double length = inX * inX + inZ * inZ;
        if (length < 1.0E-7) {
            return;
        }
        if (length > 1.0) {
            double norm = Math.sqrt(length);
            inX /= norm;
            inZ /= norm;
        }
        inX *= speed;
        inZ *= speed;
        float sin = sin(yaw * ((float) Math.PI / 180.0F));
        float cos = cos(yaw * ((float) Math.PI / 180.0F));
        motionX += inX * cos - inZ * sin;
        motionZ += inZ * cos + inX * sin;
    }

    private void handleOnClimbable() {
        if (!onClimbable()) {
            return;
        }
        fallDistance = 0.0;
        motionX = Math.clamp(motionX, -0.15F, 0.15F);
        motionZ = Math.clamp(motionZ, -0.15F, 0.15F);
        motionY = Math.max(motionY, -0.15F);
        if (motionY < 0.0 && input.shift() && !blockNamed(stateAtFeet(), "scaffolding")) {
            motionY = 0.0;
        }
    }

    private boolean onClimbable() {
        if (spectator) {
            return false;
        }
        int bx = floor(x);
        int by = floor(y);
        int bz = floor(z);
        int state = world.state(bx, by, bz);
        int block = blocks.blockOfState(state);
        if (has(climbable, block)) {
            return true;
        }
        if (has(trapdoors, block) && blocks.value(state, "open") == index(block, "open", "true")) {
            int belowState = world.state(bx, by - 1, bz);
            int belowBlock = blocks.blockOfState(belowState);
            return belowBlock == ladder && facing(belowState).equals(facing(state));
        }
        return false;
    }

    private String facing(int state) {
        int block = blocks.blockOfState(state);
        for (String[] property : blocks.properties(block)) {
            if (property[0].equals("facing")) {
                return property[1 + blocks.value(state, "facing")];
            }
        }
        return "";
    }

    private int index(int block, String property, String value) {
        for (String[] values : blocks.properties(block)) {
            if (values[0].equals(property)) {
                for (int index = 1; index < values.length; index++) {
                    if (values[index].equals(value)) {
                        return index - 1;
                    }
                }
            }
        }
        return -1;
    }

    private int stateAtFeet() {
        return world.state(floor(x), floor(y), floor(z));
    }

    private boolean blockNamed(int state, String name) {
        return blocks.name(blocks.blockOfState(state)).equals(name);
    }

    // ---- fluids -----------------------------------------------------------------------------------------------

    /**
     * Entity.updateFluidInteraction with EntityFluidInteraction.update: the depth of water and lava in the box,
     * whether the eyes are in water, and the currents' push (none while flying).
     */
    private void updateFluidInteraction() {
        waterHeight = 0.0;
        lavaHeight = 0.0;
        eyeInWater = false;
        eyeInLava = false;
        boolean pushed = !flying;
        double[] box = currentBox();
        double minX = box[0] + 0.001;
        double minY = box[1] + 0.001;
        double minZ = box[2] + 0.001;
        int x0 = floor(minX);
        int y0 = floor(minY);
        int z0 = floor(minZ);
        int x1 = (int) Math.ceil(box[3] - 0.001) - 1;
        int y1 = (int) Math.ceil(box[4] - 0.001) - 1;
        int z1 = (int) Math.ceil(box[5] - 0.001) - 1;
        boolean loaded = true;
        for (int cx = (x0 - 1) >> 4; cx <= (x1 + 1) >> 4 && loaded; cx++) {
            for (int cz = (z0 - 1) >> 4; cz <= (z1 + 1) >> 4 && loaded; cz++) {
                loaded = world.isLoaded(cx, cz);
            }
        }
        double[] waterCurrent = new double[3];
        double[] lavaCurrent = new double[3];
        int waterCount = 0;
        int lavaCount = 0;
        double waterCurrentHeight = 0.0;
        double lavaCurrentHeight = 0.0;
        if (loaded) {
            int eyeX = floor(x);
            int eyeZ = floor(z);
            double eyeY = y + scaledEyeHeight(pose);
            for (int bx = x0; bx <= x1; bx++) {
                for (int by = y0; by <= y1; by++) {
                    for (int bz = z0; bz <= z1; bz++) {
                        int state = world.state(bx, by, bz);
                        int kind = fluids.kind(state);
                        if (kind == ModernFluids.NONE) {
                            continue;
                        }
                        double top = by + fluids.height(world, bx, by, bz, state);
                        if (top < minY) {
                            continue;
                        }
                        if (bx == eyeX && bz == eyeZ && eyeY >= by
                                && eyeY <= by + fluids.heightForCamera(world, bx, by, bz, state)) {
                            if (kind == ModernFluids.WATER) {
                                eyeInWater = true;
                            } else if (kind == ModernFluids.LAVA) {
                                eyeInLava = true;
                            }
                        }
                        double depth = top - y;
                        double[] flow = pushed ? fluids.flow(world, bx, by, bz, state, blocksFluidFlow) : null;
                        if (kind == ModernFluids.WATER) {
                            waterHeight = Math.max(depth, waterHeight);
                            if (pushed) {
                                waterCurrentHeight = Math.max(waterHeight, waterCurrentHeight);
                                accumulate(waterCurrent, flow, waterCurrentHeight);
                                waterCount++;
                            }
                        } else {
                            lavaHeight = Math.max(depth, lavaHeight);
                            if (pushed) {
                                lavaCurrentHeight = Math.max(lavaHeight, lavaCurrentHeight);
                                accumulate(lavaCurrent, flow, lavaCurrentHeight);
                                lavaCount++;
                            }
                        }
                    }
                }
            }
        }
        boolean water = waterHeight > 0.0;
        if (water) {
            fallDistance = 0.0;
        }
        touchingWater = water;
        if (pushed) {
            if (water) {
                applyCurrent(waterCurrent, waterCount, 0.014);
            }
            if (lavaHeight > 0.0) {
                applyCurrent(lavaCurrent, lavaCount, fastLava ? 0.007 : 0.0023333333333333335);
            }
        }
    }

    private static void accumulate(double[] current, double[] flow, double height) {
        double scale = height < 0.4 ? height : 1.0;
        current[0] += flow[0] * scale;
        current[1] += flow[1] * scale;
        current[2] += flow[2] * scale;
    }

    /** EntityFluidInteraction.CurrentAccumulator.applyTo for a player: the average flow, at least a nudge. */
    private void applyCurrent(double[] current, int count, double scale) {
        if (count == 0 || current[0] * current[0] + current[1] * current[1] + current[2] * current[2] < 1.0E-5F) {
            return;
        }
        double[] impulse = {current[0] / count * scale, current[1] / count * scale, current[2] / count * scale};
        double length = Math.sqrt(impulse[0] * impulse[0] + impulse[1] * impulse[1] + impulse[2] * impulse[2]);
        if (Math.abs(motionX) < 0.003 && Math.abs(motionZ) < 0.003 && length < 0.0045000000000000005) {
            impulse = ModernFluids.normalize(impulse);
            impulse[0] *= 0.0045000000000000005;
            impulse[1] *= 0.0045000000000000005;
            impulse[2] *= 0.0045000000000000005;
        }
        motionX += impulse[0];
        motionY += impulse[1];
        motionZ += impulse[2];
    }

    /** Player.updateSwimming with Entity's: start under water while sprinting, stop when out of water. */
    private void updateSwimming() {
        if (flying) {
            swimming = false;
        } else if (isSwimming()) {
            swimming = sprinting && touchingWater;
        } else {
            swimming = sprinting && isUnderWater() && fluids.kind(stateAtFeet()) == ModernFluids.WATER;
        }
    }

    // ---- block effects ----------------------------------------------------------------------------------------

    /**
     * Entity.applyEffectsFromBlocks: slime slows a walker, then every block passed through this tick applies its
     * effect (Entity.checkInsideBlocks), in the order the path met them.
     */
    private void applyEffectsFromBlocks() {
        if (steps.isEmpty()) {
            steps.add(new Step(oldX, oldY, oldZ, x, y, z, Double.NaN, Double.NaN));
        } else {
            Step last = steps.getLast();
            double dx = x - last.toX();
            double dy = y - last.toY();
            double dz = z - last.toZ();
            if (dx * dx + dy * dy + dz * dz > 9.9999994E-11F) {
                steps.add(new Step(last.toX(), last.toY(), last.toZ(), x, y, z, Double.NaN, Double.NaN));
            }
        }
        if (!spectator) {
            if (onGround) {
                int[] on = onPos(0.2F);
                if (blocks.blockOfState(world.state(on[0], on[1], on[2])) == slime) {
                    double absY = Math.abs(motionY);
                    if (absY < 0.1 && !input.shift()) {
                        double scale = 0.4 + absY * 0.2;
                        motionX *= scale;
                        motionZ *= scale;
                    }
                }
            }
            checkInsideBlocks();
        }
        steps.clear();
    }

    private void checkInsideBlocks() {
        visitedInside.clear();
        for (Step step : steps) {
            double[] from = {step.fromX(), step.fromY(), step.fromZ()};
            double[] delta = {step.toX() - step.fromX(), step.toY() - step.fromY(), step.toZ() - step.fromZ()};
            int iterationsLeft = 16;
            if (!Double.isNaN(step.deltaX()) && delta[0] * delta[0] + delta[1] * delta[1] + delta[2] * delta[2] > 0.0) {
                int[] order = Math.abs(step.deltaX()) < Math.abs(step.deltaZ()) ? new int[] {1, 2, 0}
                        : new int[] {1, 0, 2};
                double[] at = from;
                for (int axis : order) {
                    if (delta[axis] != 0.0) {
                        double[] to = at.clone();
                        to[axis] += delta[axis];
                        iterationsLeft -= checkInsideBlocks(at, to, iterationsLeft);
                        at = to;
                    }
                }
            } else {
                iterationsLeft -= checkInsideBlocks(from, new double[] {step.toX(), step.toY(), step.toZ()}, 16);
            }
            if (iterationsLeft <= 0) {
                double[] to = {step.toX(), step.toY(), step.toZ()};
                checkInsideBlocks(to, to, 1);
            }
        }
    }

    private int checkInsideBlocks(double[] from, double[] to, int maxIterations) {
        double half = scaledHalfWidth();
        double height = scaledHeight(pose);
        double[] target = {to[0] - half + 1.0E-5F, to[1] + 1.0E-5F, to[2] - half + 1.0E-5F,
            to[0] + half - 1.0E-5F, to[1] + height - 1.0E-5F, to[2] + half - 1.0E-5F};
        double dx = to[0] - from[0];
        double dy = to[1] - from[1];
        double dz = to[2] - from[2];
        boolean movedFar = dx * dx + dy * dy + dz * dz > 0.9999900000002526 * 0.9999900000002526;
        int[] lastIteration = {0};
        blockSteps.forEach(from[0], from[1], from[2], to[0], to[1], to[2], target, (bx, by, bz, iteration) -> {
            if (iteration >= maxIterations) {
                return false;
            }
            lastIteration[0] = iteration;
            int state = world.state(bx, by, bz);
            if (states.has(state, StateTable.StateFlag.AIR)) {
                return true;
            }
            int block = blocks.blockOfState(state);
            double[] inside = insideShape(block, by);
            boolean insideBlock = inside == null || collidedAlongVector(from, to, inside, bx, by, bz);
            boolean insideFluid = false;
            if (fluids.kind(state) != ModernFluids.NONE) {
                double[] fluidBox = {0.0, 0.0, 0.0, 1.0, fluids.height(world, bx, by, bz, state), 1.0};
                insideFluid = collidedAlongVector(from, to, fluidBox, bx, by, bz);
            }
            if ((insideBlock || insideFluid) && visitedInside.add((long) bx << 38 ^ (long) bz << 12 ^ by & 0xFFF)) {
                if (insideBlock) {
                    boolean precise = movedFar || target[0] < bx + 1 && target[3] > bx && target[1] < by + 1
                            && target[4] > by && target[2] < bz + 1 && target[5] > bz;
                    entityInside(block, state, bx, by, bz, precise);
                }
            }
            return true;
        });
        return lastIteration[0] + 1;
    }

    /**
     * BlockBehaviour.getEntityInsideCollisionShape, in block coordinates; null for the full block (the default).
     * Powder snow uses its collision shape when it has one; the other overrides (cauldrons, portals, tripwire)
     * have no movement effect.
     */
    private double[] insideShape(int block, int by) {
        if (block == powderSnow) {
            return powderSnowShape(by);
        }
        return null;
    }

    /** AABB.collidedAlongVector for the player's box moving from {@code from} to {@code to}. */
    private boolean collidedAlongVector(double[] from, double[] to, double[] boxes, int bx, int by, int bz) {
        double height = scaledHeight(pose);
        double centerX = from[0];
        double centerY = from[1] + height / 2.0;
        double centerZ = from[2];
        double endX = centerX + (to[0] - from[0]);
        double endY = centerY + (to[1] - from[1]);
        double endZ = centerZ + (to[2] - from[2]);
        double growX = scaledHalfWidth() - 1.0E-7;
        double growY = height / 2.0 - 1.0E-7;
        for (int at = 0; at < boxes.length; at += 6) {
            double minX = bx + boxes[at] - growX;
            double minY = by + boxes[at + 1] - growY;
            double minZ = bz + boxes[at + 2] - growX;
            double maxX = bx + boxes[at + 3] + growX;
            double maxY = by + boxes[at + 4] + growY;
            double maxZ = bz + boxes[at + 5] + growX;
            if (contains(minX, minY, minZ, maxX, maxY, maxZ, endX, endY, endZ)
                    || contains(minX, minY, minZ, maxX, maxY, maxZ, centerX, centerY, centerZ)
                    || BlockSteps.clip(minX, minY, minZ, maxX, maxY, maxZ, centerX, centerY, centerZ, endX, endY,
                    endZ) != null) {
                return true;
            }
        }
        return false;
    }

    private static boolean contains(double minX, double minY, double minZ, double maxX, double maxY, double maxZ,
                                    double x, double y, double z) {
        return x >= minX && x < maxX && y >= minY && y < maxY && z >= minZ && z < maxZ;
    }

    /** The movement effects of 26.3's {@code entityInside} overrides. */
    private void entityInside(int block, int state, int bx, int by, int bz, boolean precise) {
        if (block == cobweb) {
            if (weavingActive) {
                stuck(0.5, 0.25, 0.5);
            } else {
                stuck(0.25, 0.05F, 0.25);
            }
        } else if (block == sweetBerryBush) {
            stuck(0.8F, 0.75, 0.8F);
        } else if (block == powderSnow) {
            if (blocks.blockOfState(stateAtFeet()) == powderSnow) {
                stuck(0.9F, 1.5, 0.9F);
            }
            inPowderSnow = true;  // the FREEZE effect
        } else if (block == honey) {
            honeySlide(bx, by, bz);
        } else if (block == bubbleColumn && precise && !flying) {
            int above = world.state(bx, by + 1, bz);
            boolean nothingAbove = states.collision(above) == ShapeTable.EMPTY && fluids.kind(above) == ModernFluids.NONE;
            boolean dragDown = blocks.value(state, "drag") == index(block, "drag", "true");
            if (nothingAbove) {
                motionY = dragDown ? Math.max(-0.9, motionY - 0.03) : Math.min(1.8, motionY + 0.1);
            } else {
                motionY = dragDown ? Math.max(-0.3, motionY - 0.03) : Math.min(0.7, motionY + 0.06);
            }
        }
    }

    /** HoneyBlock: sliding down its side slows the fall to a steady 0.05. */
    private void honeySlide(int bx, int by, int bz) {
        if (onGround || y > by + 0.9375 - 1.0E-7 || motionY / 0.98F + 0.08 >= -0.08) {
            return;
        }
        double dx = Math.abs(bx + 0.5 - x);
        double dz = Math.abs(bz + 0.5 - z);
        double overlap = 0.4375 + scaledHalfWidth();
        if (!(dx + 1.0E-7 > overlap || dz + 1.0E-7 > overlap)) {
            return;
        }
        double oldDeltaY = motionY / 0.98F + 0.08;
        double newDeltaY = (-0.05 - 0.08) * 0.98F;
        if (oldDeltaY < -0.13) {
            double reduction = -0.05 / oldDeltaY;
            motionX *= reduction;
            motionZ *= reduction;
        }
        motionY = newDeltaY;
        fallDistance = 0.0;
    }

    /** Player.makeStuckInBlock: the next move is scaled (not while flying). */
    private void stuck(double x, double y, double z) {
        if (flying) {
            return;
        }
        fallDistance = 0.0;
        stuckX = x;
        stuckY = y;
        stuckZ = z;
    }

    /** LocalPlayer.moveTowardsClosestSpace: a corner inside a suffocating block nudges the player out. */
    private void moveTowardsClosestSpace(double pointX, double pointZ) {
        int bx = floor(pointX);
        int bz = floor(pointZ);
        if (!suffocatesAt(bx, bz)) {
            return;
        }
        double xd = pointX - bx;
        double zd = pointZ - bz;
        int[] stepX = {-1, 1, 0, 0};  // west, east, north, south
        int[] stepZ = {0, 0, -1, 1};
        int best = -1;
        double closest = Double.MAX_VALUE;
        for (int direction = 0; direction < 4; direction++) {
            double axisDistance = stepX[direction] != 0 ? xd : zd;
            double toEdge = stepX[direction] + stepZ[direction] > 0 ? 1.0 - axisDistance : axisDistance;
            if (toEdge < closest && !suffocatesAt(bx + stepX[direction], bz + stepZ[direction])) {
                closest = toEdge;
                best = direction;
            }
        }
        if (best >= 0) {
            if (stepX[best] != 0) {
                motionX = 0.1 * stepX[best];
            } else {
                motionZ = 0.1 * stepZ[best];
            }
        }
    }

    private boolean suffocatesAt(int bx, int bz) {
        double[] box = currentBox();
        return colliders.collect(this, bx + EPSILON, box[1] + EPSILON, bz + EPSILON, bx + 1.0 - EPSILON,
                box[4] - EPSILON, bz + 1.0 - EPSILON, true, true);
    }

    /** Player.updatePlayerPose. */
    private void updatePlayerPose() {
        if (!fits(Pose.SWIMMING)) {
            return;
        }
        Pose desired = isSwimming() ? Pose.SWIMMING
                : fallFlying ? Pose.FALL_FLYING
                : autoSpinAttackFlag ? Pose.SPIN_ATTACK
                : input.shift() && !flying ? Pose.CROUCHING
                : Pose.STANDING;
        if (spectator || fits(desired)) {
            pose = desired;
        } else if (fits(Pose.CROUCHING)) {
            pose = Pose.CROUCHING;
        } else {
            pose = Pose.SWIMMING;
        }
    }

    private boolean fits(Pose candidate) {
        double[] box = box(candidate.height);
        return !colliders.collect(this, box[0] + EPSILON, box[1] + EPSILON, box[2] + EPSILON, box[3] - EPSILON,
                box[4] - EPSILON, box[5] - EPSILON, true, false);
    }

    // ---- context-dependent collision shapes -------------------------------------------------------------------

    /** PowderSnowBlock.getCollisionShape: a 0.9 floor when falling far, a full block for leather boots. */
    private double[] powderSnowShape(int by) {
        if (fallDistance > 2.5) {
            return POWDER_SNOW_FALLING;
        }
        if (leatherBoots && y > by + 1.0 - 1.0E-5F && !input.shift()) {
            return FULL_BLOCK;
        }
        return null;
    }

    /** ScaffoldingBlock.getCollisionShape: stand on top unless descending; a bottom lip on unstable pieces. */
    private double[] scaffoldingShape(int block, int state, int by) {
        if (y > by + 1.0 - 1.0E-5F && !input.shift()) {
            return SCAFFOLDING_STABLE;
        }
        boolean bottom = blocks.value(state, "bottom") == index(block, "bottom", "true");
        boolean distanceZero = blocks.value(state, "distance") == index(block, "distance", "0");
        return !distanceZero && bottom && y > by - 1.0E-5F ? SCAFFOLDING_UNSTABLE_BOTTOM : null;
    }

    private static final double[] FULL_BLOCK = {0, 0, 0, 1, 1, 1};
    private static final double[] POWDER_SNOW_FALLING = {0, 0, 0, 1, 0.9F, 1};
    private static final double[] SCAFFOLDING_STABLE = {
        0, 14 / 16.0, 0, 1, 1, 1,
        0, 0, 0, 2 / 16.0, 1, 2 / 16.0,
        14 / 16.0, 0, 0, 1, 1, 2 / 16.0,
        14 / 16.0, 0, 14 / 16.0, 1, 1, 1,
        0, 0, 14 / 16.0, 2 / 16.0, 1, 1,
    };
    private static final double[] SCAFFOLDING_UNSTABLE_BOTTOM = {0, 0, 0, 1, 2 / 16.0, 1};

    // ---- Entity.move ------------------------------------------------------------------------------------------

    private void move(double deltaX, double deltaY, double deltaZ) {
        if (spectator) {  // Entity.move with noPhysics
            x += deltaX;
            y += deltaY;
            z += deltaZ;
            horizontalCollision = false;
            verticalCollision = false;
            verticalCollisionBelow = false;
            minorHorizontalCollision = false;
            return;
        }
        if (stuckX * stuckX + stuckY * stuckY + stuckZ * stuckZ > 1.0E-7) {
            deltaX *= stuckX;
            deltaY *= stuckY;
            deltaZ *= stuckZ;
            stuckX = 0.0;
            stuckY = 0.0;
            stuckZ = 0.0;
            motionX = 0.0;
            motionY = 0.0;
            motionZ = 0.0;
        }
        double[] backedOff = backOffFromEdge(deltaX, deltaY, deltaZ);
        deltaX = backedOff[0];
        deltaZ = backedOff[2];
        double[] movement = collide(deltaX, deltaY, deltaZ);
        double length = movement[0] * movement[0] + movement[1] * movement[1] + movement[2] * movement[2];
        if (length > 1.0E-7 || deltaX * deltaX + deltaY * deltaY + deltaZ * deltaZ - length < 1.0E-7) {
            Step step = new Step(x, y, z, x + movement[0], y + movement[1], z + movement[2], deltaX, deltaZ);
            if (steps.size() >= 100) {  // Entity.addMovementThisTick merges the oldest two
                Step first = steps.removeFirst();
                Step second = steps.removeFirst();
                steps.addFirst(new Step(first.fromX(), first.fromY(), first.fromZ(), second.toX(), second.toY(),
                        second.toZ(), first.deltaX(), first.deltaZ()));
            }
            steps.add(step);
            x += movement[0];
            y += movement[1];
            z += movement[2];
        }
        boolean collidedX = !equal(deltaX, movement[0]);
        boolean collidedZ = !equal(deltaZ, movement[2]);
        horizontalCollision = collidedX || collidedZ;
        boolean movedVertically = Math.abs(deltaY) > 0.0;
        verticalCollision = deltaY != movement[1];
        verticalCollisionBelow = verticalCollision && deltaY < 0.0;
        onGround = verticalCollisionBelow;
        checkSupportingBlock(movement[0], movement[2]);
        minorHorizontalCollision = horizontalCollision && horizontalCollisionMinor(movement[0], movement[2]);
        int[] effectPos = onPos(0.2F);
        int effectBlock = blocks.blockOfState(world.state(effectPos[0], effectPos[1], effectPos[2]));
        // LivingEntity.checkFallDamage refreshes the fluids out of water; Entity's tracks the distance (the server
        // deals the damage)
        if (!touchingWater) {
            updateFluidInteraction();
        }
        if (!touchingWater && movement[1] < 0.0) {
            fallDistance -= (float) movement[1];
        }
        if (onGround) {
            if (fallDistance > 0.0) {
                landedFall = Math.max(landedFall, (float) fallDistance);
            }
            fallDistance = 0.0;
        }
        double horizontal = Math.sqrt(movement[0] * movement[0] + movement[2] * movement[2]);
        if (onGround && !flying && !spectator) {
            walkDistance += (float) (horizontal * 0.6);
            if (!crouching && walkDistance > nextStep && effectBlock != 0) {
                nextStep = (int) walkDistance + 1.0F;
                stepped = true;
            }
        } else if (touchingWater && !flying && !spectator) {
            double total = Math.sqrt(movement[0] * movement[0] + movement[1] * movement[1] + movement[2] * movement[2]);
            walkDistance += (float) (total * 0.6);
            if (walkDistance > nextStep) {
                nextStep = (int) walkDistance + 1.0F;
                stepped = true;
            }
        }
        if (movedVertically && verticalCollision || horizontalCollision) {
            restitute(effectBlock, collidedX, collidedZ, movement[1]);
        }
        float speedFactor = blockSpeedFactor();
        motionX *= speedFactor;
        motionZ *= speedFactor;
    }

    private static boolean equal(double a, double b) {
        return Math.abs(b - a) < 1.0E-5F;
    }

    /** Entity.restituteMovementAfterCollisions: a player bounces only off bouncy blocks, unless sneaking. */
    private void restitute(int effectBlock, boolean collidedX, boolean collidedZ, double movedY) {
        boolean suppressed = input.shift();
        double restitution = suppressed ? 0.0 : attributes.value(ModernAttributes.BOUNCINESS);
        double currentY = motionY;
        double afterX = collidedX ? -motionX * restitution : motionX;
        double afterZ = collidedZ ? -motionZ * restitution : motionZ;
        double afterY = motionY;
        if (verticalCollision) {
            if (verticalCollisionBelow) {
                restitution = !(-currentY <= effectiveGravity()) && !suppressed && !has(suppressesBounce, effectBlock)
                        ? Math.max(restitution, effectBlock < 0 ? 0.0 : states.bounceRestitution(effectBlock)) : 0.0;
            }
            double gravityCompensation = 0.0;
            double drag = 1.0;
            if (restitution > 0.0) {
                double portion = movedY / currentY;
                gravityCompensation = portion * effectiveGravity();
                double airDrag = modifiedFriction(0.98F, (float) attributes.value(ModernAttributes.AIR_DRAG_MODIFIER));
                drag = 1.0 + portion * (airDrag - 1.0);
            }
            afterY = (gravityCompensation - currentY) * drag * restitution;
        }
        motionX = afterX;
        motionY = afterY;
        motionZ = afterZ;
    }

    /** LocalPlayer.isHorizontalCollisionMinor: the wall is nearly parallel to where the player walks. */
    private boolean horizontalCollisionMinor(double movedX, double movedZ) {
        float radians = yaw * ((float) Math.PI / 180.0F);
        double sin = sin(radians);
        double cos = cos(radians);
        double wantX = strafe * cos - forwardInput * sin;
        double wantZ = forwardInput * cos + strafe * sin;
        double wantLength = wantX * wantX + wantZ * wantZ;
        double movedLength = movedX * movedX + movedZ * movedZ;
        if (wantLength < 1.0E-5F || movedLength < 1.0E-5F) {
            return false;
        }
        double angle = Math.acos((wantX * movedX + wantZ * movedZ) / Math.sqrt(wantLength * movedLength));
        return angle < 0.13962634F;
    }

    /** Player.maybeBackOffFromEdge: a sneaking player stops at edges higher than a step. */
    private double[] backOffFromEdge(double deltaX, double deltaY, double deltaZ) {
        float maxDownStep = (float) attributes.value(ModernAttributes.STEP_HEIGHT);
        if (flying || deltaY > 0.0 || !input.shift() || !aboveGround(maxDownStep)) {
            return new double[] {deltaX, deltaY, deltaZ};
        }
        double stepX = Math.signum(deltaX) * 0.05;
        double stepZ = Math.signum(deltaZ) * 0.05;
        while (deltaX != 0.0 && canFallAtLeast(deltaX, 0.0, maxDownStep)) {
            if (Math.abs(deltaX) <= 0.05) {
                deltaX = 0.0;
                break;
            }
            deltaX -= stepX;
        }
        while (deltaZ != 0.0 && canFallAtLeast(0.0, deltaZ, maxDownStep)) {
            if (Math.abs(deltaZ) <= 0.05) {
                deltaZ = 0.0;
                break;
            }
            deltaZ -= stepZ;
        }
        while (deltaX != 0.0 && deltaZ != 0.0 && canFallAtLeast(deltaX, deltaZ, maxDownStep)) {
            deltaX = Math.abs(deltaX) <= 0.05 ? 0.0 : deltaX - stepX;
            deltaZ = Math.abs(deltaZ) <= 0.05 ? 0.0 : deltaZ - stepZ;
        }
        return new double[] {deltaX, deltaY, deltaZ};
    }

    private boolean aboveGround(float maxDownStep) {
        return onGround || fallDistance < maxDownStep && !canFallAtLeast(0.0, 0.0, maxDownStep - fallDistance);
    }

    private boolean canFallAtLeast(double deltaX, double deltaZ, double minHeight) {
        double[] box = currentBox();
        return !colliders.collect(this, box[0] + EPSILON + deltaX, box[1] - minHeight - EPSILON,
                box[2] + EPSILON + deltaZ, box[3] - EPSILON + deltaX, box[1], box[5] - EPSILON + deltaZ, true);
    }

    /** Entity.collide: collisions, then the step-up search. */
    private double[] collide(double moveX, double moveY, double moveZ) {
        double[] box = currentBox();
        double[] step;
        if (moveX * moveX + moveY * moveY + moveZ * moveZ == 0.0) {
            step = new double[] {moveX, moveY, moveZ};
        } else {
            double[] reach = expandTowards(box, moveX, moveY, moveZ);
            colliders.collect(this, reach[0], reach[1], reach[2], reach[3], reach[4], reach[5], false);
            step = collideWithShapes(moveX, moveY, moveZ, box, colliders);
        }
        boolean collidedX = moveX != step[0];
        boolean collidedY = moveY != step[1];
        boolean collidedZ = moveZ != step[2];
        boolean groundedNow = collidedY && moveY < 0.0;
        float maxUpStep = (float) attributes.value(ModernAttributes.STEP_HEIGHT);
        if (maxUpStep > 0.0F && (groundedNow || onGround) && (collidedX || collidedZ)) {
            double[] grounded = groundedNow ? offset(box, 0.0, step[1], 0.0) : box;
            double[] reach = expandTowards(grounded, moveX, maxUpStep, moveZ);
            if (!groundedNow) {
                reach = expandTowards(reach, 0.0, MIN_STEP_DOWN, 0.0);
            }
            stepColliders.collect(this, reach[0], reach[1], reach[2], reach[3], reach[4], reach[5], false);
            float[] heights = stepColliders.stepHeights(grounded[1], maxUpStep, (float) step[1]);
            for (float height : heights) {
                double[] stepped = collideWithShapes(moveX, height, moveZ, grounded, stepColliders);
                if (stepped[0] * stepped[0] + stepped[2] * stepped[2] > step[0] * step[0] + step[2] * step[2]) {
                    stepped[1] -= box[1] - grounded[1];
                    return stepped;
                }
            }
        }
        return step;
    }

    /** Entity.collideWithShapes: Y first, then the larger horizontal axis. */
    private static double[] collideWithShapes(double moveX, double moveY, double moveZ, double[] box,
                                              Colliders shapes) {
        if (shapes.count == 0) {
            return new double[] {moveX, moveY, moveZ};
        }
        double[] resolved = new double[3];
        double[] moving = box.clone();
        int[] order = Math.abs(moveX) < Math.abs(moveZ) ? new int[] {1, 2, 0} : new int[] {1, 0, 2};
        double[] wanted = {moveX, moveY, moveZ};
        for (int axis : order) {
            if (wanted[axis] != 0.0) {
                double distance = shapes.collide(axis, moving, wanted[axis]);
                resolved[axis] = distance;
                moving[axis] += distance;
                moving[axis + 3] += distance;
            }
        }
        return resolved;
    }

    private void checkSupportingBlock(double movedX, double movedZ) {
        if (!onGround) {
            onGroundNoBlocks = false;
            supported = false;
            return;
        }
        double[] box = currentBox();
        boolean found = findSupport(box[0], box[1] - 1.0E-6, box[2], box[3], box[1], box[5]);
        if (!found && !onGroundNoBlocks) {
            found = findSupport(box[0] - movedX, box[1] - 1.0E-6, box[2] - movedZ, box[3] - movedX, box[1],
                    box[5] - movedZ);
            supported = found;
        } else {
            supported = found;
        }
        onGroundNoBlocks = !found;
    }

    /** CollisionGetter.findSupportingBlock: the colliding block nearest the player's feet. */
    private boolean findSupport(double minX, double minY, double minZ, double maxX, double maxY, double maxZ) {
        colliders.collect(this, minX, minY, minZ, maxX, maxY, maxZ, false);
        double best = Double.MAX_VALUE;
        boolean found = false;
        for (int index = 0; index < colliders.count; index++) {
            int bx = colliders.blockX[index];
            if (bx == Integer.MIN_VALUE) {
                continue;  // the world border is not a supporting block
            }
            int by = colliders.blockY[index];
            int bz = colliders.blockZ[index];
            double dx = bx + 0.5 - x;
            double dy = by + 0.5 - y;
            double dz = bz + 0.5 - z;
            double distance = dx * dx + dy * dy + dz * dz;
            if (distance < best || distance == best && (!found || compare(supportX, supportY, supportZ, bx, by, bz) < 0)) {
                best = distance;
                found = true;
                supportX = bx;
                supportY = by;
                supportZ = bz;
            }
        }
        return found;
    }

    /** Vec3i.compareTo: y, then z, then x. */
    private static int compare(int ax, int ay, int az, int bx, int by, int bz) {
        if (ay != by) {
            return Integer.compare(ay, by);
        }
        return az != bz ? Integer.compare(az, bz) : Integer.compare(ax, bx);
    }

    /** Entity.getOnPos(offset). */
    private int[] onPos(float offset) {
        if (supported) {
            if (!(offset > 1.0E-5F)) {
                return new int[] {supportX, supportY, supportZ};
            }
            int block = blocks.blockOfState(world.state(supportX, supportY, supportZ));
            boolean keep = offset <= 0.5 && (has(fences, block) || has(walls, block) || has(fenceGates, block));
            return keep ? new int[] {supportX, supportY, supportZ}
                    : new int[] {supportX, floor(y - offset), supportZ};
        }
        return new int[] {floor(x), floor(y - offset), floor(z)};
    }

    private int[] blockPosBelowAffectingMovement() {
        return onPos(0.500001F);
    }

    private float blockJumpFactor() {
        float here = states.jumpFactor(blocks.blockOfState(stateAtFeet()));
        int[] below = blockPosBelowAffectingMovement();
        float under = states.jumpFactor(blocks.blockOfState(world.state(below[0], below[1], below[2])));
        return here == 1.0 ? under : here;
    }

    /** LivingEntity.getBlockSpeedFactor: Entity's, lerped toward 1 by movement efficiency. */
    private float blockSpeedFactor() {
        int block = blocks.blockOfState(stateAtFeet());
        float here = states.speedFactor(block);
        float factor;
        if (block != water && block != bubbleColumn && here == 1.0) {
            int[] below = blockPosBelowAffectingMovement();
            factor = states.speedFactor(blocks.blockOfState(world.state(below[0], below[1], below[2])));
        } else {
            factor = here;
        }
        float efficiency = (float) attributes.value(ModernAttributes.MOVEMENT_EFFICIENCY);
        return factor + efficiency * (1.0F - factor);
    }

    // ---- boxes ------------------------------------------------------------------------------------------------

    private double[] currentBox() {
        return box(pose.height);
    }

    /** EntityDimensions.makeBoundingBox: half width and height are floats widened to doubles. */
    private double[] box(float height) {
        float half = scaledHalfWidth();
        float scaledH = height * scale();
        return new double[] {x - half, y, z - half, x + half, y + scaledH, z + half};
    }

    private static double[] offset(double[] box, double dx, double dy, double dz) {
        return new double[] {box[0] + dx, box[1] + dy, box[2] + dz, box[3] + dx, box[4] + dy, box[5] + dz};
    }

    private static double[] expandTowards(double[] box, double dx, double dy, double dz) {
        double[] out = box.clone();
        out[dx < 0.0 ? 0 : 3] += dx;
        out[dy < 0.0 ? 1 : 4] += dy;
        out[dz < 0.0 ? 2 : 5] += dz;
        return out;
    }

    static int floor(double value) {
        int truncated = (int) value;
        return value < truncated ? truncated - 1 : truncated;
    }

    float sin(float radians) {
        if (v778) {
            return radians >= 0.0F
                    ? SIN_264[(int) ((long) (radians * 10430.378350470453 + 0.5) & 65535L)]
                    : -SIN_264[(int) ((long) (-radians * 10430.378350470453 + 0.5) & 65535L)];
        }
        return SIN[(int) ((long) (radians * 10430.378350470453) & 65535L)];
    }

    float cos(float radians) {
        if (v778) {
            return radians >= 0.0F
                    ? SIN_264[(int) ((long) (radians * 10430.378350470453 + 16384.0 + 0.5) & 65535L)]
                    : SIN_264[(int) ((long) (-radians * 10430.378350470453 + 16384.0 + 0.5) & 65535L)];
        }
        return SIN[(int) ((long) (radians * 10430.378350470453 + 16384.0) & 65535L)];
    }

    // ---- block collisions ---------------------------------------------------------------------------------

    /**
     * The block collision shapes inside a box (26.3 {@code BlockCollisions}): each block's boxes in world
     * coordinates, kept per block because 26.3 rounds a tiny remaining distance to zero between shapes.
     */
    private static final class Colliders {
        double[] boxes = new double[6 * 64];
        int[] shapeEnd = new int[64];
        int[] blockX = new int[64];
        int[] blockY = new int[64];
        int[] blockZ = new int[64];
        int count;
        private int boxCount;

        boolean collect(ModernMovement movement, double minX, double minY, double minZ, double maxX, double maxY,
                        double maxZ, boolean any) {
            return collect(movement, minX, minY, minZ, maxX, maxY, maxZ, any, false);
        }

        /**
         * Collects colliders strictly intersecting the box: the world border when the player is near it, then
         * blocks (26.3 Entity.collectColliders order). With {@code any}, stops at the first and says so; with
         * {@code suffocating}, only suffocating blocks count (CollisionGetter.collidesWithSuffocatingBlock).
         */
        boolean collect(ModernMovement movement, double minX, double minY, double minZ, double maxX, double maxY,
                        double maxZ, boolean any, boolean suffocating) {
            count = 0;
            boxCount = 0;
            ModernWorldBorder border = movement.border;
            if (!suffocating && !movement.spectator
                    && border.isInsideCloseToBorder(movement.x, movement.z, new double[] {minX, minY, minZ, maxX, maxY, maxZ})) {
                double[] slabs = border.collisionBoxes();
                boolean hits = false;
                for (int at = 0; at < slabs.length && !hits; at += 6) {
                    hits = slabs[at] < maxX && slabs[at + 3] > minX && slabs[at + 2] < maxZ && slabs[at + 5] > minZ;
                }
                if (any && hits) {
                    count = 1;
                    return true;
                }
                if (!any) {
                    add(slabs, 0.0, 0.0, 0.0, Integer.MIN_VALUE, 0, 0);
                }
            }
            if (!suffocating && !movement.spectator && movement.entities != null) {
                for (ModernEntities.Entity entity : movement.entities.all()) {
                    if (entity.id() == movement.selfEntityId || entity.id() == movement.vehicleId
                            || !movement.isSolidEntity(entity)) {
                        continue;
                    }
                    double half = entity.width() * 0.5;
                    if (half <= 0.0 || entity.height() <= 0.0) {
                        continue;
                    }
                    double eMinX = entity.x() - half;
                    double eMinY = entity.y();
                    double eMinZ = entity.z() - half;
                    double eMaxX = entity.x() + half;
                    double eMaxY = entity.y() + entity.height();
                    double eMaxZ = entity.z() + half;
                    if (eMinX < maxX && eMaxX > minX && eMinY < maxY && eMaxY > minY
                            && eMinZ < maxZ && eMaxZ > minZ) {
                        if (any) {
                            count = 1;
                            return true;
                        }
                        add(new double[] {eMinX, eMinY, eMinZ, eMaxX, eMaxY, eMaxZ},
                                0.0, 0.0, 0.0, Integer.MIN_VALUE, 0, 0);
                    }
                }
            }
            int x0 = floor(minX - EPSILON) - 1;
            int x1 = floor(maxX + EPSILON) + 1;
            int y0 = floor(minY - EPSILON) - 1;
            int y1 = floor(maxY + EPSILON) + 1;
            int z0 = floor(minZ - EPSILON) - 1;
            int z1 = floor(maxZ + EPSILON) + 1;
            ModernWorld world = movement.world;
            for (int bx = x0; bx <= x1; bx++) {
                for (int bz = z0; bz <= z1; bz++) {
                    if (!world.isLoaded(bx >> 4, bz >> 4)) {
                        continue;  // the client has no collisions in chunks it does not have
                    }
                    for (int by = y0; by <= y1; by++) {
                        int faces = (bx == x0 || bx == x1 ? 1 : 0) + (by == y0 || by == y1 ? 1 : 0)
                                + (bz == z0 || bz == z1 ? 1 : 0);
                        if (faces == 3) {
                            continue;
                        }
                        int state = world.state(bx, by, bz);
                        if (suffocating && !movement.states.has(state, StateTable.StateFlag.SUFFOCATING)) {
                            continue;
                        }
                        int block = movement.blocks.blockOfState(state);
                        double[] source;
                        boolean large;
                        if (block == movement.scaffolding || block == movement.powderSnow) {
                            source = block == movement.scaffolding ? movement.scaffoldingShape(block, state, by)
                                    : movement.powderSnowShape(by);
                            if (source == null) {
                                continue;
                            }
                            large = false;
                        } else {
                            int shape = movement.states.collision(state);
                            if (shape == ShapeTable.EMPTY) {
                                continue;
                            }
                            source = movement.shapes.boxes(shape);
                            large = movement.largeShape[shape];
                        }
                        if (faces == 1 && !large || faces == 2 && block != movement.movingPiston) {
                            continue;
                        }
                        double[] offset = movement.blockOffset(block, bx, bz);
                        boolean hits = false;
                        for (int at = 0; at < source.length && !hits; at += 6) {
                            hits = bx + offset[0] + source[at] < maxX && bx + offset[0] + source[at + 3] > minX
                                    && by + offset[1] + source[at + 1] < maxY && by + offset[1] + source[at + 4] > minY
                                    && bz + offset[2] + source[at + 2] < maxZ && bz + offset[2] + source[at + 5] > minZ;
                        }
                        if (!hits) {
                            continue;
                        }
                        if (any) {
                            count = 1;
                            return true;
                        }
                        add(source, bx + offset[0], by + offset[1], bz + offset[2], bx, by, bz);
                    }
                }
            }
            return count > 0;
        }

        private void add(double[] source, double ox, double oy, double oz, int bx, int by, int bz) {
            int boxes = source.length / 6;
            if ((boxCount + boxes) * 6 > this.boxes.length) {
                this.boxes = Arrays.copyOf(this.boxes, Math.max(this.boxes.length * 2, (boxCount + boxes) * 6));
            }
            if (count == shapeEnd.length) {
                shapeEnd = Arrays.copyOf(shapeEnd, count * 2);
                blockX = Arrays.copyOf(blockX, count * 2);
                blockY = Arrays.copyOf(blockY, count * 2);
                blockZ = Arrays.copyOf(blockZ, count * 2);
            }
            for (int at = 0; at < source.length; at += 6) {
                int to = boxCount * 6;
                this.boxes[to] = source[at] + ox;
                this.boxes[to + 1] = source[at + 1] + oy;
                this.boxes[to + 2] = source[at + 2] + oz;
                this.boxes[to + 3] = source[at + 3] + ox;
                this.boxes[to + 4] = source[at + 4] + oy;
                this.boxes[to + 5] = source[at + 5] + oz;
                boxCount++;
            }
            shapeEnd[count] = boxCount;
            blockX[count] = bx;
            blockY[count] = by;
            blockZ[count] = bz;
            count++;
        }

        /** Shapes.collide over every collider along one axis (0 x, 1 y, 2 z). */
        double collide(int axis, double[] moving, double distance) {
            int b = axis == 0 ? 1 : 0;
            int c = axis == 2 ? 1 : 2;
            int start = 0;
            for (int shape = 0; shape < count; shape++) {
                if (Math.abs(distance) < EPSILON) {
                    return 0.0;
                }
                int end = shapeEnd[shape];
                for (int box = start; box < end; box++) {
                    int at = box * 6;
                    // VoxelShape.collideX: overlapping on the other two axes by more than the epsilon
                    if (boxes[at + b] <= moving[b + 3] - EPSILON && boxes[at + b + 3] > moving[b] + EPSILON
                            && boxes[at + c] <= moving[c + 3] - EPSILON && boxes[at + c + 3] > moving[c] + EPSILON) {
                        if (distance > 0.0 && boxes[at + axis] > moving[axis + 3] - EPSILON) {
                            distance = Math.min(distance, boxes[at + axis] - moving[axis + 3]);
                        } else if (distance < 0.0 && boxes[at + axis + 3] <= moving[axis] + EPSILON) {
                            distance = Math.max(distance, boxes[at + axis + 3] - moving[axis]);
                        }
                    }
                }
                start = end;
            }
            return distance;
        }

        /**
         * Entity.collectCandidateStepUpHeights: each collider's Y coordinates relative to the grounded box, up to
         * the step height, sorted. Box lists give the coordinates of the boxes' faces; 26.3's voxel shapes can add
         * unused grid lines, which only add later candidates.
         */
        float[] stepHeights(double groundY, float maxStep, float skip) {
            float[] found = new float[8];
            int size = 0;
            int start = 0;
            double[] coords = new double[16];
            for (int shape = 0; shape < count; shape++) {
                int end = shapeEnd[shape];
                int coordCount = 0;
                for (int box = start; box < end; box++) {
                    if (coordCount + 2 > coords.length) {
                        coords = Arrays.copyOf(coords, coords.length * 2);
                    }
                    coords[coordCount++] = boxes[box * 6 + 1];
                    coords[coordCount++] = boxes[box * 6 + 4];
                }
                Arrays.sort(coords, 0, coordCount);
                for (int index = 0; index < coordCount; index++) {
                    float relative = (float) (coords[index] - groundY);
                    if (relative < 0.0F || relative == skip) {
                        continue;
                    }
                    if (relative > maxStep) {
                        break;
                    }
                    boolean known = false;
                    for (int seen = 0; seen < size && !known; seen++) {
                        known = found[seen] == relative;
                    }
                    if (!known) {
                        if (size == found.length) {
                            found = Arrays.copyOf(found, size * 2);
                        }
                        found[size++] = relative;
                    }
                }
                start = end;
            }
            float[] heights = Arrays.copyOf(found, size);
            Arrays.sort(heights);
            return heights;
        }
    }

    /** The random offset of blocks like bamboo and pointed dripstone (26.3 {@code BlockBehaviour.offsetType}). */
    private double[] blockOffset(int block, int bx, int bz) {
        int type = states.offsetType(block);
        if (type == StateTable.OFFSET_NONE) {
            return NO_OFFSET;
        }
        long seed = seed(bx, 0, bz);
        float maxHorizontal = states.maxHorizontalOffset(block);
        double offsetX = Math.clamp(((seed & 15L) / 15.0F - 0.5) * 0.5, -maxHorizontal, maxHorizontal);
        double offsetY = type == StateTable.OFFSET_XYZ
                ? ((seed >> 4 & 15L) / 15.0F - 1.0) * states.maxVerticalOffset(block) : 0.0;
        double offsetZ = Math.clamp(((seed >> 8 & 15L) / 15.0F - 0.5) * 0.5, -maxHorizontal, maxHorizontal);
        return new double[] {offsetX, offsetY, offsetZ};
    }

    private static final double[] NO_OFFSET = new double[3];

    /** Mth.getSeed. */
    private static long seed(int x, int y, int z) {
        long seed = (long) (x * 3129871) ^ (long) z * 116129781L ^ (long) y;
        seed = seed * seed * 42317861L + seed * 11L;
        return seed >> 16;
    }

    // ---- tags --------------------------------------------------------------------------------------------------

    private void refreshTags() {
        Map<String, int[]> tags = registries.tags("block");
        if (tags == tagSource) {
            return;
        }
        tagSource = tags;
        climbable = tag(tags, "climbable");
        fences = tag(tags, "fences");
        walls = tag(tags, "walls");
        fenceGates = tag(tags, "fence_gates");
        trapdoors = tag(tags, "trapdoors");
        suppressesBounce = tag(tags, "suppresses_bounce");
        blocksFluidFlow = tag(tags, "blocks_fluid_flow");
    }

    private boolean[] tag(Map<String, int[]> tags, String name) {
        boolean[] members = new boolean[blocks.count()];
        for (int id : tags.getOrDefault(name, new int[0])) {
            if (id >= 0 && id < members.length) {
                members[id] = true;
            }
        }
        return members;
    }

    private static boolean has(boolean[] tag, int block) {
        return tag != null && block >= 0 && block < tag.length && tag[block];
    }
}
