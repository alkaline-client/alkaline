package alkaline.extract;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Lists what changed between two version trees: identity, packets (added, removed, renumbered), registry entries,
 * blocks and their properties and probed facts. The output scopes a release's port: a renumbered packet is data
 * only, a new packet, property or fluid needs codec or renderer work.
 */
final class Diff {
    private Diff() {
    }

    static List<String> diff(Map<?, ?> a, Map<?, ?> b) {
        List<String> out = new ArrayList<>();
        for (String key : List.of("protocol", "family", "dataVersion", "assetIndex", "resourcePack", "sections")) {
            if (!StoreFile.sameContent(a.get(key), b.get(key))) {
                out.add("version " + key + ": " + a.get(key) + " -> " + b.get(key));
            }
        }
        Map<?, ?> packetsA = map(a.get("packets"));
        Map<?, ?> packetsB = map(b.get("packets"));
        for (String state : union(packetsA.keySet(), packetsB.keySet())) {
            Map<?, ?> dirA = map(packetsA.get(state));
            Map<?, ?> dirB = map(packetsB.get(state));
            for (String direction : union(dirA.keySet(), dirB.keySet())) {
                lists(out, "packet " + state + " " + direction, list(dirA.get(direction)), list(dirB.get(direction)),
                        true);
            }
        }
        Map<?, ?> registriesA = map(a.get("registries"));
        Map<?, ?> registriesB = map(b.get("registries"));
        for (String registry : union(registriesA.keySet(), registriesB.keySet())) {
            lists(out, "registry " + registry, list(registriesA.get(registry)), list(registriesB.get(registry)), false);
        }
        blocks(out, map(a.get("blocks")), map(b.get("blocks")));
        return out;
    }

    /** Added and removed names; with {@code ids}, also names whose position (network id) moved. */
    private static void lists(List<String> out, String what, List<?> a, List<?> b, boolean ids) {
        int moved = 0;
        for (Object name : b) {
            if (!a.contains(name)) {
                out.add("+ " + what + " " + name);
            } else if (a.indexOf(name) != b.indexOf(name)) {
                moved++;
                if (ids) {
                    out.add("~ " + what + " " + name + " id " + a.indexOf(name) + " -> " + b.indexOf(name));
                }
            }
        }
        for (Object name : a) {
            if (!b.contains(name)) {
                out.add("- " + what + " " + name);
            }
        }
        if (!ids && moved > 0) {
            out.add("~ " + what + ": " + moved + " entries renumbered");
        }
    }

    private static void blocks(List<String> out, Map<?, ?> a, Map<?, ?> b) {
        if (!Objects.equals(a.get("states"), b.get("states"))) {
            out.add("block states: " + a.get("states") + " -> " + b.get("states"));
        }
        Map<String, Map<?, ?>> byNameA = byName(a);
        Map<String, Map<?, ?>> byNameB = byName(b);
        for (String name : union(byNameA.keySet(), byNameB.keySet())) {
            Map<?, ?> blockA = byNameA.get(name);
            Map<?, ?> blockB = byNameB.get(name);
            if (blockA == null) {
                out.add("+ block " + name);
            } else if (blockB == null) {
                out.add("- block " + name);
            } else {
                for (String key : union(keys(blockA), keys(blockB))) {
                    if (key.equals("id")) {
                        continue;
                    }
                    if (!StoreFile.sameContent(blockA.get(key), blockB.get(key))) {
                        out.add("~ block " + name + " " + key);
                    }
                }
            }
        }
    }

    private static Map<String, Map<?, ?>> byName(Map<?, ?> blocks) {
        Map<String, Map<?, ?>> out = new LinkedHashMap<>();
        for (Object raw : list(blocks.get("blocks"))) {
            Map<?, ?> block = map(raw);
            out.put((String) block.get("name"), block);
        }
        return out;
    }

    private static Set<String> keys(Map<?, ?> map) {
        Set<String> out = new LinkedHashSet<>();
        for (Object key : map.keySet()) {
            out.add((String) key);
        }
        return out;
    }

    private static Set<String> union(Set<?> a, Set<?> b) {
        Set<String> out = new LinkedHashSet<>();
        a.forEach(key -> out.add((String) key));
        b.forEach(key -> out.add((String) key));
        return out;
    }

    private static Map<?, ?> map(Object value) {
        return value instanceof Map<?, ?> map ? map : Map.of();
    }

    private static List<?> list(Object value) {
        return value instanceof List<?> list ? list : List.of();
    }
}
