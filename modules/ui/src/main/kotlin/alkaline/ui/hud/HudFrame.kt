package alkaline.ui.hud

import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/** An item in a HUD slot: its sprite (path under textures/, without .png), stack size, wear and glint. */
@Immutable
data class HudItem(
    val icon: String?,
    val count: Int,
    /** Remaining durability 0..1, or -1 for items that do not wear. */
    val durability: Float = -1f,
    val glint: Boolean = false,
    /** Which glint the game draws over the icon (see the game's ItemCatalog.glintStyle), when [glint] is set. */
    val glintStyle: Int = 0,
    /** Uses left before it breaks, or -1 for items that do not wear. */
    val usesLeft: Int = -1,
)

/** The player being fought (Target HUD): name (§ formatted), health, distance in blocks, armor helmet first. */
@Immutable
data class HudTarget(
    val name: String,
    val health: Float,
    val maxHealth: Float,
    val distance: Float,
    val armor: List<HudItem?>,
    val held: HudItem?,
)

/** A kind of item the Item counter tracks, shown with one of the carried stacks, and how many are carried. */
@Immutable
data class HudCount(val item: HudItem, val count: Int)

/** An active potion effect: vanilla's English name, level (1 = I), ticks left and its icon (sheet index or modern sprite). */
@Immutable
data class HudEffect(val name: String, val level: Int, val ticks: Int, val iconIndex: Int, val iconTexture: String? = null)

/**
 * One sidebar line (§ formatted) and its score. [scoreText] (§ formatted) replaces the red number where the
 * server formats its scores (26.3's number formats; "" hides it).
 */
@Immutable
data class HudScore(val text: String, val score: Int, val scoreText: String? = null)

/**
 * A boss bar (26.3 can show several): its name (§ formatted), progress 0..1, colour (0 pink, 1 blue, 2 red,
 * 3 green, 4 yellow, 5 purple, 6 white) and notches (0 solid, else 6, 10, 12 or 20 segments).
 */
@Immutable
data class HudBossBar(val name: String, val progress: Float, val color: Int, val notches: Int, val id: Long = 0L)

/** A player list row: name (§ formatted), latency in ms, and whether they spectate. */
@Immutable
data class HudPlayer(val name: String, val ping: Int, val spectator: Boolean)

/** A chat line (§ formatted) and how long ago it arrived, in ticks. */
@Immutable
data class HudChat(
    val text: String,
    val ageTicks: Long,
    /** Arrival order; unique within a session. */
    val serial: Long = 0,
    val actions: List<HudChatAction> = emptyList(),
    /** How many identical lines in a row this one stands for (the Chat module's Stack repeats option). */
    val repeats: Int = 1,
)

/**
 * What the visible characters [start] until [end] of a chat line do: [click] (`run_command`, `suggest_command` or
 * `open_url`) with [value], a [hover] text (§ formatted), and the [insertion] Shift-click types.
 */
@Immutable
data class HudChatAction(
    val start: Int,
    val end: Int,
    val click: String?,
    val value: String?,
    val hover: String?,
    val insertion: String?,
)

/** The vanilla screen an open container uses: the player's inventory, or one of the windows servers open. */
enum class ContainerKind {
    INVENTORY, CHEST, DISPENSER, HOPPER, FURNACE, BREWING_STAND, CRAFTING_TABLE, ENCHANTING_TABLE, ANVIL, BEACON,
    VILLAGER, HORSE,
}

/** One enchanting table offer: its level cost, the hint (§ formatted), and whether it can be taken now. */
@Immutable
data class EnchantOffer(val levels: Int, val hint: String, val enabled: Boolean)

/** One villager trade: what it costs, what it gives, and whether it is used up for now. */
@Immutable
data class TradeOffer(val first: HudItem?, val second: HudItem?, val result: HudItem?, val disabled: Boolean)

/**
 * The open container screen: which kind, its title (§ formatted), and every slot (its own first, then the
 * player's 27 main and 9 hotbar slots; the inventory is its 45 window slots), drag previews applied. The other
 * fields are the kind's own state; they keep their defaults elsewhere.
 */
