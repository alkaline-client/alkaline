package alkaline.protocol.modern;

import alkaline.game.data.nbt.Nbt;
import alkaline.game.net.PacketBuffer;
import alkaline.version.Registries;
import alkaline.version.VersionData;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * Readers for the HUD-state play packets: tab list, scoreboard, teams and boss bars, ported from the 26.3
 * {@code Clientbound*Packet} codecs each method names. They run on the reader thread and return
 * {@link ModernSession} events; the simple ones (titles, experience, cooldowns) are read in place there.
 */
final class ModernHud {
    // ClientboundPlayerInfoUpdatePacket.Action ids; FriendlyByteBuf.readEnumSet sends them as one byte of bits
    static final int ACTION_COUNT = 8;
    private static final int MAX_PLAYER_NAME = 16;

    private final Registries.Registry formatTypes;

    ModernHud(VersionData version) {
        formatTypes = version.registries().get("number_format_type");
    }

    /** ClientboundPlayerInfoUpdatePacket: an action set, then per entry a UUID and each action's fields in order. */
    static ModernSession.PlayerInfo readPlayerInfo(PacketBuffer packet) throws IOException {
        int actions = packet.readUnsignedByte();  // readFixedBitSet(8): one byte, bit n for Action id n
        int count = ConfigurationPhase.count(packet);
        List<ModernSession.PlayerInfoEntry> entries = new ArrayList<>(count);
        for (int index = 0; index < count; index++) {
            UUID uuid = packet.readUuid();
            String name = null;
            List<ModernLogin.Property> properties = List.of();
            // EntryBuilder's defaults for fields the packet does not carry
            int gameMode = 0;
            boolean listed = false;
            int latency = 0;
            Nbt displayName = null;
            int listOrder = 0;
            boolean showHat = false;
            if (has(actions, ModernPlayerList.ADD_PLAYER)) {
                name = packet.readString();
                if (name.length() > MAX_PLAYER_NAME) {
                    throw new IOException("Player name of " + name.length() + " characters.");
                }
                properties = ModernLogin.readProperties(packet);
            }
            if (has(actions, ModernPlayerList.INITIALIZE_CHAT) && packet.readBoolean()) {
                // RemoteChatSession.Data: session id, then ProfilePublicKey.Data. Alkaline verifies no signatures.
                packet.readUuid();
                packet.readLong();
                packet.readByteArray(512);
                packet.readByteArray(4096);
            }
            if (has(actions, ModernPlayerList.UPDATE_GAME_MODE)) {
                gameMode = gameMode(packet.readVarInt());
            }
            if (has(actions, ModernPlayerList.UPDATE_LISTED)) {
                listed = packet.readBoolean();
            }
            if (has(actions, ModernPlayerList.UPDATE_LATENCY)) {
                latency = packet.readVarInt();
            }
            if (has(actions, ModernPlayerList.UPDATE_DISPLAY_NAME) && packet.readBoolean()) {
                displayName = packet.readUnnamedNbt();
            }
            if (has(actions, ModernPlayerList.UPDATE_LIST_ORDER)) {
                listOrder = packet.readVarInt();
            }
            if (has(actions, ModernPlayerList.UPDATE_HAT)) {
                showHat = packet.readBoolean();
            }
            entries.add(new ModernSession.PlayerInfoEntry(uuid, name, properties, gameMode, listed, latency,
                    displayName, listOrder, showHat));
        }
        return new ModernSession.PlayerInfo(actions, List.copyOf(entries));
    }

    /** ClientboundPlayerInfoRemovePacket: a list of UUIDs. */
    static ModernSession.PlayerInfoRemoved readPlayerInfoRemove(PacketBuffer packet) throws IOException {
        int count = ConfigurationPhase.count(packet);
        List<UUID> uuids = new ArrayList<>(count);
        for (int index = 0; index < count; index++) {
            uuids.add(packet.readUuid());
        }
        return new ModernSession.PlayerInfoRemoved(List.copyOf(uuids));
    }

    /** ClientboundSetObjectivePacket: name, method byte, and for add or change the display, render type, format. */
    ModernSession.Objective readObjective(PacketBuffer packet) throws IOException {
        String name = packet.readString();
        int method = packet.readByte();
        if (method != 0 && method != 2) {
            return new ModernSession.Objective(name, method, null, false, null);
        }
        Nbt displayName = packet.readUnnamedNbt();
        boolean hearts = packet.readVarInt() == 1;  // ObjectiveCriteria.RenderType: 0 integer, 1 hearts
        return new ModernSession.Objective(name, method, displayName, hearts, readOptionalFormat(packet));
    }

    /** ClientboundSetScorePacket: owner, objective, value, optional display component, optional number format. */
    ModernSession.Score readScore(PacketBuffer packet) throws IOException {
        String owner = packet.readString();
        String objective = packet.readString();
        int value = packet.readVarInt();
        Nbt display = packet.readBoolean() ? packet.readUnnamedNbt() : null;
        return new ModernSession.Score(owner, objective, value, display, readOptionalFormat(packet));
    }

