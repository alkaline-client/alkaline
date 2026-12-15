package alkaline.clientapp

import alkaline.client.modules.Modules
import alkaline.config.ConfigSnapshot
import alkaline.game.data.nbt.Nbt
import alkaline.game.data.nbt.NbtCompound
import alkaline.game.data.nbt.NbtList
import alkaline.game.data.nbt.NbtString
import alkaline.protocol.modern.ModernInventory
import alkaline.protocol.modern.ModernItemStack
import alkaline.protocol.modern.ModernScoreboard
import alkaline.protocol.modern.Text
import alkaline.ui.hud.ContainerKind
import alkaline.ui.hud.ContainerView
import alkaline.ui.hud.EnchantOffer
import alkaline.ui.hud.HudBossBar
import alkaline.ui.hud.HudChat
import alkaline.ui.hud.HudChatAction
import alkaline.ui.hud.HudCount
import alkaline.ui.hud.HudEffect
import alkaline.ui.hud.HudFrame
import alkaline.ui.hud.HudItem
import alkaline.ui.hud.HudPlayer
import alkaline.ui.hud.HudScore
import alkaline.ui.hud.HudTarget
import alkaline.ui.hud.TradeOffer
import alkaline.version.Registries
import kotlin.math.floor
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Builds the HUD's [HudFrame] from a [ModernPlay] once per tick: vitals (including absorption), experience,
 * hotbar, offhand, armor, item counter, containers (with tooltips, drag highlights, enchanting clues, anvil
 * rename/cost, brewing fuel, villager trades, beacon powers, and mounts), effects (with modern mob_effect
 * sprite paths), attack cooldown, freezing progress, PvP combat stats & Target HUD, clickable/hoverable chat,
 * titles, action bar, tab list, sidebar, and boss bars.
 */
class ModernHudBridge(private val catalog: ModernItemCatalog? = null) {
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
    private var cachedSettings: ConfigSnapshot? = null
    private var cachedKeyLabels = emptyList<String>()
    private var lastPublishedTick = 0L
    private var hadFadingChat = false

    private var invOwner: ModernInventory? = null
    private var invVersion = -1
    private var invSelected = -1
    private var invContainerOpen = false
    private var invSelectedTrade = -1
    private var invLevel = -1
    private var invGameMode = -1
    private var cachedHotbar: List<HudItem?> = List(9) { null }
    private var cachedOffhand: HudItem? = null
    private var cachedArmor: List<HudItem?> = List(4) { null }
    private var cachedHeld: HudItem? = null
    private var cachedCounts: List<HudCount> = emptyList()
    private var cachedContainer: ContainerView? = null
    private var cachedCursor: HudItem? = null

    private var tooltipInv: ModernInventory? = null
    private var tooltipHovered = -1
    private var tooltipStack: ModernItemStack? = null
    private var tooltipCursor: ModernItemStack? = null
    private var cachedTooltip: List<String> = emptyList()

