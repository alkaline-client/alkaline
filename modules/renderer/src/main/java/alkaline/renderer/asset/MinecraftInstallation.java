package alkaline.renderer.asset;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.zip.ZipFile;

/** Finds the player's own vanilla 1.8.9 client jar in launcher or classpath locations. */
public final class MinecraftInstallation {
    public static final String VERSION = "1.8.9";

    private MinecraftInstallation() {
    }

    /**
     * Honors {@code ALKALINE_MINECRAFT_JAR}, then {@code alkaline.minecraftJar}, then any vanilla 1.8.9 client jar
     * already on the classpath, and finally the standard launcher directory.
     */
    public static Optional<Path> locateClientJar() {
        return locateClientJar((Path) null);
    }

    /**
     * Variant of {@link #locateClientJar()} that also searches {@code gameDirectory/versions/1.8.9/1.8.9.jar}
     * before falling back to the default {@code .minecraft} directory.
     */
    public static Optional<Path> locateClientJar(Path gameDirectory) {
        String override = System.getenv("ALKALINE_MINECRAFT_JAR");
        if (override == null || override.isBlank()) {
            override = System.getProperty("alkaline.minecraftJar");
        }
        if (override != null && !override.isBlank()) {
            Path jar = Path.of(override);
            return Files.isRegularFile(jar) ? Optional.of(jar) : Optional.empty();
        }
        Optional<Path> onClasspath = locateClientJarInClasspath(System.getProperty("java.class.path", ""));
        if (onClasspath.isPresent()) {
            return onClasspath;
        }
        return locateClientJar(VERSION, gameDirectory);
    }

    /**
     * Scans a JVM classpath string for a jar containing vanilla 1.8.9 client assets (such as Prism Launcher's
     * mainJar or an Official/PCL2/HMCL version jar).
     */
    public static Optional<Path> locateClientJarInClasspath(String classPath) {
        if (classPath == null || classPath.isBlank()) {
            return Optional.empty();
        }
        List<Path> prioritized = new ArrayList<>();
        List<Path> rest = new ArrayList<>();
        for (String entry : classPath.split(File.pathSeparator)) {
            if (entry.isBlank()) {
                continue;
            }
            Path path = Path.of(entry);
            String lowerName = path.getFileName() == null ? "" : path.getFileName().toString().toLowerCase(Locale.ROOT);
            if (!lowerName.endsWith(".jar") || !Files.isRegularFile(path)) {
                continue;
            }
            if (lowerName.contains("minecraft") || lowerName.contains("1.8.9") || lowerName.contains("alkaline")) {
                prioritized.add(path);
            } else {
                rest.add(path);
            }
        }
        for (Path candidate : prioritized) {
            if (isVanilla189ClientJar(candidate)) {
                return Optional.of(candidate);
            }
        }
        for (Path candidate : rest) {
            if (isVanilla189ClientJar(candidate)) {
                return Optional.of(candidate);
            }
        }
        return Optional.empty();
    }

    private static boolean isVanilla189ClientJar(Path jar) {
        try (ZipFile zip = new ZipFile(jar.toFile())) {
            return zip.getEntry("assets/minecraft/textures/blocks/stone.png") != null
                    && zip.getEntry("assets/minecraft/models/block/cube.json") != null;
        } catch (IOException ignored) {
            return false;
        }
    }

    /**
     * Locates the vanilla client jar for {@code version} (for example {@code "1.8.9"} or {@code "26.3"}).
     */
    public static Optional<Path> locateClientJar(String version) {
        return locateClientJar(version, null);
    }

    /**
     * Locates the vanilla client jar for {@code version} (for example {@code "1.8.9"}, {@code "26.3"}, or
     * {@code "26.4"}). Checks env/property overrides, {@code gameDirectory} (Official, HMCL, PCL2, and Prism/MultiMC
     * layouts), the default launcher directory, Alkaline's version cache, and {@code .version-cache/<version>/client.jar}.
     */
    public static Optional<Path> locateClientJar(String version, Path gameDirectory) {
        return locateClientJar(version, gameDirectory, null);
    }

