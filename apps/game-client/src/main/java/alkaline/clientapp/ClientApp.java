package alkaline.clientapp;

import alkaline.client.ClientServices;
import alkaline.client.hardware.AdaptiveTuner;
import alkaline.client.hardware.HardwareProfile;
import alkaline.client.hardware.HardwareSpec;
import alkaline.client.hardware.HardwareTuning;
import alkaline.client.settings.ClientSettings;
import alkaline.client.settings.GuiScale;
import alkaline.config.ConfigSnapshot;
import alkaline.config.ConfigStore;
import alkaline.platform.sdl.SdlWindow;
import alkaline.renderer.asset.AssetIndexSource;
import alkaline.renderer.asset.AssetSource;
import alkaline.renderer.world.BlockPalette;
import alkaline.renderer.asset.MinecraftInstallation;
import alkaline.renderer.asset.ZipAssetSource;
import alkaline.renderer.image.RgbaImage;
import alkaline.renderer.vulkan.GpuInfo;
import alkaline.renderer.vulkan.background.BluePlanetBackground;
import alkaline.renderer.vulkan.background.FluidBackground;
import alkaline.renderer.vulkan.background.MenuBackground;
import alkaline.renderer.vulkan.background.OverworldBackground;
import alkaline.renderer.vulkan.background.PanoramaBackground;
import alkaline.renderer.vulkan.background.PanoramaSettings;
import alkaline.renderer.vulkan.ui.ComposeLayerHost;
import alkaline.renderer.vulkan.ui.MenuCompositor;
import alkaline.ui.menu.MenuActions;
import alkaline.ui.menu.MenuController;
import alkaline.ui.theme.AlkalineThemes;
import alkaline.ui.theme.ThemePalette;
import alkaline.renderer.vulkan.resource.PresentMode;
import alkaline.renderer.vulkan.resource.VulkanFrame;
import alkaline.renderer.vulkan.resource.VulkanRenderer;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import javax.imageio.ImageIO;
import org.lwjgl.sdl.SDL_Event;
import org.lwjgl.system.MemoryStack;

import org.lwjgl.sdl.SDLEvents;
import org.lwjgl.sdl.SDLKeycode;
import org.lwjgl.sdl.SDLMisc;
import org.lwjgl.sdl.SDLMouse;
import org.lwjgl.sdl.SDLVideo;

import static org.lwjgl.sdl.SDLEvents.SDL_EVENT_QUIT;
import static org.lwjgl.sdl.SDLEvents.SDL_EVENT_WINDOW_CLOSE_REQUESTED;
import static org.lwjgl.sdl.SDLEvents.SDL_PollEvent;

/** Owns the client's main loop: SDL events, the 20 Hz tick clock, and frame recording. */
final class ClientApp implements AutoCloseable {
    private static final long TICK_NANOS = 50_000_000L;
    /** Ticks owed after a stall beyond which the rest are dropped (vanilla's Timer runs at most ten a frame). */
    private static final int MAX_TICK_BACKLOG = 10;
    /** Main loop interval, smoothed over about eight frames; sizes how many owed ticks one frame may run. */
    private long smoothedLoopNanos;
    private long lastLoopNanos;
    /** Upper bound on the pre-input GPU wait, so events keep flowing if the GPU or compositor stalls. */
    private static final long SLOT_WAIT_NANOS = 50_000_000L;

    private final SdlWindow window;
    private final VulkanRenderer renderer;
    private final ClientMain.LaunchOptions options;
    private final Path minecraftDirectory;
    private final Path alkalineDirectory;
    private final ConfigStore config;
    /** The loading screen stays at least this long once visible, so a fast start reads as intent, not a flash. */
    private static final long MIN_LOADING_NANOS = 600_000_000L;
    private long loadingShownNanos;

    /** Opened off the render thread so the loading screen keeps animating while the jar is indexed. */
    private final java.util.concurrent.CompletableFuture<AssetSource> assetLoad;
    /** Block models compiled from the assets on the loader thread; null unless Overworld menu background is active. */
    private java.util.concurrent.CompletableFuture<BlockPalette> paletteLoad;
    /** The Overworld background's textures, prepared after the palette when that background is chosen. */
    private java.util.concurrent.CompletableFuture<PreparedWorld> worldLoad;
    /** Written on the render thread; volatile so the join thread prepares world textures for the current pair. */
    private volatile AssetSource assets;
    /** The vanilla jar; {@link #assets} layers the selected resource packs over it. */
    private volatile AssetSource vanillaAssets;
    private volatile BlockPalette palette;
    private final java.util.List<alkaline.renderer.asset.ResourcePacks.Folder> packFolders;
    /** The pack selection the startup assets were layered from. */
    private final String startupPacks;
    /** Bumped per Apply, so only the latest reload swaps in. */
    private final java.util.concurrent.atomic.AtomicInteger packReload = new java.util.concurrent.atomic.AtomicInteger();
    /** The player's pack selection as last applied; a server pack layers over it. Render thread. */
    private String appliedPacks;
    private final ServerPacks serverPacks;
    /** The current server's accepted pack, above the player's own; null when none. Render thread. */
    private Path serverPack;
    /** Bumped when a server pack is offered or the player leaves, so older downloads stop and are ignored. */
    private final java.util.concurrent.atomic.AtomicInteger serverPackRound = new java.util.concurrent.atomic.AtomicInteger();
    private MenuBackground background;
    private boolean loaded;
    private float mouseX;
    private float mouseY;
    private PanoramaSettings panoramaSettings = PanoramaSettings.vanilla();
    private ConfigSnapshot appliedSettings;
    private final MenuController menu;
    private final ComposeLayerHost ui;
    /** Plugin jars from the plugin folder beside the settings; see {@link alkaline.ui.plugins.PluginHost}. */
    private final alkaline.ui.plugins.PluginHost plugins;
    /** The game as plugins see it. */
    private final PluginGame pluginGame;
    private final alkaline.music.MusicPlayer music;
    private final alkaline.ui.music.MusicController musicUi;
    private final MenuCompositor compositor;
    private volatile boolean running = true;
    private float uiDensity;
    private float scaleX = 1f;
    private float scaleY = 1f;
    private long frames;
    private final FrameStats stats;
    /** GPU section ids for --stats: the compositor's blur, the scene under the UI, and the UI layer. */
    private int gpuBlur;
    private int gpuBackdrop;
    private int gpuUi;
    /** For --stats benchmarks: {@code -Dalkaline.stats.turnDegreesPerSecond} turns the player steadily, as mouse look does. */
    private static final float BENCHMARK_TURN = Float.parseFloat(System.getProperty("alkaline.stats.turnDegreesPerSecond", "0"));
    private long lastTurnNanos;
    private final java.util.ArrayDeque<ScriptedClick> script = new java.util.ArrayDeque<>();
    private final long startNanos = System.nanoTime();
    private boolean captureRequested;
    private final boolean canRestart = ClientMain.relaunchCommand().isPresent();
    private volatile boolean restartRequested;
    private long lastFrameNanos;
    private final ClientServices services;
    /** Work the UI thread hands to the main thread, for SDL calls that must run there. */
    private final java.util.concurrent.ConcurrentLinkedQueue<Runnable> mainThreadTasks =
            new java.util.concurrent.ConcurrentLinkedQueue<>();
    private final float[] surfaceLinear = new float[3];
    private ClientSettings.Theme surfaceTheme;
    private FluidBackground.Look fluidLook;
    private ClientSettings.Theme fluidLookTheme;
    /** The multiplayer game in progress (render thread; plugins read it from the UI thread), or null in the menus. */
    private volatile PlaySession play;
    /**
     * A 26.3+ server joined as a preview (chat and the HUD over the menu background, no world), or null. Never
     * set together with {@link #play}. Render thread.
     */
    private volatile ModernPlay modern;
    private ModernHudBridge modernHud;
    private volatile AssetSource modernVanillaAssets;
    private volatile AssetSource modernAssets;
    private ModernItemCatalog modernCatalog;
    private final java.util.Map<java.util.UUID, Path> modernServerPacks = new java.util.LinkedHashMap<>();
    private final java.util.concurrent.atomic.AtomicInteger modernPackReload = new java.util.concurrent.atomic.AtomicInteger();
    /** Whether {@link #play} or {@link #modern} is set, for the pack reload thread: a game view needs world textures. */
    private volatile boolean inGame;
    /** The menu background, kept while a game view replaces it. */
    private MenuBackground menuBackground;
    /**
     * Whether the game view is on screen. After login the menu background stays up (under the joining card) while
     * the world streams in and draws, unseen, behind it; once it is ready the compositor cross-fades to it
     * ({@link #revealWorld}).
     */
    private boolean worldShown;
    private long loggedInNanos;
    /** Bumped to abandon a connection attempt the player cancelled. */
    private final java.util.concurrent.atomic.AtomicInteger joinAttempt = new java.util.concurrent.atomic.AtomicInteger();
    private boolean mouseCaptured;
    /** Keys and mouse buttons held, from events (so scripted input drives the game like real input). */
    private final boolean[] heldKeys = new boolean[512];
    private final boolean[] heldButtons = new boolean[8];
    /** Module settings by profile (the HUD's placements among them). */
    private final alkaline.config.ProfileStore profiles;
    private final Skins skins;
    private final alkaline.client.hud.FrameRateMeter fps = new alkaline.client.hud.FrameRateMeter();
    /** Click times for the CPS readouts (milliseconds), left and right. */
    private final java.util.ArrayDeque<Long> leftClicks = new java.util.ArrayDeque<>();
    private final java.util.ArrayDeque<Long> rightClicks = new java.util.ArrayDeque<>();
    private ChatText chatText;
    private HudBridge hudBridge;
    private alkaline.ui.hud.HudSprites legacyHudSprites;
    /** Item models, meshes and icons for the world and the HUD; render-thread state. */
    private ItemCatalog itemCatalog;
    /** The enchantment glint over item icons, drawn over the UI layer (null until the assets load). */
    private HudGlint hudGlint;
    private alkaline.ui.hud.HudFrame publishedHud;
    private volatile String joinedAddress = "";
    private boolean textInput;
    private boolean fullscreen;
    /**
     * The window is minimized, hidden or occluded: nothing is drawn, only ticks run. Presenting to a hidden Wayland
     * window under FIFO blocked for about a second per frame, which would also starve the 20 Hz game tick.
     */
    private boolean windowHidden;
    private boolean windowFocused = true;
    /** The window's display refresh rate in whole Hz, 0 when SDL cannot tell, and exactly. */
    private int displayRate;
    private float displayHz;
    private final VsyncPacer pacer = new VsyncPacer();
    /** Sound output; its own threads open the device and decode, so nothing here waits on audio. */
    private final alkaline.audio.AudioEngine audio = alkaline.audio.AudioEngine.start();
    /** Input sampling time by present id (ring), to measure input to screen with --stats. */
    private final long[] inputNanos = new long[64];
    private long measuredPresent;
    private final AdaptiveTuner hardwareTuner;
    private String lastHardwareStatus = "";

    ClientApp(SdlWindow window, VulkanRenderer renderer, ClientMain.LaunchOptions options, ConfigStore config) {
        this.window = Objects.requireNonNull(window, "window");
        this.renderer = Objects.requireNonNull(renderer, "renderer");
        this.options = Objects.requireNonNull(options, "options");
        this.minecraftDirectory = options.gameDirectory() != null
                ? options.gameDirectory()
                : MinecraftInstallation.gameDirectory();
        this.alkalineDirectory = options.settingsFile().toAbsolutePath().getParent();
        this.stats = new FrameStats(options.stats());
        this.config = Objects.requireNonNull(config, "config");
        packFolders = java.util.List.of(
                new alkaline.renderer.asset.ResourcePacks.Folder("alkaline", alkalineDirectory.resolve("resourcepacks")),
                new alkaline.renderer.asset.ResourcePacks.Folder("minecraft",
                        minecraftDirectory.resolve("resourcepacks")));
        String selection = config.snapshot().get(ClientSettings.RESOURCE_PACKS);
        startupPacks = selection;
        appliedPacks = selection;
        serverPacks = new ServerPacks(alkalineDirectory.resolve("server-resource-packs"));
        assetLoad = java.util.concurrent.CompletableFuture.supplyAsync(() -> {
            vanillaAssets = openVanillaAssets(options, minecraftDirectory, alkalineDirectory);
            return vanillaAssets == null ? null : alkaline.renderer.asset.ResourcePacks.layer(selected(selection),
                    vanillaAssets);
        }, runnable -> {
            Thread thread = new Thread(runnable, "alkaline-asset-load");
            thread.setDaemon(true);
            thread.start();
        });
        boolean overworldMenu = config.snapshot().get(ClientSettings.MENU_BACKGROUND) == ClientSettings.Background.OVERWORLD;
        paletteLoad = overworldMenu
                ? assetLoad.thenApplyAsync(opened -> opened == null ? null : BlockPalette.load(opened),
                        runnable -> {
                            Thread thread = new Thread(runnable, "alkaline-block-models");
                            thread.setDaemon(true);
                            thread.start();
                        })
                : java.util.concurrent.CompletableFuture.completedFuture(null);
        worldLoad = overworldMenu
                ? paletteLoad.thenApplyAsync(loadedPalette -> PreparedWorld.prepare(assetLoad.join(), loadedPalette),
                        runnable -> {
                            Thread thread = new Thread(runnable, "alkaline-world-textures");
                            thread.setDaemon(true);
                            thread.start();
                        })
                : java.util.concurrent.CompletableFuture.completedFuture(null);
        services = ClientServices.open(alkalineDirectory, minecraftDirectory);
        // A launcher's CLI or environment account comes first; Alkaline's own saved sign-in otherwise.
        if (!(options.username() != null && services.accounts().useLauncherAccount(
                options.username(), options.uuid(), options.accessToken(), options.userType()))
                && !services.accounts().useLauncherAccount(System.getenv())) {
            services.accounts().restore();
        }
        profiles = new alkaline.config.ProfileStore(alkaline.client.modules.Modules.SCHEMA, alkalineDirectory.resolve("profiles"));
        try {
            alkaline.config.ConfigStore.LoadReport report = profiles.open();
            report.issues().forEach(issue -> System.err.println("Profile: " + issue));
        } catch (IOException failure) {
            System.err.println("Profiles unavailable, using defaults: " + failure.getMessage());
        }
        skins = new Skins(alkalineDirectory.resolve("skins"));
        menu = new MenuController(config, new MenuActions() {
            @Override
            public void quit() {
                running = false;
            }

            @Override
            public void restart() {
                restartRequested = canRestart;
                running = false;
            }

            @Override
            public boolean getCanRestart() {
                return canRestart;
            }

            @Override
            public String getVersionLabel() {
                String version = ClientApp.class.getPackage().getImplementationVersion();
                return "Alkaline " + (version != null ? version : "dev") + " · Minecraft "
                        + String.join(" / ", alkaline.version.VersionData.ids());
            }

            @Override
            public void join(String address) {
                joinedAddress = address;
                int attempt = joinAttempt.incrementAndGet();
                Thread.ofVirtual().name("alkaline-join").start(() -> connect(address, attempt, true));
            }

            @Override
            public void playWorld(java.nio.file.Path folder, String name) {
                joinedAddress = name;
                int attempt = joinAttempt.incrementAndGet();
                Thread.ofVirtual().name("alkaline-singleplayer").start(() -> openWorld(folder, name, attempt));
            }

            @Override
            public boolean eulaAccepted() {
                return services.worldServer().eulaAccepted();
            }

            @Override
            public void acceptEula() {
                try {
                    services.worldServer().acceptEula();
                } catch (java.io.IOException failure) {
                    System.err.println("Saving the EULA agreement failed: " + failure.getMessage());
                }
            }

            @Override
            public void resumeGame() {
            }

            @Override
            public void leaveGame() {
                joinAttempt.incrementAndGet();
                mainThreadTasks.add(() -> endGame(null));
            }

            @Override
            public void respawn() {
                mainThreadTasks.add(() -> {
                    if (play != null) {
                        play.respawn();
                    } else if (modern != null) {
                        modern.respawn();
                    }
                });
            }

            @Override
            public void inventoryClosed() {
                mainThreadTasks.add(() -> {
                    if (modern != null) {
                        modern.closeContainer();
                    } else if (play != null) {
                        play.closeContainer();
                    }
                });
            }

            @Override
            public void signDone(java.util.List<String> lines) {
                String[] text = lines.toArray(String[]::new);
                mainThreadTasks.add(() -> {
                    if (play != null) {
                        play.signDone(text);
                    } else if (modern != null) {
                        modern.signDone(text);
                    }
                });
            }

            @Override
            public void scanResourcePacks() {
                Thread.ofVirtual().name("alkaline-pack-scan").start(() -> {
                    java.util.List<alkaline.renderer.asset.ResourcePacks.Pack> found =
                            alkaline.renderer.asset.ResourcePacks.scan(packFolders);
                    ui.post(() -> {
                        menu.setResourcePacks(found.stream().map(ClientApp::packInfo).toList());
                        return kotlin.Unit.INSTANCE;
                    });
                });
            }

            @Override
            public void openResourcePacksFolder() {
                Path folder = packFolders.getFirst().path();
                try {
                    java.nio.file.Files.createDirectories(folder);
                } catch (IOException failure) {
                    System.err.println("Cannot create " + folder + ": " + failure.getMessage());
                }
                openUrl(folder.toUri().toString());
            }

            @Override
            public void applyResourcePacks() {
                String selection = config.snapshot().get(ClientSettings.RESOURCE_PACKS);
                reloadResourcePacks(selection, loaded -> {
                    if (loaded) {
                        notifyPlayer("Resource packs applied", packNames(selection),
                                alkaline.ui.hud.Notification.Kind.SUCCESS);
                    }
                });
            }

            @Override
            public void openUrl(String url) {
                // SDL expects its calls on the main thread; the menu calls this from the UI thread.
                mainThreadTasks.add(() -> {
                    if (!SDLMisc.SDL_OpenURL(url)) {
                        System.err.println("Could not open a browser; open this address to continue: " + url);
                    }
                });
            }
        }, services, true, profiles);
        menu.setInventoryInput(new InventoryPointer());
        menu.setChatHost(new ChatBridge(() -> play, () -> modern, mainThreadTasks::add, this::pluginCommand));
        menu.setLoadingStatus("Loading vanilla assets");
        try {
            menu.open(alkaline.ui.menu.MenuPage.valueOf(options.page().toUpperCase(java.util.Locale.ROOT)));
        } catch (IllegalArgumentException unknown) {
            System.err.println("Unknown menu page " + options.page());
        }
        parseScript(options.inputScript());
        refreshPixelScale();
        SdlWindow.PixelSize size = window.pixelSize();
        uiDensity = density(size);
        ui = MenuUi.createHost(size.width(), size.height(), uiDensity, menu);
        plugins = new alkaline.ui.plugins.PluginHost(alkalineDirectory.resolve("plugins"), task -> {
            ui.post(task);
            return kotlin.Unit.INSTANCE;
        }, notification -> {
            menu.getNotifications().post(notification);
            return kotlin.Unit.INSTANCE;
        });
        pluginGame = new PluginGame(() -> play, () -> {
            PlaySession session = play;
            return session != null ? session.view() : null;
        }, () -> joinedAddress, mainThreadTasks::add, audio);
        plugins.setGame(pluginGame);
        // An exception on the interface thread no longer ends the game: a plugin's composable or effect stops that
        // plugin, and anything else (a Compose race, a bug of Alkaline's) is reported; either way the interface is
        // rebuilt (at most a few times a minute; ComposeLayerHost gives up after that).
        ui.setRecover(failure -> {
            if (plugins.recover(failure) == null) {
                System.err.println("The interface failed and is rebuilt: " + failure);
                failure.printStackTrace();
                menu.getNotifications().post(new alkaline.ui.hud.Notification("Interface restarted",
                        "It hit an error: " + failure, alkaline.ui.hud.Notification.Kind.WARNING, null));
            }
            return true;
        });
        ui.post(() -> {
            menu.setPlugins(plugins);
            plugins.scan();
            return kotlin.Unit.INSTANCE;
        });
        // The music player: FFmpeg into the audio engine's music feed; its files beside the settings.
        music = new alkaline.music.MusicPlayer(alkaline.music.Output.Companion.of(audio.music()),
                new alkaline.music.Sources(new alkaline.music.YtDlp(alkalineDirectory.resolve("tools"), () -> null),
                        new alkaline.music.Web()),
                new alkaline.music.Library(alkalineDirectory.resolve("music")));
        musicUi = new alkaline.ui.music.MusicController(music, task -> {
            ui.post(task);
            return kotlin.Unit.INSTANCE;
        }, (title, text, warning) -> {
            menu.getNotifications().post(new alkaline.ui.hud.Notification(title, text,
                    warning ? alkaline.ui.hud.Notification.Kind.WARNING : alkaline.ui.hud.Notification.Kind.INFO, "Music"));
            return kotlin.Unit.INSTANCE;
        });
        ui.post(() -> {
            menu.setMusic(musicUi);
            plugins.setMusic(musicUi);
            return kotlin.Unit.INSTANCE;
        });
        compositor = new MenuCompositor(renderer, ui);
        // GuiButton.playPressSound: PositionedSoundRecord.create(gui.button.press, 1.0) plays at volume 0.25.
        ui.setOnControlPressed(() -> {
            audio.playUi(modern != null ? "ui.button.click" : "gui.button.press", 0.25F, 1.0F);
            return kotlin.Unit.INSTANCE;
        });
        audio.logging(options.stats());
        renderer.gpuProfiling(options.stats());
        gpuBlur = renderer.gpuSection("prepare");
        gpuBackdrop = renderer.gpuSection("backdrop");
        gpuUi = renderer.gpuSection("ui");
        textInput(true);
        refreshDisplayRate();
        hardwareTuner = new AdaptiveTuner(buildHardwareSpec(renderer),
                config.snapshot().get(ClientSettings.HARDWARE_PROFILE), System.nanoTime());
        applyHardwareTuning();
    }

