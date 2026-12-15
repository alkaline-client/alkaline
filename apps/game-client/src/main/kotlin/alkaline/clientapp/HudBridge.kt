package alkaline.clientapp

import alkaline.client.modules.Modules
import alkaline.client.settings.ClientSettings
import alkaline.config.ConfigSnapshot
import alkaline.game.inventory.Inventory
import alkaline.game.inventory.ItemStack
import alkaline.game.inventory.Items
import alkaline.game.inventory.Window
import alkaline.ui.hud.ContainerKind
import alkaline.ui.hud.ContainerView
import alkaline.ui.hud.EnchantOffer
import alkaline.ui.hud.HudChat
import alkaline.ui.hud.HudChatAction
import alkaline.ui.hud.HudCount
import alkaline.ui.hud.HudEffect
import alkaline.ui.hud.HudFrame
import alkaline.ui.hud.HudItem
import alkaline.ui.hud.HudPlayer
import alkaline.ui.hud.HudScore
import alkaline.ui.hud.HudSprites
import alkaline.ui.hud.TradeOffer
import kotlin.math.floor
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Builds the HUD's [HudFrame] from the game state on the render thread, once per tick: the player's vitals and
 * inventory, effects, scoreboard, chat, titles, the player list and the readouts modules show. Item icons come
 * from the [ItemCatalog] the world draws with.
 */
class HudBridge(private val catalog: ItemCatalog, private val sprites: HudSprites, private val chatText: ChatText) {
    private val rendered = HashMap<String, alkaline.renderer.image.RgbaImage>()
    private val names = ItemNames(chatText)

    private var chatOwner: PlaySession? = null
    private var chatVersion = -1
    private var chatStacked = false
    private var chatCache = emptyList<HudChat>()

    // HUD rows derived from the scoreboard and player list, rebuilt only when their owners' versions move
    private var sidebarSource: alkaline.game.state.Scoreboard.Sidebar? = null
    private var sidebarRows = emptyList<HudScore>()
    private var playersSource: List<alkaline.game.state.PlayerList.Player>? = null
    private var playersBoardVersion = -1
    private var playerRows = emptyList<HudPlayer>()

    private var cachedSettings: ConfigSnapshot? = null
    private var cachedKeyLabels = emptyList<String>()
    private var lastPublishedTick = 0L
    private var hadFadingChat = false

    private var invOwner: Inventory? = null
    private val lastInvSlots = arrayOfNulls<ItemStack>(Inventory.SLOTS)
    private var lastInvSelected = -1
    private var lastInvNeedsIcons = false
    private var lastShowItems = false
    private var cachedHotbar: List<HudItem?> = List(9) { null }
    private var cachedArmor: List<HudItem?> = List(4) { null }
    private var cachedHeld: HudItem? = null
    private var cachedCounts: List<HudCount> = emptyList()

    private var tooltipContainer: Any? = null
    private var tooltipHovered = -1
    private var tooltipStack: ItemStack? = null
    private var tooltipCursor: ItemStack? = null
    private var cachedTooltip: List<String> = emptyList()

    private fun cachedKeyLabels(settings: ConfigSnapshot): List<String> {
        if (settings !== cachedSettings) {
            cachedSettings = settings
            cachedKeyLabels = keyLabels(settings)
        }
        return cachedKeyLabels
    }

    /**
     * Advances the published HUD tick only when a visible tick-driven animation is active (fading chat, hurt
     * flash, regeneration wave, low-health heart shake, or starving hunger shake) or on the exact tick the last
     * fading chat line expires. Idle ticks keep the previous tick so [HudFrame.equals] suppresses no-op Compose
     * recompositions and CPU rasters (F06).
     */
    private fun effectiveTick(
        rawTick: Long, chat: List<HudChat>, chatFadeSeconds: Int, chatLines: Int,
        hurtTicks: Int, regeneration: Boolean, health: Float, saturation: Float,
    ): Long {
        val fadeTicks = chatFadeSeconds * 20L
        var fading = false
        val limit = minOf(chat.size, chatLines)
        for (i in 0 until limit) {
            if (rawTick - chat[i].ageTicks < fadeTicks) {
                fading = true
                break
            }
        }
        val needsTick = fading || hadFadingChat || hurtTicks > 0 || regeneration
            || (health > 0f && health <= 4f) || saturation <= 0f
        hadFadingChat = fading
        if (needsTick) {
            lastPublishedTick = rawTick
        }
        return lastPublishedTick
    }

