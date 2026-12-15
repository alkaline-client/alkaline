package alkaline.ui.foundation

import alkaline.renderer.world.CustomColors
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration

/** Minecraft's 16 standard section-sign text colors (sRGB), indexed by hex digit 0..f. */
internal val LEGACY_CHAT_COLORS = longArrayOf(
    0xFF000000, 0xFF0000AA, 0xFF00AA00, 0xFF00AAAA, 0xFFAA0000, 0xFFAA00AA, 0xFFFFAA00, 0xFFAAAAAA,
    0xFF555555, 0xFF5555FF, 0xFF55FF55, 0xFF55FFFF, 0xFFFF5555, 0xFFFF55FF, 0xFFFFFF55, 0xFFFFFFFF,
)

private val SECTION_CODE = Regex("§.")

/** Resource-pack text color overrides (OptiFine color.properties), shared across HUD text and tooltips. */
internal object LegacyPalette {
    @Volatile
    private var colors: CustomColors = CustomColors.NONE

    fun use(value: CustomColors) {
        colors = value
    }

    fun code(index: Int): Long {
        val custom = colors.textCode(index)
        return if (custom >= 0) 0xFF000000 or custom.toLong() else LEGACY_CHAT_COLORS[index]
    }

    fun xpBar(): Long {
        val custom = colors.xpBarText()
        return if (custom >= 0) 0xFF000000 or custom.toLong() else 0xFF80FF20
    }
}

/** Removes section-sign formatting codes from [text]. */
internal fun stripLegacyFormatting(text: String): String = text.replace(SECTION_CODE, "")

/**
 * Parses Minecraft section-sign formatted text into styled spans. Color codes (0..f) reset bold/italic/
 * underline/strikethrough as in vanilla; `k` (obfuscated) is left plain. Set [stripLeadingSpaces] for
 * server MOTDs that pad lines with spaces to center them in vanilla's list.
 */
internal fun parseLegacyText(
    text: String,
    baseColor: Color,
    stripLeadingSpaces: Boolean = false,
    resolveColor: (Int) -> Color = { Color(LegacyPalette.code(it)) },
): AnnotatedString = buildAnnotatedString {
    var color = baseColor
    var bold = false
    var italic = false
    var underline = false
    var strike = false
    val run = StringBuilder()

    fun flush() {
        if (run.isEmpty()) return
        val decoration = when {
            underline && strike -> TextDecoration.combine(listOf(TextDecoration.Underline, TextDecoration.LineThrough))
            underline -> TextDecoration.Underline
            strike -> TextDecoration.LineThrough
            else -> null
        }
        pushStyle(
            SpanStyle(
                color = color,
                fontWeight = if (bold) FontWeight.Bold else null,
                fontStyle = if (italic) FontStyle.Italic else null,
                textDecoration = decoration,
            ),
        )
        append(run.toString())
        pop()
        run.setLength(0)
    }

    var lineStart = true
    var index = 0
    while (index < text.length) {
        val char = text[index]
        if (char == '§' && index + 1 < text.length) {
            flush()
            val code = text[index + 1].lowercaseChar()
            val digit = "0123456789abcdef".indexOf(code)
            when {
                digit >= 0 -> {
                    color = resolveColor(digit)
                    bold = false; italic = false; underline = false; strike = false
                }
                code == 'l' -> bold = true
                code == 'o' -> italic = true
                code == 'n' -> underline = true
                code == 'm' -> strike = true
                code == 'r' -> {
                    color = baseColor
                    bold = false; italic = false; underline = false; strike = false
                }
            }
            index += 2
            continue
        }
        if (stripLeadingSpaces) {
            if (char == '\n') {
                lineStart = true
            } else if (lineStart && char == ' ') {
                index++
                continue
            } else {
                lineStart = false
            }
        }
        run.append(char)
        index++
    }
    flush()
}