    private static HardwareSpec buildHardwareSpec(VulkanRenderer renderer) {
        GpuInfo gpu = renderer.gpuInfo();
        HardwareSpec.GpuClass gpuClass = gpu == null ? HardwareSpec.GpuClass.UNKNOWN : switch (gpu.deviceType()) {
            case DISCRETE -> HardwareSpec.GpuClass.DISCRETE;
            case INTEGRATED -> HardwareSpec.GpuClass.INTEGRATED;
            case VIRTUAL -> HardwareSpec.GpuClass.VIRTUAL;
            case CPU -> HardwareSpec.GpuClass.SOFTWARE;
            case OTHER -> HardwareSpec.GpuClass.UNKNOWN;
        };
        return new HardwareSpec(
                Runtime.getRuntime().availableProcessors(),
                Runtime.getRuntime().maxMemory(),
                gpu != null ? gpu.deviceName() : "Unknown GPU",
                gpuClass,
                gpu != null ? gpu.deviceLocalMemoryBytes() : 0L,
                gpu != null && gpu.unifiedMemory(),
                gpu != null && gpu.multiDrawIndirect(),
                gpu != null && gpu.fragmentStores(),
                gpu != null && gpu.hostImageCopy());
    }

    /** Applies the active hardware tuning to worlds, background quality, UI blur cap, and inline status. */
    private void applyHardwareTuning() {
        HardwareTuning tuning = hardwareTuner.tuning();
        if (background instanceof GameView view) {
            view.applyTuning(tuning);
        } else if (background instanceof ModernGameView view) {
            view.applyTuning(tuning);
        } else if (background instanceof FluidBackground fluid) {
            fluid.setQuality(tuning.fluidPressureIterations(), tuning.fluidMaxRows());
        }
        if (menuBackground instanceof FluidBackground fluid) {
            fluid.setQuality(tuning.fluidPressureIterations(), tuning.fluidMaxRows());
        }
        lastBlurRate = -1;
        String status = hardwareTuner.statusLabel();
        if (!status.equals(lastHardwareStatus)) {
            lastHardwareStatus = status;
            ui.post(() -> {
                menu.setHardwareStatus(status);
                return kotlin.Unit.INSTANCE;
            });
        }
    }

    private long targetFrameNanos(ConfigSnapshot settings) {
        double hz = displayHz > 1f ? displayHz : 60.0;
        int limit = settings.get(ClientSettings.VIDEO_FRAME_LIMIT);
        if (limit > 0 && limit < ClientSettings.FRAME_LIMIT_UNLIMITED) {
            hz = Math.min(hz, limit);
        }
        return Math.round(1_000_000_000.0 / Math.max(10.0, hz));
    }

    /** Reads the display's refresh rate (at start and when the window changes display or mode). */
    private void refreshDisplayRate() {
        displayHz = window.refreshRate();
        int rate = Math.round(displayHz);
        if (rate != displayRate) {
            displayRate = rate;
            ui.post(() -> {
                menu.setDisplayRate(rate);
                return kotlin.Unit.INSTANCE;
            });
        }
    }

    private int lastUiRate = -1;
    private int lastUiAnimRate = -1;
    private int lastBlurRate = -1;

    /**
     * Caps how often the UI renders and the glass blur refreshes: the HUD frame rate while only the HUD is up
     * (Refresh rate follows the display), and at least the display's rate in menus so their motion stays smooth.
     */
    private void applyUiRate(ConfigSnapshot settings) {
        int display = displayRate > 0 ? displayRate : 60;
        int setting = settings.get(ClientSettings.HUD_RATE);
        int hud = setting == ClientSettings.HUD_RATE_DISPLAY ? display : setting;
        boolean playing = (play != null || modern != null) && menu.gameHasInput();
        int rate = playing ? hud : Math.min(Math.max(hud, display), 240);
        int animRate = Math.min(Math.max(hud, display), 240);
        int blurRate = Math.min(playing ? rate : Math.min(rate, 60), hardwareTuner.tuning().blurCadenceCapHz());
        if (rate != lastUiRate) {
            lastUiRate = rate;
            ui.setMaxFramesPerSecond(rate);
        }
        if (animRate != lastUiAnimRate) {
            lastUiAnimRate = animRate;
            ui.setAnimationFramesPerSecond(animRate);
        }
        if (blurRate != lastBlurRate) {
            lastBlurRate = blurRate;
            compositor.cacheRate(blurRate);
        }
    }

    /**
     * The inventory screen's pointer, handed from the UI thread to this one, where GuiContainer's rules run beside
     * the inventory; each event republishes the HUD frame so the screen follows at once rather than at the next tick.
     */
    private final class InventoryPointer implements alkaline.ui.menu.InventoryInput {
        @Override
        public void hover(int slot) {
            onContainer(
                    session -> session.windowInput().hover(slot),
                    m -> m.containerHover(slot));
        }

        @Override
        public void press(int slot, int button) {
            long now = System.currentTimeMillis();
            onContainer(
                    session -> session.windowInput().press(slot, button, shiftHeld(), pickBlock(button), now),
                    m -> m.containerPress(slot, button, shiftHeld(), pickBlock(button), now));
        }

        @Override
        public void drag(int slot) {
            onContainer(
                    session -> session.windowInput().drag(slot),
                    m -> m.containerDrag(slot));
        }

        @Override
        public void release(int slot, int button) {
            onContainer(
                    session -> session.windowInput().release(slot, button, shiftHeld(), pickBlock(button)),
                    m -> m.containerRelease(slot, button, shiftHeld(), pickBlock(button)));
        }

        @Override
        public void enchant(int option) {
            onContainer(
                    session -> session.enchant(option),
                    m -> m.enchant(option));
        }

        @Override
        public void selectTrade(int index) {
            onContainer(
                    session -> session.selectTrade(index),
                    m -> m.selectTrade(index));
        }

        @Override
        public void rename(String name) {
            onContainer(
                    session -> session.rename(name),
                    m -> m.rename(name));
        }

        @Override
        public void beacon(int primary, int secondary) {
            onContainer(
                    session -> {
                        session.beacon(primary, secondary);
                        ui.post(() -> {
                            menu.inventoryClosedByServer();
                            return kotlin.Unit.INSTANCE;
                        });
                    },
                    m -> {
                        m.beacon(primary, secondary);
                        ui.post(() -> {
                            menu.inventoryClosedByServer();
                            return kotlin.Unit.INSTANCE;
                        });
                    });
        }

        private void onContainer(java.util.function.Consumer<PlaySession> legacyAction,
                                 java.util.function.Consumer<ModernPlay> modernAction) {
            mainThreadTasks.add(() -> {
                if (modern != null && modern.containerOpen()) {
                    modernAction.accept(modern);
                    publishHud(config.snapshot());
                } else if (play != null && play.containerOpen()) {
                    legacyAction.accept(play);
                    publishHud(config.snapshot());
                }
            });
        }
    }

    private boolean shiftHeld() {
        return heldKeys[org.lwjgl.sdl.SDLScancode.SDL_SCANCODE_LSHIFT] || heldKeys[org.lwjgl.sdl.SDLScancode.SDL_SCANCODE_RSHIFT];
    }

    private boolean ctrlHeld() {
        return heldKeys[org.lwjgl.sdl.SDLScancode.SDL_SCANCODE_LCTRL] || heldKeys[org.lwjgl.sdl.SDLScancode.SDL_SCANCODE_RCTRL];
    }

    /** Whether a GuiContainer mouse button (0 left, 1 right, 2 middle) is the pick block binding. */
    private boolean pickBlock(int button) {
        String binding = config.snapshot().get(ClientSettings.KEY_PICK_BLOCK);
        return binding.equals(switch (button) {
            case 0 -> "mouse:left";
            case 1 -> "mouse:right";
            case 2 -> "mouse:middle";
            default -> "";
        });
    }

    /** UI density from the GUI scale setting and the framebuffer size. */
    private float density(SdlWindow.PixelSize size) {
        return GuiScale.scale(config.snapshot().get(ClientSettings.GUI_SCALE), size.width(), size.height());
    }

    /**
     * Startup steps run between frames so the loading screen stays live: assets arrive from their thread, the
     * background is created on this one, and the reveal waits until the background reports it is ready.
     */
    private void advanceLoading() {
        if (loaded) {
            return;
        }
        if (background == null) {
            if (!assetLoad.isDone() || (paletteLoad != null && !paletteLoad.isDone())
                    || (worldLoad != null && !worldLoad.isDone())) {
                return;
            }
            assets = assetLoad.join();
            palette = paletteLoad != null ? paletteLoad.join() : null;
            PreparedWorld initialWorld = worldLoad != null ? worldLoad.join() : null;
            paletteLoad = null;
            worldLoad = null;
            if (assets != null) {
                audio.assets(GameSounds.assets(assets));
            }
            chatText = ChatText.load(assets);
            itemCatalog = new ItemCatalog(assets);
            hudGlint = new HudGlint(renderer, itemCatalog);
            alkaline.ui.hud.HudSprites sprites = new alkaline.ui.hud.HudSprites(assets);
            legacyHudSprites = sprites;
            hudBridge = new HudBridge(itemCatalog, sprites, chatText);
            String loadedPacks = startupPacks;
            ui.post(() -> {
                menu.setHudSprites(sprites);
                menu.setAppliedResourcePacks(loadedPacks);
                return kotlin.Unit.INSTANCE;
            });
            background = createBackground(config.snapshot().get(ClientSettings.MENU_BACKGROUND), initialWorld);
            ui.post(() -> {
                menu.setLoadingStatus("Preparing " + backgroundName(background));
                return kotlin.Unit.INSTANCE;
            });
        }
        if (loadingShownNanos == 0 && compositor.uiPresented()) {
            loadingShownNanos = System.nanoTime();
        }
        if (background.ready() && loadingShownNanos != 0 && System.nanoTime() - loadingShownNanos >= MIN_LOADING_NANOS) {
            loaded = true;
            ui.post(() -> {
                menu.finishLoading();
                if (options.join() != null) {
                    menu.join(options.join());
                } else if (options.world() != null) {
                    menu.playWorld(options.world(), options.world().getFileName().toString());
                }
                return kotlin.Unit.INSTANCE;
            });
        }
    }

    private static String backgroundName(MenuBackground background) {
        return switch (background.id()) {
            case PanoramaBackground.ID -> "panorama";
            case BluePlanetBackground.ID -> "Blue Planet";
            case FluidBackground.ID -> "fluid";
            default -> "world";

        };
    }


    void run() {
        pluginGame.renderThread(Thread.currentThread());
        long previousTick = System.nanoTime();
        try (MemoryStack stack = MemoryStack.stackPush()) {
            SDL_Event event = SDL_Event.calloc(stack);
            while (running) {
                // Wait for the GPU before sampling input, so a GPU-bound frame does not add its wait to the
                // age of the input it presents.
                long waitStart = System.nanoTime();
                boolean paced = !windowHidden && config.snapshot().get(ClientSettings.VIDEO_VSYNC)
                        && renderer.presentWaitSupported() && pacer.pace(renderer, displayHz);
                if (paced && options.stats()) {
                    stats.shown(lastShownLatency());
                }
                renderer.awaitFrameSlot(SLOT_WAIT_NANOS);
                long slotWaitNanos = System.nanoTime() - waitStart;
                stats.waited(slotWaitNanos);
                if (options.stats() && !paced) {
                    measurePresents();
                }
                inputNanos[(int) ((renderer.lastPresentId() + 1) % inputNanos.length)] = System.nanoTime();
                injectScriptedInput();
                for (Runnable task; (task = mainThreadTasks.poll()) != null; ) {
                    task.run();
                }
                while (SDL_PollEvent(event)) {
                    handleEvent(event);
                }
                long now = System.nanoTime();
                if (lastLoopNanos != 0L) {
                    smoothedLoopNanos += (now - lastLoopNanos - smoothedLoopNanos) / 8;
                }
                lastLoopNanos = now;
                // Ticks run on this thread, so ten catch-up ticks after a hitch make the next frame long too. Run
                // the ticks a frame normally needs plus one: a steady low frame rate still runs every tick at once,
                // and the backlog after a single stall is spread over the next few frames.
                int allowed = (int) Math.min(MAX_TICK_BACKLOG,
                        (smoothedLoopNanos + TICK_NANOS - 1) / TICK_NANOS + 1);
                if ((play != null || modern != null) && !worldShown) {
                    // Joining stalls this thread several times (building the view, its first frame, streaming in),
                    // and the loading screen is up meanwhile, so the player cannot act. Catching those frames up
                    // would send movement packets in bursts, which Grim's Timer checks flag: it allows a client no
                    // more movement than the time its transaction replies prove, plus 120 ms. Until the world is
                    // shown, run at most one tick per frame and drop the rest. Sending fewer packets never trips
                    // Timer, and NegativeTimer only counts time lost while moving.
                    previousTick = Math.max(previousTick, now - TICK_NANOS);
                }
                int ticks = 0;
                while (now - previousTick >= TICK_NANOS && ticks < allowed) {
                    tick();
                    previousTick += TICK_NANOS;
                    ticks++;
                }
                if (now - previousTick >= MAX_TICK_BACKLOG * TICK_NANOS) {
                    previousTick = now; // drop backlog after a long stall instead of spiralling
                }
                float partialTick = Math.min(1f, (now - previousTick) / (float) TICK_NANOS);
                long frameStart = System.nanoTime();
                if (windowHidden) {
                    // Hidden: sleep until the next tick deadline instead of waking every 4 ms.
                    long nextTickNanos = previousTick + TICK_NANOS - System.nanoTime();
                    sleepMillis(Math.max(4L, Math.min(45L, nextTickNanos / 1_000_000L)));
                } else if (renderFrame(partialTick) && running) {
                    long cpuNanos = System.nanoTime() - frameStart;
                    long gpuNanos = renderer.gpuFrameNanos();
                    stats.recorded(cpuNanos, gpuNanos);
                    if (windowFocused) {
                        int meshPending = background instanceof GameView v ? v.meshPending()
                                : background instanceof ModernGameView mv ? mv.meshPending() : 0;
                        int pendingUploads = background instanceof GameView v ? v.pendingUploads()
                                : background instanceof ModernGameView mv ? mv.pendingUploads() : 0;
                        if (hardwareTuner.recordFrame(System.nanoTime(), cpuNanos, gpuNanos, slotWaitNanos,
                                targetFrameNanos(config.snapshot()), meshPending, pendingUploads)) {
                            applyHardwareTuning();
                        }
                    }
                } else if (window.pixelSize().width() <= 0 || window.pixelSize().height() <= 0) {
                    long nextTickNanos = previousTick + TICK_NANOS - System.nanoTime();
                    sleepMillis(Math.max(4L, Math.min(45L, nextTickNanos / 1_000_000L)));
                }
                limitFrameRate();
            }
        }
    }

    /** Input to screen of the frame the pacer just saw shown. */
    private long lastShownLatency() {
        long id = pacer.waited();
        measuredPresent = id;
        return System.nanoTime() - inputNanos[(int) (id % inputNanos.length)];
    }

    /** Without pacing: notes, without blocking, which earlier frames have reached the screen since the last look. */
    private void measurePresents() {
        if (!renderer.presentWaitSupported()) {
            return;
        }
        long last = renderer.lastPresentId();
        measuredPresent = Math.max(measuredPresent, last - inputNanos.length + 1);
        while (measuredPresent < last && renderer.waitForPresent(measuredPresent + 1, 0L)) {
            measuredPresent++;
            stats.shown(System.nanoTime() - inputNanos[(int) (measuredPresent % inputNanos.length)]);
        }
    }

    /** The world options the menu's Overworld and the game view share. */
    static OverworldBackground.Settings worldSettings(ConfigSnapshot values) {
        return new OverworldBackground.Settings(values.get(ClientSettings.WORLD_RENDER_DISTANCE),
                values.get(ClientSettings.WORLD_AMBIENT_OCCLUSION), values.get(ClientSettings.WORLD_FOG),
                values.get(ClientSettings.WORLD_FOG_START), values.get(ClientSettings.WORLD_SKY),
                values.get(ClientSettings.WORLD_SUN_MOON), values.get(ClientSettings.WORLD_STARS),
                alkaline.renderer.world.LeafCulling.valueOf(values.get(ClientSettings.WORLD_LEAF_CULLING).name()));
    }

    private synchronized BlockPalette ensurePalette() {
        BlockPalette current = palette;
        if (current != null) {
            return current;
        }
        AssetSource source = assets != null ? assets : assetLoad.join();
        if (source == null) {
            return null;
        }
        BlockPalette loadedPalette = BlockPalette.load(source);
        palette = loadedPalette;
        return loadedPalette;
    }

