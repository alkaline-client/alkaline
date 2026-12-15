package alkaline.ui.hud

import alkaline.client.modules.Module
import alkaline.client.modules.Modules
import alkaline.config.ConfigSnapshot
import alkaline.music.MusicPlayer
import alkaline.renderer.vulkan.ui.glass
import alkaline.renderer.vulkan.ui.sceneAnchor
import alkaline.ui.foundation.FadingGlass
import alkaline.ui.foundation.pngBitmap
import alkaline.ui.music.MusicController
import alkaline.ui.theme.AlkalineIcons
import alkaline.ui.theme.AlkalineMotion
import alkaline.ui.theme.AlkalineSpacing
import alkaline.ui.theme.tabular
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.text.BasicText
import kotlinx.coroutines.delay
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.floor
import kotlin.math.roundToInt

/** One vanilla GUI pixel at element scale 1 (matches vanilla's Normal GUI scale). */
internal val Px: Dp = 2.dp

internal val TextShadow = Shadow(Color.Black.copy(alpha = 0.6f), Offset(1f, 1f), 2f)

private val CLOCK_24H: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm", Locale.ROOT)
private val CLOCK_12H: DateTimeFormatter = DateTimeFormatter.ofPattern("h:mm a", Locale.ROOT)
private val FACING_NAMES = arrayOf("S", "SW", "W", "NW", "N", "NE", "E", "SE")

/** Whether the element being drawn frosts the scene behind its surfaces (its module's Blur option). */
private val LocalHudBlur = staticCompositionLocalOf { false }

/** The music player, for the Now playing element; null where there is none. */
val LocalMusic = staticCompositionLocalOf<MusicController?> { null }

/** The frosted backdrop of a HUD surface when its module's Blur option is enabled. */
@Composable
internal fun Modifier.hudGlass(radius: Dp, opacity: Float = 1f): Modifier =
    glass(radius, enabled = LocalHudBlur.current, hud = true, opacity = opacity)

/** Shared frosted card surface for multi-line HUD widgets (Potions, Scoreboard, Target, Armor, Items). */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun HudCard(
    modifier: Modifier = Modifier,
    alpha: Float = 0.62f,
    content: @Composable () -> Unit,
) {
    Surface(
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surfaceContainer.copy(alpha = alpha),
        contentColor = MaterialTheme.colorScheme.onSurface,
        modifier = modifier.hudGlass(16.dp),
        content = content,
    )
}

private typealias HudModuleRenderer = @Composable (HudState, ConfigSnapshot, Boolean) -> Unit

private fun chipRenderer(
    textOf: (HudReadouts, ConfigSnapshot, Boolean) -> String?,
): HudModuleRenderer = { hud, options, preview ->
    textOf(hud.readouts, options, preview)?.let { Chip(it) }
}

/**
 * Declarative registry mapping each built-in HUD [Module] to its composable renderer.
 * Adding a new HUD module requires registering one entry here instead of editing HUD orchestration code.
 */
