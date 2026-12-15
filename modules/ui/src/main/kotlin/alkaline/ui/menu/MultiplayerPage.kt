package alkaline.ui.menu

import alkaline.client.servers.ServerAddress
import alkaline.client.servers.ServerEntry
import alkaline.client.servers.ServerList
import alkaline.client.servers.ServerStatus
import alkaline.renderer.vulkan.ui.LocalUiPost
import alkaline.ui.foundation.EmptyState
import alkaline.ui.foundation.PagePanelMaxHeight
import alkaline.ui.foundation.PillField
import alkaline.ui.foundation.PixelImage
import alkaline.ui.foundation.SegmentedToggleGroup
import alkaline.ui.foundation.backdropAlpha
import alkaline.ui.foundation.hoverColors
import alkaline.ui.foundation.pngBitmap
import alkaline.ui.theme.AlkalineIcons
import alkaline.ui.theme.AlkalineMotion
import alkaline.ui.theme.AlkalineSpacing
import alkaline.ui.theme.tabular
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ButtonGroup
import androidx.compose.material3.ButtonGroupDefaults
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import kotlinx.coroutines.future.await
import kotlinx.coroutines.launch

/**
 * Multiplayer: one search/direct-connect bar above saved server cards. Unsaved addresses spawn a
 * live direct-connect card; selecting a saved card reveals Join, reorder, edit, and remove in place.
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun MultiplayerPage(controller: MenuController) {
    val services = controller.services
    val list = services.servers()
    var servers by remember { mutableStateOf(list.servers()) }
    val post = LocalUiPost.current
    DisposableEffect(list, post) {
        val listener = ServerList.Listener { next -> post { servers = next } }
        list.addListener(listener)
        servers = list.servers()
        onDispose { list.removeListener(listener) }
    }
    // Address -> status; a present key with a null value means a ping is in flight.
    val statuses = remember { mutableStateMapOf<String, ServerStatus?>() }
    val scope = rememberCoroutineScope()
    fun ping(address: String) {
        if (statuses.containsKey(address) && statuses[address] == null) return
        statuses[address] = null
        scope.launch { statuses[address] = services.pinger().ping(address).await() }
    }
    LaunchedEffect(Unit) { list.servers().forEach { ping(it.address()) } }

    var query by remember { mutableStateOf("") }
    var selected by remember { mutableStateOf<ServerEntry?>(null) }
    var editing by remember { mutableStateOf<ServerEntry?>(null) }
    val trimmed = query.trim()
    val direct = trimmed.takeIf(::looksLikeAddress)
        ?.takeIf { address -> servers.none { it.address().equals(address, ignoreCase = true) } }
    LaunchedEffect(direct) {
        if (direct != null) {
            delay(450) // wait for typing to settle before touching the network
            ping(direct)
        }
    }
    val shown = remember(servers, trimmed) {
        if (trimmed.isEmpty()) servers else servers.filter {
            it.name().contains(trimmed, true) || it.address().contains(trimmed, true)
        }
    }

    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Panel(Modifier.widthIn(max = 920.dp).fillMaxWidth().heightIn(max = PagePanelMaxHeight).fillMaxHeight(), morph = MenuPage.MULTIPLAYER) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                BackHeader(controller, "Multiplayer")
                Spacer(Modifier.weight(1f))
                FilledTonalIconButton(
                    onClick = { statuses.clear(); servers.forEach { ping(it.address()) }; direct?.let(::ping) },
                    shapes = IconButtonDefaults.shapes(),
                    modifier = Modifier.size(AlkalineSpacing.touchTarget),
                ) {
                    Icon(AlkalineIcons.Refresh, "Refresh", Modifier.size(20.dp))
                }
            }
            controller.playError?.let { reason ->
                Text(
                    "Disconnected from ${controller.playAddress}: $reason",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.padding(bottom = AlkalineSpacing.sm),
                )
            }
            PillField(
                value = query,
                onValueChange = { query = it },
                placeholder = "Search servers or enter an address",
                icon = AlkalineIcons.Search,
                modifier = Modifier.fillMaxWidth(),
                onSubmit = { if (direct != null) { list.add(ServerEntry("", direct)); query = "" } },
            ) {
                if (direct != null) {
                    FilledTonalButton(
                        onClick = { list.add(ServerEntry("", direct)); query = "" },
                        shapes = ButtonDefaults.shapes(),
                    ) {
                        Icon(AlkalineIcons.Add, null, Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Save")
                    }
                }
            }
            val swapTransition = AlkalineMotion.cardSwap()
            LazyColumn(
                Modifier.weight(1f).fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                if (direct != null) {
                    item(key = "direct") {
                        val entry = ServerEntry("", direct)
                        ServerCard(
                            entry = entry, status = statuses[direct], pinging = statuses.containsKey(direct) && statuses[direct] == null,
                            selected = true, unsaved = true,
                            modifier = Modifier.animateItem(),
                            onClick = {},
                            actions = { ServerActions(entry, unsaved = true, list = list, onJoin = controller::join, onEdit = {}, onSaved = { query = "" }) },
                        )
                    }
                }
                items(shown, key = { "${it.name()}\u0000${it.address()}" }) { entry ->
                    AnimatedContent(
                        targetState = editing == entry,
                        transitionSpec = { swapTransition },
                        modifier = Modifier.animateItem(),
                        label = "server-card-swap",
                    ) { isEditing ->
                        if (isEditing) {
                            EditCard(entry, onDone = { updated ->
                                if (updated != null && updated != entry) {
                                    list.replace(entry, updated)
                                    if (updated.address() != entry.address()) ping(updated.address())
                                    selected = updated
                                }
                                editing = null
                            })
                        } else {
                            ServerCard(
                                entry = entry,
                                status = statuses[entry.address()],
                                pinging = statuses.containsKey(entry.address()) && statuses[entry.address()] == null,
                                selected = selected == entry,
                                unsaved = false,
                                onClick = { selected = if (selected == entry) null else entry },
                                actions = {
                                    ServerActions(entry, unsaved = false, list = list, onJoin = controller::join, onEdit = { editing = entry }, onSaved = {})
                                },
                            )
                        }
                    }
                }
                if (shown.isEmpty() && direct == null) {
                    item(key = "empty") {
                        EmptyState(
                            icon = AlkalineIcons.Globe,
                            title = if (trimmed.isNotEmpty()) "No saved server matches" else "No servers yet",
                            body = "Type an address above, like play.example.net, to ping it and save it.",
                            modifier = Modifier.fillMaxWidth().height(260.dp),
                        )
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun ServerCard(
    entry: ServerEntry,
    status: ServerStatus?,
    pinging: Boolean,
    selected: Boolean,
    unsaved: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
    actions: @Composable () -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val (container, content) = hoverColors(hovered && !selected, selected)
    Surface(
        onClick = onClick,
        shape = MaterialTheme.shapes.large,
        color = container.value,
        contentColor = content.value,
        interactionSource = interaction,
        modifier = modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(AlkalineSpacing.md)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Favicon(status)
                Spacer(Modifier.width(14.dp))
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            if (unsaved) entry.address() else entry.name(),
                            style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false),
                        )
                        if (unsaved) {
                            Spacer(Modifier.width(AlkalineSpacing.sm))
                            Tag("Not saved", MaterialTheme.colorScheme.tertiary)
                        }
                        if (status != null && status.preview()) {
                            Spacer(Modifier.width(AlkalineSpacing.sm))
                            val label = if (status.protocol > 777) "Modern" else status.versionName().ifBlank { "Modern" }
                            Tag(label, MaterialTheme.colorScheme.tertiary)
                        } else if (status != null && status.online && !status.compatible()) {
                            Spacer(Modifier.width(AlkalineSpacing.sm))
                            Tag(status.versionName().ifBlank { "Other version" }, MaterialTheme.colorScheme.error)
                        }
                    }
                    StatusLine(status, pinging, content.value, highlighted = hovered && !selected)
                }
                Spacer(Modifier.width(AlkalineSpacing.md))
                Vitals(status, pinging, content.value)
            }
            AnimatedVisibility(
                selected,
                enter = AlkalineMotion.expandVertically(),
                exit = AlkalineMotion.shrinkVertically(),
            ) {
                Box(Modifier.padding(top = AlkalineSpacing.md)) { actions() }
            }
        }
    }
}

@Composable
private fun StatusLine(status: ServerStatus?, pinging: Boolean, content: Color, highlighted: Boolean) {
    val scheme = MaterialTheme.colorScheme
    when {
        status == null -> Text(
            if (pinging) "Pinging…" else " ", style = MaterialTheme.typography.bodySmall, color = content.copy(alpha = 0.7f),
        )
        !status.online() -> Text(
            "Can't reach the server · ${status.error()}", style = MaterialTheme.typography.bodySmall,
            // Error red loses contrast on the bright hover container; use the card content color instead.
            color = if (highlighted) content else scheme.error,
        )
        else -> {
            val dark = scheme.surface.luminance() < 0.5f
            val motd = remember(status.motd(), content, dark) {
                formatLegacy(status.motd(), content, content.copy(alpha = 0.72f), dark)
            }
            Text(motd, style = MaterialTheme.typography.bodySmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun Vitals(status: ServerStatus?, pinging: Boolean, content: Color) {
    Column(horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        if (pinging && status == null) {
            LoadingIndicator(Modifier.size(28.dp), color = MaterialTheme.colorScheme.primary)
            return@Column
        }
        if (status == null || !status.online()) return@Column
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                if (status.latencyMillis() >= 0) "${status.latencyMillis()} ms" else "—",
                style = MaterialTheme.typography.labelMedium.tabular(),
                color = content.copy(alpha = 0.8f),
            )
            Spacer(Modifier.width(AlkalineSpacing.sm))
            SignalBars(status.latencyMillis())
        }
        Text(
            "${status.playersOnline()} / ${status.playersMax()}",
            style = MaterialTheme.typography.labelLargeEmphasized.tabular(),
        )
    }
}

/** Five signal bars using vanilla's latency thresholds: 150, 300, 600, and 1000 ms. */
@Composable
private fun SignalBars(latency: Long) {
    val bars = when {
        latency < 0 -> 0
        latency < 150 -> 5
        latency < 300 -> 4
        latency < 600 -> 3
        latency < 1000 -> 2
        else -> 1
    }
    val on = if (bars <= 2) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary
    val off = MaterialTheme.colorScheme.outlineVariant
    Canvas(Modifier.size(width = 18.dp, height = 14.dp)) {
        val gap = 1.dp.toPx()
        val width = (size.width - gap * 4) / 5
        for (index in 0 until 5) {
            val height = size.height * (index + 1) / 5f
            drawRoundRect(
                color = if (index < bars) on else off,
                topLeft = Offset(index * (width + gap), size.height - height),
                size = Size(width, height),
                cornerRadius = CornerRadius(width / 3),
            )
        }
    }
}

