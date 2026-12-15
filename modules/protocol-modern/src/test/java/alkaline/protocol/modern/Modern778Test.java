package alkaline.protocol.modern;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import alkaline.game.data.nbt.NbtCompound;
import alkaline.game.data.nbt.NbtString;
import alkaline.game.net.Connection;
import alkaline.game.net.PacketBuffer;
import alkaline.version.BlockTable;
import alkaline.version.PacketTable;
import alkaline.version.PacketTable.Direction;
import alkaline.version.Registries;
import alkaline.version.VersionData;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.security.spec.NamedParameterSpec;
import java.security.spec.X509EncodedKeySpec;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import javax.crypto.Cipher;
import javax.crypto.KDF;
import javax.crypto.KeyAgreement;
import javax.crypto.Mac;
import javax.crypto.SecretKey;
import javax.crypto.spec.HKDFParameterSpec;
import javax.crypto.spec.IvParameterSpec;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** Protocol 778 (modern) crypto, entity delta, play packet, and default tool speed tests. */
@Timeout(20)
class Modern778Test {
    private static final VersionData VERSION = VersionData.load("26.4");
    private static final PacketTable PACKETS = VERSION.packets();

    @Test
    void xdhKeyDerivationMatchesServerSideAndBase32HexFormat() throws Exception {
        KeyPairGenerator kpg = KeyPairGenerator.getInstance("XDH");
        kpg.initialize(NamedParameterSpec.X25519, new SecureRandom());
        KeyPair serverPair = kpg.generateKeyPair();
        KeyPair clientPair = kpg.generateKeyPair();
        long salt = 0x1122334455667788L;

        ModernLogin.KeyExchangeResult client = ModernLogin.deriveXdhKeys(
                778, salt, true, "server-1", serverPair.getPublic(), "Tester", clientPair);
        assertEquals(32, client.integrityDigest().length);
        assertEquals(40, client.authDigest().length());  // 25 bytes = 40 base32-hex chars
        assertEquals(16, client.inboundStreamKey().getEncoded().length);
        assertEquals(16, client.outboundStreamKey().getEncoded().length);

        // Verify server derives identical keys & digests using client's public key
        KeyAgreement agreement = KeyAgreement.getInstance("XDH");
        agreement.init(serverPair.getPrivate(), NamedParameterSpec.X25519);
        agreement.doPhase(KeyFactory.getInstance("XDH")
                .generatePublic(new X509EncodedKeySpec(client.clientPublicKeyEncoded())), true);
        byte[] shared = agreement.generateSecret();
        byte[] hkdfSalt = new byte[24];
        long[] longs = {3195254534265565831L, 8302438179253405948L, 6794457759077931664L};
        for (int idx = 0; idx < 3; idx++) {
            long v = longs[idx];
            for (int b = 0; b < 8; b++) {
                hkdfSalt[idx * 8 + b] = (byte) (v >> (56 - b * 8));
            }
        }
        byte[] saltBytes = new byte[8];
        for (int b = 0; b < 8; b++) {
            saltBytes[b] = (byte) (salt >> (56 - b * 8));
        }
        HKDFParameterSpec.Builder extract = HKDFParameterSpec.ofExtract()
                .addIKM(shared).addSalt(saltBytes).addSalt(hkdfSalt);
        KDF hkdf = KDF.getInstance("HKDF-SHA256");
        SecretKey serverToClient = hkdf.deriveKey("AES",
                extract.thenExpand("a_to_b;a=server-1;b=Tester;protocol=778".getBytes(StandardCharsets.UTF_8), 16));
        SecretKey clientToServer = hkdf.deriveKey("AES",
                extract.thenExpand("b_to_a;a=server-1;b=Tester;protocol=778".getBytes(StandardCharsets.UTF_8), 16));
        assertArrayEquals(client.inboundStreamKey().getEncoded(), serverToClient.getEncoded());
        assertArrayEquals(client.outboundStreamKey().getEncoded(), clientToServer.getEncoded());

        SecretKey authKey = hkdf.deriveKey("HmacSHA256",
                extract.thenExpand("authenticate;a=server-1;b=Tester".getBytes(StandardCharsets.UTF_8), 32));
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(authKey);
        mac.update(serverPair.getPublic().getEncoded());
        mac.update((byte) '+');
        mac.update(client.clientPublicKeyEncoded());
        assertEquals(client.authDigest(), ModernLogin.base32Hex(mac.doFinal(), 25));
    }

