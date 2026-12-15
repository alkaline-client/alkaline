package alkaline.protocol.modern;

import alkaline.version.BlockTable;
import alkaline.version.ItemTable;
import alkaline.version.ShapeTable;
import alkaline.version.StateTable;
import alkaline.version.VersionData;

/**
 * Crosshair picking for 26.x, ported from 26.3 {@code BlockGetter.clip}, {@code VoxelShape.clip},
 * {@code ProjectileUtil.getEntityHitResult} and {@code GameRenderer.pick}.
 *
 * <p>Blocks test each cell's outline {@link ShapeTable} boxes (plus the block's random offset when it has one)
 * along a DDA traversal; entities test their scaled, pose-adjusted bounding boxes expanded by the held item's
 * {@code attack_range} hitbox margin (or 0.0 when none) within {@code entity_interaction_range} or the item's
 * {@code attack_range}.
 */
public final class ModernPicker {
    // 26.3 Direction 3D data values (Direction.STREAM_CODEC order)
    public static final int DOWN = 0;
    public static final int UP = 1;
    public static final int NORTH = 2;
    public static final int SOUTH = 3;
    public static final int WEST = 4;
    public static final int EAST = 5;

    /** A block hit (26.3 {@code BlockHitResult}). */
    public record BlockHit(int x, int y, int z, int direction, double hitX, double hitY, double hitZ,
                           boolean inside, double distance) {
        /** Click offset within the block cell, 0..1, for {@code ServerboundUseItemOnPacket}. */
        public float clickX() {
            return (float) (hitX - x);
        }

        public float clickY() {
            return (float) (hitY - y);
        }

        public float clickZ() {
            return (float) (hitZ - z);
        }
    }

    /** An entity hit (26.3 {@code EntityHitResult}); {@code hitX/Y/Z} are world coordinates. */
    public record EntityHit(ModernEntities.Entity entity, double hitX, double hitY, double hitZ, double distance) {
        /** Offset from the entity's feet position, for {@code ServerboundInteractPacket}. */
        public double relativeX() {
            return hitX - entity.x();
        }

        public double relativeY() {
            return hitY - entity.y();
        }

        public double relativeZ() {
            return hitZ - entity.z();
        }
    }

    /** Combined crosshair pick: whichever of entity or block is closer, plus the underlying block hit if any. */
    public record Pick(EntityHit entity, BlockHit block) {
        public static final Pick MISS = new Pick(null, null);

        public boolean hitEntity() {
            return entity != null;
        }

        public boolean hitBlock() {
            return entity == null && block != null;
        }
    }

    private static final double EPSILON = 1.0E-7;

    private final BlockTable blocks;
    private final StateTable states;
    private final ShapeTable shapes;
    private final ItemTable items;

    public ModernPicker(VersionData version) {
        this.blocks = version.blocks();
        this.states = blocks.states();
        this.shapes = states.shapes();
        this.items = version.items();
    }

    /**
     * Unit view direction from yaw and pitch in degrees, matching 26.3 {@code Entity.calculateViewVector}.
     */
    public static void lookVector(float yawDegrees, float pitchDegrees, double[] out) {
        double pitchRad = pitchDegrees * (Math.PI / 180.0);
        double yawRad = -yawDegrees * (Math.PI / 180.0);
        double cosYaw = Math.cos(yawRad);
        double sinYaw = Math.sin(yawRad);
        double cosPitch = Math.cos(pitchRad);
        double sinPitch = Math.sin(pitchRad);
        out[0] = sinYaw * cosPitch;
        out[1] = -sinPitch;
        out[2] = cosYaw * cosPitch;
    }

    /**
     * Picks the crosshair target from the eye along {@code (yaw, pitch)}, respecting the player's
     * {@code block_interaction_range}, {@code entity_interaction_range} and the held item's {@code attack_range}.
     */
    public Pick pick(ModernWorld world, ModernEntities entities, double eyeX, double eyeY, double eyeZ,
                     float yaw, float pitch, ModernAttributes attributes, ModernItemStack held, boolean creative) {
        double[] dir = new double[3];
        lookVector(yaw, pitch, dir);
        double blockRange = attributes.value(ModernAttributes.BLOCK_INTERACTION_RANGE);
        double entityRange = attributes.value(ModernAttributes.ENTITY_INTERACTION_RANGE);
        float margin = 0.0F;
        double minEntityRange = 0.0;
        if (held != null) {
            ItemTable.AttackRange range = effectiveAttackRange(held);
            if (range != null) {
                entityRange = creative ? range.maxCreativeReach() : range.maxReach();
                minEntityRange = creative ? range.minCreativeReach() : range.minReach();
                margin = range.hitboxMargin();
            }
        }
        double maxRange = Math.max(blockRange, entityRange);
        BlockHit block = clipBlocks(world, eyeX, eyeY, eyeZ, dir[0], dir[1], dir[2], maxRange);
        double entityLimit = block != null ? Math.min(entityRange, block.distance()) : entityRange;
        EntityHit entity = clipEntities(entities, eyeX, eyeY, eyeZ, dir[0], dir[1], dir[2],
                minEntityRange, entityLimit, margin);
        if (entity != null) {
            return new Pick(entity, block != null && block.distance() <= blockRange ? block : null);
        }
        if (block != null && block.distance() <= blockRange) {
            return new Pick(null, block);
        }
        return Pick.MISS;
    }