    fun frame(
        play: ModernPlay, settings: ConfigSnapshot, fps: Int, server: String, leftCps: Int, rightCps: Int, keys: Int,
        showPlayers: Boolean, stackChat: Boolean, chatFadeSeconds: Int = 10, chatLines: Int = 10,
        movementStatus: String = "", targetKeepMillis: Long = 5000L, profile: ConfigSnapshot? = null,
    ): HudFrame {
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
        val open = play.containerOpen()
        val showHotbar = open || profile == null || profile.get(Modules.HOTBAR.enabled())
        val showStatus = profile == null || profile.get(Modules.STATUS.enabled())

        val movement = play.movement()
        val board = play.scoreboard()
        if (showScoreboard && board.version() != sidebarVersion) {
            sidebarVersion = board.version()
            val sidebar = board.sidebar(play.selfName())
            sidebarTitle = sidebar?.title()?.let(ModernPlay::legacy)
            sidebarRows = sidebar?.lines()?.map { HudScore(ModernPlay.legacy(it.name()), 0, ModernPlay.legacy(it.score())) }
                ?: emptyList()
        }
        if (showKeystrokes && settings !== cachedSettings) {
            cachedSettings = settings
            cachedKeyLabels = keyLabels(settings)
        }
        if (showHotbar || showArmor || showItems) {
            refreshInventory(play)
        }
        val now = System.currentTimeMillis()
        val chatItems = chatLines(play, stackChat)
        val rawTick = play.ticks()
        val fadeTicks = chatFadeSeconds * 20L
        var fading = false
        val limit = minOf(chatItems.size, chatLines)
        for (i in 0 until limit) {
            if (rawTick - chatItems[i].ageTicks < fadeTicks) {
                fading = true
                break
            }
        }
        val hurt = play.hurtTicks()
        val hp = play.health()
        val sat = play.saturation()
        val cooldown = play.attackCooldown()
        val freezing = play.freezing()
        val regen = play.regeneration()
        if (fading || hadFadingChat || hurt > 0 || (hp > 0f && hp <= 4f) || sat <= 0f
            || freezing > 0f || cooldown < 1f || regen
        ) {
            lastPublishedTick = rawTick
        }
        hadFadingChat = fading

        val effects = if (showPotions) {
            val effectReg = play.session().version().registries().get("mob_effect")
            play.effects().map { effect ->
                val rawName = effectReg.name(effect.id())
                val shortName = rawName?.substringAfter(':')
                val title = if (shortName != null) {
                    Text.translation("effect.minecraft.$shortName", prettyName(shortName))
                } else {
                    "Effect ${effect.id()}"
                }
                val icon = shortName?.let { EFFECT_ICONS[it] } ?: -1
                val sprite = shortName?.let { "mob_effect/$it" }
                val ticksQuantized = if (effect.ticksLeft() < 0) -1 else (effect.ticksLeft() / 20) * 20
                HudEffect(title, effect.amplifier() + 1, ticksQuantized, icon, sprite)
            }
        } else emptyList()
        val recentReach = if (showReach) play.recentReach(now, targetKeepMillis) else 0.0
        val quantizedSpeed = if (showSpeed) (play.speed() * 10f).roundToInt() / 10f else 0f
        val quantizedYaw = if (showFacing) Math.floorMod((play.yaw() / 45f).roundToInt(), 8) * 45f else 0f

        return HudFrame(
            fps = if (showFps) fps else 0,
            x = if (showCoords) floor(movement.x()) else 0.0,
            y = if (showCoords) floor(movement.y()) else 0.0,
            z = if (showCoords) floor(movement.z()) else 0.0,
            yaw = quantizedYaw,
            speed = quantizedSpeed,
            ping = if (showPing) (play.players().get(play.self())?.latency() ?: -1) else -1,
            server = if (showServer) server else "",
            leftCps = if (showCps) leftCps else 0,
            rightCps = if (showCps) rightCps else 0,
            keys = if (showKeystrokes) keys else 0,
            keyLabels = if (showKeystrokes) cachedKeyLabels else DEFAULT_KEY_LABELS,
            health = if (showStatus) hp else 20f,
            maxHealth = if (showStatus) play.maxHealth() else 20f,
            absorption = if (showStatus) play.absorption() else 0f,
            hardcore = if (showStatus) play.hardcore() else false,
            hurtTicks = hurt,
            food = if (showStatus) play.food() else 20,
            saturation = sat,
            heartEffect = if (showStatus) play.heartEffect() else 0,
            hungerEffect = if (showStatus) play.hungerEffect() else false,
            regeneration = regen,
            riding = if (showStatus) play.riding() else false,
            armor = if (showStatus) play.armor() else 0,
            air = if (showStatus) play.air() else 300,
            experience = if (showStatus) play.experience() else 0f,
            level = if (showStatus) play.level() else 0,
            gameMode = play.gameMode(),
            hotbar = if (showHotbar) cachedHotbar else EMPTY_HOTBAR,
            selected = play.selected(),
            effects = effects,
            sidebarTitle = if (showScoreboard) sidebarTitle else null,
            sidebar = if (showScoreboard) sidebarRows else emptyList(),
            chat = chatItems,
            movementStatus = if (showToggleSprint) movementStatus else "",
            title = play.title(),
            subtitle = play.subtitle(),
            titleAlpha = play.titleAlpha(0f),
            actionBar = play.actionBar(),
            actionBarAlpha = play.actionBarAlpha(0f),
            players = if (showPlayers) playerRows(play, board) else emptyList(),
            showPlayers = showPlayers,
            playerListHeader = if (showPlayers) play.header() else "",
            playerListFooter = if (showPlayers) play.footer() else "",
            bossBars = play.bars().map {
                HudBossBar(
                    ModernPlay.legacy(it.name()),
                    it.progress(now),
                    it.color(),
                    ModernPlay.notches(it.overlay()),
                    id = it.id().mostSignificantBits xor it.id().leastSignificantBits,
                )
            },
            tick = lastPublishedTick,
            container = if (open) cachedContainer else null,
            cursor = if (open) cachedCursor else null,
            dragged = if (open) play.draggedSlots() else emptySet(),
            tooltip = if (open) tooltip(play) else emptyList(),
            reach = if (recentReach > 0.0) recentReach.toFloat() else -1f,
            combo = if (showCombo) play.recentCombo(now) else 0,
            target = if (showTarget) target(play, now, targetKeepMillis) else null,
            armorPieces = if (showArmor) cachedArmor else EMPTY_ARMOR,
            held = if (showArmor) cachedHeld else null,
            itemCounts = if (showItems) cachedCounts else emptyList(),
            offhand = if (showHotbar) cachedOffhand else null,
            attackCooldown = if (showHotbar) cooldown else 1f,
            freezing = freezing,
        )
    }

