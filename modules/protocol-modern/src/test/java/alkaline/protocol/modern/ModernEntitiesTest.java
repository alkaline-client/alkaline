package alkaline.protocol.modern;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import alkaline.game.data.nbt.NbtString;
import alkaline.game.net.PacketBuffer;
import alkaline.version.EntityTable;
import alkaline.version.Registries;
import alkaline.version.VersionData;
import java.io.IOException;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** Entity packets as 26.3 encodes them, decoded and applied to the tracked entities. */
class ModernEntitiesTest {
    private static final VersionData VERSION = VersionData.load("26.3");
    private static final Registries.Registry TYPES = VERSION.registries().get("entity_type");
    private static final int PLAYER = TYPES.id("player");
    private static final int ZOMBIE = TYPES.id("zombie");
    private static final int BOAT = TYPES.id("oak_boat");

    private static ModernEntities entities() {
        assertTrue(PLAYER >= 0 && ZOMBIE >= 0 && BOAT >= 0);
        return new ModernEntities(VERSION.entities(), PLAYER);
    }

    private static void assumeFacts() {
        assertNotNull(VERSION.entities().facts(ZOMBIE), "26.3 store lacks entity facts");
    }

    private static PacketBuffer read(PacketBuffer written) {
        return PacketBuffer.wrap(written.toByteArray());
    }

    private static void add(ModernEntities entities, int id, int type, double x, double y, double z)
            throws IOException {
        PacketBuffer packet = new PacketBuffer().writeVarInt(id).writeUuid(UUID.randomUUID()).writeVarInt(type)
                .writeDouble(x).writeDouble(y).writeDouble(z)
                .writeByte(0)  // LpVec3 zero velocity
                .writeByte(-64).writeByte(64).writeByte(32)  // pitch, yaw, head yaw (packed degrees)
                .writeVarInt(0);
        PacketBuffer in = read(packet);
        ModernEntities.readAdd(in).applyTo(entities);
        assertEquals(0, in.remaining());
    }

    @Test
    void addsWithUnpackedRotations() throws IOException {
        assumeFacts();
        ModernEntities entities = entities();
        add(entities, 5, ZOMBIE, 1.5, 64, -2.25);
        ModernEntities.Entity zombie = entities.get(5);
        assertEquals(ZOMBIE, zombie.type());
        assertEquals(1.5, zombie.x());
        assertEquals(-90.0F, zombie.pitch());
        assertEquals(90.0F, zombie.yaw());
        assertEquals(45.0F, zombie.headYaw());
        assertTrue(zombie.pickable());
    }

    @Test
    void linearMoveInterpolatesOverThreeTicks() throws IOException {
        assumeFacts();
        ModernEntities entities = entities();
        add(entities, 5, BOAT, 0, 64, 0);
        assertEquals(EntityTable.Interpolation.LINEAR, entities.get(5).facts().interpolation());
        // one block along x: 4096 units; on ground, no steps
        PacketBuffer in = read(new PacketBuffer().writeVarInt(5).writeVarInt(1).writeShort(4096).writeShort(0)
                .writeShort(0));
        ModernEntities.readMove(in, true, false).applyTo(entities);
        assertEquals(0, in.remaining());
        ModernEntities.Entity boat = entities.get(5);
        assertEquals(0.0, boat.x());  // waits for the ticks
        assertEquals(0.0, boat.prevX());
        assertTrue(boat.onGround());
        entities.tick();
        assertEquals(0.0, boat.prevX(), 1e-12);
        assertEquals(1.0 / 3.0, boat.x(), 1e-12);
        entities.tick();
        assertEquals(1.0 / 3.0, boat.prevX(), 1e-12);
        assertEquals(2.0 / 3.0, boat.x(), 1e-12);
        entities.tick();
        assertEquals(1.0, boat.x(), 1e-12);
        // the codec base moved to the end: a second delta of 4096 lands at 2
        ModernEntities.readMove(read(new PacketBuffer().writeVarInt(5).writeVarInt(0).writeShort(4096)
                .writeShort(0).writeShort(0)), true, false).applyTo(entities);
        for (int tick = 0; tick < 3; tick++) {
            entities.tick();
        }
        assertEquals(2.0, boat.x(), 1e-12);
    }

