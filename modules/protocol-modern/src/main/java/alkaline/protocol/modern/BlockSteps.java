package alkaline.protocol.modern;

import java.util.HashSet;
import java.util.Set;

/**
 * The blocks a moving box passes through, in vanilla's order (26.3 {@code BlockGetter.forEachBlockIntersectedBetween}
 * with {@code BlockPos.betweenCornersInDirection}): the cells of the box where it started, the cells its leading
 * corner crosses on the way, then the cells of the box where it ended. Movement uses it to find the blocks whose
 * {@code entityInside} effects apply (cobwebs, honey, bubble columns...). Not thread-safe.
 */
final class BlockSteps {
    interface Visitor {
        /** Returns false to stop. */
        boolean visit(int x, int y, int z, int iteration);
    }

    private final Set<Long> visited = new HashSet<>();

    /** {@code box} is the box at {@code to}: {minX, minY, minZ, maxX, maxY, maxZ}. */
    boolean forEach(double fromX, double fromY, double fromZ, double toX, double toY, double toZ, double[] box,
                    Visitor visitor) {
        double dx = toX - fromX;
        double dy = toY - fromY;
        double dz = toZ - fromZ;
        if (dx * dx + dy * dy + dz * dz < (double) (1.0E-5F * 1.0E-5F)) {
            // BlockPos.betweenClosed: x fastest, then y, then z
            int x0 = ModernMovement.floor(box[0]);
            int y0 = ModernMovement.floor(box[1]);
            int z0 = ModernMovement.floor(box[2]);
            int x1 = ModernMovement.floor(box[3]);
            int y1 = ModernMovement.floor(box[4]);
            int z1 = ModernMovement.floor(box[5]);
            for (int z = z0; z <= z1; z++) {
                for (int y = y0; y <= y1; y++) {
                    for (int x = x0; x <= x1; x++) {
                        if (!visitor.visit(x, y, z, 0)) {
                            return false;
                        }
                    }
                }
            }
            return true;
        }
        visited.clear();
        double[] start = {box[0] - dx, box[1] - dy, box[2] - dz, box[3] - dx, box[4] - dy, box[5] - dz};
        if (!corners(start, dx, dy, dz, visitor, 0, false)) {
            return false;
        }
        int iterations = alongTravel(dx, dy, dz, box, visitor);
        if (iterations < 0) {
            return false;
        }
        return corners(box, dx, dy, dz, visitor, iterations + 1, true);
    }

    private boolean corners(double[] box, double dx, double dy, double dz, Visitor visitor, int iteration,
                            boolean onlyNew) {
        return corners(ModernMovement.floor(box[0]), ModernMovement.floor(box[1]), ModernMovement.floor(box[2]),
                ModernMovement.floor(box[3]), ModernMovement.floor(box[4]), ModernMovement.floor(box[5]), dx, dy, dz,
                visitor, iteration, onlyNew);
    }

    /**
     * BlockPos.betweenCornersInDirection: starting at the corner facing away from the travel, stepping the axes
     * of Direction.axisStepOrder with the last one fastest. Records every cell; with {@code onlyNew}, visits only
     * cells not seen before.
     */
    private boolean corners(int ax, int ay, int az, int bx, int by, int bz, double dx, double dy, double dz,
                            Visitor visitor, int iteration, boolean onlyNew) {
        int minX = Math.min(ax, bx);
        int minY = Math.min(ay, by);
        int minZ = Math.min(az, bz);
        int[] diff = {Math.max(ax, bx) - minX, Math.max(ay, by) - minY, Math.max(az, bz) - minZ};
        int[] start = {dx >= 0.0 ? minX : minX + diff[0], dy >= 0.0 ? minY : minY + diff[1],
            dz >= 0.0 ? minZ : minZ + diff[2]};
        int[] sign = {dx >= 0.0 ? 1 : -1, dy >= 0.0 ? 1 : -1, dz >= 0.0 ? 1 : -1};
        int[] order = Math.abs(dx) < Math.abs(dz) ? new int[] {1, 2, 0} : new int[] {1, 0, 2};
        int first = order[0];
        int second = order[1];
        int third = order[2];
        int[] cell = new int[3];
        for (int i = 0; i <= diff[first]; i++) {
            for (int j = 0; j <= diff[second]; j++) {
                for (int k = 0; k <= diff[third]; k++) {
                    cell[first] = start[first] + sign[first] * i;
                    cell[second] = start[second] + sign[second] * j;
                    cell[third] = start[third] + sign[third] * k;
                    boolean fresh = visited.add(key(cell[0], cell[1], cell[2]));
                    if ((fresh || !onlyNew) && !visitor.visit(cell[0], cell[1], cell[2], iteration)) {
                        return false;
                    }
                }
            }
        }
        return true;
    }