    private fun refreshInventory(play: ModernPlay) {
        val inv = play.session().inventory()
        val open = play.containerOpen()
        val selected = play.selected()
        val version = inv.version()
        val tradeIdx = play.selectedTrade()
        val level = play.level()
        val mode = play.gameMode()
        if (inv === invOwner && version == invVersion && open == invContainerOpen && selected == invSelected
            && tradeIdx == invSelectedTrade && level == invLevel && mode == invGameMode
        ) {
            return
        }
        invOwner = inv
        invVersion = version
        invContainerOpen = open
        invSelected = selected
        invSelectedTrade = tradeIdx
        invLevel = level
        invGameMode = mode

        val itemReg = play.session().version().registries().get("item")
        cachedHotbar = List(9) { slot -> item(inv.hotbar(slot)) }
        cachedOffhand = item(inv.playerSlot(ModernInventory.OFFHAND))
        cachedArmor = listOf(5, 6, 7, 8).map { slot -> item(inv.playerSlot(slot)) }
        cachedHeld = item(inv.hotbar(selected))
        cachedCounts = itemCounts(inv, itemReg)
        if (!open) {
            cachedContainer = null
            cachedCursor = null
            return
        }
        cachedCursor = item(inv.carried())
        if (inv.openId() < 0) {
            val slots = List(ModernInventory.PLAYER_SLOTS) { slot -> item(inv.playerSlot(slot)) }
            cachedContainer = ContainerView(ContainerKind.INVENTORY, "Inventory", slots, ModernInventory.PLAYER_SLOTS)
            return
        }
        val rawSlots = inv.openSlots()
        val slots = rawSlots.map(::item)
        val ownSlots = maxOf(0, slots.size - 36)
        val title = inv.openTitle()
        val creative = mode == 1
        if (inv.mountEntityId() >= 0) {
            cachedContainer = ContainerView(
                ContainerKind.HORSE, title, slots, ownSlots,
                horseChest = inv.mountColumns() > 0,
                horseArmor = true,
            )
            return
        }
        val menuName = play.session().version().registries().get("menu").name(inv.openMenuType())
            ?.substringAfter(':') ?: ""
        val kind = menuKind(menuName)
        cachedContainer = when (kind) {
            ContainerKind.FURNACE -> {
                val burnTotal = inv.openData(1).takeIf { it != 0 } ?: 200
                val cook = inv.openData(2)
                val total = inv.openData(3)
                ContainerView(
                    kind, title, slots, ownSlots,
                    fuel = (inv.openData(0).toFloat() / burnTotal).coerceIn(0f, 1f),
                    progress = if (total != 0 && cook != 0) cook.toFloat() / total else 0f,
                )
            }
            ContainerKind.BREWING_STAND -> {
                val brew = inv.openData(0)
                val fuel = inv.openData(1)
                ContainerView(
                    kind, title, slots, ownSlots,
                    progress = if (brew > 0) 1f - brew / 400f else 0f,
                    fuel = (fuel / 20f).coerceIn(0f, 1f),
                )
            }
            ContainerKind.ENCHANTING_TABLE -> {
                val lapisCount = rawSlots.getOrNull(1)?.count() ?: 0
                val offers = List(3) { opt ->
                    val cost = inv.openData(opt)
                    val clueId = inv.openData(4 + opt)
                    val clueLvl = inv.openData(7 + opt)
                    val clueName = if (clueId >= 0) {
                        enchantmentDisplay(play.session().registries().name("enchantment", clueId), clueLvl)
                    } else null
                    val hint = clueName?.let {
                        "§o" + Text.translation("container.enchant.clue", "%s . . . ?").replace("%s", it)
                    } ?: ""
                    val can = cost > 0 && (creative || (level >= cost && lapisCount >= opt + 1))
                    EnchantOffer(cost, hint, can)
                }
                ContainerView(kind, title, slots, ownSlots, enchantments = offers)
            }
            ContainerKind.ANVIL -> {
                val input = rawSlots.getOrNull(0)
                val cost = inv.openData(0)
                ContainerView(
                    kind, title, slots, ownSlots,
                    repairCost = cost,
                    repairAffordable = creative || level >= cost,
                    repairTooExpensive = cost >= 40 && !creative,
                    itemName = input?.let { stackPlainName(it, itemReg) },
                    itemDefaultName = input?.let { stackDefaultName(it, itemReg) },
                )
            }
            ContainerKind.VILLAGER -> {
                val offers = inv.merchantOffers().map { offer ->
                    TradeOffer(
                        first = item(offer.costA()),
                        second = item(offer.costB()),
                        result = item(offer.result()),
                        disabled = offer.disabled(),
                    )
                }
                ContainerView(kind, title, slots, ownSlots, trades = offers, trade = tradeIdx)
            }
            ContainerKind.BEACON -> {
                val effectReg = play.session().version().registries().get("mob_effect")
                ContainerView(
                    kind, title, slots, ownSlots,
                    beaconLevels = inv.openData(0),
                    beaconPrimary = decodeBeaconUiId(inv.openData(1), effectReg),
                    beaconSecondary = decodeBeaconUiId(inv.openData(2), effectReg),
                )
            }
            else -> ContainerView(kind, title, slots, ownSlots)
        }
    }

