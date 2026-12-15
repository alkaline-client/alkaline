package alkaline.ui.theme

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.unit.dp

/**
 * The Alkaline mark from `generic/logo/alkaline.svg`: two slanted strokes forming an open "A". The viewport is
 * cropped to the glyph's bounds (the source canvas is 1024 square with generous padding) so layouts size the
 * mark itself; tint it with the theme color at the call site.
 */
object AlkalineLogo {
    private const val LEFT = 333f
    private const val TOP = 292f
    private const val WIDTH = 652.5f - LEFT
    private const val HEIGHT = 750.286f - TOP

    /** Width over height of the mark. */
    const val ASPECT = WIDTH / HEIGHT

    /** Polygon vertices in normalized [0..1] mark coordinates (x, y pairs per closed stroke). */
    internal val contours: List<FloatArray> = listOf(
        floatArrayOf(
            (558.8f - LEFT) / WIDTH, 0f,
            (568f - LEFT) / WIDTH, 0f,
            (568f - LEFT) / WIDTH, (414.571f - TOP) / HEIGHT,
            0f, 1f,
            0f, (614.571f - TOP) / HEIGHT,
        ),
        floatArrayOf(
            (574f - LEFT) / WIDTH, 0f,
            1f, 0f,
            1f, (638.143f - TOP) / HEIGHT,
            (574f - LEFT) / WIDTH, 1f,
        ),
    )

    val Mark: ImageVector = ImageVector.Builder("AlkalineMark", (24f * ASPECT).dp, 24.dp, WIDTH, HEIGHT).apply {
        for (contour in contours) {
            path(fill = SolidColor(Color.Black)) {
                moveTo(contour[0] * WIDTH, contour[1] * HEIGHT)
                var i = 2
                while (i + 1 < contour.size) {
                    lineTo(contour[i] * WIDTH, contour[i + 1] * HEIGHT)
                    i += 2
                }
                close()
            }
        }
    }.build()
}
