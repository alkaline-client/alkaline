package alkaline.extract;

import alkaline.config.Json;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * Builds a modern-family bundle from a fetched release: runs the server jar's data generator ({@code --reports})
 * in a child JVM, converts its block, packet and registry reports into Alkaline's format, and merges the
 * hand-maintained overlay ({@code data/versions/<id>/overlay/blocks.json}) for what the reports lack. The release
 * probe adds per-state block facts, item default components for combat and use, and entity type facts.
 *
 * <p>Only Alkaline's converted tables are written to {@code data/}; the reports stay in the ignored cache.
 */
final class Generate {
    private static final int MAX_JSON = 64 * 1024 * 1024;
    private static final String NS = "minecraft:";

    /** Built-in registries a client codec reads by network id. */
    private static final List<String> REGISTRIES = List.of(
            "block", "item", "entity_type", "block_entity_type", "fluid", "sound_event", "particle_type",
            "mob_effect", "potion", "attribute", "data_component_type", "menu", "stat_type", "custom_stat",
            "game_event", "villager_type", "villager_profession", "map_decoration_type", "recipe_book_category",
            "recipe_display", "slot_display", "consume_effect_type", "number_format_type", "creative_mode_tab",
            "position_source_type", "command_argument_type");

    private Generate() {
    }

    /**
     * Builds release {@code id}'s version tree from its fetched jars. {@code overlayFile}, when it exists, holds
     * hand-maintained per-block additions ({@code {"blocks": {"name": {...}}}}) for facts neither the reports nor
     * the probe provide.
     */
    static Map<String, Object> generate(String id, Path cacheDir, Path overlayFile)
            throws IOException, InterruptedException {
        Path reports = runGenerator(cacheDir);
        Map<String, Object> clientVersion = object(Json.parse(readZipEntry(cacheDir.resolve("client.jar"),
                "version.json"), MAX_JSON));
        Map<String, Object> launcherVersion = object(Json.parse(Files.readString(cacheDir.resolve(id + ".json")),
                MAX_JSON));
        if (!id.equals(clientVersion.get("id"))) {
            throw new IOException("client.jar is " + clientVersion.get("id") + ", not " + id + ".");
        }
        Map<String, Object> overworld = object(Json.parse(readServerData(cacheDir.resolve("server.jar"), id,
                "data/minecraft/dimension_type/overworld.json"), MAX_JSON));
        int minY = ((Long) overworld.get("min_y")).intValue();
        int height = ((Long) overworld.get("height")).intValue();

        Map<String, Object> version = new LinkedHashMap<>();
        version.put("id", id);
        version.put("protocol", clientVersion.get("protocol_version"));
        version.put("family", "modern");
        version.put("dataVersion", clientVersion.get("world_version"));
        Map<String, Object> assetIndexObj = object(launcherVersion.get("assetIndex"));
        version.put("assetIndex", assetIndexObj.get("id"));
        Map<String, Object> pack = object(clientVersion.get("pack_version"));
        version.put("resourcePack", pack.get("resource_major") + "." + pack.get("resource_minor"));
        version.put("downloads", convertDownloads(launcherVersion, assetIndexObj));
        Map<String, Object> sections = new LinkedHashMap<>();
        sections.put("min", (long) Math.floorDiv(minY, 16));
        sections.put("max", (long) (Math.floorDiv(minY + height, 16) - 1));
        version.put("sections", sections);

        Map<String, Object> registries = object(Json.parse(Files.readString(reports.resolve("registries.json")),
                MAX_JSON));
        Map<String, Object> blocks = object(Json.parse(Files.readString(reports.resolve("blocks.json")), MAX_JSON));
        Map<String, Object> overlay = readOverlay(overlayFile);
        Map<String, Object> probe = object(Json.parse(Files.readString(runProbe(cacheDir, id)), MAX_JSON));
        Map<String, Object> converted = convertBlocks(blocks, registries, overlay);
        mergeProbe(converted, probe);
        Map<String, Object> soundSets = readBlockSoundSets(cacheDir.resolve("server.jar"), id);
        if (!soundSets.isEmpty()) {
            converted.put("soundSets", soundSets);
        }
        version.put("blocks", converted);
        Map<String, Object> packets = object(Json.parse(Files.readString(reports.resolve("packets.json")),
                MAX_JSON));
        version.put("packets", convertPackets(packets));
        version.put("registries", convertRegistries(registries));
        Map<String, Object> items = new LinkedHashMap<>();
        items.put("defaultSwing", probe.get("defaultSwing"));
        items.put("entries", probe.get("items"));
        version.put("items", items);
        version.put("entities", probe.get("entities"));
        return version;
    }