    @Test
    void entities778DecodeSteppedStartImmediatelyYHeadRotAndTicksFrozen() throws IOException {
        Registries.Registry types = VERSION.registries().get("entity_type");
        int playerType = types.id("player");
        int zombieType = types.id("zombie");
        ModernEntities entities = new ModernEntities(VERSION.entities(), playerType);

        // Add zombie at (0, 64, 0)
        PacketBuffer addBuf = PacketBuffer.wrap(new PacketBuffer().writeVarInt(42).writeUuid(UUID.randomUUID())
                .writeVarInt(zombieType).writeDouble(0).writeDouble(64).writeDouble(0)
                .writeByte(0).writeByte(0).writeByte(0).writeByte(0).writeVarInt(0).toByteArray());
        ModernEntities.readAdd(addBuf).applyTo(entities);

        // 778 MoveEntityPos: properties varint FIRST, then VecDelta$Stepped.startImmediately, then steps
        PacketBuffer moveBuf = PacketBuffer.wrap(new PacketBuffer().writeVarInt(42)
                .writeVarInt(1 << 1 | 1) // 1 step + onGround=true
                .writeBoolean(true) // startImmediately = true
                .writeVarInt(1).writeShort(4096).writeShort(0).writeShort(0).toByteArray());
        ModernEntities.readMove(moveBuf, true, false, true).applyTo(entities);
        assertEquals(0, moveBuf.remaining());

        // 778 EntityPositionSync: stepped PositionPath (kind=1) has startImmediately after steps, plus float yHeadRot
        PacketBuffer syncBuf = PacketBuffer.wrap(new PacketBuffer().writeVarInt(42)
                .writeVarInt(1).writeVarInt(1)
                .writeDouble(100).writeDouble(70).writeDouble(-10).writeVarInt(0)
                .writeBoolean(true) // PositionPath$Stepped.startImmediately
                .writeFloat(90f).writeFloat(15f)
                .writeFloat(45f) // yHeadRot
                .writeBoolean(false) // onGround
                .toByteArray());
        ModernEntities.readPositionSync(syncBuf, true).applyTo(entities);
        assertEquals(0, syncBuf.remaining());
        ModernEntities.Entity zombie = entities.get(42);
        assertEquals(100.0, zombie.x());
        assertEquals(45.0f, zombie.headYaw());
        assertEquals(false, zombie.onGround());

        // Synched entity data index 7 -> ticksFrozen (DATA_INT = serializer 1)
        PacketBuffer dataBuf = PacketBuffer.wrap(new PacketBuffer().writeVarInt(42)
                .writeByte(7).writeVarInt(1).writeVarInt(95)
                .writeByte(0xFF)
                .toByteArray());
        ModernEntities.readData(dataBuf).applyTo(entities);
        assertEquals(0, dataBuf.remaining());
        assertEquals(95, zombie.ticksFrozen());
    }

    @Test
    void diggingUsesItemTableDefaultToolSpeeds() {
        ServerRegistries registries = new ServerRegistries();
        int stoneBlockId = VERSION.registries().get("block").id("stone");
        registries.putTags("block", java.util.Map.of("mineable/pickaxe", new int[]{stoneBlockId}));
        ModernDigging digging = new ModernDigging(VERSION, registries);
        BlockTable blocks = VERSION.blocks();
        int stoneState = blocks.defaultState(stoneBlockId);
        int pickId = VERSION.registries().get("item").id("diamond_pickaxe");
        ModernItemStack pickaxe = new ModernItemStack(pickId, 1, ModernItemStack.Patch.EMPTY);
        ModernAttributes attrs = new ModernAttributes();
        ModernMovement movement = new ModernMovement(VERSION, registries,
                new ModernWorld(-4, 24, blocks));

        float handSpeed = digging.destroyProgressPerTick(stoneState, null, attrs, movement);
        float pickSpeed = digging.destroyProgressPerTick(stoneState, pickaxe, attrs, movement);
        // Stone hardness is 1.5; hand without REQUIRES_TOOL is 1/100/1.5, diamond pick (8.0) on correct block is 8/30/1.5
        assertTrue(pickSpeed > handSpeed * 10f, "pick=" + pickSpeed + " hand=" + handSpeed);
    }

