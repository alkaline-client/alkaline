package alkaline.protocol.modern;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import alkaline.game.net.PacketBuffer;
import alkaline.version.BlockTable;
import alkaline.version.VersionData;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Movement in small built worlds on a stone floor at y 63. Where vanilla has a known value (jump apex, walking
 * speed, ladder climbing at 0.1176 blocks per tick, sinking in still water at 0.025) the test checks it exactly;
 * elsewhere it checks the behaviour (bubble columns lift, cobwebs hold, the border stops).
 */
class ModernMovementTest {
    private static final VersionData VERSION = VersionData.load("26.3");
    private static final BlockTable BLOCKS = VERSION.blocks();
    private static final Input NONE = Input.NONE;
    private static final Input FORWARD = new Input(true, false, false, false, false, false, false);
    private static final Input JUMP = new Input(false, false, false, false, true, false, false);
    private static final Input SHIFT = new Input(false, false, false, false, false, true, false);
    private static final Input SWIM = new Input(true, false, false, false, false, false, true);

    private record Input(boolean forward, boolean backward, boolean left, boolean right, boolean jump,
                         boolean shift, boolean sprint) {
        static final Input NONE = new Input(false, false, false, false, false, false, false);

        ModernMovement.Input keys() {
            return new ModernMovement.Input(forward, backward, left, right, jump, shift, sprint);
        }
    }

    /** A floor of stone at y 63 over chunks -1..1, with blocks set by name and properties. */
    private static final class World {
        final ModernWorld world = new ModernWorld(-4, 24, VersionData.load("26.3").blocks());
        final ServerRegistries registries = new ServerRegistries();

        World() {
            int stone = state("stone");
            for (int cx = -1; cx <= 1; cx++) {
                for (int cz = -1; cz <= 1; cz++) {
                    ChunkColumn column = new ChunkColumn(cx, cz, -4, 24);
                    for (int x = 0; x < 16; x++) {
                        for (int z = 0; z < 16; z++) {
                            column.setState(x, 63, z, stone);
                        }
                    }
                    world.put(column);
                }
            }
            Map<String, int[]> tags = new HashMap<>();
            tags.put("climbable", new int[] {block("ladder"), block("scaffolding")});
            registries.putTags("block", tags);
        }

        World set(int x, int y, int z, String name, String... properties) {
            world.setState(x, y, z, state(name, properties));
            return this;
        }

        World fill(int x0, int y0, int z0, int x1, int y1, int z1, String name, String... properties) {
            int state = state(name, properties);
            for (int x = x0; x <= x1; x++) {
                for (int y = y0; y <= y1; y++) {
                    for (int z = z0; z <= z1; z++) {
                        world.setState(x, y, z, state);
                    }
                }
            }
            return this;
        }

        ModernMovement player(double x, double y, double z) {
            ModernMovement movement = new ModernMovement(VERSION, registries, world);
            movement.teleport(new ModernSession.Teleport(1, x, y, z, 0, 0, 0, 0, 0, 0));
            return movement;
        }
    }

    private static int block(String name) {
        for (int id = 0; id < BLOCKS.count(); id++) {
            if (BLOCKS.known(id) && BLOCKS.name(id).equals(name)) {
                return id;
            }
        }
        throw new IllegalArgumentException(name);
    }

    /** The block's default state with the given {@code property=value} pairs. */
    private static int state(String name, String... properties) {
        int id = block(name);
        int defaults = BLOCKS.defaultState(id);
        String[][] all = BLOCKS.properties(id);
        int[] indexes = new int[all.length];
        for (int at = 0; at < all.length; at++) {
            indexes[at] = BLOCKS.value(defaults, all[at][0]);
            for (String pair : properties) {
                String[] parts = pair.split("=");
                if (parts[0].equals(all[at][0])) {
                    for (int value = 1; value < all[at].length; value++) {
                        if (all[at][value].equals(parts[1])) {
                            indexes[at] = value - 1;
                        }
                    }
                }
            }
        }
        return BLOCKS.state(id, indexes);
    }

    private static void run(ModernMovement movement, Input input, int ticks, float yaw, float pitch) {
        for (int tick = 0; tick < ticks; tick++) {
            movement.tick(input.keys(), yaw, pitch);
        }
    }

    private static ModernMovement onFloor(World world) {
        ModernMovement movement = world.player(0.5, 64.0, 0.5);
        run(movement, NONE, 2, 0, 0);  // the first tick has no motion yet and is not on the ground, as in vanilla
        return movement;
    }

