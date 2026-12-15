package alkaline.extract;

import alkaline.config.Json;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/**
 * Alkaline's version extractor (decision 0029, {@code docs/version-store.md}): turns Minecraft releases into
 * Alkaline's version store, which ships inside {@code modules:version}'s jar. Not part of the client.
 *
 * <pre>
 * fetch &lt;id&gt;                 download the client and server jars into .version-cache/&lt;id&gt;/ (SHA-1 checked)
 * add &lt;id&gt;                   fetch, run the data generator and the block probe, add or replace &lt;id&gt; in the store
 * add-source &lt;file&gt;          add or replace a release from a hand-maintained text tree (the 1.8.9 source)
 * remove &lt;id&gt;                drop a release from the store
 * list                       releases in the store
 * dump &lt;id&gt; [file]           a release's text tree (to stdout or a file), shapes as a table with @n references
 * diff &lt;from&gt; &lt;to&gt;          what changed between two releases in the store
 * </pre>
 *
 * Options: {@code --store <file>} (default {@value #STORE_HINT}). Paths are relative to the repository root.
 */
public final class VersionExtract {
    static final String STORE_HINT = "modules/version/src/main/resources/alkaline/version/versions.akvs";
    /** Ignored download cache at the repository root; never committed. */
    static final Path CACHE = Path.of(".version-cache");
    /** Hand-maintained inputs: per-release overlays and the legacy source trees. */
    static final Path SOURCES = Path.of("tools/version-extract/sources");
    private static final int MAX_SOURCE = 64 * 1024 * 1024;

    private VersionExtract() {
    }

    public static void main(String[] args) throws IOException, InterruptedException {
        if (args.length == 0) {
            usage();
        }
        Path store = option(args, "--store", StoreFile.DEFAULT);
        switch (args[0]) {
            case "fetch" -> new Fetch().fetch(argument(args, 1), CACHE);
            case "add" -> {
                String id = argument(args, 1);
                Map<String, Object> tree = Generate.generate(id, new Fetch().fetch(id, CACHE),
                        SOURCES.resolve("overlays").resolve(id + ".json"));
                Map<String, Object> versions = StoreFile.read(store);
                versions.put(id, tree);
                StoreFile.write(store, versions);
            }
            case "add-source" -> {
                Path file = Path.of(argument(args, 1));
                Map<?, ?> tree = (Map<?, ?>) Json.parse(Files.readString(file, StandardCharsets.UTF_8), MAX_SOURCE);
                Map<String, Object> versions = StoreFile.read(store);
                versions.put((String) tree.get("id"), ShapeRefs.inline(tree));
                StoreFile.write(store, versions);
            }
            case "remove" -> {
                String id = argument(args, 1);
                Map<String, Object> versions = StoreFile.read(store);
                if (versions.remove(id) == null) {
                    throw new IllegalArgumentException("The store has no release " + id + ".");
                }
                StoreFile.write(store, versions);
            }
            case "list" -> StoreFile.read(store).keySet().forEach(System.out::println);
            case "dump" -> {
                String text = Dump.write(ShapeRefs.hoist((Map<?, ?>) release(store, argument(args, 1))));
                if (args.length > 2 && !args[2].startsWith("--")) {
                    Files.writeString(Path.of(args[2]), text, StandardCharsets.UTF_8);
                    System.out.println("wrote " + args[2]);
                } else {
                    System.out.print(text);
                }
            }
            case "diff" -> {
                String from = argument(args, 1);
                String to = argument(args, 2);
                List<String> changes = Diff.diff((Map<?, ?>) release(store, from), (Map<?, ?>) release(store, to));
                changes.forEach(System.out::println);
                System.out.println(changes.size() + " changes from " + from + " to " + to);
            }
            default -> usage();
        }
    }

    private static Object release(Path store, String id) throws IOException {
        Object tree = StoreFile.read(store).get(id);
        if (tree == null) {
            throw new IllegalArgumentException("The store has no release " + id + ".");
        }
        return tree;
    }

    private static Path option(String[] args, String name, Path fallback) {
        for (int index = 0; index + 1 < args.length; index++) {
            if (args[index].equals(name)) {
                return Path.of(args[index + 1]);
            }
        }
        return fallback;
    }

    private static String argument(String[] args, int index) {
        if (args.length <= index || args[index].startsWith("--")) {
            usage();
        }
        return args[index];
    }

    private static void usage() {
        System.err.println("usage: version-extract fetch <id> | add <id> | add-source <file> | remove <id> | list"
                + " | dump <id> [file] | diff <from> <to>   [--store <file>]");
        System.exit(2);
    }
}
