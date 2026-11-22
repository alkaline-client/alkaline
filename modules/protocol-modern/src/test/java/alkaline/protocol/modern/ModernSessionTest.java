package alkaline.protocol.modern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import alkaline.game.data.nbt.NbtCompound;
import alkaline.game.data.nbt.NbtString;
import alkaline.game.net.Connection;
import alkaline.game.net.PacketBuffer;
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
 * A full join against a scripted 26.3 server on loopback: handshake, login with compression, configuration
 * (registries, tags, known packs, keep-alive, code of conduct), then play (login, a chunk batch, a teleport,
 * block updates, chat, disconnect). Packet ids on both sides come from the version store, so this also checks
 * that the codec asks for the packets the store's 26.3 table names.
 */
@Timeout(20)
class ModernSessionTest {
    private static final VersionData VERSION = VersionData.load("26.3");
    private static final PacketTable PACKETS = VERSION.packets();

    @Test
    void joinsPlaysAndLeaves() throws Exception {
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
                    "localhost", "Tester", null, null, ServerPolicy.ACCEPT_CODE_OF_CONDUCT,
                    ClientOptions.defaults(8))) {
                assertEquals("Tester", session.profile().name());
                assertEquals("vanilla", session.brand());
                assertEquals(java.util.Set.of("vanilla"), session.features());
                assertEquals(4, session.registries().size("worldgen/biome"));
                assertEquals("forest", session.registries().name("worldgen/biome", 3));
                assertEquals(1, session.registries().tags("block").get("mineable/pickaxe")[0]);
                long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
                while (System.nanoTime() < end && !(lastIs(seen, ModernSession.Disconnected.class))) {
                    session.drainEvents(event -> {
                        seen.add(event);
                        if (event instanceof ModernSession.Teleport teleport) {
                            try {
                                session.acceptTeleport(teleport.id(), teleport.x(), teleport.y(), teleport.z(),
                                        teleport.yaw(), teleport.pitch());
                                session.sendPositionRotation(teleport.x(), teleport.y(), teleport.z(),
                                        teleport.yaw(), teleport.pitch(), true, false);
                                session.sendPlayerLoaded();
                                session.sendTickEnd();
                            } catch (IOException failure) {
                                throw new java.io.UncheckedIOException(failure);
                            }
                        }
                    });
                    Thread.sleep(5);
                }
                ModernWorld world = session.world();
                assertEquals(-64, world.minY());
                assertEquals(384, world.height());
                assertEquals(1, world.loadedColumns(), seen::toString);
                assertEquals(1, world.state(0, 0, 0));
                assertEquals(10, world.state(1, 0, 1));
                assertEquals(11, world.state(2, 3, 4));
                assertEquals(15, world.skyLight(3, 3, 3));
                assertEquals(3, world.biome(0, 0, 0));
            }
            List<String> received = server.get(10, TimeUnit.SECONDS);
            assertEquals(List.of("intention 777 2", "hello Tester", "login_acknowledged", "brand alkaline",
                    "client_information 8", "select_known_packs 0", "keep_alive 42", "accept_code_of_conduct",
                    "finish_configuration", "chunk_batch_received", "accept_teleportation 1 0.5 1.0 0.5",
                    "move_player_pos_rot", "player_loaded", "client_tick_end"), received);
        }
        ModernSession.JoinGame join = seen.stream()
                .filter(ModernSession.JoinGame.class::isInstance).map(ModernSession.JoinGame.class::cast).findFirst().orElseThrow();
        assertEquals(7, join.entityId());
        assertEquals("overworld", join.dimension());
        assertEquals(-64, join.type().minY());
        assertEquals(1, join.gameMode());
        assertEquals(-1, join.previousGameMode());
        ModernSession.SystemChat chat = seen.stream()
                .filter(ModernSession.SystemChat.class::isInstance).map(ModernSession.SystemChat.class::cast).findFirst().orElseThrow();
        assertEquals("hello world", chat.text());
        ModernSession.Disconnected gone = assertInstanceOf(ModernSession.Disconnected.class, seen.getLast());
        assertEquals("bye", gone.reason());
        assertTrue(seen.contains(new ModernSession.ChunkLoaded(0, 0)));
        assertTrue(seen.contains(new ModernSession.BlockChanged(2, 3, 4, 11)));
        ModernSession.Equipment equipment = seen.stream().filter(ModernSession.Equipment.class::isInstance)
                .map(ModernSession.Equipment.class::cast).findFirst().orElseThrow(() -> new AssertionError(seen.toString()));
        assertEquals(9, equipment.entityId());
        org.junit.jupiter.api.Assertions.assertArrayEquals(new int[] {5, 0}, equipment.slots());
        assertTrue(seen.contains(new ModernSession.Swing(9, 1, 2, 6)));
        assertTrue(seen.contains(new ModernSession.Animate(9, 1)));
        assertTrue(seen.contains(new ModernSession.HurtAnimation(9, 45f)));
        assertTrue(seen.contains(new ModernSession.EntityEvent(9, 3)));
        ModernSession.Damage damage = seen.stream().filter(ModernSession.Damage.class::isInstance)
                .map(ModernSession.Damage.class::cast).findFirst().orElseThrow();
        assertEquals(3, damage.damageType());
        assertEquals(7, damage.causeId());
        assertEquals(-1, damage.directId());
        org.junit.jupiter.api.Assertions.assertArrayEquals(new double[] {1, 2, 3}, damage.position());
    }

    private static boolean lastIs(List<ModernSession.Event> seen, Class<?> type) {
        return !seen.isEmpty() && type.isInstance(seen.getLast());
    }

    /** The server's side of the script; returns what the client sent, one line per packet. */
    private static List<String> serve(Connection connection) throws IOException {
        List<String> log = new ArrayList<>();
        PacketBuffer intention = expect(connection, "handshake", "intention");
        log.add("intention " + intention.readVarInt() + " " + skipHostAndPort(intention).readVarInt());
        PacketBuffer hello = expect(connection, "login", "hello");
        log.add("hello " + hello.readString());
        send(connection, "login", "login_compression", new PacketBuffer().writeVarInt(64));
        connection.compression(64);
        send(connection, "login", "login_finished", new PacketBuffer().writeUuid(UUID.randomUUID())
                .writeString("Tester").writeVarInt(0));
        expect(connection, "login", "login_acknowledged");
        log.add("login_acknowledged");

        PacketBuffer brand = expect(connection, "configuration", "custom_payload");
        brand.readString();
        log.add("brand " + brand.readString());
        PacketBuffer information = expect(connection, "configuration", "client_information");
        information.readString();
        log.add("client_information " + information.readByte());
        send(connection, "configuration", "custom_payload", new PacketBuffer().writeString("minecraft:brand")
                .writeString("vanilla"));
        send(connection, "configuration", "select_known_packs", new PacketBuffer().writeVarInt(1)
                .writeString("minecraft").writeString("core").writeString("26.3"));
        log.add("select_known_packs " + expect(connection, "configuration", "select_known_packs").readVarInt());
        NbtCompound overworld = new NbtCompound();
        overworld.putInt("min_y", -64);
        overworld.putInt("height", 384);
        send(connection, "configuration", "registry_data", new PacketBuffer().writeString("minecraft:dimension_type")
                .writeVarInt(1).writeString("minecraft:overworld").writeBoolean(true).writeUnnamedNbt(overworld));
        send(connection, "configuration", "registry_data", new PacketBuffer().writeString("minecraft:worldgen/biome")
                .writeVarInt(4).writeString("minecraft:plains").writeBoolean(true).writeUnnamedNbt(new NbtCompound())
                .writeString("minecraft:the_void").writeBoolean(false).writeString("minecraft:desert")
                .writeBoolean(false).writeString("minecraft:forest").writeBoolean(false));
        send(connection, "configuration", "update_tags", new PacketBuffer().writeVarInt(1)
                .writeString("minecraft:block").writeVarInt(1).writeString("minecraft:mineable/pickaxe")
                .writeVarInt(1).writeVarInt(1));
        send(connection, "configuration", "update_enabled_features", new PacketBuffer().writeVarInt(1)
                .writeString("minecraft:vanilla"));
        send(connection, "configuration", "keep_alive", new PacketBuffer().writeLong(42));
        log.add("keep_alive " + expect(connection, "configuration", "keep_alive").readLong());
        send(connection, "configuration", "code_of_conduct", new PacketBuffer().writeString("Be nice."));
        expect(connection, "configuration", "accept_code_of_conduct");
        log.add("accept_code_of_conduct");
        send(connection, "configuration", "finish_configuration", null);
        expect(connection, "configuration", "finish_configuration");
        log.add("finish_configuration");

        PacketBuffer login = new PacketBuffer().writeInt(7).writeBoolean(false)
                .writeVarInt(1).writeString("minecraft:overworld")
                .writeVarInt(20).writeVarInt(8).writeVarInt(6)
                .writeBoolean(false).writeBoolean(true).writeBoolean(false)
                .writeVarInt(0).writeString("minecraft:overworld").writeLong(12345L)
                .writeVarInt(1).writeVarInt(0).writeBoolean(false).writeBoolean(true).writeBoolean(false)
                .writeVarInt(0).writeVarInt(63)
                .writeBoolean(false).writeBoolean(false);
        send(connection, "play", "login", login);
        send(connection, "play", "chunk_batch_start", null);
        PacketBuffer chunk = new PacketBuffer().writeInt(0).writeInt(0);
        ChunkDecoderTest.chunk(chunk);
        send(connection, "play", "level_chunk_with_light", chunk);
        send(connection, "play", "chunk_batch_finished", new PacketBuffer().writeVarInt(1));
        PacketBuffer received = expect(connection, "play", "chunk_batch_received");
        if (received.readFloat() > 0) {
            log.add("chunk_batch_received");
        }
        send(connection, "play", "player_position", new PacketBuffer().writeVarInt(1)
                .writeDouble(0.5).writeDouble(1).writeDouble(0.5).writeDouble(0).writeDouble(0).writeDouble(0)
                .writeFloat(90).writeFloat(0).writeInt(0));
        PacketBuffer accept = expect(connection, "play", "accept_teleportation");
        log.add("accept_teleportation " + accept.readVarInt() + " " + accept.readDouble() + " " + accept.readDouble()
                + " " + accept.readDouble());
        expect(connection, "play", "move_player_pos_rot");
        log.add("move_player_pos_rot");
        expect(connection, "play", "player_loaded");
        log.add("player_loaded");
        expect(connection, "play", "client_tick_end");
        log.add("client_tick_end");
        send(connection, "play", "block_update", new PacketBuffer().writeLong(position(1, 0, 1)).writeVarInt(10));
        long section = 0L << 42 | 0L << 20 | 0L;  // section (0, 0, 0)
        send(connection, "play", "section_blocks_update", new PacketBuffer().writeLong(section).writeVarInt(1)
                .writeVarLong(11L << 12 | 2 << 8 | 4 << 4 | 3));
        NbtCompound text = new NbtCompound();
        text.putString("text", "hello ");
        alkaline.game.data.nbt.NbtList extra = new alkaline.game.data.nbt.NbtList();
        extra.add(new NbtString("world"));
        text.put("extra", extra);
        send(connection, "play", "system_chat", new PacketBuffer().writeUnnamedNbt(text).writeBoolean(false));
        // Combat visuals of entity 9: two cleared slots (head with the continue bit, then main hand), a swing,
        // a critical hit, a hurt tilt, a damage event from entity 7 with a position, and a death.
        send(connection, "play", "set_equipment", new PacketBuffer().writeVarInt(9).writeByte(5 | 0x80).writeVarInt(0)
                .writeByte(0).writeVarInt(0));
        send(connection, "play", "swing_animation", new PacketBuffer().writeVarInt(9).writeVarInt(1).writeVarInt(2)
                .writeVarInt(6));
        send(connection, "play", "animate", new PacketBuffer().writeVarInt(9).writeByte(1));
        send(connection, "play", "hurt_animation", new PacketBuffer().writeVarInt(9).writeFloat(45f));
        send(connection, "play", "damage_event", new PacketBuffer().writeVarInt(9).writeVarInt(3).writeVarInt(8)
                .writeVarInt(0).writeBoolean(true).writeDouble(1).writeDouble(2).writeDouble(3));
        send(connection, "play", "entity_event", new PacketBuffer().writeInt(9).writeByte(3));
        send(connection, "play", "keep_alive", new PacketBuffer().writeLong(7));
        assertEquals(7, expect(connection, "play", "keep_alive").readLong());
        send(connection, "play", "disconnect", new PacketBuffer().writeUnnamedNbt(new NbtString("bye")));
        return log;
    }

    private static long position(int x, int y, int z) {
        return ((long) x & 0x3FFFFFF) << 38 | ((long) z & 0x3FFFFFF) << 12 | (y & 0xFFF);
    }

    private static PacketBuffer skipHostAndPort(PacketBuffer intention) throws IOException {
        intention.readString();
        intention.readUnsignedShort();
        return intention;
    }

    private static void send(Connection connection, String state, String name, PacketBuffer body)
            throws IOException {
        connection.send(PACKETS.require(state, Direction.CLIENTBOUND, name), body);
    }

    private static PacketBuffer expect(Connection connection, String state, String name) throws IOException {
        PacketBuffer packet = connection.read();
        int id = packet.readVarInt();
        String actual = PACKETS.name(state, Direction.SERVERBOUND, id);
        assertEquals(name, actual, "packet " + id + " in " + state);
        return packet;
    }

    @Test
    void positionsUseTheModernPacking() {
        long packed = position(-30_000_000 + 5, -64, 29_999_999);
        assertEquals(-30_000_000 + 5, ModernSession.blockX(packed));
        assertEquals(-64, ModernSession.blockY(packed));
        assertEquals(29_999_999, ModernSession.blockZ(packed));
    }
}
