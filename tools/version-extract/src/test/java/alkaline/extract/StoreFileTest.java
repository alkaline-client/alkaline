package alkaline.extract;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import alkaline.version.VersionStore;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Inserting releases in any order, older ones included, yields the same store. */
class StoreFileTest {
    @TempDir
    Path temp;

    @Test
    void insertionOrderDoesNotMatter() throws IOException {
        Map<String, Object> bundled = bundled();
        Object legacy = bundled.get("1.8.9");
        Map<String, Object> current = tree(bundled.get("26.3"));
        // An older release and a snapshot between it and 26.3; a snapshot's protocol has bit 30 set, so ordering
        // by protocol alone would put it after 26.3.
        Map<String, Object> older = variant(current, "26.2-test", 776, 5000);
        Map<String, Object> snapshot = variant(current, "26.3-snapshot-test", 0x40000000 | 300, 5010);

        Path newestFirst = temp.resolve("a.akvs");
        StoreFile.write(newestFirst, ordered("26.3", current, "1.8.9", legacy));
        Map<String, Object> grown = StoreFile.read(newestFirst);
        grown.put("26.3-snapshot-test", snapshot);
        StoreFile.write(newestFirst, grown);
        grown = StoreFile.read(newestFirst);
        grown.put("26.2-test", older);
        StoreFile.write(newestFirst, grown);

        Path oldestFirst = temp.resolve("b.akvs");
        Map<String, Object> inOrder = ordered("1.8.9", legacy, "26.2-test", older);
        inOrder.put("26.3-snapshot-test", snapshot);
        inOrder.put("26.3", current);
        StoreFile.write(oldestFirst, inOrder);

        assertArrayEquals(Files.readAllBytes(oldestFirst), Files.readAllBytes(newestFirst));
        assertEquals(List.of("1.8.9", "26.2-test", "26.3-snapshot-test", "26.3"),
                List.copyOf(StoreFile.read(newestFirst).keySet()));
    }

    @Test
    void anInsertedReleaseCostsOnlyItsDifferences() throws IOException {
        Map<String, Object> bundled = bundled();
        Map<String, Object> current = tree(bundled.get("26.3"));
        Path one = temp.resolve("one.akvs");
        StoreFile.write(one, ordered("26.3", current, "1.8.9", bundled.get("1.8.9")));
        Map<String, Object> two = StoreFile.read(one);
        two.put("26.2-test", variant(current, "26.2-test", 776, 5000));
        Path both = temp.resolve("two.akvs");
        StoreFile.write(both, two);
        long added = Files.size(both) - Files.size(one);
        assertTrue(added < 80, "an identical-content release added " + added + " bytes");
    }

    private static Map<String, Object> variant(Map<String, Object> tree, String id, int protocol, int dataVersion) {
        Map<String, Object> copy = new LinkedHashMap<>(tree);
        copy.put("id", id);
        copy.put("protocol", (long) protocol);
        copy.put("dataVersion", (long) dataVersion);
        return copy;
    }

    private static Map<String, Object> ordered(String a, Object treeA, String b, Object treeB) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put(a, treeA);
        map.put(b, treeB);
        return map;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> tree(Object tree) {
        return (Map<String, Object>) tree;
    }

    private static Map<String, Object> bundled() throws IOException {
        try (InputStream in = VersionStore.class.getResourceAsStream("/alkaline/version/versions.akvs")) {
            Map<?, ?> root = (Map<?, ?>) VersionStore.read(in);
            Map<String, Object> versions = new LinkedHashMap<>();
            ((Map<?, ?>) root.get("versions")).forEach((key, value) -> versions.put((String) key, value));
            return versions;
        }
    }
}
