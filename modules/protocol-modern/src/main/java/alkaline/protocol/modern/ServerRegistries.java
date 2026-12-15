package alkaline.protocol.modern;

import alkaline.game.data.nbt.Nbt;
import alkaline.game.data.nbt.NbtCompound;
import alkaline.game.data.nbt.NbtNumber;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The data-driven registries and tags a 26.x server sends during configuration: dimension types, biomes, damage
 * types, chat types... A packet refers to their entries by position in the server's list, so these are the id
 * tables for those references. Built-in registries (blocks, items, entity types) are not sent; their ids come
 * from the version store.
 *
 * <p>Alkaline answers the server's known-pack question with no packs, so every entry arrives with its data. That
 * costs some bandwidth once per join, and works with any server and data pack.
 *
 * <p>Written by the configuration phase on the reader thread, then read-only during play. A reconfiguration
 * replaces the contents before the next play login, so readers on other threads take values from events.
 */
public final class ServerRegistries {
    /** One registry entry: its name ({@code minecraft:} omitted) and its data, or null when none was sent. */
    public record Entry(String name, Nbt data) {
    }

    /**
     * A dimension type's vertical range in blocks, and whether lava flows and pushes fast there (the
     * {@code minecraft:gameplay/fast_lava} attribute, set in the Nether).
     */
    public record DimensionType(String name, int minY, int height, boolean fastLava) {
        public int minSection() {
            return Math.floorDiv(minY, 16);
        }

        public int sections() {
            return height >> 4;
        }
    }

    private final Map<String, List<Entry>> registries = new HashMap<>();
    private final Map<String, Map<String, int[]>> tags = new HashMap<>();

    /** Entries of {@code registry} ({@code minecraft:} omitted) in network id order; empty when not sent. */
    public synchronized List<Entry> entries(String registry) {
        return registries.getOrDefault(registry, List.of());
    }

    public synchronized Set<String> registryNames() {
        return Set.copyOf(registries.keySet());
    }

    /** The entry's network id, or -1. */
    public synchronized int id(String registry, String name) {
        List<Entry> list = registries.getOrDefault(registry, List.of());
        for (int index = 0; index < list.size(); index++) {
            if (list.get(index).name().equals(name)) {
                return index;
            }
        }
        return -1;
    }

    /** The entry's name, or null when the id is out of range. */
    public synchronized String name(String registry, int id) {
        List<Entry> list = registries.getOrDefault(registry, List.of());
        return id >= 0 && id < list.size() ? list.get(id).name() : null;
    }

    public synchronized int size(String registry) {
        return registries.getOrDefault(registry, List.of()).size();
    }

    /** Tag name to entry ids for one registry (built-in or synced); empty when the server sent none. */
    public synchronized Map<String, int[]> tags(String registry) {
        return tags.getOrDefault(registry, Map.of());
    }

    /** The dimension type with this network id, read from its synced data. */
    public DimensionType dimensionType(int id) {
        Entry entry;
        synchronized (this) {
            List<Entry> list = registries.getOrDefault("dimension_type", List.of());
            if (id < 0 || id >= list.size()) {
                throw new IllegalArgumentException("Unknown dimension type id " + id + " (" + list.size() + " sent).");
            }
            entry = list.get(id);
        }
        if (!(entry.data() instanceof NbtCompound data)) {
            throw new IllegalStateException("Dimension type " + entry.name() + " arrived without data.");
        }
        int minY = number(data, "min_y");
        int height = number(data, "height");
        if (height <= 0 || (height & 15) != 0 || (minY & 15) != 0) {
            throw new IllegalStateException("Dimension type " + entry.name() + " has range " + minY + "+" + height);
        }
        boolean fastLava = data.getCompound("attributes").getBoolean("minecraft:gameplay/fast_lava");
        return new DimensionType(entry.name(), minY, height, fastLava);
    }

    private static int number(NbtCompound data, String key) {
        if (!(data.get(key) instanceof NbtNumber number)) {
            throw new IllegalStateException("Dimension type data lacks " + key + ".");
        }
        return switch (number) {
            case NbtNumber.OfByte value -> value.value();
            case NbtNumber.OfShort value -> value.value();
            case NbtNumber.OfInt value -> value.value();
            case NbtNumber.OfLong value -> Math.toIntExact(value.value());
            case NbtNumber.OfFloat value -> (int) value.value();
            case NbtNumber.OfDouble value -> (int) value.value();
        };
    }

    synchronized void clear() {
        registries.clear();
        tags.clear();
    }

    synchronized void put(String registry, List<Entry> entries) {
        registries.put(registry, Collections.unmodifiableList(new ArrayList<>(entries)));
    }

    synchronized void putTags(String registry, Map<String, int[]> registryTags) {
        tags.put(registry, Map.copyOf(registryTags));
    }

    /** Names arrive as identifiers; vanilla's namespace is dropped, as in the version store. */
    static String shorten(String identifier) {
        return identifier.startsWith("minecraft:") ? identifier.substring("minecraft:".length()) : identifier;
    }
}