    private fun itemCounts(inv: ModernInventory, itemReg: Registries.Registry): List<HudCount> {
        val totals = IntArray(COUNTED_ITEMS.size)
        val first = arrayOfNulls<ModernItemStack>(COUNTED_ITEMS.size)
        for (slot in 9 until ModernInventory.PLAYER_SLOTS) {
            val stack = inv.playerSlot(slot) ?: continue
            val name = itemReg.name(stack.item())?.substringAfter(':') ?: continue
            val idx = COUNTED_ITEMS.indexOfFirst { it.contains(name) }
            if (idx >= 0) {
                totals[idx] += stack.count()
                if (first[idx] == null) first[idx] = stack
            }
        }
        return COUNTED_ITEMS.indices.mapNotNull { idx ->
            first[idx]?.let { stack -> item(stack)?.let { HudCount(it.copy(count = 1), totals[idx]) } }
        }
    }

    private fun tooltip(play: ModernPlay): List<String> {
        val inv = play.session().inventory()
        val cursor = inv.carried()
        val hovered = play.hoveredSlot()
        if (cursor != null || hovered < 0) {
            tooltipInv = inv
            tooltipHovered = hovered
            tooltipStack = null
            tooltipCursor = cursor
            cachedTooltip = emptyList()
            return emptyList()
        }
        val stack = if (inv.openId() < 0) {
            if (hovered < ModernInventory.PLAYER_SLOTS) inv.playerSlot(hovered) else null
        } else {
            val openSlots = inv.openSlots()
            if (hovered < openSlots.size) openSlots[hovered] else null
        } ?: return emptyList()
        if (tooltipInv === inv && tooltipHovered == hovered && tooltipStack === stack && tooltipCursor === null) {
            return cachedTooltip
        }
        tooltipInv = inv
        tooltipHovered = hovered
        tooltipStack = stack
        tooltipCursor = null
        if (stack.hideTooltip()) {
            cachedTooltip = emptyList()
            return emptyList()
        }

        val itemReg = play.session().version().registries().get("item")
        val lines = ArrayList<String>(6)
        val rarityPrefix = rarityColor(stack)
        val customName = stack.customName()
        if (customName != null) {
            lines += "$rarityPrefix§o${Text.legacy(customName)}"
        } else {
            val itemName = stack.itemName()
            lines += if (itemName != null) "$rarityPrefix${Text.legacy(itemName)}"
            else "$rarityPrefix${stackDefaultName(stack, itemReg)}"
        }
        val enchants = stack.enchantments()
        val stored = stack.storedEnchantments()
        appendEnchantments(lines, enchants, play)
        appendEnchantments(lines, stored, play)
        for (loreLine in stack.lore()) {
            lines += "§5§o${Text.legacy(loreLine)}"
        }
        if (stack.has("unbreakable")) {
            lines += "§9" + Text.translation("item.unbreakable", "Unbreakable")
        }
        val maxDamage = stack.maxDamage().takeIf { it > 0 }
            ?: play.session().version().items().facts(stack.item()).maxDamage()
        if (maxDamage > 0 && stack.damage() > 0 && !stack.has("unbreakable")) {
            val left = (maxDamage - stack.damage()).coerceAtLeast(0)
            lines += "§7Durability: $left / $maxDamage"
        }
        cachedTooltip = lines
        return lines
    }

