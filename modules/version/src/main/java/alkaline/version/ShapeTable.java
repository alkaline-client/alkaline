package alkaline.version;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Block shapes as lists of boxes in block units. A version tree writes each shape inline as a list of boxes
 * ({@code [[minX, minY, minZ, maxX, maxY, maxZ], ...]}); the loader interns them here, so states refer to a shape
 * by index. Shape 0 is always empty and shape 1 the full cube.
 */
public final class ShapeTable {
    public static final int EMPTY = 0;
    public static final int FULL = 1;

    private final List<double[]> boxes = new ArrayList<>();
    private final Map<Object, Integer> ids = new HashMap<>();

    ShapeTable() {
        intern(List.of());
        intern(List.of(List.of(0.0, 0.0, 0.0, 1.0, 1.0, 1.0)));
    }

    static ShapeTable empty() {
        ShapeTable table = new ShapeTable();
        table.boxes.clear();
        table.ids.clear();
        return table;
    }

    /** Index of an inline shape value, adding it if new. */
    int intern(Object value) {
        Integer known = ids.get(value);
        if (known != null) {
            return known;
        }
        if (!(value instanceof List<?> list)) {
            throw new IllegalArgumentException("A shape must be a list of boxes.");
        }
        double[] flat = new double[list.size() * 6];
        for (int box = 0; box < list.size(); box++) {
            if (!(list.get(box) instanceof List<?> corners) || corners.size() != 6) {
                throw new IllegalArgumentException("A shape box needs 6 numbers.");
            }
            for (int axis = 0; axis < 6; axis++) {
                flat[box * 6 + axis] = ((Number) corners.get(axis)).doubleValue();
            }
        }
        // Equal content in another numeric spelling (1 vs 1.0) must land on the same index.
        Object key = canonical(flat);
        Integer same = ids.get(key);
        if (same != null) {
            ids.put(value, same);
            return same;
        }
        int id = boxes.size();
        boxes.add(flat);
        ids.put(key, id);
        ids.put(value, id);
        return id;
    }

    private static Object canonical(double[] flat) {
        List<Double> key = new ArrayList<>(flat.length + 1);
        key.add(Double.NaN);
        for (double value : flat) {
            key.add(value);
        }
        return key;
    }

    public int size() {
        return boxes.size();
    }

    /** Boxes of one shape, flattened as {@code minX, minY, minZ, maxX, maxY, maxZ} per box. Do not modify. */
    public double[] boxes(int shape) {
        return boxes.get(shape);
    }

    /** Number of boxes in one shape. */
    public int boxCount(int shape) {
        return boxes.get(shape).length / 6;
    }
}
