package alkaline.ui.hud

import alkaline.client.modules.Modules
import alkaline.config.ConfigStore
import alkaline.renderer.vulkan.ui.ComposeLayerHost
import androidx.compose.material3.MaterialTheme
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.util.concurrent.TimeUnit

class HudEditorToolbarTest {
    @Test
    fun editorToolbarStaysCompactPillHeightInsteadOfStretchingToScreen() {
        val dir = Files.createTempDirectory("hud-toolbar-test")
        val store = ConfigStore(Modules.SCHEMA, dir.resolve("profile.json"))
        try {
            val editor = HudEditor()
            ComposeLayerHost(1280, 760, 1f, maxFramesPerSecond = 120) {
                MaterialTheme {
                    GameHud(HudFrame(), store, editor)
                }
            }.use { host ->
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                var latest: ComposeLayerHost.Frame? = null
                while (System.nanoTime() < deadline) {
                    val next = host.poll()
                    if (next != null) {
                        if (latest != null) host.release(latest)
                        latest = next
                        if (next.glass.any { !it.hud }) break
                    }
                    Thread.sleep(10)
                }
                val frame = requireNotNull(latest) { "HUD editor produced no frame." }
                try {
                    val toolbarRegions = frame.glass.filter { !it.hud }
                    assertEquals(1, toolbarRegions.size, "Expected one editor toolbar glass region.")
                    val toolbar = toolbarRegions.single()
                    val height = toolbar.bottom - toolbar.top
                    assertTrue(height in 48f..68f, "Expected compact 56dp toolbar pill, was height=$height")
                } finally {
                    host.release(frame)
                }
            }
        } finally {
            store.close()
        }
    }
}
