package alkaline.ui.foundation

import alkaline.renderer.image.RgbaImage
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.unit.Dp
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.ColorType
import org.jetbrains.skia.ImageInfo

/** Builds a Compose bitmap from straight-alpha ARGB pixels (world icons, player faces). */
internal fun argbBitmap(pixels: IntArray, width: Int, height: Int): ImageBitmap {
    val bytes = ByteArray(width * height * 4)
    for (index in 0 until width * height) {
        val argb = pixels[index]
        bytes[index * 4] = (argb and 0xFF).toByte()
        bytes[index * 4 + 1] = (argb shr 8 and 0xFF).toByte()
        bytes[index * 4 + 2] = (argb shr 16 and 0xFF).toByte()
        bytes[index * 4 + 3] = (argb ushr 24).toByte()
    }
    val info = ImageInfo(width, height, ColorType.BGRA_8888, ColorAlphaType.UNPREMUL)
    return org.jetbrains.skia.Image.makeRaster(info, bytes, width * 4).toComposeImageBitmap()
}

/** Builds a Compose bitmap from an [RgbaImage], optionally cropping to the top [height] rows (animated sprites). */
internal fun rgbaBitmap(image: RgbaImage, height: Int = image.height()): ImageBitmap {
    val pixels = if (height == image.height()) image.copyPixels() else image.copyPixels().copyOf(image.width() * height * 4)
    val info = ImageInfo(image.width(), height, ColorType.RGBA_8888, ColorAlphaType.UNPREMUL)
    return org.jetbrains.skia.Image.makeRaster(info, pixels, image.width() * 4).toComposeImageBitmap()
}

/** Decodes encoded image bytes (PNG/JPEG favicons, plugin icons, album covers); null if unreadable. */
internal fun pngBitmap(bytes: ByteArray): ImageBitmap? =
    runCatching { org.jetbrains.skia.Image.makeFromEncoded(bytes).toComposeImageBitmap() }.getOrNull()

/** Pixel art scaled with nearest-neighbor filtering, clipped to [shape]. */
@Composable
internal fun PixelImage(bitmap: ImageBitmap, size: Dp, shape: Shape, modifier: Modifier = Modifier) {
    Image(
        bitmap, null, modifier.size(size).clip(shape),
        filterQuality = FilterQuality.None,
    )
}