    @Test
    void session778LoginCryptoOptionsAndPlayPacketsOnLoopback() throws Exception {
        List<ModernSession.Event> seen = new ArrayList<>();
        try (ServerSocket listener = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            CompletableFuture<Void> server = CompletableFuture.runAsync(() -> {
                try (Connection connection = Connection.wrap(listener.accept())) {
                    serve778(connection);
                } catch (Exception failure) {
                    throw new RuntimeException(failure);
                }
            });
            try (ModernSession session = ModernSession.connect(VERSION, "127.0.0.1", listener.getLocalPort(),
                    "localhost", "Tester", null, null, ServerPolicy.ACCEPT_CODE_OF_CONDUCT,
                    ClientOptions.defaults(8))) {
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
                while (System.nanoTime() < deadline && (seen.isEmpty() || !(seen.getLast() instanceof ModernSession.Disconnected))) {
                    session.drainEvents(seen::add);
                    Thread.sleep(5);
                }
            }
            server.get(5, TimeUnit.SECONDS);
        }
        ModernSession.Knockback kb = seen.stream().filter(ModernSession.Knockback.class::isInstance)
                .map(ModernSession.Knockback.class::cast).findFirst().orElse(null);
        assertNotNull(kb, "expected Knockback from playAddEntityMotion; seen=" + seen);
        assertTrue(kb.y() > 0.4);

        ModernSession.Exploded exploded = seen.stream().filter(ModernSession.Exploded.class::isInstance)
                .map(ModernSession.Exploded.class::cast).findFirst().orElse(null);
        assertNotNull(exploded, "expected Exploded event");
        assertEquals(3.0f, exploded.radius());
        assertEquals(false, exploded.playSound());
    }