    private fun sidebarRows(sidebar: alkaline.game.state.Scoreboard.Sidebar?): List<HudScore> {
        if (sidebar !== sidebarSource) {
            sidebarSource = sidebar
            sidebarRows = sidebar?.lines()?.map { HudScore(it.text(), it.score()) } ?: emptyList()
        }
        return sidebarRows
    }

    /** The first 80 listed players in tab order; [PlayerList.sorted] returns the same list until something changes. */
    private fun playerRows(play: PlaySession, chat: ChatText): List<HudPlayer> {
        val board = play.scoreboard()
        val sorted = play.players().sorted(board)
        if (sorted !== playersSource || board.version() != playersBoardVersion) {
            playersSource = sorted
            playersBoardVersion = board.version()
            playerRows = sorted.take(80).map { entry ->
                HudPlayer(entry.displayNameJson()?.let(chat::legacy) ?: board.format(entry.name() ?: "?"),
                    entry.ping(), entry.gameMode() == 3)
            }
        }
        return playerRows
    }

    /**
     * Every kept chat line, rebuilt only when one arrives: the open chat scrolls through all of them. With [stack],
     * a run of identical lines is one line that counts them, keeping the newest one's arrival.
     */
    private fun chatLines(play: PlaySession, stack: Boolean): List<HudChat> {
        if (play !== chatOwner || play.chatVersion() != chatVersion || stack != chatStacked) {
            chatOwner = play
            chatVersion = play.chatVersion()
            chatStacked = stack
            val lines = ArrayList<HudChat>(play.chat().size)
            var previous: PlaySession.ChatLine? = null
            for (line in play.chat()) { // newest first
                if (stack && previous != null && line.text() == previous.text() && line.actions() == previous.actions()) {
                    lines[lines.lastIndex] = lines.last().copy(repeats = lines.last().repeats + 1)
                    continue
                }
                previous = line
                lines += HudChat(line.text(), line.tick(), line.serial(), line.actions().map {
                    HudChatAction(it.start(), it.end(), it.click(), it.value(), it.hover(), it.insertion())
                })
            }
            chatCache = lines
        }
        return chatCache
    }

