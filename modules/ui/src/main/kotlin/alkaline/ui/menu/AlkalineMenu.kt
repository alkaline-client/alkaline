package alkaline.ui.menu

import alkaline.client.settings.ClientSettings
import alkaline.renderer.vulkan.ui.LocalGlassFade
import alkaline.ui.foundation.FadingGlass
import alkaline.ui.foundation.LocalDisplayRate
import alkaline.ui.foundation.LocalFrosted
import alkaline.ui.foundation.LocalLiquidGlass
import alkaline.ui.foundation.rememberConfig
import alkaline.ui.hud.ChatWheel
import alkaline.ui.hud.GameHud
import alkaline.ui.hud.LocalChatInput
import alkaline.ui.hud.LocalHudSprites
import alkaline.ui.hud.LocalMusic
import alkaline.ui.hud.LocalNotifications
import alkaline.ui.hud.NotificationStack
import alkaline.ui.plugins.PluginOverlays
import alkaline.ui.plugins.PluginScreenPanel
import alkaline.ui.theme.AlkalineLogo
import alkaline.ui.theme.AlkalineMotion
import alkaline.ui.theme.AlkalineSpacing
import alkaline.ui.theme.AlkalineTheme
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.ContentTransform
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay

/** Pause between the loading screen fading out and the title screen animating in. */
private const val REVEAL_PAUSE_MILLIS = 450L

/** Cross-fade duration budget kept in sync with the renderer backdrop fade. */
const val WORLD_FADE_MILLIS = 600