@Immutable
data class ContainerView(
    val kind: ContainerKind,
    val title: String,
    val slots: List<HudItem?>,
    /** Slots before the player's 36 (all 45 for the inventory). */
    val ownSlots: Int,
    /** Furnace cooking or brewing progress 0..1. */
    val progress: Float = 0f,
    /** Furnace fuel left 0..1 (0 when not burning). */
    val fuel: Float = 0f,
    val enchantments: List<EnchantOffer> = emptyList(),
    /** Anvil cost in levels (0 for none), whether the player can pay it, and the name the result gets. */
    val repairCost: Int = 0,
    val repairAffordable: Boolean = true,
    val repairTooExpensive: Boolean = false,
    /** The anvil input's name, to start the rename field from; null while it is empty. */
    val itemName: String? = null,
    /** The anvil input's own name without a custom one (renaming to it clears the custom name). */
    val itemDefaultName: String? = null,
    val trades: List<TradeOffer> = emptyList(),
    val trade: Int = 0,
    /** Beacon pyramid levels 0..4 and the effect ids in force (0 for none). */
    val beaconLevels: Int = 0,
    val beaconPrimary: Int = 0,
    val beaconSecondary: Int = 0,
    val horseChest: Boolean = false,
    val horseArmor: Boolean = false,
)

/**
 * Everything the in-game HUD shows, as one immutable value the client publishes on the UI thread (at most once
 * per tick, and only when something changed). Text fields carry Minecraft's § formatting codes.
 */