    fun frame(
        play: PlaySession, settings: ConfigSnapshot, fps: Int, server: String, leftCps: Int, rightCps: Int,
        keys: Int, showPlayers: Boolean, chat: ChatText, movementStatus: String = "", targetKeepMillis: Long = 5000L,
        stackChat: Boolean = true, chatFadeSeconds: Int = 10, chatLines: Int = 10, profile: ConfigSnapshot? = null,
    ): HudFrame {
        val now = System.currentTimeMillis()
        val combat = play.combat()
        val player = play.player()
        val inventory = play.inventory()
        val containerOpen = play.containerOpen()

        val showFps = profile == null || profile.get(Modules.FPS.enabled())
        val showCoords = profile == null || profile.get(Modules.COORDINATES.enabled())
        val showFacing = showCoords && (profile == null || profile.get(Modules.COORDINATES_FACING))
        val showSpeed = profile == null || profile.get(Modules.SPEED.enabled())
        val showPing = profile == null || profile.get(Modules.PING.enabled())
        val showServer = profile == null || profile.get(Modules.SERVER.enabled())
        val showKeystrokes = profile == null || profile.get(Modules.KEYSTROKES.enabled())
        val showCps = (profile == null || profile.get(Modules.CPS.enabled()))
            || (showKeystrokes && (profile == null || (profile.get(Modules.KEYSTROKES_MOUSE) && profile.get(Modules.KEYSTROKES_CPS))))
        val showPotions = profile == null || profile.get(Modules.POTIONS.enabled())
        val showScoreboard = profile == null || profile.get(Modules.SCOREBOARD.enabled())
        val showTarget = profile == null || profile.get(Modules.TARGET.enabled())
        val showArmor = profile == null || profile.get(Modules.ARMOR.enabled())
        val showItems = profile == null || profile.get(Modules.ITEMS.enabled())
        val showToggleSprint = profile == null
            || (profile.get(Modules.TOGGLE_SPRINT.enabled()) && profile.get(Modules.TOGGLE_SPRINT_READOUT))
        val showReach = profile == null || profile.get(Modules.REACH.enabled())
        val showCombo = profile == null || profile.get(Modules.COMBO.enabled())
        val showHotbar = containerOpen || profile == null || profile.get(Modules.HOTBAR.enabled())
        val showStatus = profile == null || profile.get(Modules.STATUS.enabled())

        refreshInventory(inventory, showItems)

        val dx = player.x - player.previousX
        val dz = player.z - player.previousZ
        val rawSpeed = if (showSpeed) (sqrt(dx * dx + dz * dz) * 20.0).toFloat() else 0f
        val quantizedSpeed = if (showSpeed) (rawSpeed * 10f).roundToInt() / 10f else 0f
        val quantizedYaw = if (showFacing) Math.floorMod((player.yaw / 45f).roundToInt(), 8) * 45f else 0f
        val sidebar = if (showScoreboard) play.scoreboard().sidebar() else null
        val listed = if (showPing) play.players() else null
        val chatItems = chatLines(play, stackChat)
        val regen = play.amplifier(10) >= 0
        val sat = play.saturation()
        val effects = if (showPotions) {
            play.effects().values.map { effect ->
                // Effects display M:SS (whole seconds); quantizing avoids 20 Hz recomposition while potions tick.
                HudEffect(EFFECT_NAMES.getOrElse(effect.id()) { "Effect ${effect.id()}" }, effect.amplifier() + 1,
                    (effect.ticksLeft() / 20) * 20, EFFECT_ICONS.getOrElse(effect.id()) { -1 })
            }
        } else emptyList()
        return HudFrame(
            fps = if (showFps) fps else 0,
            x = if (showCoords) floor(player.x) else 0.0,
            y = if (showCoords) floor(player.y) else 0.0,
            z = if (showCoords) floor(player.z) else 0.0,
            yaw = quantizedYaw,
            speed = quantizedSpeed,
            ping = if (listed != null) listed.get(play.self())?.ping() ?: -1 else -1,
            server = if (showServer) server else "",
            leftCps = if (showCps) leftCps else 0,
            rightCps = if (showCps) rightCps else 0,
            keys = if (showKeystrokes) keys else 0,
            keyLabels = if (showKeystrokes) cachedKeyLabels(settings) else DEFAULT_KEY_LABELS,
            health = if (showStatus) player.health else 20f,
            hurtTicks = player.hurtTime,
            food = if (showStatus) player.food else 20,
            saturation = sat,
            maxHealth = if (showStatus) play.maxHealth() else 20f,
            absorption = if (showStatus) play.absorption() else 0f,
            heartEffect = if (showStatus) (if (play.amplifier(19) >= 0) 1 else if (play.amplifier(20) >= 0) 2 else 0) else 0,
            hungerEffect = if (showStatus) play.amplifier(17) >= 0 else false,
            regeneration = regen,
            riding = if (showStatus) play.riding() else false,
            armor = if (showStatus) inventory.armorPoints() else 0,
            air = if (showStatus) play.air() else 300,
            experience = if (showStatus) play.experience() else 0f,
            level = if (showStatus) play.level() else 0,
            gameMode = play.gameMode(),
            hotbar = if (showHotbar) cachedHotbar else EMPTY_HOTBAR,
            selected = inventory.selected(),
            effects = effects,
            sidebarTitle = sidebar?.title(),
            sidebar = if (showScoreboard) sidebarRows(sidebar) else emptyList(),
            chat = chatItems,
            title = play.title(),
            subtitle = play.subtitle(),
            titleAlpha = play.titleAlpha(0f),
            actionBar = play.actionBar(),
            actionBarAlpha = play.actionBarAlpha(0f),
            players = if (showPlayers) playerRows(play, chat) else emptyList(),
            showPlayers = showPlayers,
            tick = effectiveTick(play.ticks(), chatItems, chatFadeSeconds, chatLines, player.hurtTime, regen,
                player.health, sat),
            container = if (containerOpen) container(play) else null,
            cursor = if (containerOpen) cursorItem(play) else null,
            dragged = if (containerOpen) dragged(play) else emptySet(),
            tooltip = if (containerOpen) tooltip(play) else emptyList(),
            movementStatus = if (showToggleSprint) movementStatus else "",
            playerListHeader = if (showPlayers) play.playerListHeader() else "",
            playerListFooter = if (showPlayers) play.playerListFooter() else "",
            reach = if (showReach) combat.reach().toFloat() else -1f,
            combo = if (showCombo) combat.combo(now) else 0,
            target = if (showTarget) target(play, combat.target(now, targetKeepMillis)) else null,
            armorPieces = if (showArmor) cachedArmor else EMPTY_ARMOR,
            held = if (showArmor) cachedHeld else null,
            itemCounts = if (showItems) cachedCounts else emptyList(),
        )
    }