internal val BuiltInHudRenderers: Map<Module, HudModuleRenderer> = mapOf(
    Modules.FPS to chipRenderer { readouts, _, _ -> "${readouts.fps} FPS" },
    Modules.COORDINATES to chipRenderer { readouts, options, _ ->
        val text = "X ${floor(readouts.x).toInt()}  Y ${floor(readouts.y).toInt()}  Z ${floor(readouts.z).toInt()}"
        if (options.get(Modules.COORDINATES_FACING)) "$text  ${facing(readouts.yaw)}" else text
    },
    Modules.CPS to chipRenderer { readouts, options, _ ->
        if (options.get(Modules.CPS_RIGHT)) "${readouts.leftCps} | ${readouts.rightCps} CPS" else "${readouts.leftCps} CPS"
    },
    Modules.SPEED to chipRenderer { readouts, _, _ -> String.format(Locale.ROOT, "%.1f blocks/s", readouts.speed) },
    Modules.PING to chipRenderer { readouts, _, _ -> if (readouts.ping < 0) "— ms" else "${readouts.ping} ms" },
    Modules.CLOCK to { _, options, _ -> ClockChip(options.get(Modules.CLOCK_24_HOUR)) },
    Modules.SERVER to chipRenderer { readouts, _, preview ->
        readouts.server.ifEmpty { if (preview) "play.example.net" else "Singleplayer" }
    },
    Modules.TOGGLE_SPRINT to chipRenderer { readouts, options, preview ->
        val status = readouts.movementStatus.ifEmpty { if (preview) HudFrame.SAMPLE.movementStatus else "" }
        if (options.get(Modules.TOGGLE_SPRINT_READOUT) && status.isNotEmpty()) status else null
    },
    Modules.REACH to chipRenderer { readouts, _, preview ->
        val reach = if (readouts.reach < 0f && preview) HudFrame.SAMPLE.reach else readouts.reach
        if (reach < 0f) "— blocks" else String.format(Locale.ROOT, "%.2f blocks", reach)
    },
    Modules.COMBO to chipRenderer { readouts, _, preview ->
        val combo = if (readouts.combo == 0 && preview) HudFrame.SAMPLE.combo else readouts.combo
        if (combo == 0) "No combo" else "$combo combo"
    },
    Modules.KEYSTROKES to { hud, options, _ -> Keystrokes(hud.readouts, options) },
    Modules.MUSIC to { _, options, preview -> NowPlaying(options, preview) },
    Modules.POTIONS to { hud, _, preview -> Potions(hud.potions, preview) },
    Modules.NOTIFICATIONS to { _, options, preview -> NotificationsElement(options, preview) },
    Modules.SCOREBOARD to { hud, options, preview -> Scoreboard(hud.scoreboard, options, preview) },
    Modules.CHAT to { hud, options, preview -> Chat(hud.chat, options, preview) },
    Modules.STATUS to { hud, _, preview -> Status(hud.vitals, preview) },
    Modules.HOTBAR to { hud, _, _ -> Hotbar(hud.hotbar) },
    Modules.TARGET to { hud, _, preview ->
        (hud.target ?: if (preview) HudFrame.SAMPLE.target else null)?.let { TargetCard(it) }
    },
    Modules.ARMOR to { hud, options, preview ->
        val armor = hud.armor
        val shown = if (preview && armor.armorPieces.all { it == null }) {
            HudArmor(HudFrame.SAMPLE.armorPieces, HudFrame.SAMPLE.held, HudFrame.SAMPLE.itemCounts)
        } else {
            armor
        }
        ArmorStatus(shown, options)
    },
    Modules.ITEMS to { hud, _, preview ->
        ItemCounts(hud.armor.itemCounts.ifEmpty { if (preview) HudFrame.SAMPLE.itemCounts else emptyList() })
    },
)

/** Draws one HUD module's element; [preview] shows sample values where the game has none (HUD editor). */
@Composable
internal fun HudElement(module: Module, hud: HudState, options: ConfigSnapshot, preview: Boolean) {
    val renderer = BuiltInHudRenderers[module] ?: return
    val blur = Modules.blur(module)?.let { options.get(it) } ?: false
    CompositionLocalProvider(LocalHudBlur provides blur) {
        renderer(hud, options, preview)
    }
}

@Composable
private fun NotificationsElement(options: ConfigSnapshot, preview: Boolean) {
    val anchor = options.get(Modules.NOTIFICATIONS.placement().anchor())
    val alignment = when (anchor.column()) {
        0 -> Alignment.Start
        1 -> Alignment.CenterHorizontally
        else -> Alignment.End
    }
    val blur = LocalHudBlur.current
    if (preview) {
        NotificationCard(
            remember { Notification("Resource packs applied", "Xe Lite", Notification.Kind.SUCCESS) },
            blur,
            hud = true,
        )
        return
    }
    val notifications = LocalNotifications.current ?: return
    NotificationStack(
        notifications,
        options.get(Modules.NOTIFICATIONS_SECONDS),
        anchor.row() > 0,
        alignment,
        blur,
        hud = true,
    )
}

