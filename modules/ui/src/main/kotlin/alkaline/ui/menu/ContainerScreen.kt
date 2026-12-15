package alkaline.ui.menu

import alkaline.renderer.vulkan.ui.glass
import alkaline.ui.foundation.LocalFrosted
import alkaline.ui.foundation.LocalLiquidGlass
import alkaline.ui.foundation.Tooltip
import alkaline.ui.foundation.backdropAlpha
import alkaline.ui.hud.ContainerKind
import alkaline.ui.hud.ContainerView
import alkaline.ui.hud.HudFrame
import alkaline.ui.hud.HudItem
import alkaline.ui.hud.ItemIcon
import alkaline.ui.hud.LocalHudSprites
import alkaline.ui.hud.rememberFormatted
import alkaline.ui.hud.sprite
import alkaline.ui.theme.AlkalineIcons
import alkaline.ui.theme.tabular
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt

/** One vanilla GUI pixel on container screens (vanilla's Normal GUI scale, matching the HUD). */
private val Gui = 2.dp

/** Vanilla's empty armor slot outlines, helmet to boots. */
private val EmptyArmor = listOf("helmet", "chestplate", "leggings", "boots")

/**
 * Renders the player's inventory or any server-opened container window using vanilla slot geometry
 * inside a frosted M3E panel. Pointer clicks are forwarded to [InventoryInput] as slot events.
 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
internal fun ContainerScreen(frame: HudFrame, input: InventoryInput?, onTyping: (Boolean) -> Unit) {
    val view = frame.container ?: return
    val layout = layoutOf(view)
    val density = LocalDensity.current.density
    val unit = Gui.value * density
    var panel by remember { mutableStateOf(Offset.Zero) }
    var pointer by remember { mutableStateOf<Offset?>(null) }
    val latestInput by rememberUpdatedState(input)
    val latestLayout by rememberUpdatedState(layout)
    val scheme = MaterialTheme.colorScheme
    val sprites = LocalHudSprites.current
    var hoveredSlot by remember { mutableIntStateOf(Int.MIN_VALUE) }
    DisposableEffect(Unit) { onDispose { onTyping(false) } }
    Box(
        Modifier.fillMaxSize().background(scheme.scrim.copy(alpha = 0.52f)).pointerInput(Unit) {
            var held = -1
            awaitPointerEventScope {
                while (true) {
                    val event = awaitPointerEvent()
                    val change = event.changes.firstOrNull() ?: continue
                    pointer = change.position
                    val slot = if (event.type == PointerEventType.Exit) Int.MIN_VALUE
                    else slotAt(change.position, panel, unit, latestLayout)
                    val target = latestInput
                    // A press a button or field inside the panel took is not a click on the window.
                    val taken = change.isConsumed
                    when (event.type) {
                        PointerEventType.Press -> if (!taken) {
                            val button = event.button?.index ?: 0
                            held = button
                            target?.press(slot, button)
                        }
                        PointerEventType.Release -> if (held >= 0) {
                            val button = event.button?.index ?: held
                            held = -1
                            target?.release(slot, button)
                        }
                        PointerEventType.Exit -> pointer = null
                        else -> {}
                    }
                    if (slot != hoveredSlot) {
                        hoveredSlot = slot
                        target?.hover(slot)
                    }
                    if (held >= 0 && slot >= 0 && event.type == PointerEventType.Move) {
                        target?.drag(slot)
                    }
                    event.changes.forEach { it.consume() }
                }
            }
        },
    ) {
        val liquid = LocalLiquidGlass.current && LocalFrosted.current
        Surface(
            shape = MaterialTheme.shapes.medium,
            color = scheme.surfaceContainerHigh.copy(alpha = backdropAlpha(0.82f).coerceAtLeast(0.72f)),
            border = if (liquid) null else BorderStroke(1.dp, scheme.outlineVariant.copy(alpha = 0.40f)),
            modifier = Modifier.align(Alignment.Center).size(Gui * layout.width, Gui * layout.height)
                .glass(MaterialTheme.shapes.medium)
                .onGloballyPositioned { panel = it.boundsInRoot().topLeft },
        ) {
            Box(Modifier.fillMaxSize()) {
                Decorations(view, input, onTyping)
                for (slot in layout.slots.indices) {
                    if (slot in layout.hidden) continue
                    val position = layout.slots[slot]
                    val item = view.slots.getOrNull(slot)
                    val dragged = slot in frame.dragged
                    val isHovered = hoveredSlot == slot
                    val result = isResult(view.kind, slot)
                    Box(
                        Modifier.offset(Gui * (position.x - 1), Gui * (position.y - 1)).size(Gui * 18)
                            .background(
                                when {
                                    dragged -> scheme.primaryContainer.copy(alpha = 0.85f)
                                    result -> scheme.secondaryContainer.copy(alpha = 0.7f)
                                    isHovered -> scheme.surfaceContainerHighest.copy(alpha = 0.88f)
                                    else -> scheme.surfaceContainerHighest.copy(alpha = 0.55f)
                                },
                                MaterialTheme.shapes.extraSmall,
                            )
                            .then(
                                if (isHovered && !dragged) Modifier.border(
                                    1.5.dp, scheme.primary.copy(alpha = 0.7f), MaterialTheme.shapes.extraSmall,
                                ) else Modifier
                            ),
                        contentAlignment = Alignment.Center,
                    ) {
                        if (item != null) {
                            ItemIcon(item, sprites)
                        } else if (view.kind == ContainerKind.INVENTORY && slot in 5..8) {
                            val part = EmptyArmor[slot - 5]
                            Outline("gui/sprites/container/slot/$part", "items/empty_armor_slot_$part")
                        } else if (view.kind == ContainerKind.INVENTORY && slot == 45) {
                            Outline("gui/sprites/container/slot/shield")
                        } else if (view.kind == ContainerKind.BREWING_STAND && view.ownSlots >= 5 && slot == 4) {
                            Outline("gui/sprites/container/slot/brewing_fuel")
                        }
                    }
                }
            }
        }
        val at = pointer
        val cursor = frame.cursor
        if (at != null && cursor != null) {
            Box(Modifier.offset { IntOffset((at.x - 8 * unit).roundToInt(), (at.y - 8 * unit).roundToInt()) }) {
                ItemIcon(cursor, sprites)
            }
        } else if (at != null && frame.tooltip.isNotEmpty()) {
            Tooltip(frame.tooltip, Modifier.offset { IntOffset((at.x + 12 * unit).roundToInt(), (at.y - 12 * unit).roundToInt()) })
        }
    }
}

/** A faint item outline in an empty slot (armor, offhand shield, brewing fuel, saddle). */
@Composable
private fun Outline(texture: String, fallback: String? = null) {
    val sprites = LocalHudSprites.current ?: return
    val outline = sprites.texture(texture) ?: fallback?.let(sprites::texture) ?: return
    Canvas(Modifier.size(Gui * 16)) {
        drawImage(
            outline, IntOffset.Zero, IntSize(outline.width, outline.height), IntOffset.Zero,
            IntSize(size.width.toInt(), size.height.toInt()), alpha = 0.45f, filterQuality = FilterQuality.None,
        )
    }
}

