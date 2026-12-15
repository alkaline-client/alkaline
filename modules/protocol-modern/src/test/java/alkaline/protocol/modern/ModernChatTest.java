package alkaline.protocol.modern;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.time.Instant;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class ModernChatTest {
    @Test
    void lastSeenUpdateAcknowledgesInOrder() {
        LastSeenTracker tracker = new LastSeenTracker();
        byte[] a = signature(1);
        byte[] b = signature(2);
        assertTrue(tracker.addPending(a));
        assertTrue(tracker.addPending(b));
        assertEquals(false, tracker.addPending(b));  // a repeat of the last one is ignored, as in vanilla
        LastSeenTracker.Update update = tracker.update();
        assertEquals(2, update.offset());
        // Slots are read from the tail: the 18 empty slots first, then a and b in bits 18 and 19.
        assertArrayEquals(new byte[] {0, 0, 0b1100}, update.acknowledged());
        int expected = 31 * (31 + Arrays.hashCode(a)) + Arrays.hashCode(b);
        assertEquals((byte) expected == 0 ? 1 : (byte) expected, update.checksum());
        assertEquals(0, tracker.update().offset());
    }

    @Test
    void signsVanillasByteOrder() throws GeneralSecurityException, IOException {
        KeyPair pair = KeyPairGenerator.getInstance("RSA").generateKeyPair();
        ChatKeys keys = new ChatKeys(pair.getPrivate(), pair.getPublic().getEncoded(), Instant.now().plusSeconds(60),
                new byte[] {1}, Instant.now());
        UUID sender = UUID.randomUUID();
        UUID session = UUID.randomUUID();
        Instant time = Instant.ofEpochSecond(1_800_000_000L, 123_000_000);
        byte[] seen = signature(7);
        byte[] signed = keys.sign(sender, session, 3, 42L, time, "héllo", List.of(seen));
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        DataOutputStream out = new DataOutputStream(bytes);
        out.writeInt(1);
        out.writeLong(sender.getMostSignificantBits());
        out.writeLong(sender.getLeastSignificantBits());
        out.writeLong(session.getMostSignificantBits());
        out.writeLong(session.getLeastSignificantBits());
        out.writeInt(3);
        out.writeLong(42L);
        out.writeLong(1_800_000_000L);
        byte[] text = "héllo".getBytes(StandardCharsets.UTF_8);
        out.writeInt(text.length);
        out.write(text);
        out.writeInt(1);
        out.write(seen);
        Signature verifier = Signature.getInstance("SHA256withRSA");
        verifier.initVerify(pair.getPublic());
        verifier.update(bytes.toByteArray());
        assertTrue(verifier.verify(signed));
    }

    @Test
    void parsesTheCertificatesResponse() throws GeneralSecurityException {
        KeyPair pair = KeyPairGenerator.getInstance("RSA").generateKeyPair();
        Base64.Encoder mime = Base64.getMimeEncoder(76, "\n".getBytes(StandardCharsets.UTF_8));
        Map<String, Object> response = Map.of(
                "keyPair", Map.of(
                        "privateKey", "-----BEGIN RSA PRIVATE KEY-----\n"
                                + mime.encodeToString(pair.getPrivate().getEncoded()) + "\n-----END RSA PRIVATE KEY-----\n",
                        "publicKey", "-----BEGIN RSA PUBLIC KEY-----\n"
                                + mime.encodeToString(pair.getPublic().getEncoded()) + "\n-----END RSA PUBLIC KEY-----\n"),
                "publicKeySignatureV2", Base64.getEncoder().encodeToString(new byte[] {9, 8, 7}),
                "expiresAt", "2026-11-12T10:00:00.123456Z",
                "refreshedAfter", "2026-11-12T02:00:00Z");
        ChatKeys keys = ChatKeys.fromCertificates(response);
        assertArrayEquals(pair.getPublic().getEncoded(), keys.publicKey());
        assertArrayEquals(new byte[] {9, 8, 7}, keys.keySignature());
        assertEquals(Instant.parse("2026-11-12T10:00:00.123456Z"), keys.expiresAt());
    }

    @Test
    void formatsVanillaChatTypes() {
        assertEquals("<Steve> hi", ModernChat.ChatFormat.format("chat.type.text", List.of("Steve", "hi")));
        assertEquals("* Steve waves", ModernChat.ChatFormat.format("chat.type.emote", List.of("Steve", "waves")));
    }

    private static byte[] signature(int seed) {
        byte[] bytes = new byte[256];
        Arrays.fill(bytes, (byte) seed);
        return bytes;
    }
}
