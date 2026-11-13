package alkaline.renderer.particle;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ParticleSystemTest {
    private static final ParticleType STILL = ParticleType.builder("test:still").cell(48).life(4f, 1f, 0f, 0)
            .launch(ParticleType.Launch.GIVEN, 1f, 0f).drag(1f).build();

    @Test
    void particlesExpireAfterTheirLifetime() {
        ParticleSystem system = new ParticleSystem(8, 1);
        assertTrue(system.spawn(STILL, 0, 0, 0, 0, 0, 0));
        for (int tick = 0; tick < 4; tick++) {
            system.tick();
            assertEquals(1, system.count());
        }
        system.tick();
        assertEquals(0, system.count());
    }

    @Test
    void limitBoundsLiveParticles() {
        ParticleSystem system = new ParticleSystem(8, 1);
        system.limit(3);
        for (int index = 0; index < 5; index++) {
            system.spawn(STILL, 0, 0, 0, 0, 0, 0);
        }
        assertEquals(3, system.count());
        assertFalse(system.spawn(STILL, 0, 0, 0, 0, 0, 0));
    }

    @Test
    void gravityDragAndFloorFollowVanillaOrder() {
        ParticleType falling = ParticleType.builder("test:falling").cell(0).life(100f, 1f, 0f, 0)
                .launch(ParticleType.Launch.GIVEN, 1f, 0f).gravity(0.04f).drag(0.98f).build();
        ParticleSystem system = new ParticleSystem(4, 1);
        // Solid ground fills y < -1: the top of block -2 at y = -1 stops the particle.
        system.world(new ParticleSystem.World() {
            @Override public boolean solid(int x, int y, int z) { return y < -1; }
            @Override public boolean water(int x, int y, int z) { return false; }
            @Override public int light(int x, int y, int z) { return ParticleSystem.FULL_LIGHT; }
        });
        system.spawn(falling, 0, 0, 0, 0, 0, 0);
        system.tick();
        ByteBuffer out = ByteBuffer.allocate(ParticleRecords.INSTANCE_BYTES).order(ByteOrder.nativeOrder());
        ParticleRecords.expand(system, out, 1f, 0, 0, 0, ParticleRecords.PARTICLES, null);
        assertEquals(-0.04f, out.getFloat(4), 1e-6f);
        for (int tick = 0; tick < 20; tick++) {
            system.tick();
        }
        ParticleRecords.expand(system, out, 1f, 0, 0, 0, ParticleRecords.PARTICLES, null);
        // Falling keeps accelerating until the ground at y = -1 stops it.
        assertEquals(-1f, out.getFloat(4), 1e-6f);
    }

    @Test
    void instancesInterpolateAndUseTheVanillaCellInset() {
        ParticleSystem system = new ParticleSystem(4, 1);
        system.spawn(STILL, 1, 2, 3, 0, 0, 0);
        ByteBuffer out = ByteBuffer.allocate(64).order(ByteOrder.nativeOrder());
        assertEquals(1, ParticleRecords.expand(system, out, 0.5f, 1, 2, 3, ParticleRecords.PARTICLES, null));
        assertEquals(0f, out.getFloat(0));
        int uvMin = out.getInt(16);
        int uvMax = out.getInt(20);
        // Cell 48 is column 0, row 3.
        assertEquals(0, uvMin & 0xFFFF);
        assertEquals(Math.round(3 / 16f * 65535f), uvMin >>> 16);
        assertEquals(Math.round(0.0624375f * 65535f), uvMax & 0xFFFF);
        assertEquals(0, ParticleRecords.expand(system, out, 0.5f, 0, 0, 0, ParticleRecords.ADDITIVE, null));
        assertEquals(0, ParticleRecords.expand(system, out, 0.5f, 0, 0, 0, ParticleRecords.BLOCKS, null));
    }

    @Test
    void generationChangesExactlyWhenRecordsMay() {
        ParticleSystem system = new ParticleSystem(4, 1);
        long empty = system.generation();
        system.tick();
        assertEquals(empty, system.generation(), "ticking nothing changes nothing");
        system.spawn(STILL, 0, 0, 0, 0, 0, 0);
        long spawned = system.generation();
        assertTrue(spawned != empty);
        system.limit(2);
        assertEquals(spawned, system.generation());
        system.tick();
        long ticked = system.generation();
        assertTrue(ticked != spawned);
        system.clear();
        assertTrue(system.generation() != ticked);
    }

    @Test
    void recordsCarryTheLightThatTheShaderLooksUp() {
        ParticleSystem system = new ParticleSystem(4, 1);
        system.world(new ParticleSystem.World() {
            @Override public boolean solid(int x, int y, int z) { return false; }
            @Override public boolean water(int x, int y, int z) { return false; }
            @Override public int light(int x, int y, int z) { return 7 << 4 | 3; }
        });
        ParticleType white = ParticleType.builder("test:white").cell(0).life(4f, 1f, 0f, 0)
                .launch(ParticleType.Launch.GIVEN, 1f, 0f).drag(1f).tint(0xFFFFFFFF).build();
        system.spawn(white, 0, 0, 0, 0, 0, 0);
        int[] lightmap = new int[256];
        lightmap[7 * 16 + 3] = 0x804020;
        ByteBuffer out = ByteBuffer.allocate(ParticleRecords.INSTANCE_BYTES).order(ByteOrder.nativeOrder());
        assertEquals(1, ParticleRecords.expand(system, out, 0f, 0, 0, 0, ParticleRecords.PARTICLES, lightmap));
        int rgba = out.getInt(24);
        assertEquals(0x80, rgba & 0xFF);
        assertEquals(0x40, rgba >>> 8 & 0xFF);
        assertEquals(0x20, rgba >>> 16 & 0xFF);
        assertEquals(0xFF, rgba >>> 24);
    }

    @Test
    void positionsStayPreciseFarFromTheOrigin() {
        ParticleSystem system = new ParticleSystem(4, 1);
        ParticleType moving = ParticleType.builder("test:moving").cell(0).life(100f, 1f, 0f, 0)
                .launch(ParticleType.Launch.GIVEN, 1f, 0f).drag(1f).build();
        system.spawn(moving, 29_999_000.25, 64.5, -29_999_000.75, 0.125, 0, 0);
        system.tick();
        ByteBuffer out = ByteBuffer.allocate(ParticleRecords.INSTANCE_BYTES).order(ByteOrder.nativeOrder());
        ParticleRecords.expand(system, out, 0.5f, 29_999_000, 64, -29_999_001, ParticleRecords.PARTICLES, null);
        assertEquals(0.25f + 0.0625f, out.getFloat(0), 1e-6f);
        assertEquals(0.5f, out.getFloat(4), 1e-6f);
        assertEquals(0.25f, out.getFloat(8), 1e-6f);
    }
}
