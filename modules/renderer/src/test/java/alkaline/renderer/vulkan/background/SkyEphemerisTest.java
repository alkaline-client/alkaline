package alkaline.renderer.vulkan.background;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.time.Instant;
import org.junit.jupiter.api.Test;

/** Checks the Blue Planet's sky against dated events: eclipses, a greatest elongation and oppositions. */
class SkyEphemerisTest {
    private static double t(String instant) {
        return SkyEphemeris.centuries(Instant.parse(instant).toEpochMilli());
    }

    private static double elongation(String instant, int planet) {
        float[] out = new float[SkyEphemeris.PLANETS];
        SkyEphemeris.planetElongations(t(instant), out);
        return Math.toDegrees(out[planet]);
    }

    @Test
    void moonIsNewAtASolarEclipseAndFullAtALunarEclipse() {
        // Total solar eclipse, 2024-04-08 ~18:20 UTC; total lunar eclipse, 2025-03-14 ~06:55 UTC.
        assertEquals(180.0, Math.toDegrees(SkyEphemeris.moonPhaseAngle(t("2024-04-08T18:20:00Z"))), 2.0);
        assertEquals(0.0, Math.toDegrees(SkyEphemeris.moonPhaseAngle(t("2025-03-14T06:55:00Z"))), 2.0);
    }

    @Test
    void planetsMatchPublishedElongationsAndOppositions() {
        assertEquals(47.2, elongation("2025-01-10T00:00:00Z", 0), 1.0);                  // Venus, greatest east
        assertEquals(180.0, Math.abs(elongation("2025-01-16T00:00:00Z", 1)), 1.5);      // Mars at opposition
        assertEquals(180.0, Math.abs(elongation("2026-01-10T00:00:00Z", 2)), 1.5);      // Jupiter at opposition
        assertEquals(180.0, Math.abs(elongation("2025-09-21T00:00:00Z", 3)), 1.5);      // Saturn at opposition
    }
}