    /** Sleeps off the remainder of the frame budget when a frame limit is set; spins only the last 0.5 ms. */
    private void limitFrameRate() {
        int limit = config.snapshot().get(ClientSettings.VIDEO_FRAME_LIMIT);
        if (!windowFocused && !options.stats()) {
            limit = Math.min(limit, 20);
        }
        if (config.snapshot().get(ClientSettings.VIDEO_VSYNC) && window.xwayland() && !renderer.presentWaitSupported()
                && displayRate > 0) {
            // XWayland's FIFO is not refresh-locked (it accepts two frames per refresh): hold V-Sync to the display.
            limit = Math.min(limit, displayRate);
        }
        long now = System.nanoTime();
        if (limit >= ClientSettings.FRAME_LIMIT_UNLIMITED) {
            lastFrameNanos = now;
            return;
        }
        long deadline = lastFrameNanos + 1_000_000_000L / limit;
        long remaining = deadline - now;
        if (!windowFocused || windowHidden) {
            if (remaining > 0L) {
                java.util.concurrent.locks.LockSupport.parkNanos(remaining);
            }
        } else {
            if (remaining > 300_000L) {
                java.util.concurrent.locks.LockSupport.parkNanos(remaining - 150_000L);
            }
            while (System.nanoTime() < deadline) {
                Thread.onSpinWait();
            }
        }
        // After a slow frame, restart the cadence instead of rushing to catch up.
        lastFrameNanos = Math.max(deadline, now - 1_000_000_000L / limit);
    }

    boolean restartRequested() {
        return restartRequested;
    }

    /**
     * The present mode, chosen for the platform. V-Sync is FIFO. Without it the game draws uncapped: mailbox where the
     * display has a real one (it never tears), immediate where it has not, and immediate under XWayland, whose X11
     * mailbox is emulated and holds the game to two frames per refresh while immediate presents go to the Wayland
     * compositor, which shows the newest frame at each refresh as mailbox does (decisions 0009 and 0010).
     */
    static PresentMode presentMode(boolean vsync, boolean xwayland) {
        if (vsync) {
            return PresentMode.FIFO;
        }
        return xwayland ? PresentMode.IMMEDIATE : PresentMode.MAILBOX;
    }

    private void tick() {
        if (background != null) {
            background.tick();
        }
        if (menuBackgroundDrawn()) {
            menuBackground.tick();
        }
        if (play != null) {
            ConfigSnapshot settings = config.snapshot();
            ConfigSnapshot toggles = profiles.store().snapshot();
            boolean toggling = toggles.get(alkaline.client.modules.Modules.TOGGLE_SPRINT.enabled());
            play.movementToggles(toggling && toggles.get(alkaline.client.modules.Modules.TOGGLE_SPRINT_SPRINT),
                    toggling && toggles.get(alkaline.client.modules.Modules.TOGGLE_SPRINT_SNEAK));
            play.tick(menu.gameHasInput(), settings, heldKeys, heldButtons);
            plugins.tick();
            if (background instanceof GameView view) {
                ConfigSnapshot modules = profiles.store().snapshot();
                boolean zooming = modules.get(alkaline.client.modules.Modules.ZOOM.enabled()) && menu.gameHasInput()
                        && PlaySession.held(modules.get(alkaline.client.modules.Modules.ZOOM_KEY), heldKeys, heldButtons);
                view.zoom(zooming ? modules.get(alkaline.client.modules.Modules.ZOOM_FACTOR) : 1f,
                        modules.get(alkaline.client.modules.Modules.ZOOM_SMOOTH));
                view.handStyle(handStyle(modules));
                boolean freelook = modules.get(alkaline.client.modules.Modules.FREELOOK.enabled()) && menu.gameHasInput()
                        && PlaySession.held(modules.get(alkaline.client.modules.Modules.FREELOOK_KEY), heldKeys, heldButtons);
                if (freelook != view.freelooking()) {
                    view.freelook(freelook);
                }
                view.outlineStyle(outlineStyle(modules));
                view.followSelf();
                view.publishProjection = plugins.getWantsCamera();
                if (!view.publishProjection) {
                    view.projection = null;
                }
            }
            publishHud(settings);
        } else if (modern != null) {
            ConfigSnapshot settings = config.snapshot();
            ConfigSnapshot modules = profiles.store().snapshot();
            boolean toggling = modules.get(alkaline.client.modules.Modules.TOGGLE_SPRINT.enabled());
            modern.movementToggles(toggling && modules.get(alkaline.client.modules.Modules.TOGGLE_SPRINT_SPRINT),
                    toggling && modules.get(alkaline.client.modules.Modules.TOGGLE_SPRINT_SNEAK));
            modern.tick(menu.gameHasInput(), settings, heldKeys, heldButtons);
            if (background instanceof ModernGameView view) {
                boolean zooming = modules.get(alkaline.client.modules.Modules.ZOOM.enabled()) && menu.gameHasInput()
                        && PlaySession.held(modules.get(alkaline.client.modules.Modules.ZOOM_KEY), heldKeys, heldButtons);
                view.zoom(zooming ? modules.get(alkaline.client.modules.Modules.ZOOM_FACTOR) : 1f,
                        modules.get(alkaline.client.modules.Modules.ZOOM_SMOOTH));
                boolean freelook = modules.get(alkaline.client.modules.Modules.FREELOOK.enabled()) && menu.gameHasInput()
                        && PlaySession.held(modules.get(alkaline.client.modules.Modules.FREELOOK_KEY), heldKeys, heldButtons);
                if (freelook != view.freelooking()) {
                    view.freelook(freelook);
                }
                view.handStyle(handStyle(modules));
                view.outlineStyle(outlineStyle(modules));
            }
            publishHud(settings);
        }
    }

    /** Clicks in the last second, dropping older ones. */
    private static int cps(java.util.ArrayDeque<Long> clicks, long now) {
        while (!clicks.isEmpty() && now - clicks.peekFirst() > 1000L) {
            clicks.pollFirst();
        }
        return clicks.size();
    }

    /** The Animations module as a first-person style, kept while its values stay the same. */
    private alkaline.renderer.model.FirstPersonItem.Style handStyle(ConfigSnapshot modules) {
        if (!modules.get(alkaline.client.modules.Modules.ANIMATIONS.enabled())) {
            lastHandStyle = alkaline.renderer.model.FirstPersonItem.Style.VANILLA;
            return lastHandStyle;
        }
        boolean blockHit = modules.get(alkaline.client.modules.Modules.ANIMATIONS_BLOCK_HIT);
        boolean swingWhileUsing = modules.get(alkaline.client.modules.Modules.ANIMATIONS_USE_SWING);
        float offsetX = modules.get(alkaline.client.modules.Modules.ANIMATIONS_X);
        float offsetY = modules.get(alkaline.client.modules.Modules.ANIMATIONS_Y);
        float offsetZ = modules.get(alkaline.client.modules.Modules.ANIMATIONS_Z);
        float scale = modules.get(alkaline.client.modules.Modules.ANIMATIONS_SCALE);
        if (lastHandStyle.blockHit() != blockHit
                || lastHandStyle.swingWhileUsing() != swingWhileUsing
                || Float.compare(lastHandStyle.offsetX(), offsetX) != 0
                || Float.compare(lastHandStyle.offsetY(), offsetY) != 0
                || Float.compare(lastHandStyle.offsetZ(), offsetZ) != 0
                || Float.compare(lastHandStyle.scale(), scale) != 0) {
            lastHandStyle = new alkaline.renderer.model.FirstPersonItem.Style(
                    blockHit, swingWhileUsing, offsetX, offsetY, offsetZ, scale);
        }
        return lastHandStyle;
    }

    /** The Block outline and Hitboxes modules as the view's outline style, kept while their values stay the same. */
    private GameView.OutlineStyle outlineStyle(ConfigSnapshot modules) {
        boolean block = modules.get(alkaline.client.modules.Modules.BLOCK_OUTLINE.enabled());
        int blockArgb = modules.get(alkaline.client.modules.Modules.BLOCK_OUTLINE_COLOR);
        float blockWidth = modules.get(alkaline.client.modules.Modules.BLOCK_OUTLINE_WIDTH);
        boolean hitboxes = modules.get(alkaline.client.modules.Modules.HITBOXES.enabled());
        boolean everyEntity = modules.get(alkaline.client.modules.Modules.HITBOXES_ALL);
        boolean lookLine = modules.get(alkaline.client.modules.Modules.HITBOXES_LOOK);
        int hitboxArgb = modules.get(alkaline.client.modules.Modules.HITBOXES_COLOR);
        if (lastOutlineStyle.block() != block
                || lastOutlineStyle.blockArgb() != blockArgb
                || Float.compare(lastOutlineStyle.blockWidth(), blockWidth) != 0
                || lastOutlineStyle.hitboxes() != hitboxes
                || lastOutlineStyle.everyEntity() != everyEntity
                || lastOutlineStyle.lookLine() != lookLine
                || lastOutlineStyle.hitboxArgb() != hitboxArgb) {
            lastOutlineStyle = new GameView.OutlineStyle(
                    block, blockArgb, blockWidth, hitboxes, everyEntity, lookLine, hitboxArgb);
        }
        return lastOutlineStyle;
    }

    private GameView.OutlineStyle lastOutlineStyle = GameView.OutlineStyle.VANILLA;

    private alkaline.renderer.model.FirstPersonItem.Style lastHandStyle =
            alkaline.renderer.model.FirstPersonItem.Style.VANILLA;

    /** Hands the HUD this tick's values when they changed (the UI renders a frame only then). */
    private void publishHud(ConfigSnapshot settings) {
        if (modern == null && (hudBridge == null || chatText == null)) {
            return;
        }
        if (modern != null && modernHud == null) {
            return;
        }
        alkaline.ui.menu.Overlay overlay = menu.currentOverlay();
        if (menu.currentPage() == alkaline.ui.menu.MenuPage.SETTINGS
                || overlay == alkaline.ui.menu.Overlay.CLICK_GUI
                || overlay == alkaline.ui.menu.Overlay.SERVER_PACK
                || overlay == alkaline.ui.menu.Overlay.DEATH
                || overlay == alkaline.ui.menu.Overlay.SIGN) {
            return;
        }
        long now = System.currentTimeMillis();
        boolean input = menu.gameHasInput();
        int keys = 0;
        if (input) {
            keys |= PlaySession.held(settings.get(ClientSettings.KEY_FORWARD), heldKeys, heldButtons) ? alkaline.ui.hud.HudFrame.KEY_FORWARD : 0;
            keys |= PlaySession.held(settings.get(ClientSettings.KEY_LEFT), heldKeys, heldButtons) ? alkaline.ui.hud.HudFrame.KEY_LEFT : 0;
            keys |= PlaySession.held(settings.get(ClientSettings.KEY_BACK), heldKeys, heldButtons) ? alkaline.ui.hud.HudFrame.KEY_BACK : 0;
            keys |= PlaySession.held(settings.get(ClientSettings.KEY_RIGHT), heldKeys, heldButtons) ? alkaline.ui.hud.HudFrame.KEY_RIGHT : 0;
            keys |= PlaySession.held(settings.get(ClientSettings.KEY_JUMP), heldKeys, heldButtons) ? alkaline.ui.hud.HudFrame.KEY_JUMP : 0;
            keys |= PlaySession.held(settings.get(ClientSettings.KEY_ATTACK), heldKeys, heldButtons) ? alkaline.ui.hud.HudFrame.KEY_ATTACK : 0;
            keys |= PlaySession.held(settings.get(ClientSettings.KEY_USE), heldKeys, heldButtons) ? alkaline.ui.hud.HudFrame.KEY_USE : 0;
        }
        boolean players = input && PlaySession.held(settings.get(ClientSettings.KEY_PLAYER_LIST), heldKeys, heldButtons);
        ConfigSnapshot profile = profiles.store().snapshot();
        ModernPlay preview = modern;
        int chatFadeSeconds = profile.get(alkaline.client.modules.Modules.CHAT_FADE_SECONDS);
        int chatLines = profile.get(alkaline.client.modules.Modules.CHAT_LINES);
        alkaline.ui.hud.HudFrame frame = preview != null
                ? modernHud.frame(preview, settings, fps.fps(), joinedAddress, cps(leftClicks, now),
                        cps(rightClicks, now), keys, players, profile.get(alkaline.client.modules.Modules.CHAT_STACK),
                        chatFadeSeconds, chatLines, preview.movementStatus(settings, heldKeys, heldButtons),
                        profile.get(alkaline.client.modules.Modules.TARGET_SECONDS) * 1000L, profile)
                : hudBridge.frame(play, settings, fps.fps(), joinedAddress, cps(leftClicks, now),
                        cps(rightClicks, now), keys, players, chatText, play.movementStatus(settings, heldKeys, heldButtons),
                        profile.get(alkaline.client.modules.Modules.TARGET_SECONDS) * 1000L,
                        profile.get(alkaline.client.modules.Modules.CHAT_STACK), chatFadeSeconds, chatLines, profile);
        if (!frame.equals(publishedHud)) {
            publishedHud = frame;
            ui.post(() -> {
                menu.getHud().setFrame(frame);
                return kotlin.Unit.INSTANCE;
            });
        }
    }

    // ---- multiplayer ---------------------------------------------------------------------------------------

    /** Starts a singleplayer world on the local server off the render thread, then joins it. */
    private void openWorld(java.nio.file.Path folder, String name, int attempt) {
        try {
            alkaline.client.account.MinecraftSession account = services.accounts().session();
            int port = services.worldServer().start(new alkaline.client.worlds.IntegratedServer.World(folder, name),
                    account != null ? account.profile().name() : "Player",
                    config.snapshot().get(ClientSettings.WORLD_RENDER_DISTANCE),
                    status -> ui.post(() -> {
                        menu.setConnectStatus(status);
                        return kotlin.Unit.INSTANCE;
                    }));
            if (attempt != joinAttempt.get()) {
                services.worldServer().stopAsync();
                return;
            }
            connect("127.0.0.1:" + port, attempt, false);
        } catch (java.util.concurrent.CancellationException cancelled) {
            // The player cancelled; leaveGame already returned to the menu.
        } catch (java.io.IOException | RuntimeException failure) {
            if (attempt == joinAttempt.get()) {
                String reason = failure.getMessage();
                ui.post(() -> {
                    menu.left(reason == null ? failure.getClass().getSimpleName() : reason);
                    return kotlin.Unit.INSTANCE;
                });
            }
        } catch (InterruptedException interrupted) {
            services.worldServer().stopAsync();
        }
    }

    /**
     * Resolves, connects and logs in off the render thread; hands the session to the render thread. With
     * {@code detect}, a status ping first checks the server's protocol: online servers speaking an unsupported
     * protocol are refused client-side with a pop-up, modern releases join through {@link #connectModern}, and
     * 1.8.9 (or servers that do not answer status pings) join as 1.8.9.
     */
    private void connect(String typed, int attempt, boolean detect) {
        if (detect) {
            alkaline.client.servers.ServerStatus status = services.pinger().detect(typed);
            if (attempt != joinAttempt.get()) {
                return;
            }
            if (status.online()) {
                if (!status.compatible()) {
                    refuseUnsupported(typed, attempt, status);
                    return;
                }
                String release = alkaline.version.VersionData.release(alkaline.version.Family.MODERN, status.protocol());
                if (release != null) {
                    connectModern(typed, attempt, release);
                    return;
                }
            }
        }
        // The world's textures are decoded and mipped while the connection is made, not on the render thread.
        AssetSource joinAssets = assets;
        BlockPalette joinPalette = ensurePalette();
        java.util.concurrent.CompletableFuture<PreparedWorld> textures = java.util.concurrent.CompletableFuture
                .supplyAsync(() -> PreparedWorld.prepare(joinAssets, joinPalette),
                        runnable -> Thread.ofVirtual().name("alkaline-world-textures").start(runnable));
        alkaline.game.replay.ReplayWriter replay = null;
        try {
            alkaline.client.servers.ServerAddress address = alkaline.client.servers.ServerAddress.parse(typed);
            alkaline.client.servers.ServerAddress target = address.resolve();
            alkaline.client.account.MinecraftSession account = services.accounts().session();
            String username = account != null ? account.profile().name() : "Player";
            // An offline account (a name from the launcher, no token) joins offline-mode servers only.
            alkaline.game.net.Login.SessionJoin join = account == null || account.accessToken().isEmpty() ? null
                    : hash -> new alkaline.client.account.SessionService().join(account, hash);
            replay = startReplay(typed, username);
            alkaline.game.net.ServerSession session = alkaline.game.net.ServerSession.connect(target.host(),
                    target.port(), address.host(), username, join, replay);
            session.lightRules(LIGHT_RULES);
            PreparedWorld prepared = textures.join();
            if (attempt != joinAttempt.get()) {
                session.close();
                closeReplay(replay);
                return;
            }
            alkaline.game.replay.ReplayWriter recording = replay;
            mainThreadTasks.add(() -> startGame(session, attempt, prepared, recording));
        } catch (java.io.IOException | RuntimeException failure) {
            closeReplay(replay);
            services.worldServer().stopAsync();
            if (attempt == joinAttempt.get()) {
                String reason = failure instanceof alkaline.game.net.Login.RefusedException refused
                        ? chatText(refused.reasonJson()) : failure.getMessage();
                ui.post(() -> {
                    menu.left(reason == null ? failure.getClass().getSimpleName() : reason);
                    return kotlin.Unit.INSTANCE;
                });
            }
        }
    }

    /** Refuses joining an online server speaking an unsupported protocol and shows a pop-up to the player. */
    private void refuseUnsupported(String address, int attempt, alkaline.client.servers.ServerStatus status) {
        if (attempt != joinAttempt.get()) {
            return;
        }
        String supported = String.join(", ", alkaline.version.VersionData.ids());
        String versionName = status.versionName() == null ? "" : status.versionName().strip();
        int protocol = status.protocol();
        ui.post(() -> {
            menu.refuseUnsupportedServer(address, versionName, protocol, supported);
            return kotlin.Unit.INSTANCE;
        });
    }

    /** Joins a modern server off the render thread, preparing modern world textures when the release jar is present. */
    private void connectModern(String typed, int attempt, String release) {
        connectModern(typed, attempt, release, java.util.Map.of());
    }

