package alkaline.ui.hud

import alkaline.client.modules.HudAnchor
import alkaline.client.modules.Modules
import alkaline.config.ConfigStore
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.nio.file.Files

class HudEditorMathTest {
    private val dir = Files.createTempDirectory("alkaline-hud-math-test")
    private val store = ConfigStore(Modules.SCHEMA, dir.resolve("profile.json"))

    @AfterEach
    fun cleanup() {
        store.close()
    }

    @Test
    fun anchoredPositionPlacesCornersAndCenterAccurately() {
        val topLeft = anchoredPosition(HudAnchor.TOP_LEFT, 10f, 12f, 100f, 40f, 1000, 600)
        assertEquals(Offset(10f, 12f), topLeft)

        val center = anchoredPosition(HudAnchor.CENTER, 0f, 0f, 100f, 40f, 1000, 600)
        assertEquals(Offset(450f, 280f), center)

        val bottomRight = anchoredPosition(HudAnchor.BOTTOM_RIGHT, -12f, -12f, 100f, 40f, 1000, 600)
        assertEquals(Offset(888f, 548f), bottomRight)
    }

    @Test
    fun snapPositionAlignsToScreenMarginNeighborGapAndClampsWithinScreen() {
        val editor = HudEditor()
        editor.bounds["other"] = Rect(left = 100f, top = 50f, right = 200f, bottom = 90f)

        // Near the 12dp screen margin (at density=1) and neighbor's bottom+8dp gap (98f).
        val snapped = snapPosition(
            editor = editor,
            id = "fps",
            moved = Offset(14f, 96f),
            width = 80f,
            height = 30f,
            screenWidth = 1000f,
            screenHeight = 600f,
            density = 1f,
        )
        assertEquals(12f, snapped.x)
        assertEquals(98f, snapped.y)
        assertEquals(listOf(12f), editor.guidesX)
        assertEquals(listOf(98f), editor.guidesY)

        // Dragging past the screen bounds clamps cleanly inside [0, screen - size].
        val clamped = snapPosition(
            editor = editor,
            id = "fps",
            moved = Offset(1200f, -50f),
            width = 80f,
            height = 30f,
            screenWidth = 1000f,
            screenHeight = 600f,
            density = 1f,
        )
        assertEquals(Offset(920f, 0f), clamped)
    }

    @Test
    fun commitPlacementSelectsNearestScreenThirdAnchorAndDpOffset() {
        val placement = requireNotNull(Modules.FPS.placement())
        commitPlacement(
            store = store,
            placement = placement,
            topLeft = Offset(1800f, 900f),
            width = 160f,
            height = 60f,
            screenWidth = 2000f,
            screenHeight = 1000f,
            density = 2f,
        )
        val snap = store.snapshot()
        assertEquals(HudAnchor.BOTTOM_RIGHT, snap.get(placement.anchor()))
        // Expected offset: (1800 - (2000 - 160)) / 2 = -20dp, (900 - (1000 - 60)) / 2 = -20dp.
        assertEquals(-20f, snap.get(placement.x()))
        assertEquals(-20f, snap.get(placement.y()))
    }
}
