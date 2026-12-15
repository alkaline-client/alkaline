package alkaline.ui.menu

import alkaline.client.ClientServices
import alkaline.config.ConfigSnapshot
import alkaline.config.ConfigStore
import alkaline.config.ProfileStore
import alkaline.config.Setting
import alkaline.renderer.image.RgbaImage
import alkaline.ui.foundation.KeyBindingCapture
import alkaline.ui.hud.ChatInput
import alkaline.ui.hud.HudEditor
import alkaline.ui.hud.HudSprites
import alkaline.ui.hud.HudState
import alkaline.ui.hud.Notification
import alkaline.ui.hud.Notifications
import alkaline.ui.music.MusicController
import alkaline.ui.plugins.PluginHost
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.io.IOException
import java.nio.file.Path

enum class MenuPage { TITLE, SINGLEPLAYER, MULTIPLAYER, SETTINGS }

/** Whether the player is in the menus, joining a server, playing, or paused in game. */
enum class PlayPhase { MENU, CONNECTING, PLAYING, PAUSED }

/**
 * Active overlay covering the game while playing: nothing, ClickGUI, HUD editor, a container screen
 * (inventory or server window), sign editor, chat input, server resource pack offer, death screen, or plugin screen.
 */
enum class Overlay { NONE, CLICK_GUI, HUD_EDITOR, INVENTORY, SIGN, CHAT, SERVER_PACK, DEATH, PLUGIN }

/**
 * Pointer and control events from a container screen: slot index (`-999` outside panel, `-1` inside panel
 * off any slot) and kind-specific actions. The client applies vanilla GuiContainer rules on its own thread.
 */
interface InventoryInput {
    fun hover(slot: Int)
    /** [button]: 0 left, 1 right, 2 middle. */
    fun press(slot: Int, button: Int)
    /** Pointer entered [slot] while a mouse button is held. */
    fun drag(slot: Int)
    fun release(slot: Int, button: Int)
    /** Enchanting table offer 0..2. */
    fun enchant(option: Int) {}
    /** Villager trade index to display. */
    fun selectTrade(index: Int) {}
    /** Anvil rename field changed. */
    fun rename(name: String) {}
    /** Beacon confirm with chosen primary and secondary effect ids. */
    fun beacon(primary: Int, secondary: Int) {}
}

/** Chat callbacks into the game client; tab completions return through [MenuController.chat]. */
interface ChatHost {
    fun send(message: String)
    fun complete(text: String)
    fun copy(text: String)
}

/** ClickGUI sidebar sections (HUD editor sits at the foot of the sidebar and opens over the game). */
enum class ClickGuiSection { MODULES, PLUGINS, MUSIC }

/** Startup sequence: loading screen, background reveal pause, then menu ready. */
enum class MenuPhase { LOADING, REVEAL, READY }

/** Host actions invoked by menus on the UI thread; implementations should hand slow work off quickly. */
interface MenuActions {
    fun quit()
    fun restart() = quit()
    val canRestart: Boolean get() = false
    val versionLabel: String
    fun openUrl(url: String) {}
    fun join(address: String) {}
    fun playWorld(folder: Path, name: String) {}
    fun eulaAccepted(): Boolean = true
    fun acceptEula() {}
    fun resumeGame() {}
    fun leaveGame() {}
    fun respawn() {}
    fun inventoryClosed() {}
    fun signDone(lines: List<String>) {}
    fun scanResourcePacks() {}
    fun openResourcePacksFolder() {}
    fun applyResourcePacks() {}
}

/** A resource pack discovered by the host, for the resource pack list. */
data class ResourcePackInfo(
    val id: String,
    val name: String,
    val description: String,
    val icon: RgbaImage?,
    val compatible: Boolean,
)

/**
 * Hoisted UI navigation and session state that survives scene recreation on window resize.
 * Keyboard Back/Escape routing goes through [back].
 */