    private fun refreshInventory(inventory: Inventory, showItems: Boolean) {
        val selected = inventory.selected()
        var dirty = invOwner !== inventory || lastInvNeedsIcons || (showItems && !lastShowItems)
        if (!dirty) {
            for (slot in 0 until Inventory.SLOTS) {
                if (lastInvSlots[slot] !== inventory.slot(slot)) {
                    dirty = true
                    break
                }
            }
        }
        if (dirty) {
            invOwner = inventory
            for (slot in 0 until Inventory.SLOTS) {
                lastInvSlots[slot] = inventory.slot(slot)
            }
            lastInvSelected = selected
            lastShowItems = showItems
            var pending = false
            val hotbar = List(9) { slot ->
                val stack = inventory.hotbar(slot)
                item(stack).also { if (stack != null && it?.icon == null) pending = true }
            }
            val armor = List(4) { piece ->
                val stack = inventory.armor(3 - piece)
                item(stack).also { if (stack != null && it?.icon == null) pending = true }
            }
            val heldStack = inventory.held()
            val held = item(heldStack).also { if (heldStack != null && it?.icon == null) pending = true }
            cachedHotbar = hotbar
            cachedArmor = armor
            cachedHeld = held
            cachedCounts = if (showItems) counts(inventory) else emptyList()
            lastInvNeedsIcons = pending
        } else if (lastInvSelected != selected) {
            lastInvSelected = selected
            val heldStack = inventory.held()
            cachedHeld = item(heldStack)
            if (heldStack != null && cachedHeld?.icon == null) {
                lastInvNeedsIcons = true
            }
        }
    }

    /** The Target HUD's player: its tab-list name with team colors, health from its metadata, and its armor. */
    private fun target(play: PlaySession, id: Int): alkaline.ui.hud.HudTarget? {
        if (id < 0) return null
        val entity = play.entities().get(id) ?: return null
        if (entity.dead) return null
        val player = play.player()
        val name = play.players().get(entity.uuid)?.name() ?: "Player"
        val dx = entity.x - player.x
        val dy = entity.y - player.y
        val dz = entity.z - player.z
        val dist = (sqrt(dx * dx + dy * dy + dz * dz).toFloat() * 10f).roundToInt() / 10f
        return alkaline.ui.hud.HudTarget(
            play.scoreboard().format(name), entity.health(), if (entity.maxHealth > 0f) entity.maxHealth else 20f,
            dist,
            listOf(4, 3, 2, 1).map { item(entity.equipment[it]) }, item(entity.equipment[0]),
        )
    }