    private fun appendEnchantments(lines: MutableList<String>, map: Map<Int, Int>, play: ModernPlay) {
        if (map.isEmpty()) return
        for ((id, level) in map) {
            val rawName = play.session().registries().name("enchantment", id)
            val display = enchantmentDisplay(rawName, level)
            val cursed = rawName?.endsWith("_curse") == true
            lines += (if (cursed) "§c" else "§7") + display
        }
    }

    private fun enchantmentDisplay(rawName: String?, level: Int): String {
        val short = rawName?.substringAfter(':') ?: "unknown"
        val base = Text.translation("enchantment.minecraft.$short", prettyName(short))
        if (level <= 1 && short in SINGLE_LEVEL_ENCHANTS) return base
        val roman = ROMAN.getOrElse(level) { level.toString() }
        return if (level > 0) "$base $roman" else base
    }

    private fun rarityColor(stack: ModernItemStack): String {
        val enchanted = stack.enchantments().isNotEmpty() || stack.storedEnchantments().isNotEmpty()
        val rarity = (stack.component("rarity") as? Number)?.toInt() ?: 0
        val effective = if (enchanted && rarity < 2) rarity + 1 else rarity
        return when (effective) {
            1 -> "§e"
            2 -> "§b"
            3 -> "§d"
            else -> "§f"
        }
    }

    private fun stackPlainName(stack: ModernItemStack, itemReg: Registries.Registry): String {
        val custom = stack.customName()
        if (custom != null) return Text.plain(custom)
        val named = stack.itemName()
        if (named != null) return Text.plain(named)
        return stackDefaultName(stack, itemReg)
    }

    private fun stackDefaultName(stack: ModernItemStack, itemReg: Registries.Registry): String {
        val raw = itemReg.name(stack.item())?.substringAfter(':') ?: return "Item"
        val itemTrans = Text.translation("item.minecraft.$raw", "")
        if (itemTrans.isNotEmpty()) return itemTrans
        val blockTrans = Text.translation("block.minecraft.$raw", "")
        if (blockTrans.isNotEmpty()) return blockTrans
        return prettyName(raw)
    }