/** A label at a GUI pixel position. */
@Composable
private fun Label(text: String, x: Int, y: Int, width: Int = 160, align: TextAlign = TextAlign.Start, color: Color? = null) {
    val base = color ?: MaterialTheme.colorScheme.onSurfaceVariant
    Text(
        rememberFormatted(text, base),
        style = MaterialTheme.typography.labelMedium,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        textAlign = align,
        modifier = Modifier.offset(Gui * x, Gui * y).width(Gui * width),
    )
}

/** Mirrored back arrow pointing from ingredients to a result. */
@Composable
private fun Arrow(x: Int, y: Int, alpha: Float = 1f) {
    Icon(
        AlkalineIcons.Back, null,
        tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = alpha),
        modifier = Modifier.offset(Gui * x, Gui * y).size(Gui * 14).graphicsLayer(scaleX = -1f),
    )
}

/** Progress track at a GUI pixel rectangle, smoothed with M3E effects spring. */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun Progress(x: Int, y: Int, width: Int, height: Int, fraction: Float, vertical: Boolean = false) {
    val scheme = MaterialTheme.colorScheme
    val animatedFraction by animateFloatAsState(
        fraction.coerceIn(0f, 1f),
        MaterialTheme.motionScheme.fastEffectsSpec(),
        label = "container-progress",
    )
    Canvas(Modifier.offset(Gui * x, Gui * y).size(Gui * width, Gui * height)) {
        val radius = CornerRadius(minOf(size.width, size.height) / 2)
        drawRoundRect(scheme.surfaceContainerHighest.copy(alpha = 0.8f), cornerRadius = radius)
        if (animatedFraction > 0f) {
            if (vertical) {
                drawRoundRect(
                    scheme.primary,
                    Offset(0f, size.height * (1 - animatedFraction)),
                    Size(size.width, size.height * animatedFraction),
                    radius,
                )
            } else {
                drawRoundRect(scheme.primary, Offset.Zero, Size(size.width * animatedFraction, size.height), radius)
            }
        }
    }
}

