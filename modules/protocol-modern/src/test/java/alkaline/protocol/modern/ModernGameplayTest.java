package alkaline.protocol.modern;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import alkaline.game.data.nbt.NbtCompound;
import alkaline.game.data.nbt.NbtString;
import alkaline.game.net.Connection;
import alkaline.game.net.PacketBuffer;
import alkaline.version.BlockTable;
import alkaline.version.PacketTable;
import alkaline.version.PacketTable.Direction;
import alkaline.version.VersionData;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Tests 26.3 picking, combat, block breaking, LpVec3/BlockPos packing and the new play packets (bundle_delimiter,
 * attack, interact, punch, use_item, use_item_on, player_action, set_passengers, set_time clocks, explode, maps,
 * command suggestions and sign updates).
 */
@Timeout(20)
class ModernGameplayTest {
    private static final VersionData VERSION = VersionData.load("26.3");
    private static final BlockTable BLOCKS = VERSION.blocks();
    private static final PacketTable PACKETS = VERSION.packets();

    @Test
    void blockPosAndLpVec3RoundTrip() throws IOException {
        int[][] coords = {{0, 0, 0}, {123, -64, -456}, {-30000000, 319, 30000000}, {-1, -1, -1}};
        for (int[] c : coords) {
            long packed = ModernSession.packBlockPos(c[0], c[1], c[2]);
            assertEquals(c[0], ModernSession.blockX(packed));
            assertEquals(c[1], ModernSession.blockY(packed));
            assertEquals(c[2], ModernSession.blockZ(packed));
        }

        double[][] vecs = {{0.0, 0.0, 0.0}, {0.25, 0.9, -0.15}, {-3.5, 1.25, 0.0}, {12.5, -0.5, 4.25}};
        for (double[] v : vecs) {
            PacketBuffer out = new PacketBuffer();
            ModernSession.writeLpVec3(out, v[0], v[1], v[2]);
            PacketBuffer in = PacketBuffer.wrap(out.toByteArray());
            double[] read = ModernSession.readLpVec3(in);
            assertEquals(0, in.remaining());
            assertEquals(v[0], read[0], 1e-3);
            assertEquals(v[1], read[1], 1e-3);
            assertEquals(v[2], read[2], 1e-3);
        }
    }

    @Test
    void pickerHitsBlocksSlabsAndEntities() {
        ModernWorld world = new ModernWorld(-4, 24, BLOCKS);
        ChunkColumn col = new ChunkColumn(0, 0, -4, 24);
        world.put(col);
        int stone = blockState("stone");
        int slabBottom = slabBottomState("oak_slab");
        world.setState(0, 64, 3, stone);
        world.setState(2, 64, 3, slabBottom);

        ModernEntities entities = new ModernEntities(VERSION.entities(),
                VERSION.registries().get("entity_type").id("player"));
        int zombieType = VERSION.registries().get("entity_type").id("zombie");
        entities.add(10, UUID.randomUUID(), zombieType, 0.5, 64.0, 2.0, 0, 0, 0);

        ModernPicker picker = new ModernPicker(VERSION);
        ModernAttributes attrs = new ModernAttributes();

        // Looking south (+Z, yaw 0, pitch 0) from (0.5, 64.5, 0.5): zombie at z=2.0 stands in front of stone at z=3
        ModernPicker.Pick hit = picker.pick(world, entities, 0.5, 64.5, 0.5, 0f, 0f, attrs, null, false);
        assertTrue(hit.hitEntity());
        assertEquals(10, hit.entity().entity().id());
        assertNotNull(hit.block());
        assertEquals(0, hit.block().x());
        assertEquals(64, hit.block().y());
        assertEquals(3, hit.block().z());
        assertEquals(ModernPicker.NORTH, hit.block().direction());

        // Looking at the bottom slab at (2, 64, 3): ray at y=64.75 passes above the lower half, ray at y=64.25 hits it
        ModernPicker.BlockHit above = picker.clipBlocks(world, 2.5, 64.75, 0.5, 0, 0, 1, 5.0);
        assertNull(above);
        ModernPicker.BlockHit onSlab = picker.clipBlocks(world, 2.5, 64.25, 0.5, 0, 0, 1, 5.0);
        assertNotNull(onSlab);
        assertEquals(2, onSlab.x());
        assertEquals(64, onSlab.y());
        assertEquals(3, onSlab.z());
        assertEquals(ModernPicker.NORTH, onSlab.direction());
    }