    /**
     * Traverses voxels along the ray from {@code (startX, startY, startZ)} in direction {@code (dirX, dirY, dirZ)}
     * up to {@code maxDistance} blocks (26.3 {@code BlockGetter.traverseBlocks} + {@code VoxelShape.clip}).
     */
    public BlockHit clipBlocks(ModernWorld world, double startX, double startY, double startZ,
                               double dirX, double dirY, double dirZ, double maxDistance) {
        if (maxDistance <= 0.0) {
            return null;
        }
        double endX = startX + dirX * maxDistance;
        double endY = startY + dirY * maxDistance;
        double endZ = startZ + dirZ * maxDistance;
        // Nudge the start slightly backward as BlockGetter.traverseBlocks does so rays on exact integer planes hit
        double x0 = lerp(-EPSILON, startX, endX);
        double y0 = lerp(-EPSILON, startY, endY);
        double z0 = lerp(-EPSILON, startZ, endZ);
        double x1 = lerp(-EPSILON, endX, startX);
        double y1 = lerp(-EPSILON, endY, startY);
        double z1 = lerp(-EPSILON, endZ, startZ);

        int bx = (int) Math.floor(x0);
        int by = (int) Math.floor(y0);
        int bz = (int) Math.floor(z0);

        BlockHit first = clipCell(world, bx, by, bz, startX, startY, startZ, endX, endY, endZ, maxDistance);
        if (first != null) {
            return first;
        }

        double dx = x1 - x0;
        double dy = y1 - y0;
        double dz = z1 - z0;
        int stepX = sign(dx);
        int stepY = sign(dy);
        int stepZ = sign(dz);
        double tDeltaX = stepX == 0 ? Double.MAX_VALUE : stepX / dx;
        double tDeltaY = stepY == 0 ? Double.MAX_VALUE : stepY / dy;
        double tDeltaZ = stepZ == 0 ? Double.MAX_VALUE : stepZ / dz;
        double tMaxX = tDeltaX * (stepX > 0 ? 1.0 - frac(x0) : frac(x0));
        double tMaxY = tDeltaY * (stepY > 0 ? 1.0 - frac(y0) : frac(y0));
        double tMaxZ = tDeltaZ * (stepZ > 0 ? 1.0 - frac(z0) : frac(z0));

        while (tMaxX <= 1.0 || tMaxY <= 1.0 || tMaxZ <= 1.0) {
            if (tMaxX < tMaxY) {
                if (tMaxX < tMaxZ) {
                    bx += stepX;
                    tMaxX += tDeltaX;
                } else {
                    bz += stepZ;
                    tMaxZ += tDeltaZ;
                }
            } else if (tMaxY < tMaxZ) {
                by += stepY;
                tMaxY += tDeltaY;
            } else {
                bz += stepZ;
                tMaxZ += tDeltaZ;
            }
            BlockHit hit = clipCell(world, bx, by, bz, startX, startY, startZ, endX, endY, endZ, maxDistance);
            if (hit != null) {
                return hit;
            }
        }
        return null;
    }