@Immutable
data class HudFrame(
    val fps: Int = 0,
    val x: Double = 0.0,
    val y: Double = 0.0,
    val z: Double = 0.0,
    /** The look direction's yaw in degrees (0 = south, 90 = west, as Minecraft). */
    val yaw: Float = 0f,
    /** Horizontal speed in blocks per second. */
    val speed: Float = 0f,
    val ping: Int = -1,
    val server: String = "",
    val leftCps: Int = 0,
    val rightCps: Int = 0,
    /** Held inputs, see the KEY_ constants. */
    val keys: Int = 0,
    /** Labels for the keystrokes keys: forward, left, back, right, jump. */
    val keyLabels: List<String> = listOf("W", "A", "S", "D", "Space"),
    val health: Float = 20f,
    val maxHealth: Float = 20f,
    val hardcore: Boolean = false,
    /** Ticks left of the hurt flash (the hearts blink while hurt). */
    val hurtTicks: Int = 0,
    val food: Int = 20,
    /** Food saturation; at zero the food icons shake. */
    val saturation: Float = 5f,
    /** Absorption (golden hearts), in half hearts. */
    val absorption: Float = 0f,
    /** Effects that change the status icons: 1 poison, 2 wither (hearts); hunger (food); regeneration (a wave). */
    val heartEffect: Int = 0,
    val hungerEffect: Boolean = false,
    val regeneration: Boolean = false,
    /** Riding: vanilla hides the food bar. */
    val riding: Boolean = false,
    val armor: Int = 0,
    /** Air ticks, 300 when full; bubbles show below that. */
    val air: Int = 300,
    val experience: Float = 0f,
    val level: Int = 0,
    /** 0 survival, 1 creative, 2 adventure, 3 spectator. */
    val gameMode: Int = 0,
    val hotbar: List<HudItem?> = List(9) { null },
    val selected: Int = 0,
    val effects: List<HudEffect> = emptyList(),
    val sidebarTitle: String? = null,
    val sidebar: List<HudScore> = emptyList(),
    val chat: List<HudChat> = emptyList(),
    val title: String = "",
    val subtitle: String = "",
    val titleAlpha: Float = 0f,
    val actionBar: String = "",
    val actionBarAlpha: Float = 0f,
    val players: List<HudPlayer> = emptyList(),
    /** Boss bars, top first. */
    val bossBars: List<HudBossBar> = emptyList(),
    /** Whether the player list is held open (Tab). */
    val showPlayers: Boolean = false,
    /** How the player moves for the toggle sprint & sneak readout ("Sprinting (Toggled)"...), "" when walking. */
    val movementStatus: String = "",
    /** The player list's header and footer (§ formatted, "" for none). */
    val playerListHeader: String = "",
    val playerListFooter: String = "",
    /** The current tick, for chat fading. */
    val tick: Long = 0,
    /** The open container screen, or null. */
    val container: ContainerView? = null,
    /** The stack on the cursor while a container is open. */
    val cursor: HudItem? = null,
    /** Slots a drag in progress covers. */
    val dragged: Set<Int> = emptySet(),
    /** Tooltip lines (§ formatted) of the hovered slot's item while the cursor is empty. */
    val tooltip: List<String> = emptyList(),
    /** Blocks the last landed hit reached, or -1 before the first. */
    val reach: Float = -1f,
    /** Hits landed in a row without being hit. */
    val combo: Int = 0,
    val target: HudTarget? = null,
    /** Worn armor, helmet first (null for an empty slot). */
    val armorPieces: List<HudItem?> = List(4) { null },
    val held: HudItem? = null,
    val itemCounts: List<HudCount> = emptyList(),
    /** Offhand stack in modern versions, or null when empty / legacy. */
    val offhand: HudItem? = null,
    /** Attack recharge progress 0..1 in modern versions (1 when ready). */
    val attackCooldown: Float = 1f,
    /** Powder snow / Deep Freeze frost progress 0..1. */
    val freezing: Float = 0f,
) {
    companion object {
        const val KEY_FORWARD = 1
        const val KEY_LEFT = 2
        const val KEY_BACK = 4
        const val KEY_RIGHT = 8
        const val KEY_JUMP = 16
        const val KEY_ATTACK = 32
        const val KEY_USE = 64

        /** What the HUD editor shows when the game has nothing to show yet, so every element can be placed. */
        @JvmField
        val SAMPLE = HudFrame(
            fps = 240, x = 128.5, y = 64.0, z = -42.3, yaw = 135f, speed = 5.6f, ping = 42,
            server = "play.example.net", leftCps = 12, rightCps = 4, keys = KEY_FORWARD or KEY_ATTACK,
            health = 15f, food = 17, armor = 14, air = 200, experience = 0.4f, level = 12,
            hotbar = listOf(
                HudItem("items/diamond_sword", 1, 0.8f, true), HudItem("items/bow", 1), HudItem("items/golden_apple", 6),
                HudItem("items/ender_pearl", 16), null, HudItem("items/water_bucket", 1), null, null,
                HudItem("items/cooked_beef", 64),
            ),
            selected = 0,
            effects = listOf(HudEffect("Speed", 2, 1820, 0), HudEffect("Strength", 1, 600, 4)),
            sidebarTitle = "§e§lALKALINE", sidebar = listOf(HudScore("§7Kills: §a12", 3), HudScore("§7Map: §fCastle", 2),
                HudScore("§bplay.example.net", 1)),
            chat = listOf(HudChat("§e[Server] §fWelcome to Alkaline.", 0), HudChat("§7Steve: gg", 0)),
            movementStatus = "Sprinting (Toggled)",
            reach = 2.94f, combo = 4,
            target = HudTarget("§cSteve", 13f, 20f, 2.8f, listOf(HudItem("items/diamond_helmet", 1),
                HudItem("items/iron_chestplate", 1), HudItem("items/iron_leggings", 1), HudItem("items/diamond_boots", 1)),
                HudItem("items/diamond_sword", 1, glint = true)),
            armorPieces = listOf(HudItem("items/diamond_helmet", 1, 0.9f, usesLeft = 327),
                HudItem("items/diamond_chestplate", 1, 0.95f, usesLeft = 503), HudItem("items/diamond_leggings", 1, usesLeft = 495),
                HudItem("items/diamond_boots", 1, 0.7f, usesLeft = 300)),
            held = HudItem("items/diamond_sword", 1, 0.8f, true, usesLeft = 1250),
            itemCounts = listOf(HudCount(HudItem("items/golden_apple", 6), 6), HudCount(HudItem("items/ender_pearl", 16), 16),
                HudCount(HudItem("items/arrow", 64), 128)),
        )
    }
}

@Immutable
data class HudReadouts(
    val fps: Int = 0,
    val x: Double = 0.0,
    val y: Double = 0.0,
    val z: Double = 0.0,
    val yaw: Float = 0f,
    val speed: Float = 0f,
    val ping: Int = -1,
    val server: String = "",
    val leftCps: Int = 0,
    val rightCps: Int = 0,
    val keys: Int = 0,
    val keyLabels: List<String> = listOf("W", "A", "S", "D", "Space"),
    val movementStatus: String = "",
    val reach: Float = -1f,
    val combo: Int = 0,
)