    private fun target(play: ModernPlay, nowMillis: Long, windowMillis: Long): HudTarget? {
        val combatId = play.recentTargetEntityId(nowMillis, windowMillis)
        val entity = if (combatId >= 0) play.session().entities().get(combatId) else null
        val active = entity ?: play.pick().entity()?.entity() ?: return null
        val listed = play.players().get(active.uuid())
        val typeName = play.session().version().registries().get("entity_type").name(active.type())
            ?.substringAfter(':') ?: "Entity"
        val name = when {
            listed?.displayName() != null -> ModernPlay.legacy(listed.displayName())
            listed != null -> play.scoreboard().teamOf(listed.name())
                ?.let { ModernPlay.legacy(it.format(literal(listed.name()))) } ?: listed.name()
            active.customName() != null -> ModernPlay.legacy(active.customName())
            else -> Text.translation("entity.minecraft.$typeName", prettyName(typeName))
        }
        val m = play.movement()
        val dx = active.x() - m.x()
        val dy = active.y() - m.y()
        val dz = active.z() - m.z()
        val dist = (sqrt(dx * dx + dy * dy + dz * dz).toFloat() * 10f).roundToInt() / 10f
        val maxHp = active.maxHealth().takeIf { it > 0f } ?: 20f
        val hp = active.health().coerceIn(0f, maxHp)
        return HudTarget(
            name = name,
            health = hp,
            maxHealth = maxHp,
            distance = dist,
            armor = listOf(5, 4, 3, 2).map { slot -> item(active.equipment(slot)) },
            held = item(active.equipment(0)),
        )
    }