    /** The Item counter's kinds that the player carries, in a fixed order, each with its first stack's icon. */
    private fun counts(inventory: Inventory): List<alkaline.ui.hud.HudCount> {
        val totals = IntArray(COUNTED.size)
        val first = arrayOfNulls<ItemStack>(COUNTED.size)
        for (slot in Inventory.FIRST_MAIN until Inventory.SLOTS) {
            val stack = inventory.slot(slot) ?: continue
            val kind = COUNTED.indexOfFirst { it(stack) }
            if (kind >= 0) {
                totals[kind] += stack.count()
                if (first[kind] == null) first[kind] = stack
            }
        }
        return COUNTED.indices.mapNotNull { kind ->
            first[kind]?.let { stack -> item(stack)?.let { alkaline.ui.hud.HudCount(it.copy(count = 1), totals[kind]) } }
        }
    }
    /** The open container's screen state: its slots (drag previews applied) and the kind's own values. */
    private fun container(play: PlaySession): ContainerView? {
        val container = play.container() ?: return null
        val preview = play.windowInput().dragPreview()
        val slots = List(container.size()) { slot -> item(preview?.getOrNull(slot) ?: container.slot(slot)) }
        val window = play.window() ?: return ContainerView(ContainerKind.INVENTORY, "", slots, Inventory.SLOTS)
        val creative = play.gameMode() == 1
        val base = ContainerView(kind(window.type()), chatText.legacy(window.titleJson()), slots, window.ownSlots())
        return when (window.type()) {
            Window.Type.FURNACE -> {
                // GuiFurnace.getBurnLeftScaled and getCookProgressScaled.
                val burnTotal = window.property(1).takeIf { it != 0 } ?: 200
                val cook = window.property(2)
                val total = window.property(3)
                base.copy(fuel = (window.property(0).toFloat() / burnTotal).coerceIn(0f, 1f),
                    progress = if (total != 0 && cook != 0) cook.toFloat() / total else 0f)
            }
            Window.Type.BREWING_STAND -> {
                val brew = window.property(0)
                base.copy(progress = if (brew > 0) 1f - brew / 400f else 0f)
            }
            Window.Type.ENCHANTING_TABLE -> base.copy(enchantments = List(3) { option ->
                val hint = window.property(4 + option)
                val name = if (hint >= 0) names.enchantment(hint and 255, hint shr 8 and 255) else null
                val clue = name?.let { (chatText.translation("container.enchant.clue") ?: "%s . . . ?").replace("%s", it) }
                EnchantOffer(window.property(option), "§o" + (clue ?: ""), window.canEnchant(option))
            })
            Window.Type.ANVIL -> {
                val input = window.slot(0)
                val cost = window.repairCost()
                base.copy(
                    repairCost = cost,
                    repairAffordable = creative || play.level() >= cost,
                    repairTooExpensive = cost >= 40 && !creative,
                    itemName = input?.let { names.name(it) },
                    itemDefaultName = input?.let { names.name(ItemStack(it.id(), it.count(), it.damage(), null)) },
                )
            }
            Window.Type.VILLAGER -> base.copy(
                trades = window.trades().map { TradeOffer(item(it.first()), item(it.second()), item(it.result()), it.disabled()) },
                trade = window.tradeIndex(),
            )
            Window.Type.BEACON -> base.copy(beaconLevels = window.property(0), beaconPrimary = window.property(1),
                beaconSecondary = window.property(2))
            Window.Type.HORSE -> base.copy(horseChest = window.horseChest(), horseArmor = window.horseArmor())
            else -> base
        }
    }

    private fun kind(type: Window.Type): ContainerKind = when (type) {
        Window.Type.CHEST -> ContainerKind.CHEST
        Window.Type.DISPENSER -> ContainerKind.DISPENSER
        Window.Type.HOPPER -> ContainerKind.HOPPER
        Window.Type.FURNACE -> ContainerKind.FURNACE
        Window.Type.BREWING_STAND -> ContainerKind.BREWING_STAND
        Window.Type.CRAFTING_TABLE -> ContainerKind.CRAFTING_TABLE
        Window.Type.ENCHANTING_TABLE -> ContainerKind.ENCHANTING_TABLE
        Window.Type.ANVIL -> ContainerKind.ANVIL
        Window.Type.BEACON -> ContainerKind.BEACON
        Window.Type.VILLAGER -> ContainerKind.VILLAGER
        Window.Type.HORSE -> ContainerKind.HORSE
    }

    private fun dragged(play: PlaySession): Set<Int> {
        val preview = play.windowInput().dragPreview() ?: return emptySet()
        return preview.indices.filterTo(HashSet()) { preview[it] != null }
    }

    private fun tooltip(play: PlaySession): List<String> {
        val container = play.container() ?: return emptyList()
        val hovered = play.windowInput().hovered()
        val cursor = container.cursor()
        if (cursor != null || hovered < 0) {
            tooltipContainer = container
            tooltipHovered = hovered
            tooltipStack = null
            tooltipCursor = cursor
            cachedTooltip = emptyList()
            return emptyList()
        }
        val stack = container.slot(hovered) ?: return emptyList()
        if (tooltipContainer === container && tooltipHovered == hovered && tooltipStack === stack && tooltipCursor === null) {
            return cachedTooltip
        }
        tooltipContainer = container
        tooltipHovered = hovered
        tooltipStack = stack
        tooltipCursor = null
        cachedTooltip = names.tooltip(stack)
        return cachedTooltip
    }

