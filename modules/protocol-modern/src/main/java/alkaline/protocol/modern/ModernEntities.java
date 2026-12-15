package alkaline.protocol.modern;

import alkaline.game.data.nbt.Nbt;
import alkaline.game.net.PacketBuffer;
import alkaline.version.EntityTable;

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

/**
 * The other entities a 26.3 client knows, with the positions its crosshair and attacks see. Ported from 26.3
 * {@code ClientPacketListener}'s entity handlers, {@code VecDeltaCodec}, {@code AbstractInterpolationHandler},
 * {@code LinearInterpolationHandler} and {@code SteppedInterpolationHandler}: a remote entity does not simulate on
 * the client, it only follows the server's updates, snapping or interpolating as its type says.
 *
 * <p>The {@code read*} methods decode a packet on the reader thread into an {@link Update}; {@link ModernSession}
 * applies the updates on the game thread as its events drain, in order with pings, and the game calls
 * {@link #tick} once per client tick. Everything but the readers is game thread only.
 */
public final class ModernEntities {
    /** Entity data pose ids that change a player's box. */
    static final int POSE_STANDING = 0;
    static final int POSE_FALL_FLYING = 1;
    static final int POSE_SLEEPING = 2;
    static final int POSE_SWIMMING = 3;
    static final int POSE_SPIN_ATTACK = 4;
    static final int POSE_CROUCHING = 5;
    static final int POSE_DYING = 7;

    /** One tracked entity. Positions are the feet; rotations in degrees. */
    public static final class Entity {
        private final int id;
        private final UUID uuid;
        private final int type;
        private final EntityTable.Facts facts;
        private final boolean player;
        private double x;
        private double y;
        private double z;
        private float yaw;
        private float pitch;
        private float headYaw;
        private double prevX;
        private double prevY;
        private double prevZ;
        private float prevYaw;
        private float prevPitch;
        private float prevHeadYaw;
        private boolean onGround;
        private int flags;
        private int pose;
        private int ticksFrozen;
        private Nbt customName;
        private boolean customNameVisible;
        private int livingFlags;
        private float health = Float.NaN;
        private float maxHealth = 20.0F;
        private float absorption;
        private ModernItemStack itemStack;
        private int mainHand = 1; // HumanoidArm.RIGHT
        private int skinLayers = 0x7F;
        private final ModernItemStack[] equipment = new ModernItemStack[6];
        private int hurtTicks;
        private int swingTicks;
        private int swingDuration = 6;
        private float prevSwingProgress;
        private float swingProgress;
        private double scale = 1.0;
        private int vehicle = -1;
        private int[] passengers = new int[0];
        private int attachedEntityId = -1;
        // LivingEntity.lerpHeadTo: the head turns toward the server's yaw over a few ticks
        private float headTarget;
        private int headSteps;
        // VecDeltaCodec's base: where the server's last full position put the entity
        private double baseX;
        private double baseY;
        private double baseZ;
        private final Interpolator interpolator;

        Entity(int id, UUID uuid, int type, EntityTable.Facts facts, boolean player) {
            this.id = id;
            this.uuid = uuid;
            this.type = type;
            this.facts = facts;
            this.player = player;
            EntityTable.Interpolation kind = facts == null ? EntityTable.Interpolation.NONE : facts.interpolation();
            this.interpolator = switch (kind) {
                case NONE -> null;
                case LINEAR -> new Linear(3);
                case STEPPED -> new Stepped(facts.updateInterval());
            };
        }

        public int id() {
            return id;
        }

        public UUID uuid() {
            return uuid;
        }

        /** {@code entity_type} network id. */
        public int type() {
            return type;
        }

        /** The type's facts, or null when this release's data lacks the type. */
        public EntityTable.Facts facts() {
            return facts;
        }

        public boolean isPlayer() {
            return player;
        }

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

        public float headYaw() {
            return headYaw;
        }

        public double prevX() {
            return prevX;
        }

        public double prevY() {
            return prevY;
        }

        public double prevZ() {
            return prevZ;
        }

        public float prevYaw() {
            return prevYaw;
        }

        public float prevPitch() {
            return prevPitch;
        }

        public float prevHeadYaw() {
            return prevHeadYaw;
        }

        public boolean onGround() {
            return onGround;
        }

        /** Entity data index 0 (on fire 0x01, crouching 0x02, sprinting 0x08, swimming 0x10, invisible 0x20, glowing 0x40, gliding 0x80). */
        public int sharedFlags() {
            return flags;
        }

        /** Entity data index 6 pose id. */
        public int pose() {
            return pose;
        }

        /** Entity data index 7 frozen ticks. */
        public int ticksFrozen() {
            return ticksFrozen;
        }

        /** Entity data index 2 custom name component, or null. */
        public Nbt customName() {
            return customName;
        }

        /** Entity data index 3 custom name always visible. */
        public boolean customNameVisible() {
            return customNameVisible;
        }

        /** LivingEntity data index 8 flags (bit 0 using item, bit 1 offhand, bit 2 riptide). */
        public int livingFlags() {
            return livingFlags;
        }

        /** LivingEntity data index 9 health, or {@link Float#NaN} when not yet synced. */
        public float health() {
            return health;
        }

        /** Remote entity {@code max_health} attribute (default 20). */
        public float maxHealth() {
            return maxHealth;
        }

        /** Player data index 17 absorption hearts. */
        public float absorption() {
            return absorption;
        }

        /** ItemEntity data index 8 item stack, or null. */
        public ModernItemStack itemStack() {
            return itemStack;
        }

        /** Avatar data index 15 main hand (0 left, 1 right). */
        public int mainHand() {
            return mainHand;
        }

        /** Avatar data index 16 skin layer bitmask. */
        public int skinLayers() {
            return skinLayers;
        }

