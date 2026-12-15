package alkaline.protocol.modern;

import alkaline.game.net.Connection;
import alkaline.game.net.Login;
import alkaline.game.net.PacketBuffer;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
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
import java.util.Map;
import java.util.Objects;
import java.util.Random;
import java.util.UUID;
import javax.crypto.Cipher;
import javax.crypto.KDF;
import javax.crypto.KeyAgreement;
import javax.crypto.Mac;
import javax.crypto.SecretKey;
import javax.crypto.spec.HKDFParameterSpec;
import javax.crypto.spec.IvParameterSpec;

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
    private static final int XDH_DIGEST_BYTES = 32;
    private static final byte DIGEST_SEPARATOR = '+';
    private static final byte[] HKDF_SALT = concatLongs(
            3195254534265565831L, 8302438179253405948L, 6794457759077931664L);
    private static final String BASE32_HEX = "0123456789ABCDEFGHIJKLMNOPQRSTUV";

    record KeyExchangeResult(byte[] clientPublicKeyEncoded, byte[] integrityDigest, String authDigest,
                             SecretKey inboundStreamKey, SecretKey outboundStreamKey,
                             IvParameterSpec inboundIv, IvParameterSpec outboundIv) {
    }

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
        private final transient Map<String, byte[]> cookies;

        public TransferException(String host, int port) {
            this(host, port, Map.of());
        }

        public TransferException(String host, int port, Map<String, byte[]> cookies) {
            super("Transferred to " + host + ":" + port);
            this.host = host;
            this.port = port;
            this.cookies = copyCookies(cookies);
        }

        public String host() {
            return host;
        }

        public int port() {
            return port;
        }

        public Map<String, byte[]> cookies() {
            return cookies;
        }

        private static Map<String, byte[]> copyCookies(Map<String, byte[]> source) {
            if (source == null || source.isEmpty()) {
                return Map.of();
            }
            Map<String, byte[]> copy = new java.util.HashMap<>();
            synchronized (source) {
                for (Map.Entry<String, byte[]> entry : source.entrySet()) {
                    copy.put(entry.getKey(), entry.getValue() == null ? null : entry.getValue().clone());
                }
            }
            return Map.copyOf(copy);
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
        SecretKey inboundKey = null;
        SecretKey outboundKey = null;
        IvParameterSpec inboundIv = null;
        IvParameterSpec outboundIv = null;
        int pendingCompression = -1;
        while (true) {
            PacketBuffer packet = connection.read();
            int packetId = packet.readVarInt();
            if (packetId == ids.loginDisconnect) {
                throw new RefusedException(Text.plainJson(packet.readString()));
            } else if (packetId == ids.loginHello && ids.loginHello >= 0) {
                encrypt(connection, ids, packet, session);
            } else if (packetId == ids.loginKeyIn && ids.loginKeyIn >= 0) {
                KeyExchangeResult exchange = exchangeXdhKeys(protocol, username, packet, session);
                inboundKey = exchange.inboundStreamKey();
                outboundKey = exchange.outboundStreamKey();
                inboundIv = exchange.inboundIv();
                outboundIv = exchange.outboundIv();
                connection.send(ids.loginKey, new PacketBuffer()
                        .writeByteArray(exchange.clientPublicKeyEncoded())
                        .writeBytes(exchange.integrityDigest()));
            } else if (packetId == ids.loginCompression && ids.loginCompression >= 0) {
                connection.compression(packet.readVarInt());
            } else if (packetId == ids.loginSetupCompression && ids.loginSetupCompression >= 0) {
                pendingCompression = packet.readVarInt();
            } else if (packetId == ids.loginApplyOptions && ids.loginApplyOptions >= 0) {
                byte options = packet.readByte();
                applyOptions(connection, options, ids.loginOptionsApplied,
                        inboundKey, outboundKey, inboundIv, outboundIv, pendingCompression);
                if ((options & 1) != 0) {
                    inboundKey = null;
                    outboundKey = null;
                    inboundIv = null;
                    outboundIv = null;
                }
            } else if (packetId == ids.loginFinished) {
                Profile profile = readProfile(packet);
                if (ids.loginApplyOptions >= 0) {
                    packet.readUuid();  // sessionId
                    byte options = packet.readByte();
                    applyOptions(connection, options, ids.loginAcknowledged,
                            inboundKey, outboundKey, inboundIv, outboundIv, pendingCompression);
                } else {
                    connection.send(ids.loginAcknowledged, null);
                }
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

    /**
     * Protocol 778 {@code ClientboundKeyPacket} ({@code SessionKeyExchange}): X25519 ECDH + HKDF-SHA256 +
     * HMAC-SHA256 integrity/auth digests + seeded IV pair.
     */
    private static KeyExchangeResult exchangeXdhKeys(int protocol, String username, PacketBuffer request,
                                                     Login.SessionJoin session) throws IOException {
        long salt = request.readLong();
        String serverId = request.readString();
        if (serverId.length() > 20) {
            throw new IOException("Server id too long: " + serverId.length());
        }
        byte[] serverKeyBytes = request.readByteArray(128);
        boolean authenticate = request.readBoolean();
        if (authenticate && session == null) {
            throw new IOException("This server is in online mode; sign in with a Microsoft account to join.");
        }
        try {
            PublicKey serverKey = KeyFactory.getInstance("XDH")
                    .generatePublic(new X509EncodedKeySpec(serverKeyBytes));
            if (!(serverKey.getParams() instanceof NamedParameterSpec curve)
                    || !NamedParameterSpec.X25519.getName().equals(curve.getName())) {
                throw new IOException("Server key uses unsupported curve parameters.");
            }
            KeyPairGenerator kpg = KeyPairGenerator.getInstance("XDH");
            kpg.initialize(NamedParameterSpec.X25519, new SecureRandom());
            KeyPair clientPair = kpg.generateKeyPair();
            KeyExchangeResult result = deriveXdhKeys(
                    protocol, salt, authenticate, serverId, serverKey, username, clientPair);
            if (authenticate) {
                session.join(result.authDigest());
            }
            return result;
        } catch (GeneralSecurityException failure) {
            throw new IOException("Could not set up XDH encryption: " + failure.getMessage(), failure);
        }
    }

    static KeyExchangeResult deriveXdhKeys(int protocol, long salt, boolean authenticate, String serverId,
                                           PublicKey serverKey, String username, KeyPair clientPair)
            throws GeneralSecurityException {
        KeyAgreement agreement = KeyAgreement.getInstance("XDH");
        agreement.init(clientPair.getPrivate(), NamedParameterSpec.X25519);
        agreement.doPhase(serverKey, true);
        byte[] sharedSecret = agreement.generateSecret();

        byte[] serverKeyEncoded = serverKey.getEncoded();
        byte[] clientKeyEncoded = clientPair.getPublic().getEncoded();
        // Server is side A, client is side B (SessionKeyExchange.DEFAULT_SERVER_SIDE / DEFAULT_CLIENT_SIDE).
        String connectionParams = "a=" + serverId + ";b=" + username + ";protocol=" + protocol;
        String authParams = "a=" + serverId + ";b=" + username;

        KDF hkdf = KDF.getInstance("HKDF-SHA256");
        HKDFParameterSpec.Builder extract = HKDFParameterSpec.ofExtract()
                .addIKM(sharedSecret)
                .addSalt(longBytes(salt))
                .addSalt(HKDF_SALT);
        SecretKey streamAToB = hkdf.deriveKey("AES",
                extract.thenExpand(("a_to_b;" + connectionParams).getBytes(StandardCharsets.UTF_8), 16));
        SecretKey streamBToA = hkdf.deriveKey("AES",
                extract.thenExpand(("b_to_a;" + connectionParams).getBytes(StandardCharsets.UTF_8), 16));
        SecretKey authKey = hkdf.deriveKey("HmacSHA256",
                extract.thenExpand(("authenticate;" + authParams).getBytes(StandardCharsets.UTF_8), XDH_DIGEST_BYTES));
        SecretKey integrityKey = hkdf.deriveKey("HmacSHA256",
                extract.thenExpand(("verify;" + authParams).getBytes(StandardCharsets.UTF_8), XDH_DIGEST_BYTES));

        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(integrityKey);
        mac.update(intBytes(protocol));
        mac.update(DIGEST_SEPARATOR);
        mac.update(longBytes(salt));
        mac.update(DIGEST_SEPARATOR);
        mac.update((byte) (authenticate ? 1 : 2));
        mac.update(DIGEST_SEPARATOR);
        mac.update(serverId.getBytes(StandardCharsets.UTF_8));
        mac.update(DIGEST_SEPARATOR);
        mac.update(serverKeyEncoded);
        mac.update(DIGEST_SEPARATOR);
        mac.update(username.getBytes(StandardCharsets.UTF_8));
        mac.update(DIGEST_SEPARATOR);
        mac.update(clientKeyEncoded);
        byte[] integrityDigest = mac.doFinal();

        mac.init(authKey);
        mac.update(serverKeyEncoded);
        mac.update(DIGEST_SEPARATOR);
        mac.update(clientKeyEncoded);
        String authDigest = base32Hex(mac.doFinal(), 25);

        Random ivRandom = new Random(Arrays.hashCode(integrityDigest));
        byte[] serverToClientIv = new byte[16];
        byte[] clientToServerIv = new byte[16];
        ivRandom.nextBytes(serverToClientIv);
        ivRandom.nextBytes(clientToServerIv);

        return new KeyExchangeResult(
                clientKeyEncoded, integrityDigest, authDigest,
                streamAToB, streamBToA,
                new IvParameterSpec(serverToClientIv), new IvParameterSpec(clientToServerIv));
    }

    private static void applyOptions(Connection connection, byte options, int ackPacketId,
                                     SecretKey inboundKey, SecretKey outboundKey,
                                     IvParameterSpec inboundIv, IvParameterSpec outboundIv,
                                     int compressionThreshold) throws IOException {
        boolean encryption = (options & 1) != 0;
        boolean compression = (options & 2) != 0;
        if (encryption) {
            if (inboundKey == null || inboundIv == null) {
                throw new IOException("Server enabled encryption before key exchange.");
            }
            connection.encryptInbound(streamCipher(Cipher.DECRYPT_MODE, inboundKey, inboundIv));
        }
        if (compression) {
            connection.inboundCompression(compressionThreshold);
        }
        connection.send(ackPacketId, null);
        if (encryption) {
            connection.encryptOutbound(streamCipher(Cipher.ENCRYPT_MODE, outboundKey, outboundIv));
        }
        if (compression) {
            connection.outboundCompression(compressionThreshold);
        }
    }

    private static Cipher streamCipher(int mode, SecretKey key, IvParameterSpec iv) throws IOException {
        try {
            Cipher cipher = Cipher.getInstance("AES/CFB8/NoPadding");
            cipher.init(mode, key, iv);
            return cipher;
        } catch (GeneralSecurityException failure) {
            throw new IOException("AES/CFB8 is unavailable: " + failure.getMessage(), failure);
        }
    }

    private static byte[] intBytes(int v) {
        return new byte[] {(byte) (v >> 24), (byte) (v >> 16), (byte) (v >> 8), (byte) v};
    }

    private static byte[] longBytes(long v) {
        return new byte[] {
                (byte) (v >> 56), (byte) (v >> 48), (byte) (v >> 40), (byte) (v >> 32),
                (byte) (v >> 24), (byte) (v >> 16), (byte) (v >> 8), (byte) v
        };
    }

    private static byte[] concatLongs(long a, long b, long c) {
        byte[] out = new byte[24];
        System.arraycopy(longBytes(a), 0, out, 0, 8);
        System.arraycopy(longBytes(b), 0, out, 8, 8);
        System.arraycopy(longBytes(c), 0, out, 16, 8);
        return out;
    }

    static String base32Hex(byte[] bytes, int count) {
        StringBuilder out = new StringBuilder((count * 8 + 4) / 5);
        int buffer = 0;
        int bits = 0;
        for (int i = 0; i < count; i++) {
            buffer = (buffer << 8) | (bytes[i] & 0xFF);
            bits += 8;
            while (bits >= 5) {
                bits -= 5;
                out.append(BASE32_HEX.charAt((buffer >>> bits) & 0x1F));
            }
        }
        if (bits > 0) {
            out.append(BASE32_HEX.charAt((buffer << (5 - bits)) & 0x1F));
        }
        return out.toString();
    }
}