    private void connectModern(String typed, int attempt, String release, java.util.Map<String, byte[]> cookies) {
        AssetSource openedBase = null;
        AssetSource layeredAssets = null;
        synchronized (modernServerPacks) {
            modernServerPacks.clear();
        }
        try {
            alkaline.version.VersionData version = alkaline.version.VersionData.load(release);
            // Download the release's vanilla client jar before opening the TCP session when not already cached,
            // so the server never times out waiting while a first-time download runs.
            Optional<Path> releaseJar = MinecraftInstallation.locateClientJar(release, minecraftDirectory,
                    alkalineDirectory);
            if (releaseJar.isEmpty()) {
                ui.post(() -> {
                    menu.setConnectStatus("Downloading Minecraft " + release + " assets...");
                    return kotlin.Unit.INSTANCE;
                });
                try {
                    releaseJar = VersionAssets.ensureClientJar(version, minecraftDirectory, alkalineDirectory,
                            percent -> ui.post(() -> {
                                menu.setConnectStatus("Downloading Minecraft " + release + " assets ("
                                        + percent + "%)...");
                                return kotlin.Unit.INSTANCE;
                            }),
                            () -> attempt != joinAttempt.get());
                } catch (IOException | RuntimeException failure) {
                    System.err.println("Alkaline: could not download " + release + " client jar ("
                            + failure.getMessage() + "); falling back to HUD preview.");
                }
                if (attempt != joinAttempt.get()) {
                    return;
                }
                ui.post(() -> {
                    menu.setConnectStatus("Connecting...");
                    return kotlin.Unit.INSTANCE;
                });
            }
            Path resolvedJar = releaseJar.orElse(null);
            String selection = config.snapshot().get(ClientSettings.RESOURCE_PACKS);
            // Prepare the modern base assets (jar + release asset index), user packs, block palette, translations
            // and texture arrays in parallel with connecting when the client jar exists.
            alkaline.renderer.world.ModernBlockPalette[] builtPalette = new alkaline.renderer.world.ModernBlockPalette[1];
            AssetSource[] baseHolder = new AssetSource[1];
            AssetSource[] layeredHolder = new AssetSource[1];
            java.util.concurrent.CompletableFuture<alkaline.renderer.vulkan.world.WorldRenderer.Textures> modernTextures =
                    java.util.concurrent.CompletableFuture.supplyAsync(() -> {
                        try {
                            AssetSource base = openModernBaseAssets(resolvedJar, version, attempt);
                            if (base == null) {
                                return null;
                            }
                            baseHolder[0] = base;
                            AssetSource layered = layerModernAssets(base, selection, List.of());
                            layeredHolder[0] = layered;
                            loadModernTranslations(layered);
                            alkaline.renderer.world.ModernBlockPalette pal =
                                    alkaline.renderer.world.ModernBlockPalette.load(layered, version);
                            builtPalette[0] = pal;
                            return alkaline.renderer.vulkan.world.WorldRenderer.loadTextures(layered, pal.textures());
                        } catch (IOException | RuntimeException failure) {
                            System.err.println("Alkaline: " + version.displayName() + " world rendering unavailable ("
                                    + failure.getMessage() + "); falling back to HUD preview.");
                            return null;
                        }
                    }, runnable -> Thread.ofVirtual().name("alkaline-modern-textures").start(runnable));

            alkaline.client.servers.ServerAddress address = alkaline.client.servers.ServerAddress.parse(typed);
            alkaline.client.servers.ServerAddress target = address.resolve();
            alkaline.client.account.MinecraftSession account = services.accounts().session();
            String username = account != null ? account.profile().name() : "Player";
            boolean online = account != null && !account.accessToken().isEmpty();
            alkaline.game.net.Login.SessionJoin join = !online ? null
                    : hash -> new alkaline.client.account.SessionService().join(account, hash);
            alkaline.protocol.modern.ModernSession session = alkaline.protocol.modern.ModernSession.connect(
                    version, target.host(), target.port(), address.host(), username,
                    online ? profileId(account.profile().uuid()) : null, join,
                    modernPolicy(typed, attempt), alkaline.protocol.modern.ClientOptions.defaults(
                            config.snapshot().get(ClientSettings.WORLD_RENDER_DISTANCE)),
                    cookies);
            alkaline.renderer.vulkan.world.WorldRenderer.Textures textures = modernTextures.join();
            openedBase = baseHolder[0];
            layeredAssets = layeredHolder[0];
            alkaline.renderer.world.ModernBlockPalette modernPalette = builtPalette[0];

            // If the server pushed one or more resource packs during configuration, layer them on top now.
            List<Path> configServerPacks;
            synchronized (modernServerPacks) {
                configServerPacks = List.copyOf(modernServerPacks.values());
            }
            if (!configServerPacks.isEmpty() && openedBase != null) {
                AssetSource repacked = layerModernAssets(openedBase, selection, configServerPacks);
                try {
                    loadModernTranslations(repacked);
                    alkaline.renderer.world.ModernBlockPalette nextPalette =
                            alkaline.renderer.world.ModernBlockPalette.load(repacked, version);
                    alkaline.renderer.vulkan.world.WorldRenderer.Textures nextTextures =
                            alkaline.renderer.vulkan.world.WorldRenderer.loadTextures(repacked, nextPalette.textures());
                    if (layeredAssets != null && layeredAssets != openedBase) {
                        try { layeredAssets.close(); } catch (IOException ignored) {}
                    }
                    layeredAssets = repacked;
                    modernPalette = nextPalette;
                    textures = nextTextures;
                } catch (RuntimeException failure) {
                    System.err.println("Alkaline: server pack reload failed (" + failure.getMessage() + ")");
                    if (repacked != openedBase) {
                        try { repacked.close(); } catch (IOException ignored) {}
                    }
                }
            }
            if (attempt != joinAttempt.get()) {
                session.close();
                closeModernAssets(layeredAssets, openedBase);
                return;
            }
            AssetSource viewBase = openedBase;
            AssetSource viewAssets = layeredAssets;
            alkaline.renderer.world.ModernBlockPalette viewPalette = modernPalette;
            alkaline.renderer.vulkan.world.WorldRenderer.Textures viewTextures = textures;
            mainThreadTasks.add(() -> startModern(session, attempt, viewBase, viewAssets, viewPalette, viewTextures));
        } catch (alkaline.protocol.modern.ModernLogin.TransferException transfer) {
            closeModernAssets(layeredAssets, openedBase);
            if (attempt == joinAttempt.get()) {
                String nextTarget = transfer.host() + ":" + transfer.port();
                alkaline.client.servers.ServerStatus status = services.pinger().detect(nextTarget);
                if (attempt != joinAttempt.get()) {
                    return;
                }
                if (status.online() && !status.compatible()) {
                    refuseUnsupported(nextTarget, attempt, status);
                    return;
                }
                String nextRelease = status.online()
                        ? alkaline.version.VersionData.release(alkaline.version.Family.MODERN, status.protocol()) : null;
                if (nextRelease != null) {
                    joinedAddress = nextTarget;
                    connectModern(nextTarget, attempt, nextRelease, transfer.cookies());
                } else {
                    connect(nextTarget, attempt, false);
                }
            }
        } catch (java.io.IOException | RuntimeException failure) {
            closeModernAssets(layeredAssets, openedBase);
            if (attempt == joinAttempt.get()) {
                String reason = failure.getMessage();
                ui.post(() -> {
                    menu.left(reason == null ? failure.getClass().getSimpleName() : reason);
                    return kotlin.Unit.INSTANCE;
                });
            }
        }
    }

    /** Opens the modern release's client jar layered over its hashed launcher/cached asset index. */
    private AssetSource openModernBaseAssets(Path jar, alkaline.version.VersionData version, int attempt)
            throws IOException {
        if (jar == null) {
            return null;
        }
        AssetSource jarSource = new ZipAssetSource(jar);
        AssetSource index = VersionAssets.openAssetIndex(version, options.assetsDirectory(), minecraftDirectory,
                alkalineDirectory, () -> attempt != joinAttempt.get());
        return index == null ? jarSource : AssetSource.layered(jarSource, index);
    }

    private AssetSource layerModernAssets(AssetSource base, String selection, List<Path> serverPackPaths) {
        java.util.List<alkaline.renderer.asset.ResourcePacks.Pack> packs = new java.util.ArrayList<>();
        // Server packs sit above user resource packs, newest first.
        for (int i = serverPackPaths.size() - 1; i >= 0; i--) {
            Path file = serverPackPaths.get(i);
            packs.add(new alkaline.renderer.asset.ResourcePacks.Pack("server/" + file.getFileName(), file,
                    "Server resource pack", "", null, alkaline.renderer.asset.ResourcePacks.FORMAT));
        }
        packs.addAll(selected(selection));
        return packs.isEmpty() ? base : alkaline.renderer.asset.ResourcePacks.layer(packs, base);
    }

    private static void closeModernAssets(AssetSource layered, AssetSource base) {
        if (layered != null && layered != base) {
            try { layered.close(); } catch (IOException ignored) {}
        }
        if (base != null) {
            try { base.close(); } catch (IOException ignored) {}
        }
    }

    /** Rebuilds modern assets, translations, textures, HUD sprites and ModernGameView after a pack push/pop/apply. */
    private void reloadModernResourcePacks(String selection) {
        ModernPlay active = modern;
        AssetSource base = modernVanillaAssets;
        if (active == null || base == null) {
            return;
        }
        List<Path> serverList;
        synchronized (modernServerPacks) {
            serverList = List.copyOf(modernServerPacks.values());
        }
        int reload = modernPackReload.incrementAndGet();
        alkaline.version.VersionData version = active.session().version();
        Thread.ofPlatform().name("alkaline-modern-pack-reload").daemon().start(() -> {
            AssetSource layered = layerModernAssets(base, selection, serverList);
            try {
                loadModernTranslations(layered);
                alkaline.renderer.world.ModernBlockPalette nextPalette =
                        alkaline.renderer.world.ModernBlockPalette.load(layered, version);
                alkaline.renderer.vulkan.world.WorldRenderer.Textures nextTextures =
                        alkaline.renderer.vulkan.world.WorldRenderer.loadTextures(layered, nextPalette.textures());
                if (reload != modernPackReload.get()) {
                    if (layered != base) {
                        layered.close();
                    }
                    return;
                }
                mainThreadTasks.add(() -> {
                    if (modern != active || reload != modernPackReload.get()) {
                        if (layered != base) {
                            try { layered.close(); } catch (IOException ignored) {}
                        }
                        return;
                    }
                    AssetSource previous = modernAssets;
                    modernAssets = layered;
                    audio.assets(GameSounds.assets(layered));
                    alkaline.ui.hud.HudSprites nextSprites = new alkaline.ui.hud.HudSprites(layered);
                    ModernItemCatalog nextCatalog = new ModernItemCatalog(version, layered, nextSprites);
                    modernCatalog = nextCatalog;
                    modernHud = new ModernHudBridge(nextCatalog);
                    if (hudGlint != null) {
                        hudGlint.modernCatalog(nextCatalog);
                    }
                    if (background instanceof ModernGameView old) {
                        try {
                            ModernGameView[] createdView = new ModernGameView[1];
                            renderer.batchUploads(() -> {
                                try {
                                    createdView[0] = new ModernGameView(renderer, layered, nextPalette, nextTextures,
                                            active, skins, nextCatalog, config::snapshot);
                                } catch (IOException failure) {
                                    throw new java.io.UncheckedIOException(failure);
                                }
                            });
                            createdView[0].inherit(old);
                            old.close();
                            background = createdView[0];
                            applyHardwareTuning();
                        } catch (RuntimeException failure) {
                            System.err.println("Modern world reload failed: " + failure.getMessage());
                        }
                    }
                    if (previous != null && previous != base) {
                        try { previous.close(); } catch (IOException ignored) {}
                    }
                    ui.post(() -> {
                        menu.setHudSprites(nextSprites);
                        return kotlin.Unit.INSTANCE;
                    });
                });
            } catch (IOException | RuntimeException failure) {
                System.err.println("Alkaline: modern pack reload failed: " + failure.getMessage());
                if (layered != base) {
                    try { layered.close(); } catch (IOException ignored) {}
                }
            }
        });
    }