        /** Equipment slot (0 mainhand, 1 offhand, 2 feet, 3 legs, 4 chest, 5 head), or null. */
        public ModernItemStack equipment(int slot) {
            return slot >= 0 && slot < equipment.length ? equipment[slot] : null;
        }

        /** Remaining hurt flash ticks (10 down to 0). */
        public int hurtTicks() {
            return hurtTicks;
        }

        /** Interpolated arm swing progress 0..1. */
        public float swingProgress(float partialTick) {
            float delta = swingProgress - prevSwingProgress;
            if (delta < 0.0F) {
                delta += 1.0F;
            }
            return prevSwingProgress + delta * partialTick;
        }

        /** The {@code scale} attribute (players and other living entities). */
        public double scale() {
            return scale;
        }

        /** The vehicle entity id this entity rides, or -1 when not riding. */
        public int vehicle() {
            return vehicle;
        }

        /** Passenger entity ids currently riding this entity. */
        public int[] passengers() {
            return passengers.clone();
        }

        /** FireworkRocketEntity data index 9 attached target entity id, or -1 when unattached. */
        public int attachedEntityId() {
            return attachedEntityId;
        }

        /**
         * Box width: the type's, or for a player the pose's ({@code Avatar.POSES}); sleeping living entities and
         * dying players are 0.2. Scaled unless the type is fixed.
         */
        public double width() {
            if (facts == null) {
                return 0.0;
            }
            if (sleepingOrDying()) {
                return 0.2;
            }
            return facts.fixed() ? facts.width() : facts.width() * scale;
        }

        public double height() {
            if (facts == null) {
                return 0.0;
            }
            if (sleepingOrDying()) {
                return 0.2;
            }
            float height = facts.height();
            if (player) {
                height = switch (pose) {
                    case POSE_CROUCHING -> 1.5F;
                    case POSE_SWIMMING, POSE_FALL_FLYING, POSE_SPIN_ATTACK -> 0.6F;
                    default -> height;
                };
            }
            return facts.fixed() ? height : height * scale;
        }

        private boolean sleepingOrDying() {
            return facts.living() && pose == POSE_SLEEPING || player && pose == POSE_DYING;
        }

        /** The bounding box {minX, minY, minZ, maxX, maxY, maxZ}. */
        public double[] box() {
            double half = width() / 2.0;
            return new double[] {x - half, y, z - half, x + half, y + height(), z + half};
        }

        /** Whether the client's crosshair can land on it: the type's {@code isPickable}, false for spectators. */
        public boolean pickable() {
            return facts != null && facts.crosshairPickable();
        }

        void setPosition(double x, double y, double z) {
            this.x = x;
            this.y = y;
            this.z = z;
        }

        /** Entity.moveOrInterpolateTo: follow a path (or keep the position when {@code path} is null). */
        void moveOrInterpolateTo(Path path, float yaw, float pitch, boolean hasRotation) {
            if (interpolator == null || !interpolator.interpolateTo(this, path, yaw, pitch, hasRotation)) {
                if (path != null) {
                    setPosition(path.endX(), path.endY(), path.endZ());
                }
                if (hasRotation) {
                    this.yaw = yaw % 360.0F;
                    this.pitch = Math.clamp(pitch, -90.0F, 90.0F) % 360.0F;
                }
            }
        }

        void snapTo(double x, double y, double z, float yaw, float pitch) {
            setPosition(x, y, z);
            this.yaw = yaw;
            this.pitch = pitch;
            this.prevX = x;
            this.prevY = y;
            this.prevZ = z;
            this.prevYaw = yaw;
            this.prevPitch = pitch;
            if (interpolator != null) {
                interpolator.cancel();
            }
        }
    }

    /** A server position path: an end position, and for a stepped path the steps with their tick offsets. */
    record Path(double endX, double endY, double endZ, double[] steps, int[] offsets) {
        static Path linear(double x, double y, double z) {
            return new Path(x, y, z, null, null);
        }

        boolean stepped() {
            return steps != null;
        }
    }

    private final EntityTable types;
    private final Map<Integer, Entity> byId = new HashMap<>();
    private final int playerType;

    ModernEntities(EntityTable types, int playerType) {
        this.types = types;
        this.playerType = playerType;
    }

    public Entity get(int id) {
        return byId.get(id);
    }

    public Collection<Entity> all() {
        return Collections.unmodifiableCollection(byId.values());
    }

    /** ClientLevel.tickEntities for remote entities: each snapshots previous state then steps interpolation. */
    public void tick() {
        for (Entity entity : byId.values()) {
            entity.prevX = entity.x;
            entity.prevY = entity.y;
            entity.prevZ = entity.z;
            entity.prevYaw = entity.yaw;
            entity.prevPitch = entity.pitch;
            entity.prevHeadYaw = entity.headYaw;
            if (entity.interpolator != null) {
                entity.interpolator.interpolate(entity);
            }
            if (entity.headSteps > 0) {  // LivingEntity.aiStep after the interpolation
                entity.headYaw = (float) rotLerp(1.0 / entity.headSteps, entity.headYaw, entity.headTarget);
                entity.headSteps--;
            }
            if (entity.hurtTicks > 0) {
                entity.hurtTicks--;
            }
            entity.prevSwingProgress = entity.swingProgress;
            if (entity.swingTicks > 0) {
                entity.swingTicks++;
                if (entity.swingTicks >= entity.swingDuration) {
                    entity.swingTicks = 0;
                    entity.swingProgress = 0.0F;
                } else {
                    entity.swingProgress = (float) entity.swingTicks / entity.swingDuration;
                }
            } else {
                entity.swingProgress = 0.0F;
            }
        }
    }

    void clear() {
        byId.clear();
    }

