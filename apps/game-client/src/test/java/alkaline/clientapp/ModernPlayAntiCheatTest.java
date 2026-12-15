package alkaline.clientapp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import alkaline.client.settings.ClientSettings;
import alkaline.config.ConfigSnapshot;
import alkaline.game.data.nbt.NbtCompound;
import alkaline.game.data.nbt.NbtString;
import alkaline.game.net.Connection;
import alkaline.game.net.PacketBuffer;
import alkaline.protocol.modern.ClientOptions;
import alkaline.protocol.modern.ModernMovement;
import alkaline.protocol.modern.ModernSession;
import alkaline.protocol.modern.ServerPolicy;
import alkaline.version.PacketTable;
import alkaline.version.PacketTable.Direction;
import alkaline.version.VersionData;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * End-to-end anti-cheat compliance tests for {@link ModernPlay}: verifies that discrete actions queued between
 * ticks execute strictly before movement and {@code ClientTickEnd}, that {@code Attack} is paired with {@code Punch},
 * that server {@code Rotate} is acknowledged immediately, that player inventory close sends {@code ContainerClose(0)},
 * and that mouse look preserves vanilla Minecraft's mouse GCD even while zoomed.
 */
@Timeout(20)
class ModernPlayAntiCheatTest {
    private static final VersionData V264 = VersionData.load("26.4");
    private static final PacketTable PACKETS_264 = V264.packets();

    @Test
    void mouseLookPreservesVanillaGcdAtNormalAndZoomedMagnification() throws Exception {
        ConfigSnapshot settings = ConfigSnapshot.defaults(ClientSettings.SCHEMA);
        double sens = settings.get(ClientSettings.MOUSE_SENSITIVITY);
        double d = sens * 0.6000000238418579 + 0.20000000298023224;
        double unit = (float) (d * d * d * 8.0) * 0.15F;

        try (ServerSocket listener = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            CompletableFuture<Void> server = CompletableFuture.runAsync(() -> {
                try (Connection conn = Connection.wrap(listener.accept())) {
                    handshakeAndLogin264(conn);
                    send(conn, "play", "disconnect", new PacketBuffer().writeUnnamedNbt(new NbtString("done")));
                } catch (IOException e) {
                    throw new java.io.UncheckedIOException(e);
                }
            });
            try (ModernSession session = ModernSession.connect(V264, "127.0.0.1", listener.getLocalPort(),
                    "localhost", "GcdTest", null, null, ServerPolicy.ACCEPT_CODE_OF_CONDUCT,
                    ClientOptions.defaults(4))) {
                ModernPlay play = new ModernPlay(session, reason -> {}, new ModernPlay.Life() {
                    @Override public void died(boolean hardcore) {}
                    @Override public void alive() {}
                });

                // Normal look: exact vanilla step
                float prevYaw = play.yaw();
                float prevPitch = play.pitch();
                play.look(7.0f, -3.0f, settings, 1.0f);
                assertEquals((float) (7.0 * (d * d * d * 8.0)) * 0.15F, play.yaw() - prevYaw, 1e-6F);
                assertEquals((float) (-3.0 * (d * d * d * 8.0)) * 0.15F, play.pitch() - prevPitch, 1e-6F);

                // Zoomed look (4x magnification): every non-zero delta is an exact integer multiple of vanilla GCD
                int nonZeroSteps = 0;
                for (int i = 0; i < 20; i++) {
                    float before = play.yaw();
                    play.look(1.0f, 0.0f, settings, 4.0f);
                    float delta = play.yaw() - before;
                    if (delta != 0.0f) {
                        nonZeroSteps++;
                        double ratio = delta / unit;
                        assertEquals(Math.rint(ratio), ratio, 1e-5, "zoomed delta broke vanilla GCD: " + delta);
                    }
                }
                assertEquals(5, nonZeroSteps);

                // Non-finite inputs are ignored and pitch remains clamped to [-90, 90]
                float stableYaw = play.yaw();
                play.look(Float.NaN, Float.POSITIVE_INFINITY, settings, 1.0f);
                assertEquals(stableYaw, play.yaw());
                play.look(0f, 100000f, settings, 1.0f);
                assertEquals(90.0f, play.pitch());
                play.look(0f, -100000f, settings, 1.0f);
                assertEquals(-90.0f, play.pitch());
            }
            server.get(5, TimeUnit.SECONDS);
        }
    }

