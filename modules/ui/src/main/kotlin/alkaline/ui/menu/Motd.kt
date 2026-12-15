package alkaline.ui.menu

import alkaline.ui.foundation.LEGACY_CHAT_COLORS
import alkaline.ui.foundation.parseLegacyText
import alkaline.ui.foundation.stripLegacyFormatting
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.text.AnnotatedString

/**
 * Converts section-sign formatted server MOTDs to theme-aware styled text: white and grays follow
 * [foreground]/[muted], bright colors are darkened on light themes for legibility, and leading
 * centering spaces are stripped so lines align cleanly on server cards.
 */
internal fun formatLegacy(text: String, foreground: Color, muted: Color, dark: Boolean): AnnotatedString =
    parseLegacyText(text, foreground, stripLeadingSpaces = true) { digit ->
        themed(digit, foreground, muted, dark)
    }

private fun themed(digit: Int, foreground: Color, muted: Color, dark: Boolean): Color = when (digit) {
    15 -> foreground
    7 -> muted
    8 -> muted.copy(alpha = 0.7f)
    else -> {
        val color = Color(LEGACY_CHAT_COLORS[digit].toInt())
        if (dark) color else lerp(color, Color.Black, 0.35f)
    }
}

/** Strips section-sign formatting codes for search and accessibility text. */
internal fun stripLegacy(text: String): String = stripLegacyFormatting(text)
