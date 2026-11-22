package alkaline.protocol.modern;

import alkaline.game.net.Connection;
import alkaline.game.net.Login;
import alkaline.game.net.PacketBuffer;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.security.spec.X509EncodedKeySpec;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import javax.crypto.Cipher;

/**
 * The modern family's handshake and login (ported from 26.3 {@code ClientHandshakePacketListenerImpl}): Intention
 * (next state login), Hello with name and profile id, then the server's Hello (encryption), compression, custom
 * queries and cookie requests, until Login Finished, which the client acknowledges to enter configuration.
 *
 * <p>Encryption follows protocol 47's (RSA-wrapped AES/CFB8 secret, the same server hash), except that the
 * server says whether to authenticate: a proxy may encrypt without asking for the session join.
 */
public final class ModernLogin {
    /** Vanilla's limits on the login packets' fields. */
    private static final int MAX_KEY = 512;
    private static final int MAX_CHALLENGE = 256;
    private static final int MAX_PROPERTIES = 16;

    /** A profile property (skin textures), with its Mojang signature when the server sent one. */
    public record Property(String name, String value, String signature) {
    }

    /** The profile the server assigned. */
    public record Profile(UUID uuid, String name, List<Property> properties) {
        public Profile {
            properties = List.copyOf(properties);
        }
    }

    /** The server ended the connection; {@code reason} is plain text. */
    public static final class RefusedException extends IOException {
        private static final long serialVersionUID = 1L;
        private final String reason;

        public RefusedException(String reason) {
            super("Disconnected: " + reason);
            this.reason = reason;
        }

        public String reason() {
            return reason;
        }
    }

    /** The server asked the client to connect to another server instead (26.x Transfer). */
    public static final class TransferException extends IOException {
        private static final long serialVersionUID = 1L;
        private final String host;
        private final int port;

        public TransferException(String host, int port) {
            super("Transferred to " + host + ":" + port);
            this.host = host;
            this.port = port;
        }

        public String host() {
            return host;
        }

        public int port() {
            return port;
        }
    }

    private ModernLogin() {
    }

    /**
     * Logs in on a fresh connection and acknowledges the login: on return the connection is in configuration.
     *
     * @param hostAsTyped the host the player typed (proxies route on it)
     * @param profileId   the account's profile id; null for an offline-mode name (servers derive that one)
     * @param session     records the join for online-mode servers; null to join offline-mode servers only
     * @param cookies     the session's cookie store, answered from on request
     */
    static Profile login(Connection connection, PacketIds ids, int protocol, String hostAsTyped, int port,
                         String username, UUID profileId, Login.SessionJoin session, Map<String, byte[]> cookies)
            throws IOException {
        Objects.requireNonNull(username, "username");
        UUID id = profileId != null ? profileId
                : UUID.nameUUIDFromBytes(("OfflinePlayer:" + username).getBytes(StandardCharsets.UTF_8));
        connection.send(ids.intention, new PacketBuffer().writeVarInt(protocol).writeString(hostAsTyped)
                .writeShort(port).writeVarInt(2));
        connection.send(ids.loginHelloOut, new PacketBuffer().writeString(username).writeUuid(id));
        while (true) {
            PacketBuffer packet = connection.read();
            int packetId = packet.readVarInt();
            if (packetId == ids.loginDisconnect) {
                throw new RefusedException(Text.plainJson(packet.readString()));
            } else if (packetId == ids.loginHello) {
                encrypt(connection, ids, packet, session);
            } else if (packetId == ids.loginCompression) {
                connection.compression(packet.readVarInt());
            } else if (packetId == ids.loginFinished) {
                Profile profile = readProfile(packet);
                connection.send(ids.loginAcknowledged, null);
                return profile;
            } else if (packetId == ids.loginCustomQuery) {
                // No login plugin channels: answer every query with "not understood", as vanilla does.
                int transaction = packet.readVarInt();
                connection.send(ids.loginCustomQueryAnswer, new PacketBuffer().writeVarInt(transaction)
                        .writeBoolean(false));
            } else if (packetId == ids.loginCookieRequest && ids.loginCookieRequest >= 0) {
                answerCookie(connection, ids.loginCookieResponse, packet.readString(), cookies);
            } else {
                throw new IOException("Unexpected login packet " + packetId);
            }
        }
    }

    static Profile readProfile(PacketBuffer packet) throws IOException {
        UUID uuid = packet.readUuid();
        String name = packet.readString();
        return new Profile(uuid, name, readProperties(packet));
    }

    /** ByteBufCodecs.GAME_PROFILE_PROPERTIES: a bounded list of name, value and optional signature. */
    static List<Property> readProperties(PacketBuffer packet) throws IOException {
        int count = packet.readVarInt();
        if (count < 0 || count > MAX_PROPERTIES) {
            throw new IOException("Profile has " + count + " properties.");
        }
        List<Property> properties = new ArrayList<>(count);
        for (int index = 0; index < count; index++) {
            String key = packet.readString();
            String value = packet.readString();
            String signature = packet.readBoolean() ? packet.readString() : null;
            properties.add(new Property(key, value, signature));
        }
        return properties;
    }

    /** Answers a cookie request from the session's store; an unknown key is answered with no payload. */
    static void answerCookie(Connection connection, int responseId, String key, Map<String, byte[]> cookies)
            throws IOException {
        byte[] payload;
        synchronized (cookies) {
            payload = cookies.get(key);
        }
        PacketBuffer out = new PacketBuffer().writeString(key).writeBoolean(payload != null);
        if (payload != null) {
            out.writeByteArray(payload);
        }
        connection.send(responseId, out);
    }

    private static void encrypt(Connection connection, PacketIds ids, PacketBuffer request,
                                Login.SessionJoin session) throws IOException {
        String serverId = request.readString();
        byte[] keyBytes = request.readByteArray(MAX_KEY);
        byte[] challenge = request.readByteArray(MAX_CHALLENGE);
        boolean authenticate = request.readBoolean();
        if (authenticate && session == null) {
            throw new IOException("This server is in online mode; sign in with a Microsoft account to join.");
        }
        try {
            PublicKey key = KeyFactory.getInstance("RSA").generatePublic(new X509EncodedKeySpec(keyBytes));
            byte[] secret = new byte[16];
            new SecureRandom().nextBytes(secret);
            if (authenticate) {
                session.join(Login.serverHash(serverId, secret, keyBytes));
            }
            Cipher rsa = Cipher.getInstance("RSA/ECB/PKCS1Padding");
            rsa.init(Cipher.ENCRYPT_MODE, key);
            byte[] encryptedSecret = rsa.doFinal(secret);
            rsa.init(Cipher.ENCRYPT_MODE, key);
            byte[] encryptedChallenge = rsa.doFinal(challenge);
            connection.send(ids.loginKey, new PacketBuffer().writeByteArray(encryptedSecret)
                    .writeByteArray(encryptedChallenge));
            connection.encrypt(secret);
        } catch (GeneralSecurityException failure) {
            throw new IOException("Could not set up encryption: " + failure.getMessage(), failure);
        }
    }
}