    /** The cursor stack, showing what stays on it while a drag spreads the rest. */
    private fun cursorItem(play: PlaySession): HudItem? {
        val cursor = play.inventory().cursor() ?: return null
        val left = play.windowInput().dragRemainder()
        return if (left == 0) null else item(if (left > 0) cursor.withCount(left) else cursor)
    }

    private fun item(stack: ItemStack?): HudItem? {
        stack ?: return null
        val max = Items.maxDamage(stack.id())
        val durability = if (max > 0 && stack.damage() > 0) (1f - stack.damage().toFloat() / max).coerceIn(0f, 1f) else -1f
        val glint = catalog.glintStyle(stack)
        return HudItem(icon(stack), stack.count(), durability, glint >= 0, glint, if (max > 0) max - stack.damage() else -1)
    }

    /**
     * The icon of a stack as the inventory draws it: block items as 3D blocks, generated items with their tinted
     * layers. Null for the tick or two while its mesh is queued.
     */
    private fun icon(stack: ItemStack): String? {
        val key = catalog.icon(stack, rendered) ?: return null
        if (rendered.isNotEmpty()) {
            rendered.forEach(sprites::put)
            rendered.clear()
        }
        return key
    }

    private companion object {
        val DEFAULT_KEY_LABELS = listOf("W", "A", "S", "D", "Space")
        val EMPTY_HOTBAR: List<HudItem?> = List(9) { null }
        val EMPTY_ARMOR: List<HudItem?> = List(4) { null }

        /**
         * The Item counter's kinds: golden apples, ender pearls, instant health potions (the potion type in the
         * damage value's low four bits is 5, drinkable or splash), mushroom stew and arrows.
         */
        val COUNTED: List<(ItemStack) -> Boolean> = listOf(
            { it.id() == 322 }, { it.id() == 368 }, { it.id() == 373 && it.damage() and 15 == 5 },
            { it.id() == 282 }, { it.id() == 262 },
        )

        /** Potion names (en_US) by 1.8.9 id. */
        val EFFECT_NAMES = mapOf(
            1 to "Speed", 2 to "Slowness", 3 to "Haste", 4 to "Mining Fatigue", 5 to "Strength",
            6 to "Instant Health", 7 to "Instant Damage", 8 to "Jump Boost", 9 to "Nausea", 10 to "Regeneration",
            11 to "Resistance", 12 to "Fire Resistance", 13 to "Water Breathing", 14 to "Invisibility",
            15 to "Blindness", 16 to "Night Vision", 17 to "Hunger", 18 to "Weakness", 19 to "Poison", 20 to "Wither",
            21 to "Health Boost", 22 to "Absorption", 23 to "Saturation",
        )

        /** Potion.setIconIndex: column + row * 8 in inventory.png's status icons. */
        val EFFECT_ICONS = mapOf(
            1 to 0, 2 to 1, 3 to 2, 4 to 3, 5 to 4, 8 to 10, 9 to 11, 10 to 7, 11 to 14, 12 to 15, 13 to 16,
            14 to 8, 15 to 13, 16 to 12, 17 to 9, 18 to 5, 19 to 6, 20 to 17, 21 to 18, 22 to 18,
        )
    }
}

/** A binding as the keystrokes element labels it. */
internal fun keyLabel(binding: String): String = when {
    binding == "none" -> "—"
    binding.startsWith("key:") -> binding.substring(4)
    else -> binding.substringAfter(':').uppercase()
}

/** The keys the keystrokes element shows: forward, left, back, right, jump. */
internal fun keyLabels(settings: ConfigSnapshot): List<String> = listOf(
    ClientSettings.KEY_FORWARD, ClientSettings.KEY_LEFT, ClientSettings.KEY_BACK, ClientSettings.KEY_RIGHT,
    ClientSettings.KEY_JUMP,
).map { keyLabel(settings.get(it)) }
