package alkaline.protocol.modern;

import alkaline.game.data.nbt.Nbt;
import alkaline.game.data.nbt.NbtCompound;
import alkaline.game.data.nbt.NbtList;
import alkaline.game.data.nbt.NbtString;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * A 26.3 server's scoreboard as the client holds it (26.3 {@code Scoreboard}, applied as
 * {@code ClientPacketListener}'s objective, score, display and team handlers do): objectives with their number
 * formats, scores with display overrides, the nineteen display slots, and teams. {@link #sidebar} builds what
 * {@code Hud.displayScoreboardSidebar} draws. Texts stay text components; {@link Text#legacy} renders them.
 * Game-thread state.
 */
public final class ModernScoreboard {
    /** DisplaySlot ids. */
    public static final int SLOT_LIST = 0;
    public static final int SLOT_SIDEBAR = 1;
    public static final int SLOT_BELOW_NAME = 2;
    /** The first team colour sidebar slot: TeamColor id n shows slot {@code SLOT_TEAM_SIDEBAR + n}. */
    public static final int SLOT_TEAM_SIDEBAR = 3;
    private static final int SLOTS = 19;
    private static final int SIDEBAR_LINES = 15;
    // StyledFormat.SIDEBAR_DEFAULT and PLAYER_LIST_DEFAULT
    private static final NumberFormat SIDEBAR_DEFAULT = styled("red");
    private static final NumberFormat LIST_DEFAULT = styled("yellow");
    private static final String[] COLOR_NAMES = {"black", "dark_blue", "dark_green", "dark_aqua", "dark_red",
            "dark_purple", "gold", "gray", "dark_gray", "blue", "green", "aqua", "red", "light_purple", "yellow",
            "white"};

    /**
     * NumberFormat: {@code type} 0 blank (no score shown), 1 styled ({@code value} a style compound for the
     * number), 2 fixed ({@code value} a component shown instead of the number).
     */
    public record NumberFormat(int type, Nbt value) {
        static final NumberFormat BLANK = new NumberFormat(0, null);

        /** NumberFormat.format: the component this format shows for a score. */
        public Nbt format(int score) {
            return switch (type) {
                case 1 -> {
                    NbtCompound styledNumber = value instanceof NbtCompound style ? style.copy() : new NbtCompound();
                    styledNumber.putString("text", Integer.toString(score));
                    yield styledNumber;
                }
                case 2 -> value;
                default -> literal("");
            };
        }
    }

    /** An objective: its display name, whether it renders as hearts, and its number format (null: default). */
    public record Objective(String name, Nbt displayName, boolean hearts, NumberFormat format) {
    }

    /** One sidebar line: the owner's name as its team formats it, and the formatted score (empty when blank). */
    public record Line(Nbt name, Nbt score) {
    }

    /** The sidebar's title and lines, top to bottom. */
    public record Sidebar(Nbt title, List<Line> lines) {
    }

    /** A team (PlayerTeam): texts around its members' names, rules by 26.3 id, colour -1 or 0..15. */
    public static final class Team {
        private final String name;
        private Nbt displayName;
        private Nbt prefix = literal("");
        private Nbt suffix = literal("");
        private int nameTagVisibility;
        private int collisionRule;
        private int color = -1;
        private int options;
        private final Set<String> players = new LinkedHashSet<>();

        Team(String name) {
            this.name = name;
            this.displayName = literal(name);
        }

        public String name() {
            return name;
        }

        public Nbt displayName() {
            return displayName;
        }

        public Nbt prefix() {
            return prefix;
        }

        public Nbt suffix() {
            return suffix;
        }

        /** Team.Visibility id: 0 always, 1 never, 2 hide for other teams, 3 hide for own team. */
        public int nameTagVisibility() {
            return nameTagVisibility;
        }

        /** Team.CollisionRule id: 0 always, 1 never, 2 push other teams, 3 push own team. */
        public int collisionRule() {
            return collisionRule;
        }

        /** TeamColor id 0..15 (the legacy colour codes), or -1 for none. */
        public int color() {
            return color;
        }

        public boolean friendlyFire() {
            return (options & 1) != 0;
        }

        public boolean seeFriendlyInvisibles() {
            return (options & 2) != 0;
        }

        public Set<String> players() {
            return java.util.Collections.unmodifiableSet(players);
        }

        /** PlayerTeam.getFormattedName: prefix, name and suffix, in the team colour where they set none. */
        public Nbt format(Nbt memberName) {
            NbtCompound formatted = literal("");
            NbtList extra = new NbtList();
            extra.add(compound(prefix));
            extra.add(compound(memberName));
            extra.add(compound(suffix));
            formatted.put("extra", extra);
            if (color >= 0) {
                formatted.putString("color", COLOR_NAMES[color]);
            }
            return formatted;
        }
    }

    private record ScoreValue(int value, Nbt display, NumberFormat format) {
    }

    private final Map<String, Objective> objectives = new HashMap<>();
    // owner, then objective name: Scoreboard.playerScores
    private final Map<String, Map<String, ScoreValue>> scores = new HashMap<>();
    private final String[] slots = new String[SLOTS];
    private final Map<String, Team> teams = new HashMap<>();
    private final Map<String, Team> teamOf = new HashMap<>();
    private int version;

    /** Bumped on every change, so the HUD rebuilds only when something changed. */
    public int version() {
        return version;
    }

    public void clear() {
        objectives.clear();
        scores.clear();
        java.util.Arrays.fill(slots, null);
        teams.clear();
        teamOf.clear();
        version++;
    }

    public Objective objective(String name) {
        return name == null ? null : objectives.get(name);
    }

    /** The objective a display slot shows, or null. */
    public Objective displayed(int slot) {
        return slot >= 0 && slot < SLOTS ? objective(slots[slot]) : null;
    }

    /** The team a player (by score holder name) is on, or null. */
    public Team teamOf(String player) {
        return player == null ? null : teamOf.get(player);
    }

    public Team team(String name) {
        return teams.get(name);
    }

    /** Applies an objective, score, display slot or team event; returns false for other events. */
    public boolean apply(ModernSession.Event event) {
        switch (event) {
            case ModernSession.Objective objective -> applyObjective(objective);
            case ModernSession.Score score -> {
                if (!objectives.containsKey(score.objective())) {
                    return false;  // vanilla warns about an unknown objective and drops the score
                }
                scores.computeIfAbsent(score.owner(), ignored -> new HashMap<>()).put(score.objective(),
                        new ScoreValue(score.value(), score.display(), score.format()));
            }
            case ModernSession.ScoreReset reset -> {
                if (reset.objective() == null) {
                    scores.remove(reset.owner());
                } else {
                    Map<String, ScoreValue> owned = scores.get(reset.owner());
                    if (owned != null) {
                        owned.remove(reset.objective());
                        if (owned.isEmpty()) {
                            scores.remove(reset.owner());
                        }
                    }
                }
            }
            case ModernSession.DisplayObjective display -> {
                if (display.slot() < 0 || display.slot() >= SLOTS) {
                    return false;
                }
                // An unknown name clears the slot, as getObjective returning null does.
                slots[display.slot()] = objectives.containsKey(display.objective()) ? display.objective() : null;
            }
            case ModernSession.Team team -> {
                if (!applyTeam(team)) {
                    return false;
                }
            }
            default -> {
                return false;
            }
        }
        version++;
        return true;
    }

    private void applyObjective(ModernSession.Objective packet) {
        String name = packet.name();
        if (packet.method() == 0) {
            // Vanilla's Scoreboard.addObjective throws for a taken name; Alkaline keeps the existing objective.
            objectives.putIfAbsent(name, new Objective(name, packet.displayName(), packet.hearts(), packet.format()));
        } else if (objectives.containsKey(name)) {
            if (packet.method() == 1) {
                objectives.remove(name);
                for (int slot = 0; slot < SLOTS; slot++) {
                    if (name.equals(slots[slot])) {
                        slots[slot] = null;
                    }
                }
                scores.values().removeIf(owned -> {
                    owned.remove(name);
                    return owned.isEmpty();
                });
            } else if (packet.method() == 2) {
                objectives.put(name, new Objective(name, packet.displayName(), packet.hearts(), packet.format()));
            }
        }
    }

    /** handleSetPlayerTeamPacket; false for a packet about an unknown team. */
    private boolean applyTeam(ModernSession.Team packet) {
        Team team;
        if (packet.method() == 0) {
            team = teams.computeIfAbsent(packet.name(), Team::new);
        } else {
            team = teams.get(packet.name());
            if (team == null) {
                return false;
            }
        }
        ModernSession.TeamParameters parameters = packet.parameters();
        if (parameters != null) {
            team.displayName = parameters.displayName();
            team.color = parameters.color();
            team.options = parameters.options();
            team.nameTagVisibility = parameters.nameTagVisibility();
            team.collisionRule = parameters.collisionRule();
            team.prefix = parameters.prefix();
            team.suffix = parameters.suffix();
        }
        if (packet.method() == 0 || packet.method() == 3) {
            for (String player : packet.players()) {
                Team previous = teamOf.put(player, team);
                if (previous != null && previous != team) {
                    previous.players.remove(player);
                }
                team.players.add(player);
            }
        } else if (packet.method() == 4) {
            for (String player : packet.players()) {
                // Vanilla throws for a player on another team; Alkaline ignores that player instead.
                if (teamOf.get(player) == team) {
                    teamOf.remove(player);
                    team.players.remove(player);
                }
            }
        }
        if (packet.method() == 1) {
            teams.remove(team.name);
            for (String player : team.players) {
                teamOf.remove(player);
            }
        }
        return true;
    }

    /**
     * The sidebar Hud draws for the local player: the objective in their team colour's slot, else the sidebar
     * slot; entries not starting with '#', by score (highest first) then owner ignoring case, at most fifteen;
     * names formatted by their team, scores by the score's format, else the objective's, else red. Null when no
     * objective is shown.
     */
    public Sidebar sidebar(String localPlayer) {
        Objective objective = null;
        Team own = teamOf(localPlayer);
        if (own != null && own.color >= 0) {
            objective = displayed(SLOT_TEAM_SIDEBAR + own.color);
        }
        if (objective == null) {
            objective = displayed(SLOT_SIDEBAR);
        }
        if (objective == null) {
            return null;
        }
        String name = objective.name();
        List<Map.Entry<String, ScoreValue>> entries = new ArrayList<>();
        for (Map.Entry<String, Map<String, ScoreValue>> owner : scores.entrySet()) {
            ScoreValue score = owner.getValue().get(name);
            if (score != null && !owner.getKey().startsWith("#")) {
                entries.add(Map.entry(owner.getKey(), score));
            }
        }
        entries.sort(Comparator.<Map.Entry<String, ScoreValue>>comparingInt(entry -> -entry.getValue().value())
                .thenComparing(Map.Entry::getKey, String.CASE_INSENSITIVE_ORDER));
        NumberFormat fallback = objective.format() != null ? objective.format() : SIDEBAR_DEFAULT;
        List<Line> lines = new ArrayList<>(Math.min(entries.size(), SIDEBAR_LINES));
        for (int index = 0; index < entries.size() && index < SIDEBAR_LINES; index++) {
            Map.Entry<String, ScoreValue> entry = entries.get(index);
            ScoreValue score = entry.getValue();
            Nbt ownerName = score.display() != null ? score.display() : literal(entry.getKey());
            Team team = teamOf(entry.getKey());
            NumberFormat format = score.format() != null ? score.format() : fallback;
            lines.add(new Line(team == null ? ownerName : team.format(ownerName), format.format(score.value())));
        }
        return new Sidebar(objective.displayName(), List.copyOf(lines));
    }

    /**
     * The score a player's tab list row shows for the list slot's objective (yellow by default), or null when
     * none is shown or the player has no score in it.
     */
    public Nbt listScore(String player) {
        Objective objective = displayed(SLOT_LIST);
        Map<String, ScoreValue> owned = player == null ? null : scores.get(player);
        ScoreValue score = objective == null || owned == null ? null : owned.get(objective.name());
        if (score == null) {
            return null;
        }
        NumberFormat format = score.format() != null ? score.format()
                : objective.format() != null ? objective.format() : LIST_DEFAULT;
        return format.format(score.value());
    }

    /**
     * The score shown under a player's name tag for {@link #SLOT_BELOW_NAME}, or null when no objective is displayed
     * there or the player has no score in it.
     */
    public Nbt belowNameScore(String player) {
        Objective objective = displayed(SLOT_BELOW_NAME);
        Map<String, ScoreValue> owned = player == null ? null : scores.get(player);
        ScoreValue score = objective == null || owned == null ? null : owned.get(objective.name());
        if (score == null) {
            return null;
        }
        NumberFormat format = score.format() != null ? score.format() : objective.format();
        return format != null ? format.format(score.value()) : literal(Integer.toString(score.value()));
    }

    private static NumberFormat styled(String color) {
        NbtCompound style = new NbtCompound();
        style.putString("color", color);
        return new NumberFormat(1, style);
    }

    static NbtCompound literal(String text) {
        NbtCompound component = new NbtCompound();
        component.putString("text", text);
        return component;
    }

    /** A component as a compound, so it can sit in a list with others (a bare string becomes {@code text}). */
    private static NbtCompound compound(Nbt component) {
        if (component instanceof NbtCompound compound) {
            return compound;
        }
        if (component instanceof NbtString string) {
            return literal(string.value());
        }
        NbtCompound wrapped = new NbtCompound();
        if (component != null) {
            wrapped.put("", component);  // a list: Text reads the empty key as the wrapped component
        } else {
            wrapped.putString("text", "");
        }
        return wrapped;
    }
}
