package alkaline.renderer.asset;

import alkaline.config.Json;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The launcher's hashed asset objects, which Minecraft reads beside its jar ({@code assets/indexes/<id>.json}
 * naming files such as {@code minecraft/sounds.json} and every sound, each stored under
 * {@code assets/objects/<first two hex digits>/<sha1>}). Paths are served as {@code assets/minecraft/...}, as the
 * jar and resource packs name theirs. When opened with a download cache directory, objects missing from every local
 * launcher directory are fetched on demand from Mojang's resource CDN and verified by SHA-1.
 */
public final class AssetIndexSource implements AssetSource {
    /** The asset index 1.8.9's version manifest names. */
    public static final String INDEX = "1.8";
    private static final String MOJANG_RESOURCES = "https://resources.download.minecraft.net/";
    private static final long FAILURE_BACKOFF_NANOS = 30_000_000_000L;

    private final List<Path> objectDirectories;
    private final Path downloadCache;
    private final String resourcesBaseUrl;
    private final Map<String, String> hashes;
    private final String indexName;
    private final ConcurrentHashMap<String, Object> downloadLocks = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Long> failedUntilNanos = new ConcurrentHashMap<>();
    private volatile HttpClient http;

    private AssetIndexSource(List<Path> objectDirectories, Path downloadCache, String resourcesBaseUrl,
                             Map<String, String> hashes, String indexName) {
        this.objectDirectories = objectDirectories;
        this.downloadCache = downloadCache;
        this.resourcesBaseUrl = resourcesBaseUrl;
        this.hashes = hashes;
        this.indexName = indexName;
    }

    /** The index under a launcher directory, or null when it is absent or unreadable. */
    public static AssetIndexSource open(Path gameDirectory) {
        return openAssetsDirectory(gameDirectory.resolve("assets"), INDEX);
    }

    /** Returns true when {@code assetsDirectory/indexes/<indexName>.json} exists as a regular file. */
    public static boolean hasIndex(Path assetsDirectory, String indexName) {
        if (assetsDirectory == null) {
            return false;
        }
        String effectiveIndex = effectiveIndexName(indexName);
        return Files.isRegularFile(assetsDirectory.resolve("indexes").resolve(effectiveIndex + ".json"));
    }

    /** Opens a hashed asset index directly from an {@code assets} directory and index name. */
    public static AssetIndexSource openAssetsDirectory(Path assetsDirectory, String indexName) {
        String effectiveIndex = effectiveIndexName(indexName);
        Path index = assetsDirectory.resolve("indexes").resolve(effectiveIndex + ".json");
        if (!Files.isRegularFile(index)) {
            System.err.println("No asset index at " + index + "; sounds are unavailable.");
            return null;
        }
        return open(index, List.of(assetsDirectory.resolve("objects")), null);
    }

    /**
     * Opens a hashed asset index reading objects from {@code objectDirectories} in order; when {@code downloadCache}
     * is non-null, missing objects are fetched on demand from Mojang's resource CDN into {@code downloadCache}.
     */
    public static AssetIndexSource open(Path indexFile, List<Path> objectDirectories, Path downloadCache) {
        return open(indexFile, objectDirectories, downloadCache, MOJANG_RESOURCES);
    }

    static AssetIndexSource open(Path indexFile, List<Path> objectDirectories, Path downloadCache,
                                 String resourcesBaseUrl) {
        if (indexFile == null || !Files.isRegularFile(indexFile)) {
            return null;
        }
        try {
            Object root = Json.parse(Files.readString(indexFile, StandardCharsets.UTF_8));
            Map<String, String> hashes = new HashMap<>();
            if (root instanceof Map<?, ?> top && top.get("objects") instanceof Map<?, ?> entries) {
                for (Map.Entry<?, ?> entry : entries.entrySet()) {
                    if (entry.getValue() instanceof Map<?, ?> object && object.get("hash") instanceof String hash
                            && hash.length() > 2) {
                        hashes.put("assets/" + entry.getKey(), hash.toLowerCase(Locale.ROOT));
                    }
                }
            }
            Set<Path> dirs = new LinkedHashSet<>();
            if (objectDirectories != null) {
                for (Path dir : objectDirectories) {
                    if (dir != null) {
                        dirs.add(dir.toAbsolutePath().normalize());
                    }
                }
            }
            Path normalizedCache = downloadCache != null ? downloadCache.toAbsolutePath().normalize() : null;
            if (normalizedCache != null) {
                dirs.add(normalizedCache);
            }
            String fileName = indexFile.getFileName().toString();
            String indexName = fileName.endsWith(".json") ? fileName.substring(0, fileName.length() - 5) : fileName;
            String base = resourcesBaseUrl.endsWith("/") ? resourcesBaseUrl : resourcesBaseUrl + "/";
            return new AssetIndexSource(List.copyOf(dirs), normalizedCache, base, Map.copyOf(hashes), indexName);
        } catch (IOException | RuntimeException failure) {
            System.err.println("Cannot read the asset index " + indexFile + ": " + failure.getMessage());
            return null;
        }
    }