    /** NumberFormatTypes.OPTIONAL_STREAM_CODEC: present flag, registry id, then the type's own fields. */
    private ModernScoreboard.NumberFormat readOptionalFormat(PacketBuffer packet) throws IOException {
        if (!packet.readBoolean()) {
            return null;
        }
        int type = packet.readVarInt();
        String name = formatTypes.name(type);
        return switch (name == null ? "" : name) {
            case "blank" -> ModernScoreboard.NumberFormat.BLANK;  // BlankFormat: no fields
            case "styled" -> new ModernScoreboard.NumberFormat(1, packet.readUnnamedNbt());  // a Style
            case "fixed" -> new ModernScoreboard.NumberFormat(2, packet.readUnnamedNbt());  // a Component
            default -> throw new IOException("Unknown number format type " + type + ".");
        };
    }

    /** ClientboundSetPlayerTeamPacket: name, method byte, parameters for add and change, players for 0, 3, 4. */
    static ModernSession.Team readTeam(PacketBuffer packet) throws IOException {
        String name = packet.readString();
        int method = packet.readByte();
        ModernSession.TeamParameters parameters = null;
        if (method == 0 || method == 2) {
            Nbt displayName = packet.readUnnamedNbt();
            Nbt prefix = packet.readUnnamedNbt();
            Nbt suffix = packet.readUnnamedNbt();
            int visibility = rule(packet.readVarInt());
            int collision = rule(packet.readVarInt());
            int color = -1;
            if (packet.readBoolean()) {  // Optional<TeamColor>, ByIdMap.OutOfBoundsStrategy.ZERO
                int id = packet.readVarInt();
                color = id >= 0 && id < 16 ? id : 0;
            }
            parameters = new ModernSession.TeamParameters(displayName, prefix, suffix, visibility, collision, color,
                    packet.readByte());
        }
        List<String> players = List.of();
        if (method == 0 || method == 3 || method == 4) {
            int count = ConfigurationPhase.count(packet);
            List<String> names = new ArrayList<>(count);
            for (int index = 0; index < count; index++) {
                names.add(packet.readString());
            }
            players = List.copyOf(names);
        }
        return new ModernSession.Team(name, method, parameters, players);
    }

    /** ClientboundBossEventPacket: UUID, operation (readEnum: a var int ordinal), then that operation's fields. */
    static ModernSession.BossBar readBossEvent(PacketBuffer packet) throws IOException {
        UUID id = packet.readUuid();
        int operation = packet.readVarInt();
        return switch (operation) {
            case ModernBossBars.ADD -> {
                Nbt name = packet.readUnnamedNbt();
                float progress = packet.readFloat();
                int color = enumIndex(packet.readVarInt(), ModernBossBars.COLORS);
                int overlay = enumIndex(packet.readVarInt(), ModernBossBars.OVERLAYS);
                yield new ModernSession.BossBar(id, operation, name, progress, color, overlay,
                        packet.readUnsignedByte() & 7);
            }
            case ModernBossBars.REMOVE -> new ModernSession.BossBar(id, operation, null, Float.NaN, -1, -1, -1);
            case ModernBossBars.UPDATE_PROGRESS ->
                    new ModernSession.BossBar(id, operation, null, packet.readFloat(), -1, -1, -1);
            case ModernBossBars.UPDATE_NAME ->
                    new ModernSession.BossBar(id, operation, packet.readUnnamedNbt(), Float.NaN, -1, -1, -1);
            case ModernBossBars.UPDATE_STYLE -> {
                int color = enumIndex(packet.readVarInt(), ModernBossBars.COLORS);
                int overlay = enumIndex(packet.readVarInt(), ModernBossBars.OVERLAYS);
                yield new ModernSession.BossBar(id, operation, null, Float.NaN, color, overlay, -1);
            }
            case ModernBossBars.UPDATE_PROPERTIES -> new ModernSession.BossBar(id, operation, null, Float.NaN, -1, -1,
                    packet.readUnsignedByte() & 7);
            default -> throw new IOException("Unknown boss event operation " + operation + ".");
        };
    }

    private static boolean has(int actions, int action) {
        return (actions & 1 << action) != 0;
    }

    /** GameType.BY_ID with OutOfBoundsStrategy.ZERO: an unknown id is survival. */
    private static int gameMode(int id) {
        return id >= 0 && id <= 3 ? id : 0;
    }

    /** Team.Visibility and Team.CollisionRule BY_ID, OutOfBoundsStrategy.ZERO. */
    private static int rule(int id) {
        return id >= 0 && id <= 3 ? id : 0;
    }

    /** FriendlyByteBuf.readEnum: an ordinal that must exist. */
    private static int enumIndex(int ordinal, int count) throws IOException {
        if (ordinal < 0 || ordinal >= count) {
            throw new IOException("Enum ordinal " + ordinal + " of " + count + ".");
        }
        return ordinal;
    }
}
