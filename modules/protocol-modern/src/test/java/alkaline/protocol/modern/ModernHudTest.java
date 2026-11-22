package alkaline.protocol.modern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import alkaline.game.data.nbt.Nbt;
import alkaline.game.data.nbt.NbtCompound;
import alkaline.game.data.nbt.NbtList;
import alkaline.game.data.nbt.NbtString;
import alkaline.game.net.PacketBuffer;
import alkaline.version.VersionData;
import java.io.IOException;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** Tab list, scoreboard, team and boss bar packets as 26.3 encodes them, and the state they build. */
class ModernHudTest {
    private static final int ALL_ACTIONS = 0xFF;
    private static final VersionData VERSION = VersionData.load("26.3");
    private static final ModernHud HUD = new ModernHud(VERSION);

    private static PacketBuffer read(PacketBuffer written) {
        return PacketBuffer.wrap(written.toByteArray());
    }

    private static NbtCompound text(String text) {
        NbtCompound component = new NbtCompound();
        component.putString("text", text);
        return component;
    }

    private static NbtCompound text(String text, String color) {
        NbtCompound component = text(text);
        component.putString("color", color);
        return component;
    }

    // ---- player info ----------------------------------------------------------------------------------------

    /** A Player Info Update entry with every action, as createPlayerInitializing writes it. */
    private static void writeFullEntry(PacketBuffer packet, UUID uuid, String name, int gameMode, int latency,
                                       int listOrder, Nbt displayName) {
        packet.writeUuid(uuid).writeString(name)
                .writeVarInt(1).writeString("textures").writeString("c2tpbg==").writeBoolean(true)
                .writeString("sig")
                .writeBoolean(true).writeUuid(UUID.randomUUID()).writeLong(1L).writeByteArray(new byte[3])
                .writeByteArray(new byte[4])  // chat session
                .writeVarInt(gameMode).writeBoolean(true).writeVarInt(latency);
        if (displayName == null) {
            packet.writeBoolean(false);
        } else {
            packet.writeBoolean(true).writeUnnamedNbt(displayName);
        }
        packet.writeVarInt(listOrder).writeBoolean(true);
    }

    @Test
    void addsPlayersWithEveryAction() throws IOException {
        UUID alice = UUID.randomUUID();
        UUID bob = UUID.randomUUID();
        PacketBuffer packet = new PacketBuffer().writeByte(ALL_ACTIONS).writeVarInt(2);
        writeFullEntry(packet, alice, "Alice", 3, 40, 0, null);
        writeFullEntry(packet, bob, "Bob", 1, 120, 0, text("Bobby", "gold"));
        PacketBuffer in = read(packet);
        ModernSession.PlayerInfo info = ModernHud.readPlayerInfo(in);
        assertEquals(0, in.remaining());

        ModernPlayerList list = new ModernPlayerList();
        assertTrue(list.apply(info));
        ModernPlayerList.Player a = list.get(alice);
        assertEquals("Alice", a.name());
        assertEquals("c2tpbg==", a.textures());
        assertEquals(3, a.gameMode());
        assertEquals(40, a.latency());
        assertTrue(a.listed());
        assertTrue(a.showHat());
        assertNull(a.displayName());
        assertEquals("§6Bobby", Text.legacy(list.get(bob).displayName()));
    }

    @Test
    void updatesOnlyTheSentActionsAndIgnoresUnknownPlayers() throws IOException {
        UUID alice = UUID.randomUUID();
        ModernPlayerList list = new ModernPlayerList();
        PacketBuffer add = new PacketBuffer().writeByte(ALL_ACTIONS).writeVarInt(1);
        writeFullEntry(add, alice, "Alice", 0, 40, 0, null);
        list.apply(ModernHud.readPlayerInfo(read(add)));

        // latency only, for Alice and for a stranger
        PacketBuffer latency = new PacketBuffer().writeByte(1 << ModernPlayerList.UPDATE_LATENCY).writeVarInt(2)
                .writeUuid(alice).writeVarInt(250).writeUuid(UUID.randomUUID()).writeVarInt(7);
        PacketBuffer in = read(latency);
        list.apply(ModernHud.readPlayerInfo(in));
        assertEquals(0, in.remaining());
        assertEquals(250, list.get(alice).latency());
        assertTrue(list.get(alice).listed(), "fields of other actions keep their values");
        assertEquals(1, list.all().size());

        PacketBuffer remove = new PacketBuffer().writeVarInt(1).writeUuid(alice);
        list.apply(ModernHud.readPlayerInfoRemove(read(remove)));
        assertNull(list.get(alice));
    }