@Composable
private fun ClockChip(use24Hour: Boolean) {
    val formatter = if (use24Hour) CLOCK_24H else CLOCK_12H
    val text by produceState(initialValue = LocalTime.now().format(formatter), formatter) {
        while (true) {
            val now = LocalTime.now()
            value = now.format(formatter)
            val waitMillis = ((60 - now.second) * 1000L - now.nano / 1_000_000L + 50L).coerceAtLeast(250L)
            delay(waitMillis)
        }
    }
    Chip(text)
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun NowPlaying(options: ConfigSnapshot, preview: Boolean) {
    val music = LocalMusic.current
    val state = music?.state
    val track = state?.track?.takeIf { state.status != MusicPlayer.Status.STOPPED }
    if (track == null && !preview) return
    val title = track?.title ?: "Song title"
    val byline = state?.liveTitle ?: track?.byline ?: "Artist"
    val playing = state?.status == MusicPlayer.Status.PLAYING
    var progress by remember(track?.location) { mutableFloatStateOf(0.4f) }
    if (music != null && track != null) {
        LaunchedEffect(music, track.location, playing) {
            fun sample(): Float {
                val duration = track.durationMillis
                return if (duration != null && duration > 0) {
                    (music.player.positionMillis().toFloat() / duration).coerceIn(0f, 1f)
                } else {
                    1f
                }
            }
            progress = sample()
            while (playing) {
                delay(500)
                progress = sample()
            }
        }
    }
    val smoothProgress = animateFloatAsState(
        progress.coerceIn(0f, 1f),
        MaterialTheme.motionScheme.fastEffectsSpec(),
        label = "hud-now-playing-progress",
    )
    val cover = state?.cover
    val bitmap = remember(cover) { cover?.let(::pngBitmap) }
    val primaryColor = MaterialTheme.colorScheme.primary
    Surface(
        shape = MaterialTheme.shapes.small,
        color = MaterialTheme.colorScheme.surfaceContainer.copy(alpha = 0.62f),
        contentColor = MaterialTheme.colorScheme.onSurface,
        modifier = Modifier.hudGlass(10.dp).widthIn(max = 260.dp),
    ) {
        Column {
            Row(
                Modifier.padding(start = 6.dp, end = AlkalineSpacing.md, top = 6.dp, bottom = AlkalineSpacing.xs),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (options.get(Modules.MUSIC_COVER)) {
                    if (bitmap != null) {
                        Image(
                            bitmap, null,
                            Modifier.size(32.dp).clip(MaterialTheme.shapes.extraSmall),
                            contentScale = ContentScale.Crop,
                        )
                    } else {
                        Box(
                            Modifier.size(32.dp).clip(MaterialTheme.shapes.extraSmall)
                                .background(MaterialTheme.colorScheme.surfaceContainerHighest),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(AlkalineIcons.Music, null, Modifier.size(16.dp))
                        }
                    }
                    Spacer(Modifier.width(AlkalineSpacing.sm))
                }
                Column {
                    Text(title, style = MaterialTheme.typography.labelLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(
                        byline,
                        style = MaterialTheme.typography.labelSmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            Box(
                Modifier.padding(horizontal = 10.dp).padding(bottom = 5.dp).fillMaxWidth().height(2.dp)
                    .clip(RoundedCornerShape(1.dp)).background(MaterialTheme.colorScheme.onSurface.copy(alpha = 0.15f))
                    .drawBehind {
                        val value = smoothProgress.value
                        if (value > 0f) {
                            drawRect(primaryColor, size = Size(size.width * value, size.height))
                        }
                    },
            )
        }
    }
}

/** EntityPlayer's eight-way facing from Minecraft yaw (0 south, 90 west). */
internal fun facing(yaw: Float): String = FACING_NAMES[Math.floorMod((yaw / 45f).roundToInt(), 8)]

/** Single-line frosted pill shared by every readout module. */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun Chip(text: String) {
    Surface(
        shape = MaterialTheme.shapes.small,
        color = MaterialTheme.colorScheme.surfaceContainer.copy(alpha = 0.62f),
        contentColor = MaterialTheme.colorScheme.onSurface,
        modifier = Modifier.hudGlass(10.dp),
    ) {
        Text(
            text,
            style = MaterialTheme.typography.labelLargeEmphasized.tabular(),
            maxLines = 1,
            modifier = Modifier.padding(horizontal = AlkalineSpacing.md, vertical = 6.dp),
        )
    }
}

@Composable
private fun Keystrokes(readouts: HudReadouts, options: ConfigSnapshot) {
    val labels = readouts.keyLabels
    Column(verticalArrangement = Arrangement.spacedBy(4.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Key(labels.getOrElse(0) { "W" }, readouts.keys and HudFrame.KEY_FORWARD != 0, 40.dp)
        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            Key(labels.getOrElse(1) { "A" }, readouts.keys and HudFrame.KEY_LEFT != 0, 40.dp)
            Key(labels.getOrElse(2) { "S" }, readouts.keys and HudFrame.KEY_BACK != 0, 40.dp)
            Key(labels.getOrElse(3) { "D" }, readouts.keys and HudFrame.KEY_RIGHT != 0, 40.dp)
        }
        if (options.get(Modules.KEYSTROKES_MOUSE)) {
            val cps = options.get(Modules.KEYSTROKES_CPS)
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                Key("LMB", readouts.keys and HudFrame.KEY_ATTACK != 0, 62.dp, if (cps) "${readouts.leftCps} CPS" else null)
                Key("RMB", readouts.keys and HudFrame.KEY_USE != 0, 62.dp, if (cps) "${readouts.rightCps} CPS" else null)
            }
        }
        if (options.get(Modules.KEYSTROKES_SPACE)) {
            Key("—", readouts.keys and HudFrame.KEY_JUMP != 0, 128.dp, height = 22.dp)
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun Key(label: String, held: Boolean, width: Dp, detail: String? = null, height: Dp = 40.dp) {
    val scheme = MaterialTheme.colorScheme
    val effects = MaterialTheme.motionScheme.fastEffectsSpec<Color>()
    val container = animateColorAsState(
        if (held) scheme.primaryContainer else scheme.surfaceContainer.copy(alpha = 0.62f),
        effects,
        label = "key-bg",
    )
    val content = animateColorAsState(
        if (held) scheme.onPrimaryContainer else scheme.onSurface,
        effects,
        label = "key-fg",
    )
    val pressScale = animateFloatAsState(
        if (held) 0.94f else 1f,
        MaterialTheme.motionScheme.fastSpatialSpec(),
        label = "key-scale",
    )
    val shape = MaterialTheme.shapes.small
    Box(
        Modifier.size(width, height)
            .graphicsLayer {
                val scale = pressScale.value
                scaleX = scale
                scaleY = scale
            }
            .hudGlass(10.dp)
            .clip(shape)
            .drawBehind { drawRect(container.value) },
        contentAlignment = Alignment.Center,
    ) {
        Column(verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
            BasicText(
                label.uppercase(Locale.ROOT).take(6),
                style = MaterialTheme.typography.labelLarge,
                color = { content.value },
                maxLines = 1,
            )
            if (detail != null) {
                BasicText(
                    detail,
                    style = MaterialTheme.typography.labelSmall.tabular(),
                    color = { content.value },
                    maxLines = 1,
                )
            }
        }
    }
}

/** Potion.getDurationString: m:ss, or **:** for practically infinite durations. */
internal fun duration(ticks: Int): String {
    if (ticks < 0 || ticks > 32147) return "**:**"
    val seconds = ticks / 20
    return String.format(Locale.ROOT, "%d:%02d", seconds / 60, seconds % 60)
}

private val Roman = arrayOf("", "I", "II", "III", "IV", "V", "VI", "VII", "VIII", "IX", "X")

@Composable
private fun Potions(activeEffects: List<HudEffect>, preview: Boolean) {
    val effects = activeEffects.ifEmpty { if (preview) HudFrame.SAMPLE.effects else emptyList() }
    if (effects.isEmpty()) return
    val sprites = LocalHudSprites.current
    val inventory = sprites?.texture("gui/container/inventory")
    HudCard {
        Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            for (effect in effects) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    val modernIcon = effect.iconTexture?.let { sprites?.texture(it) }
                    if (modernIcon != null) {
                        Canvas(Modifier.size(18.dp * 1.5f)) {
                            drawImage(
                                modernIcon, IntOffset.Zero, IntSize(modernIcon.width, modernIcon.height),
                                IntOffset.Zero, IntSize(size.width.toInt(), size.height.toInt()),
                                filterQuality = FilterQuality.None,
                            )
                        }
                        Spacer(Modifier.width(AlkalineSpacing.sm))
                    } else if (inventory != null && effect.iconIndex >= 0) {
                        Canvas(Modifier.size(18.dp * 1.5f)) {
                            sprite(
                                inventory, (effect.iconIndex % 8) * 18, 198 + (effect.iconIndex / 8) * 18, 18, 18,
                                Offset.Zero, size.width / 18f,
                            )
                        }
                        Spacer(Modifier.width(AlkalineSpacing.sm))
                    }
                    Column {
                        val level = Roman.getOrElse(effect.level) { effect.level.toString() }
                        Text(
                            if (effect.level > 1) "${effect.name} $level" else effect.name,
                            style = MaterialTheme.typography.labelLarge,
                        )
                        Text(
                            duration(effect.ticks),
                            style = MaterialTheme.typography.labelSmall.tabular(),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun Scoreboard(scoreboard: HudScoreboard, options: ConfigSnapshot, preview: Boolean) {
    val title = scoreboard.sidebarTitle ?: if (preview) HudFrame.SAMPLE.sidebarTitle else null
    title ?: return
    val lines = if (scoreboard.sidebarTitle != null) scoreboard.sidebar else HudFrame.SAMPLE.sidebar
    val numbers = options.get(Modules.SCOREBOARD_NUMBERS)
    val base = MaterialTheme.colorScheme.onSurface
    val style = MaterialTheme.typography.bodySmall.copy(shadow = TextShadow)
    HudCard(modifier = Modifier.widthIn(min = 120.dp), alpha = 0.5f) {
        Column(
            Modifier.padding(horizontal = 10.dp, vertical = AlkalineSpacing.sm),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                rememberFormatted(title, base),
                style = MaterialTheme.typography.titleSmall.copy(shadow = TextShadow),
                modifier = Modifier.align(Alignment.CenterHorizontally),
                maxLines = 1,
            )
            Spacer(Modifier.height(2.dp))
            for (line in lines) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(rememberFormatted(line.text, base), style = style, maxLines = 1)
                    if (numbers) {
                        Spacer(Modifier.width(AlkalineSpacing.md))
                        val score = line.scoreText
                        if (score == null) {
                            Text(line.score.toString(), style = style.tabular(), color = Color(0xFFFF5555), maxLines = 1)
                        } else if (score.isNotEmpty()) {
                            Text(rememberFormatted(score, base), style = style.tabular(), maxLines = 1)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun Chat(slice: HudChatSlice, options: ConfigSnapshot, preview: Boolean) {
    val typing = LocalChatInput.current
    if (typing != null && typing.open) {
        ChatBox(slice, typing)
        return
    }
    val lines = options.get(Modules.CHAT_LINES)
    val fadeTicks = options.get(Modules.CHAT_FADE_SECONDS) * 20L
    val visible = slice.chat.ifEmpty { if (preview) HudFrame.SAMPLE.chat else emptyList() }.take(lines)
        .filter { preview || slice.tick - it.ageTicks < fadeTicks }
    if (visible.isEmpty()) {
        if (preview) Spacer(Modifier.size(320.dp, 24.dp))
        return
    }
    RecentChat(visible, if (preview) null else slice.tick, fadeTicks)
}

/** Nine-slot hotbar with spring-sliding selection indicator, optional offhand slot, and attack cooldown bar. */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun Hotbar(hotbar: HudHotbar) {
    val scheme = MaterialTheme.colorScheme
    val sprites = LocalHudSprites.current
    val selectedSlot = hotbar.selected.coerceIn(0, 8)
    val indicatorOffset = animateDpAsState(
        Px * 20 * selectedSlot,
        MaterialTheme.motionScheme.fastSpatialSpec(),
        label = "hotbar-indicator",
    )
    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(AlkalineSpacing.xs)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(AlkalineSpacing.sm)) {
            AnimatedVisibility(
                visible = hotbar.offhand != null,
                enter = AlkalineMotion.modalEnter(),
                exit = AlkalineMotion.modalExit(),
            ) {
                FadingGlass {
                    Surface(
                        shape = RoundedCornerShape(Px * 5),
                        color = scheme.surfaceContainer.copy(alpha = 0.6f),
                        modifier = Modifier.hudGlass(Px * 5),
                    ) {
                        Box(Modifier.padding(Px * 1).size(Px * 20), contentAlignment = Alignment.Center) {
                            hotbar.offhand?.let { ItemIcon(it, sprites) }
                        }
                    }
                }
            }
            Surface(
                shape = RoundedCornerShape(Px * 5),
                color = scheme.surfaceContainer.copy(alpha = 0.6f),
                modifier = Modifier.hudGlass(Px * 5),
            ) {
                Box(Modifier.padding(Px * 1)) {
                    Box(
                        Modifier.offset { IntOffset(indicatorOffset.value.roundToPx(), 0) }
                            .size(Px * 20)
                            .clip(RoundedCornerShape(Px * 4))
                            .background(scheme.primaryContainer.copy(alpha = 0.9f)),
                    )
                    Row {
                        for (slot in 0 until 9) {
                            Box(Modifier.size(Px * 20), contentAlignment = Alignment.Center) {
                                val item = hotbar.hotbar.getOrNull(slot)
                                if (item != null) ItemIcon(item, sprites)
                            }
                        }
                    }
                }
            }
        }
        val recharge = hotbar.attackCooldown.coerceIn(0f, 1f)
        if (recharge < 0.999f) {
            val smoothCooldown = animateFloatAsState(
                recharge,
                MaterialTheme.motionScheme.fastEffectsSpec(),
                label = "attack-cooldown",
            )
            val cooldownColor = scheme.primary
            Box(
                Modifier.width(Px * 48).height(3.dp).clip(RoundedCornerShape(2.dp))
                    .background(scheme.surfaceContainerHighest.copy(alpha = 0.7f))
                    .drawBehind {
                        val w = smoothCooldown.value
                        if (w > 0f) drawRect(cooldownColor, size = Size(size.width * w, size.height))
                    },
            )
        }
    }
}

private val glintAnchors = AtomicInteger(0)

/** Renders an item sprite at 16 vanilla pixels with durability bar, stack count, and GPU glint anchor. */
@Composable
internal fun ItemIcon(item: HudItem, sprites: HudSprites?) {
    val bitmap = item.icon?.let { sprites?.texture(it) }
    // The game draws animated glint on the GPU over this anchor so the Compose layer remains cached.
    val slot = remember { glintAnchors.getAndIncrement() }
    Box(Modifier.size(Px * 16)) {
        if (bitmap != null) {
            val anchor = if (item.glint) Modifier.sceneAnchor("glint:$slot:${item.glintStyle}:${item.icon}") else Modifier
            Canvas(Modifier.size(Px * 16).then(anchor)) {
                drawImage(
                    bitmap, IntOffset.Zero, IntSize(bitmap.width, bitmap.height), IntOffset.Zero,
                    IntSize(size.width.toInt(), size.height.toInt()), filterQuality = FilterQuality.None,
                )
            }
        }
        if (item.durability in 0f..0.999f) {
            Canvas(Modifier.size(Px * 16)) {
                val unit = size.width / 16f
                val hue = item.durability * 120f / 360f
                drawRect(Color.Black, Offset(2f * unit, 13f * unit), Size(13f * unit, 2f * unit))
                drawRect(Color.hsv(hue * 360f, 1f, 1f), Offset(2f * unit, 13f * unit), Size(13f * unit * item.durability, unit))
            }
        }
        if (item.count > 1) {
            Text(
                item.count.toString(),
                style = TextStyle(
                    fontWeight = FontWeight.Bold,
                    fontSize = MaterialTheme.typography.labelMedium.fontSize,
                    shadow = Shadow(Color.Black, Offset(1.5f, 1.5f), 1f),
                ),
                color = Color.White,
                modifier = Modifier.align(Alignment.BottomEnd),
                maxLines = 1,
                overflow = TextOverflow.Visible,
            )
        }
    }
}

/** Draws a texel rectangle of a pixel-art texture at [scale] screen pixels per texel, hard-edged. */
internal fun DrawScope.sprite(image: ImageBitmap, u: Int, v: Int, width: Int, height: Int, at: Offset, scale: Float) {
    if (u + width > image.width || v + height > image.height) return
    drawImage(
        image, IntOffset(u, v), IntSize(width, height), IntOffset(at.x.roundToInt(), at.y.roundToInt()),
        IntSize((width * scale).roundToInt(), (height * scale).roundToInt()), filterQuality = FilterQuality.None,
    )
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun TargetCard(target: HudTarget) {
    val scheme = MaterialTheme.colorScheme
    val sprites = LocalHudSprites.current
    val fraction = (target.health / target.maxHealth).coerceIn(0f, 1f)
    val smoothHealth = animateFloatAsState(
        fraction,
        MaterialTheme.motionScheme.fastEffectsSpec(),
        label = "target-health",
    )
    HudCard {
        Column(
            Modifier.width(224.dp).padding(horizontal = AlkalineSpacing.md, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    rememberFormatted(target.name, scheme.onSurface),
                    style = MaterialTheme.typography.titleSmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Text(String.format(Locale.ROOT, "%.1f ❤", target.health / 2f), style = MaterialTheme.typography.labelLarge.tabular())
            }
            Box(
                Modifier.fillMaxWidth().height(6.dp).clip(RoundedCornerShape(3.dp))
                    .background(scheme.surfaceContainerHighest)
                    .drawBehind {
                        val w = smoothHealth.value
                        if (w > 0f) {
                            drawRect(Color.hsv(w * 120f, 0.75f, 0.9f), size = Size(size.width * w, size.height))
                        }
                    },
            )
            Row(verticalAlignment = Alignment.CenterVertically) {
                for (item in target.armor + target.held) {
                    Box(Modifier.size(Px * 16)) { if (item != null) ItemIcon(item.copy(count = 1), sprites) }
                }
                Spacer(Modifier.weight(1f))
                Text(
                    String.format(Locale.ROOT, "%.1f m", target.distance),
                    style = MaterialTheme.typography.labelMedium.tabular(),
                    color = scheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun ArmorStatus(armor: HudArmor, options: ConfigSnapshot) {
    val sprites = LocalHudSprites.current
    val items = if (options.get(Modules.ARMOR_HELD)) armor.armorPieces + armor.held else armor.armorPieces
    val numbers = options.get(Modules.ARMOR_NUMBERS)
    if (items.all { it == null }) return
    HudCard {
        Column(Modifier.padding(6.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            for (item in items) {
                if (item == null) continue
                Row(verticalAlignment = Alignment.CenterVertically) {
                    ItemIcon(item.copy(count = 1), sprites)
                    if (numbers && item.usesLeft >= 0) {
                        Spacer(Modifier.width(6.dp))
                        Text(
                            item.usesLeft.toString(),
                            style = MaterialTheme.typography.labelLarge.tabular(),
                            color = Color.hsv(item.durability.let { if (it < 0f) 1f else it } * 120f, 0.55f, 1f),
                        )
                    } else if (item.count > 1) {
                        Spacer(Modifier.width(6.dp))
                        Text(item.count.toString(), style = MaterialTheme.typography.labelLarge.tabular())
                    }
                }
            }
        }
    }
}

@Composable
private fun ItemCounts(counts: List<HudCount>) {
    if (counts.isEmpty()) return
    val sprites = LocalHudSprites.current
    HudCard {
        Column(Modifier.padding(6.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            for (count in counts) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    ItemIcon(count.item, sprites)
                    Spacer(Modifier.width(6.dp))
                    Text(count.count.toString(), style = MaterialTheme.typography.labelLarge.tabular())
                }
            }
        }
    }
}