    @Test
    void livingLinearDeltaSpansTheUpdateInterval() throws IOException {
        assumeFacts();
        ModernEntities entities = entities();
        add(entities, 7, ZOMBIE, 0, 64, 0);
        EntityTable.Facts facts = entities.get(7).facts();
        assertEquals(EntityTable.Interpolation.STEPPED, facts.interpolation());
        int interval = facts.updateInterval();
        assertTrue(interval > 0);
        ModernEntities.readMove(read(new PacketBuffer().writeVarInt(7).writeVarInt(1).writeShort(4096)
                .writeShort(0).writeShort(0)), true, false).applyTo(entities);
        ModernEntities.Entity zombie = entities.get(7);
        entities.tick();
        assertEquals(1.0 / interval, zombie.x(), 1e-6);
        for (int tick = 1; tick < interval; tick++) {
            entities.tick();
        }
        assertEquals(1.0, zombie.x(), 1e-6);
    }

    @Test
    void steppedDeltasChainTheirBase() throws IOException {
        ModernEntities entities = entities();
        add(entities, 9, ZOMBIE, 0, 64, 0);
        // two steps (properties = steps << 1), each half a block in z
        PacketBuffer in = read(new PacketBuffer().writeVarInt(9).writeVarInt(2 << 1)
                .writeVarInt(1).writeShort(0).writeShort(0).writeShort(2048)
                .writeVarInt(1).writeShort(0).writeShort(0).writeShort(2048)
                .writeByte(0).writeByte(0));
        ModernEntities.readMove(in, true, true).applyTo(entities);
        assertEquals(0, in.remaining());
        for (int tick = 0; tick < 10; tick++) {
            entities.tick();
        }
        assertEquals(1.0, entities.get(9).z(), 1e-12);
        assertEquals(false, entities.get(9).onGround());
    }

    @Test
    void positionSyncSnapsFarAndTeleportAddsRelativeFields() throws IOException {
        ModernEntities entities = entities();
        add(entities, 3, ZOMBIE, 0, 64, 0);
        PacketBuffer sync = read(new PacketBuffer().writeVarInt(3).writeVarInt(0)
                .writeDouble(100).writeDouble(70).writeDouble(0).writeFloat(10).writeFloat(5).writeBoolean(true));
        ModernEntities.readPositionSync(sync).applyTo(entities);
        assertEquals(0, sync.remaining());
        ModernEntities.Entity zombie = entities.get(3);
        assertEquals(100.0, zombie.x());  // more than 64 blocks: snapped
        assertEquals(10.0F, zombie.yaw());
        // relative x and pitch (1 | 16), pitch clamped to 90
        PacketBuffer teleport = read(new PacketBuffer().writeVarInt(3).writeDouble(2).writeDouble(71)
                .writeDouble(0).writeDouble(0).writeDouble(0).writeDouble(0).writeFloat(20).writeFloat(120)
                .writeInt(1 | 16).writeBoolean(false));
        ModernEntities.readTeleport(teleport).applyTo(entities);
        assertEquals(0, teleport.remaining());
        for (int tick = 0; tick < 3; tick++) {
            entities.tick();
        }
        assertEquals(102.0, zombie.x(), 1e-9);
        assertEquals(71.0, zombie.y(), 1e-9);
        assertEquals(90.0F, zombie.pitch(), 1e-4);
    }

    @Test
    void headTurnsOverThreeTicks() throws IOException {
        assumeFacts();
        ModernEntities entities = entities();
        add(entities, 4, ZOMBIE, 0, 64, 0);  // head yaw 45
        ModernEntities.readHeadRotation(read(new PacketBuffer().writeVarInt(4).writeByte(96))).applyTo(entities);
        ModernEntities.Entity zombie = entities.get(4);
        assertEquals(45.0F, zombie.headYaw());
        entities.tick();
        assertEquals(45.0F + 30.0F, zombie.headYaw(), 1e-4);
        entities.tick();
        entities.tick();
        assertEquals(135.0F, zombie.headYaw(), 1e-4);
    }