/**
 * Root Compose tree for Alkaline's menus, in-game HUD, overlays, and modal prompts.
 * Composed as explicit visual layers (in-game, menu pages, global prompts, loading screen)
 * so z-order and visibility rules stay readable.
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun AlkalineMenu(controller: MenuController) {
    val config by rememberConfig(controller.config)
    AlkalineTheme(config.get(ClientSettings.INTERFACE_THEME)) {
        CompositionLocalProvider(
            LocalContentColor provides MaterialTheme.colorScheme.onSurface,
            LocalDisplayRate provides controller.displayRate,
            LocalFrosted provides config.get(ClientSettings.MENU_GLASS),
            LocalLiquidGlass provides (config.get(ClientSettings.GLASS_STYLE) == ClientSettings.GlassStyle.LIQUID),
        ) {
            Box(Modifier.fillMaxSize()) {
                if (controller.phase == MenuPhase.REVEAL) {
                    LaunchedEffect(Unit) {
                        delay(REVEAL_PAUSE_MILLIS)
                        controller.revealed()
                    }
                }
                val morph = remember { MorphState() }
                // The HUD and crosshair arrive with the world rather than before it.
                val world = remember { Animatable(1f) }
                val worldSpec = MaterialTheme.motionScheme.slowEffectsSpec<Float>()
                LaunchedEffect(controller.worldReveals) {
                    if (controller.worldReveals > 0) {
                        world.snapTo(0f)
                        world.animateTo(1f, worldSpec)
                    }
                }
                val worldFade = remember(world) { derivedStateOf { world.value } }
                val ready = controller.phase == MenuPhase.READY
                val inGame = controller.play == PlayPhase.PLAYING || controller.play == PlayPhase.CONNECTING ||
                    (controller.play == PlayPhase.PAUSED && controller.page != MenuPage.SETTINGS)

                InGameLayer(controller, ready, worldFade, if (world.isRunning) worldFade else null)
                if (ready && !inGame) {
                    MenuLayer(controller, morph)
                }
                GlobalPromptsLayer(controller, ready, menuGlass = config.get(ClientSettings.MENU_GLASS))
            }
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun BoxScope.InGameLayer(
    controller: MenuController,
    ready: Boolean,
    worldFade: State<Float>,
    worldGlassFade: State<Float>?,
) {
    val overlay = controller.overlay
    val profiles = controller.profiles
    // Under the HUD so open chat messages still capture pointer clicks while wheel scrolls anywhere.
    if (ready && overlay == Overlay.CHAT) {
        ChatWheel(controller.chat)
    }
    val showHud = overlay == Overlay.NONE || overlay == Overlay.CHAT || overlay == Overlay.HUD_EDITOR
    if (ready && profiles != null &&
        (controller.play == PlayPhase.PLAYING || controller.play == PlayPhase.PAUSED) &&
        showHud && controller.page != MenuPage.SETTINGS
    ) {
        CompositionLocalProvider(
            LocalHudSprites provides controller.hudSprites,
            LocalChatInput provides controller.chat,
            LocalNotifications provides controller.notifications,
            LocalMusic provides controller.music,
            LocalGlassFade provides worldGlassFade,
        ) {
            val plugins = controller.plugins
            if (plugins != null && overlay != Overlay.HUD_EDITOR) {
                PluginOverlays(
                    plugins,
                    Modifier.graphicsLayer {
                        alpha = worldFade.value
                    },
                )
            }
            GameHud(
                controller.hud,
                profiles.store(),
                if (overlay == Overlay.HUD_EDITOR) controller.hudEditor else null,
                modifier = Modifier.graphicsLayer {
                    alpha = worldFade.value
                },
                items = plugins?.hudItems.orEmpty(),
                onDone = { controller.closeHudEditor() },
            )
        }
    }
    if (ready && controller.play == PlayPhase.PLAYING && overlay == Overlay.NONE) {
        Crosshair(
            Modifier.align(Alignment.Center).graphicsLayer {
                alpha = worldFade.value
            },
        )
    }
    OverlayLayer(ready && overlay == Overlay.CLICK_GUI, dim = 0.3f, replaceBackdrop = true) {
        ClickGui(controller)
    }
    // Inventory and sign editor open/close instantaneously to avoid any perceived input lag mid-fight.
    if (ready && overlay == Overlay.INVENTORY) {
        CompositionLocalProvider(LocalHudSprites provides controller.hudSprites) {
            ContainerScreen(controller.hud.frame, controller.inventoryInput) { controller.typing = it }
        }
    }
    if (ready && overlay == Overlay.SIGN) {
        SignEditor(controller)
    }
    OverlayLayer(ready && overlay == Overlay.SERVER_PACK, dim = 0.60f, replaceBackdrop = true) {
        ServerPackPrompt(controller)
    }
    OverlayLayer(ready && overlay == Overlay.PLUGIN, dim = 0.3f, replaceBackdrop = true) {
        controller.pluginScreen?.let { PluginScreenPanel(it) { controller.closeOverlay() } }
    }
    OverlayLayer(ready && overlay == Overlay.DEATH, dim = 0f) {
        DeathScreen(controller)
    }
    if (ready && controller.serverPackProgress != null &&
        (controller.play == PlayPhase.PLAYING || controller.play == PlayPhase.PAUSED)
    ) {
        ServerPackProgress(controller, Modifier.align(Alignment.TopCenter))
    }
    AnimatedVisibility(
        visible = ready && controller.play == PlayPhase.CONNECTING,
        enter = AlkalineMotion.modalEnter(),
        exit = AlkalineMotion.fadeOut(fast = false),
    ) {
        FadingGlass(
            inSpec = MaterialTheme.motionScheme.defaultEffectsSpec(),
            outSpec = MaterialTheme.motionScheme.slowEffectsSpec(),
        ) {
            Box(
                Modifier.fillMaxSize(),
                contentAlignment = Alignment.Center,
            ) {
                ConnectingCard(controller)
            }
        }
    }
    OverlayLayer(
        ready && controller.play == PlayPhase.PAUSED && controller.page != MenuPage.SETTINGS && overlay == Overlay.NONE,
        dim = 0.36f,
    ) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            PauseCard(controller)
        }
    }
}

@Composable
private fun BoxScope.MenuLayer(controller: MenuController, morph: MorphState) {
    CompositionLocalProvider(LocalMorph provides morph) {
        MorphDriver(morph, controller.page, 52.dp)
        MorphContainer(morph)
        AnimatedContent(
            targetState = controller.page,
            transitionSpec = { pageTransition() },
            modifier = Modifier.fillMaxSize().padding(horizontal = 72.dp, vertical = 48.dp),
            label = "menu-page",
        ) { page ->
            MorphPage(this) {
                when (page) {
                    MenuPage.TITLE -> TitlePage(controller)
                    MenuPage.SINGLEPLAYER -> SingleplayerPage(controller)
                    MenuPage.MULTIPLAYER -> MultiplayerPage(controller)
                    MenuPage.SETTINGS -> SettingsPage(controller)
                }
            }
        }
    }
    // Corner controls sit outside the page transition so they stay anchored while sub-pages open.
    AnimatedVisibility(
        visible = controller.page == MenuPage.TITLE && controller.play == PlayPhase.MENU,
        enter = AlkalineMotion.fadeIn(),
        exit = AlkalineMotion.fadeOut(),
        modifier = Modifier.align(Alignment.TopStart).padding(20.dp),
    ) {
        FadingGlass { AccountChip(controller) }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun BoxScope.GlobalPromptsLayer(controller: MenuController, ready: Boolean, menuGlass: Boolean) {
    OverlayLayer(ready && controller.eulaPending != null, dim = 0.60f) {
        EulaPrompt(controller)
    }
    OverlayLayer(ready && controller.unsupportedServer != null, dim = 0.60f) {
        UnsupportedServerPrompt(controller)
    }
    if (ready && controller.play == PlayPhase.MENU) {
        NotificationStack(
            controller.notifications,
            seconds = 5,
            newestAtBottom = true,
            alignment = Alignment.End,
            blur = menuGlass,
            hud = false,
            modifier = Modifier.align(Alignment.BottomEnd).padding(20.dp),
        )
    }
    val loadingVisible = controller.phase == MenuPhase.LOADING
    val loadingAlpha = remember { Animatable(if (loadingVisible) 1f else 0f) }
    var loadingMounted by remember { mutableStateOf(loadingVisible) }
    val loadingOutSpec = MaterialTheme.motionScheme.slowEffectsSpec<Float>()
    LaunchedEffect(loadingVisible) {
        if (loadingVisible) {
            loadingMounted = true
            loadingAlpha.snapTo(1f)
        } else if (loadingMounted) {
            loadingAlpha.animateTo(0f, loadingOutSpec)
            loadingMounted = false
        }
    }
    if (loadingMounted) {
        Box(
            Modifier.fillMaxSize().graphicsLayer {
                alpha = loadingAlpha.value
            },
        ) {
            LoadingScreen(controller.loadingStatus)
        }
    }
}

/** Pages rely on [MorphPage] alpha modulation and [MorphState] container flight rather than slide transitions. */
private fun pageTransition(): ContentTransform = EnterTransition.None togetherWith ExitTransition.None

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun LoadingScreen(status: String) {
    Surface(color = MaterialTheme.colorScheme.surface, modifier = Modifier.fillMaxSize()) {
        Box(contentAlignment = Alignment.Center) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Icon(
                    AlkalineLogo.Mark, "Alkaline",
                    Modifier.size(width = 72.dp * AlkalineLogo.ASPECT, height = 72.dp),
                    tint = MaterialTheme.colorScheme.onSurface,
                )
                Spacer(Modifier.height(40.dp))
                LoadingIndicator(Modifier.size(48.dp), color = MaterialTheme.colorScheme.primary)
                Spacer(Modifier.height(16.dp))
                Text(
                    status,
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.height(20.dp),
                )
            }
        }
    }
}