@Immutable
data class HudVitals(
    val health: Float = 20f,
    val maxHealth: Float = 20f,
    val hardcore: Boolean = false,
    val hurtTicks: Int = 0,
    val food: Int = 20,
    val saturation: Float = 5f,
    val absorption: Float = 0f,
    val heartEffect: Int = 0,
    val hungerEffect: Boolean = false,
    val regeneration: Boolean = false,
    val riding: Boolean = false,
    val armor: Int = 0,
    val air: Int = 300,
    val experience: Float = 0f,
    val level: Int = 0,
    val gameMode: Int = 0,
    val freezing: Float = 0f,
    val tick: Long = 0,
)

@Immutable
data class HudHotbar(
    val hotbar: List<HudItem?> = List(9) { null },
    val selected: Int = 0,
    val offhand: HudItem? = null,
    val attackCooldown: Float = 1f,
)

@Immutable
data class HudArmor(
    val armorPieces: List<HudItem?> = List(4) { null },
    val held: HudItem? = null,
    val itemCounts: List<HudCount> = emptyList(),
)

@Immutable
data class HudScoreboard(
    val sidebarTitle: String? = null,
    val sidebar: List<HudScore> = emptyList(),
)

@Immutable
data class HudChatSlice(
    val chat: List<HudChat> = emptyList(),
    val tick: Long = 0,
)

@Immutable
data class HudOverlaysSlice(
    val title: String = "",
    val subtitle: String = "",
    val titleAlpha: Float = 0f,
    val actionBar: String = "",
    val actionBarAlpha: Float = 0f,
    val players: List<HudPlayer> = emptyList(),
    val showPlayers: Boolean = false,
    val playerListHeader: String = "",
    val playerListFooter: String = "",
    val bossBars: List<HudBossBar> = emptyList(),
    val hurtTicks: Int = 0,
    val freezing: Float = 0f,
)

/**
 * The HUD's live values split into independent state slices so updating one widget does not recompose others.
 * Assigning [frame] updates only the slices whose contents actually changed.
 */
class HudState {
    private var rawFrame by mutableStateOf(HudFrame())

    var readouts by mutableStateOf(HudReadouts())
        private set
    var vitals by mutableStateOf(HudVitals())
        private set
    var hotbar by mutableStateOf(HudHotbar())
        private set
    var potions by mutableStateOf<List<HudEffect>>(emptyList())
        private set
    var armor by mutableStateOf(HudArmor())
        private set
    var target by mutableStateOf<HudTarget?>(null)
        private set
    var scoreboard by mutableStateOf(HudScoreboard())
        private set
    var chat by mutableStateOf(HudChatSlice())
        private set
    var overlays by mutableStateOf(HudOverlaysSlice())
        private set

    var frame: HudFrame
        get() = rawFrame
        set(next) {
            rawFrame = next
            val nextReadouts = HudReadouts(
                next.fps, next.x, next.y, next.z, next.yaw, next.speed, next.ping, next.server,
                next.leftCps, next.rightCps, next.keys, next.keyLabels, next.movementStatus, next.reach, next.combo,
            )
            if (nextReadouts != readouts) readouts = nextReadouts

            val nextVitals = HudVitals(
                next.health, next.maxHealth, next.hardcore, next.hurtTicks, next.food, next.saturation,
                next.absorption, next.heartEffect, next.hungerEffect, next.regeneration, next.riding,
                next.armor, next.air, next.experience, next.level, next.gameMode, next.freezing, next.tick,
            )
            if (nextVitals != vitals) vitals = nextVitals

            val nextHotbar = HudHotbar(next.hotbar, next.selected, next.offhand, next.attackCooldown)
            if (nextHotbar != hotbar) hotbar = nextHotbar

            if (next.effects != potions) potions = next.effects

            val nextArmor = HudArmor(next.armorPieces, next.held, next.itemCounts)
            if (nextArmor != armor) armor = nextArmor

            if (next.target != target) target = next.target

            val nextScoreboard = HudScoreboard(next.sidebarTitle, next.sidebar)
            if (nextScoreboard != scoreboard) scoreboard = nextScoreboard

            val nextChat = HudChatSlice(next.chat, next.tick)
            if (nextChat != chat) chat = nextChat

            val nextOverlays = HudOverlaysSlice(
                next.title, next.subtitle, next.titleAlpha, next.actionBar, next.actionBarAlpha,
                next.players, next.showPlayers, next.playerListHeader, next.playerListFooter,
                next.bossBars, next.hurtTicks, next.freezing,
            )
            if (nextOverlays != overlays) overlays = nextOverlays
        }
}