    @Test
    void jumpPeaksAtVanillaHeight() {
        ModernMovement movement = onFloor(new World());
        assertTrue(movement.onGround());
        double peak = 0;
        for (int tick = 0; tick < 14; tick++) {
            movement.tick((tick == 0 ? JUMP : NONE).keys(), 0, 0);
            peak = Math.max(peak, movement.y() - 64.0);
        }
        assertEquals(1.2522033403, peak, 1e-9);  // modern apex; 1.8.9 peaks at 1.2491870787
        assertTrue(movement.onGround());
        assertEquals(64.0, movement.y(), 1e-9);
    }

    @Test
    void walkingReachesVanillaSpeedAndStopsAtAWall() {
        ModernMovement movement = onFloor(new World());
        double last = movement.z();
        double speed = 0;
        for (int tick = 0; tick < 30; tick++) {
            movement.tick(FORWARD.keys(), 0, 0);  // yaw 0 faces +z
            speed = movement.z() - last;
            last = movement.z();
        }
        assertEquals(0.21585, speed, 1e-4);

        ModernMovement walled = onFloor(new World().fill(-16, 64, 4, 15, 65, 4, "stone"));
        run(walled, FORWARD, 40, 0, 0);
        assertEquals(4.0 - 0.3, walled.z(), 1e-6);
        assertTrue(walled.horizontalCollision());
    }

    @Test
    void doubleTappingJumpTogglesCreativeFlight() {
        ModernMovement movement = onFloor(new World());
        movement.abilities(false, true, 0.05F);
        run(movement, JUMP, 1, 0, 0);
        run(movement, NONE, 1, 0, 0);
        run(movement, JUMP, 1, 0, 0);
        assertTrue(movement.flying());
        assertTrue(movement.takeFlyingChanged());
        assertFalse(movement.takeFlyingChanged());
        for (int tick = 0; tick < 40 && movement.flying(); tick++) {
            run(movement, SHIFT, 1, 0, 0);
        }
        assertFalse(movement.flying(), "sinking to the ground ends flight");
        assertTrue(movement.takeFlyingChanged());
    }

    @Test
    void stillWaterSinksAtVanillaSpeed() {
        World world = new World().fill(-8, 64, -8, 8, 72, 8, "water");
        ModernMovement movement = world.player(0.5, 68.0, 0.5);
        double last = movement.y();
        double speed = 0;
        for (int tick = 0; tick < 60; tick++) {
            run(movement, NONE, 1, 0, 0);
            speed = movement.y() - last;
            last = movement.y();
        }
        assertTrue(movement.inWater());
        assertEquals(-0.025, speed, 1e-6);  // m = 0.8 m - gravity / 16
    }

    @Test
    void sprintingUnderWaterSwimsInTheLowPose() {
        World world = new World().fill(-16, 64, -16, 15, 72, 15, "water");
        ModernMovement movement = world.player(0.5, 66.0, 0.5);
        run(movement, NONE, 2, 0, 0);
        run(movement, SWIM, 10, 0, 0);
        assertTrue(movement.swimming());
        assertEquals(ModernMovement.Pose.SWIMMING, movement.pose());
        double start = movement.z();
        run(movement, SWIM, 20, 0, 0);
        assertTrue(movement.z() - start > 2.0, "swimming is faster than walking in water: " + (movement.z() - start));
        run(movement, NONE, 5, 0, 0);
        assertFalse(movement.swimming(), "letting go of forward ends the sprint");
    }

    @Test
    void jumpingInWaterRisesAndOutOfWaterStops() {
        World world = new World().fill(-8, 64, -8, 8, 66, 8, "water");
        ModernMovement movement = world.player(0.5, 64.0, 0.5);
        run(movement, JUMP, 30, 0, 0);
        assertTrue(movement.y() > 65.5, "rises to the surface: " + movement.y());
        assertTrue(movement.y() < 67.5, "but no higher than a hop: " + movement.y());
    }

    @Test
    void laddersClimbAtVanillaSpeed() {
        World world = new World().fill(0, 64, 2, 0, 75, 2, "stone").fill(0, 64, 1, 0, 75, 1, "ladder", "facing=north");
        ModernMovement movement = onFloor(world);
        double last = movement.y();
        double speed = 0;
        for (int tick = 0; tick < 40; tick++) {
            run(movement, FORWARD, 1, 0, 0);
            speed = movement.y() - last;
            last = movement.y();
        }
        assertEquals((0.2 - 0.08) * 0.98, speed, 1e-6);  // 2.35 blocks a second
    }

    @Test
    void cobwebsHoldAFallingPlayer() {
        World world = new World().fill(0, 64, 0, 0, 67, 0, "cobweb");
        ModernMovement movement = world.player(0.5, 67.0, 0.5);
        run(movement, NONE, 20, 0, 0);
        assertTrue(movement.y() > 66.0, "a cobweb slows the fall to a crawl: " + movement.y());
    }