    private static void serve778(Connection connection) throws Exception {
        expect(connection, "handshake", "intention");
        PacketBuffer hello = expect(connection, "login", "hello");
        String username = hello.readString();

        KeyPairGenerator kpg = KeyPairGenerator.getInstance("XDH");
        kpg.initialize(NamedParameterSpec.X25519, new SecureRandom());
        KeyPair serverPair = kpg.generateKeyPair();
        long salt = 123456789L;
        String serverId = "test778";
        send(connection, "login", "key", new PacketBuffer()
                .writeLong(salt).writeString(serverId)
                .writeByteArray(serverPair.getPublic().getEncoded())
                .writeBoolean(false));

        PacketBuffer keyOut = expect(connection, "login", "key");
        byte[] clientPubBytes = keyOut.readByteArray(128);
        byte[] clientDigest = new byte[32];
        for (int i = 0; i < 32; i++) {
            clientDigest[i] = keyOut.readByte();
        }
        PublicKey clientPub = KeyFactory.getInstance("XDH").generatePublic(new X509EncodedKeySpec(clientPubBytes));
        KeyAgreement agreement = KeyAgreement.getInstance("XDH");
        agreement.init(serverPair.getPrivate(), NamedParameterSpec.X25519);
        agreement.doPhase(clientPub, true);
        byte[] shared = agreement.generateSecret();
        byte[] hkdfSalt = new byte[24];
        long[] longs = {3195254534265565831L, 8302438179253405948L, 6794457759077931664L};
        for (int idx = 0; idx < 3; idx++) {
            for (int b = 0; b < 8; b++) {
                hkdfSalt[idx * 8 + b] = (byte) (longs[idx] >> (56 - b * 8));
            }
        }
        byte[] saltBytes = new byte[8];
        for (int b = 0; b < 8; b++) {
            saltBytes[b] = (byte) (salt >> (56 - b * 8));
        }
        HKDFParameterSpec.Builder extract = HKDFParameterSpec.ofExtract()
                .addIKM(shared).addSalt(saltBytes).addSalt(hkdfSalt);
        KDF hkdf = KDF.getInstance("HKDF-SHA256");
        String params = "a=" + serverId + ";b=" + username + ";protocol=778";
        SecretKey s2c = hkdf.deriveKey("AES", extract.thenExpand(("a_to_b;" + params).getBytes(StandardCharsets.UTF_8), 16));
        SecretKey c2s = hkdf.deriveKey("AES", extract.thenExpand(("b_to_a;" + params).getBytes(StandardCharsets.UTF_8), 16));
        Random ivRandom = new Random(Arrays.hashCode(clientDigest));
        byte[] s2cIv = new byte[16];
        byte[] c2sIv = new byte[16];
        ivRandom.nextBytes(s2cIv);
        ivRandom.nextBytes(c2sIv);

        send(connection, "login", "setup_compression", new PacketBuffer().writeVarInt(64));
        // Enable encryption (bit 0) via apply_options: server sends plain, then enables server->client encrypt
        // so server receives plain options_applied FIRST, then enables client->server decrypt.
        send(connection, "login", "apply_options", new PacketBuffer().writeByte(1));
        Cipher serverEnc = Cipher.getInstance("AES/CFB8/NoPadding");
        serverEnc.init(Cipher.ENCRYPT_MODE, s2c, new IvParameterSpec(s2cIv));
        connection.encryptOutbound(serverEnc);
        expect(connection, "login", "options_applied");
        Cipher serverDec = Cipher.getInstance("AES/CFB8/NoPadding");
        serverDec.init(Cipher.DECRYPT_MODE, c2s, new IvParameterSpec(c2sIv));
        connection.encryptInbound(serverDec);

        // Send login_finished enabling compression (bit 1): server sends uncompressed, enables outbound
        // compression, receives uncompressed login_acknowledged FIRST, then enables inbound compression.
        send(connection, "login", "login_finished", new PacketBuffer()
                .writeUuid(UUID.randomUUID()).writeString(username).writeVarInt(0)
                .writeUuid(UUID.randomUUID()).writeByte(2));
        connection.outboundCompression(64);
        expect(connection, "login", "login_acknowledged");
        connection.inboundCompression(64);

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

        // Play login (entity id = 7, 26.4 CommonPlayerSpawnInfo drops hashed seed and isDebug)
        PacketBuffer login = new PacketBuffer().writeInt(7).writeBoolean(false)
                .writeVarInt(1).writeString("minecraft:overworld")
                .writeVarInt(20).writeVarInt(8).writeVarInt(6)
                .writeBoolean(false).writeBoolean(true).writeBoolean(false)
                .writeVarInt(0).writeString("minecraft:overworld")
                .writeVarInt(0).writeVarInt(0).writeBoolean(false).writeBoolean(false)
                .writeVarInt(0).writeVarInt(63)
                .writeBoolean(false).writeBoolean(false);
        send(connection, "play", "login", login);

        PacketBuffer motion = new PacketBuffer().writeVarInt(7);
        ModernSession.writeLpVec3(motion, 0.0, 0.5, 0.0);
        send(connection, "play", "add_entity_motion", motion);

        // ClientboundExplodePacket (778): optional particle=false, optional sound=false, 0 blockParticles
        send(connection, "play", "explode", new PacketBuffer()
                .writeDouble(0).writeDouble(64).writeDouble(0)
                .writeFloat(3.0f).writeInt(0)
                .writeBoolean(false)  // empty Optional<ParticleOptions>
                .writeBoolean(false)  // empty Optional<Holder<SoundEvent>>
                .writeVarInt(0));     // empty weighted blockParticles

        send(connection, "play", "disconnect", new PacketBuffer().writeUnnamedNbt(new NbtString("done")));
    }