    /** Add Entity: Entity.recreateFromPacket (position, codec base, rotations). */
    void add(int id, UUID uuid, int type, double x, double y, double z, float pitch, float yaw, float headYaw) {
        Entity entity = new Entity(id, uuid, type, types.facts(type), type == playerType);
        entity.setPosition(x, y, z);
        entity.baseX = x;
        entity.baseY = y;
        entity.baseZ = z;
        entity.yaw = yaw;
        entity.pitch = pitch;
        entity.headYaw = headYaw;
        entity.prevX = x;
        entity.prevY = y;
        entity.prevZ = z;
        entity.prevYaw = yaw;
        entity.prevPitch = pitch;
        entity.prevHeadYaw = headYaw;
        byId.put(id, entity);
    }

    void remove(int id) {
        byId.remove(id);
    }

    /**
     * Move Entity (Pos, PosRot, Rot): the delta decodes against the codec base, which then becomes the path's end.
     * {@code deltas} holds one {x, y, z} triple per step (one for a linear delta); {@code offsets} is null for linear.
     */
    void move(int id, long[] deltas, int[] offsets, boolean hasRotation, float yaw, float pitch, boolean onGround) {
        Entity entity = byId.get(id);
        if (entity == null) {
            return;
        }
        Path path = null;
        if (deltas != null) {
            path = decode(entity, deltas, offsets);
            entity.baseX = path.endX();
            entity.baseY = path.endY();
            entity.baseZ = path.endZ();
        }
        if (path != null || hasRotation) {
            entity.moveOrInterpolateTo(path, yaw, pitch, hasRotation);
        }
        entity.onGround = onGround;
    }

    /** Entity Position Sync: a full position; interpolated when close, otherwise snapped. */
    void sync(int id, Path path, float yaw, float pitch, boolean hasHeadYaw, float headYaw, boolean onGround) {
        Entity entity = byId.get(id);
        if (entity == null) {
            return;
        }
        entity.baseX = path.endX();
        entity.baseY = path.endY();
        entity.baseZ = path.endZ();
        double dx = entity.x - path.endX();
        double dy = entity.y - path.endY();
        double dz = entity.z - path.endZ();
        if (dx * dx + dy * dy + dz * dz > 4096.0) {
            entity.snapTo(path.endX(), path.endY(), path.endZ(), yaw, pitch);
            if (hasHeadYaw && entity.facts != null && entity.facts.living()) {
                entity.headYaw = headYaw;
                entity.prevHeadYaw = headYaw;
                entity.headSteps = 0;
            }
        } else {
            entity.moveOrInterpolateTo(path, yaw, pitch, true);
            if (hasHeadYaw) {
                headYaw(id, headYaw);
            }
        }
        entity.onGround = onGround;
    }

    void sync(int id, Path path, float yaw, float pitch, boolean onGround) {
        sync(id, path, yaw, pitch, false, 0.0F, onGround);
    }

    /** Teleport Entity: PositionMoveRotation.calculateAbsolute with the relative flags, interpolated. */
    void teleport(int id, double x, double y, double z, float yaw, float pitch, int relative, boolean onGround) {
        Entity entity = byId.get(id);
        if (entity == null) {
            return;
        }
        double newX = ((relative & 1) != 0 ? entity.x : 0.0) + x;
        double newY = ((relative & 2) != 0 ? entity.y : 0.0) + y;
        double newZ = ((relative & 4) != 0 ? entity.z : 0.0) + z;
        float newYaw = ((relative & 8) != 0 ? entity.yaw : 0.0F) + yaw;
        float newPitch = Math.clamp(((relative & 16) != 0 ? entity.pitch : 0.0F) + pitch, -90.0F, 90.0F);
        double dx = entity.x - newX;
        double dy = entity.y - newY;
        double dz = entity.z - newZ;
        if (dx * dx + dy * dy + dz * dz > 4096.0) {
            entity.snapTo(newX, newY, newZ, newYaw, newPitch);
        } else {
            entity.moveOrInterpolateTo(Path.linear(newX, newY, newZ), newYaw, newPitch, true);
        }
        entity.onGround = onGround;
    }

    /** Rotate Head: LivingEntity.lerpHeadTo(yaw, 3); other entities never step their head. */
    void headYaw(int id, float yaw) {
        Entity entity = byId.get(id);
        if (entity != null && entity.facts != null && entity.facts.living()) {
            entity.headTarget = yaw;
            entity.headSteps = 3;
        }
    }

    /** Set Entity Data indexes 0, 6 and 7; -1 where the packet did not carry the index. */
    void data(int id, int flags, int pose, int ticksFrozen) {
        Entity entity = byId.get(id);
        if (entity == null) {
            return;
        }
        if (flags >= 0) {
            entity.flags = flags;
        }
        if (pose >= 0) {
            entity.pose = pose;
        }
        if (ticksFrozen >= 0) {
            entity.ticksFrozen = ticksFrozen;
        }
    }

    void scale(int id, double scale) {
        Entity entity = byId.get(id);
        if (entity != null) {
            entity.scale = scale;
        }
    }

    void maxHealth(int id, float maxHealth) {
        Entity entity = byId.get(id);
        if (entity != null && maxHealth > 0.0F) {
            entity.maxHealth = maxHealth;
        }
    }

    void equipment(int id, int[] slots, ModernItemStack[] stacks) {
        Entity entity = byId.get(id);
        if (entity == null) {
            return;
        }
        for (int i = 0; i < slots.length; i++) {
            int slot = slots[i];
            if (slot >= 0 && slot < entity.equipment.length) {
                entity.equipment[slot] = stacks[i];
            }
        }
    }

    void hurt(int id) {
        Entity entity = byId.get(id);
        if (entity != null) {
            entity.hurtTicks = 10;
        }
    }

