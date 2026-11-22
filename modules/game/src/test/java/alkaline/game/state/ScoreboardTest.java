package alkaline.game.state;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

import alkaline.game.net.ServerSession;
import java.util.List;
import org.junit.jupiter.api.Test;

class ScoreboardTest {
    @Test
    void sidebarListsHighestFirstWithTeamFormattingAndHidesHashEntries() {
        Scoreboard board = new Scoreboard();
        assertNull(board.sidebar());
        board.apply(new ServerSession.ScoreboardObjective("game", 0, "§eBEDWARS"));
        board.apply(new ServerSession.DisplayScoreboard(1, "game"));
        board.apply(new ServerSession.UpdateScore("Red", 0, "game", 3));
        board.apply(new ServerSession.UpdateScore("Blue", 0, "game", 7));
        board.apply(new ServerSession.UpdateScore("#hidden", 0, "game", 9));
        board.apply(new ServerSession.Team("t1", 0, "", "§c", " ✔", 12, List.of("Red"), 0, "always"));
        Scoreboard.Sidebar sidebar = board.sidebar();
        assertEquals("§eBEDWARS", sidebar.title());
        assertEquals(List.of(new Scoreboard.Line("Blue", 7), new Scoreboard.Line("§cRed ✔", 3)), sidebar.lines());
        board.apply(new ServerSession.UpdateScore("Blue", 1, "game", 0));
        assertEquals(1, board.sidebar().lines().size());
        board.apply(new ServerSession.ScoreboardObjective("game", 1, null));
        assertNull(board.sidebar());
    }

    private static ServerSession.Team team(String name, String prefix, String suffix, String visibility,
                                           String... players) {
        return new ServerSession.Team(name, 0, name, prefix, suffix, -1, List.of(players), 3, visibility);
    }

    @Test
    void teamsFormatNamesAndKeepTheirNameTagRule() {
        Scoreboard board = new Scoreboard();
        board.apply(team("red", "\u00a7c[R] ", "", "hideForOtherTeams", "Ann"));
        board.apply(team("blue", "", "!", "hideForOwnTeam", "Bob"));
        assertEquals("\u00a7c[R] Ann", board.format("Ann"));
        assertEquals("Bob!", board.format("Bob"));
        assertEquals("Cy", board.format("Cy"));
        assertEquals(Scoreboard.Visibility.HIDE_FOR_OTHER_TEAMS, board.teamOf("Ann").nameTags());
        assertEquals(Scoreboard.Visibility.HIDE_FOR_OWN_TEAM, board.teamOf("Bob").nameTags());
        assertNull(board.teamOf("Cy"));
        assertEquals(true, board.sameTeam("Ann", "Ann"));
        assertEquals(false, board.sameTeam("Ann", "Bob"));
        assertEquals(false, board.sameTeam("Cy", "Cy"));
        // Modes: update info, remove a player, then the team.
        board.apply(new ServerSession.Team("red", 2, "red", "", "?", -1, List.of(), 0, "never"));
        assertEquals("Ann?", board.format("Ann"));
        assertEquals(Scoreboard.Visibility.NEVER, board.teamOf("Ann").nameTags());
        board.apply(new ServerSession.Team("red", 4, null, null, null, -1, List.of("Ann"), 0, null));
        assertNull(board.teamOf("Ann"));
        board.apply(new ServerSession.Team("blue", 1, null, null, null, -1, List.of(), 0, null));
        assertEquals("Bob", board.format("Bob"));
    }

    @Test
    void anUnknownVisibilityMeansAlways() {
        Scoreboard board = new Scoreboard();
        board.apply(team("t", "", "", "bogus", "X"));
        assertEquals(Scoreboard.Visibility.ALWAYS, board.teamOf("X").nameTags());
    }

    @Test
    void belowNameShowsTheScoreAndObjectiveName() {
        Scoreboard board = new Scoreboard();
        assertNull(board.belowName("Ann"));
        board.apply(new ServerSession.ScoreboardObjective("hp", 0, "Health"));
        board.apply(new ServerSession.DisplayScoreboard(2, "hp"));
        board.apply(new ServerSession.UpdateScore("Ann", 0, "hp", 7));
        assertEquals("7 Health", board.belowName("Ann"));
        // A player with no score reads as zero, as getValueFromObjective creates one.
        assertEquals("0 Health", board.belowName("Bob"));
        board.apply(new ServerSession.ScoreboardObjective("hp", 1, null));
        assertNull(board.belowName("Ann"));
    }

    @Test
    void tagTextsAreBuiltOncePerChange() {
        Scoreboard board = new Scoreboard();
        board.apply(team("red", "§c", "", "always", "Ann"));
        board.apply(new ServerSession.ScoreboardObjective("hp", 0, "Health"));
        board.apply(new ServerSession.DisplayScoreboard(2, "hp"));
        board.apply(new ServerSession.UpdateScore("Ann", 0, "hp", 7));
        // Asked every frame: the same string, not a new one.
        org.junit.jupiter.api.Assertions.assertSame(board.format("Ann"), board.format("Ann"));
        org.junit.jupiter.api.Assertions.assertSame(board.belowName("Ann"), board.belowName("Ann"));
        board.apply(new ServerSession.UpdateScore("Ann", 0, "hp", 3));
        assertEquals("3 Health", board.belowName("Ann"));
        board.apply(new ServerSession.Team("red", 2, "red", "§9", "", -1, List.of(), 0, "always"));
        assertEquals("§9Ann", board.format("Ann"));
        board.clear();
        assertEquals("Ann", board.format("Ann"));
    }