    /** BlockGetter.addCollisionsAlongTravel: a voxel walk of the box's far corner. */
    private int alongTravel(double dx, double dy, double dz, double[] box, Visitor visitor) {
        double sizeX = box[3] - box[0];
        double sizeY = box[4] - box[1];
        double sizeZ = box[5] - box[2];
        int[] corner = furthestCorner(dx, dy, dz);
        double toX = (box[0] + box[3]) * 0.5 + sizeX * 0.5 * corner[0];
        double toY = (box[1] + box[4]) * 0.5 + sizeY * 0.5 * corner[1];
        double toZ = (box[2] + box[5]) * 0.5 + sizeZ * 0.5 * corner[2];
        double fromX = toX - dx;
        double fromY = toY - dy;
        double fromZ = toZ - dz;
        int cx = ModernMovement.floor(fromX);
        int cy = ModernMovement.floor(fromY);
        int cz = ModernMovement.floor(fromZ);
        int signX = (int) Math.signum(dx);
        int signY = (int) Math.signum(dy);
        int signZ = (int) Math.signum(dz);
        double tDeltaX = signX == 0 ? Double.MAX_VALUE : signX / dx;
        double tDeltaY = signY == 0 ? Double.MAX_VALUE : signY / dy;
        double tDeltaZ = signZ == 0 ? Double.MAX_VALUE : signZ / dz;
        double tX = tDeltaX * (signX > 0 ? 1.0 - frac(fromX) : frac(fromX));
        double tY = tDeltaY * (signY > 0 ? 1.0 - frac(fromY) : frac(fromY));
        double tZ = tDeltaZ * (signZ > 0 ? 1.0 - frac(fromZ) : frac(fromZ));
        int iterations = 0;
        while (tX <= 1.0 || tY <= 1.0 || tZ <= 1.0) {
            if (tX < tY) {
                if (tX < tZ) {
                    cx += signX;
                    tX += tDeltaX;
                } else {
                    cz += signZ;
                    tZ += tDeltaZ;
                }
            } else if (tY < tZ) {
                cy += signY;
                tY += tDeltaY;
            } else {
                cz += signZ;
                tZ += tDeltaZ;
            }
            double[] hit = clip(cx, cy, cz, cx + 1, cy + 1, cz + 1, fromX, fromY, fromZ, toX, toY, toZ);
            if (hit != null) {
                iterations++;
                double hitX = Math.clamp(hit[0], cx + 1.0E-5F, cx + 1.0 - 1.0E-5F);
                double hitY = Math.clamp(hit[1], cy + 1.0E-5F, cy + 1.0 - 1.0E-5F);
                double hitZ = Math.clamp(hit[2], cz + 1.0E-5F, cz + 1.0 - 1.0E-5F);
                int oppositeX = ModernMovement.floor(hitX - sizeX * corner[0]);
                int oppositeY = ModernMovement.floor(hitY - sizeY * corner[1]);
                int oppositeZ = ModernMovement.floor(hitZ - sizeZ * corner[2]);
                if (!corners(cx, cy, cz, oppositeX, oppositeY, oppositeZ, dx, dy, dz, visitor, iterations, true)) {
                    return -1;
                }
            }
        }
        return iterations;
    }

    /** BlockGetter.getFurthestCorner (as vanilla writes it, axes swapped as they are there). */
    private static int[] furthestCorner(double dx, double dy, double dz) {
        double xDot = Math.abs(dx);
        double yDot = Math.abs(dy);
        double zDot = Math.abs(dz);
        int xSign = dx >= 0.0 ? 1 : -1;
        int ySign = dy >= 0.0 ? 1 : -1;
        int zSign = dz >= 0.0 ? 1 : -1;
        if (xDot <= yDot && xDot <= zDot) {
            return new int[] {-xSign, -zSign, ySign};
        }
        return yDot <= zDot ? new int[] {zSign, -ySign, -xSign} : new int[] {-ySign, xSign, -zSign};
    }

    /** Mth.frac. */
    private static double frac(double value) {
        return value - Math.floor(value);
    }

    /** AABB.clip: where the segment first enters the box, or null. */
    static double[] clip(double minX, double minY, double minZ, double maxX, double maxY, double maxZ,
                         double fromX, double fromY, double fromZ, double toX, double toY, double toZ) {
        double[] scale = {1.0};
        double dx = toX - fromX;
        double dy = toY - fromY;
        double dz = toZ - fromZ;
        boolean hit = false;
        if (dx > 1.0E-7) {
            hit |= clipPoint(scale, dx, dy, dz, minX, minY, maxY, minZ, maxZ, fromX, fromY, fromZ);
        } else if (dx < -1.0E-7) {
            hit |= clipPoint(scale, dx, dy, dz, maxX, minY, maxY, minZ, maxZ, fromX, fromY, fromZ);
        }
        if (dy > 1.0E-7) {
            hit |= clipPoint(scale, dy, dz, dx, minY, minZ, maxZ, minX, maxX, fromY, fromZ, fromX);
        } else if (dy < -1.0E-7) {
            hit |= clipPoint(scale, dy, dz, dx, maxY, minZ, maxZ, minX, maxX, fromY, fromZ, fromX);
        }
        if (dz > 1.0E-7) {
            hit |= clipPoint(scale, dz, dx, dy, minZ, minX, maxX, minY, maxY, fromZ, fromX, fromY);
        } else if (dz < -1.0E-7) {
            hit |= clipPoint(scale, dz, dx, dy, maxZ, minX, maxX, minY, maxY, fromZ, fromX, fromY);
        }
        return hit ? new double[] {fromX + scale[0] * dx, fromY + scale[0] * dy, fromZ + scale[0] * dz} : null;
    }

    private static boolean clipPoint(double[] scale, double da, double db, double dc, double point, double minB,
                                     double maxB, double minC, double maxC, double fromA, double fromB, double fromC) {
        double s = (point - fromA) / da;
        double pb = fromB + s * db;
        double pc = fromC + s * dc;
        if (0.0 < s && s < scale[0] && minB - 1.0E-7 < pb && pb < maxB + 1.0E-7 && minC - 1.0E-7 < pc
                && pc < maxC + 1.0E-7) {
            scale[0] = s;
            return true;
        }
        return false;
    }

    private static long key(int x, int y, int z) {
        return ((long) x & 0x3FFFFFFL) << 38 | ((long) z & 0x3FFFFFFL) << 12 | (long) y & 0xFFFL;
    }
}
