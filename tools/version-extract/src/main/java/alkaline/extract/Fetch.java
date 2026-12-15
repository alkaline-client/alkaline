package alkaline.extract;

import alkaline.config.Json;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

/**
 * Downloads a release's client and server jars from Mojang's version manifest into the ignored cache
 * ({@code .version-cache/<id>/}), checking each file's SHA-1 against the manifest. Nothing here is committed.
 */
final class Fetch {
    private static final URI MANIFEST = URI.create("https://piston-meta.mojang.com/mc/game/version_manifest_v2.json");
    private static final int MAX_JSON = 16 * 1024 * 1024;

    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(20))
            .followRedirects(HttpClient.Redirect.NORMAL)
            .build();

    /** Fetches {@code id} into {@code cache/<id>/} and returns that directory. */
    Path fetch(String id, Path cache) throws IOException, InterruptedException {
        Path dir = cache.resolve(id);
        Files.createDirectories(dir);
        Path cachedJson = dir.resolve(id + ".json");
        if (Files.isRegularFile(cachedJson) && cachedJarsValid(dir, cachedJson)) {
            System.out.println("cached " + dir);
            return dir;
        }
        Map<String, Object> manifest = object(Json.parse(get(MANIFEST), MAX_JSON));
        String versionUrl = null;
        String versionSha1 = null;
        for (Object entry : (List<?>) manifest.get("versions")) {
            Map<String, Object> version = object(entry);
            if (id.equals(version.get("id"))) {
                versionUrl = (String) version.get("url");
                versionSha1 = (String) version.get("sha1");
            }
        }
        if (versionUrl == null) {
            throw new IOException("Mojang's manifest has no version " + id + ".");
        }
        Path versionJson = download(URI.create(versionUrl), versionSha1, cachedJson);
        Map<String, Object> version = object(Json.parse(Files.readString(versionJson), MAX_JSON));
        Map<String, Object> downloads = object(version.get("downloads"));
        for (String side : List.of("client", "server")) {
            Map<String, Object> download = object(downloads.get(side));
            download(URI.create((String) download.get("url")), (String) download.get("sha1"),
                    dir.resolve(side + ".jar"));
        }
        return dir;
    }

    private static boolean cachedJarsValid(Path dir, Path versionJson) {
        try {
            Map<String, Object> version = object(Json.parse(Files.readString(versionJson), MAX_JSON));
            Map<String, Object> downloads = object(version.get("downloads"));
            for (String side : List.of("client", "server")) {
                Map<String, Object> download = object(downloads.get(side));
                Path jar = dir.resolve(side + ".jar");
                String expected = (String) download.get("sha1");
                if (!Files.isRegularFile(jar) || expected == null || !expected.equals(sha1(jar))) {
                    return false;
                }
            }
            return true;
        } catch (IOException | RuntimeException invalid) {
            return false;
        }
    }

    private String get(URI uri) throws IOException, InterruptedException {
        HttpResponse<String> response = http.send(request(uri), HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() != 200) {
            throw new IOException(uri + " answered " + response.statusCode() + ".");
        }
        return response.body();
    }

    /** Downloads unless the file is already there with the expected SHA-1. */
    private Path download(URI uri, String sha1, Path target) throws IOException, InterruptedException {
        if (Files.isRegularFile(target) && sha1.equals(sha1(target))) {
            System.out.println("cached " + target);
            return target;
        }
        Path part = target.resolveSibling(target.getFileName() + ".part");
        HttpResponse<InputStream> response = http.send(request(uri), HttpResponse.BodyHandlers.ofInputStream());
        if (response.statusCode() != 200) {
            throw new IOException(uri + " answered " + response.statusCode() + ".");
        }
        try (InputStream in = response.body()) {
            Files.copy(in, part, StandardCopyOption.REPLACE_EXISTING);
        }
        String actual = sha1(part);
        if (!sha1.equals(actual)) {
            Files.deleteIfExists(part);
            throw new IOException(uri + " has SHA-1 " + actual + ", the manifest says " + sha1 + ".");
        }
        Files.move(part, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        System.out.println("fetched " + target);
        return target;
    }

    private static HttpRequest request(URI uri) {
        return HttpRequest.newBuilder(uri).timeout(Duration.ofMinutes(5)).header("User-Agent", "alkaline-version-data")
                .GET().build();
    }

    static String sha1(Path file) throws IOException {
        try (InputStream in = new DigestInputStream(Files.newInputStream(file), MessageDigest.getInstance("SHA-1"))) {
            in.transferTo(java.io.OutputStream.nullOutputStream());
            return HexFormat.of().formatHex(((DigestInputStream) in).getMessageDigest().digest());
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException(exception);
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> object(Object value) {
        return (Map<String, Object>) value;
    }
}