    @Test
    void theTabListSortsSpectatorsLastThenTeamThenCaseSensitiveName() {
        Scoreboard board = new Scoreboard();
        board.apply(team("b", "", "", "always", "Zed"));
        board.apply(team("a", "", "", "always", "Amy"));
        PlayerList list = new PlayerList();
        java.util.UUID[] ids = new java.util.UUID[6];
        String[] names = {"Zed", "Amy", "bob", "Carl", "Dee", "Spec"};
        java.util.List<ServerSession.PlayerListEntry> entries = new java.util.ArrayList<>();
        for (int index = 0; index < names.length; index++) {
            ids[index] = java.util.UUID.nameUUIDFromBytes(names[index].getBytes());
            entries.add(new ServerSession.PlayerListEntry(ids[index], names[index], null, index == 5 ? 3 : 0, 0, null));
        }
        list.apply(new ServerSession.PlayerList(0, entries));
        // No team first (Carl, Dee, bob: 'b' sorts after uppercase), then team a (Amy), team b (Zed), spectators last.
        assertEquals(List.of("Carl", "Dee", "bob", "Amy", "Zed", "Spec"),
                list.sorted(board).stream().map(PlayerList.Player::name).toList());
    }

    private static ServerSession.PlayerListEntry entry(String name, int gameMode) {
        return new ServerSession.PlayerListEntry(java.util.UUID.nameUUIDFromBytes(name.getBytes()), name, null,
                gameMode, 0, null);
    }

    @Test
    void theTabOrderIsReusedUntilTheListOrTheScoreboardChanges() {
        Scoreboard board = new Scoreboard();
        PlayerList list = new PlayerList();
        list.apply(new ServerSession.PlayerList(0, List.of(entry("Zed", 0), entry("Amy", 0))));
        List<PlayerList.Player> first = list.sorted(board);
        assertSame(first, list.sorted(board));
        assertThrows(UnsupportedOperationException.class, () -> first.add(first.get(0)));
        // A list change: re-sorted.
        list.apply(new ServerSession.PlayerList(1, List.of(entry("Amy", 3))));
        List<PlayerList.Player> second = list.sorted(board);
        assertNotSame(first, second);
        assertEquals(List.of("Zed", "Amy"), second.stream().map(PlayerList.Player::name).toList());
        // A scoreboard change: Zed joins a team and sorts after the teamless, still before the spectator.
        board.apply(team("a", "", "", "always", "Zed"));
        list.apply(new ServerSession.PlayerList(0, List.of(entry("Bea", 0))));
        assertEquals(List.of("Bea", "Zed", "Amy"), list.sorted(board).stream().map(PlayerList.Player::name).toList());
        List<PlayerList.Player> third = list.sorted(board);
        board.apply(new ServerSession.Team("a", 1, null, null, null, -1, List.of(), 0, null));
        List<PlayerList.Player> fourth = list.sorted(board);
        assertNotSame(third, fourth);
        assertEquals(List.of("Bea", "Zed", "Amy"), fourth.stream().map(PlayerList.Player::name).toList());
        // Another scoreboard at the same version is a different order source.
        Scoreboard other = new Scoreboard();
        other.apply(team("b", "", "", "always", "Bea"));
        assertEquals(List.of("Zed", "Bea", "Amy"), list.sorted(other).stream().map(PlayerList.Player::name).toList());
    }

    @Test
    void theSidebarIsRebuiltOnlyAfterAChange() {
        Scoreboard board = new Scoreboard();
        board.apply(new ServerSession.ScoreboardObjective("game", 0, "Game"));
        board.apply(new ServerSession.DisplayScoreboard(1, "game"));
        board.apply(new ServerSession.UpdateScore("Red", 0, "game", 3));
        Scoreboard.Sidebar first = board.sidebar();
        assertSame(first, board.sidebar());
        board.apply(new ServerSession.UpdateScore("Blue", 0, "game", 5));
        Scoreboard.Sidebar second = board.sidebar();
        assertNotSame(first, second);
        assertEquals(List.of(new Scoreboard.Line("Blue", 5), new Scoreboard.Line("Red", 3)), second.lines());
        // A team change reformats the lines even though no score moved.
        board.apply(new ServerSession.Team("t", 0, "", "§c", "", -1, List.of("Red"), 0, "always"));
        assertEquals(new Scoreboard.Line("§cRed", 3), board.sidebar().lines().get(1));
        board.apply(new ServerSession.DisplayScoreboard(1, ""));
        assertNull(board.sidebar());
    }
}
