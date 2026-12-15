package alkaline.ui.menu

import alkaline.ui.hud.ContainerKind
import alkaline.ui.hud.ContainerView
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.unit.IntOffset
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class ContainerLayoutTest {
    @Test
    fun inventoryLayoutSupportsLegacy45AndModern46Slots() {
        val legacy = layoutOf(ContainerView(ContainerKind.INVENTORY, "Inventory", List(45) { null }, ownSlots = 45))
        assertEquals(45, legacy.slots.size)
        assertEquals(176, legacy.width)
        assertEquals(166, legacy.height)

        val modern = layoutOf(ContainerView(ContainerKind.INVENTORY, "Inventory", List(46) { null }, ownSlots = 46))
        assertEquals(46, modern.slots.size)
        assertEquals(IntOffset(77, 62), modern.slots[45])
    }

    @Test
    fun brewingStandSupportsLegacy4AndModern5OwnSlots() {
        val legacy = layoutOf(ContainerView(ContainerKind.BREWING_STAND, "Brewing", List(40) { null }, ownSlots = 4))
        assertEquals(40, legacy.slots.size)

        val modern = layoutOf(ContainerView(ContainerKind.BREWING_STAND, "Brewing", List(41) { null }, ownSlots = 5))
        assertEquals(41, modern.slots.size)
        assertEquals(IntOffset(17, 17), modern.slots[4])
    }

    @Test
    fun horseLayoutHidesArmorSlotWhenHorseHasNoArmorAndAddsChestSlots() {
        val plainHorse = layoutOf(
            ContainerView(ContainerKind.HORSE, "Horse", List(38) { null }, ownSlots = 2, horseChest = false, horseArmor = false),
        )
        assertEquals(38, plainHorse.slots.size)
        assertEquals(setOf(1), plainHorse.hidden)

        val chestedHorse = layoutOf(
            ContainerView(ContainerKind.HORSE, "Donkey", List(53) { null }, ownSlots = 17, horseChest = true, horseArmor = true),
        )
        assertEquals(53, chestedHorse.slots.size)
        assertTrue(chestedHorse.hidden.isEmpty())
    }

    @Test
    fun slotAtHitTestsSlotsPanelBackgroundAndOutsideAndSkipsHiddenSlots() {
        val layout = layoutOf(
            ContainerView(ContainerKind.HORSE, "Horse", List(38) { null }, ownSlots = 2, horseChest = false, horseArmor = false),
        )
        val panel = Offset(100f, 50f)
        val unit = 2f

        // Outside the panel bounds returns -999.
        assertEquals(-999, slotAt(Offset(50f, 50f), panel, unit, layout))
        // Inside slot 0 at (8, 18) returns 0.
        assertEquals(0, slotAt(Offset(100f + 10f * unit, 50f + 20f * unit), panel, unit, layout))
        // Inside hidden slot 1 at (8, 36) returns -1 (panel background).
        assertEquals(-1, slotAt(Offset(100f + 10f * unit, 50f + 38f * unit), panel, unit, layout))
        // Empty margin inside panel returns -1.
        assertEquals(-1, slotAt(Offset(100f + 2f * unit, 50f + 2f * unit), panel, unit, layout))
    }

    @Test
    fun isResultIdentifiesOutputSlotsByContainerKind() {
        assertTrue(isResult(ContainerKind.INVENTORY, 0))
        assertFalse(isResult(ContainerKind.INVENTORY, 1))
        assertTrue(isResult(ContainerKind.CRAFTING_TABLE, 0))
        assertTrue(isResult(ContainerKind.FURNACE, 2))
        assertTrue(isResult(ContainerKind.ANVIL, 2))
        assertTrue(isResult(ContainerKind.VILLAGER, 2))
        assertFalse(isResult(ContainerKind.CHEST, 0))
    }
}
