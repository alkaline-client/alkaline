package alkaline.ui.hud

import alkaline.renderer.asset.AssetSource
import alkaline.renderer.image.ImageDecoder
import alkaline.renderer.image.RgbaImage
import alkaline.ui.foundation.rgbaBitmap
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.ImageBitmap
import java.util.concurrent.ConcurrentHashMap

/**
 * Vanilla textures the HUD draws (icons.png for hearts and hunger, item sprites for the hotbar, inventory.png for
 * effect icons), decoded from the game's assets on first use and cached. Animated sprites (vertical strips) show
 * their first frame. Without assets every lookup returns null and elements fall back to text.
 */
class HudSprites(private val assets: AssetSource?) {
    private val cache = ConcurrentHashMap<String, Entry>()

    private class Entry(val bitmap: ImageBitmap?)

    /**
     * Looks up a texture by path under `textures/` without `.png` (for example `gui/icons`),
     * or a generated image stored with [put] under a `gen:` key.
     */
    fun texture(path: String): ImageBitmap? =
        if (path.startsWith(GENERATED)) cache[path]?.bitmap else cache.computeIfAbsent(path) { Entry(load(it)) }.bitmap

    /** Stores a rendered image from any thread under a key starting with `gen:`. */
    fun put(key: String, image: RgbaImage) {
        require(key.startsWith(GENERATED)) { "Generated keys start with $GENERATED" }
        cache[key] = Entry(rgbaBitmap(image))
    }

    private fun load(path: String): ImageBitmap? {
        val source = assets ?: return null
        return runCatching {
            source.open("assets/minecraft/textures/$path.png")?.use { input ->
                val image = ImageDecoder.decode(input)
                val firstFrame = image.height() > image.width() && (
                    path.startsWith("items/") || path.startsWith("item/") || path.startsWith("block/")
                )
                rgbaBitmap(image, if (firstFrame) image.width() else image.height())
            }
        }.getOrNull()
    }

    private companion object {
        const val GENERATED = "gen:"
    }
}

/** Sprites of the active game session for HUD elements; null in menus and previews without assets. */
val LocalHudSprites = staticCompositionLocalOf<HudSprites?> { null }
