package alkaline.protocol.modern;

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
        private boolean onGround;
        private int flags;
        private int pose;
        private double scale = 1.0;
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

        /** The {@code scale} attribute (players and other living entities). */
        public double scale() {
            return scale;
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

    /** ClientLevel.tickEntities for remote entities: each moves one interpolation step. */
    public void tick() {
        for (Entity entity : byId.values()) {
            if (entity.interpolator != null) {
                entity.interpolator.interpolate(entity);
            }
            if (entity.headSteps > 0) {  // LivingEntity.aiStep after the interpolation
                entity.headYaw = (float) rotLerp(1.0 / entity.headSteps, entity.headYaw, entity.headTarget);
                entity.headSteps--;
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
    void sync(int id, Path path, float yaw, float pitch, boolean onGround) {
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
        } else {
            entity.moveOrInterpolateTo(path, yaw, pitch, true);
        }
        entity.onGround = onGround;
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

    /** Set Entity Data indexes 0 and 6; -1 where the packet did not carry the index. */
    void data(int id, int flags, int pose) {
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
    }

    void scale(int id, double scale) {
        Entity entity = byId.get(id);
        if (entity != null) {
            entity.scale = scale;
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

    /** Set Entity Data: shared flags (index 0) and pose (index 6), -1 where the packet did not carry them. */
    record Data(int id, int flags, int pose) implements Update {
        @Override
        public void applyTo(ModernEntities entities) {
            entities.data(id, flags, pose);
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

    /** Entity Position Sync: id, a {@code PositionPath} (type 0 linear vec3, 1 stepped list), yaw, pitch, ground. */
    static Update readPositionSync(PacketBuffer packet) throws IOException {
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
            path = new Path(steps[count * 3 - 3], steps[count * 3 - 2], steps[count * 3 - 1], steps, offsets);
        } else {  // ByIdMap.OutOfBoundsStrategy.ZERO: unknown types read as linear
            path = Path.linear(packet.readDouble(), packet.readDouble(), packet.readDouble());
        }
        float yaw = packet.readFloat();
        float pitch = packet.readFloat();
        boolean onGround = packet.readBoolean();
        return entities -> entities.sync(id, path, yaw, pitch, onGround);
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

    // 26.3 EntityDataSerializers registration ids of the types that can precede the pose
    private static final int DATA_BYTE = 0;
    private static final int DATA_INT = 1;
    private static final int DATA_LONG = 2;
    private static final int DATA_FLOAT = 3;
    private static final int DATA_STRING = 4;
    private static final int DATA_COMPONENT = 5;
    private static final int DATA_OPTIONAL_COMPONENT = 6;
    private static final int DATA_BOOLEAN = 8;
    private static final int DATA_POSE = 20;
    private static final int DATA_END = 0xFF;

    /**
     * Set Entity Data (26.3 {@code SynchedEntityData.pack}): entries of index byte, serializer id and value, in
     * index order, ended by 0xFF. Only {@code Entity}'s own indexes (0 to 6) are wanted, and their types are all
     * simple, so reading stops at the first entry past the pose or of a type this reader does not skip; the rest
     * of the frame is dropped with the packet.
     */
    static Data readData(PacketBuffer packet) throws IOException {
        int id = packet.readVarInt();
        int flags = -1;
        int pose = -1;
        while (true) {
            int index = packet.readUnsignedByte();
            if (index == DATA_END || index > 6) {
                break;
            }
            int serializer = packet.readVarInt();
            switch (serializer) {
                case DATA_BYTE -> {
                    int value = packet.readUnsignedByte();
                    if (index == 0) {
                        flags = value;
                    }
                }
                case DATA_POSE -> {
                    int value = packet.readVarInt();
                    if (index == 6) {
                        pose = value;
                    }
                }
                case DATA_INT -> packet.readVarInt();
                case DATA_LONG -> packet.readVarLong();
                case DATA_FLOAT -> packet.readFloat();
                case DATA_STRING -> packet.readString();
                case DATA_COMPONENT -> packet.readUnnamedNbt();
                case DATA_OPTIONAL_COMPONENT -> {
                    if (packet.readBoolean()) {
                        packet.readUnnamedNbt();
                    }
                }
                case DATA_BOOLEAN -> packet.readBoolean();
                default -> {
                    return new Data(id, flags, pose);
                }
            }
        }
        return new Data(id, flags, pose);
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