    void swing(int id, int duration) {
        Entity entity = byId.get(id);
        if (entity != null) {
            entity.swingDuration = Math.max(1, duration);
            entity.swingTicks = 1;
            entity.swingProgress = 1.0F / entity.swingDuration;
        }
    }

    void applyFullData(Data data) {
        Entity entity = byId.get(data.id);
        if (entity == null) {
            return;
        }
        if (data.flags >= 0) {
            entity.flags = data.flags;
        }
        if (data.pose >= 0) {
            entity.pose = data.pose;
        }
        if (data.ticksFrozen >= 0) {
            entity.ticksFrozen = data.ticksFrozen;
        }
        if (data.hasCustomName) {
            entity.customName = data.customName;
        }
        if (data.customNameVisible >= 0) {
            entity.customNameVisible = data.customNameVisible != 0;
        }
        if (data.livingFlags >= 0) {
            entity.livingFlags = data.livingFlags;
        }
        if (!Float.isNaN(data.health)) {
            entity.health = data.health;
        }
        if (data.hasItemStack) {
            entity.itemStack = data.itemStack;
        }
        if (data.mainHand >= 0) {
            entity.mainHand = data.mainHand;
        }
        if (data.skinLayers >= 0) {
            entity.skinLayers = data.skinLayers;
        }
        if (!Float.isNaN(data.absorption)) {
            entity.absorption = data.absorption;
        }
        if (data.attachedTarget != -2) {
            entity.attachedEntityId = data.attachedTarget;
        }
    }

    /** Set Passengers: replaces the vehicle's passenger list and updates each passenger's vehicle pointer. */
    void passengers(int vehicleId, int[] passengerIds) {
        Entity vehicle = byId.get(vehicleId);
        if (vehicle != null) {
            for (int old : vehicle.passengers) {
                Entity passenger = byId.get(old);
                if (passenger != null && passenger.vehicle == vehicleId) {
                    passenger.vehicle = -1;
                }
            }
            vehicle.passengers = passengerIds.clone();
        }
        for (int pid : passengerIds) {
            Entity passenger = byId.get(pid);
            if (passenger != null) {
                passenger.vehicle = vehicleId;
            }
        }
    }

    // ---- packets (reader thread) --------------------------------------------------------------------------

    /** A decoded entity packet, applied to the tracked entities on the game thread. */
    interface Update {
        void applyTo(ModernEntities entities);
    }

    /** Add Entity (26.3 {@code ClientboundAddEntityPacket}); the velocity and data int are read and dropped. */
    record Added(int id, UUID uuid, int type, double x, double y, double z, float pitch, float yaw, float headYaw)
            implements Update {
        @Override
        public void applyTo(ModernEntities entities) {
            entities.add(id, uuid, type, x, y, z, pitch, yaw, headYaw);
        }
    }

    /** Remove Entities. */
    record Removed(int[] ids) implements Update {
        @Override
        public void applyTo(ModernEntities entities) {
            for (int id : ids) {
                entities.remove(id);
            }
        }
    }

    /**
     * Set Entity Data: shared Entity fields (0..7) plus LivingEntity (8, 9), ItemEntity (8 item), FireworkRocketEntity
     * (9 attached target), Avatar (15, 16), and Player absorption (17). Absent integer fields are -1 (or -2 for
     * {@code attachedTarget}, where -1 represents an empty {@code OptionalInt}); absent float fields are NaN.
     */
    record Data(int id, int flags, int pose, int ticksFrozen, int airSupply,
                boolean hasCustomName, Nbt customName, int customNameVisible,
                int livingFlags, float health, boolean hasItemStack, ModernItemStack itemStack,
                int mainHand, int skinLayers, float absorption, int attachedTarget) implements Update {
        Data(int id, int flags, int pose) {
            this(id, flags, pose, -1, -1, false, null, -1, -1, Float.NaN, false, null, -1, -1, Float.NaN, -2);
        }

        Data(int id, int flags, int pose, int ticksFrozen) {
            this(id, flags, pose, ticksFrozen, -1, false, null, -1, -1, Float.NaN, false, null, -1, -1, Float.NaN, -2);
        }

        Data(int id, int flags, int pose, int ticksFrozen, int airSupply) {
            this(id, flags, pose, ticksFrozen, airSupply, false, null, -1, -1, Float.NaN, false, null, -1, -1,
                    Float.NaN, -2);
        }

        boolean hasRemoteFields() {
            return flags >= 0 || pose >= 0 || ticksFrozen >= 0 || hasCustomName || customNameVisible >= 0
                    || livingFlags >= 0 || !Float.isNaN(health) || hasItemStack || mainHand >= 0
                    || skinLayers >= 0 || !Float.isNaN(absorption) || attachedTarget != -2;
        }

        @Override
        public void applyTo(ModernEntities entities) {
            entities.applyFullData(this);
        }
    }

    static Added readAdd(PacketBuffer packet) throws IOException {
        int id = packet.readVarInt();
        UUID uuid = packet.readUuid();
        int type = packet.readVarInt();
        double x = packet.readDouble();
        double y = packet.readDouble();
        double z = packet.readDouble();
        ModernSession.readLpVec3(packet);  // velocity: remote entities follow the server's positions
        float pitch = unpackDegrees(packet.readByte());
        float yaw = unpackDegrees(packet.readByte());
        float headYaw = unpackDegrees(packet.readByte());
        packet.readVarInt();  // type-specific data
        return new Added(id, uuid, type, x, y, z, pitch, yaw, headYaw);
    }

    static Removed readRemove(PacketBuffer packet) throws IOException {
        int count = ConfigurationPhase.count(packet);
        int[] ids = new int[count];
        for (int index = 0; index < count; index++) {
            ids[index] = packet.readVarInt();
        }
        return new Removed(ids);
    }