    /** Runs the data generator once per fetched release; later runs reuse its reports. */
    private static Path runGenerator(Path cacheDir) throws IOException, InterruptedException {
        Path gen = cacheDir.resolve("gen");
        Path reports = gen.resolve("out/reports");
        if (Files.isRegularFile(reports.resolve("blocks.json"))) {
            System.out.println("reusing " + reports);
            return reports;
        }
        Files.createDirectories(gen);
        Path javaExe = Path.of(System.getProperty("java.home"), "bin", "java");
        Process process = new ProcessBuilder(javaExe.toString(), "-Xmx900m",
                "-DbundlerMainClass=net.minecraft.data.Main", "-jar", cacheDir.resolve("server.jar").toAbsolutePath()
                .toString(), "--reports", "--output", "out")
                .directory(gen.toFile())
                .inheritIO()
                .start();
        int exit = process.waitFor();
        if (exit != 0 || !Files.isRegularFile(reports.resolve("blocks.json"))) {
            throw new IOException("The data generator exited with " + exit + ".");
        }
        return reports;
    }

    /**
     * Compiles {@code ReleaseProbe.java} (a resource of this app, never part of Alkaline's build) against the
     * release's server jars and runs it in a child JVM. The result stays in the ignored cache.
     */
    private static Path runProbe(Path cacheDir, String id) throws IOException, InterruptedException {
        Path gen = cacheDir.resolve("gen");
        Path out = gen.resolve("probe.json");
        String source;
        try (InputStream in = Generate.class.getResourceAsStream("ReleaseProbe.java")) {
            source = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
        Path sourceFile = gen.resolve("probe-src/ReleaseProbe.java");
        if (Files.isRegularFile(out) && Files.isRegularFile(sourceFile)
                && Files.readString(sourceFile).equals(source)) {
            System.out.println("reusing " + out);
            return out;
        }
        String classpath = serverClasspath(cacheDir, id);
        Files.createDirectories(sourceFile.getParent());
        Files.writeString(sourceFile, source);
        Path classes = gen.resolve("probe-classes");
        Files.createDirectories(classes);
        javax.tools.JavaCompiler javac = javax.tools.ToolProvider.getSystemJavaCompiler();
        if (javac == null) {
            throw new IOException("generate needs a JDK (no system Java compiler).");
        }
        int compiled = javac.run(null, null, null, "-nowarn", "-proc:none", "-d", classes.toString(), "-cp",
                classpath, sourceFile.toString());
        if (compiled != 0) {
            throw new IOException("ReleaseProbe did not compile against " + id + "'s server jar.");
        }
        Files.deleteIfExists(out);
        Path javaExe = Path.of(System.getProperty("java.home"), "bin", "java");
        Process process = new ProcessBuilder(javaExe.toString(), "-Xmx900m", "-cp",
                classes.toAbsolutePath() + java.io.File.pathSeparator + classpath, "ReleaseProbe",
                out.toAbsolutePath().toString())
                .directory(gen.toFile())
                .inheritIO()
                .start();
        int exit = process.waitFor();
        if (exit != 0 || !Files.isRegularFile(out)) {
            Files.deleteIfExists(sourceFile);
            throw new IOException("ReleaseProbe exited with " + exit + ".");
        }
        return out;
    }

    /** Unpacks the bundler's libraries and inner server jar once; returns them as a classpath. */
    private static String serverClasspath(Path cacheDir, String id) throws IOException {
        Path dir = cacheDir.resolve("server");
        if (!Files.isDirectory(dir.resolve("META-INF/versions"))) {
            try (ZipInputStream zip = new ZipInputStream(Files.newInputStream(cacheDir.resolve("server.jar")))) {
                for (ZipEntry entry; (entry = zip.getNextEntry()) != null; ) {
                    String name = entry.getName();
                    if (entry.isDirectory() || !name.endsWith(".jar")
                            || !(name.startsWith("META-INF/libraries/") || name.startsWith("META-INF/versions/"))) {
                        continue;
                    }
                    Path target = dir.resolve(name).normalize();
                    if (!target.startsWith(dir)) {
                        throw new IOException("Unsafe entry " + name + " in server.jar.");
                    }
                    Files.createDirectories(target.getParent());
                    Files.copy(zip, target, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                }
            }
        }
        List<String> jars = new ArrayList<>();
        try (var walk = Files.walk(dir)) {
            walk.filter(path -> path.toString().endsWith(".jar")).sorted()
                    .forEach(path -> jars.add(path.toAbsolutePath().toString()));
        }
        if (jars.stream().noneMatch(jar -> jar.endsWith("server-" + id + ".jar"))) {
            throw new IOException("No inner server jar for " + id + " in " + dir + ".");
        }
        return String.join(java.io.File.pathSeparator, jars);
    }

    /** Probe columns whose values are indexes into the probe's shape list. */
    private static final java.util.Set<String> SHAPE_COLUMNS = java.util.Set.of("collision", "outline", "occlusion");

    /**
     * Adds the probe's per-state and per-block facts to each converted block in the version tree's form: a column
     * that varies by state becomes {@code {"each": [...]}}, and shape and sound-type indexes become the shapes and
     * sound sets themselves, so identical content is shared across releases by the store.
     */
    @SuppressWarnings("unchecked")
    static void mergeProbe(Map<String, Object> converted, Map<String, Object> probe) {
        Map<String, Object> facts = object(probe.get("blocks"));
        List<?> shapes = (List<?>) probe.get("shapes");
        List<?> sounds = (List<?>) probe.get("soundTypes");
        for (Object raw : (List<?>) converted.get("blocks")) {
            Map<String, Object> block = (Map<String, Object>) raw;
            Map<String, Object> fact = object(facts.get((String) block.get("name")));
            if (fact == null) {
                throw new IllegalStateException("The probe has no block " + block.get("name") + ".");
            }
            for (Map.Entry<String, Object> field : fact.entrySet()) {
                String key = field.getKey();
                Object value = field.getValue();
                java.util.function.UnaryOperator<Object> resolve = SHAPE_COLUMNS.contains(key)
                        ? index -> shapes.get(Math.toIntExact((Long) index))
                        : key.equals("soundType") ? index -> sounds.get(Math.toIntExact((Long) index))
                        : java.util.function.UnaryOperator.identity();
                Object column;
                if (value instanceof List<?> perState) {
                    List<Object> each = new ArrayList<>(perState.size());
                    for (Object item : perState) {
                        each.add(resolve.apply(item));
                    }
                    column = Map.of("each", each);
                } else {
                    column = resolve.apply(value);
                }
                if (block.putIfAbsent(key, column) != null) {
                    throw new IllegalStateException("Overlay for " + block.get("name") + " overrides probed " + key);
                }
            }
        }
        if (facts.size() != ((List<?>) converted.get("blocks")).size()) {
            throw new IllegalStateException("The probe and the reports disagree on the block count.");
        }
        List<Object> blocks = (List<Object>) converted.remove("blocks");
        converted.put("stateFlags", probe.get("stateFlags"));
        converted.put("blocks", blocks);
    }

    /**
     * Blocks in registry order with their global state ranges. Vanilla numbers a block's states with its
     * properties sorted by name and the last varying fastest, each property's values in the report's order; every
     * state id in the report is checked against that rule.
     */
    static Map<String, Object> convertBlocks(Map<String, Object> report, Map<String, Object> registries,
                                             Map<String, Object> overlay) {
        Map<String, Object> entries = object(object(registries.get(NS + "block")).get("entries"));
        String[] byId = new String[entries.size()];
        for (Map.Entry<String, Object> entry : entries.entrySet()) {
            byId[((Long) object(entry.getValue()).get("protocol_id")).intValue()] = entry.getKey();
        }
        List<Map<String, Object>> out = new ArrayList<>(byId.length);
        int next = 0;
        for (int id = 0; id < byId.length; id++) {
            String name = byId[id];
            Map<String, Object> block = object(report.get(name));
            Map<String, List<?>> props = new TreeMap<>();
            if (block.containsKey("properties")) {
                for (Map.Entry<String, Object> property : object(block.get("properties")).entrySet()) {
                    props.put(property.getKey(), (List<?>) property.getValue());
                }
            }
            int count = 1;
            for (List<?> values : props.values()) {
                count *= values.size();
            }
            int defaultState = -1;
            List<?> states = (List<?>) block.get("states");
            if (states.size() != count) {
                throw new IllegalStateException(name + " lists " + states.size() + " states, expected " + count);
            }
            for (Object raw : states) {
                Map<String, Object> state = object(raw);
                int stateId = ((Long) state.get("id")).intValue();
                Map<String, Object> values = state.containsKey("properties") ? object(state.get("properties"))
                        : Map.of();
                int offset = 0;
                for (Map.Entry<String, List<?>> property : props.entrySet()) {
                    offset = offset * property.getValue().size() + property.getValue().indexOf(values.get(property.getKey()));
                }
                if (stateId != next + offset) {
                    throw new IllegalStateException(name + " state " + stateId + " breaks the numbering rule.");
                }
                if (Boolean.TRUE.equals(state.get("default"))) {
                    defaultState = stateId;
                }
            }
            Map<String, Object> entry = new LinkedHashMap<>();
            // No id or state range: both follow from the block's position and properties, so a block that did
            // not change keeps an identical entry, which the store shares across releases.
            entry.put("name", strip(name));
            if (defaultState != next) {
                entry.put("default", (long) (defaultState - next));
            }
            if (!props.isEmpty()) {
                List<Object> list = new ArrayList<>();
                for (Map.Entry<String, List<?>> property : props.entrySet()) {
                    List<Object> values = new ArrayList<>();
                    values.add(property.getKey());
                    values.addAll(property.getValue());
                    list.add(values);
                }
                entry.put("properties", list);
            }
            Object extra = overlay.get(strip(name));
            if (extra != null) {
                for (Map.Entry<String, Object> field : object(extra).entrySet()) {
                    if (entry.containsKey(field.getKey())) {
                        throw new IllegalStateException("Overlay for " + name + " overrides generated " + field.getKey());
                    }
                    entry.put(field.getKey(), field.getValue());
                }
            }
            out.add(entry);
            next += count;
        }
        for (String name : overlay.keySet()) {
            if (!report.containsKey(NS + name)) {
                throw new IllegalStateException("Overlay names unknown block " + name + ".");
            }
        }
        Map<String, Object> top = new LinkedHashMap<>();
        top.put("count", (long) byId.length);
        top.put("states", (long) next);
        top.put("blocks", out);
        return top;
    }

    /** {@code state -> direction -> [names in id order]}. */
    static Map<String, Object> convertPackets(Map<String, Object> report) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (String state : List.of("handshake", "status", "login", "configuration", "play")) {
            Map<String, Object> directions = object(report.get(state));
            Map<String, Object> converted = new LinkedHashMap<>();
            for (String direction : List.of("clientbound", "serverbound")) {
                if (directions.containsKey(direction)) {
                    converted.put(direction, inIdOrder(object(directions.get(direction)), state + " " + direction));
                }
            }
            out.put(state, converted);
        }
        return out;
    }

    static Map<String, Object> convertRegistries(Map<String, Object> report) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (String name : REGISTRIES) {
            Object registry = report.get(NS + name);
            if (registry == null) {
                throw new IllegalStateException("The registry report has no " + name + ".");
            }
            out.put(name, inIdOrder(object(object(registry).get("entries")), name));
        }
        return out;
    }

