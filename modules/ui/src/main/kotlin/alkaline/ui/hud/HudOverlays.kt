package alkaline.ui.hud

import alkaline.renderer.vulkan.ui.glass
import alkaline.ui.foundation.FadingGlass
import alkaline.ui.foundation.LocalFrosted
import alkaline.ui.foundation.backdropAlpha
import alkaline.ui.theme.AlkalineMotion
import alkaline.ui.theme.tabular
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp

/** 26.3 boss bar fills approximated from boss_bar sprites, indexed by [HudBossBar.color]. */
private val BossColors = longArrayOf(0xFFEC5AC8, 0xFF3FA9F5, 0xFFE6453C, 0xFF5BD64A, 0xFFF2D230, 0xFF9B4FE0, 0xFFEDEDED)

/** Vanilla fixed overlays: hurt/freezing vignettes, title and subtitle, action bar, boss bars, and Tab player list. */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun FixedOverlays(hud: HudState) {
    val overlays = hud.overlays
    val white = Color.White
    val shadow = Shadow(Color.Black.copy(alpha = 0.7f), Offset(2f, 2f), 3f)
    val freezing = overlays.freezing.coerceIn(0f, 1f)
    val hurt = if (overlays.hurtTicks > 0) (overlays.hurtTicks / 10f).coerceIn(0f, 1f) * 0.24f else 0f
    Box(Modifier.fillMaxSize()) {
        if (freezing > 0f || hurt > 0f) {
            Canvas(Modifier.fillMaxSize()) {
                val radius = maxOf(size.width, size.height) * 0.72f
                val center = Offset(size.width * 0.5f, size.height * 0.5f)
                if (freezing > 0f) {
                    val ice = Color(0xFF8CD6FF)
                    drawRect(
                        Brush.radialGradient(
                            0.38f to ice.copy(alpha = 0f),
                            1.0f to ice.copy(alpha = freezing * 0.52f),
                            center = center,
                            radius = radius,
                        ),
                    )
                }
                if (hurt > 0f) {
                    val red = Color(0xFFFF2424)
                    drawRect(
                        Brush.radialGradient(
                            0.45f to red.copy(alpha = 0f),
                            1.0f to red.copy(alpha = hurt),
                            center = center,
                            radius = radius,
                        ),
                    )
                }
            }
        }
        if (overlays.titleAlpha > 0f && (overlays.title.isNotEmpty() || overlays.subtitle.isNotEmpty())) {
            Column(Modifier.align(Alignment.Center).offset(y = (-40).dp), horizontalAlignment = Alignment.CenterHorizontally) {
                Text(
                    rememberFormatted(overlays.title, white),
                    color = white.copy(alpha = overlays.titleAlpha),
                    style = MaterialTheme.typography.displayMedium.copy(shadow = shadow),
                    textAlign = TextAlign.Center,
                )
                if (overlays.subtitle.isNotEmpty()) {
                    Text(
                        rememberFormatted(overlays.subtitle, white),
                        color = white.copy(alpha = overlays.titleAlpha),
                        style = MaterialTheme.typography.titleLarge.copy(shadow = shadow),
                        textAlign = TextAlign.Center,
                    )
                }
            }
        }
        if (overlays.actionBarAlpha > 0f && overlays.actionBar.isNotEmpty()) {
            Text(
                rememberFormatted(overlays.actionBar, white),
                color = white.copy(alpha = overlays.actionBarAlpha),
                style = MaterialTheme.typography.bodyLarge.copy(shadow = shadow),
                modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = Px * 68),
            )
        }
        if (overlays.bossBars.isNotEmpty()) {
            BossBars(overlays.bossBars, Modifier.align(Alignment.TopCenter).padding(top = Px * 3))
        }
        var lastPlayers by remember { mutableStateOf(overlays) }
        val showList = overlays.showPlayers && overlays.players.isNotEmpty()
        if (showList) lastPlayers = overlays
        AnimatedVisibility(
            visible = showList,
            enter = AlkalineMotion.modalEnter(),
            exit = AlkalineMotion.modalExit(),
            modifier = Modifier.align(Alignment.TopCenter).padding(top = 24.dp),
        ) {
            FadingGlass { PlayerListOverlay(lastPlayers, Modifier) }
        }
    }
}

/** BossHealthOverlay layout: 182x5 GUI-pixel rounded tracks with spring-smoothed fill and segment notches. */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun BossBars(bars: List<HudBossBar>, modifier: Modifier) {
    val white = Color.White
    val style = MaterialTheme.typography.bodySmall.copy(
        shadow = Shadow(Color.Black.copy(alpha = 0.7f), Offset(1f, 1f), 2f),
    )
    Column(
        modifier.animateContentSize(MaterialTheme.motionScheme.defaultSpatialSpec()),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(Px * 4),
    ) {
        for (bar in bars) {
            key(bar.id.takeIf { it != 0L } ?: bar.name) {
                Text(rememberFormatted(bar.name, white), style = style, maxLines = 1)
                val fill = Color(BossColors[bar.color.coerceIn(0, BossColors.size - 1)])
                val animatedProgress = animateFloatAsState(
                    bar.progress.coerceIn(0f, 1f),
                    MaterialTheme.motionScheme.fastEffectsSpec(),
                    label = "boss-bar",
                )
                Canvas(Modifier.size(Px * 182, Px * 5)) {
                    val progress = animatedProgress.value
                    val radius = CornerRadius(size.height / 2f)
                    drawRoundRect(fill.copy(alpha = 0.3f), cornerRadius = radius)
                    if (progress > 0f) {
                        drawRoundRect(fill, size = Size(size.width * progress, size.height), cornerRadius = radius)
                    }
                    for (notch in 1 until bar.notches) {
                        val x = size.width * notch / bar.notches
                        drawLine(
                            Color.Black.copy(alpha = 0.35f),
                            Offset(x, 0f),
                            Offset(x, size.height),
                            strokeWidth = 1.5f,
                        )
                    }
                }
            }
        }
    }
}

/** GuiPlayerTabOverlay in a frosted card: header, up to four columns of twenty players with ping, and footer. */
@Composable
private fun PlayerListOverlay(overlays: HudOverlaysSlice, modifier: Modifier) {
    val base = MaterialTheme.colorScheme.onSurface
    val columns = overlays.players.take(80).chunked(20)
    val shape = MaterialTheme.shapes.medium
    val frosted = LocalFrosted.current
    Surface(
        shape = shape,
        color = MaterialTheme.colorScheme.surfaceContainer.copy(alpha = backdropAlpha(0.74f)),
        border = if (frosted) null else BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f)),
        modifier = modifier.glass(shape),
    ) {
        Column(
            Modifier.padding(14.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            if (overlays.playerListHeader.isNotBlank()) {
                Text(
                    rememberFormatted(overlays.playerListHeader, base),
                    style = MaterialTheme.typography.bodyMedium,
                    textAlign = TextAlign.Center,
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(20.dp)) {
                for (column in columns) {
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        for (player in column) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    rememberFormatted(player.name, base),
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = if (player.spectator) base.copy(alpha = 0.55f) else base,
                                    modifier = Modifier.widthIn(min = 120.dp),
                                )
                                Text(
                                    "${player.ping} ms",
                                    style = MaterialTheme.typography.labelSmall.tabular(),
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                }
            }
            if (overlays.playerListFooter.isNotBlank()) {
                Text(
                    rememberFormatted(overlays.playerListFooter, base),
                    style = MaterialTheme.typography.bodyMedium,
                    textAlign = TextAlign.Center,
                )
            }
        }
    }
}
