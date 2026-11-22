package alkaline.protocol.modern;

import alkaline.game.data.nbt.Nbt;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * The tab list a 26.3 server keeps on the client: every known player by UUID, the listed subset, and the header
 * and footer, as {@code ClientPacketListener.handlePlayerInfoUpdate}, {@code handlePlayerInfoRemove} and
 * {@code handleTabListCustomisation} keep them. Game-thread state; feed it the events {@link ModernSession} drains.
 */
public final class ModernPlayerList {
    // ClientboundPlayerInfoUpdatePacket.Action ids, the bits of PlayerInfo.actions
    public static final int ADD_PLAYER = 0;
    public static final int INITIALIZE_CHAT = 1;
    public static final int UPDATE_GAME_MODE = 2;
    public static final int UPDATE_LISTED = 3;
    public static final int UPDATE_LATENCY = 4;
    public static final int UPDATE_DISPLAY_NAME = 5;
    public static final int UPDATE_LIST_ORDER = 6;
    public static final int UPDATE_HAT = 7;
    /** PlayerTabOverlay.getPlayerInfos: the overlay shows at most this many players. */
    public static final int MAX_SHOWN = 80;

    /** One known player (PlayerInfo). Fields change as updates arrive; the profile does not. */
    public static final class Player {
        private final UUID uuid;
        private final String name;
        private final List<ModernLogin.Property> properties;
        private int gameMode;
        private boolean listed;
        private int latency;
        private Nbt displayName;
        private int listOrder;
        private boolean showHat;

        Player(UUID uuid, String name, List<ModernLogin.Property> properties) {
            this.uuid = uuid;
            this.name = name == null ? "" : name;
            this.properties = List.copyOf(properties);
        }

        public UUID uuid() {
            return uuid;
        }

        public String name() {
            return name;
        }

        public List<ModernLogin.Property> properties() {
            return properties;
        }

        /** The base64 {@code textures} property (skin and cape), or null. */
        public String textures() {
            for (ModernLogin.Property property : properties) {
                if (property.name().equals("textures")) {
                    return property.value();
                }
            }
            return null;
        }

        /** 0 survival, 1 creative, 2 adventure, 3 spectator. */
        public int gameMode() {
            return gameMode;
        }

        public boolean listed() {
            return listed;
        }

        /** Latency in milliseconds, as the server measured it. */
        public int latency() {
            return latency;
        }

        /** The tab list name the server set, or null for the profile name. */
        public Nbt displayName() {
            return displayName;
        }

        /** Higher orders sort first. */
        public int listOrder() {
            return listOrder;
        }

        public boolean showHat() {
            return showHat;
        }
    }

    private final Map<UUID, Player> players = new LinkedHashMap<>();
    private Nbt header;
    private Nbt footer;
    private int version;

    /** Bumped on every change, so the overlay rebuilds only when something changed. */
    public int version() {
        return version;
    }

    public Player get(UUID uuid) {
        return uuid == null ? null : players.get(uuid);
    }

    /** Every known player, listed or not, in the order they were added. */
    public Collection<Player> all() {
        return Collections.unmodifiableCollection(players.values());
    }

    /** The header above the list, null when the server sent an empty one. */
    public Nbt header() {
        return header;
    }

    /** The footer below the list, null when the server sent an empty one. */
    public Nbt footer() {
        return footer;
    }

    /** A new world: the server sends the list again. */
    public void clear() {
        players.clear();
        header = null;
        footer = null;
        version++;
    }

    /** Applies a player info update or removal, or the header and footer; returns false for other events. */
    public boolean apply(ModernSession.Event event) {
        switch (event) {
            case ModernSession.PlayerInfo info -> update(info);
            case ModernSession.PlayerInfoRemoved removed -> removed.uuids().forEach(players::remove);
            case ModernSession.TabListText text -> {
                // An empty header or footer (by its text) hides it.
                header = Text.plain(text.header()).isEmpty() ? null : text.header();
                footer = Text.plain(text.footer()).isEmpty() ? null : text.footer();
            }
            default -> {
                return false;
            }
        }
        version++;
        return true;
    }

    private void update(ModernSession.PlayerInfo info) {
        int actions = info.actions();
        if ((actions & 1 << ADD_PLAYER) != 0) {
            for (ModernSession.PlayerInfoEntry entry : info.entries()) {
                players.putIfAbsent(entry.uuid(), new Player(entry.uuid(), entry.name(), entry.properties()));
            }
        }
        for (ModernSession.PlayerInfoEntry entry : info.entries()) {
            Player player = players.get(entry.uuid());
            if (player == null) {
                continue;  // vanilla logs and ignores an update for an unknown player
            }
            if ((actions & 1 << UPDATE_GAME_MODE) != 0) {
                player.gameMode = entry.gameMode();
            }
            if ((actions & 1 << UPDATE_LISTED) != 0) {
                player.listed = entry.listed();
            }
            if ((actions & 1 << UPDATE_LATENCY) != 0) {
                player.latency = entry.latency();
            }
            if ((actions & 1 << UPDATE_DISPLAY_NAME) != 0) {
                player.displayName = entry.displayName();
            }
            if ((actions & 1 << UPDATE_LIST_ORDER) != 0) {
                player.listOrder = entry.listOrder();
            }
            if ((actions & 1 << UPDATE_HAT) != 0) {
                player.showHat = entry.showHat();
            }
        }
    }

    /**
     * The listed players as PlayerTabOverlay shows them: by list order (highest first), spectators last, then
     * by team name (players without a team first), then by name ignoring case; at most {@link #MAX_SHOWN}.
     */
    public List<Player> shown(ModernScoreboard scoreboard) {
        List<Player> listed = new ArrayList<>();
        for (Player player : players.values()) {
            if (player.listed) {
                listed.add(player);
            }
        }
        listed.sort(Comparator.<Player>comparingInt(player -> -player.listOrder)
                .thenComparingInt(player -> player.gameMode == 3 ? 1 : 0)
                .thenComparing(player -> teamName(scoreboard, player))
                .thenComparing(Player::name, String::compareToIgnoreCase));
        return listed.size() > MAX_SHOWN ? List.copyOf(listed.subList(0, MAX_SHOWN)) : List.copyOf(listed);
    }

    private static String teamName(ModernScoreboard scoreboard, Player player) {
        ModernScoreboard.Team team = scoreboard == null ? null : scoreboard.teamOf(player.name);
        return team == null ? "" : team.name();
    }
}