    @Test
    void dataReadsFlagsAndPosePastTheCustomName() throws IOException {
        assumeFacts();
        ModernEntities entities = entities();
        add(entities, 6, PLAYER, 0, 64, 0);
        PacketBuffer packet = new PacketBuffer().writeVarInt(6)
                .writeByte(0).writeVarInt(0).writeByte(0x02)  // shared flags: crouching
                .writeByte(1).writeVarInt(1).writeVarInt(300)  // air supply
                .writeByte(2).writeVarInt(6).writeBoolean(true).writeUnnamedNbt(new NbtString("Steve"))
                .writeByte(3).writeVarInt(8).writeBoolean(true)
                .writeByte(6).writeVarInt(20).writeVarInt(ModernEntities.POSE_CROUCHING)
                .writeByte(17).writeVarInt(0).writeByte(0x7F)  // a player model part: ignored
                .writeByte(0xFF);
        ModernEntities.Data data = ModernEntities.readData(read(packet));
        assertEquals(6, data.id());
        assertEquals(0x02, data.flags());
        assertEquals(ModernEntities.POSE_CROUCHING, data.pose());
        assertEquals(-1, data.ticksFrozen());
        assertEquals(300, data.airSupply());
        assertEquals(new NbtString("Steve"), data.customName());
        assertEquals(1, data.customNameVisible());
        data.applyTo(entities);
        assertEquals(1.5, entities.get(6).height(), 1e-6);
        assertEquals(0x02, entities.get(6).sharedFlags());
        assertEquals(new NbtString("Steve"), entities.get(6).customName());
        assertTrue(entities.get(6).customNameVisible());
    }

    @Test
    void maxHealthAttributeDefaultsToTwentyAndUpdatesFromSnapshot() {
        ModernAttributes attributes = new ModernAttributes();
        assertEquals(20.0, attributes.value(ModernAttributes.MAX_HEALTH), 1e-12);
        attributes.apply(java.util.List.of(new ModernAttributes.Snapshot(ModernAttributes.MAX_HEALTH, 24.0,
                java.util.List.of(new ModernAttributes.Modifier("bonus", 4.0, 0)))));
        assertEquals(28.0, attributes.value(ModernAttributes.MAX_HEALTH), 1e-12);
    }

    @Test
    void dataStopsAtAnUnknownSerializer() throws IOException {
        PacketBuffer packet = new PacketBuffer().writeVarInt(6)
                .writeByte(0).writeVarInt(0).writeByte(0x20)
                .writeByte(1).writeVarInt(7).writeByte(1).writeByte(2)  // item stack: not skippable here
                .writeByte(0xFF);
        assertEquals(new ModernEntities.Data(6, 0x20, -1), ModernEntities.readData(read(packet)));
    }

    @Test
    void removeForgetsEntities() throws IOException {
        ModernEntities entities = entities();
        add(entities, 1, ZOMBIE, 0, 64, 0);
        add(entities, 2, ZOMBIE, 0, 64, 0);
        ModernEntities.Removed removed = ModernEntities.readRemove(read(new PacketBuffer().writeVarInt(2)
                .writeVarInt(1).writeVarInt(2)));
        assertArrayEquals(new int[] {1, 2}, removed.ids());
        assertNotNull(entities.get(1));
        removed.applyTo(entities);
        assertNull(entities.get(1));
        assertNull(entities.get(2));
    }

    @Test
    void scaleFollowsTheAttributeFormula() {
        ModernAttributes.Snapshot snapshot = new ModernAttributes.Snapshot(ModernAttributes.SCALE, 1.0,
                java.util.List.of(new ModernAttributes.Modifier("a", 1.0, 0),
                        new ModernAttributes.Modifier("b", 0.5, 2)));
        assertEquals(3.0, ModernAttributes.scale(snapshot), 1e-12);
        assertEquals(16.0, ModernAttributes.scale(new ModernAttributes.Snapshot(ModernAttributes.SCALE, 99,
                java.util.List.of())));
    }
}
