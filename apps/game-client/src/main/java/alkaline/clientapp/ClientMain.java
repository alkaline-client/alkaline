package alkaline.clientapp;

import alkaline.client.settings.ClientSettings;
import alkaline.config.ConfigStore;
import alkaline.platform.sdl.SdlWindow;
import alkaline.renderer.vulkan.resource.VulkanRenderer;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/** Launches the visible Alkaline 1.8.9 client: title screen over a Vulkan menu background. */
public final class ClientMain {
    private static final int INITIAL_WIDTH = 1_280;
    private static final int INITIAL_HEIGHT = 760;

    private ClientMain() {
    }

    private static volatile List<String> launchArguments;

    public static void main(String[] args) {
        launchArguments = List.of(args);
        LaunchOptions options;
        try {
            options = LaunchOptions.parse(args);
        } catch (IllegalArgumentException invalid) {
            System.err.println(invalid.getMessage());
            System.err.println(LaunchOptions.USAGE);
            System.exit(2);
            return;
        }
        // Settings load before the renderer so startup-only values (validation, present mode) apply.
        ConfigStore config = new ConfigStore(ClientSettings.SCHEMA, options.settingsFile());
        config.load().issues().forEach(issue -> System.err.println("Settings: " + issue));
        boolean restart = false;
        try (config;
             SdlWindow window = SdlWindow.openVisible("Alkaline 1.8.9", options.width(), options.height(),
                     SdlWindow.WindowSystem.valueOf(config.snapshot().get(ClientSettings.WINDOW_SYSTEM).name()));
             VulkanRenderer renderer = new VulkanRenderer(window,
                     ClientApp.presentMode(config.snapshot().get(ClientSettings.VIDEO_VSYNC), window.xwayland()),
                     config.snapshot().get(ClientSettings.DEVELOPER_VALIDATION),
                     options.settingsFile().toAbsolutePath().resolveSibling("pipeline-cache.bin"));
             ClientApp app = new ClientApp(window, renderer, options, config)) {
            System.out.println("Alkaline 1.8.9 client on " + window.videoDriver() + " / SDL " + window.runtimeVersion()
                    + (renderer.gpuInfo() != null ? " / " + renderer.gpuInfo().deviceName() + " [" + renderer.gpuInfo().deviceType() + "]" : "")
                    + (renderer.hostImageCopy() ? "; textures upload by Vulkan 1.4 host image copy" : ""));
            app.run();
            restart = app.restartRequested();
        } catch (IOException failure) {
            System.err.println("Saving settings failed: " + failure.getMessage());
        } catch (RuntimeException | LinkageError failure) {
            System.err.println("Alkaline client failed: " + failure.getMessage());
            failure.printStackTrace(System.err);
            System.exit(1);
        }
        if (restart) {
            relaunch();
        }
    }

    /**
     * The command that relaunches this client: the running JVM, its input arguments and class path, this main
     * class, and the original program arguments. Empty when the class path is unavailable (for example, when
     * launched from a module image), in which case the menu offers only Quit.
     */
    static Optional<List<String>> relaunchCommand() {
        String classPath = System.getProperty("java.class.path", "");
        Path javaLauncher = Path.of(System.getProperty("java.home"), "bin",
                System.getProperty("os.name", "").startsWith("Windows") ? "java.exe" : "java");
        if (classPath.isEmpty() || !javaLauncher.toFile().canExecute() || launchArguments == null) {
            return Optional.empty();
        }
        List<String> command = new ArrayList<>();
        command.add(javaLauncher.toString());
        command.addAll(java.lang.management.ManagementFactory.getRuntimeMXBean().getInputArguments());
        command.add("-cp");
        command.add(classPath);
        command.add(ClientMain.class.getName());
        command.addAll(launchArguments);
        return Optional.of(command);
    }

    /** Starts a fresh client after this one has released the window, GPU, and settings file. */
    private static void relaunch() {
        Optional<List<String>> command = relaunchCommand();
        if (command.isEmpty()) {
            System.err.println("Restart unavailable: the platform does not report this process's command line.");
            return;
        }
        try {
            new ProcessBuilder(command.get()).inheritIO().start();
            System.out.println("Restarting Alkaline.");
        } catch (IOException failure) {
            System.err.println("Restart failed: " + failure.getMessage());
        }
    }

