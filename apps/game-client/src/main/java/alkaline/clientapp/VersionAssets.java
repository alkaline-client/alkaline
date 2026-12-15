package alkaline.clientapp;

import alkaline.config.Json;
import alkaline.renderer.asset.AssetIndexSource;
import alkaline.renderer.asset.AssetSource;
import alkaline.renderer.asset.MinecraftInstallation;
import alkaline.version.VersionData;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.BooleanSupplier;
import java.util.function.IntConsumer;

/**
 * Resolves and caches per-release Mojang client jars and hashed asset indexes (1.8.9, 26.3, 26.4, ...) so joining a
 * modern or standalone session always has the exact release's models, textures, translations and sounds without
 * redistributing Mojang files. Existing launcher installations (Official, Prism, MultiMC, HMCL, PCL2) are reused first;
 * missing artifacts are fetched from Mojang using the SHA-1 descriptors stored in {@link VersionData#downloads()}.
 */
final class VersionAssets {
    private static final String DEFAULT_MANIFEST = "https://piston-meta.mojang.com/mc/game/version_manifest_v2.json";
    private static final int MAX_MANIFEST_JSON = 16 * 1024 * 1024;
    private static final int BUFFER_SIZE = 64 * 1024;

    private static volatile HttpClient sharedHttp;

    private VersionAssets() {
    }

    /**
     * Returns the release's vanilla client jar, checking launcher installations and caches first and downloading from
     * Mojang into {@code alkalineDirectory/versions/<id>/<id>.jar} when absent.
     */
    static Optional<Path> ensureClientJar(VersionData version, Path gameDirectory, Path alkalineDirectory,
                                          IntConsumer percentProgress, BooleanSupplier cancelled) throws IOException {
        Optional<Path> existing = MinecraftInstallation.locateClientJar(version.id(), gameDirectory, alkalineDirectory);
        if (existing.isPresent()) {
            return existing;
        }
        if (Boolean.getBoolean("alkaline.offlineAssets") || (cancelled != null && cancelled.getAsBoolean())) {
            return Optional.empty();
        }
        VersionData.Downloads downloads = resolveDownloads(version, DEFAULT_MANIFEST);
        if (downloads == null || downloads.client() == null) {
            return Optional.empty();
        }
        Path cacheRoot = alkalineDirectory != null ? alkalineDirectory : MinecraftInstallation.defaultAlkalineDirectory();
        Path target = cacheRoot.resolve("versions").resolve(version.id()).resolve(version.id() + ".jar");
        downloadArtifact(downloads.client(), target, percentProgress, cancelled);
        return Files.isRegularFile(target) ? Optional.of(target) : Optional.empty();
    }

    /**
     * Opens the release's hashed asset index (for {@code sounds.json} and {@code .ogg} audio). Checks every local
     * launcher {@code assets/} directory first, downloads the index JSON when missing, reuses existing objects across
     * all launcher directories, and lazily fetches any missing release-specific objects into Alkaline's asset cache.
     */
    static AssetSource openAssetIndex(VersionData version, Path assetsOverride, Path gameDirectory,
                                      Path alkalineDirectory, BooleanSupplier cancelled) {
        String indexName = version.assetIndex();
        if (indexName == null || indexName.isBlank()) {
            return null;
        }
        List<Path> assetDirs = MinecraftInstallation.assetDirectories(assetsOverride, gameDirectory,
                alkalineDirectory, version.id());
        Path indexFile = null;
        for (Path dir : assetDirs) {
            Path candidate = dir.resolve("indexes").resolve(indexName + ".json");
            if (Files.isRegularFile(candidate)) {
                indexFile = candidate;
                break;
            }
        }
        Path cacheRoot = alkalineDirectory != null ? alkalineDirectory : MinecraftInstallation.defaultAlkalineDirectory();
        Path alkalineAssets = cacheRoot.resolve("assets");
        if (indexFile == null && !Boolean.getBoolean("alkaline.offlineAssets")
                && (cancelled == null || !cancelled.getAsBoolean())) {
            try {
                VersionData.Downloads downloads = resolveDownloads(version, DEFAULT_MANIFEST);
                if (downloads != null && downloads.assetIndex() != null) {
                    Path target = alkalineAssets.resolve("indexes").resolve(indexName + ".json");
                    downloadArtifact(downloads.assetIndex(), target, null, cancelled);
                    if (Files.isRegularFile(target)) {
                        indexFile = target;
                    }
                }
            } catch (IOException | RuntimeException failure) {
                System.err.println("Alkaline: could not fetch asset index " + indexName + " ("
                        + failure.getMessage() + ").");
            }
        }
        if (indexFile == null) {
            return null;
        }
        List<Path> objectDirs = new ArrayList<>(assetDirs.size() + 1);
        for (Path dir : assetDirs) {
            objectDirs.add(dir.resolve("objects"));
        }
        Path downloadCache = Boolean.getBoolean("alkaline.offlineAssets") ? null : alkalineAssets.resolve("objects");
        AssetIndexSource source = AssetIndexSource.open(indexFile, objectDirs, downloadCache);
        if (source != null) {
            // Prefetch sounds.json once so AudioEngine has the release's sound event table immediately.
            try {
                InputStream stream = source.open("assets/minecraft/sounds.json");
                if (stream != null) {
                    stream.close();
                }
            } catch (IOException ignored) {
                // Audio falls back gracefully when offline.
            }
        }
        return source;
    }