    @Test
    void fluids778DistinguishSourceFlowingAndFallingWaterAndLava() {
        var blocks = VERSION.blocks();
        ModernFluids fluids = new ModernFluids(blocks);
        int waterId = -1;
        int lavaId = -1;
        for (int id = 0; id < blocks.count(); id++) {
            if (blocks.known(id) && "water".equals(blocks.name(id))) {
                waterId = id;
            } else if (blocks.known(id) && "lava".equals(blocks.name(id))) {
                lavaId = id;
            }
        }
        assertTrue(waterId >= 0 && lavaId >= 0);
        int waterSource = blocks.state(waterId, 0);
        int waterFlowing = blocks.state(waterId, 3);
        int waterFalling = blocks.state(waterId, 8);
        int lavaSource = blocks.state(lavaId, 0);
        int lavaFalling = blocks.state(lavaId, 8);

        assertEquals(ModernFluids.WATER, fluids.kind(waterSource));
        assertEquals(ModernFluids.WATER, fluids.kind(waterFlowing));
        assertEquals(ModernFluids.WATER, fluids.kind(waterFalling));
        assertEquals(ModernFluids.LAVA, fluids.kind(lavaSource));
        assertEquals(ModernFluids.LAVA, fluids.kind(lavaFalling));
        assertEquals(8.0F / 9.0F, fluids.ownHeight(waterSource), 1e-6f);
        assertEquals(5.0F / 9.0F, fluids.ownHeight(waterFlowing), 1e-6f);
        assertEquals(8.0F / 9.0F, fluids.ownHeight(waterFalling), 1e-6f);

        // Source under a sturdy ceiling has camera height 1.0; falling water does not.
        ModernWorld world = new ModernWorld(0, 2, blocks);
        ChunkColumn column = new ChunkColumn(0, 0, 0, 2);
        int stoneState = blocks.defaultState(1);
        column.setState(0, 5, 0, waterSource);
        column.setState(0, 6, 0, stoneState);
        column.setState(1, 5, 0, waterFalling);
        column.setState(1, 6, 0, stoneState);
        world.put(column);
        assertEquals(1.0F, fluids.heightForCamera(world, 0, 5, 0, waterSource), 1e-6f);
        assertEquals(8.0F / 9.0F, fluids.heightForCamera(world, 1, 5, 0, waterFalling), 1e-6f);
    }

    @Test
    void particles778ReadBubbleColumnUpAndCurrentDownOptions() throws IOException {
        ItemCodec items = new ItemCodec(VERSION);
        ModernEffects effects = new ModernEffects(VERSION, items);
        var registry = VERSION.registries().get("particle_type");

        int bubbleId = registry.id("bubble_column_up");
        int currentId = registry.id("current_down");
        assertTrue(bubbleId >= 0 && currentId >= 0);

        PacketBuffer bubbleBuf = new PacketBuffer()
                .writeVarInt(bubbleId).writeFloat(0.5F)
                .writeBoolean(false).writeBoolean(false)
                .writeDouble(1.0).writeDouble(2.0).writeDouble(3.0)
                .writeFloat(0f).writeFloat(0f).writeFloat(0f)
                .writeFloat(0f).writeFloat(0f).writeFloat(0f)
                .writeVarInt(1).writeVarInt(0);
        ModernSession.Particles bubble = effects.readParticles(bubbleBuf);
        assertEquals("bubble_column_up", bubble.particle());
        assertEquals(new ModernEffects.BubbleColumnUp(0.5F), bubble.options());

        PacketBuffer currentBuf = new PacketBuffer()
                .writeVarInt(currentId).writeFloat(0.75F)
                .writeBoolean(false).writeBoolean(false)
                .writeDouble(4.0).writeDouble(5.0).writeDouble(6.0)
                .writeFloat(0f).writeFloat(0f).writeFloat(0f)
                .writeFloat(0f).writeFloat(0f).writeFloat(0f)
                .writeVarInt(1).writeVarInt(0);
        ModernSession.Particles current = effects.readParticles(currentBuf);
        assertEquals("current_down", current.particle());
        assertEquals(new ModernEffects.CurrentDown(0.75F), current.options());
    }

