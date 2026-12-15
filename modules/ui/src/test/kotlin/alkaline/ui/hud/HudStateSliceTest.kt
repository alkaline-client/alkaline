package alkaline.ui.hud

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotSame
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Test

class HudStateSliceTest {
    @Test
    fun updatingOneGroupLeavesUnrelatedSlicesByReference() {
        val state = HudState()
        val initial = HudFrame.SAMPLE.copy(fps = 60, health = 20f, selected = 0)
        state.frame = initial

        val readoutsBefore = state.readouts
        val vitalsBefore = state.vitals
        val hotbarBefore = state.hotbar
        val armorBefore = state.armor
        val scoreboardBefore = state.scoreboard
        val chatBefore = state.chat
        val overlaysBefore = state.overlays

        // Changing FPS updates only readouts; other slices preserve reference identity.
        state.frame = initial.copy(fps = 144)
        assertNotSame(readoutsBefore, state.readouts)
        assertEquals(144, state.readouts.fps)
        assertSame(vitalsBefore, state.vitals)
        assertSame(hotbarBefore, state.hotbar)
        assertSame(armorBefore, state.armor)
        assertSame(scoreboardBefore, state.scoreboard)
        assertSame(chatBefore, state.chat)
        assertSame(overlaysBefore, state.overlays)

        // Changing health updates only vitals.
        val readoutsAfterFps = state.readouts
        state.frame = state.frame.copy(health = 12f)
        assertSame(readoutsAfterFps, state.readouts)
        assertNotSame(vitalsBefore, state.vitals)
        assertEquals(12f, state.vitals.health)
        assertSame(hotbarBefore, state.hotbar)
        assertSame(overlaysBefore, state.overlays)
    }
}