    /**
     * Move Entity Pos, PosRot or Rot (26.3 {@code ClientboundMoveEntityPacket}): position packets carry a
     * properties var int (on ground bit 0, step count above it) and a {@code VecDelta}: three shorts when linear,
     * otherwise per step a tick offset and three shorts.
     */
    static Update readMove(PacketBuffer packet, boolean hasPosition, boolean hasRotation) throws IOException {
        return readMove(packet, hasPosition, hasRotation, false);
    }

    static Update readMove(PacketBuffer packet, boolean hasPosition, boolean hasRotation, boolean v778)
            throws IOException {
        int id = packet.readVarInt();
        long[] deltas = null;
        int[] offsets = null;
        boolean onGround;
        if (hasPosition) {
            int properties = packet.readVarInt();
            onGround = (properties & 1) != 0;
            int steps = properties >>> 1;
            if (steps <= 0) {
                deltas = new long[] {packet.readShort(), packet.readShort(), packet.readShort()};
            } else {
                if (v778) {
                    packet.readBoolean();  // VecDelta$Stepped.startImmediately
                }
                if (steps > packet.remaining() / 7) {
                    throw new IOException("VecDelta with " + steps + " steps in " + packet.remaining() + " bytes.");
                }
                deltas = new long[steps * 3];
                offsets = new int[steps];
                for (int step = 0; step < steps; step++) {
                    offsets[step] = packet.readVarInt();
                    deltas[step * 3] = packet.readShort();
                    deltas[step * 3 + 1] = packet.readShort();
                    deltas[step * 3 + 2] = packet.readShort();
                }
            }
        } else {
            onGround = packet.readBoolean();
        }
        float yaw = hasRotation ? unpackDegrees(packet.readByte()) : 0.0F;
        float pitch = hasRotation ? unpackDegrees(packet.readByte()) : 0.0F;
        long[] path = deltas;
        int[] ticks = offsets;
        return entities -> entities.move(id, path, ticks, hasRotation, yaw, pitch, onGround);
    }

    /** Entity Position Sync: id, a {@code PositionPath}, yaw, pitch, optional 778 headYaw, ground. */
    static Update readPositionSync(PacketBuffer packet) throws IOException {
        return readPositionSync(packet, false);
    }

    static Update readPositionSync(PacketBuffer packet, boolean v778) throws IOException {
        int id = packet.readVarInt();
        Path path;
        int kind = packet.readVarInt();
        if (kind == 1) {
            int count = ConfigurationPhase.count(packet);
            if (count == 0) {
                throw new IOException("Stepped position path without steps.");
            }
            double[] steps = new double[count * 3];
            int[] offsets = new int[count];
            for (int step = 0; step < count; step++) {
                steps[step * 3] = packet.readDouble();
                steps[step * 3 + 1] = packet.readDouble();
                steps[step * 3 + 2] = packet.readDouble();
                offsets[step] = packet.readVarInt();
            }
            if (v778) {
                packet.readBoolean();  // PositionPath$Stepped.startImmediately
            }
            path = new Path(steps[count * 3 - 3], steps[count * 3 - 2], steps[count * 3 - 1], steps, offsets);
        } else {  // ByIdMap.OutOfBoundsStrategy.ZERO: unknown types read as linear
            path = Path.linear(packet.readDouble(), packet.readDouble(), packet.readDouble());
        }
        float yaw = packet.readFloat();
        float pitch = packet.readFloat();
        float headYaw = v778 ? packet.readFloat() : 0.0F;
        boolean onGround = packet.readBoolean();
        return entities -> entities.sync(id, path, yaw, pitch, v778, headYaw, onGround);
    }

    /** Teleport Entity: id, {@code PositionMoveRotation} (position, velocity, yaw, pitch), relative flags, ground. */
    static Update readTeleport(PacketBuffer packet) throws IOException {
        int id = packet.readVarInt();
        double x = packet.readDouble();
        double y = packet.readDouble();
        double z = packet.readDouble();
        packet.readDouble();  // velocity: not simulated for remote entities
        packet.readDouble();
        packet.readDouble();
        float yaw = packet.readFloat();
        float pitch = packet.readFloat();
        int relative = packet.readInt();
        boolean onGround = packet.readBoolean();
        return entities -> entities.teleport(id, x, y, z, yaw, pitch, relative, onGround);
    }

    static Update readHeadRotation(PacketBuffer packet) throws IOException {
        int id = packet.readVarInt();
        float yaw = unpackDegrees(packet.readByte());
        return entities -> entities.headYaw(id, yaw);
    }

    // 26.3 / 26.4 EntityDataSerializers registration ids (identical 0..43 across both releases)
    private static final int DATA_BYTE = 0;
    private static final int DATA_INT = 1;
    private static final int DATA_LONG = 2;
    private static final int DATA_FLOAT = 3;
    private static final int DATA_STRING = 4;
    private static final int DATA_COMPONENT = 5;
    private static final int DATA_OPTIONAL_COMPONENT = 6;
    private static final int DATA_ITEM_STACK = 7;
    private static final int DATA_BOOLEAN = 8;
    private static final int DATA_ROTATIONS = 9;
    private static final int DATA_BLOCK_POS = 10;
    private static final int DATA_OPTIONAL_BLOCK_POS = 11;
    private static final int DATA_DIRECTION = 12;
    private static final int DATA_OPTIONAL_LIVING_ENTITY_REFERENCE = 13;
    private static final int DATA_BLOCK_STATE = 14;
    private static final int DATA_OPTIONAL_BLOCK_STATE = 15;
    private static final int DATA_PARTICLE = 16;
    private static final int DATA_PARTICLES = 17;
    private static final int DATA_VILLAGER_DATA = 18;
    private static final int DATA_OPTIONAL_UNSIGNED_INT = 19;
    private static final int DATA_POSE = 20;
    private static final int DATA_CAT_VARIANT = 21;
    private static final int DATA_ZOMBIE_NAUTILUS_VARIANT = 32;
    private static final int DATA_OPTIONAL_GLOBAL_POS = 33;
    private static final int DATA_PAINTING_VARIANT = 34;
    private static final int DATA_SNIFFER_STATE = 35;
    private static final int DATA_WEATHERING_COPPER_STATE = 38;
    private static final int DATA_VECTOR3 = 39;
    private static final int DATA_QUATERNION = 40;
    private static final int DATA_RESOLVABLE_PROFILE = 41;
    private static final int DATA_HUMANOID_ARM = 42;
    private static final int DATA_DYE_COLOR = 43;
    private static final int DATA_END = 0xFF;

