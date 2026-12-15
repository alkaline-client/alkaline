package alkaline.version;

import alkaline.config.Json;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BlockTableTest {
    @Test
    void defaultsAndFlagsRoundTrip() {
        Object json = Json.parse(Json.write(BlockTable.toJson(4, List.of(
                BlockTable.block(1, "stone", "rock", "model", "solid", "none", "default", 0, 255, 0,
                        List.of(BlockTable.Flag.OPAQUE_CUBE, BlockTable.Flag.FULL_CUBE)),
                BlockTable.block(3, "glass", null, "model", "cutout", "none", "glass", 0, 0, 0, List.of())))));
        BlockTable table = BlockTable.fromJson(json);
        assertEquals(4, table.count());
        assertFalse(table.known(0));
        assertEquals("stone", table.name(1));
        assertEquals("rock", table.material(1));
        assertEquals(255, table.opacity(1));
        assertTrue(table.has(1, BlockTable.Flag.FULL_CUBE));
        assertEquals("cutout", table.layer(3));
        assertEquals("glass", table.sides(3));
        assertEquals("model", table.render(3));
        assertFalse(table.has(3, BlockTable.Flag.OPAQUE_CUBE));
    }

    @Test
    void rejectsTyposAndRepeats() {
        assertThrows(IllegalArgumentException.class, () -> BlockTable.fromJson(Json.parse(
                "{\"count\": 2, \"blocks\": [{\"id\": 0, \"name\": \"air\", \"opactiy\": 1}]}")));
        assertThrows(IllegalArgumentException.class, () -> BlockTable.fromJson(Json.parse(
                "{\"count\": 2, \"blocks\": [{\"id\": 0, \"name\": \"air\", \"flags\": [\"glassy\"]}]}")));
        assertThrows(IllegalArgumentException.class, () -> BlockTable.fromJson(Json.parse(
                "{\"count\": 2, \"blocks\": [{\"id\": 1, \"name\": \"a\"}, {\"id\": 1, \"name\": \"b\"}]}")));
    }

    @Test
    void legacyBundleLoads() {
        assertTrue(VersionData.available("1.8.9"));
        assertFalse(VersionData.available("0.0"));
        assertEquals(Family.LEGACY, VersionData.load("1.8.9").family());
    }
}
