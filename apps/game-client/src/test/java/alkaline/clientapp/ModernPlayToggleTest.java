package alkaline.clientapp;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

class ModernPlayToggleTest {
    @Test
    void formatsToggleSprintAndSneakReadouts() {
        assertEquals("", ModernPlay.formatMovementStatus(false, false, false, false, false, false));
        assertEquals("Sprinting (Toggled)",
                ModernPlay.formatMovementStatus(false, false, false, false, true, false));
        assertEquals("Sprinting (Toggled)",
                ModernPlay.formatMovementStatus(false, false, true, false, true, false));
        assertEquals("Sprinting (Key held)",
                ModernPlay.formatMovementStatus(false, false, true, true, false, false));
        assertEquals("Sneaking (Toggled)",
                ModernPlay.formatMovementStatus(false, false, false, false, false, true));
        assertEquals("Sneaking (Toggled)",
                ModernPlay.formatMovementStatus(false, true, false, false, false, true));
        assertEquals("Sneaking (Key held)",
                ModernPlay.formatMovementStatus(false, true, false, false, false, false));
        assertEquals("Flying (Boost)",
                ModernPlay.formatMovementStatus(true, false, true, false, false, false));
    }
}