@Composable
private fun Favicon(status: ServerStatus?) {
    val shape = MaterialTheme.shapes.medium
    val bytes = status?.favicon()
    val bitmap = remember(bytes) { bytes?.let(::pngBitmap) }
    if (bitmap != null) {
        PixelImage(bitmap, 56.dp, shape)
    } else {
        Surface(shape = shape, color = MaterialTheme.colorScheme.secondaryContainer, modifier = Modifier.size(56.dp)) {
            Box(contentAlignment = Alignment.Center) {
                Icon(AlkalineIcons.Globe, null, Modifier.size(26.dp), tint = MaterialTheme.colorScheme.onSecondaryContainer)
            }
        }
    }
}

@Composable
private fun Tag(text: String, color: Color) {
    Surface(shape = MaterialTheme.shapes.extraSmall, color = color.copy(alpha = 0.16f), contentColor = color) {
        Text(text, style = MaterialTheme.typography.labelSmall, maxLines = 1, modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp))
    }
}

/** Join is the primary action; saved servers add reorder, edit, and remove; unsaved ones add Save. */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun ServerActions(
    entry: ServerEntry,
    unsaved: Boolean,
    list: ServerList,
    onJoin: (String) -> Unit,
    onEdit: () -> Unit,
    onSaved: () -> Unit,
) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Button(onClick = { onJoin(entry.address()) }, shapes = ButtonDefaults.shapes()) {
            Icon(AlkalineIcons.Play, null, Modifier.size(18.dp))
            Spacer(Modifier.width(AlkalineSpacing.sm))
            Text("Join")
        }
        Spacer(Modifier.weight(1f))
        if (unsaved) {
            FilledTonalButton(onClick = { list.add(entry); onSaved() }, shapes = ButtonDefaults.shapes()) {
                Icon(AlkalineIcons.Add, null, Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text("Save")
            }
        } else {
            ButtonGroup(
                overflowIndicator = { ButtonGroupDefaults.OverflowIndicator(it) },
                horizontalArrangement = Arrangement.spacedBy(ButtonGroupDefaults.ConnectedSpaceBetween),
            ) {
                val actions = listOf(
                    Triple(AlkalineIcons.ChevronUp, "Move up") { list.move(entry, -1) },
                    Triple(AlkalineIcons.ChevronDown, "Move down") { list.move(entry, 1) },
                    Triple(AlkalineIcons.Edit, "Edit", onEdit),
                )
                for (action in actions) {
                    customItem(
                        buttonGroupContent = {
                            FilledTonalIconButton(
                                onClick = action.third,
                                shapes = IconButtonDefaults.shapes(),
                                modifier = Modifier.size(AlkalineSpacing.touchTarget),
                            ) { Icon(action.first, action.second, Modifier.size(18.dp)) }
                        },
                        menuContent = { state ->
                            DropdownMenuItem(text = { Text(action.second) }, onClick = { action.third(); state.dismiss() })
                        },
                    )
                }
                customItem(
                    buttonGroupContent = {
                        FilledTonalIconButton(
                            onClick = { list.remove(entry) },
                            shapes = IconButtonDefaults.shapes(),
                            colors = IconButtonDefaults.filledTonalIconButtonColors(
                                containerColor = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.72f),
                                contentColor = MaterialTheme.colorScheme.error,
                            ),
                            modifier = Modifier.size(AlkalineSpacing.touchTarget),
                        ) { Icon(AlkalineIcons.Delete, "Remove", Modifier.size(18.dp)) }
                    },
                    menuContent = { state ->
                        DropdownMenuItem(text = { Text("Remove") }, onClick = { list.remove(entry); state.dismiss() })
                    },
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun EditCard(entry: ServerEntry, onDone: (ServerEntry?) -> Unit) {
    var name by remember { mutableStateOf(entry.name()) }
    var address by remember { mutableStateOf(entry.address()) }
    var packs by remember { mutableStateOf(entry.packs()) }
    val valid = ServerAddress.isValid(address)
    val scheme = MaterialTheme.colorScheme
    Surface(
        shape = MaterialTheme.shapes.large,
        color = scheme.surfaceContainerHigh.copy(alpha = backdropAlpha(0.86f)),
        border = BorderStroke(1.dp, scheme.primary.copy(alpha = 0.45f)),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(AlkalineSpacing.lg), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            PillField(name, { name = it }, "Name", AlkalineIcons.Edit, Modifier.fillMaxWidth())
            PillField(
                address, { address = it }, "Address", AlkalineIcons.Globe, Modifier.fillMaxWidth(),
                onSubmit = { if (valid) onDone(ServerEntry(name, address, packs)) },
            )
            PackChoice(packs) { packs = it }
            Row(horizontalArrangement = Arrangement.End, modifier = Modifier.fillMaxWidth()) {
                TextButton(onClick = { onDone(null) }, shapes = ButtonDefaults.shapes()) { Text("Cancel") }
                Spacer(Modifier.width(AlkalineSpacing.sm))
                Button(
                    onClick = { onDone(ServerEntry(name, address, packs)) },
                    enabled = valid,
                    shapes = ButtonDefaults.shapes(),
                ) { Text("Save") }
            }
        }
    }
}

/** A search term that is also a plausible address: a dotted host, a port, an IPv6 literal, or localhost. */
private fun looksLikeAddress(text: String): Boolean =
    ServerAddress.isValid(text) && (text.contains('.') || text.contains(':') || text.equals("localhost", true))

/** Server resource pack preference: ask each time, always use, or never use. */
@Composable
private fun PackChoice(packs: ServerEntry.Packs, onChange: (ServerEntry.Packs) -> Unit) {
    val choices = remember {
        listOf(
            ServerEntry.Packs.PROMPT to "Ask",
            ServerEntry.Packs.ENABLED to "Use",
            ServerEntry.Packs.DISABLED to "Never",
        )
    }
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth().padding(start = AlkalineSpacing.xs)) {
        Text("Server resource packs", style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
        SegmentedToggleGroup(choices, packs, onChange)
    }
}
