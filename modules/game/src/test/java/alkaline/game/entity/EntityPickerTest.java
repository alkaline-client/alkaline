package alkaline.game.entity;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import alkaline.game.net.ServerSession;
import java.util.Random;
import org.junit.jupiter.api.Test;

class EntityPickerTest {
    private static final alkaline.game.player.CollisionShapes.States AIR = (x, y, z) -> 0;

    private static Entity spawn(EntityTracker tracker, int id, int type, double x, double y, double z) {
        tracker.apply(new ServerSession.SpawnMob(id, type, x, y, z, 0, 0, 0, 0, 0, 0, new Metadata()));
        return tracker.get(id);
    }

    @Test
    void distanceToABoxIsZeroInsideAndPerAxisGapsOutside() {
        assertEquals(0, EntityPicker.distanceSquared(0.5, 0.5, 0.5, 0, 0, 0, 1, 1, 1));
        assertEquals(4, EntityPicker.distanceSquared(3, 0.5, 0.5, 0, 0, 0, 1, 1, 1), 1e-12);
        assertEquals(3, EntityPicker.distanceSquared(-1, 2, -1, 0, 0, 0, 1, 1, 1), 1e-12);
    }

    @Test
    void slabTestEntersMissesAndStartsInside() {
        assertEquals(2, EntityPicker.intersect(0, 0.5, 0.5, 1, 0, 0, 2, 0, 0, 3, 1, 1), 1e-12);
        assertEquals(-1, EntityPicker.intersect(0, 2, 0.5, 1, 0, 0, 2, 0, 0, 3, 1, 1));
        assertEquals(0, EntityPicker.intersect(2.5, 0.5, 0.5, 0, 0, 1, 2, 0, 0, 3, 1, 1));
        // Parallel to an axis and outside its slab: a miss, not a division by zero.
        assertEquals(-1, EntityPicker.intersect(0, 0.5, 5, 1, 0, 0, 2, 0, 0, 3, 1, 1));
        assertEquals(-1, EntityPicker.intersect(4, 0.5, 0.5, 1, 0, 0, 2, 0, 0, 3, 1, 1));  // box behind
    }

    @Test
    void picksTheNearestHitAmongManyFarEntities() {
        EntityTracker tracker = new EntityTracker();
        for (int id = 0; id < 200; id++) {
            spawn(tracker, 100 + id, EntityTypes.ZOMBIE, 20 + id, 64, 0.5);  // far down the ray, beyond reach
        }
        Entity far = spawn(tracker, 2, EntityTypes.ZOMBIE, 0.5, 64, 2.8);
        Entity near = spawn(tracker, 1, EntityTypes.ZOMBIE, 0.5, 64, 1.8);
        // yaw 0 looks along +z.
        Entity picked = new EntityPicker().pick(tracker, AIR, 0.5, 65.5, 0.5, 0f, 0f, 3.0);
        assertSame(near, picked);
        assertTrue(picked != far);
        assertNull(new EntityPicker().pick(tracker, AIR, 0.5, 65.5, 0.5, 180f, 0f, 3.0));
    }

    /** The prefilter rejects only entities no ray from the eye could reach: picks match a full ray test. */
    @Test
    void prefilterNeverChangesThePick() {
        Random random = new Random(7);
        for (int trial = 0; trial < 300; trial++) {
            EntityTracker tracker = new EntityTracker();
            for (int id = 0; id < 12; id++) {
                spawn(tracker, id, EntityTypes.ZOMBIE, random.nextDouble() * 10 - 5, 62 + random.nextDouble() * 4,
                        random.nextDouble() * 10 - 5);
            }
            float yaw = random.nextFloat() * 360f;
            float pitch = random.nextFloat() * 180f - 90f;
            double reach = random.nextBoolean() ? 3.0 : 6.0;
            EntityPicker picker = new EntityPicker();
            Entity picked = picker.pick(tracker, AIR, 0, 65, 0, yaw, pitch, reach);
            Entity expected = bruteForce(tracker, yaw, pitch, reach);
            assertSame(expected, picked, "trial " + trial);
        }
    }

    private static Entity bruteForce(EntityTracker tracker, float yaw, float pitch, double reach) {
        double dirX = -Math.sin(Math.toRadians(yaw)) * Math.cos(Math.toRadians(pitch));
        double dirY = -Math.sin(Math.toRadians(pitch));
        double dirZ = Math.cos(Math.toRadians(yaw)) * Math.cos(Math.toRadians(pitch));
        Entity best = null;
        double bestDistance = reach;
        for (Entity entity : tracker.all()) {
            double half = EntityTypes.width(entity) / 2.0 + 0.1;
            double height = EntityTypes.height(entity) + 0.1;
            double distance = EntityPicker.intersect(0, 65, 0, dirX, dirY, dirZ, entity.x - half, entity.y - 0.1,
                    entity.z - half, entity.x + half, entity.y + height, entity.z + half);
            if (distance >= 0 && distance <= bestDistance) {
                best = entity;
                bestDistance = distance;
            }
        }
        return best;
    }
}
