package alkaline.renderer.vulkan.background;

/**
 * Low-precision positions of the Moon and the bright planets for the Blue Planet backdrop, so its sky matches the
 * real one on the day it is shown. Accuracy is about a degree, far below what a menu backdrop can show.
 *
 * <p>Sources: planetary mean elements and rates from JPL's "Approximate Positions of the Planets", Table 1
 * (E. M. Standish; mean ecliptic and equinox of J2000, valid 1800-2050;
 * https://ssd.jpl.nasa.gov/planets/approx_pos.html). The lunar phase angle uses the short series in J. Meeus,
 * <i>Astronomical Algorithms</i>, 2nd ed., chapter 48. Latitudes are ignored: every body is placed on the
 * ecliptic, a few degrees from its true place at most.
 */
final class SkyEphemeris {
    /** Venus, Mars, Jupiter, Saturn; the order the shader expects. */
    static final int PLANETS = 4;

    // Rows: a, e, I, L, longitude of perihelion, longitude of node; each followed by its rate per Julian century.
    private static final double[][] ELEMENTS = {
            {0.72333566, 0.00677672, 3.39467605, 181.97909950, 131.60246718, 76.67984255,
                    0.00000390, -0.00004107, -0.00078890, 58517.81538729, 0.00268329, -0.27769418},
            {1.52371034, 0.09339410, 1.84969142, -4.55343205, -23.94362959, 49.55953891,
                    0.00001847, 0.00007882, -0.00813131, 19140.30268499, 0.44441088, -0.29257343},
            {5.20288700, 0.04838624, 1.30439695, 34.39644051, 14.72847983, 100.47390909,
                    -0.00011607, -0.00013253, -0.00183714, 3034.74612775, 0.21252668, 0.20469106},
            {9.53667594, 0.05386179, 2.48599187, 49.95424423, 92.59887831, 113.66242448,
                    -0.00125060, -0.00050991, 0.00193609, 1222.49362201, -0.41897216, -0.28867794},
    };
    private static final double[] EARTH = {1.00000261, 0.01671123, -0.00001531, 100.46457166, 102.93768193, 0.0,
            0.00000562, -0.00004392, -0.01294668, 35999.37244981, 0.32327364, 0.0};

    private SkyEphemeris() {
    }

    /** Julian centuries since J2000.0 for a Unix time in milliseconds (UTC; the TT offset does not matter here). */
    static double centuries(long epochMillis) {
        double julianDay = epochMillis / 86_400_000.0 + 2_440_587.5;
        return (julianDay - 2_451_545.0) / 36_525.0;
    }

    /**
     * Writes each planet's elongation from the Sun along the ecliptic into {@code out}, in radians, positive
     * east of the Sun (evening sky), in {@code -PI..PI}.
     */
    static void planetElongations(double t, float[] out) {
        double[] earth = heliocentric(EARTH, t);
        double sunLongitude = Math.atan2(-earth[1], -earth[0]);
        for (int index = 0; index < PLANETS; index++) {
            double[] planet = heliocentric(ELEMENTS[index], t);
            double longitude = Math.atan2(planet[1] - earth[1], planet[0] - earth[0]);
            out[index] = (float) wrap(longitude - sunLongitude);
        }
    }

    /** The Moon's phase angle in radians: 0 at full Moon, PI at new Moon. */
    static double moonPhaseAngle(double t) {
        double elongation = Math.toRadians(297.8501921 + 445267.1114034 * t);
        double sunAnomaly = Math.toRadians(357.5291092 + 35999.0502909 * t);
        double moonAnomaly = Math.toRadians(134.9633964 + 477198.8675055 * t);
        double degrees = 180.0 - Math.toDegrees(elongation)
                - 6.289 * Math.sin(moonAnomaly)
                + 2.100 * Math.sin(sunAnomaly)
                - 1.274 * Math.sin(2.0 * elongation - moonAnomaly)
                - 0.658 * Math.sin(2.0 * elongation)
                - 0.214 * Math.sin(2.0 * moonAnomaly)
                - 0.110 * Math.sin(elongation);
        return Math.abs(wrap(Math.toRadians(degrees)));
    }

    /** Heliocentric ecliptic x, y (au) from mean elements: Kepler's equation, then the orbit's orientation. */
    private static double[] heliocentric(double[] elements, double t) {
        double a = elements[0] + elements[6] * t;
        double e = elements[1] + elements[7] * t;
        double inclination = Math.toRadians(elements[2] + elements[8] * t);
        double meanLongitude = elements[3] + elements[9] * t;
        double perihelion = elements[4] + elements[10] * t;
        double node = Math.toRadians(elements[5] + elements[11] * t);
        double meanAnomaly = wrap(Math.toRadians(meanLongitude - perihelion));
        double eccentric = meanAnomaly + e * Math.sin(meanAnomaly);
        for (int iteration = 0; iteration < 6; iteration++) {
            eccentric -= (eccentric - e * Math.sin(eccentric) - meanAnomaly) / (1.0 - e * Math.cos(eccentric));
        }
        double x = a * (Math.cos(eccentric) - e);
        double y = a * Math.sqrt(1.0 - e * e) * Math.sin(eccentric);
        double argument = Math.toRadians(perihelion) - node;
        double cosW = Math.cos(argument);
        double sinW = Math.sin(argument);
        double cosN = Math.cos(node);
        double sinN = Math.sin(node);
        double cosI = Math.cos(inclination);
        return new double[]{
                (cosW * cosN - sinW * sinN * cosI) * x + (-sinW * cosN - cosW * sinN * cosI) * y,
                (cosW * sinN + sinW * cosN * cosI) * x + (-sinW * sinN + cosW * cosN * cosI) * y};
    }

    private static double wrap(double radians) {
        double wrapped = Math.IEEEremainder(radians, 2.0 * Math.PI);
        return wrapped;
    }
}