    /** Variant of {@link #locateClientJar(String, Path)} that also checks {@code alkalineDirectory/versions/}. */
    public static Optional<Path> locateClientJar(String version, Path gameDirectory, Path alkalineDirectory) {
        String envKey = "ALKALINE_MINECRAFT_" + version.replace('.', '_').replace('-', '_').toUpperCase(Locale.ROOT)
                + "_JAR";
        String override = System.getenv(envKey);
        if (override == null || override.isBlank()) {
            override = System.getProperty("alkaline.minecraftJar." + version);
        }
        if (override != null && !override.isBlank()) {
            Path jar = Path.of(override);
            return Files.isRegularFile(jar) ? Optional.of(jar) : Optional.empty();
        }
        if (gameDirectory != null) {
            Path instanceJar = gameDirectory.resolve("versions").resolve(version).resolve(version + ".jar");
            if (Files.isRegularFile(instanceJar)) {
                return Optional.of(instanceJar);
            }
            Optional<Path> prismJar = locatePrismClientJar(gameDirectory, version);
            if (prismJar.isPresent()) {
                return prismJar;
            }
        }
        Path launcher = gameDirectory().resolve("versions").resolve(version).resolve(version + ".jar");
        if (Files.isRegularFile(launcher)) {
            return Optional.of(launcher);
        }
        if (alkalineDirectory != null) {
            Path own = alkalineDirectory.resolve("versions").resolve(version).resolve(version + ".jar");
            if (Files.isRegularFile(own)) {
                return Optional.of(own);
            }
        }
        Path defaultOwn = defaultAlkalineDirectory().resolve("versions").resolve(version).resolve(version + ".jar");
        if (Files.isRegularFile(defaultOwn)) {
            return Optional.of(defaultOwn);
        }
        Path cached = Path.of(".version-cache", version, "client.jar");
        if (Files.isRegularFile(cached)) {
            return Optional.of(cached);
        }
        return Optional.empty();
    }

    /** Prism / MultiMC / PolyMC store vanilla client jars under shared {@code libraries/com/mojang/minecraft/}. */
    private static Optional<Path> locatePrismClientJar(Path gameDirectory, String version) {
        String fileName = "minecraft-" + version + "-client.jar";
        Path direct = gameDirectory.resolve("libraries").resolve("com").resolve("mojang")
                .resolve("minecraft").resolve(version).resolve(fileName);
        if (Files.isRegularFile(direct)) {
            return Optional.of(direct);
        }
        Path root = prismLauncherRoot(gameDirectory);
        if (root != null) {
            Path shared = root.resolve("libraries").resolve("com").resolve("mojang")
                    .resolve("minecraft").resolve(version).resolve(fileName);
            if (Files.isRegularFile(shared)) {
                return Optional.of(shared);
            }
        }
        return Optional.empty();
    }

    private static Path prismLauncherRoot(Path gameDirectory) {
        Path abs = gameDirectory.toAbsolutePath().normalize();
        Path instanceDir = abs.getParent();
        Path instancesDir = instanceDir != null ? instanceDir.getParent() : null;
        return instancesDir != null ? instancesDir.getParent() : null;
    }

    /** Candidate launcher and Alkaline {@code assets/} directories in priority order, deduplicated. */
    public static List<Path> assetDirectories(Path assetsOverride, Path gameDirectory, Path alkalineDirectory,
                                              String version) {
        Set<Path> dirs = new LinkedHashSet<>();
        if (assetsOverride != null) {
            dirs.add(assetsOverride.toAbsolutePath().normalize());
        }
        if (gameDirectory != null) {
            dirs.add(gameDirectory.resolve("assets").toAbsolutePath().normalize());
            Path prismRoot = prismLauncherRoot(gameDirectory);
            if (prismRoot != null) {
                dirs.add(prismRoot.resolve("assets").toAbsolutePath().normalize());
            }
        }
        dirs.add(gameDirectory().resolve("assets").toAbsolutePath().normalize());
        if (alkalineDirectory != null) {
            dirs.add(alkalineDirectory.resolve("assets").toAbsolutePath().normalize());
        }
        dirs.add(defaultAlkalineDirectory().resolve("assets").toAbsolutePath().normalize());
        if (version != null && !version.isBlank()) {
            dirs.add(Path.of(".version-cache", version, "assets").toAbsolutePath().normalize());
        }
        return List.copyOf(dirs);
    }

    public static Path defaultAlkalineDirectory() {
        return Path.of(System.getProperty("user.home", "."), ".alkaline");
    }

    public static Path gameDirectory() {
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        String home = System.getProperty("user.home", ".");
        if (os.contains("win")) {
            String appData = System.getenv("APPDATA");
            return Path.of(appData != null ? appData : home, ".minecraft");
        }
        if (os.contains("mac")) {
            return Path.of(home, "Library", "Application Support", "minecraft");
        }
        return Path.of(home, ".minecraft");
    }
}