    @Test
    void combatCooldownShieldAndSpear() {
        ModernCombat combat = new ModernCombat(VERSION);
        ModernAttributes attrs = new ModernAttributes();
        ModernCooldowns cooldowns = new ModernCooldowns();
        ModernInventory inv = new ModernInventory();
        ModernWorld world = new ModernWorld(-4, 24, BLOCKS);
        ModernMovement movement = new ModernMovement(VERSION, new ServerRegistries(), world);

        // Default attack_speed 4.0 -> 5 ticks to full charge
        assertEquals(5.0F, combat.attackStrengthDelay(attrs), 1e-4F);
        for (int i = 0; i < 5; i++) {
            combat.tick(inv, attrs, movement);
        }
        assertEquals(1.0F, combat.attackStrengthScale(attrs, 0f), 1e-4F);

        // Sword with minimum_attack_charge 0.5 blocks attack right after swinging
        int swordId = VERSION.registries().get("item").id("diamond_sword");
        ModernItemStack chargedSword = new ModernItemStack(swordId, 1,
                new ModernItemStack.Patch(Map.of("minimum_attack_charge", 0.5F), Set.of()));
        assertFalse(combat.cannotAttackWithItem(chargedSword, attrs, 0));
        ModernEntities entities = new ModernEntities(VERSION.entities(),
                VERSION.registries().get("entity_type").id("player"));
        entities.add(42, UUID.randomUUID(), VERSION.registries().get("entity_type").id("zombie"), 0, 0, 2, 0, 0, 0);
        assertEquals(ModernCombat.AttackKind.ENTITY,
                combat.tryAttack(chargedSword, entities.get(42), attrs, cooldowns, false));
        assertTrue(combat.cannotAttackWithItem(chargedSword, attrs, 0));
        assertEquals(ModernCombat.AttackKind.BLOCKED,
                combat.tryAttack(chargedSword, entities.get(42), attrs, cooldowns, false));

        // Piercing weapon (spear) triggers STAB and respects item cooldowns
        ModernItemStack spear = new ModernItemStack(swordId, 1,
                new ModernItemStack.Patch(Map.of("piercing_weapon", List.of(true, false)), Set.of()));
        assertEquals(ModernCombat.AttackKind.STAB, combat.tryAttack(spear, null, attrs, cooldowns, false));
        cooldowns.apply(new ModernSession.Cooldown("minecraft:diamond_sword", 10));
        assertEquals(ModernCombat.AttackKind.BLOCKED, combat.tryAttack(spear, null, attrs, cooldowns, false));

        // Shield blocks_attacks: delay 0.25s = 5 ticks
        int shieldId = VERSION.registries().get("item").id("shield");
        ModernItemStack shield = new ModernItemStack(shieldId, 1, ModernItemStack.Patch.EMPTY);
        inv.setInventorySlot(0, shield);
        assertTrue(combat.startUsingItem(ModernSession.HAND_MAIN, shield, cooldowns));
        assertTrue(combat.isUsingItem());
        assertFalse(combat.isBlocking());
        for (int i = 0; i < 5; i++) {
            combat.tick(inv, attrs, movement);
        }
        assertTrue(combat.isBlocking());
        combat.stopUsingItem();
        assertFalse(combat.isBlocking());
    }

