package alkaline.version;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Built-in registries' entries in network id order, from {@code registries.json}:
 * {@code {"item": ["air", "stone", ...], "entity_type": [...], ...}} ({@code minecraft:} omitted). Registries a
 * server sends during configuration (biomes, dimension types, damage types, enchantments) are not here; they
 * arrive per connection.
 */
public final class Registries {
    /** One registry: names by id and ids by name. */
    public static final class Registry {
        private final String[] names;
        private final Map<String, Integer> ids;

        Registry(String[] names) {
            this.names = names;
            this.ids = new HashMap<>(names.length * 2);
            for (int id = 0; id < names.length; id++) {
                if (ids.put(names[id], id) != null) {
                    throw new IllegalArgumentException("Registry entry " + names[id] + " is listed twice.");
                }
            }
        }

        public int size() {
            return names.length;
        }

        /** Entry name, or null for an id out of range. */
        public String name(int id) {
            return id >= 0 && id < names.length ? names[id] : null;
        }

        /** Entry names in network id order. */
        public java.util.List<String> names() {
            return java.util.List.of(names);
        }

        /** Entry id, or -1. */
        public int id(String name) {
            Integer id = ids.get(name);
            return id == null ? -1 : id;
        }
    }

    private static final Registry EMPTY = new Registry(new String[0]);

    private final Map<String, Registry> registries = new HashMap<>();

    private Registries() {
    }

    static Registries empty() {
        return new Registries();
    }

    static Registries fromJson(Object root) {
        Registries result = new Registries();
        for (Map.Entry<String, Object> entry : Bundle.object(root, "registries.json").entrySet()) {
            List<?> list = (List<?>) entry.getValue();
            String[] names = new String[list.size()];
            for (int id = 0; id < names.length; id++) {
                names[id] = ((String) list.get(id)).intern();
            }
            result.registries.put(entry.getKey(), new Registry(names));
        }
        return result;
    }

    /** The registry, or an empty one if this version's bundle does not carry it. */
    public Registry get(String name) {
        return registries.getOrDefault(name, EMPTY);
    }

    public boolean has(String name) {
        return registries.containsKey(name);
    }
}