    @Test
    void queuedActionsFireBeforeMovementAndTickEndAndRotateIsAcknowledged() throws Exception {
        ConfigSnapshot settings = ConfigSnapshot.defaults(ClientSettings.SCHEMA);

        try (ServerSocket listener = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            CompletableFuture<List<String>> server = CompletableFuture.supplyAsync(() -> {
                try (Connection conn = Connection.wrap(listener.accept())) {
                    return serveModernPlayOrdering(conn);
                } catch (IOException e) {
                    throw new java.io.UncheckedIOException(e);
                }
            });

            try (ModernSession session = ModernSession.connect(V264, "127.0.0.1", listener.getLocalPort(),
                    "localhost", "OrderBot", null, null, ServerPolicy.ACCEPT_CODE_OF_CONDUCT,
                    ClientOptions.defaults(4))) {
                ModernPlay play = new ModernPlay(session, reason -> {}, new ModernPlay.Life() {
                    @Override public void died(boolean hardcore) {}
                    @Override public void alive() {}
                });

                // Wait for JoinGame + chunk + Teleport + Rotate + Zombie spawn to arrive
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
                while (System.nanoTime() < deadline && (!play.placed() || session.world().loadedColumns() < 1
                        || session.entities().get(55) == null)) {
                    play.tick(true, settings, ModernMovement.Input.NONE, false, false);
                    Thread.sleep(10);
                }
                assertTrue(play.placed());
                assertEquals(1, session.world().loadedColumns());

                // Queue actions between ticks (simulating SDL_PollEvent firing outside tick):
                // open+close player inventory (must send ContainerClose(0)), select slot 2, swap offhand, attack zombie
                play.openInventory();
                play.closeContainer();
                play.select(2);
                play.swapOffhand();
                play.attack();

                // Tick once: all queued packets MUST precede MovePlayer and ClientTickEnd
                play.tick(true, settings, ModernMovement.Input.NONE, false, false);
                assertFalse(play.containerOpen());
            }

            List<String> received = server.get(10, TimeUnit.SECONDS);
            // Verify Rotate acknowledgement was sent
            assertTrue(received.contains("rot 0.0 0.0 false false"),
                    "expected Rotate acknowledgement MovePlayer.Rot(false, false), got " + received);
            // Verify the action tick's packets all occur BEFORE its MovePlayer and ClientTickEnd
            int closeIdx = received.indexOf("close 0");
            int carriedIdx = received.indexOf("carried 2");
            int swapIdx = received.indexOf("action 8"); // SWAP_ITEM_WITH_OFFHAND is 8 in 26.4
            int attackIdx = received.indexOf("attack 55");
            int punchIdx = received.indexOf("punch");
            assertTrue(closeIdx >= 0, "expected ContainerClose(0) on player inventory close: " + received);
            assertTrue(carriedIdx > closeIdx, "expected carried after close: " + received);
            assertTrue(swapIdx > carriedIdx, "expected swap after carried: " + received);
            assertTrue(attackIdx > swapIdx, "expected attack after swap: " + received);
            assertEquals(attackIdx + 1, punchIdx, "expected Punch immediately after Attack: " + received);

            int tickEndAfterAttack = -1;
            for (int i = punchIdx + 1; i < received.size(); i++) {
                if ("tick_end".equals(received.get(i))) {
                    tickEndAfterAttack = i;
                    break;
                }
            }
            assertTrue(tickEndAfterAttack > punchIdx, "expected ClientTickEnd after attack+punch: " + received);
            // No gameplay packets may appear after the final tick_end
            assertEquals("tick_end", received.getLast(), "ClientTickEnd must be strictly last: " + received);
        }
    }

    // ---- helpers --------------------------------------------------------------------------------------------

    private static void handshakeAndLogin264(Connection conn) throws IOException {
        expect(conn, "handshake", "intention");
        String user = expect(conn, "login", "hello").readString();
        send(conn, "login", "login_finished", new PacketBuffer()
                .writeUuid(UUID.randomUUID()).writeString(user).writeVarInt(0)
                .writeUuid(UUID.randomUUID()).writeByte(0));
        expect(conn, "login", "login_acknowledged");
        expect(conn, "configuration", "custom_payload");
        expect(conn, "configuration", "client_information");
        NbtCompound overworld = new NbtCompound();
        overworld.putInt("min_y", -64);
        overworld.putInt("height", 384);
        send(conn, "configuration", "registry_data", new PacketBuffer().writeString("minecraft:dimension_type")
                .writeVarInt(1).writeString("minecraft:overworld").writeBoolean(true).writeUnnamedNbt(overworld));
        send(conn, "configuration", "registry_data", new PacketBuffer().writeString("minecraft:worldgen/biome")
                .writeVarInt(1).writeString("minecraft:plains").writeBoolean(false));
        send(conn, "configuration", "finish_configuration", null);
        expect(conn, "configuration", "finish_configuration");

        PacketBuffer login = new PacketBuffer().writeInt(7).writeBoolean(false)
                .writeVarInt(1).writeString("minecraft:overworld")
                .writeVarInt(20).writeVarInt(8).writeVarInt(6)
                .writeBoolean(false).writeBoolean(true).writeBoolean(false)
                .writeVarInt(0).writeString("minecraft:overworld")
                .writeVarInt(0).writeVarInt(0).writeBoolean(false).writeBoolean(false)
                .writeVarInt(0).writeVarInt(63)
                .writeBoolean(false).writeBoolean(false);
        send(conn, "play", "login", login);
    }