    private static void loadModernTranslations(AssetSource source) {
        try (java.io.InputStream in = source.open("assets/minecraft/lang/en_us.json")) {
            if (in == null) {
                return;
            }
            Object parsed = alkaline.config.Json.parse(new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8));
            if (parsed instanceof java.util.Map<?, ?> raw) {
                java.util.Map<String, String> map = new java.util.HashMap<>(raw.size() * 2);
                for (var entry : raw.entrySet()) {
                    if (entry.getKey() instanceof String k && entry.getValue() instanceof String v) {
                        map.put(k, v);
                    }
                }
                alkaline.protocol.modern.Text.setTranslations(map);
            }
        } catch (IOException | RuntimeException ignored) {
            // Optional language table.
        }
    }

    private alkaline.protocol.modern.ServerPolicy modernPolicy(String serverAddress, int attempt) {
        return new alkaline.protocol.modern.ServerPolicy() {
            @Override
            public boolean acceptCodeOfConduct(String text) {
                if (text != null && !text.isBlank()) {
                    notifyPlayer("Server code of conduct", text.strip(), alkaline.ui.hud.Notification.Kind.INFO);
                }
                return true;
            }

            @Override
            public PackAnswer resourcePack(java.util.UUID id, String url, String hash, boolean required, String prompt) {
                if (!ServerPacks.downloadable(url)) {
                    return PackAnswer.INVALID_URL;
                }
                alkaline.client.servers.ServerEntry entry = services.servers().find(serverAddress);
                alkaline.client.servers.ServerEntry.Packs mode = entry == null
                        ? alkaline.client.servers.ServerEntry.Packs.PROMPT : entry.packs();
                boolean accepted;
                if (mode == alkaline.client.servers.ServerEntry.Packs.ENABLED) {
                    accepted = true;
                } else if (mode == alkaline.client.servers.ServerEntry.Packs.DISABLED) {
                    accepted = false;
                } else {
                    String name = entry != null ? entry.name() : serverAddress;
                    java.util.concurrent.CompletableFuture<Boolean> choice = new java.util.concurrent.CompletableFuture<>();
                    ui.post(() -> {
                        menu.offerServerPack(name, use -> {
                            choice.complete(use);
                            return kotlin.Unit.INSTANCE;
                        });
                        return kotlin.Unit.INSTANCE;
                    });
                    while (!choice.isDone()) {
                        if (attempt != joinAttempt.get()) {
                            return PackAnswer.DECLINED;
                        }
                        try {
                            accepted = choice.get(100, java.util.concurrent.TimeUnit.MILLISECONDS);
                            break;
                        } catch (java.util.concurrent.TimeoutException waiting) {
                            // Poll joinAttempt while user decides.
                        } catch (InterruptedException interrupted) {
                            Thread.currentThread().interrupt();
                            return PackAnswer.DECLINED;
                        } catch (java.util.concurrent.ExecutionException ignored) {
                            return PackAnswer.DECLINED;
                        }
                    }
                    accepted = choice.getNow(false);
                    if (entry != null) {
                        services.servers().replace(entry, entry.withPacks(accepted
                                ? alkaline.client.servers.ServerEntry.Packs.ENABLED
                                : alkaline.client.servers.ServerEntry.Packs.DISABLED));
                    }
                }
                if (!accepted) {
                    return PackAnswer.DECLINED;
                }
                try {
                    Path cached = serverPacks.cached(hash);
                    if (cached == null) {
                        alkaline.client.account.MinecraftSession account = services.accounts().session();
                        String user = account != null ? account.profile().name() : "Player";
                        String uuid = account != null ? account.profile().uuid() : "";
                        int[] shown = {-1};
                        serverPackProgress("Downloading server pack", -1f);
                        cached = serverPacks.download(url, hash, user, uuid, (received, total) -> {
                            int step = total > 0 ? (int) (received * 100 / total) : (int) (received >> 20);
                            if (step != shown[0]) {
                                shown[0] = step;
                                serverPackProgress(total > 0 ? "Downloading server pack"
                                        : "Downloading server pack · " + step + " MB",
                                        total > 0 ? step / 100f : -1f);
                            }
                        }, () -> attempt != joinAttempt.get());
                        serverPackProgress(null, 0f);
                    }
                    if (cached != null) {
                        synchronized (modernServerPacks) {
                            modernServerPacks.put(id, cached);
                        }
                        if (modern != null) {
                            mainThreadTasks.add(() -> reloadModernResourcePacks(appliedPacks));
                        }
                        return PackAnswer.SUCCESSFULLY_LOADED;
                    }
                    return PackAnswer.FAILED_DOWNLOAD;
                } catch (IOException | RuntimeException failure) {
                    serverPackProgress(null, 0f);
                    return PackAnswer.FAILED_DOWNLOAD;
                }
            }

            @Override
            public void resourcePackPop(java.util.UUID id) {
                boolean changed;
                synchronized (modernServerPacks) {
                    if (id == null) {
                        changed = !modernServerPacks.isEmpty();
                        modernServerPacks.clear();
                    } else {
                        changed = modernServerPacks.remove(id) != null;
                    }
                }
                if (changed && modern != null) {
                    mainThreadTasks.add(() -> reloadModernResourcePacks(appliedPacks));
                }
            }
        };
    }

    /** A profile id from Mojang's undashed hex. */
    private static java.util.UUID profileId(String hex) {
        return new java.util.UUID(Long.parseUnsignedLong(hex.substring(0, 16), 16),
                Long.parseUnsignedLong(hex.substring(16, 32), 16));
    }

    private void startModern(alkaline.protocol.modern.ModernSession session, int attempt,
                             AssetSource baseAssets, AssetSource layeredAssets,
                             alkaline.renderer.world.ModernBlockPalette modernPalette,
                             alkaline.renderer.vulkan.world.WorldRenderer.Textures modernTextures) {
        if (attempt != joinAttempt.get()) {
            session.close();
            closeModernAssets(layeredAssets, baseAssets);
            return;
        }
        modernVanillaAssets = baseAssets;
        modernAssets = layeredAssets;
        alkaline.ui.hud.HudSprites modernSprites = layeredAssets != null
                ? new alkaline.ui.hud.HudSprites(layeredAssets) : null;
        if (modernSprites != null) {
            audio.assets(GameSounds.assets(layeredAssets));
            ui.post(() -> {
                menu.setHudSprites(modernSprites);
                return kotlin.Unit.INSTANCE;
            });
        }
        ModernItemCatalog catalog = layeredAssets != null
                ? new ModernItemCatalog(session.version(), layeredAssets, modernSprites) : null;
        modernCatalog = catalog;
        if (hudGlint != null) {
            hudGlint.modernCatalog(catalog);
        }
        modernHud = new ModernHudBridge(catalog);
        ModernPlay created = new ModernPlay(session, reason -> mainThreadTasks.add(() -> endGame(reason)),
                new ModernPlay.Life() {
                    @Override
                    public void died(boolean hardcore) {
                        ui.post(() -> {
                            menu.died(0, hardcore);
                            return kotlin.Unit.INSTANCE;
                        });
                    }

                    @Override
                    public void alive() {
                        ui.post(() -> {
                            menu.alive();
                            return kotlin.Unit.INSTANCE;
                        });
                    }
                }, audio);
        created.onTabComplete(matches -> ui.post(() -> {
            menu.getChat().completed(matches);
            return kotlin.Unit.INSTANCE;
        }));
        created.onContainerOpened(() -> {
            publishHud(config.snapshot());
            ui.post(() -> {
                menu.openWindow();
                return kotlin.Unit.INSTANCE;
            });
        });
        created.onContainerClosed(() -> {
            publishHud(config.snapshot());
            ui.post(() -> {
                menu.inventoryClosedByServer();
                return kotlin.Unit.INSTANCE;
            });
        });
        created.onSignEditorOpened(lines -> ui.post(() -> {
            menu.openSign(java.util.List.of(lines));
            return kotlin.Unit.INSTANCE;
        }));
        created.onResourcePackPopped(id -> {
            boolean changed;
            synchronized (modernServerPacks) {
                if (id == null) {
                    changed = !modernServerPacks.isEmpty();
                    modernServerPacks.clear();
                } else {
                    changed = modernServerPacks.remove(id) != null;
                }
            }
            if (changed) {
                reloadModernResourcePacks(appliedPacks);
            }
        });
        created.onTransfer(transfer -> transferModern(transfer));
        modern = created;
        inGame = true;
        boolean hasWorldView = false;
        if (layeredAssets != null && modernPalette != null && modernTextures != null) {
            try {
                ModernGameView[] createdView = new ModernGameView[1];
                renderer.batchUploads(() -> {
                    try {
                        createdView[0] = new ModernGameView(renderer, layeredAssets, modernPalette, modernTextures,
                                created, skins, catalog, config::snapshot);
                    } catch (IOException failure) {
                        throw new java.io.UncheckedIOException(failure);
                    }
                });
                menuBackground = background;
                background = createdView[0];
                applyHardwareTuning();
                worldShown = false;
                loggedInNanos = System.nanoTime();
                if (menuBackground != null) {
                    compositor.hold(menuBackground);
                }
                hasWorldView = true;
            } catch (RuntimeException failure) {
                System.err.println("Alkaline: could not build " + session.version().displayName()
                        + " world view (" + failure.getMessage() + "); keeping HUD preview.");
            }
        }
        if (!hasWorldView) {
            worldShown = true;
            ui.post(() -> {
                menu.joined();
                return kotlin.Unit.INSTANCE;
            });
        }
    }

    private void transferModern(alkaline.protocol.modern.ModernSession.Transfer transfer) {
        String nextTarget = transfer.host() + ":" + transfer.port();
        String currentRelease = modern != null ? modern.session().version().id() : null;
        int nextAttempt = joinAttempt.incrementAndGet();
        mainThreadTasks.add(() -> {
            endGame(null);
            joinedAddress = nextTarget;
            ui.post(() -> {
                menu.setConnectStatus("Transferring...");
                return kotlin.Unit.INSTANCE;
            });
            Thread.ofVirtual().name("alkaline-transfer").start(() -> {
                alkaline.client.servers.ServerStatus status = services.pinger().detect(nextTarget);
                if (nextAttempt != joinAttempt.get()) {
                    return;
                }
                if (status.online() && !status.compatible()) {
                    refuseUnsupported(nextTarget, nextAttempt, status);
                    return;
                }
                String detected = status.online()
                        ? alkaline.version.VersionData.release(alkaline.version.Family.MODERN, status.protocol()) : null;
                String targetRelease = detected != null ? detected : currentRelease;
                if (targetRelease != null) {
                    connectModern(nextTarget, nextAttempt, targetRelease, transfer.cookies());
                } else {
                    connect(nextTarget, nextAttempt, false);
                }
            });
        });
    }

    /** The client relights block changes as vanilla does, with the renderer's 1.8.9 block table. */
    private static final alkaline.game.world.ClientWorld.LightRules LIGHT_RULES =
            new alkaline.game.world.ClientWorld.LightRules() {
                @Override
                public int opacity(int id) {
                    return id < 256 ? alkaline.renderer.world.vanilla.Blocks189.opacity(id) : 0;
                }

                @Override
                public int emission(int id) {
                    return id < 256 ? alkaline.renderer.world.vanilla.Blocks189.light(id) : 0;
                }
            };

    /**
     * Replay recording, opt in for now with {@code -Dalkaline.replay.dir=<folder>}: each join records to its own
     * {@code .akr} file there (see ReplayFormat). Null when off or when the file cannot be created.
     */
    private static alkaline.game.replay.ReplayWriter startReplay(String server, String player) {
        String folder = System.getProperty("alkaline.replay.dir");
        if (folder == null || folder.isBlank()) {
            return null;
        }
        try {
            java.nio.file.Path directory = java.nio.file.Path.of(folder);
            java.nio.file.Files.createDirectories(directory);
            String stamp = java.time.LocalDateTime.now().format(
                    java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd_HH-mm-ss"));
            String safe = server.replaceAll("[^A-Za-z0-9._-]", "_");
            return new alkaline.game.replay.ReplayWriter(directory.resolve(stamp + "_" + safe + ".akr"),
                    System.nanoTime(), System.currentTimeMillis(), server, player);
        } catch (java.io.IOException | RuntimeException failure) {
            System.err.println("Alkaline: replay recording is off: " + failure.getMessage());
            return null;
        }
    }

    private static void closeReplay(alkaline.game.replay.ReplayWriter replay) {
        if (replay != null) {
            try {
                replay.close();
            } catch (java.io.IOException failure) {
                System.err.println("Alkaline: the replay could not be finished: " + failure.getMessage());
            }
        }
    }

    private void startGame(alkaline.game.net.ServerSession session, int attempt, PreparedWorld prepared,
                           alkaline.game.replay.ReplayWriter replay) {
        BlockPalette palette = ensurePalette();
        if (attempt != joinAttempt.get() || palette == null) {
            session.close();
            closeReplay(replay);
            services.worldServer().stopAsync();
            if (palette == null) {
                ui.post(() -> {
                    menu.left("Vanilla 1.8.9 assets are needed to draw the world.");
                    return kotlin.Unit.INSTANCE;
                });
            }
            return;
        }
        PlaySession created = new PlaySession(session, chatText != null ? chatText : ChatText.load(assets),
                reason -> mainThreadTasks.add(() -> endGame(reason)));
        created.replay(replay);
        created.sounds(new GameSounds(audio));
        try {
            GameView view = batched(() -> new GameView(renderer, assets, palette, worldTextures(prepared), created,
                    skins, itemCatalog, config::snapshot));
            created.view(view);
            created.onWindowClosedByServer(() -> ui.post(() -> {
                menu.inventoryClosedByServer();
                return kotlin.Unit.INSTANCE;
            }));
            created.onWindowOpenedByServer(() -> {
                publishHud(config.snapshot());
                ui.post(() -> {
                    menu.openWindow();
                    return kotlin.Unit.INSTANCE;
                });
            });
            created.onSignEditorOpened(lines -> ui.post(() -> {
                menu.openSign(java.util.List.of(lines));
                return kotlin.Unit.INSTANCE;
            }));
            created.onChat(plugins::chat);
            created.onPluginMessage(plugins::message);
            created.movementFilter(input -> {
                alkaline.plugin.Movement moved = plugins.movement(input.forward(), input.strafe(), input.jump(),
                        input.sneak(), input.sprint());
                return moved == null ? input : new alkaline.game.player.LocalPlayer.Input(moved.getForward(),
                        moved.getStrafe(), moved.getJump(), moved.getSneak(), moved.getSprint());
            });
            created.onTabComplete(matches -> ui.post(() -> {
                menu.getChat().completed(matches);
                return kotlin.Unit.INSTANCE;
            }));
            created.onResourcePackOffered((url, hash) -> serverPackOffered(created, url, hash));
            created.onDeath((score, hardcore) -> ui.post(() -> {
                menu.died(score, hardcore);
                return kotlin.Unit.INSTANCE;
            }));
            created.onAlive(() -> ui.post(() -> {
                menu.alive();
                return kotlin.Unit.INSTANCE;
            }));
            session.sendClientSettings("en_US", config.snapshot().get(ClientSettings.WORLD_RENDER_DISTANCE));
            play = created;
            inGame = true;
            plugins.joined(joinedAddress);
            menuBackground = background;
            background = view;
            applyHardwareTuning();
            worldShown = false;
            loggedInNanos = System.nanoTime();
            if (menuBackground != null) {
                compositor.hold(menuBackground);
            }
        } catch (java.io.IOException | RuntimeException failure) {
            created.close();
            services.worldServer().stopAsync();
            ui.post(() -> {
                menu.left(failure.getMessage());
                return kotlin.Unit.INSTANCE;
            });
        }
    }

    /** A chat line the player sends: true when a plugin's command handled it (render thread). */
    private boolean pluginCommand(String line) {
        return plugins.command(line);
    }

    private interface ViewFactory {
        GameView create() throws IOException;
    }

    /**
     * Builds a game view with its dozens of model and texture uploads in one GPU submission (see
     * {@link VulkanRenderer#batchUploads}); one wait instead of one per upload keeps the joining card moving.
     */
    private GameView batched(ViewFactory factory) throws IOException {
        GameView[] view = new GameView[1];
        try {
            renderer.batchUploads(() -> {
                try {
                    view[0] = factory.create();
                } catch (IOException failure) {
                    throw new java.io.UncheckedIOException(failure);
                }
            });
        } catch (java.io.UncheckedIOException failure) {
            throw failure.getCause();
        }
        return view[0];
    }

    /** Leaves the game (or reports that it ended) and restores the menu. Render thread, outside frames. */
    private void endGame(String reason) {
        audio.stopAll();
        // A singleplayer world saves and stops with its session (a no-op after multiplayer).
        services.worldServer().stopAsync();
        // Minecraft.loadWorld(null) clears the server's pack: stop its download and drop it from the assets.
        serverPackRound.incrementAndGet();
        if (serverPack != null) {
            serverPack = null;
            reloadResourcePacks(appliedPacks);
        }
        if (play != null) {
            plugins.left(reason == null ? null : chatText(reason));
            compositor.cancelHandOff();
            worldShown = false;
            play.close();
            play = null;
            inGame = false;
            if (background instanceof GameView view) {
                view.close();
            }
            background = menuBackground != null ? menuBackground
                    : createBackground(config.snapshot().get(ClientSettings.MENU_BACKGROUND), null);
            menuBackground = null;
        }
        if (modern != null) {
            modernPackReload.incrementAndGet();
            compositor.cancelHandOff();
            worldShown = false;
            inGame = false;
            modern.close();
            modern = null;
            modernHud = null;
            modernCatalog = null;
            synchronized (modernServerPacks) {
                modernServerPacks.clear();
            }
            if (hudGlint != null) {
                hudGlint.modernCatalog(null);
            }
            if (assets != null) {
                audio.assets(GameSounds.assets(assets));
            }
            alkaline.ui.hud.HudSprites restoreSprites = legacyHudSprites;
            if (restoreSprites != null) {
                ui.post(() -> {
                    menu.setHudSprites(restoreSprites);
                    return kotlin.Unit.INSTANCE;
                });
            }
            if (background instanceof ModernGameView view) {
                view.close();
                background = menuBackground != null ? menuBackground
                        : createBackground(config.snapshot().get(ClientSettings.MENU_BACKGROUND), null);
                menuBackground = null;
            }
            AssetSource closeLayered = modernAssets;
            AssetSource closeBase = modernVanillaAssets;
            modernAssets = null;
            modernVanillaAssets = null;
            closeModernAssets(closeLayered, closeBase);
        }
        captureMouse(false);
        String shown = reason == null ? null : chatText(reason);
        ui.post(() -> {
            menu.left(shown);
            return kotlin.Unit.INSTANCE;
        });
    }

    /** Plain text of a chat component (kick messages), via the server list's formatter without § codes. */
    private static String chatText(String json) {
        try {
            StringBuilder text = new StringBuilder();
            alkaline.client.servers.ServerPinger.flatten(alkaline.config.Json.parse(json), "", text);
            return text.toString().replaceAll("§.", "").strip();
        } catch (RuntimeException notJson) {
            return json;
        }
    }

    private void captureMouse(boolean capture) {
        if (capture != mouseCaptured) {
            if (!org.lwjgl.sdl.SDLMouse.SDL_SetWindowRelativeMouseMode(window.handle(), capture)) {
                System.err.println("Relative mouse mode unavailable: " + org.lwjgl.sdl.SDLError.SDL_GetError());
            }
            mouseCaptured = capture;
            textInput(!capture);
            if (!capture) {
                ui.pointerMoved(mouseX * pixelScaleX(), mouseY * pixelScaleY());
            }
        }
    }

    /** How long the menu cross-fades into the world, and the longest the menu waits for the world to be ready. */
    private static final long WORLD_FADE_NANOS = 600_000_000L;
    private static final long WORLD_WAIT_NANOS = 6_000_000_000L;

    /**
     * Shows the world once {@link GameView#ready} (or after {@link #WORLD_WAIT_NANOS}, so an empty or slow world
     * still opens): the compositor cross-fades from the menu background while the joining card fades out.
     */
    private void revealWorld() {
        if ((play == null && modern == null) || worldShown) {
            return;
        }
        boolean ready = background.ready();
        long waited = System.nanoTime() - loggedInNanos;
        if (!ready && waited < WORLD_WAIT_NANOS) {
            return;
        }
        worldShown = true;
        System.out.printf("World shown %d ms after login%s%n", waited / 1_000_000L, ready ? "" : " (not ready yet)");
        compositor.release(compositor.uiPresented() ? WORLD_FADE_NANOS : 1L);
        ui.post(() -> {
            menu.joined();
            return kotlin.Unit.INSTANCE;
        });
    }

    /** Whether the menu background still draws: over the unseen world until it is shown, then in the cross-fade. */
    private boolean menuBackgroundDrawn() {
        return (play != null || modern != null) && menuBackground != null && compositor.handingOff();
    }


    private boolean renderFrame(float partialTick) {
        captureMouse((play != null || modern != null) && menu.gameHasInput());
        advanceLoading();
        applySettings();
        revealWorld();
        ui.checkHealthy();
        if ((play != null || modern != null) && worldShown && !compositor.handingOff() && menuBackground != null) {
            menuBackground.close();
            menuBackground = null;
        }
        SdlWindow.PixelSize size = window.pixelSize();
        boolean menuGlass = config.snapshot().get(ClientSettings.MENU_GLASS);
        compositor.update(size.width(), size.height(), background != null && background.needsDepth(),
                menuGlass, compositor.uiPresented() ? background : null);
        if (hudGlint != null) {
            hudGlint.update(compositor);
        }
        if (background != null) {
            background.beforeFrame(size.width(), size.height());
        }
        if (menuBackgroundDrawn()) {
            menuBackground.beforeFrame(size.width(), size.height());
        }
        if (play != null) {
            // SoundManager.setListener: the player's interpolated eyes and look, every frame.
            alkaline.game.player.LocalPlayer self = play.player();
            if (BENCHMARK_TURN != 0f) {
                long now = System.nanoTime();
                self.yaw += lastTurnNanos == 0L ? 0f : BENCHMARK_TURN * (now - lastTurnNanos) * 1e-9f;
                lastTurnNanos = now;
            }
            audio.listener(self.eyeX(partialTick), self.eyeY(partialTick), self.eyeZ(partialTick), self.yaw, self.pitch);
        } else if (modern != null) {
            audio.listener(modern.eyeX(partialTick), modern.eyeY(partialTick), modern.eyeZ(partialTick),
                    modern.yaw(), modern.pitch());
        }
        VulkanFrame frame = renderer.acquireFrame();
        if (frame == null) {
            return false;
        }
        if ((play != null || modern != null) && !worldShown && !compositor.handingOff()) {
            if (background instanceof GameView view) {
                view.preload(frame); // nothing draws the world (the loading screen is still up), but it streams in
            } else if (background instanceof ModernGameView view) {
                view.preload(frame);
            }
        }
        ConfigSnapshot settings = config.snapshot();
        applyUiRate(settings);
        // Until the first UI frame (the opaque loading screen) is on screen, show only the clear color, so the
        // background never flashes in before the loading screen.
        compositor.clearColor(themeSurface(settings.get(ClientSettings.INTERFACE_THEME)));
        compositor.liquidGlass(settings.get(ClientSettings.GLASS_STYLE) == ClientSettings.GlassStyle.LIQUID);
        compositor.prepare(frame, compositor.uiPresented() ? background : null, partialTick,
                settings.get(ClientSettings.MENU_GLASS));
        // The theme surface, so the first frames match the loading screen.
        float[] surface = themeSurface(settings.get(ClientSettings.INTERFACE_THEME));
        renderer.gpuMark(frame, gpuBlur);
        frame.beginMainPass(surface[0], surface[1], surface[2], 1f);
        compositor.drawBackdrop(frame);
        renderer.gpuMark(frame, gpuBackdrop);
        compositor.drawUi(frame);
        renderer.gpuMark(frame, gpuUi);
        if (hudGlint != null) {
            hudGlint.draw(frame, compositor, System.currentTimeMillis());
        }
        frames++;
        if (options.screenshot() != null && !captureRequested
                && System.nanoTime() - startNanos >= options.screenshotDelayMillis() * 1_000_000L) {
            captureRequested = renderer.captureNextFrame(this::saveScreenshotAndExit);
        }
        renderer.endFrame();
        if (running) { // the screenshot frame encodes a PNG inside endFrame; it is not a representative frame
            stats.framePresented();
            fps.frame(System.nanoTime());
        }
        return true;
    }

    /** Linear RGB of the theme's surface color; recomputed only when the theme changes. */
    private float[] themeSurface(ClientSettings.Theme theme) {
        if (theme != surfaceTheme) {
            int argb = AlkalineThemes.palette(theme).getSurface();
            surfaceLinear[0] = srgbToLinear(argb >> 16 & 0xFF);
            surfaceLinear[1] = srgbToLinear(argb >> 8 & 0xFF);
            surfaceLinear[2] = srgbToLinear(argb & 0xFF);
            surfaceTheme = theme;
        }
        return surfaceLinear;
    }

    private static float srgbToLinear(int channel) {
        float c = channel / 255f;
        return c <= 0.04045f ? c / 12.92f : (float) Math.pow((c + 0.055f) / 1.055f, 2.4f);
    }

    private void applySettings() {
        ConfigSnapshot snapshot = config.snapshot();
        if (snapshot == appliedSettings) {
            return;
        }
        if (loaded && appliedSettings != null
                && appliedSettings.get(ClientSettings.MENU_BACKGROUND) != snapshot.get(ClientSettings.MENU_BACKGROUND)) {
            if (play == null && modern == null) {
                background.close();
                background = createBackground(snapshot.get(ClientSettings.MENU_BACKGROUND), null);
            } else if (menuBackground != null) {
                // In game the world is the background; the menu's waits for the player to leave.
                compositor.cancelHandOff();
                menuBackground.close();
                menuBackground = createBackground(snapshot.get(ClientSettings.MENU_BACKGROUND), null);
            }
        }
        if (snapshot.get(ClientSettings.VIDEO_FULLSCREEN) != fullscreen) {
            fullscreen = snapshot.get(ClientSettings.VIDEO_FULLSCREEN);
            if (!SDLVideo.SDL_SetWindowFullscreen(window.handle(), fullscreen)) {
                System.err.println("Fullscreen unavailable: " + org.lwjgl.sdl.SDLError.SDL_GetError());
            }
        }
        if (appliedSettings != null && appliedSettings.get(ClientSettings.VIDEO_VSYNC) != snapshot.get(ClientSettings.VIDEO_VSYNC)) {
            renderer.presentMode(presentMode(snapshot.get(ClientSettings.VIDEO_VSYNC), window.xwayland()));
        }
        if (appliedSettings != null
                && appliedSettings.get(ClientSettings.HARDWARE_PROFILE) != snapshot.get(ClientSettings.HARDWARE_PROFILE)) {
            if (hardwareTuner.setSelectedProfile(snapshot.get(ClientSettings.HARDWARE_PROFILE), System.nanoTime())) {
                applyHardwareTuning();
            } else {
                String status = hardwareTuner.statusLabel();
                if (!status.equals(lastHardwareStatus)) {
                    lastHardwareStatus = status;
                    ui.post(() -> {
                        menu.setHardwareStatus(status);
                        return kotlin.Unit.INSTANCE;
                    });
                }
            }
        }
        appliedSettings = snapshot;
        GameSounds.volumes(audio, snapshot);
        float density = density(window.pixelSize());
        if (density != uiDensity) {
            uiDensity = density;
            SdlWindow.PixelSize size = window.pixelSize();
            ui.resize(size.width(), size.height(), density);
        }
        panoramaSettings = new PanoramaSettings(
                snapshot.get(ClientSettings.PANORAMA_SAMPLES), snapshot.get(ClientSettings.PANORAMA_BLUR),
                snapshot.get(ClientSettings.PANORAMA_SPEED),
                snapshot.get(ClientSettings.PANORAMA_TOP_A), snapshot.get(ClientSettings.PANORAMA_BOTTOM_A),
                snapshot.get(ClientSettings.PANORAMA_TOP_B), snapshot.get(ClientSettings.PANORAMA_BOTTOM_B));
    }

    /**
     * Backgrounds are swapped outside frames; the panorama falls back to Blue Planet without vanilla assets.
     * {@code prepared}: world textures made off the render thread, or null to prepare them here if needed.
     */
    private MenuBackground createBackground(ClientSettings.Background choice, PreparedWorld prepared) {
        if (choice == ClientSettings.Background.FLUID) {
            FluidBackground fluid = new FluidBackground(renderer, this::fluidLook);
            HardwareTuning tuning = hardwareTuner.tuning();
            fluid.setQuality(tuning.fluidPressureIterations(), tuning.fluidMaxRows());
            return fluid;
        }
        if (choice == ClientSettings.Background.OVERWORLD && assets != null) {
            try {
                BlockPalette pal = ensurePalette();
                if (pal != null) {
                    MenuTerrain terrain = new MenuTerrain(1_8_9L);
                    return new OverworldBackground(renderer, worldTextures(prepared), pal, terrain,
                            terrain.eyeHeight(36.0), () -> worldSettings(config.snapshot()));
                }
            } catch (RuntimeException failure) {
                System.err.println("Overworld unavailable: " + failure.getMessage());
            }
        }
        if (choice == ClientSettings.Background.PANORAMA && assets != null) {
            try {
                return PanoramaBackground.load(renderer, assets, () -> panoramaSettings);
            } catch (IOException failure) {
                System.err.println("Panorama unavailable: " + failure.getMessage());
            }
        }
        return new BluePlanetBackground(renderer);
    }

    /**
     * The fluid background draws with the theme: on dark themes a near-white ink over the surface, on light
     * themes the primary color, as the original effect pairs white-on-black and blue-on-white (a little
     * stronger than the original there, since Monet primaries carry less chroma than its blue). Dither cells
     * follow the GUI scale so the pattern keeps its size on dense displays.
     */
    private FluidBackground.Look fluidLook() {
        ClientSettings.Theme theme = config.snapshot().get(ClientSettings.INTERFACE_THEME);
        int cell = Math.max(2, Math.round(uiDensity * 1.5f));
        if (fluidLook == null || theme != fluidLookTheme || cell != fluidLook.cellSize()) {
            ThemePalette palette = AlkalineThemes.palette(theme);
            fluidLook = new FluidBackground.Look(palette.getSurface(),
                    palette.getDark() ? palette.getOnSurface() : palette.getPrimary(),
                    palette.getDark() ? 0.28f : 0.34f, cell);
            fluidLookTheme = theme;
        }
        return fluidLook;
    }

    /** The packs a selection names, in its order; ids no longer found are skipped. */
    private java.util.List<alkaline.renderer.asset.ResourcePacks.Pack> selected(String selection) {
        java.util.List<String> ids = selection.lines().map(String::trim).filter(line -> !line.isEmpty()).toList();
        if (ids.isEmpty()) {
            return java.util.List.of();
        }
        java.util.Map<String, alkaline.renderer.asset.ResourcePacks.Pack> byId = new java.util.HashMap<>();
        for (alkaline.renderer.asset.ResourcePacks.Pack pack : alkaline.renderer.asset.ResourcePacks.scan(packFolders)) {
            byId.put(pack.id(), pack);
        }
        return ids.stream().map(byId::get).filter(Objects::nonNull).toList();
    }

    private static alkaline.ui.menu.ResourcePackInfo packInfo(alkaline.renderer.asset.ResourcePacks.Pack pack) {
        return new alkaline.ui.menu.ResourcePackInfo(pack.id(), pack.name(), pack.description(), pack.icon(),
                pack.compatible());
    }

    /**
     * The server offered a resource pack (NetHandlerPlayClient.handleResourcePack): a saved server's choice
     * applies, otherwise the player is asked. Render thread.
     */
    private void serverPackOffered(PlaySession session, String url, String hash) {
        if (!ServerPacks.downloadable(url)) {
            // level:// names a singleplayer world's pack, and Alkaline has no saves to read it from.
            System.out.println("[resource pack] cannot use " + url);
            session.resourcePackStatus(hash, alkaline.game.net.ServerSession.PACK_FAILED);
            return;
        }
        alkaline.client.servers.ServerList list = services.servers();
        alkaline.client.servers.ServerEntry entry = list.find(joinedAddress);
        switch (entry == null ? alkaline.client.servers.ServerEntry.Packs.PROMPT : entry.packs()) {
            case ENABLED -> useServerPack(session, url, hash);
            case DISABLED -> session.resourcePackStatus(hash, alkaline.game.net.ServerSession.PACK_DECLINED);
            case PROMPT -> {
                String name = entry != null ? entry.name() : joinedAddress;
                ui.post(() -> {
                    menu.offerServerPack(name, use -> {
                        mainThreadTasks.add(() -> serverPackAnswered(session, entry, use, url, hash));
                        return kotlin.Unit.INSTANCE;
                    });
                    return kotlin.Unit.INSTANCE;
                });
            }
        }
    }

    /** The player chose; a saved server remembers it (as vanilla saves the server list entry it came from). Render thread. */
    private void serverPackAnswered(PlaySession session, alkaline.client.servers.ServerEntry entry, boolean use,
            String url, String hash) {
        if (entry != null) {
            services.servers().replace(entry, entry.withPacks(use ? alkaline.client.servers.ServerEntry.Packs.ENABLED
                    : alkaline.client.servers.ServerEntry.Packs.DISABLED));
        }
        if (play != session) {
            return;
        }
        if (use) {
            useServerPack(session, url, hash);
        } else {
            session.resourcePackStatus(hash, alkaline.game.net.ServerSession.PACK_DECLINED);
        }
    }

    /**
     * Accepts the pack, fetches it off the render thread (or reuses the stored copy whose hash matches), layers it
     * over the player's packs, and reports loaded or failed. Render thread.
     */
    private void useServerPack(PlaySession session, String url, String hash) {
        session.resourcePackStatus(hash, alkaline.game.net.ServerSession.PACK_ACCEPTED);
        int round = serverPackRound.incrementAndGet();
        serverPackProgress("Downloading server pack", -1f);
        alkaline.client.account.MinecraftSession account = services.accounts().session();
        String username = account != null ? account.profile().name() : "Player";
        String uuid = account != null ? account.profile().uuid() : "";
        Thread.ofVirtual().name("alkaline-server-pack").start(() -> {
            try {
                Path file = serverPacks.cached(hash);
                if (file == null) {
                    int[] shown = {-1};
                    file = serverPacks.download(url, hash, username, uuid, (received, total) -> {
                        // Only whole percents (or megabytes, size unknown) reach the UI.
                        int step = total > 0 ? (int) (received * 100 / total) : (int) (received >> 20);
                        if (step != shown[0]) {
                            shown[0] = step;
                            serverPackProgress(total > 0 ? "Downloading server pack" : "Downloading server pack · "
                                    + step + " MB", total > 0 ? step / 100f : -1f);
                        }
                    }, () -> round != serverPackRound.get());
                }
                Path ready = file;
                mainThreadTasks.add(() -> {
                    if (round != serverPackRound.get() || play != session) {
                        return;
                    }
                    serverPack = ready;
                    serverPackProgress("Applying server pack", -1f);
                    reloadResourcePacks(appliedPacks, loaded -> {
                        if (play == session) {
                            session.resourcePackStatus(hash, loaded ? alkaline.game.net.ServerSession.PACK_LOADED
                                    : alkaline.game.net.ServerSession.PACK_FAILED);
                            notifyPlayer(loaded ? "Server resource pack applied" : "Server resource pack failed",
                                    joinedAddress, loaded ? alkaline.ui.hud.Notification.Kind.SUCCESS
                                            : alkaline.ui.hud.Notification.Kind.WARNING);
                        }
                        serverPackProgress(null, 0f);
                    });
                });
            } catch (IOException | RuntimeException failure) {
                System.err.println("[resource pack] " + url + " failed: " + failure.getMessage());
                mainThreadTasks.add(() -> {
                    if (round == serverPackRound.get() && play == session) {
                        session.resourcePackStatus(hash, alkaline.game.net.ServerSession.PACK_FAILED);
                        serverPackProgress(null, 0f);
                        notifyPlayer("Server resource pack failed", String.valueOf(failure.getMessage()),
                                alkaline.ui.hud.Notification.Kind.WARNING);
                    }
                });
            }
        });
    }

    /** The selected packs' names for display ("Vanilla assets" when none): ids are one per line, folder-prefixed. */
    static String packNames(String selection) {
        List<String> names = selection.lines().filter(line -> !line.isBlank())
                .map(id -> id.substring(Math.max(id.lastIndexOf('/'), id.lastIndexOf(':')) + 1).replaceFirst("\\.zip$", ""))
                .toList();
        return names.isEmpty() ? "Vanilla assets" : String.join(", ", names);
    }

    /** Shows a notification (the HUD's Notifications element in game, the menu's corner otherwise); any thread. */
    private void notifyPlayer(String title, String text, alkaline.ui.hud.Notification.Kind kind) {
        ui.post(() -> {
            menu.showNotification(title, text, kind, null);
            return kotlin.Unit.INSTANCE;
        });
    }

    /** Shows the server pack's progress ({@code status} null hides it); any thread. */
    private void serverPackProgress(String status, float progress) {
        ui.post(() -> {
            if (status == null) {
                menu.setServerPackProgress(null);
            } else {
                menu.setServerPackStatus(status);
                menu.setServerPackProgress(progress);
            }
            return kotlin.Unit.INSTANCE;
        });
    }

    /**
     * Applies a pack selection: the layered assets, block palette and fonts load off the render thread, then
     * {@link #swapAssets} replaces everything drawn from the old ones. A newer Apply supersedes an older one.
     */
    private void reloadResourcePacks(String selection) {
        reloadResourcePacks(selection, loaded -> { });
    }

    /** As {@link #reloadResourcePacks(String)}, then tells {@code done} on the render thread whether it applied. */
    private void reloadResourcePacks(String selection, java.util.function.Consumer<Boolean> done) {
        AssetSource vanilla = vanillaAssets;
        if (vanilla == null) {
            done.accept(false);
            return;
        }
        Path server = serverPack;
        int reload = packReload.incrementAndGet();
        ui.post(() -> {
            menu.setResourcePackStatus("Reloading assets…");
            return kotlin.Unit.INSTANCE;
        });
        Thread.ofPlatform().name("alkaline-pack-reload").daemon().start(() -> {
            java.util.List<alkaline.renderer.asset.ResourcePacks.Pack> packs = new java.util.ArrayList<>();
            if (server != null) {
                packs.add(new alkaline.renderer.asset.ResourcePacks.Pack("server/" + server.getFileName(), server,
                        "Server resource pack", "", null, alkaline.renderer.asset.ResourcePacks.FORMAT));
            }
            packs.addAll(selected(selection));
            AssetSource layered = alkaline.renderer.asset.ResourcePacks.layer(packs, vanilla);
            try {
                ClientSettings.Background reloadChoice = config.snapshot().get(ClientSettings.MENU_BACKGROUND);
                boolean needsPalette = palette != null || inGame || reloadChoice == ClientSettings.Background.OVERWORLD;
                BlockPalette loadedPalette = needsPalette ? BlockPalette.load(layered) : null;
                ChatText loadedText = ChatText.load(layered);
                // A game view or the Overworld background is rebuilt from the new packs: prepare their textures
                // here, so the render thread only uploads them.
                PreparedWorld world = inGame || reloadChoice == ClientSettings.Background.OVERWORLD
                        ? PreparedWorld.prepare(layered, loadedPalette) : null;
                if (reload != packReload.get()) {
                    layered.close();
                    mainThreadTasks.add(() -> done.accept(false));
                    return;
                }
                mainThreadTasks.add(() -> {
                    swapAssets(layered, loadedPalette, loadedText, selection, world);
                    done.accept(true);
                });
            } catch (IOException | RuntimeException failure) {
                try {
                    layered.close();
                } catch (IOException ignored) {
                    // Reported below.
                }
                String reason = failure.getMessage();
                mainThreadTasks.add(() -> done.accept(false));
                ui.post(() -> {
                    menu.setResourcePackStatus("Could not load the packs: " + reason);
                    return kotlin.Unit.INSTANCE;
                });
            }
        });
    }

    /** Render thread, outside frames: everything drawn from the assets is rebuilt from the new ones. */
    private void swapAssets(AssetSource layered, BlockPalette loadedPalette, ChatText loadedText, String selection,
                            PreparedWorld world) {
        AssetSource previous = assets;
        if (modern == null) {
            audio.assets(GameSounds.assets(layered));
        }
        assets = layered;
        appliedPacks = selection;
        palette = loadedPalette;
        chatText = loadedText;
        itemCatalog.assets(layered);
        alkaline.ui.hud.HudSprites sprites = new alkaline.ui.hud.HudSprites(layered);
        legacyHudSprites = sprites;
        hudBridge = new HudBridge(itemCatalog, sprites, chatText);
        ClientSettings.Background choice = config.snapshot().get(ClientSettings.MENU_BACKGROUND);
        if (modern != null) {
            if (menuBackground != null) {
                compositor.cancelHandOff();
                menuBackground.close();
                menuBackground = createBackground(choice, world);
            }
            reloadModernResourcePacks(selection);
        } else if (play != null && background instanceof GameView old) {
            try {
                GameView view = batched(() -> new GameView(renderer, layered, loadedPalette, worldTextures(world),
                        play, skins, itemCatalog, config::snapshot));
                view.inherit(old);
                old.close();
                play.view(view);
                background = view;
                applyHardwareTuning();
            } catch (IOException | RuntimeException failure) {
                System.err.println("World reload failed: " + failure.getMessage());
            }
            if (menuBackground != null) {
                compositor.cancelHandOff();
                menuBackground.close();
                menuBackground = createBackground(choice, world);
            }
        } else if (background != null && loaded) {
            background.close();
            background = createBackground(choice, world);
        }
        try {
            if (previous != null) {
                previous.close();
            }
        } catch (IOException failure) {
            System.err.println("Closing the previous packs failed: " + failure.getMessage());
        }
        boolean keepModernSprites = modern != null && modernAssets != null;
        ui.post(() -> {
            if (!keepModernSprites) {
                menu.setHudSprites(sprites);
            }
            menu.setAppliedResourcePacks(selection);
            menu.setResourcePackStatus("");
            return kotlin.Unit.INSTANCE;
        });
    }

    /**
     * Block and sky textures prepared off the render thread for one asset source and palette. The render thread
     * uses them only while that pair is still current ({@link #worldTextures}).
     */
    private record PreparedWorld(AssetSource assets, BlockPalette palette,
                                 alkaline.renderer.vulkan.world.WorldRenderer.Textures textures) {
        /** Prepares on the calling thread; null without assets, or when they failed to read. */
        static PreparedWorld prepare(AssetSource assets, BlockPalette palette) {
            if (assets == null || palette == null) {
                return null;
            }
            try {
                return new PreparedWorld(assets, palette,
                        alkaline.renderer.vulkan.world.WorldRenderer.loadTextures(assets, palette.textures()));
            } catch (RuntimeException failure) {
                System.err.println("Preparing world textures failed: " + failure.getMessage());
                return null;
            }
        }
    }

    /**
     * {@code prepared}'s textures when they were made from the current assets and palette; otherwise (the packs
     * changed meanwhile, or nothing was prepared) they are prepared here, on the render thread.
     */
    private alkaline.renderer.vulkan.world.WorldRenderer.Textures worldTextures(PreparedWorld prepared) {
        if (prepared != null && prepared.assets() == assets && prepared.palette() == palette) {
            return prepared.textures();
        }
        return alkaline.renderer.vulkan.world.WorldRenderer.loadTextures(assets, palette.textures());
    }

    private static AssetSource openVanillaAssets(ClientMain.LaunchOptions options, Path minecraftDirectory,
                                                 Path alkalineDirectory) {
        Optional<Path> jar = MinecraftInstallation.locateClientJar(minecraftDirectory);
        if (jar.isEmpty()) {
            jar = MinecraftInstallation.locateClientJar(MinecraftInstallation.VERSION, minecraftDirectory,
                    alkalineDirectory);
        }
        if (jar.isEmpty()) {
            try {
                jar = VersionAssets.ensureClientJar(alkaline.version.VersionData.load(MinecraftInstallation.VERSION),
                        minecraftDirectory, alkalineDirectory, null, null);
            } catch (IOException | RuntimeException failure) {
                System.err.println("Could not download Minecraft " + MinecraftInstallation.VERSION
                        + " client jar: " + failure.getMessage());
            }
        }
        if (jar.isEmpty()) {
            System.err.println("No Minecraft " + MinecraftInstallation.VERSION
                    + " client jar found; set ALKALINE_MINECRAFT_JAR to use vanilla assets.");
            return null;
        }
        try {
            // The jar, with the launcher's asset objects (sounds.json and every sound) under it, as 1.8.9 reads them.
            AssetSource vanilla = new ZipAssetSource(jar.get());
            AssetSource index = openLauncherAssetIndex(options, minecraftDirectory, alkalineDirectory);
            return index == null ? vanilla : AssetSource.layered(vanilla, index);
        } catch (IOException failure) {
            System.err.println("Cannot open " + jar.get() + ": " + failure.getMessage());
            return null;
        }
    }

    private static AssetSource openLauncherAssetIndex(ClientMain.LaunchOptions options, Path minecraftDirectory,
                                                      Path alkalineDirectory) {
        String requestedIndex = options.assetIndex();
        List<Path> dirs = MinecraftInstallation.assetDirectories(options.assetsDirectory(), minecraftDirectory,
                alkalineDirectory, MinecraftInstallation.VERSION);
        for (Path dir : dirs) {
            if (AssetIndexSource.hasIndex(dir, requestedIndex)) {
                return AssetIndexSource.openAssetsDirectory(dir, requestedIndex);
            }
            if (AssetIndexSource.hasIndex(dir, AssetIndexSource.INDEX)) {
                return AssetIndexSource.openAssetsDirectory(dir, AssetIndexSource.INDEX);
            }
        }
        return VersionAssets.openAssetIndex(alkaline.version.VersionData.load(MinecraftInstallation.VERSION),
                options.assetsDirectory(), minecraftDirectory, alkalineDirectory, null);
    }

    private void handleEvent(SDL_Event event) {
        int type = event.type();
        if (type == SDLEvents.SDL_EVENT_WINDOW_MINIMIZED || type == SDLEvents.SDL_EVENT_WINDOW_HIDDEN
                || type == SDLEvents.SDL_EVENT_WINDOW_OCCLUDED) {
            windowHidden = true;
        } else if (type == SDLEvents.SDL_EVENT_WINDOW_RESTORED || type == SDLEvents.SDL_EVENT_WINDOW_SHOWN
                || type == SDLEvents.SDL_EVENT_WINDOW_EXPOSED || type == SDLEvents.SDL_EVENT_WINDOW_MAXIMIZED
                || type == SDLEvents.SDL_EVENT_WINDOW_FOCUS_GAINED || type == SDLEvents.SDL_EVENT_WINDOW_MOUSE_ENTER) {
            // Wayland cannot report a window coming back from minimized; focus or the pointer arriving says so.
            windowHidden = false;
            if (type == SDLEvents.SDL_EVENT_WINDOW_FOCUS_GAINED) {
                windowFocused = true;
            }
        }
        int windowId = window.windowId();
        if (type == SDLEvents.SDL_EVENT_KEY_DOWN || type == SDLEvents.SDL_EVENT_KEY_UP) {
            int scancode = event.key().scancode();
            if (scancode >= 0 && scancode < heldKeys.length) {
                heldKeys[scancode] = type == SDLEvents.SDL_EVENT_KEY_DOWN;
            }
        } else if (type == SDLEvents.SDL_EVENT_MOUSE_BUTTON_DOWN || type == SDLEvents.SDL_EVENT_MOUSE_BUTTON_UP) {
            int button = Byte.toUnsignedInt(event.button().button());
            if (button < heldButtons.length) {
                heldButtons[button] = type == SDLEvents.SDL_EVENT_MOUSE_BUTTON_DOWN;
            }
        } else if (type == SDLEvents.SDL_EVENT_WINDOW_FOCUS_LOST) {
            windowFocused = false;
            java.util.Arrays.fill(heldKeys, false);
            java.util.Arrays.fill(heldButtons, false);
        }
        if (type == SDL_EVENT_QUIT
                || (type == SDL_EVENT_WINDOW_CLOSE_REQUESTED && event.window().windowID() == windowId)) {
            running = false;
        } else if ((type == SDLEvents.SDL_EVENT_WINDOW_PIXEL_SIZE_CHANGED || type == SDLEvents.SDL_EVENT_WINDOW_RESIZED)
                && event.window().windowID() == windowId) {
            refreshPixelScale();
            renderer.windowResized();
            SdlWindow.PixelSize size = window.pixelSize();
            uiDensity = density(size);
            ui.resize(size.width(), size.height(), uiDensity);
        } else if ((type == SDLEvents.SDL_EVENT_WINDOW_DISPLAY_CHANGED && event.window().windowID() == windowId)
                || type == SDLEvents.SDL_EVENT_DISPLAY_CURRENT_MODE_CHANGED) {
            refreshDisplayRate();
        } else if (type == SDLEvents.SDL_EVENT_MOUSE_MOTION && event.motion().windowID() == windowId
                && mouseCaptured && modern != null) {
            ConfigSnapshot settings = config.snapshot();
            if (background instanceof ModernGameView view && view.freelooking()) {
                float degrees = PlaySession.degreesPerCount(settings, view.magnification());
                int invert = settings.get(ClientSettings.INVERT_MOUSE) ? -1 : 1;
                view.freeLook(event.motion().xrel() * degrees, event.motion().yrel() * degrees * invert);
            } else {
                modern.look(event.motion().xrel(), event.motion().yrel(), settings,
                        background instanceof ModernGameView view ? view.magnification() : 1f);
            }
        } else if (type == SDLEvents.SDL_EVENT_MOUSE_MOTION && event.motion().windowID() == windowId
                && mouseCaptured && play != null) {
            ConfigSnapshot settings = config.snapshot();
            if (background instanceof GameView view && view.freelooking()) {
                float degrees = PlaySession.degreesPerCount(settings, view.magnification());
                int invert = settings.get(ClientSettings.INVERT_MOUSE) ? -1 : 1;
                view.freeLook(event.motion().xrel() * degrees, event.motion().yrel() * degrees * invert);
            } else {
                play.look(event.motion().xrel(), event.motion().yrel(), settings,
                        background instanceof GameView view ? view.magnification() : 1f);
            }
        } else if (type == SDLEvents.SDL_EVENT_MOUSE_BUTTON_DOWN || type == SDLEvents.SDL_EVENT_MOUSE_BUTTON_UP
                || type == SDLEvents.SDL_EVENT_MOUSE_WHEEL) {
            if (!mouseCaptured) {
                handlePointerEvent(event, type, windowId);
            } else if (play != null) {
                handleGameMouse(event, type);
            } else if (modern != null) {
                handleModernMouse(event, type);
            }
        } else if (type == SDLEvents.SDL_EVENT_TEXT_INPUT && event.text().windowID() == windowId && !mouseCaptured) {
            String text = event.text().textString();
            if (text != null && !text.isEmpty()) {
                ui.typed(text);
            }
        } else if (type == SDLEvents.SDL_EVENT_MOUSE_MOTION && event.motion().windowID() == windowId) {
            mouseX = event.motion().x();
            mouseY = event.motion().y();
            ui.pointerMoved(mouseX * pixelScaleX(), mouseY * pixelScaleY());
            if (background != null) {
                SdlWindow.PixelSize pixels = window.pixelSize();
                background.pointer(mouseX * pixelScaleX() / Math.max(1, pixels.width()),
                        mouseY * pixelScaleY() / Math.max(1, pixels.height()));
            }
        } else if (type == SDLEvents.SDL_EVENT_WINDOW_MOUSE_LEAVE && event.window().windowID() == windowId) {
            ui.pointerLeft();
        } else if (type == SDLEvents.SDL_EVENT_KEY_DOWN && event.key().windowID() == windowId
                && !event.key().repeat() && menu.isCapturingBinding()) {
            // Bindings follow physical key positions; Esc cancels and Backspace leaves the action unbound.
            int scancode = event.key().scancode();
            String name = org.lwjgl.sdl.SDLKeyboard.SDL_GetScancodeName(scancode);
            finishBindingCapture(scancode == org.lwjgl.sdl.SDLScancode.SDL_SCANCODE_ESCAPE ? null
                    : scancode == org.lwjgl.sdl.SDLScancode.SDL_SCANCODE_BACKSPACE ? "none"
                    : name == null || name.isEmpty() ? null : "key:" + name);
        } else if (type == SDLEvents.SDL_EVENT_KEY_DOWN && event.key().windowID() == windowId
                && event.key().key() == SDLKeycode.SDLK_ESCAPE && !event.key().repeat()) {
            ui.post(() -> {
                menu.back();
                return kotlin.Unit.INSTANCE;
            });
        } else if ((type == SDLEvents.SDL_EVENT_KEY_DOWN || type == SDLEvents.SDL_EVENT_KEY_UP)
                && event.key().windowID() == windowId) {
            handleKey(event, type == SDLEvents.SDL_EVENT_KEY_DOWN);
        }
    }

    /** The music player's bindings and the keyboard's media keys; true when the key was one of them. */
    private boolean musicKey(int key, String binding, ConfigSnapshot settings) {
        if (key == SDLKeycode.SDLK_MEDIA_PLAY_PAUSE || key == SDLKeycode.SDLK_MEDIA_PLAY
                || key == SDLKeycode.SDLK_MEDIA_PAUSE || binding.equals(settings.get(ClientSettings.KEY_MUSIC_PLAY))) {
            music.toggle();
        } else if (key == SDLKeycode.SDLK_MEDIA_NEXT_TRACK || binding.equals(settings.get(ClientSettings.KEY_MUSIC_NEXT))) {
            music.next();
        } else if (key == SDLKeycode.SDLK_MEDIA_PREVIOUS_TRACK
                || binding.equals(settings.get(ClientSettings.KEY_MUSIC_PREVIOUS))) {
            music.previous();
        } else if (key == SDLKeycode.SDLK_MEDIA_STOP) {
            music.stop();
        } else {
            return false;
        }
        return true;
    }

    /** Keys that are not navigation: game bindings while playing, editing keys for text fields otherwise. */
    private void handleKey(SDL_Event event, boolean down) {
        ConfigSnapshot settings = config.snapshot();
        String binding = "key:" + org.lwjgl.sdl.SDLKeyboard.SDL_GetScancodeName(event.key().scancode());
        // A text field in game (the anvil's name, a sign) takes every key, the bound ones included.
        if (down && !event.key().repeat() && !menu.getTyping()) {
            if (binding.equals(settings.get(ClientSettings.KEY_FULLSCREEN))) {
                boolean next = !settings.get(ClientSettings.VIDEO_FULLSCREEN);
                config.set(ClientSettings.VIDEO_FULLSCREEN, next);
                return;
            }
            if (binding.equals(settings.get(ClientSettings.KEY_SCREENSHOT))) {
                takeScreenshot();
                return;
            }
            if (musicKey(event.key().key(), binding, settings)) {
                return;
            }
            if ((play != null || modern != null) && binding.equals(settings.get(ClientSettings.KEY_CLICK_GUI))
                    && (mouseCaptured || menu.currentOverlay() == alkaline.ui.menu.Overlay.CLICK_GUI)) {
                ui.post(() -> {
                    menu.toggleClickGui();
                    return kotlin.Unit.INSTANCE;
                });
                return;
            }
            if (binding.equals(settings.get(ClientSettings.KEY_INVENTORY))) {
                if (modern != null) {
                    if (mouseCaptured) {
                        modern.openInventory();
                        publishHud(settings);
                        ui.post(() -> {
                            menu.openInventory();
                            return kotlin.Unit.INSTANCE;
                        });
                        return;
                    }
                    if (modern.containerOpen()) {
                        ui.post(() -> {
                            menu.closeOverlay();
                            return kotlin.Unit.INSTANCE;
                        });
                        return;
                    }
                } else if (play != null) {
                    if (mouseCaptured) {
                        play.openInventory();
                        publishHud(settings);
                        ui.post(() -> {
                            menu.openInventory();
                            return kotlin.Unit.INSTANCE;
                        });
                        return;
                    }
                    if (play.containerOpen()) {
                        ui.post(() -> {
                            menu.closeOverlay();
                            return kotlin.Unit.INSTANCE;
                        });
                        return;
                    }
                }
            }
            String chatStart = binding.equals(settings.get(ClientSettings.KEY_CHAT)) ? ""
                    : binding.equals(settings.get(ClientSettings.KEY_COMMAND)) ? "/" : null;
            if ((play != null || modern != null) && mouseCaptured && chatStart != null) {
                ui.post(() -> {
                    menu.openChat(chatStart);
                    return kotlin.Unit.INSTANCE;
                });
                return;
            }
            alkaline.config.Setting.KeySetting[] hotbar = {ClientSettings.KEY_HOTBAR_1, ClientSettings.KEY_HOTBAR_2,
                    ClientSettings.KEY_HOTBAR_3, ClientSettings.KEY_HOTBAR_4, ClientSettings.KEY_HOTBAR_5,
                    ClientSettings.KEY_HOTBAR_6, ClientSettings.KEY_HOTBAR_7, ClientSettings.KEY_HOTBAR_8,
                    ClientSettings.KEY_HOTBAR_9};
            if (modern != null && mouseCaptured) {
                pressedMovementKey(binding, settings);
                for (int slot = 0; slot < hotbar.length; slot++) {
                    if (binding.equals(settings.get(hotbar[slot]))) {
                        modern.select(slot);
                        return;
                    }
                }
                if (binding.equals(settings.get(ClientSettings.KEY_DROP))) {
                    modern.dropHeld(ctrlHeld());
                    return;
                }
                if (binding.equals(settings.get(ClientSettings.KEY_SWAP_HANDS))) {
                    modern.swapOffhand();
                    return;
                }
                if (binding.equals(settings.get(ClientSettings.KEY_PICK_BLOCK))) {
                    modern.pickItem(ctrlHeld());
                    return;
                }
            }
            if (play != null && mouseCaptured && plugins.getListensForKeys()) {
                plugins.pressed(binding);
                if (plugins.key(binding, System.currentTimeMillis())) {
                    // A plugin cancelled the press: the game neither acts on it nor sees the key held.
                    int scancode = event.key().scancode();
                    if (scancode >= 0 && scancode < heldKeys.length) {
                        heldKeys[scancode] = false;
                    }
                    return;
                }
            }
            if (play != null && mouseCaptured) {
                pressedMovementKey(binding, settings);
                for (int slot = 0; slot < hotbar.length; slot++) {
                    if (binding.equals(settings.get(hotbar[slot]))) {
                        play.select(slot);
                        return;
                    }
                }
            }
            if (modern != null && modern.containerOpen() && modern.hoveredSlot() >= 0) {
                int containerId = Math.max(0, modern.session().inventory().openId());
                int hovered = modern.hoveredSlot();
                for (int slot = 0; slot < hotbar.length; slot++) {
                    if (binding.equals(settings.get(hotbar[slot]))) {
                        modern.clickContainer(containerId, hovered, slot,
                                alkaline.protocol.modern.ModernSession.ClickType.SWAP);
                        publishHud(settings);
                        return;
                    }
                }
                if (binding.equals(settings.get(ClientSettings.KEY_SWAP_HANDS))) {
                    modern.clickContainer(containerId, hovered, 40,
                            alkaline.protocol.modern.ModernSession.ClickType.SWAP);
                    publishHud(settings);
                    return;
                }
                if (binding.equals(settings.get(ClientSettings.KEY_DROP))) {
                    modern.clickContainer(containerId, hovered, ctrlHeld() ? 1 : 0,
                            alkaline.protocol.modern.ModernSession.ClickType.THROW);
                    publishHud(settings);
                    return;
                }
                if (binding.equals(settings.get(ClientSettings.KEY_PICK_BLOCK))) {
                    modern.clickContainer(containerId, hovered, 2,
                            alkaline.protocol.modern.ModernSession.ClickType.CLONE);
                    publishHud(settings);
                    return;
                }
            }
            if (play != null && play.containerOpen()) {
                // GuiContainer.keyTyped: number keys swap with the hotbar, drop throws, pick block clones.
                for (int slot = 0; slot < hotbar.length; slot++) {
                    if (binding.equals(settings.get(hotbar[slot]))) {
                        play.windowInput().hotbarKey(slot);
                        publishHud(settings);
                        return;
                    }
                }
                if (binding.equals(settings.get(ClientSettings.KEY_DROP))) {
                    play.windowInput().throwKey(ctrlHeld());
                    publishHud(settings);
                    return;
                }
                if (binding.equals(settings.get(ClientSettings.KEY_PICK_BLOCK))) {
                    play.windowInput().pickKey();
                    publishHud(settings);
                    return;
                }
            }
        }
        if (!mouseCaptured) {
            int awt = switch (event.key().key()) {
                case SDLKeycode.SDLK_BACKSPACE -> java.awt.event.KeyEvent.VK_BACK_SPACE;
                case SDLKeycode.SDLK_DELETE -> java.awt.event.KeyEvent.VK_DELETE;
                case SDLKeycode.SDLK_RETURN, SDLKeycode.SDLK_KP_ENTER -> java.awt.event.KeyEvent.VK_ENTER;
                case SDLKeycode.SDLK_LEFT -> java.awt.event.KeyEvent.VK_LEFT;
                case SDLKeycode.SDLK_RIGHT -> java.awt.event.KeyEvent.VK_RIGHT;
                case SDLKeycode.SDLK_HOME -> java.awt.event.KeyEvent.VK_HOME;
                case SDLKeycode.SDLK_END -> java.awt.event.KeyEvent.VK_END;
                // Chat's history, completion and scrollback; elsewhere these keys would only move the focus.
                case SDLKeycode.SDLK_UP -> chatOpen() ? java.awt.event.KeyEvent.VK_UP : -1;
                case SDLKeycode.SDLK_DOWN -> chatOpen() ? java.awt.event.KeyEvent.VK_DOWN : -1;
                case SDLKeycode.SDLK_TAB -> chatOpen() ? java.awt.event.KeyEvent.VK_TAB : -1;
                case SDLKeycode.SDLK_PAGEUP -> chatOpen() ? java.awt.event.KeyEvent.VK_PAGE_UP : -1;
                case SDLKeycode.SDLK_PAGEDOWN -> chatOpen() ? java.awt.event.KeyEvent.VK_PAGE_DOWN : -1;
                default -> -1;
            };
            if (awt >= 0) {
                int mods = event.key().mod();
                int modifiers = ((mods & org.lwjgl.sdl.SDLKeycode.SDL_KMOD_SHIFT) != 0 ? java.awt.event.InputEvent.SHIFT_DOWN_MASK : 0)
                        | ((mods & org.lwjgl.sdl.SDLKeycode.SDL_KMOD_CTRL) != 0 ? java.awt.event.InputEvent.CTRL_DOWN_MASK : 0);
                ui.key(awt, down, modifiers);
            }
        }
    }

    private boolean chatOpen() {
        return menu.currentOverlay() == alkaline.ui.menu.Overlay.CHAT;
    }

    /**
     * A game key was pressed: perspective cycles the camera, and sprint or sneak flip the toggle sprint & sneak
     * module's toggles.
     */
    private void pressedMovementKey(String binding, ConfigSnapshot settings) {
        if (binding.equals(settings.get(ClientSettings.KEY_PERSPECTIVE))) {
            if (background instanceof GameView view) {
                view.cyclePerspective();
            } else if (background instanceof ModernGameView view) {
                view.cyclePerspective();
            }
        }
        if (binding.equals(settings.get(ClientSettings.KEY_SPRINT))) {
            if (play != null) {
                play.sprintPressed();
            } else if (modern != null) {
                modern.sprintPressed();
            }
        }
        if (binding.equals(settings.get(ClientSettings.KEY_SNEAK))) {
            if (play != null) {
                play.sneakPressed();
            } else if (modern != null) {
                modern.sneakPressed();
            }
        }
    }

    /** The mouse in game: attack and CPS on the bound buttons, the wheel through the hotbar. */
    private void handleGameMouse(SDL_Event event, int type) {
        ConfigSnapshot settings = config.snapshot();
        if (type == SDLEvents.SDL_EVENT_MOUSE_WHEEL) {
            float delta = event.wheel().y();
            if (delta != 0f) {
                // GuiIngame / InventoryPlayer.changeCurrentItem: scrolling down moves right.
                play.select(play.inventory().selected() + (delta < 0 ? 1 : -1));
            }
            return;
        }
        if (type != SDLEvents.SDL_EVENT_MOUSE_BUTTON_DOWN) {
            return;
        }
        int button = Byte.toUnsignedInt(event.button().button());
        long now = System.currentTimeMillis();
        String name = switch (button) {
            case SDLMouse.SDL_BUTTON_LEFT -> "mouse:left";
            case SDLMouse.SDL_BUTTON_RIGHT -> "mouse:right";
            case SDLMouse.SDL_BUTTON_MIDDLE -> "mouse:middle";
            case SDLMouse.SDL_BUTTON_X1 -> "mouse:x1";
            default -> "mouse:x2";
        };
        pressedMovementKey(name, settings);
        if (plugins.getListensForKeys()) {
            plugins.pressed(name);
        }
        String attack = settings.get(ClientSettings.KEY_ATTACK);
        String use = settings.get(ClientSettings.KEY_USE);
        boolean attacks = attack.startsWith("mouse:") && PlaySession.mouseButton(attack) == button;
        boolean uses = !attacks && use.startsWith("mouse:") && PlaySession.mouseButton(use) == button;
        if ((attacks || uses) && plugins.getListensForClicks() && plugins.click(
                attacks ? alkaline.plugin.Click.Button.ATTACK : alkaline.plugin.Click.Button.USE, now)) {
            // A plugin cancelled the press: the game neither acts on it nor sees the button held.
            heldButtons[button] = false;
            return;
        }
        if (attacks) {
            leftClicks.addLast(now);
            play.attack();
        } else if (uses) {
            rightClicks.addLast(now);
            // Minecraft.runTick: every press uses at once; holding repeats every four ticks in the tick.
            play.use();
        }
    }

    /** Mouse input for 26.3+: attack/dig, use/place/interact, pick block, and hotbar wheel. */
    private void handleModernMouse(SDL_Event event, int type) {
        ConfigSnapshot settings = config.snapshot();
        if (type == SDLEvents.SDL_EVENT_MOUSE_WHEEL) {
            float delta = event.wheel().y();
            if (delta != 0f) {
                modern.select(modern.selected() + (delta < 0 ? 1 : -1));
            }
            return;
        }
        if (type != SDLEvents.SDL_EVENT_MOUSE_BUTTON_DOWN) {
            return;
        }
        int button = Byte.toUnsignedInt(event.button().button());
        long now = System.currentTimeMillis();
        String name = switch (button) {
            case SDLMouse.SDL_BUTTON_LEFT -> "mouse:left";
            case SDLMouse.SDL_BUTTON_RIGHT -> "mouse:right";
            case SDLMouse.SDL_BUTTON_MIDDLE -> "mouse:middle";
            case SDLMouse.SDL_BUTTON_X1 -> "mouse:x1";
            default -> "mouse:x2";
        };
        pressedMovementKey(name, settings);
        String attack = settings.get(ClientSettings.KEY_ATTACK);
        String use = settings.get(ClientSettings.KEY_USE);
        String pick = settings.get(ClientSettings.KEY_PICK_BLOCK);
        if (attack.startsWith("mouse:") && PlaySession.mouseButton(attack) == button) {
            leftClicks.addLast(now);
            modern.attack();
        } else if (use.startsWith("mouse:") && PlaySession.mouseButton(use) == button) {
            rightClicks.addLast(now);
            modern.use();
        } else if (pick.startsWith("mouse:") && PlaySession.mouseButton(pick) == button) {
            modern.pickItem(ctrlHeld());
        }
    }

    /** Text input (and the IME) runs only while the interface has the keyboard. */
    private void textInput(boolean enabled) {
        if (enabled != textInput) {
            textInput = enabled;
            if (enabled) {
                if (!org.lwjgl.sdl.SDLKeyboard.SDL_StartTextInput(window.handle())) {
                    System.err.println("Text input unavailable: " + org.lwjgl.sdl.SDLError.SDL_GetError());
                }
            } else {
                org.lwjgl.sdl.SDLKeyboard.SDL_StopTextInput(window.handle());
            }
        }
    }


    /** Mouse buttons and the wheel for the interface (and key-binding capture) while the mouse is free. */
    private void handlePointerEvent(SDL_Event event, int type, int windowId) {
        if (type == SDLEvents.SDL_EVENT_MOUSE_BUTTON_DOWN && event.button().windowID() == windowId
                && menu.isCapturingBinding()) {
            // A key binding is listening: the press is its new input, not a click on the interface.
            String binding = switch (Byte.toUnsignedInt(event.button().button())) {
                case SDLMouse.SDL_BUTTON_LEFT -> "mouse:left";
                case SDLMouse.SDL_BUTTON_RIGHT -> "mouse:right";
                case SDLMouse.SDL_BUTTON_MIDDLE -> "mouse:middle";
                case SDLMouse.SDL_BUTTON_X1 -> "mouse:x1";
                case SDLMouse.SDL_BUTTON_X2 -> "mouse:x2";
                default -> null;
            };
            finishBindingCapture(binding);
        } else if ((type == SDLEvents.SDL_EVENT_MOUSE_BUTTON_DOWN || type == SDLEvents.SDL_EVENT_MOUSE_BUTTON_UP)
                && event.button().windowID() == windowId) {
            int button = switch (Byte.toUnsignedInt(event.button().button())) {
                case SDLMouse.SDL_BUTTON_LEFT -> 0;
                case SDLMouse.SDL_BUTTON_RIGHT -> 1;
                case SDLMouse.SDL_BUTTON_MIDDLE -> 2;
                default -> -1;
            };
            if (button >= 0) {
                ui.pointerButton(event.button().x() * pixelScaleX(), event.button().y() * pixelScaleY(), button,
                        type == SDLEvents.SDL_EVENT_MOUSE_BUTTON_DOWN);
            }
        } else if (type == SDLEvents.SDL_EVENT_MOUSE_WHEEL && event.wheel().windowID() == windowId) {
            // SDL wheel +y scrolls up (~1 unit per notch); scale to match Compose desktop scroll expectations.
            ui.scroll(event.wheel().mouse_x() * pixelScaleX(), event.wheel().mouse_y() * pixelScaleY(),
                    -event.wheel().x() * 2.0f, -event.wheel().y() * 2.0f);
        }
    }

    /** Hands a captured input (or null to cancel) to the listening key binding, on the UI thread. */
    private void finishBindingCapture(String binding) {
        String valid = binding == null || alkaline.config.Setting.KeySetting.valid(binding) ? binding : null;
        ui.post(() -> {
            menu.finishCapture(valid);
            return kotlin.Unit.INSTANCE;
        });
    }

    /** Scripted clicks for unattended UI checks: pushed as real SDL events so the full input path runs. */
    private record ScriptedClick(long atMillis, String action, float x, float y, String key) {
    }

    private void parseScript(String text) {
        for (String entry : text.split(";")) {
            if (entry.isBlank()) {
                continue;
            }
            String[] parts = entry.trim().split(":", 3);
            if (parts.length == 3 && parts[1].equals("text")) {
                // Typed text, as the window system's text input delivers it (1500:text:hello).
                script.add(new ScriptedClick(Long.parseLong(parts[0]), "text", 0f, 0f, parts[2]));
                continue;
            }
            if (parts.length == 3 && parts[1].equals("shot")) {
                // Saves the frame presented at this time to a PNG and keeps running (2000:shot:/tmp/a.png).
                script.add(new ScriptedClick(Long.parseLong(parts[0]), "shot", 0f, 0f, parts[2]));
                continue;
            }
            if (parts.length == 3 && parts[1].equals("wheel")) {
                // The wheel over a point, in notches, positive away from the user (1500:wheel:640,400,-3).
                String[] wheel = parts[2].split(",");
                if (wheel.length != 3) {
                    throw new IllegalArgumentException("Wheel entries look like 1500:wheel:640,400,-3, not " + entry);
                }
                script.add(new ScriptedClick(Long.parseLong(parts[0]), "wheel", Float.parseFloat(wheel[0]),
                        Float.parseFloat(wheel[1]), wheel[2].trim()));
                continue;
            }
            if (parts.length == 3 && List.of("key", "keydown", "keyup").contains(parts[1])) {
                // A key press (or one half of it, to hold a key) by physical key name, as SDL names scancodes
                // ("W", "Escape", "Left Shift").
                script.add(new ScriptedClick(Long.parseLong(parts[0]), parts[1], 0f, 0f, parts[2]));
                continue;
            }
            String[] position = parts.length == 3 ? parts[2].split(",") : new String[0];
            if (parts.length != 3 || !List.of("click", "move", "resize", "down", "up", "rclick", "rdown", "rup", "minimize",
                    "restore").contains(parts[1])
                    || position.length != 2) {
                throw new IllegalArgumentException("Script entries look like 1500:click:120,300, 1600:move:120,300, "
                        + "1700:down:120,300, 1800:up:200,300 (rclick, rdown, rup for the right button), "
                        + "2000:resize:900,600, 2500:key:Q, 2600:wheel:640,400,-3 or 3000:shot:/tmp/frame.png, not "
                        + entry);
            }
            script.add(new ScriptedClick(Long.parseLong(parts[0]), parts[1],
                    Float.parseFloat(position[0]), Float.parseFloat(position[1]), null));
        }
    }

    private void injectScriptedInput() {
        long elapsed = (System.nanoTime() - startNanos) / 1_000_000L;
        while (!script.isEmpty() && script.peek().atMillis() <= elapsed) {
            ScriptedClick click = script.poll();
            if (click.action().equals("text")) {
                ui.typed(click.key());
                continue;
            }
            if (click.action().equals("shot")) {
                Path destination = Path.of(click.key());
                if (!renderer.captureNextFrame(image -> saveScriptedShot(image, destination))) {
                    System.err.println("Cannot capture " + destination + ": the surface is not readable.");
                }
                continue;
            }
            if (click.action().startsWith("key")) {
                int scancode = org.lwjgl.sdl.SDLKeyboard.SDL_GetScancodeFromName(click.key());
                int keycode = org.lwjgl.sdl.SDLKeyboard.SDL_GetKeyFromScancode(scancode, (short) 0, false);
                int[] types = switch (click.action()) {
                    case "keydown" -> new int[]{SDLEvents.SDL_EVENT_KEY_DOWN};
                    case "keyup" -> new int[]{SDLEvents.SDL_EVENT_KEY_UP};
                    default -> new int[]{SDLEvents.SDL_EVENT_KEY_DOWN, SDLEvents.SDL_EVENT_KEY_UP};
                };
                try (MemoryStack stack = MemoryStack.stackPush()) {
                    SDL_Event synthetic = SDL_Event.calloc(stack);
                    for (int type : types) {
                        synthetic.clear();
                        synthetic.key().type(type).windowID(window.windowId()).scancode(scancode).key(keycode)
                                .down(type == SDLEvents.SDL_EVENT_KEY_DOWN);
                        SDLEvents.SDL_PushEvent(synthetic);
                    }
                }
                continue;
            }
            if (click.action().equals("wheel")) {
                try (MemoryStack stack = MemoryStack.stackPush()) {
                    SDL_Event synthetic = SDL_Event.calloc(stack);
                    synthetic.motion().type(SDLEvents.SDL_EVENT_MOUSE_MOTION).windowID(window.windowId())
                            .x(click.x()).y(click.y());
                    SDLEvents.SDL_PushEvent(synthetic);
                    synthetic.clear();
                    float notches = Float.parseFloat(click.key());
                    synthetic.wheel().type(SDLEvents.SDL_EVENT_MOUSE_WHEEL).windowID(window.windowId()).y(notches)
                            .integer_y(Math.round(notches)).mouse_x(click.x()).mouse_y(click.y());
                    SDLEvents.SDL_PushEvent(synthetic);
                }
                continue;
            }
            if (click.action().equals("minimize")) {
                SDLVideo.SDL_MinimizeWindow(window.handle());
                continue;
            }
            if (click.action().equals("restore")) {
                SDLVideo.SDL_RestoreWindow(window.handle());
                continue;
            }
            if (click.action().equals("resize")) {
                SDLVideo.SDL_SetWindowSize(window.handle(), Math.round(click.x()), Math.round(click.y()));
                continue;
            }
            try (MemoryStack stack = MemoryStack.stackPush()) {
                SDL_Event synthetic = SDL_Event.calloc(stack);
                synthetic.motion().type(SDLEvents.SDL_EVENT_MOUSE_MOTION).windowID(window.windowId())
                        .x(click.x()).y(click.y());
                SDLEvents.SDL_PushEvent(synthetic);
                if (click.action().equals("move")) {
                    continue;
                }
                boolean right = click.action().startsWith("r");
                int[] buttonTypes = switch (right ? click.action().substring(1) : click.action()) {
                    case "down" -> new int[]{SDLEvents.SDL_EVENT_MOUSE_BUTTON_DOWN};
                    case "up" -> new int[]{SDLEvents.SDL_EVENT_MOUSE_BUTTON_UP};
                    default -> new int[]{SDLEvents.SDL_EVENT_MOUSE_BUTTON_DOWN, SDLEvents.SDL_EVENT_MOUSE_BUTTON_UP};
                };
                byte mouseButton = (byte) (right ? SDLMouse.SDL_BUTTON_RIGHT : SDLMouse.SDL_BUTTON_LEFT);
                for (int type : buttonTypes) {
                    synthetic.clear();
                    synthetic.button().type(type).windowID(window.windowId()).button(mouseButton)
                            .down(type == SDLEvents.SDL_EVENT_MOUSE_BUTTON_DOWN).clicks((byte) 1)
                            .x(click.x()).y(click.y());
                    SDLEvents.SDL_PushEvent(synthetic);
                }
            }
        }
    }

    /** SDL reports pointer positions in window points; the UI and framebuffer use pixels. */
    private void refreshPixelScale() {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            java.nio.IntBuffer width = stack.mallocInt(1);
            java.nio.IntBuffer height = stack.mallocInt(1);
            if (!SDLVideo.SDL_GetWindowSize(window.handle(), width, height) || width.get(0) <= 0 || height.get(0) <= 0) {
                return;
            }
            SdlWindow.PixelSize pixels = window.pixelSize();
            scaleX = pixels.width() / (float) width.get(0);
            scaleY = pixels.height() / (float) height.get(0);
        }
    }

    private float pixelScaleX() {
        return scaleX;
    }

    private float pixelScaleY() {
        return scaleY;
    }

    private void takeScreenshot() {
        if (!renderer.captureNextFrame(this::saveUserScreenshot)) {
            ui.post(() -> {
                menu.showNotification("Screenshot unavailable", "Screen readback is unavailable on this GPU.",
                        alkaline.ui.hud.Notification.Kind.WARNING, null);
                return kotlin.Unit.INSTANCE;
            });
        }
    }

    private void saveUserScreenshot(RgbaImage image) {
        Path folder = minecraftDirectory.resolve("screenshots");
        String timestamp = java.time.LocalDateTime.now()
                .format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd_HH.mm.ss"));
        Thread.ofVirtual().name("alkaline-screenshot").start(() -> {
            Path target = folder.resolve(timestamp + ".png");
            int suffix = 1;
            while (Files.exists(target)) {
                target = folder.resolve(timestamp + "_" + suffix + ".png");
                suffix++;
            }
            Path saved = target;
            try {
                writePng(image, saved);
                String name = saved.getFileName().toString();
                System.out.println("[screenshot] Saved " + saved);
                ui.post(() -> {
                    menu.showNotification("Screenshot saved", name, alkaline.ui.hud.Notification.Kind.SUCCESS, null);
                    return kotlin.Unit.INSTANCE;
                });
            } catch (IOException failure) {
                String message = failure.getMessage();
                System.err.println("Screenshot failed: " + message);
                ui.post(() -> {
                    menu.showNotification("Screenshot failed", message == null ? "Write error" : message,
                            alkaline.ui.hud.Notification.Kind.WARNING, null);
                    return kotlin.Unit.INSTANCE;
                });
            }
        });
    }

    private void saveScreenshotAndExit(RgbaImage image) {
        try {
            writePng(image, options.screenshot());
            System.out.printf("Saved screenshot %s after %d frames (%.0f fps average)%n", options.screenshot(), frames,
                    frames / ((System.nanoTime() - startNanos) / 1e9));
        } catch (IOException failure) {
            System.err.println("Screenshot failed: " + failure.getMessage());
        }
        running = false;
    }

    private void saveScriptedShot(RgbaImage image, Path destination) {
        try {
            writePng(image, destination);
            System.out.printf("Saved shot %s at %d ms%n", destination, (System.nanoTime() - startNanos) / 1_000_000L);
        } catch (IOException failure) {
            System.err.println("Shot failed: " + failure.getMessage());
        }
    }

    static void writePng(RgbaImage image, Path destination) throws IOException {
        BufferedImage buffered = new BufferedImage(image.width(), image.height(), BufferedImage.TYPE_INT_ARGB);
        byte[] pixels = image.copyPixels();
        int[] argb = new int[image.width() * image.height()];
        for (int index = 0; index < argb.length; index++) {
            int offset = index * 4;
            argb[index] = (pixels[offset + 3] & 0xFF) << 24 | (pixels[offset] & 0xFF) << 16
                    | (pixels[offset + 1] & 0xFF) << 8 | (pixels[offset + 2] & 0xFF);
        }
        buffered.setRGB(0, 0, image.width(), image.height(), argb, 0, image.width());
        Path parent = destination.toAbsolutePath().getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        if (!ImageIO.write(buffered, "png", destination.toFile())) {
            throw new IOException("No PNG writer available.");
        }
    }

    private static void sleepMillis(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    @Override
    public void close() {
        if (options.stats()) {
            System.out.println("Presenting with " + renderer.activePresentMode()
                    + (window.xwayland() ? " (XWayland)" : "")
                    + (renderer.presentWaitSupported() ? ", present wait available" : "")
                    + (pacer.paced() > 0 ? String.format(", V-Sync paced %d frames (%d queued), margin %.2f ms, %d missed refreshes",
                            pacer.paced(), pacer.lag(), pacer.marginNanos() / 1e6, pacer.misses()) : ""));
            System.out.println(stats.report());
            System.out.println(renderer.textureReport());
            String sections = renderer.gpuSectionReport();
            if (sections != null) {
                System.out.println(sections);
            }
            System.out.println(audio.describe());
            System.out.printf("UI: %d Compose frames uploaded, %d rows%n", compositor.uiUploads(),
                    compositor.uploadedRows());
            System.out.printf("Scene: %d frames drawn into the swapchain image, without the backdrop copy%n",
                    compositor.swapchainScenes());
            long refreshes = compositor.blurRefreshes();
            System.out.printf("Glass: blurred %d times in %d frames, %.1f%% of the full chain's pixels per refresh%n",
                    refreshes, frames, refreshes == 0 ? 0.0
                            : 100.0 * compositor.blurredPixels() / refreshes / Math.max(1, compositor.fullBlurPixels()));
            if (background instanceof OverworldBackground overworld) {
                System.out.println(overworld.describe());
            } else if (background instanceof GameView view) {
                String geom = view.geometryStats();
                if (geom != null) {
                    System.out.println(geom);
                }
            } else if (background instanceof ModernGameView view) {
                String geom = view.geometryStats();
                if (geom != null) {
                    System.out.println(geom);
                }
            }
        }
        if (hudGlint != null) {
            hudGlint.close();
        }
        compositor.close();
        plugins.close();
        musicUi.close();
        music.close();
        ui.close();
        audio.close();
        services.close();
        skins.close();
        try {
            profiles.close();
        } catch (IOException failure) {
            System.err.println("Saving the profile failed: " + failure.getMessage());
        }
        if (modern != null) {
            modern.close();
            modern = null;
        }
        if (background != null) {
            background.close();
            background = null;
        }
        if (menuBackground != null) {
            menuBackground.close();
            menuBackground = null;
        }
        closeModernAssets(modernAssets, modernVanillaAssets);
        modernAssets = null;
        modernVanillaAssets = null;
        try {
            AssetSource opened = assets != null ? assets : assetLoad.getNow(null);
            if (opened != null) {
                opened.close();
            }
            if (vanillaAssets != null) {
                vanillaAssets.close();
            }
        } catch (IOException failure) {
            System.err.println("Closing assets failed: " + failure.getMessage());
        }
    }
}
