package alkaline.client.servers;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import alkaline.game.data.nbt.NbtIo;
import alkaline.game.data.nbt.NbtCompound;
import alkaline.game.data.nbt.NbtList;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.IntUnaryOperator;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ServerTest {
    @Test
    void parsesAddressesWithAndWithoutPorts() {
        assertEquals(new ServerAddress("play.example.net", 25565, false), ServerAddress.parse(" play.example.net "));
        assertEquals(new ServerAddress("127.0.0.1", 25570, true), ServerAddress.parse("127.0.0.1:25570"));
        assertEquals(new ServerAddress("::1", 25566, true), ServerAddress.parse("[::1]:25566"));
        assertEquals(new ServerAddress("::1", 25565, false), ServerAddress.parse("::1"));
        assertFalse(ServerAddress.isValid("host:notaport"));
        assertFalse(ServerAddress.isValid("host:70000"));
        assertFalse(ServerAddress.isValid(""));
    }

    @Test
    void parsesStatusWithChatComponentMotdAndFavicon() {
        String json = """
                {"version":{"name":"1.8.9","protocol":47},
                 "players":{"max":100,"online":7,"sample":[{"name":"Notch","id":"x"}]},
                 "description":{"text":"Hello ","color":"gold","extra":[{"text":"world","bold":true}]},
                 "favicon":"data:image/png;base64,iVBORw0KGgo="}
                """;
        ServerStatus status = ServerPinger.parseStatus(json, 42);
        assertTrue(status.online());
        assertTrue(status.compatible());
        assertEquals(7, status.playersOnline());
        assertEquals(100, status.playersMax());
        assertEquals(List.of("Notch"), status.sample());
        assertEquals("§r§6Hello §r§6§lworld", status.motd());
        assertNotNull(status.favicon());
        assertEquals((byte) 0x89, status.favicon()[0]);
    }

    @Test
    void plainStringMotdAndOtherProtocols() {
        ServerStatus status = ServerPinger.parseStatus(
                "{\"version\":{\"name\":\"1.20.4\",\"protocol\":765},\"description\":\"§aA §bB\"}", -1);
        assertEquals("§aA §bB", status.motd());
        assertFalse(status.compatible());
        assertTrue(ServerPinger.parseStatus(
                "{\"version\":{\"name\":\"26.3\",\"protocol\":777},\"description\":\"ok\"}", 10).compatible());
        assertTrue(ServerPinger.parseStatus(
                "{\"version\":{\"name\":\"modern\",\"protocol\":778},\"description\":\"ok\"}", 10).compatible());
    }

    @Test
    void varIntsRoundTrip() throws IOException {
        for (int value : new int[]{0, 1, 127, 128, 25565, Integer.MAX_VALUE, -1}) {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            ServerPinger.writeVarInt(new DataOutputStream(bytes), value);
            assertEquals(value, ServerPinger.readVarInt(new DataInputStream(new ByteArrayInputStream(bytes.toByteArray()))));
        }
    }

    @Test
    void importsVanillaServersOnceThenPersistsItsOwnList(@TempDir Path directory) throws IOException {
        NbtCompound root = new NbtCompound();
        NbtList list = new NbtList();
        NbtCompound server = new NbtCompound();
        server.putString("name", "Practice");
        server.putString("ip", "practice.example.net");
        list.add(server);
        root.put("servers", list);
        Path vanilla = directory.resolve("servers.dat");
        NbtIo.writeFile(root, vanilla);

        Path file = directory.resolve("alkaline").resolve("servers.json");
        try (ServerList servers = new ServerList(file, vanilla)) {
            assertEquals(List.of(new ServerEntry("Practice", "practice.example.net")), servers.servers());
            servers.add(new ServerEntry("", "lobby.example.net"));
            servers.move(new ServerEntry("", "lobby.example.net"), 1);
        }
        Files.delete(vanilla);
        try (ServerList reloaded = new ServerList(file, vanilla)) {
            assertArrayEquals(new ServerEntry[]{
                    new ServerEntry("Practice", "practice.example.net"),
                    new ServerEntry("lobby.example.net", "lobby.example.net")}, reloaded.servers().toArray());
        }
    }

    @Test
    void resourcePackChoicesImportFromVanillaAndPersist(@TempDir Path directory) throws IOException {
        NbtCompound root = new NbtCompound();
        NbtList list = new NbtList();
        String[] names = {"Ask", "Use", "Never"};
        for (int index = 0; index < names.length; index++) {
            NbtCompound server = new NbtCompound();
            server.putString("name", names[index]);
            server.putString("ip", names[index].toLowerCase() + ".example.net");
            if (index > 0) {
                server.putBoolean("acceptTextures", index == 1);
            }
            list.add(server);
        }
        root.put("servers", list);
        Path vanilla = directory.resolve("servers.dat");
        NbtIo.writeFile(root, vanilla);
        Path file = directory.resolve("servers.json");
        try (ServerList servers = new ServerList(file, vanilla)) {
            assertEquals(List.of(ServerEntry.Packs.PROMPT, ServerEntry.Packs.ENABLED, ServerEntry.Packs.DISABLED),
                    servers.servers().stream().map(ServerEntry::packs).toList());
            ServerEntry ask = servers.find(" ASK.example.net ");
            assertNotNull(ask);
            servers.replace(ask, ask.withPacks(ServerEntry.Packs.DISABLED));
        }
        Files.delete(vanilla);
        try (ServerList reloaded = new ServerList(file, vanilla)) {
            assertEquals(ServerEntry.Packs.DISABLED, reloaded.find("ask.example.net").packs());
            assertEquals(ServerEntry.Packs.ENABLED, reloaded.find("use.example.net").packs());
            assertEquals(null, reloaded.find("direct.example.net"));
        }
    }

    @Test
    void detectsModernProxyProtocolWithoutFallingBackTo18() throws Exception {
        AtomicInteger hits = new AtomicInteger();
        // Simulates XCord/BungeeCord + ViaVersion (e.g. play.mcark.cc): echoes 47 on 47, returns 777 on -1.
        try (FakeStatusServer server = new FakeStatusServer(proto -> {
            hits.incrementAndGet();
            return proto == 47 ? 47 : 777;
        })) {
            ServerPinger pinger = new ServerPinger();
            ServerStatus status = pinger.ping("127.0.0.1:" + server.port()).join();
            assertTrue(status.online());
            assertEquals(777, status.protocol());
            assertTrue(status.compatible());
            assertTrue(status.preview());
            assertEquals(1, hits.get());
            // detect() reuses the fresh online status instead of triggering rate limits on a second ping.
            ServerStatus detected = pinger.detect("127.0.0.1:" + server.port());
            assertEquals(777, detected.protocol());
            assertEquals(1, hits.get());
        }
    }

    @Test
    void keepsLegacy18ProxyOnProtocol47() throws Exception {
        AtomicInteger hits = new AtomicInteger();
        // Simulates 1.8-native proxy (e.g. Hypixel): returns 47 on -1, echoes modern protocols when asked directly.
        try (FakeStatusServer server = new FakeStatusServer(proto -> {
            hits.incrementAndGet();
            return proto == -1 ? 47 : proto;
        })) {
            ServerStatus status = ServerPinger.pingNow("127.0.0.1:" + server.port());
            assertTrue(status.online());
            assertEquals(47, status.protocol());
            assertTrue(status.compatible());
            assertFalse(status.preview());
            assertEquals(1, hits.get());
        }
    }

    @Test
    void probesModernProtocolsWhenViaVersionServerAdvertisesOlderNativeProtocol() throws Exception {
        // Simulates Paper 1.21.11 (775) + ViaVersion accepting 26.3 (777) but not 26.4 (778).
        try (FakeStatusServer server = new FakeStatusServer(proto -> proto == 777 ? 777 : 775)) {
            ServerStatus status = ServerPinger.pingNow("127.0.0.1:" + server.port());
            assertTrue(status.online());
            assertEquals(777, status.protocol());
            assertTrue(status.compatible());
            assertTrue(status.preview());
        }
    }

    private static final class FakeStatusServer implements AutoCloseable {
        private final ServerSocket socket;
        private final Thread worker;

        FakeStatusServer(IntUnaryOperator replyProtocol) throws IOException {
            this.socket = new ServerSocket(0, 8, InetAddress.getLoopbackAddress());
            this.worker = Thread.ofVirtual().start(() -> {
                while (!socket.isClosed()) {
                    try (Socket client = socket.accept()) {
                        DataInputStream in = new DataInputStream(client.getInputStream());
                        DataOutputStream out = new DataOutputStream(client.getOutputStream());
                        ServerPinger.readVarInt(in); // handshake length
                        ServerPinger.readVarInt(in); // packet id 0
                        int clientProtocol = ServerPinger.readVarInt(in);
                        int hostLen = ServerPinger.readVarInt(in);
                        in.readNBytes(hostLen);
                        in.readUnsignedShort();
                        ServerPinger.readVarInt(in); // next state
                        ServerPinger.readVarInt(in); // status req len
                        ServerPinger.readVarInt(in); // status req id
                        int advertised = replyProtocol.applyAsInt(clientProtocol);
                        String json = "{\"version\":{\"name\":\"Test\",\"protocol\":" + advertised
                                + "},\"description\":\"ok\"}";
                        byte[] utf = json.getBytes(StandardCharsets.UTF_8);
                        ByteArrayOutputStream resp = new ByteArrayOutputStream();
                        DataOutputStream body = new DataOutputStream(resp);
                        ServerPinger.writeVarInt(body, 0x00);
                        ServerPinger.writeVarInt(body, utf.length);
                        body.write(utf);
                        byte[] payload = resp.toByteArray();
                        ServerPinger.writeVarInt(out, payload.length);
                        out.write(payload);
                        out.flush();
                        // Answer ping packet if sent
                        int pingLen = ServerPinger.readVarInt(in);
                        byte[] pingData = in.readNBytes(pingLen);
                        ServerPinger.writeVarInt(out, pingData.length);
                        out.write(pingData);
                        out.flush();
                    } catch (IOException ignored) {
                    }
                }
            });
        }

        int port() {
            return socket.getLocalPort();
        }

        @Override
        public void close() throws IOException {
            socket.close();
            worker.interrupt();
        }
    }
}