    /** Convenience overload without item/particle codecs (reads indices 0..7 only, used by unit tests). */
    static Data readData(PacketBuffer packet) throws IOException {
        return readData(packet, null, null);
    }

    /**
     * Set Entity Data (26.3+ {@code SynchedEntityData.pack}): entries of index byte, serializer id and value,
     * ended by 0xFF. Reads all standard Entity/LivingEntity/ItemEntity/Avatar/Player indices and skips every
     * registered serializer (0..43) so trailing indices such as health (9) and absorption (17) are never lost.
     */
    static Data readData(PacketBuffer packet, ItemCodec items, ModernEffects effects) throws IOException {
        int id = packet.readVarInt();
        int flags = -1;
        int pose = -1;
        int ticksFrozen = -1;
        int airSupply = -1;
        boolean hasCustomName = false;
        Nbt customName = null;
        int customNameVisible = -1;
        int livingFlags = -1;
        float health = Float.NaN;
        boolean hasItemStack = false;
        ModernItemStack itemStack = null;
        int mainHand = -1;
        int skinLayers = -1;
        float absorption = Float.NaN;
        int attachedTarget = -2;
        while (packet.remaining() > 0) {
            int index = packet.readUnsignedByte();
            if (index == DATA_END) {
                break;
            }
            if (items == null && index > 7) {
                break;
            }
            int serializer = packet.readVarInt();
            switch (serializer) {
                case DATA_BYTE -> {
                    int value = packet.readUnsignedByte();
                    if (index == 0) {
                        flags = value;
                    } else if (index == 8) {
                        livingFlags = value;
                    } else if (index == 16) {
                        skinLayers = value;
                    }
                }
                case DATA_INT -> {
                    int value = packet.readVarInt();
                    if (index == 1) {
                        airSupply = value;
                    } else if (index == 7) {
                        ticksFrozen = value;
                    }
                }
                case DATA_LONG -> packet.readVarLong();
                case DATA_FLOAT -> {
                    float value = packet.readFloat();
                    if (index == 9) {
                        health = value;
                    } else if (index == 17) {
                        absorption = value;
                    }
                }
                case DATA_STRING -> packet.readString();
                case DATA_COMPONENT -> packet.readUnnamedNbt();
                case DATA_OPTIONAL_COMPONENT -> {
                    Nbt value = packet.readBoolean() ? packet.readUnnamedNbt() : null;
                    if (index == 2) {
                        hasCustomName = true;
                        customName = value;
                    }
                }
                case DATA_ITEM_STACK -> {
                    if (items == null) {
                        return new Data(id, flags, pose, ticksFrozen, airSupply, hasCustomName, customName,
                                customNameVisible, livingFlags, health, hasItemStack, itemStack, mainHand,
                                skinLayers, absorption, attachedTarget);
                    }
                    ModernItemStack stack = items.readStack(packet);
                    if (index == 8) {
                        hasItemStack = true;
                        itemStack = stack;
                    }
                }
                case DATA_BOOLEAN -> {
                    boolean value = packet.readBoolean();
                    if (index == 3) {
                        customNameVisible = value ? 1 : 0;
                    }
                }
                case DATA_ROTATIONS -> {
                    packet.readFloat();
                    packet.readFloat();
                    packet.readFloat();
                }
                case DATA_BLOCK_POS -> packet.readLong();
                case DATA_OPTIONAL_BLOCK_POS -> {
                    if (packet.readBoolean()) {
                        packet.readLong();
                    }
                }
                case DATA_DIRECTION, DATA_BLOCK_STATE, DATA_OPTIONAL_BLOCK_STATE,
                        DATA_DYE_COLOR -> packet.readVarInt();
                case DATA_OPTIONAL_UNSIGNED_INT -> {
                    int raw = packet.readVarInt();
                    if (index == 9) {
                        attachedTarget = raw > 0 ? raw - 1 : -1;
                    }
                }
                case DATA_OPTIONAL_LIVING_ENTITY_REFERENCE -> {
                    if (packet.readBoolean()) {
                        packet.readUuid();
                    }
                }
                case DATA_PARTICLE -> {
                    if (effects == null) {
                        return new Data(id, flags, pose, ticksFrozen, airSupply, hasCustomName, customName,
                                customNameVisible, livingFlags, health, hasItemStack, itemStack, mainHand,
                                skinLayers, absorption, attachedTarget);
                    }
                    effects.readTypedParticle(packet);
                }
                case DATA_PARTICLES -> {
                    if (effects == null) {
                        return new Data(id, flags, pose, ticksFrozen, airSupply, hasCustomName, customName,
                                customNameVisible, livingFlags, health, hasItemStack, itemStack, mainHand,
                                skinLayers, absorption, attachedTarget);
                    }
                    int count = ConfigurationPhase.count(packet);
                    for (int i = 0; i < count; i++) {
                        effects.readTypedParticle(packet);
                    }
                }
                case DATA_VILLAGER_DATA -> {
                    packet.readVarInt(); // type
                    packet.readVarInt(); // profession
                    packet.readVarInt(); // level
                }
                case DATA_POSE -> {
                    int value = packet.readVarInt();
                    if (index == 6) {
                        pose = value;
                    }
                }
                case DATA_OPTIONAL_GLOBAL_POS -> {
                    if (packet.readBoolean()) {
                        packet.readString();
                        packet.readLong();
                    }
                }
                case DATA_PAINTING_VARIANT -> {
                    if (items == null) {
                        return new Data(id, flags, pose, ticksFrozen, airSupply, hasCustomName, customName,
                                customNameVisible, livingFlags, health, hasItemStack, itemStack, mainHand,
                                skinLayers, absorption, attachedTarget);
                    }
                    items.skipPaintingVariant(packet);
                }
                case DATA_VECTOR3 -> {
                    packet.readFloat();
                    packet.readFloat();
                    packet.readFloat();
                }
                case DATA_QUATERNION -> {
                    packet.readFloat();
                    packet.readFloat();
                    packet.readFloat();
                    packet.readFloat();
                }
                case DATA_RESOLVABLE_PROFILE -> {
                    if (items == null) {
                        return new Data(id, flags, pose, ticksFrozen, airSupply, hasCustomName, customName,
                                customNameVisible, livingFlags, health, hasItemStack, itemStack, mainHand,
                                skinLayers, absorption, attachedTarget);
                    }
                    items.skipResolvableProfile(packet);
                }
                case DATA_HUMANOID_ARM -> {
                    int value = packet.readVarInt();
                    if (index == 15) {
                        mainHand = value;
                    }
                }
                default -> {
                    // Animal/variant holders (21..32) and enum states (35..38) are single VarInts.
                    if ((serializer >= DATA_CAT_VARIANT && serializer <= DATA_ZOMBIE_NAUTILUS_VARIANT)
                            || (serializer >= DATA_SNIFFER_STATE && serializer <= DATA_WEATHERING_COPPER_STATE)) {
                        packet.readVarInt();
                    } else {
                        return new Data(id, flags, pose, ticksFrozen, airSupply, hasCustomName, customName,
                                customNameVisible, livingFlags, health, hasItemStack, itemStack, mainHand,
                                skinLayers, absorption, attachedTarget);
                    }
                }
            }
        }
        return new Data(id, flags, pose, ticksFrozen, airSupply, hasCustomName, customName, customNameVisible,
                livingFlags, health, hasItemStack, itemStack, mainHand, skinLayers, absorption, attachedTarget);
    }

