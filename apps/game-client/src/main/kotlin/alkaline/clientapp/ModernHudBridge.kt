package alkaline.clientapp

import alkaline.config.ConfigSnapshot
import alkaline.protocol.modern.ModernScoreboard
import alkaline.ui.hud.HudBossBar
import alkaline.ui.hud.HudChat
import alkaline.ui.hud.HudFrame
import alkaline.ui.hud.HudPlayer
import alkaline.ui.hud.HudScore

/**
 * Builds the HUD's [HudFrame] from a [ModernPlay] once per tick: vitals, experience, chat, titles, the action
 * bar, the tab list, the sidebar and boss bars. The hotbar, armor and effects stay empty until 26.3 items and
 * entities are drawn.
 */
class ModernHudBridge {
    private var chatOwner: ModernPlay? = null
    private var chatVersion = -1
    private var chatStacked = false
    private var chatCache = emptyList<HudChat>()

    private var playersVersion = -1
    private var boardVersion = -1
    private var sidebarVersion = -1
    private var playerRows = emptyList<HudPlayer>()
    private var sidebarTitle: String? = null
    private var sidebarRows = emptyList<HudScore>()

    fun frame(
        play: ModernPlay, settings: ConfigSnapshot, fps: Int, server: String, leftCps: Int, rightCps: Int, keys: Int,
        showPlayers: Boolean, stackChat: Boolean,
    ): HudFrame {
        val movement = play.movement()
        val board = play.scoreboard()
        if (board.version() != sidebarVersion) {
            sidebarVersion = board.version()
            val sidebar = board.sidebar(play.selfName())
            sidebarTitle = sidebar?.title()?.let(ModernPlay::legacy)
            sidebarRows = sidebar?.lines()?.map { HudScore(ModernPlay.legacy(it.name()), 0, ModernPlay.legacy(it.score())) }
                ?: emptyList()
        }
        val now = System.currentTimeMillis()
        return HudFrame(
            fps = fps,
            x = movement.x(),
            y = movement.y(),
            z = movement.z(),
            yaw = play.yaw(),
            speed = play.speed(),
            ping = play.players().get(play.self())?.latency() ?: -1,
            server = server,
            leftCps = leftCps,
            rightCps = rightCps,
            keys = keys,
            keyLabels = keyLabels(settings),
            health = play.health(),
            food = play.food(),
            saturation = play.saturation(),
            experience = play.experience(),
            level = play.level(),
            gameMode = play.gameMode(),
            selected = play.selected(),
            sidebarTitle = sidebarTitle,
            sidebar = sidebarRows,
            chat = chatLines(play, stackChat),
            title = play.title(),
            subtitle = play.subtitle(),
            titleAlpha = play.titleAlpha(0f),
            actionBar = play.actionBar(),
            actionBarAlpha = play.actionBarAlpha(0f),
            players = if (showPlayers) playerRows(play, board) else emptyList(),
            showPlayers = showPlayers,
            playerListHeader = play.header(),
            playerListFooter = play.footer(),
            bossBars = play.bars().map {
                HudBossBar(ModernPlay.legacy(it.name()), it.progress(now), it.color(), ModernPlay.notches(it.overlay()))
            },
            tick = play.ticks(),
        )
    }

    /** PlayerTabOverlay's rows: the display name, else the name in its team's colours and affixes. */
    private fun playerRows(play: ModernPlay, board: ModernScoreboard): List<HudPlayer> {
        val list = play.players()
        if (list.version() != playersVersion || board.version() != boardVersion) {
            playersVersion = list.version()
            boardVersion = board.version()
            playerRows = list.shown(board).map { player ->
                val display = player.displayName()
                val name = if (display != null) ModernPlay.legacy(display)
                else board.teamOf(player.name())?.let { ModernPlay.legacy(it.format(literal(player.name()))) }
                    ?: player.name()
                HudPlayer(name, player.latency(), player.gameMode() == 3)
            }
        }
        return playerRows
    }

    /** Every kept chat line, rebuilt only when one arrives; with [stack], a run of identical lines is one. */
    private fun chatLines(play: ModernPlay, stack: Boolean): List<HudChat> {
        if (play !== chatOwner || play.chatVersion() != chatVersion || stack != chatStacked) {
            chatOwner = play
            chatVersion = play.chatVersion()
            chatStacked = stack
            val lines = ArrayList<HudChat>(play.chat().size)
            var previous: String? = null
            for (line in play.chat()) { // newest first
                if (stack && line.text() == previous) {
                    lines[lines.lastIndex] = lines.last().copy(repeats = lines.last().repeats + 1)
                    continue
                }
                previous = line.text()
                lines += HudChat(line.text(), line.tick(), line.serial())
            }
            chatCache = lines
        }
        return chatCache
    }

    private fun literal(text: String): alkaline.game.data.nbt.NbtCompound =
        alkaline.game.data.nbt.NbtCompound().apply { putString("text", text) }
}
