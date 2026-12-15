package alkaline.ui.hud

import alkaline.renderer.world.CustomColors
import alkaline.ui.foundation.LegacyPalette
import alkaline.ui.foundation.parseLegacyText
import alkaline.ui.foundation.stripLegacyFormatting
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString

/**
 * Resource-pack text colors (OptiFine text.code.0-15 and text.xpbar from color.properties), used in place
 * of the vanilla palette when set. The game updates them when resource packs load.
 */
object HudTextColors {
    fun use(value: CustomColors) = LegacyPalette.use(value)

    /** The ARGB color of section-sign code [index] (0-15). */
    fun code(index: Int): Long = LegacyPalette.code(index)

    /** The experience level number's ARGB color. */
    fun xpBar(): Long = LegacyPalette.xpBar()
}

/** Removes section-sign formatting codes. */
fun String.stripFormatting(): String = stripLegacyFormatting(this)

/**
 * Converts section-sign formatted text into styled spans using active [HudTextColors].
 */
fun formatted(text: String, base: Color): AnnotatedString = parseLegacyText(text, base)

/** Remembers formatted legacy text so unchanging HUD labels do not re-parse every recomposition. */
@Composable
fun rememberFormatted(text: String, base: Color): AnnotatedString =
    remember(text, base) { formatted(text, base) }