/** Rounded action button positioned at a GUI pixel rectangle inside a container panel. */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun PanelButton(
    x: Int, y: Int, width: Int, height: Int, enabled: Boolean, selected: Boolean = false, onClick: () -> Unit,
    content: @Composable () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val container by animateColorAsState(
        when {
            selected -> scheme.primaryContainer
            enabled && hovered -> scheme.surfaceContainerHighest
            enabled -> scheme.surfaceContainerHighest.copy(alpha = 0.82f)
            else -> scheme.surfaceContainerHigh.copy(alpha = 0.4f)
        },
        MaterialTheme.motionScheme.fastEffectsSpec(),
        label = "panel-btn",
    )
    Box(
        Modifier.offset(Gui * x, Gui * y).size(Gui * width, Gui * height)
            .alpha(if (enabled || selected) 1f else 0.38f)
            .background(container, RoundedCornerShape(Gui * 4))
            .then(if (enabled) Modifier.clickable(interactionSource = interaction, indication = null, onClick = onClick) else Modifier),
        contentAlignment = Alignment.Center,
    ) { content() }
}

/** Container-kind-specific controls and indicators rendered underneath the slot grid. */
@Composable
private fun Decorations(view: ContainerView, input: InventoryInput?, onTyping: (Boolean) -> Unit) {
    when (view.kind) {
        ContainerKind.INVENTORY -> {
            Label("Crafting", 88, 13)
            Arrow(126, 36)
        }
        ContainerKind.CHEST, ContainerKind.DISPENSER, ContainerKind.HOPPER -> Label(view.title, 8, 5)
        ContainerKind.CRAFTING_TABLE -> {
            Label(view.title, 28, 5)
            Arrow(94, 36)
        }
        ContainerKind.FURNACE -> {
            Label(view.title, 8, 5, width = 160, align = TextAlign.Center)
            // Flame burns down as fuel runs out; arrow fills as the item cooks.
            Progress(61, 37, 6, 14, view.fuel, vertical = true)
            Progress(79, 39, 24, 6, view.progress)
        }
        ContainerKind.BREWING_STAND -> {
            Label(view.title, 8, 5, width = 160, align = TextAlign.Center)
            Progress(98, 17, 7, 27, view.progress, vertical = true)
            if (view.ownSlots >= 5) {
                Progress(60, 44, 18, 4, view.fuel)
            }
        }
        ContainerKind.ENCHANTING_TABLE -> Enchanting(view, input)
        ContainerKind.ANVIL -> Anvil(view, input, onTyping)
        ContainerKind.BEACON -> Beacon(view, input)
        ContainerKind.VILLAGER -> Villager(view, input)
        ContainerKind.HORSE -> {
            Label(view.title, 8, 5)
            if (view.slots.getOrNull(0) == null) {
                Box(Modifier.offset(Gui * 8, Gui * 18)) { Outline("gui/sprites/container/slot/saddle", "items/saddle") }
            }
        }
    }
}