    @Test
    void itemCodec778ReadsUpdatedConsumableAndTooltipDisplay() throws IOException {
        ItemCodec codec = new ItemCodec(VERSION);
        var components = VERSION.registries().get("data_component_type");
        int tooltipId = components.id("tooltip_display");
        int consumableId = components.id("consumable");
        assertTrue(tooltipId >= 0 && consumableId >= 0);

        PacketBuffer buf = new PacketBuffer()
                .writeVarInt(1)   // stack count
                .writeVarInt(1)   // item id
                .writeVarInt(2)   // added count
                .writeVarInt(0)   // removed count
                // tooltip_display (778): splitLines, hideTooltip, hidden list
                .writeVarInt(tooltipId).writeBoolean(true).writeBoolean(true).writeVarInt(0)
                // consumable (778): seconds, animation, Optional<SoundEvent> (false = absent), hasParticles, effects
                .writeVarInt(consumableId).writeFloat(1.6F).writeVarInt(1).writeBoolean(false)
                .writeBoolean(true).writeVarInt(0);
        ModernItemStack stack = codec.readStack(buf);
        assertEquals(0, buf.remaining());
        assertTrue(stack.hideTooltip());
        assertEquals(32, stack.consumableTicks());
        assertEquals(1, stack.consumableAnimation());
    }

    @Test
    void chunkDecoder778ReadsPerBlock16x16x16Biomes() throws IOException {
        ChunkDecoder decoder = new ChunkDecoder(0, 1, VERSION.blocks().stateCount(), 64, true);
        // 1-bit linear biome container: 4096 entries -> 64 longs (64 entries per long)
        PacketBuffer section = new PacketBuffer();
        section.writeShort(0).writeShort(0);
        section.writeByte(0).writeVarInt(0); // uniform air states
        section.writeByte(1).writeVarInt(2).writeVarInt(3).writeVarInt(7); // 1-bit biome palette: [3, 7]
        for (int i = 0; i < 64; i++) {
            section.writeLong(i == 0 ? 0b10L : 0L); // entry 1 -> biome 7, rest -> biome 3
        }
        byte[] sectionBytes = section.copyRemaining();

        PacketBuffer chunkPacket = new PacketBuffer()
                .writeInt(2).writeInt(-3)
                .writeVarInt(0) // heightmaps
                .writeVarInt(sectionBytes.length).writeBytes(sectionBytes)
                .writeVarInt(0) // block entities
                .writeVarInt(0).writeVarInt(0).writeVarInt(0).writeVarInt(0) // light bitsets
                .writeVarInt(0).writeVarInt(0); // light layers
        ChunkColumn col = decoder.readChunk(chunkPacket);
        assertEquals(3, col.biome(0, 0, 0));
        assertEquals(7, col.biome(1, 0, 0));
        assertEquals(3, col.biome(2, 0, 0));
    }

    @Test
    void entityDataReadsHealthAbsorptionAndItemStackPastIndex7() throws IOException {
        ItemCodec items = new ItemCodec(VERSION);
        ModernEffects effects = new ModernEffects(VERSION, items);
        PacketBuffer buf = new PacketBuffer()
                .writeVarInt(42)
                .writeByte(0).writeVarInt(0).writeByte(0x08)               // shared flags: sprinting
                .writeByte(8).writeVarInt(7).writeVarInt(3).writeVarInt(5) // ItemEntity item stack (count=3, item=5)
                .writeVarInt(0).writeVarInt(0)
                .writeByte(9).writeVarInt(3).writeFloat(14.5F)             // LivingEntity health
                .writeByte(17).writeVarInt(3).writeFloat(4.0F)             // Player absorption
                .writeByte(0xFF);
        ModernEntities.Data data = ModernEntities.readData(buf, items, effects);
        assertEquals(42, data.id());
        assertEquals(0x08, data.flags());
        assertEquals(14.5F, data.health(), 1e-6f);
        assertEquals(4.0F, data.absorption(), 1e-6f);
        assertEquals(5, data.itemStack().item());
        assertEquals(3, data.itemStack().count());
    }

    private static void send(Connection connection, String state, String name, PacketBuffer body) throws IOException {
        int id = PACKETS.id(state, Direction.CLIENTBOUND, name);
        assertTrue(id >= 0, "Missing clientbound " + state + "/" + name);
        connection.send(id, body);
    }

    private static PacketBuffer expect(Connection connection, String state, String name) throws IOException {
        PacketBuffer packet = connection.read();
        int id = packet.readVarInt();
        int expected = PACKETS.id(state, Direction.SERVERBOUND, name);
        assertEquals(expected, id, "Expected " + state + "/" + name + " (" + expected + "), got " + id);
        return packet;
    }
}