class MenuController @JvmOverloads constructor(
    val config: ConfigStore,
    val actions: MenuActions,
    val services: ClientServices,
    startLoading: Boolean = false,
    /** Module and HUD settings by profile; null where modules do not apply (previews). */
    val profiles: ProfileStore? = null,
) {
    /** Live HUD values replaced by the client on the UI thread. */
    val hud = HudState()

    /** HUD editor selection, snapping toggle, and alignment guides. */
    val hudEditor = HudEditor()

    /** Installed plugins once the client creates its host; null in previews. */
    var plugins: PluginHost?
        get() = pluginHost
        set(host) {
            pluginHost = host
            host?.screens = { showPluginScreen(it) }
        }
    private var pluginHost by mutableStateOf<PluginHost?>(null)

    /** Music player UI controller once started; null in previews. */
    var music by mutableStateOf<MusicController?>(null)

    /** Active plugin screen while [Overlay.PLUGIN] is open. */
    var pluginScreen by mutableStateOf<PluginHost.PluginScreen?>(null)
        private set

    private fun showPluginScreen(screen: PluginHost.PluginScreen?) {
        if (screen == null) {
            if (overlay == Overlay.PLUGIN) closeOverlay()
            pluginScreen = null
            return
        }
        if (play != PlayPhase.PLAYING && play != PlayPhase.PAUSED) return
        if (overlay != Overlay.NONE && overlay != Overlay.CLICK_GUI && overlay != Overlay.PLUGIN) return
        pluginScreen = screen
        setOverlayState(Overlay.PLUGIN)
    }

    /** Short player notifications: HUD Notifications element in game, bottom-right stack in menus. */
    val notifications = Notifications()

    /** Posts a notification. Call on the UI thread. */
    @JvmOverloads
    fun showNotification(
        title: String,
        text: String = "",
        kind: Notification.Kind = Notification.Kind.INFO,
        source: String? = null,
    ) {
        notifications.post(Notification(title, text, kind, source))
    }

    /** Display refresh rate in whole Hz, or 0 when unknown. */
    var displayRate by mutableStateOf(0)

    /** Vanilla/pack sprites for the HUD once assets have opened. */
    var hudSprites by mutableStateOf<HudSprites?>(null)

    /** Resource packs reported by the last [MenuActions.scanResourcePacks]. */
    var resourcePacks by mutableStateOf<List<ResourcePackInfo>>(emptyList())

    /** Pack selection currently loaded into renderer assets. */
    var appliedResourcePacks by mutableStateOf("")

    /** Resource pack reload status or error; empty when synchronized with [appliedResourcePacks]. */
    var resourcePackStatus by mutableStateOf("")

    /** Background-thread dispatch helper provided by the Compose host so listeners mutate state on the UI thread. */
    @Volatile
    var uiPost: (() -> Unit) -> Unit = { it() }

    /** Hardware/performance profile status summary shown inline in Video settings. */
    var hardwareStatus by mutableStateOf("")

    var overlay by mutableStateOf(Overlay.NONE)
        private set
    @Volatile
    private var liveOverlay: Overlay = Overlay.NONE
    @Volatile
    private var livePage: MenuPage = MenuPage.TITLE
    @Volatile
    private var livePlay: PlayPhase = PlayPhase.MENU

    private fun setOverlayState(next: Overlay) {
        liveOverlay = next
        overlay = next
    }

    private fun setPageState(next: MenuPage) {
        livePage = next
        page = next
    }

    private fun setPlayState(next: PlayPhase) {
        livePlay = next
        play = next
    }

    /** Lock-free read for the render thread. */
    fun currentOverlay(): Overlay = liveOverlay

    /** Lock-free read for the render thread. */
    fun currentPage(): MenuPage = livePage

    var clickGuiSection by mutableStateOf(ClickGuiSection.MODULES)

    /** Modules gallery search, filter, and open module id; preserved across HUD editor switches. */
    internal var moduleQuery by mutableStateOf("")
    internal var moduleFilter by mutableStateOf(ModuleFilter.ALL)
    internal var openModule by mutableStateOf<String?>(null)

    var profileNames by mutableStateOf(profiles?.names() ?: emptyList())
        private set
    var activeProfile by mutableStateOf(profiles?.active() ?: "")
        private set

    init {
        profiles?.addListener {
            uiPost {
                profileNames = profiles.names()
                activeProfile = profiles.active()
            }
        }
    }

    /** Opens or closes the ClickGUI in game. Call on the UI thread. */
    fun toggleClickGui() {
        when {
            overlay == Overlay.INVENTORY || overlay == Overlay.SIGN || overlay == Overlay.CHAT ||
                overlay == Overlay.SERVER_PACK || overlay == Overlay.DEATH -> {}
            overlay != Overlay.NONE -> closeOverlay()
            profiles != null && (play == PlayPhase.PLAYING || play == PlayPhase.PAUSED) -> setOverlayState(Overlay.CLICK_GUI)
        }
    }

    /** Container screen pointer callback set by the client. */
    var inventoryInput: InventoryInput? = null

    fun openInventory() {
        if (play == PlayPhase.PLAYING && overlay == Overlay.NONE) setOverlayState(Overlay.INVENTORY)
    }

    /** Server opened a container window; replaces pause card or other in-game screens. */
    fun openWindow() {
        if (play != PlayPhase.PLAYING && play != PlayPhase.PAUSED) return
        if (page == MenuPage.SETTINGS) setPageState(MenuPage.TITLE)
        setPlayState(PlayPhase.PLAYING)
        setOverlayState(Overlay.INVENTORY)
    }

    /** Server closed the active window; leaves without echoing a close packet. */
    fun inventoryClosedByServer() {
        if (overlay == Overlay.INVENTORY) backToGame()
    }

    /** Chat host callback set by the client. */
    var chatHost: ChatHost? = null

    val chat = ChatInput(object : ChatInput.Host {
        override fun send(message: String) { chatHost?.send(message) }
        override fun complete(text: String) { chatHost?.complete(text) }
        override fun openUrl(url: String) = actions.openUrl(url)
        override fun copy(text: String) { chatHost?.copy(text) }
        override fun close() = closeOverlay()
    })

    fun openChat(initial: String = "") {
        if (play != PlayPhase.PLAYING || overlay != Overlay.NONE) return
        chat.open(initial)
        typing = true
        setOverlayState(Overlay.CHAT)
    }

    class ServerPackOffer(val server: String, internal val answer: (Boolean) -> Unit)

    var serverPackOffer by mutableStateOf<ServerPackOffer?>(null)
        private set
    var serverPackProgress by mutableStateOf<Float?>(null)
    var serverPackStatus by mutableStateOf("")

    fun offerServerPack(server: String, answer: (Boolean) -> Unit) {
        serverPackOffer?.answer?.invoke(false)
        closeOverlay()
        serverPackOffer = ServerPackOffer(server, answer)
        setOverlayState(Overlay.SERVER_PACK)
    }

    fun answerServerPack(use: Boolean) {
        val offer = serverPackOffer ?: return
        serverPackOffer = null
        if (overlay == Overlay.SERVER_PACK) backToGame()
        offer.answer(use)
    }

    var signLines by mutableStateOf(listOf("", "", "", ""))

    fun openSign(lines: List<String>) {
        if (play != PlayPhase.PLAYING && play != PlayPhase.PAUSED) return
        if (overlay == Overlay.INVENTORY) actions.inventoryClosed()
        signLines = List(4) { lines.getOrElse(it) { "" } }
        setPlayState(PlayPhase.PLAYING)
        setOverlayState(Overlay.SIGN)
    }

    /** True while an in-game text field holds keyboard focus so game hotkeys do not fire. */
    @Volatile
    var typing = false

    fun openHudEditor() {
        if (overlay != Overlay.NONE) {
            hudEditor.selected = null
            setOverlayState(Overlay.HUD_EDITOR)
        }
    }

    fun closeHudEditor() {
        if (overlay == Overlay.HUD_EDITOR) setOverlayState(Overlay.CLICK_GUI)
    }

    fun closeOverlay() {
        if (overlay == Overlay.NONE || overlay == Overlay.DEATH) return
        if (overlay == Overlay.INVENTORY) actions.inventoryClosed()
        if (overlay == Overlay.SIGN) actions.signDone(signLines)
        if (overlay == Overlay.CHAT) chat.close()
        if (overlay == Overlay.PLUGIN) pluginScreen = null
        if (overlay == Overlay.SERVER_PACK) {
            answerServerPack(false)
            return
        }
        typing = false
        backToGame()
    }

    /** Returns to the game, or restores the death screen when the player is still dead. */
    private fun backToGame() {
        if (death != null && (play == PlayPhase.PLAYING || play == PlayPhase.PAUSED)) {
            setOverlayState(Overlay.DEATH)
            return
        }
        setOverlayState(Overlay.NONE)
        if (play == PlayPhase.PLAYING) actions.resumeGame()
    }

    class Death(val score: Int, val hardcore: Boolean)

    var death by mutableStateOf<Death?>(null)
        private set

    fun died(score: Int, hardcore: Boolean) {
        if (play != PlayPhase.PLAYING && play != PlayPhase.PAUSED) return
        death = Death(score, hardcore)
        if (play == PlayPhase.PLAYING && overlay == Overlay.NONE) setOverlayState(Overlay.DEATH)
    }

    fun respawn() {
        if (death == null) return
        death = null
        actions.respawn()
        if (overlay == Overlay.DEATH) backToGame()
    }

    fun alive() {
        if (death == null) return
        death = null
        if (overlay == Overlay.DEATH) backToGame()
    }

    fun gameHasInput(): Boolean = livePlay == PlayPhase.PLAYING && liveOverlay == Overlay.NONE

    fun profileAction(action: (ProfileStore) -> Unit): String? {
        val store = profiles ?: return "Profiles are unavailable."
        return try {
            action(store)
            null
        } catch (failure: IllegalArgumentException) {
            failure.message
        } catch (failure: IOException) {
            "Could not save the profile: ${failure.message}"
        }
    }

    // ---- startup & menu navigation --------------------------------------------------------------------------

    var phase by mutableStateOf(if (startLoading) MenuPhase.LOADING else MenuPhase.READY)
        private set

    var loadingStatus by mutableStateOf("")

    fun finishLoading() {
        if (phase == MenuPhase.LOADING) phase = MenuPhase.REVEAL
    }

    internal fun revealed() {
        phase = MenuPhase.READY
    }

    /** Settings values at client launch; restart-required settings compare against this snapshot. */
    val launchSettings: ConfigSnapshot = config.snapshot()

    var page by mutableStateOf(MenuPage.TITLE)
        private set
    var settingsCategory by mutableStateOf(config.schema().categories().keys.first())

    fun open(target: MenuPage) {
        setPageState(target)
    }

    private var titleEntered = false

    internal fun firstTitleEntrance(): Boolean = !titleEntered.also { titleEntered = true }

    // ---- session lifecycle ----------------------------------------------------------------------------------

    var play by mutableStateOf(PlayPhase.MENU)
        private set
    var playAddress by mutableStateOf("")
        private set
    var playError by mutableStateOf<String?>(null)
        private set
    var singleplayer by mutableStateOf(false)
        private set
    var connectStatus by mutableStateOf<String?>(null)

    fun join(address: String) {
        playAddress = address
        playError = null
        unsupportedServer = null
        singleplayer = false
        connectStatus = null
        play = PlayPhase.CONNECTING
        livePlay = PlayPhase.CONNECTING
        actions.join(address)
    }

    class UnsupportedServer(
        val address: String,
        val serverVersion: String,
        val serverProtocol: Int,
        val supportedVersions: String,
    )

    var unsupportedServer by mutableStateOf<UnsupportedServer?>(null)
        private set

    fun refuseUnsupportedServer(address: String, serverVersion: String, serverProtocol: Int, supportedVersions: String) {
        resetSessionOverlays()
        setPlayState(PlayPhase.MENU)
        playError = null
        setPageState(MenuPage.MULTIPLAYER)
        unsupportedServer = UnsupportedServer(address, serverVersion, serverProtocol, supportedVersions)
    }

    fun dismissUnsupportedServer() {
        unsupportedServer = null
    }

    class PendingWorld(val folder: Path, val name: String)

    var eulaPending by mutableStateOf<PendingWorld?>(null)
        private set

    fun playWorld(folder: Path, name: String) {
        if (!actions.eulaAccepted()) {
            eulaPending = PendingWorld(folder, name)
            return
        }
        playAddress = name
        playError = null
        singleplayer = true
        connectStatus = null
        play = PlayPhase.CONNECTING
        livePlay = PlayPhase.CONNECTING
        actions.playWorld(folder, name)
    }

    fun answerEula(agree: Boolean) {
        val pending = eulaPending ?: return
        eulaPending = null
        if (agree) {
            actions.acceptEula()
            if (actions.eulaAccepted()) {
                playWorld(pending.folder, pending.name)
            }
        }
    }

    fun joined() {
        if (play == PlayPhase.CONNECTING) {
            death = null
            setPlayState(PlayPhase.PLAYING)
            worldReveals++
        }
    }

    internal var worldReveals by mutableStateOf(0)
        private set

    fun pause() {
        if (play == PlayPhase.PLAYING) setPlayState(PlayPhase.PAUSED)
    }

    fun resume() {
        if (play == PlayPhase.PAUSED) {
            setPlayState(PlayPhase.PLAYING)
            if (overlay == Overlay.NONE) backToGame()
        }
    }

    fun leave() {
        actions.leaveGame()
    }

    fun left(reason: String?) {
        resetSessionOverlays()
        setPlayState(PlayPhase.MENU)
        playError = reason
        setPageState(if (singleplayer) MenuPage.SINGLEPLAYER else MenuPage.MULTIPLAYER)
    }

    private fun resetSessionOverlays() {
        if (overlay == Overlay.INVENTORY) actions.inventoryClosed()
        chat.forget()
        serverPackOffer = null
        serverPackProgress = null
        death = null
        typing = false
        setOverlayState(Overlay.NONE)
    }

    // ---- keybinding capture ---------------------------------------------------------------------------------

    internal val keyCapture = KeyBindingCapture(config)

    val capturingBinding: String?
        get() = keyCapture.capturingBinding

    fun isCapturingBinding(): Boolean = keyCapture.isCapturing()

    internal fun startCapture(store: ConfigStore, setting: Setting.KeySetting) =
        keyCapture.startCapture(store, setting)

    fun finishCapture(binding: String?) = keyCapture.finishCapture(binding)

    /** Handles Escape/Back across modal prompts, overlays, gameplay phases, and menu pages. */
    fun back(): Boolean {
        if (keyCapture.isCapturing()) {
            finishCapture(null)
            return true
        }
        if (unsupportedServer != null) {
            dismissUnsupportedServer()
            return true
        }
        if (eulaPending != null) {
            answerEula(false)
            return true
        }
        if (overlay == Overlay.CHAT && chat.pendingUrl != null) {
            chat.dismissPending()
            return true
        }
        when (overlay) {
            Overlay.HUD_EDITOR -> {
                closeHudEditor()
                return true
            }
            Overlay.CLICK_GUI, Overlay.INVENTORY, Overlay.SIGN, Overlay.CHAT, Overlay.SERVER_PACK, Overlay.PLUGIN -> {
                closeOverlay()
                return true
            }
            // GuiGameOver.keyTyped does nothing: Escape neither pauses nor closes it.
            Overlay.DEATH -> return true
            Overlay.NONE -> {}
        }
        when (play) {
            PlayPhase.PLAYING -> {
                pause()
                return true
            }
            PlayPhase.PAUSED -> {
                if (page == MenuPage.SETTINGS) setPageState(MenuPage.TITLE) else resume()
                return true
            }
            PlayPhase.CONNECTING -> {
                leave()
                return true
            }
            PlayPhase.MENU -> {}
        }
        if (page == MenuPage.TITLE) return false
        setPageState(MenuPage.TITLE)
        return true
    }
}

/** Restart-only settings whose saved value differs from what the client launched with. */
fun MenuController.pendingRestart(current: ConfigSnapshot): List<Setting<*>> =
    config.schema().settings().filter { it.restartRequired() && current.value(it) != launchSettings.value(it) }
