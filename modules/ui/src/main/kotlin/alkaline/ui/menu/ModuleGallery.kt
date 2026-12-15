package alkaline.ui.menu

import alkaline.client.modules.Module
import alkaline.client.modules.Modules
import alkaline.config.ConfigSnapshot
import alkaline.config.ConfigStore
import alkaline.ui.foundation.PillField
import alkaline.ui.foundation.SegmentedToggleGroup
import alkaline.ui.foundation.SettingRow
import alkaline.ui.foundation.backdropAlpha
import alkaline.ui.foundation.fastBackground
import alkaline.ui.foundation.resetPlacement
import alkaline.ui.foundation.segmentShape
import alkaline.ui.foundation.update
import alkaline.ui.theme.AlkalineIcons
import alkaline.ui.theme.AlkalineMotion
import alkaline.ui.theme.AlkalineSpacing
import alkaline.ui.theme.ModuleIcons
import alkaline.ui.theme.tabular
import androidx.compose.animation.AnimatedContent
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

/** Gallery filter categories: all modules, by kind, or currently enabled modules. */
internal enum class ModuleFilter(val label: String) { ALL("All"), HUD("HUD"), GAMEPLAY("Gameplay"), ON("On") }

/** Immutable module metadata precomputed once for skippable cards and zero-allocation search. */
@Immutable
private data class ModuleMeta(
    val module: Module,
    val id: String,
    val title: String,
    val description: String,
    val kind: Module.Kind,
    val icon: ImageVector?,
    val searchText: String,
)

private fun Module.toMeta(): ModuleMeta {
    val search = buildString {
        append(title()).append(' ').append(description()).append(' ').append(id())
        for (option in options()) append(' ').append(option.title())
    }.lowercase()
    return ModuleMeta(
        module = this,
        id = id(),
        title = title(),
        description = description(),
        kind = kind(),
        icon = ModuleIcons.of(this),
        searchText = search,
    )
}