    /** Mth.unpackDegrees. */
    static float unpackDegrees(byte packed) {
        return packed * 360 / 256.0F;
    }

    /** VecDeltaCodec.decode for each step, chaining the base through a stepped path as vanilla does. */
    private static Path decode(Entity entity, long[] deltas, int[] offsets) {
        double baseX = entity.baseX;
        double baseY = entity.baseY;
        double baseZ = entity.baseZ;
        int count = deltas.length / 3;
        double[] steps = offsets == null ? null : new double[count * 3];
        double x = baseX;
        double y = baseY;
        double z = baseZ;
        for (int step = 0; step < count; step++) {
            x = decode(baseX, deltas[step * 3]);
            y = decode(baseY, deltas[step * 3 + 1]);
            z = decode(baseZ, deltas[step * 3 + 2]);
            if (steps != null) {
                steps[step * 3] = x;
                steps[step * 3 + 1] = y;
                steps[step * 3 + 2] = z;
                baseX = x;
                baseY = y;
                baseZ = z;
            }
        }
        if (count == 0) {  // a stepped path without steps stays at the base
            return new Path(baseX, baseY, baseZ, steps, offsets);
        }
        return new Path(x, y, z, steps, offsets);
    }

    /** One coordinate of VecDeltaCodec.decode: zero keeps the base exactly. */
    private static double decode(double base, long delta) {
        return delta == 0 ? base : (Math.round(base * 4096.0) + delta) / 4096.0;
    }

    /** Mth.rotLerp in double precision (LivingEntity.lerpHeadRotationStep). */
    private static double rotLerp(double alpha, double from, double to) {
        return from + alpha * wrapDegrees(to - from);
    }

    private static double wrapDegrees(double degrees) {
        double wrapped = degrees % 360.0;
        if (wrapped >= 180.0) {
            wrapped -= 360.0;
        }
        if (wrapped < -180.0) {
            wrapped += 360.0;
        }
        return wrapped;
    }

    /** Mth.rotLerp. */
    private static float rotLerp(float alpha, float from, float to) {
        return from + alpha * wrapDegrees(to - from);
    }

    private static float wrapDegrees(float degrees) {
        float wrapped = degrees % 360.0F;
        if (wrapped >= 180.0F) {
            wrapped -= 360.0F;
        }
        if (wrapped < -180.0F) {
            wrapped += 360.0F;
        }
        return wrapped;
    }

    /** AbstractInterpolationHandler: the target and the shared start logic. */
    private abstract static class Interpolator {
        protected final int steps;
        protected double targetX;
        protected double targetY;
        protected double targetZ;
        protected float targetYaw;
        protected float targetPitch;

        Interpolator(int steps) {
            this.steps = steps;
        }

        abstract boolean active();

        abstract void start(Entity entity, Path path, float yaw, float pitch);

        abstract void step(Entity entity);

        abstract void cancel();