    private fun item(stack: ModernItemStack?): HudItem? =
        if (stack == null || catalog == null) null else catalog.hudItem(stack)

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
                val actions = line.component()?.let(::extractChatActions) ?: emptyList()
                if (stack && line.text() == previous && actions.isEmpty()) {
                    lines[lines.lastIndex] = lines.last().copy(repeats = lines.last().repeats + 1)
                    continue
                }
                previous = line.text()
                lines += HudChat(line.text(), line.tick(), line.serial(), actions)
            }
            chatCache = lines
        }
        return chatCache
    }

    /** Extracts click, hover and insertion actions along visible character spans of a modern NBT text component. */
    private fun extractChatActions(root: Nbt): List<HudChatAction> {
        val out = ArrayList<HudChatAction>()
        val cursor = intArrayOf(0)
        walkActions(root, null, null, null, null, cursor, out)
        return out
    }

    private fun walkActions(
        node: Nbt?, click: String?, value: String?, hover: String?, insertion: String?,
        cursor: IntArray, out: MutableList<HudChatAction>,
    ) {
        if (node == null) return
        if (node is NbtString) {
            val len = visibleLength(node.value())
            if (len > 0 && (click != null || hover != null || insertion != null)) {
                out += HudChatAction(cursor[0], cursor[0] + len, click, value, hover, insertion)
            }
            cursor[0] += len
            return
        }
        if (node is NbtList) {
            for (i in 0 until node.size()) {
                walkActions(node.get(i), click, value, hover, insertion, cursor, out)
            }
            return
        }
        if (node !is NbtCompound) return

        var myClick = click
        var myValue = value
        val clickTag = (node.get("click_event") ?: node.get("clickEvent")) as? NbtCompound
        if (clickTag != null) {
            val action = clickTag.getString("action")
            if (action.isNotEmpty()) {
                val extracted = when (action) {
                    "run_command", "suggest_command" -> clickTag.getString("command").ifEmpty { clickTag.getString("value") }
                    "open_url" -> clickTag.getString("url").ifEmpty { clickTag.getString("value") }
                    else -> clickTag.getString("value")
                }
                if (extracted.isNotEmpty()) {
                    myClick = action
                    myValue = extracted
                }
            }
        }
        var myHover = hover
        val hoverTag = (node.get("hover_event") ?: node.get("hoverEvent")) as? NbtCompound
        if (hoverTag != null) {
            val action = hoverTag.getString("action")
            if (action == "show_text") {
                val contents = hoverTag.get("value") ?: hoverTag.get("contents")
                if (contents != null) {
                    myHover = Text.legacy(contents)
                }
            }
        }
        val ownInsertion = node.getString("insertion")
        val myInsertion = if (ownInsertion.isNotEmpty()) ownInsertion else insertion

        val ownText = node.getString("text")
        if (ownText.isNotEmpty()) {
            val len = visibleLength(ownText)
            if (len > 0 && (myClick != null || myHover != null || myInsertion != null)) {
                out += HudChatAction(cursor[0], cursor[0] + len, myClick, myValue, myHover, myInsertion)
            }
            cursor[0] += len
        } else if (node.contains("translate")) {
            val selfOnly = NbtCompound()
            node.get("translate")?.let { selfOnly.put("translate", it) }
            node.get("fallback")?.let { selfOnly.put("fallback", it) }
            node.get("with")?.let { selfOnly.put("with", it) }
            val len = visibleLength(Text.plain(selfOnly))
            if (len > 0 && (myClick != null || myHover != null || myInsertion != null)) {
                out += HudChatAction(cursor[0], cursor[0] + len, myClick, myValue, myHover, myInsertion)
            }
            cursor[0] += len
        }
        val extra = node.get("extra")
        if (extra != null) {
            walkActions(extra, myClick, myValue, myHover, myInsertion, cursor, out)
        }
    }

    private fun visibleLength(text: String): Int {
        var count = 0
        var i = 0
        while (i < text.length) {
            if (text[i] == '§' && i + 1 < text.length) {
                i += 2
            } else {
                count++
                i++
            }
        }
        return count
    }

    private fun literal(text: String): NbtCompound =
        NbtCompound().apply { putString("text", text) }

    private companion object {
        val DEFAULT_KEY_LABELS = listOf("W", "A", "S", "D", "Space")
        val EMPTY_HOTBAR: List<HudItem?> = List(9) { null }
        val EMPTY_ARMOR: List<HudItem?> = List(4) { null }
        val PRETTY_NAMES = HashMap<String, String>()
        val ROMAN = arrayOf("", "I", "II", "III", "IV", "V", "VI", "VII", "VIII", "IX", "X")

        val SINGLE_LEVEL_ENCHANTS = setOf(
            "silk_touch", "infinity", "mending", "flame", "aqua_affinity", "channeling",
            "multishot", "binding_curse", "vanishing_curse",
        )

        val COUNTED_ITEMS = listOf(
            setOf("golden_apple", "enchanted_golden_apple"),
            setOf("ender_pearl"),
            setOf("totem_of_undying"),
            setOf("wind_charge"),
            setOf("mushroom_stew"),
            setOf("arrow", "spectral_arrow", "tipped_arrow"),
        )

        fun decodeBeaconUiId(encoded: Int, effectReg: Registries.Registry): Int {
            if (encoded <= 0) return 0
            val name = effectReg.name(encoded - 1)?.substringAfter(':') ?: return 0
            return when (name) {
                "speed" -> 1
                "haste" -> 3
                "strength" -> 5
                "jump_boost" -> 8
                "regeneration" -> 10
                "resistance" -> 11
                else -> 0
            }
        }

        fun menuKind(name: String): ContainerKind = when {
            name.startsWith("generic_9x") || name == "shulker_box" -> ContainerKind.CHEST
            name == "generic_3x3" -> ContainerKind.DISPENSER
            name == "crafting" -> ContainerKind.CRAFTING_TABLE
            name == "furnace" || name == "blast_furnace" || name == "smoker" -> ContainerKind.FURNACE
            name == "hopper" -> ContainerKind.HOPPER
            name == "brewing_stand" -> ContainerKind.BREWING_STAND
            name == "enchantment" -> ContainerKind.ENCHANTING_TABLE
            name == "anvil" -> ContainerKind.ANVIL
            name == "beacon" -> ContainerKind.BEACON
            name == "merchant" -> ContainerKind.VILLAGER
            else -> ContainerKind.CHEST
        }

        fun prettyName(id: String): String = PRETTY_NAMES.getOrPut(id) {
            id.split('_').joinToString(" ") { part ->
                part.replaceFirstChar { if (it.isLowerCase()) it.titlecase() else it.toString() }
            }
        }

        val EFFECT_ICONS = mapOf(
            "speed" to 0, "slowness" to 1, "haste" to 2, "mining_fatigue" to 3, "strength" to 4,
            "jump_boost" to 10, "nausea" to 11, "regeneration" to 7, "resistance" to 14,
            "fire_resistance" to 15, "water_breathing" to 16, "invisibility" to 8, "blindness" to 13,
            "night_vision" to 12, "hunger" to 9, "weakness" to 5, "poison" to 6, "wither" to 17,
            "health_boost" to 18, "absorption" to 18,
        )
    }
}