    @Test
    void diggingFormulaMatches263() {
        ServerRegistries registries = new ServerRegistries();
        int stoneBlock = blockId("stone");
        registries.putTags("block", Map.of("mineable/pickaxe", new int[]{stoneBlock}));
        ModernDigging digging = new ModernDigging(VERSION, registries);
        ModernAttributes attrs = new ModernAttributes();
        ModernWorld world = new ModernWorld(-4, 24, BLOCKS);
        ChunkColumn col = new ChunkColumn(0, 0, -4, 24);
        world.put(col);
        int stone = BLOCKS.defaultState(stoneBlock);
        world.setState(0, 64, 0, stone);
        ModernMovement movement = new ModernMovement(VERSION, registries, world);
        // Stand on stone so onGround is true (tick 1 applies gravity, tick 2 lands on the floor)
        movement.teleport(new ModernSession.Teleport(1, 0.5, 65.0, 0.5, 0, 0, 0, 0, 0, 0));
        movement.tick(ModernMovement.Input.NONE, 0, 0);
        movement.tick(ModernMovement.Input.NONE, 0, 0);
        assertTrue(movement.onGround());

        // Bare hand on stone (hardness 1.5, requiresTool=true -> divisor 100, speed 1.0 -> 1 / 150)
        float hand = digging.destroyProgressPerTick(stone, null, attrs, movement);
        assertEquals(1.0F / 150.0F, hand, 1e-5F);

        // Pickaxe with tool rule speed 8.0 and correctForDrops=true on #mineable/pickaxe -> 8 / (1.5 * 30) = 8/45
        int pickId = VERSION.registries().get("item").id("diamond_pickaxe");
        ModernItemStack pick = new ModernItemStack(pickId, 1, new ModernItemStack.Patch(
                Map.of("tool", List.of(List.of(List.of("#minecraft:mineable/pickaxe", 8.0F, true)), 1.0F, 1, true)),
                Set.of()));
        float withPick = digging.destroyProgressPerTick(stone, pick, attrs, movement);
        assertEquals(8.0F / 45.0F, withPick, 1e-5F);

        // Mining fatigue amplifier 1 -> 0.3^2 = 0.09x
        int fatigueId = VERSION.registries().get("mob_effect").id("mining_fatigue");
        digging.effect(fatigueId, 1);
        float fatigued = digging.destroyProgressPerTick(stone, pick, attrs, movement);
        assertEquals(withPick * 0.09F, fatigued, 1e-5F);
    }