@Composable
private fun Enchanting(view: ContainerView, input: InventoryInput?) {
    val scheme = MaterialTheme.colorScheme
    Label(view.title, 8, 5)
    for ((option, offer) in view.enchantments.withIndex()) {
        val y = 14 + 19 * option
        val shown = offer.levels > 0
        PanelButton(60, y, 108, 18, enabled = shown && offer.enabled, onClick = { input?.enchant(option) }) {
            if (shown) {
                Row(Modifier.fillMaxWidth().padding(horizontal = Gui * 4), verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        rememberFormatted(offer.hint, scheme.onSurface),
                        style = MaterialTheme.typography.labelSmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    Text(
                        "${offer.levels}",
                        style = MaterialTheme.typography.labelLarge.tabular(),
                        color = if (offer.enabled) scheme.primary else scheme.error,
                    )
                    Text("  ${option + 1}✦", style = MaterialTheme.typography.labelSmall, color = scheme.onSurfaceVariant)
                }
            }
        }
    }
}

@Composable
private fun Anvil(view: ContainerView, input: InventoryInput?, onTyping: (Boolean) -> Unit) {
    val scheme = MaterialTheme.colorScheme
    Label(view.title, 60, 5)
    var name by remember(view.itemName) { mutableStateOf(view.itemName ?: "") }
    val enabled = view.itemName != null
    // A new input item initializes the field from its name and clears any previous custom name.
    LaunchedEffect(view.itemName, view.itemDefaultName) {
        if (view.itemName != null) input?.rename(if (view.itemName == view.itemDefaultName) "" else view.itemName)
    }
    Box(
        Modifier.offset(Gui * 59, Gui * 20).size(Gui * 110, Gui * 16)
            .background(scheme.surfaceContainerHighest.copy(alpha = if (enabled) 0.9f else 0.4f), RoundedCornerShape(Gui * 4))
            .padding(horizontal = Gui * 4),
        contentAlignment = Alignment.CenterStart,
    ) {
        BasicTextField(
            value = name,
            onValueChange = { next ->
                val text = next.take(30)
                if (text != name) {
                    name = text
                    // Entering the item's default name means no custom name.
                    input?.rename(if (text == view.itemDefaultName) "" else text)
                }
            },
            enabled = enabled,
            singleLine = true,
            textStyle = MaterialTheme.typography.bodyMedium.copy(color = scheme.onSurface),
            cursorBrush = SolidColor(scheme.primary),
            modifier = Modifier.fillMaxWidth().onFocusChanged { onTyping(it.isFocused) },
        )
    }
    if (view.repairCost > 0 && (view.slots.getOrNull(2) != null || view.repairTooExpensive)) {
        val text = if (view.repairTooExpensive) "Too Expensive!" else "Enchantment Cost: ${view.repairCost}"
        Label(
            text, 8, 67, width = 160, align = TextAlign.End,
            color = if (view.repairAffordable && !view.repairTooExpensive) scheme.primary else scheme.error,
        )
    }
    Arrow(103, 48)
}

/** Beacon power tiers: speed/haste, resistance/jump boost, strength, then regeneration or level II. */
private val BeaconTiers = listOf(listOf(1, 3), listOf(11, 8), listOf(5), listOf(10))

/** Status effect icon indices in legacy inventory.png and 26.x mob_effect sprite names. */
private val EffectIcons = mapOf(1 to 0, 3 to 2, 5 to 4, 8 to 10, 10 to 7, 11 to 14)
private val EffectSpriteNames = mapOf(
    1 to "speed", 3 to "haste", 5 to "strength", 8 to "jump_boost", 10 to "regeneration", 11 to "resistance",
)

