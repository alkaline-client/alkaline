package alkaline.protocol.modern;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.PrivateKey;
import java.security.Signature;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * The account's chat signing keys, as Mojang's {@code player/certificates} service issues them: an RSA key pair,
 * the public key's expiry and Mojang's signature over it. Signing chat is opt-in in Alkaline (decision 0030):
 * without these keys the client never sends a chat session, so its messages carry no signature a report could
 * cite.
 *
 * @param publicKey      X.509-encoded public key
 * @param keySignature   Mojang's signature of the public key ({@code publicKeySignatureV2})
 * @param refreshAfter   when to fetch a new pair
 */
public record ChatKeys(PrivateKey privateKey, byte[] publicKey, Instant expiresAt, byte[] keySignature,
                       Instant refreshAfter) {
    public ChatKeys {
        Objects.requireNonNull(privateKey, "privateKey");
        publicKey = publicKey.clone();
        keySignature = keySignature.clone();
    }

    public boolean expired(Instant now) {
        return !now.isBefore(expiresAt);
    }

    /**
     * Parses the certificates response (as authlib's {@code KeyPairResponse} reads it): {@code keyPair} with PEM
     * {@code privateKey} (PKCS#8 under an "RSA PRIVATE KEY" header, as Mojang sends it) and {@code publicKey}
     * (X.509 under "RSA PUBLIC KEY"), {@code publicKeySignatureV2} in Base64, ISO-8601 {@code expiresAt} and
     * {@code refreshedAfter}.
     */
    public static ChatKeys fromCertificates(Map<?, ?> response) throws GeneralSecurityException {
        if (!(response.get("keyPair") instanceof Map<?, ?> pair)
                || !(pair.get("privateKey") instanceof String privatePem)
                || !(pair.get("publicKey") instanceof String publicPem)
                || !(response.get("publicKeySignatureV2") instanceof String signature)
                || !(response.get("expiresAt") instanceof String expires)
                || !(response.get("refreshedAfter") instanceof String refresh)) {
            throw new GeneralSecurityException("The certificates response lacks a key pair or its signature.");
        }
        KeyFactory rsa = KeyFactory.getInstance("RSA");
        PrivateKey privateKey = rsa.generatePrivate(new PKCS8EncodedKeySpec(pem(privatePem, "RSA PRIVATE KEY")));
        byte[] publicKey = pem(publicPem, "RSA PUBLIC KEY");
        rsa.generatePublic(new X509EncodedKeySpec(publicKey));  // rejects a malformed key now, not at first chat
        return new ChatKeys(privateKey, publicKey, Instant.parse(expires), Base64.getDecoder().decode(signature),
                Instant.parse(refresh));
    }

    private static byte[] pem(String text, String label) throws GeneralSecurityException {
        String header = "-----BEGIN " + label + "-----";
        String footer = "-----END " + label + "-----";
        int start = text.indexOf(header);
        int end = text.indexOf(footer);
        if (start < 0 || end < start) {
            throw new GeneralSecurityException("Expected a PEM " + label + ".");
        }
        return Base64.getMimeDecoder().decode(text.substring(start + header.length(), end));
    }

    /**
     * Signs one chat message (26.3 {@code PlayerChatMessage.updateSignature} with {@code SignedMessageLink} and
     * {@code SignedMessageBody}): version 1, sender, session, link index, salt, timestamp in seconds, the
     * content's UTF-8 length and bytes, then the last-seen signatures with their count. SHA256withRSA.
     */
    byte[] sign(UUID sender, UUID session, int index, long salt, Instant time, String content,
                List<byte[]> lastSeen) throws GeneralSecurityException {
        Signature signer = Signature.getInstance("SHA256withRSA");
        signer.initSign(privateKey);
        signer.update(ints(1));
        signer.update(uuid(sender));
        signer.update(uuid(session));
        signer.update(ints(index));
        signer.update(longs(salt));
        signer.update(longs(time.getEpochSecond()));
        byte[] text = content.getBytes(StandardCharsets.UTF_8);
        signer.update(ints(text.length));
        signer.update(text);
        signer.update(ints(lastSeen.size()));
        for (byte[] seen : lastSeen) {
            signer.update(seen);
        }
        return signer.sign();
    }

    private static byte[] ints(int value) {
        return ByteBuffer.allocate(4).putInt(value).array();
    }

    private static byte[] longs(long value) {
        return ByteBuffer.allocate(8).putLong(value).array();
    }

    private static byte[] uuid(UUID value) {
        return ByteBuffer.allocate(16).putLong(value.getMostSignificantBits())
                .putLong(value.getLeastSignificantBits()).array();
    }
}