    private static List<Object> inIdOrder(Map<String, Object> entries, String what) {
        Object[] byId = new Object[entries.size()];
        for (Map.Entry<String, Object> entry : entries.entrySet()) {
            int id = ((Long) object(entry.getValue()).get("protocol_id")).intValue();
            if (id < 0 || id >= byId.length || byId[id] != null) {
                throw new IllegalStateException(what + " ids are not dense at " + entry.getKey() + ".");
            }
            byId[id] = strip(entry.getKey());
        }
        return List.of(byId);
    }

    private static Map<String, Object> readOverlay(Path file) throws IOException {
        if (!Files.isRegularFile(file)) {
            return Map.of();
        }
        return object(object(Json.parse(Files.readString(file), MAX_JSON)).get("blocks"));
    }

    private static String strip(String name) {
        return name.startsWith(NS) ? name.substring(NS.length()) : name;
    }

    private static String readZipEntry(Path zip, String name) throws IOException {
        try (InputStream in = Files.newInputStream(zip)) {
            byte[] bytes = find(in, name);
            if (bytes == null) {
                throw new IOException(zip + " has no " + name + ".");
            }
            return new String(bytes, StandardCharsets.UTF_8);
        }
    }

    private static Map<String, Object> convertDownloads(Map<String, Object> launcherVersion,
                                                        Map<String, Object> assetIndexObj) {
        Map<String, Object> clientObj = object(object(launcherVersion.get("downloads")).get("client"));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("client", artifactEntry(clientObj));
        out.put("assetIndex", artifactEntry(assetIndexObj));
        return out;
    }