    /** Returns the expected SHA-1 hash for a logical asset path, or null if not listed in this index. */
    public String hash(String path) {
        return hashes.get(Objects.requireNonNull(path, "path"));
    }

    private static String effectiveIndexName(String indexName) {
        return (indexName == null || indexName.isBlank()) ? INDEX : indexName.strip();
    }

    @Override
    public InputStream open(String path) throws IOException {
        String hash = hashes.get(Objects.requireNonNull(path, "path"));
        if (hash == null) {
            return null;
        }
        String prefix = hash.substring(0, 2);
        for (Path dir : objectDirectories) {
            Path file = dir.resolve(prefix).resolve(hash);
            if (Files.isRegularFile(file)) {
                return Files.newInputStream(file);
            }
        }
        if (downloadCache == null) {
            return null;
        }
        Path fetched = fetchObject(prefix, hash);
        return fetched != null && Files.isRegularFile(fetched) ? Files.newInputStream(fetched) : null;
    }

    private Path fetchObject(String prefix, String hash) {
        Long retryAfter = failedUntilNanos.get(hash);
        if (retryAfter != null && System.nanoTime() < retryAfter) {
            return null;
        }
        Object lock = downloadLocks.computeIfAbsent(hash, k -> new Object());
        synchronized (lock) {
            Path target = downloadCache.resolve(prefix).resolve(hash);
            if (Files.isRegularFile(target)) {
                return target;
            }
            Long recheck = failedUntilNanos.get(hash);
            if (recheck != null && System.nanoTime() < recheck) {
                return null;
            }
            Path part = target.resolveSibling(hash + ".part");
            try {
                Files.createDirectories(target.getParent());
                HttpRequest request = HttpRequest.newBuilder(URI.create(resourcesBaseUrl + prefix + "/" + hash))
                        .timeout(Duration.ofSeconds(15))
                        .header("User-Agent", "Alkaline")
                        .GET()
                        .build();
                HttpResponse<InputStream> response = httpClient().send(request, HttpResponse.BodyHandlers.ofInputStream());
                if (response.statusCode() != 200) {
                    failedUntilNanos.put(hash, System.nanoTime() + FAILURE_BACKOFF_NANOS);
                    return null;
                }
                String actual;
                try (InputStream body = response.body();
                     DigestInputStream digest = new DigestInputStream(body, MessageDigest.getInstance("SHA-1"))) {
                    Files.copy(digest, part, StandardCopyOption.REPLACE_EXISTING);
                    actual = HexFormat.of().formatHex(digest.getMessageDigest().digest());
                }
                if (!hash.equalsIgnoreCase(actual)) {
                    Files.deleteIfExists(part);
                    failedUntilNanos.put(hash, System.nanoTime() + FAILURE_BACKOFF_NANOS);
                    return null;
                }
                Files.move(part, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
                failedUntilNanos.remove(hash);
                return target;
            } catch (IOException | InterruptedException | NoSuchAlgorithmException | RuntimeException failure) {
                if (failure instanceof InterruptedException) {
                    Thread.currentThread().interrupt();
                }
                try {
                    Files.deleteIfExists(part);
                } catch (IOException ignored) {
                }
                failedUntilNanos.put(hash, System.nanoTime() + FAILURE_BACKOFF_NANOS);
                return null;
            }
        }
    }

    private HttpClient httpClient() {
        HttpClient client = http;
        if (client == null) {
            synchronized (this) {
                client = http;
                if (client == null) {
                    client = HttpClient.newBuilder()
                            .connectTimeout(Duration.ofSeconds(8))
                            .followRedirects(HttpClient.Redirect.NORMAL)
                            .build();
                    http = client;
                }
            }
        }
        return client;
    }

    @Override
    public List<String> list(String prefix) {
        return hashes.keySet().stream().filter(path -> path.startsWith(prefix)).sorted().toList();
    }

    @Override
    public String describe() {
        Path primary = objectDirectories.isEmpty() ? downloadCache : objectDirectories.getFirst();
        return primary + " (index " + indexName + ")";
    }
}
