package alkaline.game.state;

import alkaline.game.net.ServerSession;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * The server's scoreboard as the client sees it: objectives, scores, teams, and which objective the sidebar
 * shows. Game-thread state; {@link #sidebar()} lists the lines vanilla's GuiIngame.renderScoreboard draws.
 */
public final class Scoreboard {
    /** One sidebar line: the entry formatted with its team's prefix and suffix, and its score. */
    public record Line(String text, int score) {
    }

    /** The sidebar's title and lines, top to bottom; null when no sidebar objective is shown. */
    public record Sidebar(String title, List<Line> lines) {
    }

    /** Team.EnumVisible: who sees the team's name tags. */
    public enum Visibility {
        ALWAYS, NEVER, HIDE_FOR_OTHER_TEAMS, HIDE_FOR_OWN_TEAM;

        /** A visibility rule by its protocol name; an unknown name counts as always. */
        static Visibility of(String name) {
            if (name != null) {
                for (Visibility value : values()) {
                    if (value.name().replace("_", "").equalsIgnoreCase(name.replace("_", ""))) {
                        return value;
                    }
                }
            }
            return ALWAYS;
        }
    }

    /** A team as the client holds it: its registered name, text around its members' names, and name tag rule. */
    public record Team(String name, String prefix, String suffix, Visibility nameTags) {
    }

    private final Map<String, String> objectives = new HashMap<>();
    private final Map<String, Map<String, Integer>> scores = new HashMap<>();
    private final Map<String, Team> teams = new HashMap<>();
    private final Map<String, String> teamOf = new HashMap<>();
    private String sidebarObjective;
    private String belowNameObjective;
    private int version;
    /**
     * Name tag texts already built at {@link #memoVersion}: every tagged player asked for both each frame, and
     * each answer was a new concatenated string. Cleared when anything changes, and when they grow past a bound.
     */
    private final Map<String, String> formatted = new HashMap<>();
    private final Map<String, String> belowNames = new HashMap<>();
    private int memoVersion = -1;
    private static final int MEMO_LIMIT = 1024;
    /** {@link #sidebar()} as built at {@link #sidebarVersion}: the HUD asks every tick, changes are rarer. */
    private Sidebar sidebarMemo;
    private int sidebarVersion = -1;

    /** Bumped on every change, so the HUD rebuilds its lines only when something changed. */
    public int version() {
        return version;
    }

    public void clear() {
        objectives.clear();
        scores.clear();
        teams.clear();
        teamOf.clear();
        sidebarObjective = null;
        belowNameObjective = null;
        version++;
    }

    /** Applies a scoreboard event; returns false for other events. */
    public boolean apply(ServerSession.Event event) {
        switch (event) {
            case ServerSession.ScoreboardObjective objective -> {
                if (objective.mode() == 1) {
                    objectives.remove(objective.name());
                    scores.remove(objective.name());
                    if (objective.name().equals(sidebarObjective)) {
                        sidebarObjective = null;
                    }
                    if (objective.name().equals(belowNameObjective)) {
                        belowNameObjective = null;
                    }
                } else {
                    objectives.put(objective.name(), objective.displayName());
                }
            }
            case ServerSession.UpdateScore score -> {
                if (score.action() == 1) {
                    // An empty objective name removes the entry from every objective.
                    if (score.objective().isEmpty()) {
                        for (Map<String, Integer> values : scores.values()) {
                            values.remove(score.entry());
                        }
                    } else {
                        Map<String, Integer> values = scores.get(score.objective());
                        if (values != null) {
                            values.remove(score.entry());
                        }
                    }
                } else {
                    scores.computeIfAbsent(score.objective(), ignored -> new HashMap<>()).put(score.entry(),
                            score.value());
                }
            }
            case ServerSession.DisplayScoreboard display -> {
                if (display.position() == 1) {
                    sidebarObjective = display.objective().isEmpty() ? null : display.objective();
                } else if (display.position() == 2) {
                    belowNameObjective = display.objective().isEmpty() ? null : display.objective();
                }
            }
            case ServerSession.Team team -> applyTeam(team);
            default -> {
                return false;
            }
        }
        version++;
        return true;
    }

    private void applyTeam(ServerSession.Team team) {
        switch (team.mode()) {
            case 0, 2 -> {
                teams.put(team.name(), new Team(team.name(), team.prefix(), team.suffix(),
                        Visibility.of(team.nameTagVisibility())));
                if (team.mode() == 0) {
                    for (String player : team.players()) {
                        teamOf.put(player, team.name());
                    }
                }
            }
            case 1 -> {
                teams.remove(team.name());
                teamOf.values().removeIf(team.name()::equals);
            }
            case 3 -> {
                for (String player : team.players()) {
                    teamOf.put(player, team.name());
                }
            }
            case 4 -> {
                for (String player : team.players()) {
                    teamOf.remove(player, team.name());
                }
            }
            default -> {
            }
        }
    }

    /** ScorePlayerTeam.formatPlayerName: the team's prefix and suffix around a name (with § codes). */
    public String format(String name) {
        Team info = teamOf(name);
        if (info == null) {
            return name;
        }
        refreshMemo();
        String text = formatted.get(name);
        if (text == null) {
            text = info.prefix() + name + info.suffix();
            formatted.put(name, text);
        }
        return text;
    }

    /** Drops remembered texts once the scoreboard has changed since they were built, or when there are too many. */
    private void refreshMemo() {
        if (memoVersion != version || formatted.size() > MEMO_LIMIT || belowNames.size() > MEMO_LIMIT) {
            formatted.clear();
            belowNames.clear();
            memoVersion = version;
        }
    }

    /** The team a player (by name) belongs to, or null (World.getScoreboard().getPlayersTeam). */
    public Team teamOf(String player) {
        String team = player == null ? null : teamOf.get(player);
        return team == null ? null : teams.get(team);
    }

    /** Team.isSameTeam: both on the same team. */
    public boolean sameTeam(String a, String b) {
        Team first = teamOf(a);
        return first != null && first == teamOf(b);
    }

    /**
     * The text under a player's name tag: the below-name objective's score (zero when the server sent none, as
     * Scoreboard.getValueFromObjective creates it) and the objective's display name, or null without an objective.
     */
    public String belowName(String player) {
        if (belowNameObjective == null || !objectives.containsKey(belowNameObjective)) {
            return null;
        }
        refreshMemo();
        String text = belowNames.get(player);
        if (text == null) {
            int points = scores.getOrDefault(belowNameObjective, Map.of()).getOrDefault(player, 0);
            String title = objectives.get(belowNameObjective);
            text = points + " " + (title == null ? belowNameObjective : title);
            belowNames.put(player, text);
        }
        return text;
    }

    /**
     * The sidebar as vanilla draws it: entries not starting with '#', the 15 highest by Score.scoreComparator
     * (score, then name in reverse), highest first.
     */
    public Sidebar sidebar() {
        if (sidebarVersion != version) {
            sidebarMemo = buildSidebar();
            sidebarVersion = version;
        }
        return sidebarMemo;
    }

    private Sidebar buildSidebar() {
        if (sidebarObjective == null || !objectives.containsKey(sidebarObjective)) {
            return null;
        }
        List<Map.Entry<String, Integer>> entries = new ArrayList<>();
        for (Map.Entry<String, Integer> entry : scores.getOrDefault(sidebarObjective, Map.of()).entrySet()) {
            if (!entry.getKey().startsWith("#")) {
                entries.add(entry);
            }
        }
        entries.sort((a, b) -> a.getValue() > b.getValue() ? 1 : a.getValue() < b.getValue() ? -1
                : b.getKey().compareToIgnoreCase(a.getKey()));
        List<Line> lines = new ArrayList<>();
        for (int index = entries.size() - 1; index >= Math.max(0, entries.size() - 15); index--) {
            Map.Entry<String, Integer> entry = entries.get(index);
            lines.add(new Line(format(entry.getKey()), entry.getValue()));
        }
        String title = objectives.get(sidebarObjective);
        return new Sidebar(title == null ? sidebarObjective : title, List.copyOf(lines));
    }
}
