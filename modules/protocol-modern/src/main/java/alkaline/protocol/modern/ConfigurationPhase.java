package alkaline.protocol.modern;

import alkaline.game.data.nbt.Nbt;
import alkaline.game.net.Connection;
import alkaline.game.net.PacketBuffer;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * The configuration phase (ported from 26.3 {@code ClientConfigurationPacketListenerImpl} and
 * {@code ClientCommonPacketListenerImpl}): the server sends its registries, tags and enabled features, may ask
 * about resource packs, cookies and its code of conduct, and ends the phase with Finish Configuration, which the
 * client echoes to enter play. Keep-alives and pings are answered as they arrive.
 *
 * <p>Runs on whichever thread owns the connection's reads: the connecting thread at join, the session's reader
 * thread when the server reconfigures mid-play (26.x Start Configuration, used by proxies to switch servers).
 */
final class ConfigurationPhase {
    private static final int MAX_LIST = 1 << 20;

    private final Connection connection;
    private final PacketIds ids;
    private final ServerRegistries registries;
    private final ServerPolicy policy;
    private final Map<String, byte[]> cookies;
    private final boolean v778;
    private String brand;
    private Set<String> features = Set.of();

    ConfigurationPhase(Connection connection, PacketIds ids, ServerRegistries registries, ServerPolicy policy,
                       Map<String, byte[]> cookies) {
        this(connection, ids, registries, policy, cookies, false);
    }

    ConfigurationPhase(Connection connection, PacketIds ids, ServerRegistries registries, ServerPolicy policy,
                       Map<String, byte[]> cookies, boolean v778) {
        this.connection = connection;
        this.ids = ids;
        this.registries = registries;
        this.policy = policy;
        this.cookies = cookies;
        this.v778 = v778;
    }

    /** The server's brand ({@code minecraft:brand}), or null if it sent none. */
    String brand() {
        return brand;
    }

    /** Enabled feature flags, {@code minecraft:} omitted. */
    Set<String> features() {
        return features;
    }

    /**
     * Runs the phase to its end. On the first configuration the client announces its brand and options first,
     * as vanilla does right after acknowledging the login.
     */
    void run(boolean first, ClientOptions options) throws IOException {
        if (first) {
            connection.send(ids.configCustomPayloadOut, new PacketBuffer().writeString("minecraft:brand")
                    .writeString("alkaline"));
            PacketBuffer information = new PacketBuffer();
            options.write(information);
            connection.send(ids.configClientInformation, information);
        }
        registries.clear();
        while (true) {
            PacketBuffer packet = connection.read();
            int id = packet.readVarInt();
            if (id == ids.configFinish) {
                connection.send(ids.configFinishOut, null);
                return;
            }
            handle(id, packet);
        }
    }

    private void handle(int id, PacketBuffer packet) throws IOException {
        if (id == ids.configKeepAlive) {
            connection.send(ids.configKeepAliveOut, new PacketBuffer().writeLong(packet.readLong()));
        } else if (id == ids.configPing) {
            connection.send(ids.configPong, new PacketBuffer().writeInt(packet.readInt()));
        } else if (id == ids.configRegistryData) {
            readRegistry(packet);
        } else if (id == ids.configUpdateTags) {
            readTags(packet, registries);
        } else if (id == ids.configEnabledFeatures) {
            int count = count(packet);
            Set<String> flags = new LinkedHashSet<>();
            for (int index = 0; index < count; index++) {
                flags.add(ServerRegistries.shorten(packet.readString()));
            }
            features = Set.copyOf(flags);
        } else if (id == ids.configSelectKnownPacks) {
            // Claim no packs: the server then sends every registry entry's data (see ServerRegistries).
            connection.send(ids.configSelectKnownPacksOut, new PacketBuffer().writeVarInt(0));
        } else if (id == ids.configCustomPayload) {
            String channel = packet.readString();
            if (channel.equals("minecraft:brand")) {
                brand = packet.readString();
            }
        } else if (id == ids.configDisconnect) {
            throw new ModernLogin.RefusedException(Text.plain(packet.readUnnamedNbt()));
        } else if (id == ids.configCodeOfConduct && id >= 0) {
            if (!policy.acceptCodeOfConduct(packet.readString())) {
                throw new ModernLogin.RefusedException("Declined the server's code of conduct.");
            }
            connection.send(ids.configAcceptCodeOfConduct, null);
        } else if (id == ids.configResourcePackPush && id >= 0) {
            answerResourcePack(connection, ids.configResourcePackOut, packet, policy);
        } else if (id == ids.configResourcePackPop && id >= 0) {
            policy.resourcePackPop(packet.readBoolean() ? packet.readUuid() : null);
        } else if (id == ids.configCookieRequest && id >= 0) {
            ModernLogin.answerCookie(connection, ids.configCookieResponse, packet.readString(), cookies);
        } else if (id == ids.configStoreCookie && id >= 0) {
            storeCookie(packet, cookies);
        } else if (id == ids.configTransfer && id >= 0) {
            String host = packet.readString();
            int port = packet.readVarInt();
            if (v778) {
                skipTransferProperties(packet);
            }
            throw new ModernLogin.TransferException(host, port, cookies);
        }
        // Everything else (reset chat, server links, dialogs, report details, post effects, pack removal) has no
        // effect on the connection; a UI may pick them up once it exists.
    }

