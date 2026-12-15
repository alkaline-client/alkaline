package alkaline.ui.foundation

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class LegacyTextTest {
    @Test
    fun parsesColorAndFormattingCodesAndResetsOnColorChange() {
        val base = Color.White
        val parsed = parseLegacyText("§a§lBoldGreen§oItalic§cRedPlain§rBase", base)

        assertEquals("BoldGreenItalicRedPlainBase", parsed.text)
        assertEquals(4, parsed.spanStyles.size)

        val boldGreen = parsed.spanStyles[0]
        assertEquals(Color(LEGACY_CHAT_COLORS[0xA]), boldGreen.item.color)
        assertEquals(FontWeight.Bold, boldGreen.item.fontWeight)
        assertNull(boldGreen.item.fontStyle)

        val italic = parsed.spanStyles[1]
        assertEquals(Color(LEGACY_CHAT_COLORS[0xA]), italic.item.color)
        assertEquals(FontWeight.Bold, italic.item.fontWeight)
        assertEquals(FontStyle.Italic, italic.item.fontStyle)

        // Minecraft resets formatting flags whenever a new color code appears.
        val redPlain = parsed.spanStyles[2]
        assertEquals(Color(LEGACY_CHAT_COLORS[0xC]), redPlain.item.color)
        assertNull(redPlain.item.fontWeight)
        assertNull(redPlain.item.fontStyle)

        val reset = parsed.spanStyles[3]
        assertEquals(base, reset.item.color)
        assertNull(reset.item.fontWeight)
    }

    @Test
    fun combinesUnderlineAndStrikethroughDecorations() {
        val parsed = parseLegacyText("§n§mBoth", Color.White)
        assertEquals("Both", parsed.text)
        val style = parsed.spanStyles.single().item
        assertEquals(
            TextDecoration.combine(listOf(TextDecoration.Underline, TextDecoration.LineThrough)),
            style.textDecoration,
        )
    }

    @Test
    fun stripsLeadingSpacesPerLineWhenRequestedForMotds() {
        val parsed = parseLegacyText("   §eFirst line\n  §7Second line", Color.White, stripLeadingSpaces = true)
        assertEquals("First line\nSecond line", parsed.text)
    }

    @Test
    fun stripLegacyFormattingRemovesAllSectionCodes() {
        assertEquals("Hello World!", stripLegacyFormatting("§6§lHello §r§bWorld§k!"))
    }
}