/**
 * Searchable grid of all modules in the active profile. Clicking a card toggles it; clicking its
 * tune button opens the module's options in place with shared-axis motion.
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun ModuleGallery(controller: MenuController, store: ConfigStore, snapshot: ConfigSnapshot) {
    val open = controller.openModule?.let(Modules::find)
    val drilldownTransition = AlkalineMotion.sharedAxisX(forward = open != null)
    AnimatedContent(
        targetState = open,
        transitionSpec = { drilldownTransition },
        modifier = Modifier.fillMaxSize(),
        label = "module-drilldown",
    ) { activeModule ->
        if (activeModule != null) {
            ModuleOptions(controller, store, snapshot, activeModule) { controller.openModule = null }
            return@AnimatedContent
        }
        val metas = remember { Modules.all().map { it.toMeta() } }
        val metaById = remember(metas) { metas.associateBy { it.id } }
        val query = controller.moduleQuery
        val filter = controller.moduleFilter
        val enabledCount = remember(metas, snapshot) { metas.count { snapshot.get(it.module.enabled()) } }
        val words = remember(query) { query.trim().lowercase().split(Regex("\\s+")).filter { it.isNotEmpty() } }
        val filterSnapshot = if (filter == ModuleFilter.ON) snapshot else null
        val shown = remember(metas, words, filter, filterSnapshot) {
            metas.filter { meta ->
                val category = when (filter) {
                    ModuleFilter.ALL -> true
                    ModuleFilter.HUD -> meta.kind == Module.Kind.HUD
                    ModuleFilter.GAMEPLAY -> meta.kind == Module.Kind.GAMEPLAY
                    ModuleFilter.ON -> filterSnapshot!!.get(meta.module.enabled())
                }
                category && (words.isEmpty() || words.all { it in meta.searchText })
            }
        }
        val grouped = remember(shown) { shown.groupBy { it.kind } }
        val headed = grouped.size > 1
        val onToggleById = remember<(String, Boolean) -> Unit>(store, metaById) {
            { id, value -> metaById[id]?.let { store.update(it.module.enabled(), value) } }
        }
        val onOpenById = remember<(String) -> Unit>(controller) {
            { id -> controller.openModule = id }
        }
        Column(Modifier.fillMaxSize()) {
            Row(Modifier.fillMaxWidth().padding(bottom = AlkalineSpacing.md), verticalAlignment = Alignment.CenterVertically) {
                val filters = remember { ModuleFilter.entries.map { it to it.label } }
                SegmentedToggleGroup(filters, filter, onSelect = { controller.moduleFilter = it })
                Spacer(Modifier.width(AlkalineSpacing.lg))
                Text(
                    "$enabledCount of ${metas.size} on",
                    style = MaterialTheme.typography.bodyMedium.tabular(),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.weight(1f))
                PillField(
                    value = query,
                    onValueChange = { controller.moduleQuery = it.take(40) },
                    placeholder = "Search modules",
                    icon = AlkalineIcons.Search,
                    modifier = Modifier.width(260.dp).onFocusChanged { controller.typing = it.hasFocus },
                    onSubmit = { shown.firstOrNull()?.let { controller.openModule = it.id } },
                    trailing = {
                        if (query.isNotEmpty()) {
                            IconButton(
                                onClick = { controller.moduleQuery = "" },
                                shapes = IconButtonDefaults.shapes(),
                                modifier = Modifier.size(AlkalineSpacing.touchTarget),
                            ) {
                                Icon(AlkalineIcons.Close, "Clear search", Modifier.size(18.dp))
                            }
                        }
                    },
                )
            }
            if (shown.isEmpty()) {
                SectionEmptyState(
                    AlkalineIcons.Search,
                    if (query.isBlank()) "Nothing here yet" else "No modules match \u201c${query.trim()}\u201d",
                    if (filter == ModuleFilter.ALL) "Try another word." else "Try another word, or show all modules.",
                )
                return@AnimatedContent
            }
            LazyVerticalGrid(
                columns = GridCells.Adaptive(196.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
                contentPadding = PaddingValues(bottom = AlkalineSpacing.sm),
            ) {
                for ((kind, modules) in grouped) {
                    if (headed) {
                        item(key = "group:$kind", span = { GridItemSpan(maxLineSpan) }) {
                            Text(
                                if (kind == Module.Kind.HUD) "HUD" else "Gameplay",
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.padding(start = AlkalineSpacing.sm, top = 6.dp),
                            )
                        }
                    }
                    items(modules, key = { it.id }) { meta ->
                        ModuleCard(
                            id = meta.id,
                            title = meta.title,
                            description = meta.description,
                            icon = meta.icon,
                            enabled = snapshot.get(meta.module.enabled()),
                            onToggle = onToggleById,
                            onOpen = onOpenById,
                        )
                    }
                }
            }
        }
    }
}

/** One module card: icon, options button, and switch over its title and two-line description. */
@Composable
private fun ModuleCard(
    id: String,
    title: String,
    description: String,
    icon: ImageVector?,
    enabled: Boolean,
    onToggle: (String, Boolean) -> Unit,
    onOpen: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val scheme = MaterialTheme.colorScheme
    val container = if (enabled) scheme.secondaryContainer.copy(alpha = 0.9f) else scheme.surfaceContainerHigh.copy(alpha = backdropAlpha(0.66f))
    val content = if (enabled) scheme.onSecondaryContainer else scheme.onSurface
    val badge = if (enabled) scheme.primary else scheme.surfaceContainerHighest
    val tint = if (enabled) scheme.onPrimary else scheme.onSurfaceVariant
    val cardShape = MaterialTheme.shapes.large
    val interactionSource = remember { MutableInteractionSource() }
    val hovered by interactionSource.collectIsHoveredAsState()
    val pressed by interactionSource.collectIsPressedAsState()
    val cardFill = when {
        pressed -> content.copy(alpha = 0.14f).compositeOver(container)
        hovered -> content.copy(alpha = 0.08f).compositeOver(container)
        else -> container
    }
    val descColor = if (enabled) content.copy(alpha = 0.72f) else scheme.onSurfaceVariant
    CompositionLocalProvider(LocalContentColor provides content) {
        Box(
            modifier.fillMaxWidth().height(136.dp)
                .fastBackground(cardShape, cardFill)
                .clickable(
                    interactionSource = interactionSource,
                    indication = null,
                    onClick = { onToggle(id, !enabled) },
                ),
        ) {
            Column(Modifier.padding(start = AlkalineSpacing.lg, end = AlkalineSpacing.md, top = 14.dp, bottom = 14.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        Modifier.size(36.dp).background(badge, CircleShape),
                        contentAlignment = Alignment.Center,
                    ) {
                        if (icon != null) {
                            Icon(icon, null, Modifier.size(20.dp), tint = tint)
                        } else {
                            Text(
                                title.take(1).uppercase(), style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.Bold, color = tint,
                            )
                        }
                    }
                    Spacer(Modifier.weight(1f))
                    IconButton(
                        onClick = { onOpen(id) },
                        modifier = Modifier.size(AlkalineSpacing.touchTarget),
                    ) {
                        Icon(AlkalineIcons.Tune, "$title options", Modifier.size(20.dp))
                    }
                    Spacer(Modifier.width(AlkalineSpacing.xs))
                    Switch(checked = enabled, onCheckedChange = { onToggle(id, it) })
                }
                Spacer(Modifier.height(AlkalineSpacing.md))
                Text(title, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(
                    description, style = MaterialTheme.typography.bodySmall, color = descColor,
                    maxLines = 2, overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

/** Drill-down detail view for one module: switch, description, options, and HUD placement actions. */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun ModuleOptions(
    controller: MenuController,
    store: ConfigStore,
    snapshot: ConfigSnapshot,
    module: Module,
    onBack: () -> Unit,
) {
    var expandedColor by remember(module) { mutableStateOf<String?>(null) }
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.padding(bottom = AlkalineSpacing.md), verticalAlignment = Alignment.CenterVertically) {
            FilledTonalIconButton(
                onClick = onBack,
                shapes = IconButtonDefaults.shapes(),
                modifier = Modifier.size(AlkalineSpacing.touchTarget),
            ) { Icon(AlkalineIcons.Back, "All modules", Modifier.size(20.dp)) }
            Spacer(Modifier.width(AlkalineSpacing.sm))
            Column(Modifier.weight(1f).padding(end = AlkalineSpacing.lg)) {
                Text(module.title(), style = MaterialTheme.typography.titleLargeEmphasized)
                Text(
                    module.description(),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Switch(checked = snapshot.get(module.enabled()), onCheckedChange = { store.update(module.enabled(), it) })
        }
        val options = module.options()
        val placement = module.placement()
        LazyColumn(
            verticalArrangement = Arrangement.spacedBy(AlkalineSpacing.segmentedGap),
            contentPadding = PaddingValues(bottom = AlkalineSpacing.sm),
        ) {
            itemsIndexed(options, key = { _, option -> option.id() }) { index, option ->
                SettingRow(
                    store = store,
                    snapshot = snapshot,
                    setting = option,
                    shape = segmentShape(index, options.size),
                    expanded = expandedColor == option.id(),
                    onToggleExpanded = { expandedColor = if (expandedColor == option.id()) null else option.id() },
                    keyCapture = controller.keyCapture,
                    launchSettings = controller.launchSettings,
                    modifier = Modifier.animateItem(),
                )
            }
            if (placement != null) {
                item(key = "placement") {
                    Row(Modifier.padding(start = AlkalineSpacing.sm, top = AlkalineSpacing.md), horizontalArrangement = Arrangement.spacedBy(AlkalineSpacing.sm)) {
                        FilledTonalButton(
                            onClick = {
                                controller.openHudEditor()
                                controller.hudEditor.selected = module.id()
                            },
                            shapes = ButtonDefaults.shapes(),
                        ) { Text("Move in HUD editor") }
                        TextButton(
                            onClick = { resetPlacement(store, placement) },
                            shapes = ButtonDefaults.shapes(),
                        ) { Text("Reset position") }
                    }
                }
            }
            if (options.isEmpty() && placement == null) {
                item(key = "none") {
                    Text(
                        "No options; the switch is all there is.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(start = AlkalineSpacing.sm),
                    )
                }
            }
        }
    }
}