    @Test
    void rejectsLongPlayerNames() {
        PacketBuffer packet = new PacketBuffer().writeByte(1).writeVarInt(1).writeUuid(UUID.randomUUID())
                .writeString("ThisNameIsTooLongForMinecraft").writeVarInt(0);
        assertThrows(IOException.class, () -> ModernHud.readPlayerInfo(read(packet)));
    }

    private static ModernSession.PlayerInfoEntry entry(UUID uuid, String name, int gameMode, int order) {
        return new ModernSession.PlayerInfoEntry(uuid, name, List.of(), gameMode, true, 0, null, order, false);
    }

    @Test
    void sortsAsThePlayerTabOverlay() {
        ModernPlayerList list = new ModernPlayerList();
        UUID spectator = UUID.randomUUID();
        UUID zed = UUID.randomUUID();
        UUID amy = UUID.randomUUID();
        UUID red = UUID.randomUUID();
        UUID first = UUID.randomUUID();
        UUID hidden = UUID.randomUUID();
        list.apply(new ModernSession.PlayerInfo(ALL_ACTIONS, List.of(entry(spectator, "aaron", 3, 0),
                entry(zed, "zed", 0, 0), entry(amy, "Amy", 0, 0), entry(red, "bob", 0, 0),
                entry(first, "yuri", 0, 5),
                new ModernSession.PlayerInfoEntry(hidden, "ghost", List.of(), 0, false, 0, null, 0, false))));
        ModernScoreboard board = new ModernScoreboard();
        board.apply(new ModernSession.Team("red", 0, parameters(12), List.of("bob")));

        List<String> names = list.shown(board).stream().map(ModernPlayerList.Player::name).toList();
        assertEquals(List.of("yuri", "Amy", "zed", "bob", "aaron"), names);
    }

    @Test
    void hidesAnEmptyHeader() {
        ModernPlayerList list = new ModernPlayerList();
        list.apply(new ModernSession.TabListText(text(""), text("play.example.net")));
        assertNull(list.header());
        assertEquals("play.example.net", Text.plain(list.footer()));
    }

    // ---- scoreboard -----------------------------------------------------------------------------------------

    private static ModernSession.TeamParameters parameters(int color) {
        return new ModernSession.TeamParameters(text("Team"), text("[R] "), text(""), 0, 0, color, 1);
    }

    @Test
    void decodesObjectivesScoresAndTeams() throws IOException {
        NbtCompound style = new NbtCompound();
        style.putString("color", "aqua");
        PacketBuffer objective = new PacketBuffer().writeString("kills").writeByte(0).writeUnnamedNbt(text("Kills"))
                .writeVarInt(1).writeBoolean(true).writeVarInt(1).writeUnnamedNbt(style);
        PacketBuffer in = read(objective);
        ModernSession.Objective decoded = HUD.readObjective(in);
        assertEquals(0, in.remaining());
        assertTrue(decoded.hearts());
        assertEquals(1, decoded.format().type());

        PacketBuffer removal = new PacketBuffer().writeString("kills").writeByte(1);
        assertNull(HUD.readObjective(read(removal)).displayName());

        PacketBuffer score = new PacketBuffer().writeString("Steve").writeString("kills").writeVarInt(7)
                .writeBoolean(true).writeUnnamedNbt(new NbtString("Steve!"))
                .writeBoolean(true).writeVarInt(2).writeUnnamedNbt(text("seven"));
        in = read(score);
        ModernSession.Score decodedScore = HUD.readScore(in);
        assertEquals(0, in.remaining());
        assertEquals(7, decodedScore.value());
        assertEquals("seven", Text.plain(decodedScore.format().format(7)));

        PacketBuffer team = new PacketBuffer().writeString("red").writeByte(0).writeUnnamedNbt(text("Red"))
                .writeUnnamedNbt(text("[R] ")).writeUnnamedNbt(text("")).writeVarInt(2).writeVarInt(1)
                .writeBoolean(true).writeVarInt(12).writeByte(3).writeVarInt(2).writeString("Steve")
                .writeString("Alex");
        in = read(team);
        ModernSession.Team decodedTeam = ModernHud.readTeam(in);
        assertEquals(0, in.remaining());
        assertEquals(12, decodedTeam.parameters().color());
        assertEquals(2, decodedTeam.parameters().nameTagVisibility());
        assertEquals(List.of("Steve", "Alex"), decodedTeam.players());

        PacketBuffer leave = new PacketBuffer().writeString("red").writeByte(4).writeVarInt(1).writeString("Alex");
        in = read(leave);
        ModernSession.Team decodedLeave = ModernHud.readTeam(in);
        assertEquals(0, in.remaining());
        assertNull(decodedLeave.parameters());
    }

