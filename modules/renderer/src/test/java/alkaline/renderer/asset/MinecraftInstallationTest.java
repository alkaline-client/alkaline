package alkaline.renderer.asset;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class MinecraftInstallationTest {
    @Test
    void locatesVanillaJarInClasspath(@TempDir Path tempDir) throws IOException {
        Path dummyJar = tempDir.resolve("dummy-library.jar");
        try (ZipOutputStream out = new ZipOutputStream(Files.newOutputStream(dummyJar))) {
            out.putNextEntry(new ZipEntry("META-INF/MANIFEST.MF"));
            out.write("Manifest-Version: 1.0\n".getBytes(StandardCharsets.UTF_8));
            out.closeEntry();
        }
        Path vanillaJar = tempDir.resolve("minecraft-1.8.9-client.jar");
        try (ZipOutputStream out = new ZipOutputStream(Files.newOutputStream(vanillaJar))) {
            out.putNextEntry(new ZipEntry("assets/minecraft/textures/blocks/stone.png"));
            out.write(new byte[] {1, 2, 3});
            out.closeEntry();
            out.putNextEntry(new ZipEntry("assets/minecraft/models/block/cube.json"));
            out.write("{}".getBytes(StandardCharsets.UTF_8));
            out.closeEntry();
        }
        String classPath = dummyJar + File.pathSeparator + vanillaJar;
        Optional<Path> found = MinecraftInstallation.locateClientJarInClasspath(classPath);
        assertEquals(Optional.of(vanillaJar), found);
    }

    @Test
    void opensHashedAssetIndexFromAssetsDirectory(@TempDir Path tempDir) throws IOException {
        Path assetsDir = tempDir.resolve("assets");
        Path indexesDir = assetsDir.resolve("indexes");
        Path objectDir = assetsDir.resolve("objects").resolve("ab");
        Files.createDirectories(indexesDir);
        Files.createDirectories(objectDir);
        byte[] payload = "hello".getBytes(StandardCharsets.UTF_8);
        Files.write(objectDir.resolve("abcdef123456"), payload);
        Files.writeString(
                indexesDir.resolve("1.8.json"),
                "{\"objects\":{\"minecraft/sounds.json\":{\"hash\":\"abcdef123456\",\"size\":5}}}",
                StandardCharsets.UTF_8);

        assertFalse(AssetIndexSource.hasIndex(assetsDir, "nonexistent"));
        assertTrue(AssetIndexSource.hasIndex(assetsDir, "1.8"));

        AssetIndexSource source = AssetIndexSource.openAssetsDirectory(assetsDir, "1.8");
        assertNotNull(source);
        try (InputStream stream = source.open("assets/minecraft/sounds.json")) {
            assertNotNull(stream);
            assertArrayEquals(payload, stream.readAllBytes());
        }
    }

    @Test
    void locatesPrismAndAlkalineCachedClientJars(@TempDir Path tempDir) throws IOException {
        Path prismRoot = tempDir.resolve("PrismLauncher");
        Path instanceGameDir = prismRoot.resolve("instances").resolve("Alkaline").resolve(".minecraft");
        Files.createDirectories(instanceGameDir);
        Path prismJar = prismRoot.resolve("libraries").resolve("com").resolve("mojang")
                .resolve("minecraft").resolve("99.1").resolve("minecraft-99.1-client.jar");
        Files.createDirectories(prismJar.getParent());
        Files.write(prismJar, new byte[] {1, 2});

        assertEquals(Optional.of(prismJar),
                MinecraftInstallation.locateClientJar("99.1", instanceGameDir, tempDir.resolve("alkaline")));

        Path alkalineDir = tempDir.resolve("alkaline");
        Path cachedJar = alkalineDir.resolve("versions").resolve("99.2").resolve("99.2.jar");
        Files.createDirectories(cachedJar.getParent());
        Files.write(cachedJar, new byte[] {3, 4});
        assertEquals(Optional.of(cachedJar),
                MinecraftInstallation.locateClientJar("99.2", instanceGameDir, alkalineDir));

        var dirs = MinecraftInstallation.assetDirectories(null, instanceGameDir, alkalineDir, "99.1");
        assertTrue(dirs.contains(prismRoot.resolve("assets").toAbsolutePath().normalize()));
        assertTrue(dirs.contains(alkalineDir.resolve("assets").toAbsolutePath().normalize()));
    }

    @Test
    void lazilyFetchesAndVerifiesMissingAssetObject(@TempDir Path tempDir) throws Exception {
        byte[] soundBytes = "OggS-mock-sound-payload".getBytes(StandardCharsets.UTF_8);
        String sha1 = java.util.HexFormat.of().formatHex(
                java.security.MessageDigest.getInstance("SHA-1").digest(soundBytes));
        String prefix = sha1.substring(0, 2);

        com.sun.net.httpserver.HttpServer server = com.sun.net.httpserver.HttpServer.create(
                new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        int[] hits = {0};
        server.createContext("/" + prefix + "/" + sha1, exchange -> {
            hits[0]++;
            exchange.sendResponseHeaders(200, soundBytes.length);
            exchange.getResponseBody().write(soundBytes);
            exchange.close();
        });
        server.start();
        try {
            Path indexFile = tempDir.resolve("indexes").resolve("36.json");
            Files.createDirectories(indexFile.getParent());
            Files.writeString(indexFile,
                    "{\"objects\":{\"minecraft/sounds/custom.ogg\":{\"hash\":\"" + sha1 + "\",\"size\":"
                            + soundBytes.length + "}}}",
                    StandardCharsets.UTF_8);
            Path cacheObjects = tempDir.resolve("cache-objects");
            String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort() + "/";
            AssetIndexSource source = AssetIndexSource.open(indexFile, java.util.List.of(), cacheObjects, baseUrl);
            assertNotNull(source);

            try (InputStream first = source.open("assets/minecraft/sounds/custom.ogg")) {
                assertNotNull(first);
                assertArrayEquals(soundBytes, first.readAllBytes());
            }
            assertEquals(1, hits[0]);
            assertTrue(Files.isRegularFile(cacheObjects.resolve(prefix).resolve(sha1)));

            // Second read must hit local cache without another HTTP request.
            try (InputStream second = source.open("assets/minecraft/sounds/custom.ogg")) {
                assertNotNull(second);
                assertArrayEquals(soundBytes, second.readAllBytes());
            }
            assertEquals(1, hits[0]);
        } finally {
            server.stop(0);
        }
    }
}
