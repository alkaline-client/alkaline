package alkaline.version;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Packet ids by connection state, direction and name ({@code minecraft:} omitted), from {@code packets.json}:
 * {@code {"play": {"clientbound": ["add_entity", ...], "serverbound": [...]}, ...}}, each list in id order.
 * Codecs resolve the ids they handle once per session; decoding dispatches on the resolved ints.
 */
public final class PacketTable {
    public enum Direction { CLIENTBOUND, SERVERBOUND }

    private final Map<String, String[]> names = new HashMap<>();
    private final Map<String, Integer> ids = new HashMap<>();

    private PacketTable() {
    }

    static PacketTable empty() {
        return new PacketTable();
    }

    static PacketTable fromJson(Object root) {
        PacketTable table = new PacketTable();
        for (Map.Entry<String, Object> state : Bundle.object(root, "packets.json").entrySet()) {
            for (Map.Entry<String, Object> direction : Bundle.object(state.getValue(), state.getKey()).entrySet()) {
                Direction parsed = Direction.valueOf(direction.getKey().toUpperCase(java.util.Locale.ROOT));
                List<?> list = (List<?>) direction.getValue();
                String[] byId = new String[list.size()];
                for (int id = 0; id < byId.length; id++) {
                    byId[id] = ((String) list.get(id)).intern();
                    if (table.ids.put(key(state.getKey(), parsed, byId[id]), id) != null) {
                        throw new IllegalArgumentException("Packet " + byId[id] + " is listed twice.");
                    }
                }
                table.names.put(key(state.getKey(), parsed, ""), byId);
            }
        }
        return table;
    }

    /** The packet's id, or -1 if this version has no such packet. */
    public int id(String state, Direction direction, String name) {
        Integer id = ids.get(key(state, direction, name));
        return id == null ? -1 : id;
    }

    /** The packet's id; fails if this version lacks it (for packets a codec cannot work without). */
    public int require(String state, Direction direction, String name) {
        int id = id(state, direction, name);
        if (id < 0) {
            throw new IllegalStateException("No " + state + " " + direction + " packet " + name + ".");
        }
        return id;
    }

    /** Name of the packet with this id, or null. */
    public String name(String state, Direction direction, int id) {
        String[] byId = names.get(key(state, direction, ""));
        return byId == null || id < 0 || id >= byId.length ? null : byId[id];
    }

    /** Number of packets in one state and direction. */
    public int count(String state, Direction direction) {
        String[] byId = names.get(key(state, direction, ""));
        return byId == null ? 0 : byId.length;
    }

    private static String key(String state, Direction direction, String name) {
        return state + '/' + direction.ordinal() + '/' + name;
    }
}