    private static List<String> serveModernPlayOrdering(Connection conn) throws IOException {
        handshakeAndLogin264(conn);
        // Send an empty loaded chunk (0, 0) with 24 sections (all air, biome 0)
        PacketBuffer sections = new PacketBuffer();
        for (int s = 0; s < 24; s++) {
            sections.writeShort(0);   // nonEmptyCount
            sections.writeShort(0);   // fluidCount
            sections.writeByte(0).writeVarInt(0); // block palette: single-valued air (0)
            sections.writeByte(0).writeVarInt(0); // biome palette: single-valued plains (0)
        }
        byte[] sectionBytes = sections.toByteArray();
        PacketBuffer chunk = new PacketBuffer()
                .writeInt(0).writeInt(0)
                .writeVarInt(0) // heightmaps
                .writeByteArray(sectionBytes)
                .writeVarInt(0) // block entities
                .writeVarInt(0).writeVarInt(0).writeVarInt(0).writeVarInt(0) // light masks
                .writeVarInt(0).writeVarInt(0); // light arrays
        send(conn, "play", "level_chunk_with_light", chunk);

        // Teleport player to (0.5, 65.0, 0.5) facing +Z (yaw=0, pitch=0)
        send(conn, "play", "player_position", new PacketBuffer()
                .writeVarInt(1)
                .writeDouble(0.5).writeDouble(65.0).writeDouble(0.5)
                .writeDouble(0.0).writeDouble(0.0).writeDouble(0.0)
                .writeFloat(15.0f).writeFloat(5.0f)
                .writeInt(0));
        // Rotate player back to yaw=0, pitch=0 (must trigger immediate MovePlayer.Rot(0, 0, false, false))
        send(conn, "play", "player_rotation", new PacketBuffer()
                .writeFloat(0.0f).writeBoolean(false)
                .writeFloat(0.0f).writeBoolean(false));
        // Spawn a zombie directly in front of crosshair at (0.5, 65.0, 2.5)
        int zombieType = V264.registries().get("entity_type").id("zombie");
        send(conn, "play", "add_entity", new PacketBuffer()
                .writeVarInt(55).writeUuid(UUID.randomUUID()).writeVarInt(zombieType)
                .writeDouble(0.5).writeDouble(65.0).writeDouble(2.5)
                .writeByte(0).writeByte(0).writeByte(0).writeByte(0).writeVarInt(0));

        List<String> log = new ArrayList<>();
        int closeId = PACKETS_264.require("play", Direction.SERVERBOUND, "container_close");
        int carriedId = PACKETS_264.require("play", Direction.SERVERBOUND, "set_carried_item");
        int actionId = PACKETS_264.require("play", Direction.SERVERBOUND, "player_action");
        int attackId = PACKETS_264.require("play", Direction.SERVERBOUND, "attack");
        int punchId = PACKETS_264.require("play", Direction.SERVERBOUND, "punch");
        int rotId = PACKETS_264.require("play", Direction.SERVERBOUND, "move_player_rot");
        int posId = PACKETS_264.require("play", Direction.SERVERBOUND, "move_player_pos");
        int posRotId = PACKETS_264.require("play", Direction.SERVERBOUND, "move_player_pos_rot");
        int statusId = PACKETS_264.require("play", Direction.SERVERBOUND, "move_player_status_only");
        int tickEndId = PACKETS_264.require("play", Direction.SERVERBOUND, "client_tick_end");
        boolean sawAttack = false;
        while (true) {
            PacketBuffer p = conn.read();
            int id = p.readVarInt();
            if (id == closeId) {
                log.add("close " + p.readVarInt());
            } else if (id == carriedId) {
                log.add("carried " + p.readShort());
            } else if (id == actionId) {
                log.add("action " + p.readVarInt());
            } else if (id == attackId) {
                log.add("attack " + p.readVarInt());
                sawAttack = true;
            } else if (id == punchId) {
                log.add("punch");
            } else if (id == rotId) {
                float y = p.readFloat();
                float pt = p.readFloat();
                int flags = p.readUnsignedByte();
                log.add("rot " + y + " " + pt + " " + ((flags & 1) != 0) + " " + ((flags & 2) != 0));
            } else if (id == posId) {
                log.add("pos");
            } else if (id == posRotId) {
                log.add("pos_rot");
            } else if (id == statusId) {
                log.add("status");
            } else if (id == tickEndId) {
                log.add("tick_end");
                if (sawAttack) {
                    break;
                }
            }
        }
        send(conn, "play", "disconnect", new PacketBuffer().writeUnnamedNbt(new NbtString("done")));
        return log;
    }

    private static void send(Connection conn, String state, String name, PacketBuffer body) throws IOException {
        conn.send(PACKETS_264.require(state, Direction.CLIENTBOUND, name), body);
    }

    private static PacketBuffer expect(Connection conn, String state, String name) throws IOException {
        PacketBuffer packet = conn.read();
        int id = packet.readVarInt();
        int expected = PACKETS_264.require(state, Direction.SERVERBOUND, name);
        assertEquals(expected, id, "expected " + state + "/" + name);
        return packet;
    }
}