    private static ModernScoreboard boardWithSidebar() {
        ModernScoreboard board = new ModernScoreboard();
        board.apply(new ModernSession.Objective("kills", 0, text("Kills"), false, null));
        board.apply(new ModernSession.DisplayObjective(ModernScoreboard.SLOT_SIDEBAR, "kills"));
        return board;
    }

    private static void score(ModernScoreboard board, String owner, int value) {
        board.apply(new ModernSession.Score(owner, "kills", value, null, null));
    }

    @Test
    void buildsTheSidebarAsTheHud() {
        ModernScoreboard board = boardWithSidebar();
        score(board, "bob", 3);
        score(board, "Alice", 3);
        score(board, "carol", 9);
        score(board, "#hidden", 100);
        for (int index = 0; index < 20; index++) {
            score(board, "filler" + index, -1);
        }
        ModernScoreboard.Sidebar sidebar = board.sidebar("me");
        assertEquals("Kills", Text.plain(sidebar.title()));
        assertEquals(15, sidebar.lines().size());
        assertEquals("carol", Text.plain(sidebar.lines().get(0).name()));
        assertEquals("Alice", Text.plain(sidebar.lines().get(1).name()), "ties sort by name ignoring case");
        assertEquals("bob", Text.plain(sidebar.lines().get(2).name()));
        assertEquals("§c9", Text.legacy(sidebar.lines().get(0).score()), "the sidebar default is red");
    }

    @Test
    void formatsNamesByTeamAndScoresByFormat() {
        ModernScoreboard board = boardWithSidebar();
        board.apply(new ModernSession.Team("red", 0, parameters(12), List.of("bob")));
        board.apply(new ModernSession.Score("bob", "kills", 4, null, ModernScoreboard.NumberFormat.BLANK));
        board.apply(new ModernSession.Score("amy", "kills", 2, text("Amy", "green"), null));
        ModernScoreboard.Sidebar sidebar = board.sidebar("me");
        assertEquals("§c[R] bob", Text.legacy(sidebar.lines().get(0).name()));
        assertEquals("", Text.legacy(sidebar.lines().get(0).score()));
        assertEquals("§aAmy", Text.legacy(sidebar.lines().get(1).name()));
    }

    @Test
    void prefersTheTeamColourSlot() {
        ModernScoreboard board = boardWithSidebar();
        board.apply(new ModernSession.Objective("reds", 0, text("Reds only"), false, null));
        board.apply(new ModernSession.DisplayObjective(ModernScoreboard.SLOT_TEAM_SIDEBAR + 12, "reds"));
        board.apply(new ModernSession.Team("red", 0, parameters(12), List.of("me")));
        assertEquals("Reds only", Text.plain(board.sidebar("me").title()));
        assertEquals("Kills", Text.plain(board.sidebar("someone else").title()));
    }

    @Test
    void resetsAndRemovesScores() {
        ModernScoreboard board = boardWithSidebar();
        board.apply(new ModernSession.Objective("deaths", 0, text("Deaths"), false, null));
        score(board, "bob", 1);
        board.apply(new ModernSession.Score("bob", "deaths", 2, null, null));
        board.apply(new ModernSession.ScoreReset("bob", "kills"));
        assertTrue(board.sidebar("me").lines().isEmpty());

        score(board, "bob", 1);
        board.apply(new ModernSession.ScoreReset("bob", null));
        board.apply(new ModernSession.DisplayObjective(ModernScoreboard.SLOT_SIDEBAR, "deaths"));
        assertTrue(board.sidebar("me").lines().isEmpty(), "a reset without objective clears every score");

        board.apply(new ModernSession.Objective("deaths", 1, null, false, null));
        assertNull(board.sidebar("me"), "removing an objective clears its slots");
        assertFalse(board.apply(new ModernSession.Score("bob", "deaths", 1, null, null)));
    }