    @Test
    void newClientboundAndServerboundPacketsRoundTrip() throws Exception {
        List<ModernSession.Event> seen = new ArrayList<>();
        try (ServerSocket listener = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            CompletableFuture<List<String>> server = CompletableFuture.supplyAsync(() -> {
                try (Connection connection = Connection.wrap(listener.accept())) {
                    return serve(connection);
                } catch (IOException failure) {
                    throw new java.io.UncheckedIOException(failure);
                }
            });
            try (ModernSession session = ModernSession.connect(VERSION, "127.0.0.1", listener.getLocalPort(),
                    "localhost", "Fighter", null, null, ServerPolicy.DECLINE, ClientOptions.defaults(4))) {
                boolean sent = false;
                long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
                while (System.nanoTime() < end && !(seen.stream().anyMatch(ModernSession.Disconnected.class::isInstance))) {
                    boolean trigger = !sent;
                    session.drainEvents(seen::add);
                    if (trigger && seen.stream().anyMatch(ModernSession.JoinGame.class::isInstance)) {
                        sent = true;
                        session.sendAttack(55);
                        session.sendInteract(55, ModernSession.HAND_MAIN, 0.25, 1.0, -0.25, true);
                        session.sendPunch();
                        session.sendUseItemOn(ModernSession.HAND_MAIN, 1, 64, 2, ModernPicker.UP,
                                0.5F, 1.0F, 0.5F, false, false, 7);
                        session.sendUseItem(ModernSession.HAND_OFF, 8, 90.0F, -15.0F);
                        session.sendPlayerAction(ModernSession.ACTION_START_DESTROY_BLOCK, 1, 64, 2,
                                ModernPicker.NORTH, 9);
                        session.sendPlayerAction(ModernSession.ACTION_CHANGE_DESTROY_DIRECTION, 1, 64, 2,
                                ModernPicker.UP, 0);
                        session.sendStab();
                        session.sendSignUpdate(3, 65, 4, true, new String[]{"Line 1", "Line 2", "", ""});
                        session.sendCommandSuggestion(12, "/gamem");
                        session.sendPickItemFromBlock(1, 64, 2, false);
                        session.sendPickItemFromEntity(55, true);
                    }
                    Thread.sleep(5);
                }
                assertEquals(55, session.entities().get(56).vehicle());
            }
            List<String> received = server.get(10, TimeUnit.SECONDS);
            assertEquals(List.of(
                    "attack 55",
                    "interact 55 0 true",
                    "punch",
                    "use_item_on 0 1,64,2 1 seq=7",
                    "use_item 1 seq=8 90.0 -15.0",
                    "action 0 1,64,2 2 seq=9",
                    "action 1 1,64,2 1 seq=0",
                    "action 8 0,0,0 0 seq=0",
                    "sign 3,65,4 front=true Line 1",
                    "suggest 12 /gamem",
                    "pick_block 1,64,2 false",
                    "pick_entity 55 true"
            ), received);
        }

        assertTrue(seen.contains(new ModernSession.BlockChangedAck(9)));
        assertTrue(seen.contains(new ModernSession.BlockDestruction(55, 1, 64, 2, 4)));
        assertTrue(seen.contains(new ModernSession.OpenSignEditor(3, 65, 4, true)));
        assertTrue(seen.contains(new ModernSession.Camera(55)));
        assertTrue(seen.contains(new ModernSession.TakeItem(99, 7, 16)));
        ModernSession.Time time = seen.stream().filter(ModernSession.Time.class::isInstance)
                .map(ModernSession.Time.class::cast).findFirst().orElseThrow();
        assertEquals(1234L, time.gameTime());
        assertEquals(6000L, time.clocks().get(0).totalTicks());
        ModernSession.CommandSuggestions sug = seen.stream().filter(ModernSession.CommandSuggestions.class::isInstance)
                .map(ModernSession.CommandSuggestions.class::cast).findFirst().orElseThrow();
        assertEquals(12, sug.id());
        assertEquals("gamemode", sug.suggestions().getFirst().text());
        ModernSession.MapData map = seen.stream().filter(ModernSession.MapData.class::isInstance)
                .map(ModernSession.MapData.class::cast).findFirst().orElseThrow();
        assertEquals(3, map.mapId());
        assertEquals(2, map.patch().width());
        assertArrayEquals(new byte[]{1, 2, 3, 4}, map.patch().colors());
        ModernSession.Exploded exploded = seen.stream().filter(ModernSession.Exploded.class::isInstance)
                .map(ModernSession.Exploded.class::cast).findFirst().orElseThrow();
        assertEquals(4.0F, exploded.radius());
        assertTrue(exploded.playSound());
    }