@Composable
private fun Beacon(view: ContainerView, input: InventoryInput?) {
    var primary by remember(view.beaconPrimary) { mutableIntStateOf(view.beaconPrimary) }
    var secondary by remember(view.beaconSecondary) { mutableIntStateOf(view.beaconSecondary) }
    Label("Primary Power", 12, 8, width = 100, align = TextAlign.Center)
    Label("Secondary Power", 119, 8, width = 100, align = TextAlign.Center)
    for (tier in 0..2) {
        val effects = BeaconTiers[tier]
        val span = effects.size * 22 + (effects.size - 1) * 2
        for ((index, effect) in effects.withIndex()) {
            PanelButton(
                76 + index * 24 - span / 2, 22 + tier * 25, 22, 22,
                enabled = view.beaconLevels > tier, selected = primary == effect,
                onClick = { primary = effect },
            ) { EffectIcon(effect) }
        }
    }
    // Fourth tier: regeneration, or the primary power at level II.
    val second = listOfNotNull(10, primary.takeIf { it > 0 })
    val span = second.size * 22 + (second.size - 1) * 2
    for ((index, effect) in second.withIndex()) {
        PanelButton(
            167 + index * 24 - span / 2, 47, 22, 22,
            enabled = view.beaconLevels >= 4 && primary > 0, selected = secondary == effect,
            onClick = { secondary = effect },
        ) { EffectIcon(effect) }
    }
    val paid = view.slots.getOrNull(0) != null
    PanelButton(164, 107, 22, 22, enabled = paid && primary > 0, onClick = { input?.beacon(primary, secondary) }) {
        Icon(AlkalineIcons.Check, "Confirm", Modifier.size(Gui * 12), tint = MaterialTheme.colorScheme.primary)
    }
    Label("Payment", 60, 113, width = 70, align = TextAlign.End)
}

@Composable
private fun EffectIcon(effect: Int) {
    val sprites = LocalHudSprites.current ?: return
    val modern = EffectSpriteNames[effect]?.let { sprites.texture("mob_effect/$it") }
    if (modern != null) {
        Canvas(Modifier.size(Gui * 18)) {
            drawImage(
                modern, IntOffset.Zero, IntSize(modern.width, modern.height), IntOffset.Zero,
                IntSize(size.width.toInt(), size.height.toInt()), filterQuality = FilterQuality.None,
            )
        }
        return
    }
    val inventory = sprites.texture("gui/container/inventory") ?: return
    val index = EffectIcons[effect] ?: return
    Canvas(Modifier.size(Gui * 18)) {
        sprite(inventory, index % 8 * 18, 198 + index / 8 * 18, 18, 18, Offset.Zero, size.width / 18f)
    }
}

@Composable
private fun Villager(view: ContainerView, input: InventoryInput?) {
    val sprites = LocalHudSprites.current
    Label(view.title, 8, 5, width = 160, align = TextAlign.Center)
    val trade = view.trades.getOrNull(view.trade)
    PanelButton(17, 23, 12, 19, enabled = view.trade > 0, onClick = { input?.selectTrade(view.trade - 1) }) {
        Icon(AlkalineIcons.Back, "Previous trade", Modifier.size(Gui * 8))
    }
    PanelButton(147, 23, 12, 19, enabled = view.trade < view.trades.size - 1, onClick = { input?.selectTrade(view.trade + 1) }) {
        Icon(AlkalineIcons.Back, "Next trade", Modifier.size(Gui * 8).graphicsLayer(scaleX = -1f))
    }
    if (trade != null) {
        @Composable
        fun Ghost(item: HudItem?, x: Int) {
            if (item != null) {
                Box(Modifier.offset(Gui * x, Gui * 24).alpha(0.75f)) { ItemIcon(item, sprites) }
            }
        }
        Ghost(trade.first, 36)
        Ghost(trade.second, 62)
        Ghost(trade.result, 120)
        if (trade.disabled) {
            Icon(
                AlkalineIcons.Close, "Out of stock",
                tint = MaterialTheme.colorScheme.error,
                modifier = Modifier.offset(Gui * 86, Gui * 25).size(Gui * 14),
            )
        } else {
            Arrow(86, 25, alpha = 0.6f)
        }
    }
    Arrow(87, 54)
}