    static VersionData.Downloads resolveDownloads(VersionData version, String manifestUrl) throws IOException {
        if (version.downloads() != null && version.downloads().client() != null
                && version.downloads().assetIndex() != null) {
            return version.downloads();
        }
        String manifestBody = fetchText(URI.create(manifestUrl));
        Object parsedManifest = Json.parse(manifestBody, MAX_MANIFEST_JSON);
        if (!(parsedManifest instanceof Map<?, ?> manifest) || !(manifest.get("versions") instanceof List<?> versions)) {
            return version.downloads();
        }
        String versionUrl = null;
        for (Object entry : versions) {
            if (entry instanceof Map<?, ?> map && version.id().equals(map.get("id"))
                    && map.get("url") instanceof String url) {
                versionUrl = url;
                break;
            }
        }
        if (versionUrl == null) {
            return version.downloads();
        }
        Object parsedVersion = Json.parse(fetchText(URI.create(versionUrl)), MAX_MANIFEST_JSON);
        if (!(parsedVersion instanceof Map<?, ?> versionObj)) {
            return version.downloads();
        }
        VersionData.Artifact client = version.downloads() != null ? version.downloads().client() : null;
        if (client == null && versionObj.get("downloads") instanceof Map<?, ?> dl
                && dl.get("client") instanceof Map<?, ?> c) {
            client = parseArtifact(c);
        }
        VersionData.Artifact index = version.downloads() != null ? version.downloads().assetIndex() : null;
        if (index == null && versionObj.get("assetIndex") instanceof Map<?, ?> ai) {
            index = parseArtifact(ai);
        }
        return client != null || index != null ? new VersionData.Downloads(client, index) : null;
    }

    private static VersionData.Artifact parseArtifact(Map<?, ?> map) {
        if (!(map.get("url") instanceof String url) || !(map.get("sha1") instanceof String sha1)
                || !(map.get("size") instanceof Number size)) {
            return null;
        }
        return new VersionData.Artifact(url, sha1, size.longValue());
    }

    static void downloadArtifact(VersionData.Artifact artifact, Path target, IntConsumer percentProgress,
                                 BooleanSupplier cancelled) throws IOException {
        if (Files.isRegularFile(target) && artifact.sha1().equalsIgnoreCase(sha1(target))) {
            return;
        }
        Path parent = target.toAbsolutePath().getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        Path part = target.resolveSibling(target.getFileName() + ".part");
        HttpRequest request = HttpRequest.newBuilder(URI.create(artifact.url()))
                .timeout(Duration.ofMinutes(5))
                .header("User-Agent", "Alkaline")
                .GET()
                .build();
        try {
            HttpResponse<InputStream> response = http().send(request, HttpResponse.BodyHandlers.ofInputStream());
            if (response.statusCode() != 200) {
                throw new IOException(artifact.url() + " returned HTTP " + response.statusCode() + ".");
            }
            long expectedSize = artifact.size() > 0
                    ? artifact.size()
                    : response.headers().firstValueAsLong("Content-Length").orElse(-1L);
            MessageDigest md = MessageDigest.getInstance("SHA-1");
            long written = 0L;
            int lastPercent = -1;
            byte[] buf = new byte[BUFFER_SIZE];
            try (InputStream in = response.body();
                 OutputStream out = Files.newOutputStream(part)) {
                for (int read; (read = in.read(buf)) >= 0; ) {
                    if (cancelled != null && cancelled.getAsBoolean()) {
                        throw new IOException("Download cancelled.");
                    }
                    md.update(buf, 0, read);
                    out.write(buf, 0, read);
                    written += read;
                    if (percentProgress != null && expectedSize > 0) {
                        int percent = (int) Math.min(100L, (written * 100L) / expectedSize);
                        if (percent != lastPercent) {
                            lastPercent = percent;
                            percentProgress.accept(percent);
                        }
                    }
                }
            }
            String actualSha1 = HexFormat.of().formatHex(md.digest());
            if (!artifact.sha1().equalsIgnoreCase(actualSha1)) {
                Files.deleteIfExists(part);
                throw new IOException("SHA-1 mismatch for " + target.getFileName() + ": expected "
                        + artifact.sha1() + ", got " + actualSha1 + ".");
            }
            Files.move(part, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            Files.deleteIfExists(part);
            throw new IOException("Download interrupted.", interrupted);
        } catch (NoSuchAlgorithmException impossible) {
            Files.deleteIfExists(part);
            throw new IllegalStateException(impossible);
        } catch (IOException | RuntimeException failure) {
            Files.deleteIfExists(part);
            throw failure;
        }
    }

    private static String fetchText(URI uri) throws IOException {
        HttpRequest request = HttpRequest.newBuilder(uri)
                .timeout(Duration.ofSeconds(20))
                .header("User-Agent", "Alkaline")
                .GET()
                .build();
        try {
            HttpResponse<String> response = http().send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (response.statusCode() != 200) {
                throw new IOException(uri + " returned HTTP " + response.statusCode() + ".");
            }
            return response.body();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IOException("Request interrupted.", interrupted);
        }
    }

    static String sha1(Path file) throws IOException {
        try (InputStream in = Files.newInputStream(file)) {
            MessageDigest md = MessageDigest.getInstance("SHA-1");
            byte[] buf = new byte[BUFFER_SIZE];
            for (int read; (read = in.read(buf)) >= 0; ) {
                md.update(buf, 0, read);
            }
            return HexFormat.of().formatHex(md.digest());
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private static HttpClient http() {
        HttpClient client = sharedHttp;
        if (client == null) {
            synchronized (VersionAssets.class) {
                client = sharedHttp;
                if (client == null) {
                    client = HttpClient.newBuilder()
                            .connectTimeout(Duration.ofSeconds(15))
                            .followRedirects(HttpClient.Redirect.NORMAL)
                            .build();
                    sharedHttp = client;
                }
            }
        }
        return client;
    }
}
