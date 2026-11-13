package alkaline.version;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.util.List;
import java.util.Map;

/** Loads the bundled version store once and checks the shape of version-tree values. */
final class Bundle {
    /** The store inside this module's jar, written by {@code tools/version-extract}. */
    static final String STORE = "/alkaline/version/versions.akvs";

    private Bundle() {
    }

    /** Release id to version tree, decoded on first use. */
    static Map<String, Object> versions() {
        return Holder.VERSIONS;
    }

    private static final class Holder {
        static final Map<String, Object> VERSIONS = load();

        private static Map<String, Object> load() {
            try (InputStream in = Bundle.class.getResourceAsStream(STORE)) {
                if (in == null) {
                    throw new IllegalStateException("The version store " + STORE + " is missing from the classpath.");
                }
                Map<String, Object> root = object(VersionStore.read(new java.io.BufferedInputStream(in)), "store");
                return object(root.get("versions"), "versions");
            } catch (IOException exception) {
                throw new UncheckedIOException("Could not read the version store.", exception);
            }
        }
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> object(Object value, String what) {
        if (!(value instanceof Map<?, ?>)) {
            throw new IllegalArgumentException(what + " must be an object.");
        }
        return (Map<String, Object>) value;
    }

    static List<?> list(Map<String, Object> object, String key) {
        if (!(object.get(key) instanceof List<?> list)) {
            throw new IllegalArgumentException("'" + key + "' must be an array.");
        }
        return list;
    }

    static String string(Map<String, Object> object, String key) {
        if (!(object.get(key) instanceof String text)) {
            throw new IllegalArgumentException("'" + key + "' must be a string.");
        }
        return text;
    }

    static int integer(Map<String, Object> object, String key) {
        if (!(object.get(key) instanceof Long number)) {
            throw new IllegalArgumentException("'" + key + "' must be an integer.");
        }
        return Math.toIntExact(number);
    }

    static int integer(Map<String, Object> object, String key, int fallback) {
        return object.containsKey(key) ? integer(object, key) : fallback;
    }
}
