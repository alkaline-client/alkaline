package alkaline.ui.menu

import alkaline.ui.hud.ContainerKind
import alkaline.ui.hud.ContainerView
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.unit.IntOffset

/** Panel dimensions and per-slot top-left coordinates (in vanilla GUI pixels) for a container window. */
internal class ContainerLayout(
    val width: Int,
    val height: Int,
    val slots: List<IntOffset>,
    val hidden: Set<Int> = emptySet(),
)

/** Standard 27 main inventory slots + 9 hotbar slots positioned relative to a container's origin. */
internal fun playerSlots(x: Int, mainY: Int, hotbarY: Int): List<IntOffset> = List(36) { index ->
    if (index < 27) IntOffset(x + index % 9 * 18, mainY + index / 9 * 18) else IntOffset(x + (index - 27) * 18, hotbarY)
}

/** Vanilla ContainerPlayer's 45 base slot positions (crafting output, 2x2 grid, armor, main, hotbar). */
internal val InventorySlots: List<IntOffset> = List(45) { slot ->
    when {
        slot == 0 -> IntOffset(144, 36)
        slot < 5 -> IntOffset(88 + (slot - 1) % 2 * 18, 26 + (slot - 1) / 2 * 18)
        slot < 9 -> IntOffset(8, 8 + (slot - 5) * 18)
        slot < 36 -> IntOffset(8 + (slot - 9) % 9 * 18, 84 + (slot - 9) / 9 * 18)
        else -> IntOffset(8 + (slot - 36) * 18, 142)
    }
}

/** Computes slot geometry and GuiContainer panel dimensions for any vanilla container view. */
internal fun layoutOf(view: ContainerView): ContainerLayout {
    val standard = playerSlots(8, 84, 142)
    fun at(vararg points: Pair<Int, Int>) = points.map { IntOffset(it.first, it.second) }
    return when (view.kind) {
        ContainerKind.INVENTORY -> ContainerLayout(
            176,
            166,
            if (view.slots.size >= 46) InventorySlots + IntOffset(77, 62) else InventorySlots,
        )
        ContainerKind.CHEST -> {
            val rows = view.ownSlots / 9
            val shift = (rows - 4) * 18
            ContainerLayout(
                176,
                114 + rows * 18,
                List(rows * 9) { IntOffset(8 + it % 9 * 18, 18 + it / 9 * 18) } + playerSlots(8, 103 + shift, 161 + shift),
            )
        }
        ContainerKind.DISPENSER -> ContainerLayout(176, 166, List(9) { IntOffset(62 + it % 3 * 18, 17 + it / 3 * 18) } + standard)
        ContainerKind.HOPPER -> ContainerLayout(176, 133, List(view.ownSlots) { IntOffset(44 + it * 18, 20) } + playerSlots(8, 51, 109))
        ContainerKind.FURNACE -> ContainerLayout(176, 166, at(56 to 17, 56 to 53, 116 to 35) + standard)
        ContainerKind.BREWING_STAND -> ContainerLayout(
            176,
            166,
            (if (view.ownSlots >= 5) at(56 to 46, 79 to 53, 102 to 46, 79 to 17, 17 to 17)
            else at(56 to 46, 79 to 53, 102 to 46, 79 to 17)) + standard,
        )
        ContainerKind.CRAFTING_TABLE -> ContainerLayout(
            176,
            166,
            at(124 to 35) + List(9) { IntOffset(30 + it % 3 * 18, 17 + it / 3 * 18) } + standard,
        )
        ContainerKind.ENCHANTING_TABLE -> ContainerLayout(176, 166, at(15 to 47, 35 to 47) + standard)
        ContainerKind.ANVIL -> ContainerLayout(176, 166, at(27 to 47, 76 to 47, 134 to 47) + standard)
        ContainerKind.BEACON -> ContainerLayout(230, 219, at(136 to 110) + playerSlots(36, 137, 195))
        ContainerKind.VILLAGER -> ContainerLayout(176, 166, at(36 to 53, 62 to 53, 120 to 53) + standard)
        ContainerKind.HORSE -> ContainerLayout(
            176,
            166,
            at(8 to 18, 8 to 36) + (if (view.horseChest) List(15) { IntOffset(80 + it % 5 * 18, 18 + it / 5 * 18) } else emptyList()) + standard,
            hidden = if (view.horseArmor) emptySet() else setOf(1),
        )
    }
}

/** Result slots tinted distinctly because items can only be taken out of them. */
internal fun isResult(kind: ContainerKind, slot: Int): Boolean = when (kind) {
    ContainerKind.INVENTORY, ContainerKind.CRAFTING_TABLE -> slot == 0
    ContainerKind.FURNACE, ContainerKind.ANVIL, ContainerKind.VILLAGER -> slot == 2
    else -> false
}

/** Returns the window slot index under [point], -1 inside the panel background, or -999 outside the panel. */
internal fun slotAt(point: Offset, panel: Offset, unit: Float, layout: ContainerLayout): Int {
    val x = (point.x - panel.x) / unit
    val y = (point.y - panel.y) / unit
    if (x < 0f || y < 0f || x >= layout.width || y >= layout.height) return -999
    for (slot in layout.slots.indices) {
        if (slot in layout.hidden) continue
        val position = layout.slots[slot]
        if (x >= position.x - 1 && x < position.x + 17 && y >= position.y - 1 && y < position.y + 17) return slot
    }
    return -1
}
