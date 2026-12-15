package alkaline.ui.music

import alkaline.music.MusicPlayer
import alkaline.music.Origin
import alkaline.music.Repeat
import alkaline.music.Track
import alkaline.music.formatTime
import alkaline.ui.foundation.EmptyState
import alkaline.ui.foundation.SegmentedToggleGroup
import alkaline.ui.foundation.backdropAlpha
import alkaline.ui.foundation.pngBitmap
import alkaline.ui.theme.AlkalineIcons
import alkaline.ui.theme.AlkalineMotion
import alkaline.ui.theme.AlkalineSpacing
import alkaline.ui.theme.tabular
import androidx.compose.ui.unit.IntOffset
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.LinearWavyProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import java.util.Locale

/**
 * The ClickGUI's Music section: Now Playing header (cover, transport controls, seek bar, volume)
 * above four tabs (Queue, Playlists, Library, Search).
 */
@Composable
internal fun MusicSection(music: MusicController, onOpenUrl: (String) -> Unit) {
    val tabs = remember { MusicTab.entries.map { it to it.label } }
    val spatial = AlkalineMotion.defaultSpatial<IntOffset>()
    val fastSpatial = AlkalineMotion.fastSpatial<IntOffset>()
    val outEffects = AlkalineMotion.fastEffects<Float>()
    Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(AlkalineSpacing.md)) {
        NowPlaying(music)
        SegmentedToggleGroup(tabs, music.tab, onSelect = { music.tab = it }, modifier = Modifier.fillMaxWidth())
        AnimatedContent(
            targetState = music.tab,
            transitionSpec = {
                AlkalineMotion.sharedAxisX(targetState.ordinal >= initialState.ordinal, spatial, fastSpatial, outEffects)
            },
            modifier = Modifier.weight(1f).fillMaxWidth(),
            label = "music-tab",
        ) { tab ->
            when (tab) {
                MusicTab.QUEUE -> QueueTab(music)
                MusicTab.PLAYLISTS -> PlaylistsTab(music)
                MusicTab.LIBRARY -> LibraryTab(music)
                MusicTab.SEARCH -> SearchTab(music, onOpenUrl)
            }
        }
    }
}

