package alkaline.protocol.modern;

/**
 * The world border as the client sees it (26.3 {@code WorldBorder} with its static and moving extents): a
 * square around a center whose size can move toward a target over a number of ticks. The server sets it with
 * Initialize Border and the Set Border packets; {@link #tick} advances a moving border once per client tick, as
 * the client level does before its entities tick. Game thread only.
 */
public final class ModernWorldBorder {
    private static final double DEFAULT_SIZE = 5.9999968E7;

    private double centerX;
    private double centerZ;
    private int absoluteMaxSize = 29999984;
    // a moving extent when lerpTicks > 0, else static at size
    private double from;
    private double to;
    private long lerpDuration;
    private long lerpProgress;
    private double size = DEFAULT_SIZE;

    /** Initialize Border. */
    public void initialize(double centerX, double centerZ, double oldSize, double newSize, long lerpTicks,
                           int absoluteMaxSize) {
        this.centerX = centerX;
        this.centerZ = centerZ;
        this.absoluteMaxSize = absoluteMaxSize;
        if (lerpTicks > 0) {
            lerpSizeBetween(oldSize, newSize, lerpTicks);
        } else {
            setSize(newSize);
        }
    }

    /** Set Border Center. */
    public void setCenter(double x, double z) {
        centerX = x;
        centerZ = z;
    }

    /** Set Border Size. */
    public void setSize(double size) {
        lerpDuration = 0;
        lerpProgress = 0;
        this.size = size;
    }

    /** Set Border Lerp Size. */
    public void lerpSizeBetween(double from, double to, long ticks) {
        if (from == to || ticks <= 0) {
            setSize(to);
            return;
        }
        this.from = from;
        this.to = to;
        lerpDuration = ticks;
        lerpProgress = ticks;
        size = calculateSize();
    }

    /** One tick of a moving border (MovingBorderExtent.update). */
    public void tick() {
        if (lerpProgress <= 0) {
            return;
        }
        lerpProgress--;
        size = calculateSize();
        if (lerpProgress <= 0) {
            setSize(to);
        }
    }

    private double calculateSize() {
        double progress = (double) (lerpDuration - lerpProgress) / lerpDuration;
        return progress < 1.0 ? from + progress * (to - from) : to;
    }

    public double size() {
        return size;
    }

    public double minX() {
        return Math.clamp(centerX - size / 2.0, -absoluteMaxSize, absoluteMaxSize);
    }

    public double minZ() {
        return Math.clamp(centerZ - size / 2.0, -absoluteMaxSize, absoluteMaxSize);
    }

    public double maxX() {
        return Math.clamp(centerX + size / 2.0, -absoluteMaxSize, absoluteMaxSize);
    }

    public double maxZ() {
        return Math.clamp(centerZ + size / 2.0, -absoluteMaxSize, absoluteMaxSize);
    }

    /** WorldBorder.isWithinBounds(x, z, margin). */
    boolean isWithinBounds(double x, double z, double margin) {
        return x >= minX() - margin && x < maxX() + margin && z >= minZ() - margin && z < maxZ() + margin;
    }

    /** WorldBorder.isInsideCloseToBorder: only an entity near the border collides with it. */
    boolean isInsideCloseToBorder(double x, double z, double[] box) {
        double boxMax = Math.max(Math.max(Math.abs(box[3] - box[0]), Math.abs(box[5] - box[2])), 1.0);
        double distance = Math.min(Math.min(x - minX(), maxX() - x), Math.min(z - minZ(), maxZ() - z));
        return distance < boxMax * 2.0 && isWithinBounds(x, z, boxMax);
    }

    /**
     * The border's collision shape, everything outside the square rounded outward to whole blocks: four slabs
     * as boxes {minX, minY, minZ, maxX, maxY, maxZ}.
     */
    double[] collisionBoxes() {
        double inf = Double.POSITIVE_INFINITY;
        double west = Math.floor(minX());
        double north = Math.floor(minZ());
        double east = Math.ceil(maxX());
        double south = Math.ceil(maxZ());
        return new double[] {
            -inf, -inf, -inf, west, inf, inf,
            east, -inf, -inf, inf, inf, inf,
            west, -inf, -inf, east, inf, north,
            west, -inf, south, east, inf, inf,
        };
    }
}