    /** Clips a ray against all pickable entities in {@code entities}, returning the nearest hit in range. */
    public EntityHit clipEntities(ModernEntities entities, double startX, double startY, double startZ,
                                  double dirX, double dirY, double dirZ,
                                  double minDistance, double maxDistance, double margin) {
        if (maxDistance <= 0.0) {
            return null;
        }
        double endX = startX + dirX * maxDistance;
        double endY = startY + dirY * maxDistance;
        double endZ = startZ + dirZ * maxDistance;
        double rayMinX = Math.min(startX, endX) - margin;
        double rayMinY = Math.min(startY, endY) - margin;
        double rayMinZ = Math.min(startZ, endZ) - margin;
        double rayMaxX = Math.max(startX, endX) + margin;
        double rayMaxY = Math.max(startY, endY) + margin;
        double rayMaxZ = Math.max(startZ, endZ) + margin;

        EntityHit best = null;
        double bestDist = maxDistance;
        double[] hitOut = new double[4];

        for (ModernEntities.Entity entity : entities.all()) {
            if (!entity.pickable()) {
                continue;
            }
            double half = entity.width() * 0.5 + margin;
            double height = entity.height();
            if (half <= 0.0 || height <= 0.0) {
                continue;
            }
            double minX = entity.x() - half;
            double minY = entity.y() - margin;
            double minZ = entity.z() - half;
            double maxX = entity.x() + half;
            double maxY = entity.y() + height + margin;
            double maxZ = entity.z() + half;
            // Broad-phase AABB prefilter
            if (maxX < rayMinX || minX > rayMaxX || maxY < rayMinY || minY > rayMaxY
                    || maxZ < rayMinZ || minZ > rayMaxZ) {
                continue;
            }
            if (contains(minX, minY, minZ, maxX, maxY, maxZ, startX, startY, startZ)) {
                if (minDistance <= 0.0) {
                    return new EntityHit(entity, startX, startY, startZ, 0.0);
                }
                continue;
            }
            int face = clipBox(minX, minY, minZ, maxX, maxY, maxZ, startX, startY, startZ,
                    dirX * maxDistance, dirY * maxDistance, dirZ * maxDistance, hitOut);
            if (face >= 0) {
                double dist = hitOut[3] * maxDistance;
                if (dist >= minDistance && dist < bestDist) {
                    bestDist = dist;
                    best = new EntityHit(entity, hitOut[0], hitOut[1], hitOut[2], dist);
                }
            }
        }
        return best;
    }

    /** Effective {@code attack_range} for a stack: patch override if present, else the item's default. */
    private ItemTable.AttackRange effectiveAttackRange(ModernItemStack held) {
        if (held.components().removed().contains("attack_range")) {
            return null;
        }
        if (held.component("attack_range") instanceof java.util.List<?> list && list.size() >= 6) {
            return new ItemTable.AttackRange(
                    ((Number) list.get(0)).floatValue(), ((Number) list.get(1)).floatValue(),
                    ((Number) list.get(2)).floatValue(), ((Number) list.get(3)).floatValue(),
                    ((Number) list.get(4)).floatValue(), ((Number) list.get(5)).floatValue());
        }
        return items.facts(held.item()).attackRange();
    }

    private BlockHit clipCell(ModernWorld world, int bx, int by, int bz,
                              double startX, double startY, double startZ,
                              double endX, double endY, double endZ, double maxDistance) {
        int state = world.state(bx, by, bz);
        if (state == 0) {
            return null;
        }
        int shapeId = states.outline(state);
        if (shapeId == ShapeTable.EMPTY) {
            return null;
        }
        double[] boxes = shapes.boxes(shapeId);
        if (boxes.length == 0) {
            return null;
        }
        double offX = bx;
        double offY = by;
        double offZ = bz;
        int block = blocks.blockOfState(state);
        int offType = states.offsetType(block);
        if (offType != StateTable.OFFSET_NONE) {
            long seed = blockSeed(bx, 0, bz);
            float maxH = states.maxHorizontalOffset(block);
            offX += Math.clamp(((seed & 15L) / 15.0 - 0.5) * 0.5, -maxH, maxH);
            offZ += Math.clamp((((seed >> 8) & 15L) / 15.0 - 0.5) * 0.5, -maxH, maxH);
            if (offType == StateTable.OFFSET_XYZ) {
                float maxV = states.maxVerticalOffset(block);
                offY += (((seed >> 4) & 15L) / 15.0 - 1.0) * maxV;
            }
        }
        double dx = endX - startX;
        double dy = endY - startY;
        double dz = endZ - startZ;
        double bestT = Double.MAX_VALUE;
        int bestFace = -1;
        double hitX = 0.0;
        double hitY = 0.0;
        double hitZ = 0.0;
        boolean inside = false;
        double[] out = new double[4];

        for (int i = 0; i < boxes.length; i += 6) {
            double minX = offX + boxes[i];
            double minY = offY + boxes[i + 1];
            double minZ = offZ + boxes[i + 2];
            double maxX = offX + boxes[i + 3];
            double maxY = offY + boxes[i + 4];
            double maxZ = offZ + boxes[i + 5];
            if (contains(minX, minY, minZ, maxX, maxY, maxZ, startX, startY, startZ)) {
                return new BlockHit(bx, by, bz, nearestDirection(-dx, -dy, -dz),
                        startX, startY, startZ, true, 0.0);
            }
            int face = clipBox(minX, minY, minZ, maxX, maxY, maxZ, startX, startY, startZ, dx, dy, dz, out);
            if (face >= 0 && out[3] < bestT) {
                bestT = out[3];
                bestFace = face;
                hitX = out[0];
                hitY = out[1];
                hitZ = out[2];
                inside = false;
            }
        }
        if (bestFace < 0) {
            return null;
        }
        return new BlockHit(bx, by, bz, bestFace, hitX, hitY, hitZ, inside, bestT * maxDistance);
    }

