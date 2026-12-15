package alkaline.ui.foundation

import alkaline.client.hardware.HardwareProfile
import alkaline.client.modules.Modules
import alkaline.client.settings.ClientSettings
import alkaline.client.settings.GuiScale
import alkaline.config.Setting
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class SettingPresentationTest {
    private val presentation = DefaultSettingPresentation

    @Test
    fun intSpecsExposeExpectedStepsDeferralAndLabels() {
        val fps = presentation.intSpec(ClientSettings.VIDEO_FRAME_LIMIT)
        assertEquals(10, fps.step)
        assertFalse(fps.deferUntilRelease)
        assertEquals("Unlimited", fps.format(ClientSettings.FRAME_LIMIT_UNLIMITED, 1f, 0))
        assertEquals("120 fps", fps.format(120, 1f, 0))

        val hudRate = presentation.intSpec(ClientSettings.HUD_RATE)
        assertEquals(10, hudRate.step)
        assertEquals("Refresh rate · 144 Hz", hudRate.format(ClientSettings.HUD_RATE_DISPLAY, 1f, 144))
        assertEquals("Refresh rate", hudRate.format(ClientSettings.HUD_RATE_DISPLAY, 1f, 0))
        assertEquals("60 fps", hudRate.format(60, 1f, 144))

        val guiScale = presentation.intSpec(ClientSettings.GUI_SCALE)
        assertTrue(guiScale.deferUntilRelease)
        assertEquals("Auto · 125%", guiScale.format(GuiScale.AUTO, 1.25f, 0))
    }

    @Test
    fun floatSpecsPreserveVanillaLabelsAndSentinels() {
        val fov = presentation.floatSpec(ClientSettings.WORLD_FOV)
        assertEquals(1f, fov.step)
        assertEquals("Normal", fov.format(70f))
        assertEquals("Quake Pro", fov.format(110f))
        assertEquals("90", fov.format(90f))

        val brightness = presentation.floatSpec(ClientSettings.WORLD_BRIGHTNESS)
        assertEquals("Moody", brightness.format(0f))
        assertEquals("Bright", brightness.format(1f))
        assertEquals("+50%", brightness.format(0.5f))

        val sensitivity = presentation.floatSpec(ClientSettings.MOUSE_SENSITIVITY)
        assertEquals("*yawn*", sensitivity.format(0f))
        assertEquals("100%", sensitivity.format(0.5f))
        assertEquals("HYPERSPEED!!!", sensitivity.format(1f))

        val masterVolume = presentation.floatSpec(ClientSettings.AUDIO_VOLUMES.first())
        assertEquals("Off", masterVolume.format(0f))
        assertEquals("75%", masterVolume.format(0.75f))

        val zoom = presentation.floatSpec(Modules.ZOOM_FACTOR)
        assertEquals(0.5f, zoom.step)
        assertEquals("4.0×", zoom.format(4f))
    }

    @Test
    fun enumAndBindingLabelsFormatHumanReadableNames() {
        assertEquals("X11", presentation.enumLabel(ClientSettings.WindowSystem.X11))
        assertEquals("Monet Dark", presentation.enumLabel(ClientSettings.Theme.MONET_DARK))
        assertEquals("Not bound", bindingLabel(Setting.KeySetting.NONE))
        assertEquals("W", bindingLabel("key:W"))
        assertEquals("Right button", bindingLabel("mouse:right"))
        assertEquals("Mouse 4", bindingLabel("mouse:x1"))
        assertEquals("Auto", presentation.enumLabel(HardwareProfile.AUTO))
        assertEquals("Balanced", presentation.enumLabel(HardwareProfile.BALANCED))
        assertEquals("GPU-limited", presentation.enumLabel(HardwareProfile.STRONG_CPU))
        assertEquals("CPU-limited", presentation.enumLabel(HardwareProfile.STRONG_GPU))
        assertEquals("Low-end", presentation.enumLabel(HardwareProfile.LOW_END))
    }
}
