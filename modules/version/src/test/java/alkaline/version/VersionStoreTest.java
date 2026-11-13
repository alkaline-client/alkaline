package alkaline.version;

import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class VersionStoreTest {
    @Test
    void roundTripsEveryKindAndKeepsMapOrder() {
        Map<String, Object> tree = new LinkedHashMap<>();
        tree.put("z", 1L);
        tree.put("a", List.of(-5L, 2.5, "text", true, false, Long.MIN_VALUE, Long.MAX_VALUE));
        tree.put("nested", Map.of("each", List.of(List.of(), List.of(0.0, 1.0))));
        tree.put("nothing", null);
        Object back = VersionStore.fromBytes(VersionStore.toBytes(tree));
        assertEquals(tree, back);
        assertEquals(List.of("z", "a", "nested", "nothing"), List.copyOf(((Map<?, ?>) back).keySet()));
    }

    @Test
    void identicalContentIsStoredOnceAndDecodedShared() {
        List<Object> shape = List.of(List.of(0.0, 0.0, 0.0, 1.0, 0.5, 1.0));
        Map<String, Object> block = Map.of("name", "slab", "collision", shape);
        Map<String, Object> one = Map.of("versions", Map.of("a", List.of(block)));
        Map<String, Object> two = Map.of("versions", Map.of("a", List.of(block), "b", List.of(block, block)));
        int sizeOne = VersionStore.toBytes(one).length;
        int sizeTwo = VersionStore.toBytes(two).length;
        // The second release adds a key, a two-element list and the root map, not another copy of the block.
        assertTrue(sizeTwo - sizeOne < 16, "delta " + (sizeTwo - sizeOne));
        Map<?, ?> versions = (Map<?, ?>) ((Map<?, ?>) VersionStore.fromBytes(VersionStore.toBytes(two))).get("versions");
        assertSame(((List<?>) versions.get("a")).getFirst(), ((List<?>) versions.get("b")).get(1));
    }

    @Test
    void integerAndDoubleStayDistinct() {
        Object back = VersionStore.fromBytes(VersionStore.toBytes(List.of(1L, 1.0, 1)));
        assertEquals(List.of(1L, 1.0, 1L), back);
    }

    @Test
    void rejectsForeignAndCorruptInput() {
        assertThrows(RuntimeException.class, () -> VersionStore.fromBytes("JSON{}".getBytes()));
        byte[] bytes = VersionStore.toBytes(List.of("a"));
        bytes[4] = 99;
        assertThrows(RuntimeException.class, () -> VersionStore.fromBytes(bytes));
        byte[] truncated = java.util.Arrays.copyOf(VersionStore.toBytes(List.of("abc")), 8);
        assertThrows(RuntimeException.class, () -> VersionStore.fromBytes(truncated));
    }

    @Test
    void bundledStoreCarriesBothFamilies() {
        assertTrue(VersionData.ids().containsAll(List.of("1.8.9", "26.3")));
        assertEquals(Family.LEGACY, VersionData.load("1.8.9").family());
        assertEquals(Family.MODERN, VersionData.load("26.3").family());
    }
}
