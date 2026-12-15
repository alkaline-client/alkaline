package alkaline.ui.hud

import alkaline.renderer.asset.AssetSource
import alkaline.renderer.vulkan.ui.ComposeLayerHost
import androidx.compose.foundation.layout.Box
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.nio.ByteOrder
import java.util.concurrent.TimeUnit
import javax.imageio.ImageIO

class StatusBarTest {
    private fun solidPng(width: Int, height: Int, argb: Int): ByteArray {
        val image = BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB)
        for (y in 0 until height) {
            for (x in 0 until width) {
                image.setRGB(x, y, argb)
            }
        }
        val out = ByteArrayOutputStream()
        ImageIO.write(image, "PNG", out)
        return out.toByteArray()
    }

    private fun renderStatus(sprites: HudSprites?, frame: HudFrame): Pair<IntArray, Int> {
        val width = 364
        val height = 52
        ComposeLayerHost(width, height, 1f, maxFramesPerSecond = 120) {
            MaterialTheme {
                CompositionLocalProvider(LocalHudSprites provides sprites) {
                    Box(Modifier) {
                        Status(frame, preview = false)
                    }
                }
            }
        }.use { host ->
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            var rendered: ComposeLayerHost.Frame? = null
            while (System.nanoTime() < deadline) {
                val next = host.poll()
                if (next != null) {
                    if (rendered != null) host.release(rendered)
                    rendered = next
                    if (next.contentBands?.isNotEmpty() == true) break
                }
                Thread.sleep(10)
            }
            val result = requireNotNull(rendered) { "Status composable produced no frame." }
            val pixels = IntArray(width * height)
            result.pixels.duplicate().order(ByteOrder.LITTLE_ENDIAN).asIntBuffer().get(pixels)
            host.release(result)
            return pixels to width
        }
    }

    @Test
    fun rendersModernHeartsHungerAndXpSpritesWhenIconsAtlasIsAbsent() {
        val entries = mapOf(
            "assets/minecraft/textures/gui/sprites/hud/heart/container.png" to solidPng(9, 9, 0xFF202020.toInt()),
            "assets/minecraft/textures/gui/sprites/hud/heart/full.png" to solidPng(9, 9, 0xFFE51919.toInt()),
            "assets/minecraft/textures/gui/sprites/hud/food_empty.png" to solidPng(9, 9, 0xFF332211.toInt()),
            "assets/minecraft/textures/gui/sprites/hud/food_full.png" to solidPng(9, 9, 0xFFD98B26.toInt()),
            "assets/minecraft/textures/gui/sprites/hud/experience_bar_background.png" to solidPng(182, 5, 0xFF103010.toInt()),
            "assets/minecraft/textures/gui/sprites/hud/experience_bar_progress.png" to solidPng(182, 5, 0xFF55FF33.toInt()),
        )
        val source = object : AssetSource {
            override fun open(path: String): InputStream? = entries[path]?.let(::ByteArrayInputStream)
            override fun describe(): String = "synthetic-modern-hud"
        }
        val frame = HudFrame(health = 20f, food = 20, level = 0, experience = 0.5f)
        val (pixels, width) = renderStatus(HudSprites(source), frame)

        // Bgra8 premul in pixel buffer: 0xAARRGGBB in little-endian int matches BufferedImage ARGB.
        fun pixelAt(x: Int, y: Int): Int = pixels[y * width + x]

        // Heart row at y=10..18 (Px=2.dp so 2x -> y=20..36, x=0..18); food at right side (x=(182-9)*2=346).
        assertEquals(0xFFE51919.toInt(), pixelAt(6, 26))
        assertEquals(0xFFD98B26.toInt(), pixelAt(350, 26))
        // XP progress (left half of bar) vs unfilled background (right half of bar) at y=21*2=42..50.
        assertEquals(0xFF55FF33.toInt(), pixelAt(20, 44))
        assertEquals(0xFF103010.toInt(), pixelAt(300, 44))
    }

    @Test
    fun fallsBackToTextOnlyWhenBothLegacyAndModernSpritesAreAbsent() {
        val (pixels, _) = renderStatus(HudSprites(null), HudFrame(health = 20f, food = 20))
        // Verify something rendered (the text fallback) and it does not match the red heart fill color.
        assertTrue(pixels.any { it != 0 })
        assertTrue(pixels.none { it == 0xFFE51919.toInt() })
    }
}
