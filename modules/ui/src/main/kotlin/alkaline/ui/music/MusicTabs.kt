package alkaline.ui.music

import alkaline.music.Catalog
import alkaline.music.Origin
import alkaline.music.Playlist
import alkaline.music.YtDlp
import alkaline.ui.foundation.PillField
import alkaline.ui.foundation.SegmentedToggleGroup
import alkaline.ui.foundation.backdropAlpha
import alkaline.ui.theme.AlkalineIcons
import alkaline.ui.theme.AlkalineMotion
import alkaline.ui.theme.AlkalineSpacing
import alkaline.ui.theme.tabular
import androidx.compose.animation.AnimatedContent
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import java.util.Locale

@Composable
internal fun QueueTab(music: MusicController) {
    val state = music.state
    if (state.queue.isEmpty()) {
        MusicEmptyState("The queue is empty", "Play something from Search, Library or Playlists.") {
            TextButton(onClick = { music.tab = MusicTab.SEARCH }) { Text("Search") }
        }
        return
    }
    LazyColumn(contentPadding = PaddingValues(bottom = 8.dp)) {
        item(key = "header") {
            TrackListHeader(trackSummary(state.queue.map { it.track })) {
                TextButton(onClick = { music.createPlaylist("Queue", state.queue.map { it.track }) }) { Text("Save as playlist") }
                TextButton(onClick = { music.player.clearQueue() }) { Text("Clear") }
            }
        }
        itemsIndexed(state.queue, key = { _, entry -> entry.id }) { index, entry ->
            TrackRow(
                entry.track, current = index == state.current, modifier = Modifier.animateItem(),
                onClick = { music.player.playEntry(entry.id) },
            ) { close ->
                if (index > 0) DropdownMenuItem(text = { Text("Move up") }, onClick = { music.player.move(entry.id, index - 1); close() })
                if (index < state.queue.lastIndex) {
                    DropdownMenuItem(text = { Text("Move down") }, onClick = { music.player.move(entry.id, index + 1); close() })
                }
                DropdownMenuItem(text = { Text("Remove from queue") }, onClick = { music.player.remove(entry.id); close() })
                HorizontalDivider()
                for (playlist in music.playlists) {
                    DropdownMenuItem(
                        text = { Text("Add to ${playlist.name}") },
                        onClick = { music.addToPlaylist(playlist, listOf(entry.track)); close() },
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun PlaylistsTab(music: MusicController) {
    var openId by remember { mutableStateOf<String?>(null) }
    val open = music.playlists.firstOrNull { it.id == openId }
    val playlistTransition = AlkalineMotion.sharedAxisX(forward = open != null)
    AnimatedContent(
        targetState = open,
        transitionSpec = { playlistTransition },
        modifier = Modifier.fillMaxSize(),
        label = "playlists-drilldown",
    ) { activePlaylist ->
        if (activePlaylist != null) {
            PlaylistView(music, activePlaylist) { openId = null }
            return@AnimatedContent
        }
        if (music.playlists.isEmpty()) {
            MusicEmptyState(
                "No playlists yet",
                "Save the queue as one, or add tracks to a new playlist from any track's menu. " +
                    "An M3U or PLS file pasted into Search plays too.",
            )
            return@AnimatedContent
        }
        LazyColumn(
            verticalArrangement = Arrangement.spacedBy(AlkalineSpacing.sm),
            contentPadding = PaddingValues(bottom = AlkalineSpacing.sm),
        ) {
            itemsIndexed(music.playlists, key = { _, playlist -> playlist.id }) { _, playlist ->
                Surface(
                    shape = MaterialTheme.shapes.large,
                    color = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = backdropAlpha(0.66f)),
                    modifier = Modifier.animateItem(),
                ) {
                    Row(
                        Modifier.fillMaxWidth().clickable { openId = playlist.id }
                            .padding(start = AlkalineSpacing.lg, end = 6.dp, top = 10.dp, bottom = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(playlist.name, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(
                                trackSummary(playlist.tracks),
                                style = MaterialTheme.typography.bodySmall.tabular(),
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        IconButton(
                            onClick = { music.player.play(playlist.tracks) },
                            enabled = playlist.tracks.isNotEmpty(),
                            shapes = IconButtonDefaults.shapes(),
                            modifier = Modifier.size(AlkalineSpacing.touchTarget),
                        ) {
                            Icon(AlkalineIcons.Play, "Play ${playlist.name}", Modifier.size(20.dp))
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun PlaylistView(music: MusicController, playlist: Playlist, back: () -> Unit) {
    var renaming by remember(playlist.id) { mutableStateOf<String?>(null) }
    var confirmDelete by remember(playlist.id) { mutableStateOf(false) }
    LazyColumn(contentPadding = PaddingValues(bottom = AlkalineSpacing.sm)) {
        item(key = "header") {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                FilledTonalIconButton(
                    onClick = back,
                    shapes = IconButtonDefaults.shapes(),
                    modifier = Modifier.size(AlkalineSpacing.touchTarget),
                ) { Icon(AlkalineIcons.Back, "Back", Modifier.size(20.dp)) }
                Spacer(Modifier.width(AlkalineSpacing.sm))
                val name = renaming
                if (name != null) {
                    PillField(
                        name, { renaming = it }, "Name", AlkalineIcons.Edit, Modifier.weight(1f),
                        onSubmit = {
                            music.renamePlaylist(playlist, name)
                            renaming = null
                        },
                    )
                } else {
                    Text(
                        playlist.name,
                        style = MaterialTheme.typography.titleLargeEmphasized,
                        modifier = Modifier.weight(1f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                TextButton(
                    onClick = { music.player.play(playlist.tracks) },
                    enabled = playlist.tracks.isNotEmpty(),
                    shapes = ButtonDefaults.shapes(),
                ) { Text("Play") }
                TextButton(
                    onClick = {
                        music.player.shuffle(true)
                        music.player.play(playlist.tracks, (playlist.tracks.indices).randomOrNull() ?: 0)
                    },
                    enabled = playlist.tracks.isNotEmpty(),
                    shapes = ButtonDefaults.shapes(),
                ) { Text("Shuffle") }
                var open by remember { mutableStateOf(false) }
                Box {
                    IconButton(onClick = { open = true }, shapes = IconButtonDefaults.shapes()) {
                        Icon(AlkalineIcons.More, "More", Modifier.size(20.dp))
                    }
                    DropdownMenu(expanded = open, onDismissRequest = { open = false; confirmDelete = false }) {
                        DropdownMenuItem(text = { Text("Add to queue") }, onClick = { music.player.enqueue(playlist.tracks); open = false })
                        DropdownMenuItem(text = { Text("Rename") }, onClick = { renaming = playlist.name; open = false })
                        DropdownMenuItem(text = { Text("Export as M3U") }, onClick = { music.exportPlaylist(playlist); open = false })
                        DropdownMenuItem(
                            text = { Text(if (confirmDelete) "Delete for good?" else "Delete", color = MaterialTheme.colorScheme.error) },
                            onClick = {
                                if (confirmDelete) {
                                    music.deletePlaylist(playlist)
                                    open = false
                                    back()
                                } else {
                                    confirmDelete = true
                                }
                            },
                        )
                    }
                }
            }
            TrackListHeader(trackSummary(playlist.tracks))
        }
        itemsIndexed(playlist.tracks, key = { index, track -> "$index ${track.location}" }) { index, track ->
            TrackRow(
                track, modifier = Modifier.animateItem(),
                onClick = { music.player.play(playlist.tracks, index) },
            ) { close ->
                if (index > 0) DropdownMenuItem(text = { Text("Move up") }, onClick = { music.movePlaylistTrack(playlist, index, index - 1); close() })
                if (index < playlist.tracks.lastIndex) {
                    DropdownMenuItem(text = { Text("Move down") }, onClick = { music.movePlaylistTrack(playlist, index, index + 1); close() })
                }
                DropdownMenuItem(text = { Text("Remove from playlist") }, onClick = { music.removeFromPlaylist(playlist, index); close() })
                HorizontalDivider()
                DropdownMenuItem(text = { Text("Play next") }, onClick = { music.player.enqueue(listOf(track), next = true); close() })
                DropdownMenuItem(text = { Text("Add to queue") }, onClick = { music.player.enqueue(listOf(track)); close() })
            }
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun LibraryTab(music: MusicController) {
    var filter by remember { mutableStateOf("") }
    var folderInput by remember { mutableStateOf<String?>(null) }
    val needle = filter.trim().lowercase(Locale.ROOT)
    val shown = remember(music.library, needle) {
        if (needle.isEmpty()) music.library else music.library.filter { track ->
            listOfNotNull(track.title, track.artist, track.album).any { needle in it.lowercase(Locale.ROOT) }
        }
    }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            PillField(filter, { filter = it }, "Filter the library", AlkalineIcons.Search, Modifier.weight(1f))
            Spacer(Modifier.width(8.dp))
            TextButton(onClick = { music.player.play(shown) }, enabled = shown.isNotEmpty()) { Text("Play all") }
            TextButton(onClick = {
                music.player.shuffle(true)
                music.player.play(shown, shown.indices.randomOrNull() ?: 0)
            }, enabled = shown.isNotEmpty()) { Text("Shuffle") }
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            for (folder in music.state.folders) {
                Surface(shape = CircleShape, color = MaterialTheme.colorScheme.surfaceContainerHighest.copy(alpha = 0.7f)) {
                    Row(Modifier.padding(start = AlkalineSpacing.md), verticalAlignment = Alignment.CenterVertically) {
                        Icon(AlkalineIcons.Folder, null, Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(
                            folder.toString().replace(System.getProperty("user.home"), "~"),
                            style = MaterialTheme.typography.labelLarge,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.widthIn(max = 220.dp),
                        )
                        IconButton(onClick = { music.removeFolder(folder) }, modifier = Modifier.size(AlkalineSpacing.touchTarget)) {
                            Icon(AlkalineIcons.Close, "Stop reading $folder", Modifier.size(16.dp))
                        }
                    }
                }
            }
            val input = folderInput
            if (input == null) {
                TextButton(onClick = { folderInput = "" }, shapes = ButtonDefaults.shapes()) { Text("Add folder") }
            } else {
                PillField(
                    input, { folderInput = it }, "Folder path, then Enter", AlkalineIcons.Folder, Modifier.weight(1f),
                    onSubmit = { if (music.addFolder(input)) folderInput = null },
                )
            }
            if (input == null) Spacer(Modifier.weight(1f))
            val progress = music.scanProgress
            Text(
                if (progress != null) "Reading ${progress.first} of ${progress.second}…" else trackSummary(music.library),
                style = MaterialTheme.typography.bodySmall.tabular(),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            TextButton(onClick = { music.scan() }, enabled = progress == null, shapes = ButtonDefaults.shapes()) { Text("Rescan") }
        }
        if (music.library.isEmpty()) {
            MusicEmptyState(
                if (music.scanProgress != null) "Reading your music…" else "No music found",
                "Alkaline plays the audio files in these folders: MP3, AAC and M4A, FLAC, ALAC, Ogg, Opus, WAV, AIFF and more.",
            )
        } else {
            LazyColumn(contentPadding = PaddingValues(bottom = AlkalineSpacing.sm)) {
                itemsIndexed(shown, key = { _, track -> track.location }) { index, track ->
                    TrackRow(
                        track, current = track.location == music.state.track?.location,
                        modifier = Modifier.animateItem(),
                        onClick = { music.player.play(shown, index) },
                    ) { close ->
                        TrackActions(music, listOf(track), close)
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun SearchTab(music: MusicController, onOpenUrl: (String) -> Unit) {
    val results = music.results
    val catalogs = remember { Catalog.entries.map { it to it.label } }
    Column(verticalArrangement = Arrangement.spacedBy(AlkalineSpacing.sm)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            PillField(
                music.query, { music.query = it }, "Search, or paste a link or a file path",
                if (MusicController.looksLikeLink(music.query)) AlkalineIcons.Link else AlkalineIcons.Search,
                Modifier.weight(1f), onSubmit = { music.submit() },
            ) {
                if (music.query.isNotEmpty()) {
                    IconButton(
                        onClick = {
                            music.query = ""
                            music.clearResults()
                        },
                        shapes = IconButtonDefaults.shapes(),
                        modifier = Modifier.size(AlkalineSpacing.touchTarget),
                    ) { Icon(AlkalineIcons.Close, "Clear", Modifier.size(18.dp)) }
                }
            }
        }
        if (!MusicController.looksLikeLink(music.query)) {
            SegmentedToggleGroup(
                options = catalogs,
                selected = music.catalog,
                onSelect = { catalog ->
                    music.catalog = catalog
                    if (music.query.isNotBlank()) music.submit()
                },
            )
        }
        val missing = music.ytDlpVersion == ""
        when {
            music.busy != null -> Row(
                Modifier.fillMaxWidth().padding(start = AlkalineSpacing.sm, bottom = AlkalineSpacing.xs),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(AlkalineSpacing.sm),
            ) {
                LoadingIndicator(Modifier.size(20.dp), color = MaterialTheme.colorScheme.primary)
                Text(music.busy!!, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            results != null -> TrackListHeader(
                (results.title?.let { "$it · " } ?: "") + trackSummary(results.tracks),
            ) {
                TextButton(
                    onClick = { music.player.play(results.tracks) },
                    enabled = results.tracks.isNotEmpty(),
                    shapes = ButtonDefaults.shapes(),
                ) { Text("Play all") }
                TextButton(
                    onClick = { music.player.enqueue(results.tracks) },
                    enabled = results.tracks.isNotEmpty(),
                    shapes = ButtonDefaults.shapes(),
                ) { Text("Add all") }
                if (results.link && results.tracks.size > 1) {
                    TextButton(
                        onClick = { music.createPlaylist(results.title ?: "Playlist", results.tracks) },
                        shapes = ButtonDefaults.shapes(),
                    ) { Text("Save as playlist") }
                }
            }
        }
        if (results != null && music.busy == null) {
            LazyColumn(Modifier.weight(1f), contentPadding = PaddingValues(bottom = AlkalineSpacing.sm)) {
                if (missing && results.tracks.any { it.origin != Origin.FILE && it.origin != Origin.STREAM }) {
                    item(key = "yt-dlp") { YtDlpNotice(onOpenUrl) }
                }
                itemsIndexed(results.tracks, key = { index, track -> "$index ${track.location}" }) { index, track ->
                    TrackRow(
                        track, current = track.location == music.state.track?.location,
                        modifier = Modifier.animateItem(),
                        onClick = { if (results.link) music.player.play(results.tracks, index) else music.player.play(listOf(track)) },
                    ) { close ->
                        TrackActions(music, listOf(track), close)
                    }
                }
            }
        } else if (music.busy == null) {
            Box(Modifier.weight(1f)) {
                MusicEmptyState(
                    "Find something to play",
                    "Search YouTube, SoundCloud or Apple Music, or paste a link: YouTube, SoundCloud, Bandcamp, Spotify and Apple " +
                        "Music tracks, albums and playlists, a radio stream, an audio file's URL, or a file or folder on this computer.",
                ) {
                    if (missing) {
                        Spacer(Modifier.height(AlkalineSpacing.md))
                        Box(Modifier.widthIn(max = 520.dp)) { YtDlpNotice(onOpenUrl) }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun YtDlpNotice(onOpenUrl: (String) -> Unit) {
    Surface(
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = backdropAlpha(0.68f)),
        modifier = Modifier.padding(bottom = 6.dp),
    ) {
        Row(
            Modifier.fillMaxWidth().padding(start = AlkalineSpacing.lg, end = AlkalineSpacing.sm, top = 6.dp, bottom = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                "YouTube, SoundCloud, Spotify and Apple Music play through yt-dlp, which is not installed. Files, " +
                    "streams and Apple Music search work without it.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.weight(1f),
            )
            TextButton(onClick = { onOpenUrl(YtDlp.HOMEPAGE) }, shapes = ButtonDefaults.shapes()) { Text("Get yt-dlp") }
        }
    }
}