/** Vanilla crosshair at GUI scale 2: two 2-pixel bars, 18 px across. */
@Composable
private fun Crosshair(modifier: Modifier) {
    Box(modifier.size(18.dp)) {
        Surface(Modifier.size(width = 18.dp, height = 2.dp).align(Alignment.Center), color = Color.White.copy(alpha = 0.85f)) {}
        Surface(Modifier.size(width = 2.dp, height = 18.dp).align(Alignment.Center), color = Color.White.copy(alpha = 0.85f)) {}
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun ConnectingCard(controller: MenuController) {
    Panel(Modifier.width(420.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            LoadingIndicator(Modifier.size(40.dp))
            Spacer(Modifier.width(AlkalineSpacing.lg))
            Column(Modifier.weight(1f)) {
                Text(
                    if (controller.singleplayer) "Opening ${controller.playAddress}" else "Joining",
                    style = MaterialTheme.typography.titleMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    if (controller.singleplayer) controller.connectStatus ?: "Starting the server" else controller.playAddress,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            TextButton(onClick = { controller.leave() }, shapes = ButtonDefaults.shapes()) { Text("Cancel") }
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun PauseCard(controller: MenuController) {
    Panel(Modifier.width(380.dp)) {
        Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.fillMaxWidth()) {
            Text("Paused", style = MaterialTheme.typography.titleLargeEmphasized)
            Text(
                controller.playAddress,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(20.dp))
            Button(
                onClick = { controller.resume() },
                shapes = ButtonDefaults.shapes(),
                modifier = Modifier.fillMaxWidth().height(44.dp),
            ) {
                Text("Resume")
            }
            Spacer(Modifier.height(AlkalineSpacing.sm))
            FilledTonalButton(
                onClick = { controller.open(MenuPage.SETTINGS) },
                shapes = ButtonDefaults.shapes(),
                modifier = Modifier.fillMaxWidth().height(42.dp),
            ) {
                Text("Settings")
            }
            if (controller.profiles != null) {
                Spacer(Modifier.height(AlkalineSpacing.sm))
                FilledTonalButton(
                    onClick = { controller.toggleClickGui() },
                    shapes = ButtonDefaults.shapes(),
                    modifier = Modifier.fillMaxWidth().height(42.dp),
                ) {
                    Text("Modules")
                }
            }
            Spacer(Modifier.height(AlkalineSpacing.sm))
            TextButton(
                onClick = { controller.leave() },
                shapes = ButtonDefaults.shapes(),
                modifier = Modifier.fillMaxWidth().height(40.dp),
            ) {
                Text(if (controller.singleplayer) "Save and quit" else "Disconnect")
            }
        }
    }
}