        final boolean interpolateTo(Entity entity, Path path, float yaw, float pitch, boolean hasRotation) {
            boolean active = active();
            double currentX = active ? targetX : entity.x;
            double currentY = active ? targetY : entity.y;
            double currentZ = active ? targetZ : entity.z;
            float currentYaw = active ? targetYaw : entity.yaw;
            float currentPitch = active ? targetPitch : entity.pitch;
            Path target = path != null ? path : Path.linear(currentX, currentY, currentZ);
            float newYaw = hasRotation ? yaw : currentYaw;
            float newPitch = hasRotation ? pitch : currentPitch;
            if (steps == 0) {
                entity.snapTo(target.endX(), target.endY(), target.endZ(), newYaw, newPitch);
            } else if (!active || targetX != target.endX() || targetY != target.endY() || targetZ != target.endZ()
                    || targetYaw != newYaw || targetPitch != newPitch) {
                start(entity, target, newYaw, newPitch);
            }
            return true;
        }

        final void interpolate(Entity entity) {
            if (active()) {
                step(entity);
            } else {
                cancel();
            }
        }

        final void setTarget(double x, double y, double z, float yaw, float pitch) {
            targetX = x;
            targetY = y;
            targetZ = z;
            targetYaw = yaw;
            targetPitch = pitch;
        }
    }

    /** LinearInterpolationHandler: a 1/remaining share of the way each tick. */
    private static final class Linear extends Interpolator {
        private int remaining;

        Linear(int steps) {
            super(steps);
        }

        @Override
        boolean active() {
            return remaining > 0;
        }

        @Override
        void start(Entity entity, Path path, float yaw, float pitch) {
            setTarget(path.endX(), path.endY(), path.endZ(), yaw, pitch);
            remaining = steps;
        }

        @Override
        void step(Entity entity) {
            double alpha = 1.0 / remaining;
            entity.setPosition(entity.x + (targetX - entity.x) * alpha, entity.y + (targetY - entity.y) * alpha,
                    entity.z + (targetZ - entity.z) * alpha);
            entity.yaw = rotLerp((float) alpha, entity.yaw, targetYaw);
            entity.pitch = (float) (entity.pitch + alpha * (targetPitch - entity.pitch));
            remaining--;
        }

        @Override
        void cancel() {
            remaining = 0;
        }
    }

    /** SteppedInterpolationHandler: walks the server's path, speeding up when it falls behind. */
    private static final class Stepped extends Interpolator {
        private record Step(double x, double y, double z, float yaw, float pitch, int offset) {
        }

        private final ArrayDeque<Step> remaining = new ArrayDeque<>();
        private double lastX;
        private double lastY;
        private double lastZ;
        private float lastYaw;
        private float lastPitch;
        private float currentStepTicks;
        private float remainingTicks;
        private float speed = 1.0F;

        Stepped(int steps) {
            super(steps);
        }

        @Override
        boolean active() {
            return !remaining.isEmpty();
        }

        @Override
        void start(Entity entity, Path path, float yaw, float pitch) {
            if (!active()) {
                lastX = entity.x;
                lastY = entity.y;
                lastZ = entity.z;
                lastYaw = entity.yaw;
                lastPitch = entity.pitch;
                currentStepTicks = 1.0F;
            }
            if (path.endX() == targetX && path.endY() == targetY && path.endZ() == targetZ) {
                add(path.endX(), path.endY(), path.endZ(), yaw, pitch, steps);
            } else if (!path.stepped()) {
                add(path.endX(), path.endY(), path.endZ(), yaw, pitch, steps);
            } else if (yaw == targetYaw && pitch == targetPitch) {
                for (int step = 0; step < path.offsets().length; step++) {
                    add(path.steps()[step * 3], path.steps()[step * 3 + 1], path.steps()[step * 3 + 2], yaw, pitch,
                            path.offsets()[step]);
                }
            } else {
                int total = 0;
                for (int offset : path.offsets()) {
                    total += offset;
                }
                int offset = 0;
                for (int step = 0; step < path.offsets().length; step++) {
                    offset += path.offsets()[step];
                    float a = (float) offset / total;
                    add(path.steps()[step * 3], path.steps()[step * 3 + 1], path.steps()[step * 3 + 2],
                            rotLerp(a, targetYaw, yaw), targetPitch + a * (pitch - targetPitch), path.offsets()[step]);
                }
            }
            setTarget(path.endX(), path.endY(), path.endZ(), yaw, pitch);
        }

        private void add(double x, double y, double z, float yaw, float pitch, int offset) {
            remaining.add(new Step(x, y, z, yaw, pitch, offset));
            remainingTicks += offset;
        }

        @Override
        void step(Entity entity) {
            boolean placed = false;
            while (!remaining.isEmpty()) {
                Step step = remaining.getFirst();
                if (currentStepTicks < step.offset) {
                    float a = currentStepTicks / step.offset;
                    entity.setPosition(lastX + (step.x - lastX) * a, lastY + (step.y - lastY) * a,
                            lastZ + (step.z - lastZ) * a);
                    entity.yaw = rotLerp(a, lastYaw, step.yaw);
                    entity.pitch = lastPitch + a * (step.pitch - lastPitch);
                    placed = true;
                    break;
                }
                currentStepTicks -= step.offset;
                lastX = step.x;
                lastY = step.y;
                lastZ = step.z;
                lastYaw = step.yaw;
                lastPitch = step.pitch;
                remaining.removeFirst();
            }
            if (!placed) {
                entity.setPosition(targetX, targetY, targetZ);
                entity.yaw = targetYaw;
                entity.pitch = targetPitch;
            }
            advance(1.0F);  // Level.getRelativeTickSpeed at the normal tick rate
        }

        private void advance(float ticks) {
            float targetSpeed = Math.max(remainingTicks / steps, 1.0F);
            speed = speed + (targetSpeed - speed) / steps;
            if (ticks * speed < remainingTicks) {
                ticks *= speed;
            } else {
                ticks = remainingTicks;
                speed = 1.0F;
            }
            currentStepTicks += ticks;
            remainingTicks -= ticks;
        }

        @Override
        void cancel() {
            remaining.clear();
            remainingTicks = 0.0F;
            speed = 1.0F;
        }
    }
}