    private static List<String> serve(Connection connection) throws IOException {
        expect(connection, "handshake", "intention");
        expect(connection, "login", "hello");
        send(connection, "login", "login_finished", new PacketBuffer().writeUuid(UUID.randomUUID())
                .writeString("Fighter").writeVarInt(0));
        expect(connection, "login", "login_acknowledged");
        expect(connection, "configuration", "custom_payload");
        expect(connection, "configuration", "client_information");
        NbtCompound overworld = new NbtCompound();
        overworld.putInt("min_y", -64);
        overworld.putInt("height", 384);
        send(connection, "configuration", "registry_data", new PacketBuffer().writeString("minecraft:dimension_type")
                .writeVarInt(1).writeString("minecraft:overworld").writeBoolean(true).writeUnnamedNbt(overworld));
        send(connection, "configuration", "registry_data", new PacketBuffer().writeString("minecraft:worldgen/biome")
                .writeVarInt(1).writeString("minecraft:plains").writeBoolean(false));
        send(connection, "configuration", "finish_configuration", null);
        expect(connection, "configuration", "finish_configuration");

        send(connection, "play", "login", new PacketBuffer().writeInt(7).writeBoolean(false)
                .writeVarInt(1).writeString("minecraft:overworld")
                .writeVarInt(20).writeVarInt(4).writeVarInt(4)
                .writeBoolean(false).writeBoolean(true).writeBoolean(false)
                .writeVarInt(0).writeString("minecraft:overworld").writeLong(0L)
                .writeVarInt(0).writeVarInt(0).writeBoolean(false).writeBoolean(true).writeBoolean(false)
                .writeVarInt(0).writeVarInt(63).writeBoolean(false).writeBoolean(false));

        // Send a bundled pair of entities + passengers + new clientbound packets
        int zombieType = VERSION.registries().get("entity_type").id("zombie");
        send(connection, "play", "bundle_delimiter", null);
        send(connection, "play", "add_entity", addEntity(55, zombieType));
        send(connection, "play", "add_entity", addEntity(56, zombieType));
        send(connection, "play", "set_passengers", new PacketBuffer().writeVarInt(55).writeVarInt(1).writeVarInt(56));
        send(connection, "play", "bundle_delimiter", null);

        send(connection, "play", "block_changed_ack", new PacketBuffer().writeVarInt(9));
        send(connection, "play", "block_destruction", new PacketBuffer().writeVarInt(55)
                .writeLong(ModernSession.packBlockPos(1, 64, 2)).writeByte(4));
        send(connection, "play", "set_time", new PacketBuffer().writeLong(1234L)
                .writeVarInt(1).writeVarInt(0).writeVarLong(6000L).writeFloat(0.25F).writeFloat(1.0F));
        send(connection, "play", "open_sign_editor", new PacketBuffer()
                .writeLong(ModernSession.packBlockPos(3, 65, 4)).writeVarInt(1));
        send(connection, "play", "set_camera", new PacketBuffer().writeVarInt(55));
        send(connection, "play", "take_item_entity", new PacketBuffer().writeVarInt(99).writeVarInt(7).writeVarInt(16));
        send(connection, "play", "command_suggestions", new PacketBuffer().writeVarInt(12).writeVarInt(1)
                .writeVarInt(5).writeVarInt(1).writeString("gamemode").writeBoolean(false));
        send(connection, "play", "map_item_data", new PacketBuffer().writeVarInt(3).writeByte(0).writeBoolean(false)
                .writeBoolean(false).writeByte(2).writeByte(2).writeByte(0).writeByte(0)
                .writeVarInt(4).writeBytes(new byte[]{1, 2, 3, 4}));
        int explosionParticle = VERSION.registries().get("particle_type").id("explosion");
        send(connection, "play", "explode", new PacketBuffer().writeDouble(1).writeDouble(2).writeDouble(3)
                .writeFloat(4.0F).writeInt(5).writeBoolean(true).writeDouble(0.1).writeDouble(0.2).writeDouble(0.3)
                .writeVarInt(explosionParticle).writeVarInt(1).writeVarInt(0).writeBoolean(true));

        List<String> log = new ArrayList<>();
        PacketBuffer p = expect(connection, "play", "attack");
        log.add("attack " + p.readVarInt());
        p = expect(connection, "play", "interact");
        int eid = p.readVarInt();
        int hand = p.readVarInt();
        ModernSession.readLpVec3(p);
        log.add("interact " + eid + " " + hand + " " + p.readBoolean());
        expect(connection, "play", "punch");
        log.add("punch");
        p = expect(connection, "play", "use_item_on");
        int uHand = p.readVarInt();
        long uPos = p.readLong();
        int uDir = p.readVarInt();
        p.readFloat(); p.readFloat(); p.readFloat();
        p.readBoolean(); p.readBoolean();
        log.add("use_item_on " + uHand + " " + ModernSession.blockX(uPos) + "," + ModernSession.blockY(uPos) + ","
                + ModernSession.blockZ(uPos) + " " + uDir + " seq=" + p.readVarInt());
        p = expect(connection, "play", "use_item");
        log.add("use_item " + p.readVarInt() + " seq=" + p.readVarInt() + " " + p.readFloat() + " " + p.readFloat());
        for (int i = 0; i < 3; i++) {
            p = expect(connection, "play", "player_action");
            int act = p.readVarInt();
            long pos = p.readLong();
            int dir = p.readUnsignedByte();
            int seq = p.readVarInt();
            log.add("action " + act + " " + ModernSession.blockX(pos) + "," + ModernSession.blockY(pos) + ","
                    + ModernSession.blockZ(pos) + " " + dir + " seq=" + seq);
        }
        p = expect(connection, "play", "sign_update");
        long sPos = p.readLong();
        String l1 = p.readString(); p.readString(); p.readString(); p.readString();
        boolean front = p.readVarInt() != 0;
        log.add("sign " + ModernSession.blockX(sPos) + "," + ModernSession.blockY(sPos) + ","
                + ModernSession.blockZ(sPos) + " front=" + front + " " + l1);
        p = expect(connection, "play", "command_suggestion");
        log.add("suggest " + p.readVarInt() + " " + p.readString());
        p = expect(connection, "play", "pick_item_from_block");
        long pb = p.readLong();
        log.add("pick_block " + ModernSession.blockX(pb) + "," + ModernSession.blockY(pb) + ","
                + ModernSession.blockZ(pb) + " " + p.readBoolean());
        p = expect(connection, "play", "pick_item_from_entity");
        log.add("pick_entity " + p.readVarInt() + " " + p.readBoolean());

        send(connection, "play", "disconnect", new PacketBuffer().writeUnnamedNbt(new NbtString("done")));
        return log;
    }

