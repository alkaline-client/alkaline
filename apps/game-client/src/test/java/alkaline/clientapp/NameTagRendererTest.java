package alkaline.clientapp;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class NameTagRendererTest {
    /** Only text that turns on random glyphs skips the layout cache, as VanillaFont reads style codes. */
    @Test
    void onlyObfuscatedTextIsLaidOutLive() {
        assertFalse(NameTagRenderer.obfuscated("Steve"));
        assertFalse(NameTagRenderer.obfuscated("§c[Red] §lSteve§r"));
        assertFalse(NameTagRenderer.obfuscated("ends with §"));
        assertFalse(NameTagRenderer.obfuscated("k§"));
        assertTrue(NameTagRenderer.obfuscated("§kSteve"));
        assertTrue(NameTagRenderer.obfuscated("§6VIP §KSteve"));
        assertTrue(NameTagRenderer.obfuscated("a§§kb"));  // the second § starts the code
        assertTrue(NameTagRenderer.obfuscated("§Kx"));  // Kelvin sign lower-cases to k, as in the font
    }
}
