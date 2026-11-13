package alkaline.protocol.modern;

import alkaline.game.data.nbt.Nbt;
import alkaline.game.data.nbt.NbtCompound;
import alkaline.game.data.nbt.NbtList;
import alkaline.game.data.nbt.NbtString;
import alkaline.game.net.Connection;
import alkaline.game.net.PacketBuffer;
import java.io.IOException;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 26.x chat with No Chat Reports behaviour (decision 0030), ported from 26.3 {@code ClientPacketListener}'s chat
 * paths, {@code ServerboundChatPacket}, {@code ClientboundPlayerChatPacket} and {@code SignedMessageChain}.
 *
 * <ul>
 *   <li>By default Alkaline never sends a chat session, so its messages go out unsigned: nothing it says can be
 *       cited in a chat report. Servers that do not enforce secure chat accept them as vanilla would.</li>
 *   <li>On a server that enforces secure chat, an unsigned message would only earn a red "missing profile key"
 *       notice, so Alkaline refuses it locally and says why; signing stays an explicit, per-session opt-in
 *       ({@link ModernSession#enableChatSigning}).</li>
 *   <li>Signatures on received messages are not verified (they are not shown, so there is nothing to vouch
 *       for), but they are acknowledged: the server validates acknowledgements even on unsigned messages and
 *       disconnects a client that leaves too many unacknowledged.</li>
 * </ul>
 */
final class ModernChat {
    /** A chat line: sender display name (null for disguised or system-like chat) and the text as shown. */
    record Line(UUID sender, String senderName, String text, boolean signed) {
    }

    private static final int SIGNATURE_BYTES = 256;
    private static final int MAX_MESSAGE = 256;
    /** Vanilla sends Chat Ack once more than this many signed messages are unacknowledged. */
    private static final int ACK_THRESHOLD = 64;

    private final Connection connection;
    private final PacketIds ids;
    private final ServerRegistries registries;
    private final LastSeenTracker lastSeen = new LastSeenTracker();
    private final SecureRandom random = new SecureRandom();
    private volatile boolean enforcesSecureChat;
    private ChatKeys keys;
    private UUID profile;
    private UUID session;
    private int nextIndex;

    ModernChat(Connection connection, PacketIds ids, ServerRegistries registries) {
        this.connection = connection;
        this.ids = ids;
        this.registries = registries;
    }

    void enforcesSecureChat(boolean enforces) {
        enforcesSecureChat = enforces;
    }

    boolean enforcesSecureChat() {
        return enforcesSecureChat;
    }

    synchronized boolean signing() {
        return keys != null;
    }

    /**
     * Starts signing: sends Chat Session Update with the account's public key, after which the server expects
     * every chat message to be signed. There is no way back within the session, as in vanilla.
     */
    synchronized void enableSigning(UUID profileId, ChatKeys chatKeys) throws IOException {
        if (chatKeys.expired(Instant.now())) {
            throw new IOException("The chat signing key has expired; fetch a new one.");
        }
        keys = chatKeys;
        profile = profileId;
        session = UUID.randomUUID();
        nextIndex = 0;
        connection.send(ids.playChatSessionUpdate, new PacketBuffer().writeUuid(session)
                .writeLong(chatKeys.expiresAt().toEpochMilli()).writeByteArray(chatKeys.publicKey())
                .writeByteArray(chatKeys.keySignature()));
    }

    /**
     * Sends a chat message. Returns null when sent, or why it was not: Alkaline refuses unsigned chat on
     * servers that enforce secure chat instead of letting the server reject it.
     */
    synchronized String send(String message) throws IOException {
        if (message.isEmpty() || message.length() > MAX_MESSAGE) {
            return "Chat messages are 1 to 256 characters.";
        }
        if (keys == null && enforcesSecureChat) {
            return "This server only accepts signed chat. Alkaline does not sign chat unless you turn signing on"
                    + " for this server; signed messages can be reported to Mojang.";
        }
        Instant now = Instant.now();
        long salt = random.nextLong();
        LastSeenTracker.Update update = lastSeen.update();
        byte[] signature = null;
        if (keys != null) {
            try {
                signature = keys.sign(profile, session, nextIndex++, salt, now, message, update.lastSeen());
            } catch (GeneralSecurityException failure) {
                throw new IOException("Could not sign the message: " + failure.getMessage(), failure);
            }
        }
        PacketBuffer out = new PacketBuffer().writeString(message).writeLong(now.toEpochMilli()).writeLong(salt)
                .writeBoolean(signature != null);
        if (signature != null) {
            out.writeBytes(signature);
        }
        out.writeVarInt(update.offset()).writeBytes(update.acknowledged()).writeByte(update.checksum());
        connection.send(ids.playChat, out);
        return null;
    }

    /** Player Chat, after the packet id: acknowledges a signature and renders the line. */
    Line readPlayerChat(PacketBuffer packet) throws IOException {
        packet.readVarInt();  // global index: vanilla checks the order; nothing here depends on it
        UUID sender = packet.readUuid();
        packet.readVarInt();  // the sender's link index
        byte[] signature = packet.readBoolean() ? packet.readBytes(SIGNATURE_BYTES) : null;
        String content = packet.readString();
        packet.readLong();  // timestamp
        packet.readLong();  // salt
        int seen = packet.readVarInt();
        if (seen < 0 || seen > LastSeenTracker.SIZE) {
            throw new IOException("Last-seen list of " + seen + " entries.");
        }
        for (int index = 0; index < seen; index++) {
            if (packet.readVarInt() == 0) {
                packet.skip(SIGNATURE_BYTES);  // a full signature rather than a cache reference
            }
        }
        Nbt unsigned = packet.readBoolean() ? packet.readUnnamedNbt() : null;
        if (packet.readVarInt() == 2) {
            packet.readByteArray(1 << 16);  // partial filter mask
        }
        Bound bound = readBound(packet);
        if (signature != null && lastSeen.addPending(signature) && lastSeen.offset() > ACK_THRESHOLD) {
            int offset = lastSeen.takeOffset();
            if (offset > 0) {
                connection.send(ids.playChatAck, new PacketBuffer().writeVarInt(offset));
            }
        }
        String body = unsigned != null ? Text.plain(unsigned) : content;
        return new Line(sender, bound.name, bound.render(body), signature != null);
    }

    /** Disguised Chat: a message with a chat type but no sender profile (the server's /say and the like). */
    Line readDisguisedChat(PacketBuffer packet) throws IOException {
        String body = Text.plain(packet.readUnnamedNbt());
        Bound bound = readBound(packet);
        return new Line(null, bound.name, bound.render(body), false);
    }

    /** {@code ChatType.Bound}: the chat type (registry reference or inline), sender name and optional target. */
    private record Bound(String translationKey, List<String> parameters, String name, String target) {
        String render(String content) {
            List<String> values = new ArrayList<>(parameters.size());
            for (String parameter : parameters) {
                values.add(switch (parameter) {
                    case "sender" -> name;
                    case "target" -> target == null ? "" : target;
                    default -> content;
                });
            }
            return ChatFormat.format(translationKey, values);
        }
    }

    private Bound readBound(PacketBuffer packet) throws IOException {
        int type = packet.readVarInt();
        String key;
        List<String> parameters;
        if (type == 0) {
            key = packet.readString();
            parameters = new ArrayList<>();
            int count = ConfigurationPhase.count(packet);
            for (int index = 0; index < count; index++) {
                parameters.add(switch (packet.readVarInt()) {
                    case 0 -> "sender";
                    case 1 -> "target";
                    default -> "content";
                });
            }
            packet.readUnnamedNbt();  // style
            packet.readString();      // narration decoration
            int narration = ConfigurationPhase.count(packet);
            for (int index = 0; index < narration; index++) {
                packet.readVarInt();
            }
            packet.readUnnamedNbt();
        } else {
            Decoration decoration = decoration(type - 1);
            key = decoration.key;
            parameters = decoration.parameters;
        }
        String name = Text.plain(packet.readUnnamedNbt());
        String target = packet.readBoolean() ? Text.plain(packet.readUnnamedNbt()) : null;
        return new Bound(key, parameters, name, target);
    }

    private record Decoration(String key, List<String> parameters) {
    }

    /** The chat decoration of a chat type the server synced in configuration. */
    private Decoration decoration(int id) {
        List<ServerRegistries.Entry> types = registries.entries("chat_type");
        if (id >= 0 && id < types.size() && types.get(id).data() instanceof NbtCompound data
                && data.get("chat") instanceof NbtCompound chat) {
            List<String> parameters = new ArrayList<>();
            if (chat.get("parameters") instanceof NbtList list) {
                for (int index = 0; index < list.size(); index++) {
                    if (list.get(index) instanceof NbtString parameter) {
                        parameters.add(parameter.value());
                    }
                }
            }
            return new Decoration(chat.getString("translation_key"), parameters);
        }
        return new Decoration("chat.type.text", List.of("sender", "content"));
    }

    /** English text of the chat decorations vanilla's chat types use, until the client has a language table. */
    static final class ChatFormat {
        private static final Map<String, String> PATTERNS = Map.of(
                "chat.type.text", "<%s> %s",
                "chat.type.emote", "* %s %s",
                "chat.type.announcement", "[%s] %s",
                "chat.type.team.text", "%s <%s> %s",
                "chat.type.team.sent", "-> %s <%s> %s",
                "commands.message.display.incoming", "%s whispers to you: %s",
                "commands.message.display.outgoing", "You whisper to %s: %s");

        private ChatFormat() {
        }

        static String format(String key, List<String> values) {
            String pattern = PATTERNS.get(key);
            if (pattern == null) {
                return String.join(" ", values);
            }
            StringBuilder out = new StringBuilder();
            int next = 0;
            for (int index = 0; index < pattern.length(); index++) {
                char c = pattern.charAt(index);
                if (c == '%' && index + 1 < pattern.length() && pattern.charAt(index + 1) == 's') {
                    out.append(next < values.size() ? values.get(next++) : "");
                    index++;
                } else {
                    out.append(c);
                }
            }
            return out.toString();
        }
    }
}