    private static PacketBuffer addEntity(int id, int type) {
        PacketBuffer buf = new PacketBuffer().writeVarInt(id).writeUuid(UUID.randomUUID()).writeVarInt(type)
                .writeDouble(0).writeDouble(64).writeDouble(0);
        ModernSession.writeLpVec3(buf, 0, 0, 0);
        return buf.writeByte(0).writeByte(0).writeByte(0).writeVarInt(0);
    }

    private static void send(Connection connection, String state, String packet, PacketBuffer body) throws IOException {
        connection.send(PACKETS.require(state, Direction.CLIENTBOUND, packet), body);
    }

    private static PacketBuffer expect(Connection connection, String state, String packet) throws IOException {
        PacketBuffer received = connection.read();
        int id = received.readVarInt();
        int expected = PACKETS.require(state, Direction.SERVERBOUND, packet);
        if (id != expected) {
            throw new IOException("Expected " + state + "/" + packet + " (" + expected + "), got " + id);
        }
        return received;
    }

    private static int blockId(String name) {
        for (int id = 0; id < BLOCKS.count(); id++) {
            if (BLOCKS.known(id) && name.equals(BLOCKS.name(id))) {
                return id;
            }
        }
        throw new AssertionError("Unknown block " + name);
    }

    private static int blockState(String name) {
        return BLOCKS.defaultState(blockId(name));
    }

    private static int slabBottomState(String name) {
        int id = blockId(name);
        String[][] props = BLOCKS.properties(id);
        int[] values = new int[props.length];
        for (int i = 0; i < props.length; i++) {
            if ("type".equals(props[i][0])) {
                for (int v = 1; v < props[i].length; v++) {
                    if ("bottom".equals(props[i][v])) {
                        values[i] = v - 1;
                    }
                }
            } else if ("waterlogged".equals(props[i][0])) {
                for (int v = 1; v < props[i].length; v++) {
                    if ("false".equals(props[i][v])) {
                        values[i] = v - 1;
                    }
                }
            }
        }
        return BLOCKS.state(id, values);
    }
}
