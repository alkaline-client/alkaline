package alkaline.extract;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The text form's shape table. In the store, shapes are inline values (shared by the pool); written out inline
 * they would repeat for every state. {@link #hoist} moves them into {@code blocks.shapes} and writes {@code "@n"}
 * references in their place; {@link #inline} reverses that, so a dump can be read back with {@code add-source}.
 */
final class ShapeRefs {
    // A list, not Set.of: Set.of iterates in a per-run order, and the dump must be deterministic.
    private static final List<String> COLUMNS = List.of("collision", "outline", "occlusion");

    private ShapeRefs() {
    }

    static Map<String, Object> hoist(Map<?, ?> tree) {
        Map<String, Object> out = copy(tree);
        if (!(tree.get("blocks") instanceof Map<?, ?> blocks) || !(blocks.get("stateFlags") instanceof List)) {
            return out;
        }
        List<Object> shapes = new ArrayList<>();
        Map<Object, String> refs = new HashMap<>();
        List<Object> entries = new ArrayList<>();
        for (Object raw : (List<?>) blocks.get("blocks")) {
            Map<String, Object> block = copy((Map<?, ?>) raw);
            for (String column : COLUMNS) {
                if (block.containsKey(column)) {
                    block.put(column, map(block.get(column), shape -> refs.computeIfAbsent(shape, key -> {
                        shapes.add(key);
                        return "@" + (shapes.size() - 1);
                    })));
                }
            }
            entries.add(block);
        }
        Map<String, Object> hoisted = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : blocks.entrySet()) {
            if (!entry.getKey().equals("blocks")) {
                hoisted.put((String) entry.getKey(), entry.getValue());
            }
        }
        hoisted.put("shapes", shapes);
        hoisted.put("blocks", entries);
        out.put("blocks", hoisted);
        return out;
    }

    static Map<String, Object> inline(Map<?, ?> tree) {
        Map<String, Object> out = copy(tree);
        if (!(tree.get("blocks") instanceof Map<?, ?> blocks) || !(blocks.get("shapes") instanceof List<?> shapes)) {
            return out;
        }
        List<Object> entries = new ArrayList<>();
        for (Object raw : (List<?>) blocks.get("blocks")) {
            Map<String, Object> block = copy((Map<?, ?>) raw);
            for (String column : COLUMNS) {
                if (block.containsKey(column)) {
                    block.put(column, map(block.get(column), ref -> {
                        String text = (String) ref;
                        if (!text.startsWith("@")) {
                            throw new IllegalArgumentException("Expected a shape reference, found " + text);
                        }
                        return shapes.get(Integer.parseInt(text.substring(1)));
                    }));
                }
            }
            entries.add(block);
        }
        Map<String, Object> inlined = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : blocks.entrySet()) {
            if (!entry.getKey().equals("blocks") && !entry.getKey().equals("shapes")) {
                inlined.put((String) entry.getKey(), entry.getValue());
            }
        }
        inlined.put("blocks", entries);
        out.put("blocks", inlined);
        return out;
    }

    /** Applies {@code f} to a column's single value or to each value of {@code {"each": [...]}}. */
    private static Object map(Object column, java.util.function.UnaryOperator<Object> f) {
        if (column instanceof Map<?, ?> each && each.containsKey("each")) {
            List<Object> values = new ArrayList<>();
            for (Object value : (List<?>) each.get("each")) {
                values.add(f.apply(value));
            }
            return Map.of("each", values);
        }
        return f.apply(column);
    }

    private static Map<String, Object> copy(Map<?, ?> map) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : map.entrySet()) {
            out.put((String) entry.getKey(), entry.getValue());
        }
        return out;
    }
}
