package alkaline.renderer.world.vanilla;

import alkaline.renderer.world.MaterialPass;
import alkaline.version.BlockTable;
import alkaline.version.BlockTable.Flag;
import alkaline.version.Family;
import alkaline.version.VersionData;
import org.junit.jupiter.api.Test;

import java.util.Locale;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Phase 1 gate of decision 0029: the committed 1.8.9 bundle reproduces {@link Blocks189} entry by entry. The Java
 * table may be deleted only while this passes.
 */
class LegacyVersionDataTest {
    @Test
    void versionIdentity() {
        VersionData data = VersionData.load("1.8.9");
        assertEquals(47, data.protocol());
        assertEquals(Family.LEGACY, data.family());
        assertEquals("1.8", data.assetIndex());
        assertEquals(0, data.minSectionY());
        assertEquals(15, data.maxSectionY());
    }

    @Test
    void blocksMatchJavaTable() {
        BlockTable table = VersionData.load("1.8.9").blocks();
        assertEquals(Blocks189.COUNT, table.count());
        for (int id = 0; id < Blocks189.COUNT; id++) {
            String at = "block " + id;
            assertEquals(Blocks189.known(id), table.known(id), at);
            if (!Blocks189.known(id)) {
                continue;
            }
            assertEquals(Blocks189.name(id), table.name(id), at);
            assertEquals(key(Blocks189.material(id)), table.material(id), at);
            assertEquals(key(Blocks189.render(id)), table.render(id), at);
            assertEquals(layer(Blocks189.pass(id)), table.layer(id), at);
            assertEquals(key(Blocks189.tint(id)), table.tint(id), at);
            assertEquals(key(Blocks189.sides(id)), table.sides(id), at);
            assertEquals(Blocks189.light(id), table.light(id), at);
            assertEquals(Blocks189.opacity(id), table.opacity(id), at);
            assertEquals(Blocks189.offset(id), table.offset(id), at);
            assertEquals(Blocks189.opaqueCube(id), table.has(id, Flag.OPAQUE_CUBE), at);
            assertEquals(Blocks189.fullCube(id), table.has(id, Flag.FULL_CUBE), at);
            assertEquals(Blocks189.translucent(id), table.has(id, Flag.TRANSLUCENT), at);
            assertEquals(Blocks189.neighborBrightness(id), table.has(id, Flag.NEIGHBOR_BRIGHTNESS), at);
            assertEquals(Blocks189.flammable(id), table.has(id, Flag.FLAMMABLE), at);
            assertEquals(Blocks189.powerSource(id), table.has(id, Flag.POWER_SOURCE), at);
            assertEquals(Blocks189.stairs(id), table.has(id, Flag.STAIRS), at);
            assertEquals(Blocks189.halfSlab(id), table.has(id, Flag.HALF_SLAB), at);
            assertEquals(Blocks189.fence(id), table.has(id, Flag.FENCE), at);
            assertEquals(Blocks189.fenceGate(id), table.has(id, Flag.FENCE_GATE), at);
            assertEquals(Blocks189.door(id), table.has(id, Flag.DOOR), at);
            assertEquals(Blocks189.pane(id), table.has(id, Flag.PANE), at);
            assertEquals(Blocks189.liquid(id), table.has(id, Flag.LIQUID), at);
        }
    }

    private static String key(Enum<?> value) {
        return value.name().toLowerCase(Locale.ROOT);
    }

    private static String layer(MaterialPass pass) {
        return switch (pass) {
            case OPAQUE -> "solid";
            case CUTOUT -> "cutout";
            case TRANSLUCENT -> "translucent";
        };
    }
}