    @Test
    void bubbleColumnsLift() {
        World world = new World().fill(0, 64, 0, 0, 70, 0, "bubble_column", "drag=false");
        ModernMovement movement = world.player(0.5, 64.0, 0.5);
        run(movement, NONE, 30, 0, 0);
        assertTrue(movement.y() > 70.0, "pushed out of the top: " + movement.y());
    }

    @Test
    void scaffoldingHoldsUntilShiftDescends() {
        World world = new World().set(0, 64, 0, "scaffolding", "distance=0", "bottom=false");
        ModernMovement movement = world.player(0.5, 65.0, 0.5);
        run(movement, NONE, 10, 0, 0);
        assertEquals(65.0, movement.y(), 1e-9);
        assertTrue(movement.onGround());
        run(movement, SHIFT, 10, 0, 0);
        assertTrue(movement.y() < 65.0, "shift descends through scaffolding: " + movement.y());
    }

    @Test
    void theWorldBorderStopsThePlayer() {
        World world = new World();
        ModernMovement movement = onFloor(world);
        movement.border().initialize(0.0, 0.0, 10.0, 10.0, 0, 29999984);
        run(movement, FORWARD, 60, -90.0F, 0);  // yaw -90 faces +x
        assertEquals(5.0 - 0.3, movement.x(), 1e-6);
        assertTrue(movement.horizontalCollision());
    }

    @Test
    void slimeBouncesAndShiftLands() {
        World world = new World().fill(-2, 63, -2, 2, 63, 2, "slime_block");
        ModernMovement movement = world.player(0.5, 70.0, 0.5);
        double lowest = 70;
        double highAfterBounce = 0;
        boolean bounced = false;
        for (int tick = 0; tick < 40; tick++) {
            run(movement, NONE, 1, 0, 0);
            lowest = Math.min(lowest, movement.y());
            bounced |= movement.motionY() > 0.0;
            if (bounced) {
                highAfterBounce = Math.max(highAfterBounce, movement.y());
            }
        }
        assertEquals(64.0, lowest, 1e-9);
        assertTrue(highAfterBounce > 68.0, "slime returns most of the fall: " + highAfterBounce);
    }

    @Test
    void elytraGlidesForward() {
        World world = new World();
        ModernMovement movement = world.player(0.5, 140.0, 0.5);
        movement.equipment(true, false);
        run(movement, NONE, 5, 0, 0);
        run(movement, JUMP, 1, 0, 0);
        assertTrue(movement.fallFlying());
        assertTrue(movement.takeFallFlyingStarted());
        assertEquals(ModernMovement.Pose.FALL_FLYING, movement.pose());
        run(movement, NONE, 40, 0, 20.0F);  // looking slightly down
        assertTrue(movement.z() > 10.0, "glides forward: " + movement.z());
        assertTrue(movement.y() > 100.0, "and sinks slowly: " + movement.y());
    }

    @Test
    void readsVanillaPackedVelocities() throws Exception {
        double[][] cases = {{0, 0, 0}, {0.1, -0.42, 0.0625}, {-2.5, 0.9, 3.75}, {40.0, -12.0, 7.5}};
        for (double[] velocity : cases) {
            PacketBuffer buffer = writeLpVec3(velocity);
            double[] read = ModernSession.readLpVec3(PacketBuffer.wrap(buffer.copyRemaining()));
            double scale = Math.ceil(Math.max(Math.abs(velocity[0]), Math.max(Math.abs(velocity[1]),
                    Math.abs(velocity[2]))));
            assertArrayEquals(velocity, read, Math.max(scale, 1.0) / 32766.0 * 1.01);
        }
    }

    /** 26.3 {@code LpVec3.write}, the server's side. */
    private static PacketBuffer writeLpVec3(double[] value) {
        PacketBuffer out = new PacketBuffer();
        double length = Math.max(Math.abs(value[0]), Math.max(Math.abs(value[1]), Math.abs(value[2])));
        if (length < 3.051944088384301E-5) {
            return out.writeByte(0);
        }
        long scale = (long) Math.ceil(length);
        boolean partial = (scale & 3L) != scale;
        long markers = partial ? scale & 3L | 4L : scale;
        long buffer = markers | pack(value[0] / scale) << 3 | pack(value[1] / scale) << 18
                | pack(value[2] / scale) << 33;
        out.writeByte((byte) buffer).writeByte((byte) (buffer >> 8)).writeInt((int) (buffer >> 16));
        if (partial) {
            out.writeVarInt((int) (scale >> 2));
        }
        return out;
    }

    private static long pack(double value) {
        return Math.round((value * 0.5 + 0.5) * 32766.0);
    }
}