// ---- now playing ------------------------------------------------------------------------------------------------

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun NowPlaying(music: MusicController) {
    val state = music.state
    val player = music.player
    val track = state.track
    val scheme = MaterialTheme.colorScheme
    Surface(
        shape = MaterialTheme.shapes.large,
        color = scheme.surfaceContainerHigh.copy(alpha = backdropAlpha(0.68f)),
    ) {
        Column(
            Modifier.padding(start = 14.dp, end = 10.dp, top = AlkalineSpacing.md, bottom = 6.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Cover(state.cover, 60.dp)
                Spacer(Modifier.width(AlkalineSpacing.lg))
                Column(Modifier.weight(1f)) {
                    Text(
                        track?.title ?: "Nothing playing",
                        style = MaterialTheme.typography.titleLargeEmphasized,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    val detail = when {
                        state.status == MusicPlayer.Status.LOADING -> "Loading…"
                        state.liveTitle != null -> state.liveTitle
                        track != null -> listOfNotNull(track.artist, track.album).joinToString(" · ").ifEmpty { track.byline }
                        else -> "Search, paste a link, or play from your library."
                    }
                    Text(
                        detail ?: "",
                        style = MaterialTheme.typography.bodyMedium,
                        color = scheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    state.error?.let {
                        Text(
                            it,
                            style = MaterialTheme.typography.bodySmall,
                            color = scheme.error,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                Spacer(Modifier.width(AlkalineSpacing.md))
                Controls(music)
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Progress(player, track, state.status == MusicPlayer.Status.LOADING, Modifier.weight(1f))
                Spacer(Modifier.width(AlkalineSpacing.lg))
                VolumeControl(music)
                Options(music)
            }
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun Controls(music: MusicController) {
    val state = music.state
    val player = music.player
    val playCorner by animateDpAsState(
        if (state.playing) 16.dp else 28.dp,
        MaterialTheme.motionScheme.fastSpatialSpec(),
        label = "play-morph",
    )
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(2.dp)) {
        Toggle(AlkalineIcons.Shuffle, "Shuffle", state.shuffle) { player.shuffle(!state.shuffle) }
        IconButton(onClick = { player.previous() }, shapes = IconButtonDefaults.shapes()) {
            Icon(AlkalineIcons.Previous, "Previous", Modifier.size(22.dp))
        }
        FilledIconButton(
            onClick = { player.toggle() },
            modifier = Modifier.size(56.dp),
            shape = RoundedCornerShape(playCorner),
        ) {
            Icon(
                if (state.playing) AlkalineIcons.Pause else AlkalineIcons.Play,
                if (state.playing) "Pause" else "Play",
                Modifier.size(26.dp),
            )
        }
        IconButton(onClick = { player.next() }, shapes = IconButtonDefaults.shapes()) {
            Icon(AlkalineIcons.Next, "Next", Modifier.size(22.dp))
        }
        val next = when (state.repeat) {
            Repeat.OFF -> Repeat.ALL
            Repeat.ALL -> Repeat.ONE
            Repeat.ONE -> Repeat.OFF
        }
        Toggle(
            if (state.repeat == Repeat.ONE) AlkalineIcons.RepeatOne else AlkalineIcons.Repeat,
            when (state.repeat) {
                Repeat.OFF -> "Repeat"
                Repeat.ALL -> "Repeating the queue"
                Repeat.ONE -> "Repeating this track"
            },
            state.repeat != Repeat.OFF,
        ) { player.repeat(next) }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun Toggle(icon: ImageVector, label: String, on: Boolean, onClick: () -> Unit) {
    val scheme = MaterialTheme.colorScheme
    IconButton(
        onClick = onClick,
        shapes = IconButtonDefaults.shapes(),
        colors = IconButtonDefaults.iconButtonColors(
            containerColor = if (on) scheme.secondaryContainer else Color.Transparent,
            contentColor = if (on) scheme.onSecondaryContainer else scheme.onSurfaceVariant,
        ),
    ) { Icon(icon, label, Modifier.size(20.dp)) }
}

/** Track timeline: dragging previews the position and seeks on release. */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun Progress(player: MusicPlayer, track: Track?, loading: Boolean, modifier: Modifier) {
    var position by remember { mutableLongStateOf(0L) }
    var dragging by remember { mutableStateOf<Float?>(null) }
    LaunchedEffect(player) {
        while (true) {
            position = player.positionMillis()
            delay(250)
        }
    }
    val duration = track?.durationMillis
    Row(modifier, verticalAlignment = Alignment.CenterVertically) {
        val shown = dragging?.let { (it * (duration ?: 0)).toLong() } ?: position
        TimeLabel(formatTime(shown))
        when {
            loading -> LinearWavyProgressIndicator(Modifier.weight(1f).padding(horizontal = AlkalineSpacing.sm))
            duration != null && duration > 0 -> {
                Slider(
                    value = dragging ?: (position.toFloat() / duration).coerceIn(0f, 1f),
                    onValueChange = { dragging = it },
                    onValueChangeFinished = {
                        dragging?.let { player.seek((it * duration).toLong()) }
                        dragging = null
                    },
                    modifier = Modifier.weight(1f).padding(horizontal = AlkalineSpacing.sm),
                )
                TimeLabel(formatTime(duration))
            }
            else -> {
                Spacer(Modifier.weight(1f))
                if (track != null) TimeLabel("Live")
            }
        }
    }
}

@Composable
internal fun TimeLabel(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.labelMedium.tabular(),
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.widthIn(min = 40.dp),
    )
}

/** Volume slider on a cubic curve with gain label in dB and mute toggle. */
@Composable
private fun VolumeControl(music: MusicController) {
    val volume = music.state.volume
    var dragging by remember { mutableStateOf<Float?>(null) }
    var beforeMute by remember { mutableFloatStateOf(0.6f) }
    val shown = dragging ?: volume
    IconButton(onClick = {
        if (volume > 0f) {
            beforeMute = volume
            music.player.volume(0f)
        } else {
            music.player.volume(beforeMute.coerceAtLeast(0.05f))
        }
    }) {
        Icon(
            if (shown <= 0f) AlkalineIcons.Muted else AlkalineIcons.Volume,
            if (shown <= 0f) "Unmute" else "Mute",
            Modifier.size(20.dp),
        )
    }
    Slider(
        value = shown,
        onValueChange = {
            dragging = it
            music.player.volume(it)
        },
        onValueChangeFinished = { dragging = null },
        modifier = Modifier.width(140.dp),
    )
    val decibels = MusicPlayer.decibels(shown)
    Text(
        if (decibels == null) "Muted" else String.format(Locale.ROOT, "%.0f dB", decibels),
        style = MaterialTheme.typography.labelMedium.tabular(),
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.widthIn(min = 48.dp).padding(start = AlkalineSpacing.sm),
    )
}

@Composable
private fun Options(music: MusicController) {
    var open by remember { mutableStateOf(false) }
    Box {
        IconButton(onClick = { open = true }) { Icon(AlkalineIcons.More, "Options", Modifier.size(20.dp)) }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            DropdownMenuItem(
                text = { Text("Even out loudness") },
                trailingIcon = { Switch(checked = music.state.normalize, onCheckedChange = null) },
                onClick = { music.player.normalize(!music.state.normalize) },
            )
            Text(
                "Uses ReplayGain tags where files have them.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 12.dp).widthIn(max = 240.dp),
            )
        }
    }
}

@Composable
private fun Cover(bytes: ByteArray?, size: Dp) {
    val bitmap = remember(bytes) { bytes?.let(::pngBitmap) }
    val shape = RoundedCornerShape(size / 6)
    if (bitmap != null) {
        Image(bitmap, null, Modifier.size(size).clip(shape), contentScale = ContentScale.Crop)
    } else {
        Box(
            Modifier.size(size).clip(shape).background(MaterialTheme.colorScheme.surfaceContainerHighest),
            contentAlignment = Alignment.Center,
        ) {
            Icon(AlkalineIcons.Music, null, Modifier.size(size / 2.4f), tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

// ---- shared list primitives -------------------------------------------------------------------------------------

/** One track row: title, byline, duration, and overflow menu. */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun TrackRow(
    track: Track,
    current: Boolean = false,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
    menu: @Composable (close: () -> Unit) -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    var open by remember { mutableStateOf(false) }
    val bg by animateColorAsState(
        if (current) scheme.secondaryContainer.copy(alpha = 0.8f) else Color.Transparent,
        MaterialTheme.motionScheme.fastEffectsSpec(),
        label = "track-row-bg",
    )
    Row(
        modifier.fillMaxWidth().clip(MaterialTheme.shapes.medium)
            .background(bg)
            .clickable(onClick = onClick)
            .padding(start = 14.dp, end = AlkalineSpacing.xs, top = 6.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                track.title,
                style = MaterialTheme.typography.bodyLarge,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                fontWeight = if (current) FontWeight.Bold else FontWeight.Normal,
                color = if (current) scheme.onSecondaryContainer else scheme.onSurface,
            )
            Text(
                listOfNotNull(track.artist, track.album, track.origin.takeIf { it != Origin.FILE }?.label)
                    .joinToString(" · ")
                    .ifEmpty { track.byline },
                style = MaterialTheme.typography.bodySmall,
                color = scheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        track.durationMillis?.let { TimeLabel(formatTime(it)) }
        Box {
            IconButton(
                onClick = { open = true },
                shapes = IconButtonDefaults.shapes(),
                modifier = Modifier.size(AlkalineSpacing.touchTarget),
            ) { Icon(AlkalineIcons.More, "More", Modifier.size(18.dp)) }
            DropdownMenu(expanded = open, onDismissRequest = { open = false }) { menu { open = false } }
        }
    }
}

/** Standard overflow actions for a track or track list: play next, enqueue, or save to a playlist. */
@Composable
internal fun TrackActions(music: MusicController, tracks: List<Track>, close: () -> Unit) {
    DropdownMenuItem(text = { Text("Play next") }, onClick = { music.player.enqueue(tracks, next = true); close() })
    DropdownMenuItem(text = { Text("Add to queue") }, onClick = { music.player.enqueue(tracks); close() })
    HorizontalDivider()
    for (playlist in music.playlists) {
        DropdownMenuItem(
            text = { Text("Add to ${playlist.name}") },
            onClick = { music.addToPlaylist(playlist, tracks); close() },
        )
    }
    DropdownMenuItem(text = { Text("New playlist…") }, onClick = {
        music.createPlaylist(tracks.singleOrNull()?.title ?: "Playlist", tracks)
        close()
    })
}

@Composable
internal fun TrackListHeader(text: String, actions: @Composable () -> Unit = {}) {
    Row(Modifier.fillMaxWidth().padding(start = 8.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(
            text,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.weight(1f),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        actions()
    }
}

@Composable
internal fun MusicEmptyState(title: String, body: String, action: @Composable () -> Unit = {}) {
    EmptyState(
        icon = AlkalineIcons.Music,
        title = title,
        body = body,
        iconSize = 36.dp,
        iconSpacing = 12.dp,
        bodySpacing = 4.dp,
        bodyStyle = MaterialTheme.typography.bodyMedium,
        bodyMaxWidth = 420.dp,
        action = action,
    )
}

internal fun trackSummary(tracks: List<Track>): String {
    val known = tracks.mapNotNull { it.durationMillis }
    val total = if (known.isEmpty()) "" else " · ${formatTime(known.sum())}"
    return "${tracks.size} ${if (tracks.size == 1) "track" else "tracks"}$total"
}