    /** Command-line switches; accepts Alkaline flags and standard Minecraft launcher options. */
    record LaunchOptions(
            Path settingsFile,
            Path screenshot,
            int screenshotDelayMillis,
            String page,
            String inputScript,
            boolean stats,
            String join,
            Path world,
            Path gameDirectory,
            Path assetsDirectory,
            String assetIndex,
            String username,
            String uuid,
            String accessToken,
            String userType,
            int width,
            int height) {
        static final String USAGE = "Usage: game-client [--settings <file>] [--screenshot <png> [--after-ms <n>]] [--page title|singleplayer|multiplayer|settings]"
                + " [--input-script <ms>:click|move|resize:<x>,<y>;<ms>:key:<name>;...] [--stats] [--join <host[:port]>] [--world <save folder>]"
                + " [--gameDir <dir>] [--assetsDir <dir>] [--assetIndex <id>] [--username <name>] [--uuid <uuid>] [--accessToken <token>] [--userType <type>]"
                + " [--width <px>] [--height <px>]";

        static LaunchOptions parse(String[] args) {
            Path settings = Path.of(System.getProperty("user.home"), ".alkaline", "legacy", "settings.json");
            Path screenshot = null;
            int delay = 3000;
            String page = "title";
            String inputScript = "";
            boolean stats = false;
            String join = null;
            Path world = null;
            Path gameDirectory = null;
            Path assetsDirectory = null;
            String assetIndex = null;
            String username = null;
            String uuid = null;
            String accessToken = null;
            String userType = null;
            int width = INITIAL_WIDTH;
            int height = INITIAL_HEIGHT;
            String quickPlayMultiplayer = null;
            String quickPlaySingleplayer = null;
            String serverHost = null;
            String serverPort = null;
            for (int index = 0; index < args.length; index++) {
                String argument = args[index];
                switch (argument) {
                    case "--settings" -> settings = Path.of(value(args, ++index, argument));
                    case "--screenshot" -> screenshot = Path.of(value(args, ++index, argument));
                    case "--after-ms" -> {
                        try {
                            delay = Integer.parseInt(value(args, ++index, argument));
                        } catch (NumberFormatException invalid) {
                            throw new IllegalArgumentException("--after-ms needs an integer.");
                        }
                        if (delay < 0) {
                            throw new IllegalArgumentException("--after-ms must not be negative.");
                        }
                    }
                    case "--page" -> page = value(args, ++index, argument);
                    case "--input-script" -> inputScript = value(args, ++index, argument);
                    case "--stats" -> stats = true;
                    case "--join" -> join = value(args, ++index, argument);
                    case "--world" -> world = Path.of(value(args, ++index, argument)).toAbsolutePath();
                    case "--gameDir" -> gameDirectory = Path.of(value(args, ++index, argument)).toAbsolutePath();
                    case "--assetsDir" -> assetsDirectory = Path.of(value(args, ++index, argument)).toAbsolutePath();
                    case "--assetIndex" -> assetIndex = value(args, ++index, argument);
                    case "--username" -> username = value(args, ++index, argument);
                    case "--uuid" -> uuid = value(args, ++index, argument);
                    case "--accessToken" -> accessToken = value(args, ++index, argument);
                    case "--userType" -> userType = value(args, ++index, argument);
                    case "--width" -> width = positiveInt(value(args, ++index, argument), argument);
                    case "--height" -> height = positiveInt(value(args, ++index, argument), argument);
                    case "--quickPlayMultiplayer" -> quickPlayMultiplayer = value(args, ++index, argument);
                    case "--quickPlaySingleplayer" -> quickPlaySingleplayer = value(args, ++index, argument);
                    case "--server" -> serverHost = value(args, ++index, argument);
                    case "--port" -> serverPort = value(args, ++index, argument);
                    // Standard Minecraft launcher flags accepted so Prism, PCL2, HMCL, and Official launch cleanly.
                    case "--version", "--versionType", "--userProperties", "--clientId", "--xuid",
                         "--quickPlayPath", "--quickPlayRealms", "--tweakClass",
                         "--proxyHost", "--proxyPort", "--proxyUser", "--proxyPass",
                         "--resourcePackDir", "--gameAssets" -> value(args, ++index, argument);
                    case "--demo", "--fullscreen", "--disableMultiplayer", "--disableChat" -> {
                    }
                    default -> throw new IllegalArgumentException("Unknown argument " + argument);
                }
            }
            if (join == null || join.isBlank()) {
                if (quickPlayMultiplayer != null && !quickPlayMultiplayer.isBlank()) {
                    join = quickPlayMultiplayer.strip();
                } else if (serverHost != null && !serverHost.isBlank()) {
                    String host = serverHost.strip();
                    String port = serverPort == null ? "" : serverPort.strip();
                    join = port.isEmpty() ? host : host + ":" + port;
                }
            }
            if (world == null && quickPlaySingleplayer != null && !quickPlaySingleplayer.isBlank()) {
                Path raw = Path.of(quickPlaySingleplayer.strip());
                if (raw.isAbsolute()) {
                    world = raw;
                } else {
                    Path baseGameDir = gameDirectory != null
                            ? gameDirectory
                            : alkaline.renderer.asset.MinecraftInstallation.gameDirectory();
                    world = baseGameDir.resolve("saves").resolve(raw).toAbsolutePath();
                }
            }
            return new LaunchOptions(
                    settings, screenshot, delay, page, inputScript, stats, join, world,
                    gameDirectory, assetsDirectory, assetIndex, username, uuid, accessToken, userType,
                    width, height);
        }

        private static int positiveInt(String raw, String flag) {
            int parsed;
            try {
                parsed = Integer.parseInt(raw);
            } catch (NumberFormatException invalid) {
                throw new IllegalArgumentException(flag + " needs an integer.");
            }
            if (parsed <= 0) {
                throw new IllegalArgumentException(flag + " must be positive.");
            }
            return parsed;
        }

        private static String value(String[] args, int index, String flag) {
            if (index >= args.length) {
                throw new IllegalArgumentException(flag + " needs a value.");
            }
            return args[index];
        }
    }
}