    private void readRegistry(PacketBuffer packet) throws IOException {
        String registry = ServerRegistries.shorten(packet.readString());
        int count = count(packet);
        List<ServerRegistries.Entry> entries = new ArrayList<>(count);
        for (int index = 0; index < count; index++) {
            String name = ServerRegistries.shorten(packet.readString());
            Nbt data = packet.readBoolean() ? packet.readUnnamedNbt() : null;
            entries.add(new ServerRegistries.Entry(name, data));
        }
        registries.put(registry, entries);
    }

    /** Update Tags (configuration and play): registry to tag name to entry ids. */
    static void readTags(PacketBuffer packet, ServerRegistries registries) throws IOException {
        int registryCount = count(packet);
        for (int r = 0; r < registryCount; r++) {
            String registry = ServerRegistries.shorten(packet.readString());
            int tagCount = count(packet);
            Map<String, int[]> tags = new HashMap<>(tagCount * 2);
            for (int t = 0; t < tagCount; t++) {
                String tag = ServerRegistries.shorten(packet.readString());
                int[] entries = new int[count(packet)];
                for (int e = 0; e < entries.length; e++) {
                    entries[e] = packet.readVarInt();
                }
                tags.put(tag, entries);
            }
            registries.putTags(registry, tags);
        }
    }

    static void answerResourcePack(Connection connection, int responseId, PacketBuffer packet, ServerPolicy policy)
            throws IOException {
        UUID id = packet.readUuid();
        String url = packet.readString();
        String hash = packet.readString();
        boolean required = packet.readBoolean();
        String prompt = packet.readBoolean() ? Text.plain(packet.readUnnamedNbt()) : null;
        ServerPolicy.PackAnswer answer = policy.resourcePack(id, url, hash, required, prompt);
        connection.send(responseId, new PacketBuffer().writeUuid(id).writeVarInt(answer.ordinal()));
    }

    static void storeCookie(PacketBuffer packet, Map<String, byte[]> cookies) throws IOException {
        String key = packet.readString();
        byte[] payload = packet.readByteArray(5120);
        synchronized (cookies) {
            cookies.put(key, payload);
        }
    }

    /** 26.4 ClientboundTransferPacket appends a String->String properties map. */
    static void skipTransferProperties(PacketBuffer packet) throws IOException {
        int entries = count(packet);
        for (int i = 0; i < entries; i++) {
            packet.readString();
            packet.readString();
        }
    }

    /** A list length, bounded so a hostile count fails before anything is allocated for it. */
    static int count(PacketBuffer packet) throws IOException {
        int count = packet.readVarInt();
        if (count < 0 || count > MAX_LIST || count > packet.remaining()) {
            throw new IOException("List length " + count + " out of range.");
        }
        return count;
    }
}