    /** Slab ray-AABB intersection; returns hit Direction (0..5) or -1, writing {hitX, hitY, hitZ, t} into {@code out}. */
    private static int clipBox(double minX, double minY, double minZ, double maxX, double maxY, double maxZ,
                               double sx, double sy, double sz, double dx, double dy, double dz, double[] out) {
        double bestT = 1.0 + EPSILON;
        int face = -1;
        if (dx > EPSILON) {
            double t = (minX - sx) / dx;
            if (t >= 0.0 && t < bestT && inRect(sy + t * dy, sz + t * dz, minY, maxY, minZ, maxZ)) {
                bestT = t;
                face = WEST;
            }
        } else if (dx < -EPSILON) {
            double t = (maxX - sx) / dx;
            if (t >= 0.0 && t < bestT && inRect(sy + t * dy, sz + t * dz, minY, maxY, minZ, maxZ)) {
                bestT = t;
                face = EAST;
            }
        }
        if (dy > EPSILON) {
            double t = (minY - sy) / dy;
            if (t >= 0.0 && t < bestT && inRect(sx + t * dx, sz + t * dz, minX, maxX, minZ, maxZ)) {
                bestT = t;
                face = DOWN;
            }
        } else if (dy < -EPSILON) {
            double t = (maxY - sy) / dy;
            if (t >= 0.0 && t < bestT && inRect(sx + t * dx, sz + t * dz, minX, maxX, minZ, maxZ)) {
                bestT = t;
                face = UP;
            }
        }
        if (dz > EPSILON) {
            double t = (minZ - sz) / dz;
            if (t >= 0.0 && t < bestT && inRect(sx + t * dx, sy + t * dy, minX, maxX, minY, maxY)) {
                bestT = t;
                face = NORTH;
            }
        } else if (dz < -EPSILON) {
            double t = (maxZ - sz) / dz;
            if (t >= 0.0 && t < bestT && inRect(sx + t * dx, sy + t * dy, minX, maxX, minY, maxY)) {
                bestT = t;
                face = SOUTH;
            }
        }
        if (face < 0) {
            return -1;
        }
        out[0] = sx + bestT * dx;
        out[1] = sy + bestT * dy;
        out[2] = sz + bestT * dz;
        out[3] = Math.min(1.0, bestT);
        return face;
    }

    private static boolean inRect(double a, double b, double minA, double maxA, double minB, double maxB) {
        return a >= minA - EPSILON && a <= maxA + EPSILON && b >= minB - EPSILON && b <= maxB + EPSILON;
    }

    private static boolean contains(double minX, double minY, double minZ, double maxX, double maxY, double maxZ,
                                    double x, double y, double z) {
        return x >= minX && x <= maxX && y >= minY && y <= maxY && z >= minZ && z <= maxZ;
    }

    private static int nearestDirection(double x, double y, double z) {
        double ax = Math.abs(x);
        double ay = Math.abs(y);
        double az = Math.abs(z);
        if (ay >= ax && ay >= az) {
            return y >= 0.0 ? UP : DOWN;
        }
        if (ax >= az) {
            return x >= 0.0 ? EAST : WEST;
        }
        return z >= 0.0 ? SOUTH : NORTH;
    }

    /** Mth.getSeed(x, y, z) for block random offsets. */
    static long blockSeed(int x, int y, int z) {
        long seed = (long) (x * 3129871) ^ (long) z * 116129781L ^ (long) y;
        seed = seed * seed * 42317861L + seed * 11L;
        return seed >> 16;
    }

    private static double lerp(double t, double a, double b) {
        return a + t * (b - a);
    }

    private static double frac(double v) {
        return v - Math.floor(v);
    }

    private static int sign(double v) {
        return v > 0.0 ? 1 : v < 0.0 ? -1 : 0;
    }
}
