package alkaline.version;

import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * One Minecraft release's data from Alkaline's version store (decision 0029, {@code docs/version-store.md}).
 * Loaded once per session; tables are resolved into primitive arrays on load.
 *
 * @param id          release id, for example {@code 1.8.9} or {@code 26.3}
 * @param protocol    protocol number the release speaks
 * @param family      protocol family
 * @param assetIndex  asset index id the release's client jar names
 * @param minSectionY lowest overworld section (inclusive)
 * @param maxSectionY highest overworld section (inclusive)
 * @param blocks      block table
 * @param packets     packet ids (empty for a release whose tree carries none)
 * @param registries  built-in registries in network id order (empty for a release whose tree carries none)
 * @param shapes      block shapes the state table refers to (empty for the legacy family)
 * @param items       item default components for combat and use (empty for a release whose tree carries none)
 * @param entities    entity type facts (empty for a release whose tree carries none)
 */
public record VersionData(String id, int protocol, Family family, String assetIndex, int minSectionY,
                          int maxSectionY, BlockTable blocks, PacketTable packets, Registries registries,
                          ShapeTable shapes, ItemTable items, EntityTable entities) {

    /** Loads the release {@code id} from the bundled store. */
    public static VersionData load(String id) {
        Object tree = Bundle.versions().get(id);
        if (tree == null) {
            throw new IllegalArgumentException("The version store has no release " + id + ".");
        }
        return fromTree(tree);
    }

    /** Whether the bundled store carries release {@code id}. */
    public static boolean available(String id) {
        return Bundle.versions().containsKey(id);
    }

    /** Release ids in the bundled store, in store order. */
    public static Set<String> ids() {
        return Bundle.versions().keySet();
    }

    /**
     * The id of the bundled release of {@code family} that speaks {@code protocol}, or null when the store has
     * none. Reads only each release's identity, not its tables, so it is cheap enough for a join or a ping.
     */
    public static String release(Family family, int protocol) {
        for (Map.Entry<String, Object> entry : Bundle.versions().entrySet()) {
            Map<String, Object> version = Bundle.object(entry.getValue(), "version");
            if (Bundle.integer(version, "protocol") == protocol && family.name().equalsIgnoreCase(
                    Bundle.string(version, "family"))) {
                return entry.getKey();
            }
        }
        return null;
    }

    /** Builds a release from its version tree (as stored, or parsed from a text dump). */
    public static VersionData fromTree(Object tree) {
        Map<String, Object> version = Bundle.object(tree, "version");
        String id = Bundle.string(version, "id");
        Family family = Family.valueOf(Bundle.string(version, "family").toUpperCase(java.util.Locale.ROOT));
        Map<String, Object> sections = Bundle.object(version.get("sections"), "sections");
        int minSectionY = Bundle.integer(sections, "min");
        int maxSectionY = Bundle.integer(sections, "max");
        if (maxSectionY < minSectionY) {
            throw new IllegalArgumentException(id + ": sections.max is below sections.min.");
        }
        for (String key : version.keySet()) {
            if (!KEYS.contains(key)) {
                throw new IllegalArgumentException(id + " has unknown key '" + key + "'.");
            }
        }
        BlockTable blocks = BlockTable.fromJson(version.get("blocks"));
        PacketTable packets = version.containsKey("packets")
                ? PacketTable.fromJson(version.get("packets")) : PacketTable.empty();
        Registries registries = version.containsKey("registries")
                ? Registries.fromJson(version.get("registries")) : Registries.empty();
        ShapeTable shapes = blocks.states() != null ? blocks.states().shapes() : ShapeTable.empty();
        ItemTable items = version.containsKey("items")
                ? ItemTable.fromJson(version.get("items"), registries.get("item")) : ItemTable.empty();
        EntityTable entities = version.containsKey("entities")
                ? EntityTable.fromJson(version.get("entities"), registries.get("entity_type")) : EntityTable.empty();
        return new VersionData(id, Bundle.integer(version, "protocol"), family, Bundle.string(version, "assetIndex"),
                minSectionY, maxSectionY, blocks, packets, registries, shapes, items, entities);
    }

    private static final List<String> KEYS = List.of("id", "protocol", "family", "dataVersion", "assetIndex",
            "resourcePack", "sections", "blocks", "packets", "registries", "items", "entities");
}
