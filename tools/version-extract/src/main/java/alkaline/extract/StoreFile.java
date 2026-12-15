package alkaline.extract;

import alkaline.version.Family;
import alkaline.version.VersionData;
import alkaline.version.VersionStore;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Reads, edits and atomically rewrites the store file that ships inside {@code modules:version}'s jar. */
final class StoreFile {
    static final Path DEFAULT = Path.of("modules/version/src/main/resources/alkaline/version/versions.akvs");

    private StoreFile() {
    }

    /** Release id to version tree, in store order; empty if the file does not exist yet. */
    static Map<String, Object> read(Path file) throws IOException {
        if (!Files.isRegularFile(file)) {
            return new LinkedHashMap<>();
        }
        try (InputStream in = new java.io.BufferedInputStream(Files.newInputStream(file))) {
            Map<?, ?> root = (Map<?, ?>) VersionStore.read(in);
            Map<String, Object> versions = new LinkedHashMap<>();
            for (Map.Entry<?, ?> entry : ((Map<?, ?>) root.get("versions")).entrySet()) {
                versions.put((String) entry.getKey(), entry.getValue());
            }
            return versions;
        }
    }

    /**
     * Validates every tree by loading it as {@link VersionData}, orders releases and writes the store atomically.
     * The order depends only on the releases, never on the order they were added, so a release can be inserted
     * before ones already stored (an older one, or a snapshot between two releases) and the file comes out as if
     * it had been there from the start.
     */
    static void write(Path file, Map<String, Object> versions) throws IOException {
        List<Map.Entry<String, Object>> ordered = new ArrayList<>(versions.entrySet());
        Map<String, VersionData> loaded = new LinkedHashMap<>();
        for (Map.Entry<String, Object> entry : ordered) {
            VersionData data = VersionData.fromTree(entry.getValue());
            if (!data.id().equals(entry.getKey())) {
                throw new IllegalStateException("Tree " + entry.getKey() + " declares id " + data.id() + ".");
            }
            loaded.put(entry.getKey(), data);
        }
        ordered.sort(order(loaded));
        Map<String, Object> sorted = new LinkedHashMap<>();
        for (Map.Entry<String, Object> entry : ordered) {
            sorted.put(entry.getKey(), entry.getValue());
        }
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("versions", sorted);
        Files.createDirectories(file.toAbsolutePath().getParent());
        Path part = file.resolveSibling(file.getFileName() + ".part");
        try (OutputStream out = new java.io.BufferedOutputStream(Files.newOutputStream(part))) {
            VersionStore.write(root, out);
        }
        // Read back and compare before replacing the shipped file.
        try (InputStream in = new java.io.BufferedInputStream(Files.newInputStream(part))) {
            Object back = ((Map<?, ?>) VersionStore.read(in)).get("versions");
            if (!sameContent(back, sorted)) {
                throw new IllegalStateException("The written store does not read back identically.");
            }
        }
        Files.move(part, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        System.out.println("wrote " + file + " (" + Files.size(file) + " bytes, " + sorted.size() + " releases: "
                + String.join(", ", sorted.keySet()) + ")");
    }

    /**
     * Store order: legacy first; then by world data version, which rises with every release and snapshot (a
     * snapshot's protocol number has bit 30 set, so protocols alone would put every snapshot last, and two
     * releases may share a protocol); then by protocol; then by id, so no two releases ever tie.
     */
    static Comparator<Map.Entry<String, Object>> order(Map<String, VersionData> loaded) {
        return Comparator.comparing((Map.Entry<String, Object> entry) ->
                        loaded.get(entry.getKey()).family() == Family.LEGACY ? 0 : 1)
                .thenComparingLong(entry -> entry.getValue() instanceof Map<?, ?> tree
                        && tree.get("dataVersion") instanceof Number number ? number.longValue() : -1L)
                .thenComparingLong(entry -> Integer.toUnsignedLong(loaded.get(entry.getKey()).protocol()))
                .thenComparing(Map.Entry::getKey);
    }

    /** Deep equality that treats Integer and Long alike, as the store does. */
    static boolean sameContent(Object a, Object b) {
        if (a instanceof Number x && b instanceof Number y && !(a instanceof Double) && !(b instanceof Double)) {
            return x.longValue() == y.longValue();
        }
        if (a instanceof Map<?, ?> x && b instanceof Map<?, ?> y) {
            if (!new ArrayList<>(x.keySet()).equals(new ArrayList<>(y.keySet()))) {
                return false;
            }
            for (Object key : x.keySet()) {
                if (!sameContent(x.get(key), y.get(key))) {
                    return false;
                }
            }
            return true;
        }
        if (a instanceof List<?> x && b instanceof List<?> y) {
            if (x.size() != y.size()) {
                return false;
            }
            for (int index = 0; index < x.size(); index++) {
                if (!sameContent(x.get(index), y.get(index))) {
                    return false;
                }
            }
            return true;
        }
        return java.util.Objects.equals(a, b);
    }
}