    @Test
    void movesPlayersBetweenTeams() {
        ModernScoreboard board = new ModernScoreboard();
        board.apply(new ModernSession.Team("red", 0, parameters(12), List.of("bob")));
        board.apply(new ModernSession.Team("blue", 0, parameters(9), List.of()));
        board.apply(new ModernSession.Team("blue", 3, null, List.of("bob")));
        assertEquals("blue", board.teamOf("bob").name());
        assertFalse(board.team("red").players().contains("bob"));

        board.apply(new ModernSession.Team("red", 4, null, List.of("bob")));
        assertEquals("blue", board.teamOf("bob").name(), "leaving another team does nothing");
        board.apply(new ModernSession.Team("blue", 1, null, List.of()));
        assertNull(board.teamOf("bob"));
        assertFalse(board.apply(new ModernSession.Team("blue", 2, parameters(1), List.of())));
    }

    @Test
    void showsTheListScore() {
        ModernScoreboard board = new ModernScoreboard();
        board.apply(new ModernSession.Objective("ping", 0, text("Ping"), false, null));
        board.apply(new ModernSession.DisplayObjective(ModernScoreboard.SLOT_LIST, "ping"));
        board.apply(new ModernSession.Score("bob", "ping", 20, null, null));
        assertEquals("§e20", Text.legacy(board.listScore("bob")));
        assertNull(board.listScore("amy"));
    }

    // ---- boss bars and cooldowns ----------------------------------------------------------------------------

    @Test
    void decodesAndEasesBossBars() throws IOException {
        UUID id = UUID.randomUUID();
        PacketBuffer add = new PacketBuffer().writeUuid(id).writeVarInt(0).writeUnnamedNbt(text("Wither"))
                .writeFloat(1.0F).writeVarInt(5).writeVarInt(2).writeByte(5);
        PacketBuffer in = read(add);
        ModernBossBars bars = new ModernBossBars();
        bars.apply(ModernHud.readBossEvent(in), 1000);
        assertEquals(0, in.remaining());
        ModernBossBars.Bar bar = bars.all().iterator().next();
        assertEquals(5, bar.color());
        assertEquals(2, bar.overlay());
        assertTrue(bar.darkenScreen());
        assertFalse(bar.bossMusic());
        assertTrue(bar.worldFog());

        PacketBuffer progress = new PacketBuffer().writeUuid(id).writeVarInt(2).writeFloat(0.5F);
        bars.apply(ModernHud.readBossEvent(read(progress)), 2000);
        assertEquals(1.0F, bar.progress(2000));
        assertEquals(0.75F, bar.progress(2050), 1e-6F);
        assertEquals(0.5F, bar.progress(2200));

        PacketBuffer remove = new PacketBuffer().writeUuid(id).writeVarInt(1);
        bars.apply(ModernHud.readBossEvent(read(remove)), 3000);
        assertTrue(bars.all().isEmpty());

        PacketBuffer bad = new PacketBuffer().writeUuid(id).writeVarInt(9);
        assertThrows(IOException.class, () -> ModernHud.readBossEvent(read(bad)));
    }

    @Test
    void coolsDownByTicks() {
        ModernCooldowns cooldowns = new ModernCooldowns();
        cooldowns.apply(new ModernSession.Cooldown("minecraft:ender_pearl", 20));
        assertEquals(1.0F, cooldowns.remaining("ender_pearl", 0.0F));
        for (int tick = 0; tick < 10; tick++) {
            cooldowns.tick();
        }
        assertEquals(0.5F, cooldowns.remaining("minecraft:ender_pearl", 0.0F));
        assertEquals(0.475F, cooldowns.remaining("ender_pearl", 0.5F), 1e-6F);
        cooldowns.apply(new ModernSession.Cooldown("ender_pearl", 0));
        assertEquals(0.0F, cooldowns.remaining("ender_pearl", 0.0F));
    }

    // ---- legacy text ----------------------------------------------------------------------------------------

    @Test
    void writesLegacyFormattingCodes() {
        NbtCompound root = text("Hi ", "red");
        root.putBoolean("bold", true);
        NbtList extra = new NbtList();
        NbtCompound plain = text("there");
        plain.putBoolean("bold", false);
        extra.add(plain);
        extra.add(text("!", "#55FF56"));
        root.put("extra", extra);
        // "!" turns green and keeps the root's bold; "there" dropped bold, so it starts from a reset
        assertEquals("§c§lHi §r§cthere§a§l!", Text.legacy(root));
        assertEquals("§r", Text.legacy(new NbtString("§r")), "section signs in text pass through");
        assertEquals(-1, Text.colorIndex("#12"));
        assertEquals(0, Text.colorIndex("#010101"));
    }
}