    private static Map<String, Object> artifactEntry(Map<String, Object> source) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("url", source.get("url"));
        out.put("sha1", source.get("sha1"));
        out.put("size", ((Number) source.get("size")).longValue());
        return out;
    }

    /** Reads built-in {@code data/minecraft/block_sound_set/*.json} entries (26.4+), sorted by name. */
    private static Map<String, Object> readBlockSoundSets(Path bundler, String id) throws IOException {
        Map<String, Object> sorted = new TreeMap<>();
        String prefix = "data/minecraft/block_sound_set/";
        try (InputStream outer = Files.newInputStream(bundler)) {
            byte[] inner = find(outer, "META-INF/versions/" + id + "/server-" + id + ".jar");
            if (inner == null) {
                throw new IOException(bundler + " has no inner server jar for " + id + ".");
            }
            ZipInputStream zip = new ZipInputStream(new java.io.ByteArrayInputStream(inner));
            for (ZipEntry entry; (entry = zip.getNextEntry()) != null; ) {
                String name = entry.getName();
                if (entry.isDirectory() || !name.startsWith(prefix) || !name.endsWith(".json")) {
                    continue;
                }
                String key = name.substring(prefix.length(), name.length() - ".json".length());
                Map<String, Object> raw = object(Json.parse(new String(zip.readAllBytes(), StandardCharsets.UTF_8),
                        MAX_JSON));
                Map<String, Object> sound = new LinkedHashMap<>();
                sound.put("break", soundEventName(raw.get("break_sound")));
                sound.put("step", soundEventName(raw.get("step_sound")));
                sound.put("place", soundEventName(raw.get("place_sound")));
                sound.put("hit", soundEventName(raw.get("hit_sound")));
                sound.put("fall", soundEventName(raw.get("fall_sound")));
                sound.put("volume", soundFloat(raw.get("volume")));
                sound.put("pitch", soundFloat(raw.get("pitch")));
                sorted.put(key, sound);
            }
        }
        return new LinkedHashMap<>(sorted);
    }

    private static String soundEventName(Object value) {
        if (value instanceof String s) {
            return strip(s);
        }
        if (value instanceof Map<?, ?> m && m.get("sound_id") instanceof String s) {
            return strip(s);
        }
        return "";
    }

    private static Double soundFloat(Object value) {
        return value instanceof Number n ? n.doubleValue() : 1.0;
    }

    /** Reads a file from the server's inner jar ({@code META-INF/versions/<id>/server-<id>.jar}). */
    private static String readServerData(Path bundler, String id, String name) throws IOException {
        try (InputStream outer = Files.newInputStream(bundler)) {
            byte[] inner = find(outer, "META-INF/versions/" + id + "/server-" + id + ".jar");
            if (inner == null) {
                throw new IOException(bundler + " has no inner server jar for " + id + ".");
            }
            byte[] bytes = find(new java.io.ByteArrayInputStream(inner), name);
            if (bytes == null) {
                throw new IOException("The " + id + " server jar has no " + name + ".");
            }
            return new String(bytes, StandardCharsets.UTF_8);
        }
    }

    private static byte[] find(InputStream in, String name) throws IOException {
        ZipInputStream zip = new ZipInputStream(in);
        for (ZipEntry entry; (entry = zip.getNextEntry()) != null; ) {
            if (entry.getName().equals(name)) {
                return zip.readAllBytes();
            }
        }
        return null;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> object(Object value) {
        return (Map<String, Object>) value;
    }
}
