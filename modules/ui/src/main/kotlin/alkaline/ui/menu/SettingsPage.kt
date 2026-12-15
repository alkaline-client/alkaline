package alkaline.ui.menu

import alkaline.client.settings.ClientSettings
import alkaline.config.ConfigSnapshot
import alkaline.config.ConfigStore
import alkaline.config.Setting
import alkaline.ui.foundation.ExpressiveRailItem
import alkaline.ui.foundation.PagePanelMaxHeight
import alkaline.ui.foundation.SettingRow
import alkaline.ui.foundation.backdropAlpha
import alkaline.ui.foundation.rememberConfig
import alkaline.ui.foundation.rememberSaveState
import alkaline.ui.foundation.resetSetting
import alkaline.ui.foundation.segmentShape
import alkaline.ui.theme.AlkalineIcons
import alkaline.ui.theme.AlkalineMotion
import alkaline.ui.theme.AlkalineSpacing
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp

/**
 * Settings generated from the config schema: header with save status, restart banner when restart-only
 * settings differ from launch values, category rail with modified-count badges, and the selected category
 * rendered as an Expressive segmented list.
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun SettingsPage(controller: MenuController) {
    val store = controller.config
    val snapshot by rememberConfig(store)
    val saveState by rememberSaveState(store)
    val categories = remember(store) { store.schema().categories() }
    val pending = controller.pendingRestart(snapshot)
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Panel(Modifier.widthIn(max = 1040.dp).fillMaxWidth().heightIn(max = PagePanelMaxHeight).fillMaxHeight(), morph = MenuPage.SETTINGS) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                BackHeader(controller, "Settings")
                Spacer(Modifier.weight(1f))
                SaveStatus(saveState)
            }
            AnimatedVisibility(
                visible = pending.isNotEmpty(),
                enter = AlkalineMotion.expandVertically(),
                exit = AlkalineMotion.shrinkVertically(),
            ) {
                RestartBanner(controller, pending)
            }
            val categoryList = remember(categories) { categories.keys.toList() }
            Row(Modifier.fillMaxSize().padding(top = AlkalineSpacing.xs), horizontalArrangement = Arrangement.spacedBy(20.dp)) {
                Surface(
                    shape = MaterialTheme.shapes.large,
                    color = MaterialTheme.colorScheme.surfaceContainerLow.copy(alpha = backdropAlpha(0.45f)),
                    modifier = Modifier.width(204.dp).fillMaxHeight(),
                ) {
                    Column(
                        Modifier.fillMaxSize().padding(AlkalineSpacing.sm),
                        verticalArrangement = Arrangement.spacedBy(AlkalineSpacing.xs),
                    ) {
                        for ((category, settings) in categories) {
                            ExpressiveRailItem(
                                label = category,
                                icon = categoryIcon(category),
                                selected = controller.settingsCategory == category,
                                badgeCount = settings.count { snapshot.value(it) != it.defaultValue() },
                                onClick = { controller.settingsCategory = category },
                            )
                        }
                        Spacer(Modifier.weight(1f))
                        About(controller.actions.versionLabel)
                    }
                }
                val spatial = AlkalineMotion.defaultSpatial<IntOffset>()
                val fastSpatial = AlkalineMotion.fastSpatial<IntOffset>()
                val outEffects = AlkalineMotion.fastEffects<Float>()
                AnimatedContent(
                    targetState = controller.settingsCategory,
                    transitionSpec = {
                        val forward = categoryList.indexOf(targetState) >= categoryList.indexOf(initialState)
                        AlkalineMotion.sharedAxisY(forward, spatial, fastSpatial, outEffects)
                    },
                    modifier = Modifier.weight(1f).fillMaxHeight(),
                    label = "settings-category",
                ) { category ->
                    if (category == RESOURCE_PACKS_CATEGORY) {
                        ResourcePacksContent(controller, store, snapshot, Modifier.fillMaxSize())
                    } else {
                        CategoryContent(
                            store, snapshot, controller, category, categories[category].orEmpty(),
                            Modifier.fillMaxSize(),
                        )
                    }
                }
            }
        }
    }
}

/** Build identity and required non-affiliation notice, kept off the title screen. */
@Composable
private fun About(version: String) {
    Column(Modifier.padding(start = 16.dp, end = 8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(version, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(
            "Not an official Minecraft product. Not approved by or associated with Mojang or Microsoft.",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.outline,
        )
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun SaveStatus(state: ConfigStore.SaveState) {
    val statusTransition = AlkalineMotion.containerFade()
    Surface(shape = CircleShape, color = MaterialTheme.colorScheme.surfaceContainerHighest.copy(alpha = 0.65f)) {
        AnimatedContent(
            targetState = state,
            transitionSpec = { statusTransition },
            label = "save-status",
        ) { target ->
            val (icon, label, color) = when (target) {
                ConfigStore.SaveState.SAVED -> Triple(AlkalineIcons.Check, "Saved", MaterialTheme.colorScheme.primary)
                ConfigStore.SaveState.PENDING -> Triple(AlkalineIcons.Sync, "Saving…", MaterialTheme.colorScheme.onSurfaceVariant)
                ConfigStore.SaveState.FAILED -> Triple(AlkalineIcons.Warning, "Not saved — retrying on next change", MaterialTheme.colorScheme.error)
                ConfigStore.SaveState.READ_ONLY -> Triple(AlkalineIcons.Warning, "Changes not saved: settings file is read-only", MaterialTheme.colorScheme.error)
            }
            Row(Modifier.padding(horizontal = 14.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                if (target == ConfigStore.SaveState.PENDING) {
                    LoadingIndicator(Modifier.size(16.dp), color = color)
                } else {
                    Icon(icon, null, Modifier.size(16.dp), tint = color)
                }
                Spacer(Modifier.width(AlkalineSpacing.sm))
                Text(label, style = MaterialTheme.typography.labelMedium, color = color)
            }
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun RestartBanner(controller: MenuController, pending: List<Setting<*>>) {
    Surface(
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = 0.92f),
        contentColor = MaterialTheme.colorScheme.onTertiaryContainer,
        modifier = Modifier.fillMaxWidth().padding(bottom = AlkalineSpacing.xs),
    ) {
        Row(Modifier.padding(start = 20.dp, end = 12.dp, top = 12.dp, bottom = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(AlkalineIcons.Restart, null, Modifier.size(22.dp))
            Spacer(Modifier.width(14.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    if (pending.size == 1) "Restart to apply 1 change" else "Restart to apply ${pending.size} changes",
                    style = MaterialTheme.typography.titleSmall,
                )
                Text(
                    pending.joinToString(" · ") { it.title() } + " — saved, takes effect after a restart.",
                    style = MaterialTheme.typography.bodySmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Spacer(Modifier.width(12.dp))
            if (controller.actions.canRestart) {
                Button(
                    onClick = { controller.actions.restart() },
                    shapes = ButtonDefaults.shapes(),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.tertiary,
                        contentColor = MaterialTheme.colorScheme.onTertiary,
                    ),
                ) {
                    Text("Restart now")
                }
            } else {
                OutlinedButton(onClick = { controller.actions.quit() }, shapes = ButtonDefaults.shapes()) {
                    Text("Quit game")
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun CategoryContent(
    store: ConfigStore,
    snapshot: ConfigSnapshot,
    controller: MenuController,
    category: String,
    settings: List<Setting<*>>,
    modifier: Modifier,
) {
    val listState = rememberLazyListState()
    LaunchedEffect(category) { listState.scrollToItem(0) }
    var expandedColor by remember(category) { mutableStateOf<String?>(null) }
    val anyModified = remember(settings, snapshot) { settings.any { snapshot.value(it) != it.defaultValue() } }
    // Controls are grouped by the second segment of their setting id.
    val groups = remember(category, settings) { settings.groupBy { if (category == "Controls") it.id().split('.')[1] else "" } }
    val bindings = remember(settings, snapshot) {
        settings.filterIsInstance<Setting.KeySetting>().map { snapshot.get(it) }
            .filter { it != Setting.KeySetting.NONE }.groupingBy { it }.eachCount()
    }
    LazyColumn(
        modifier,
        state = listState,
        verticalArrangement = Arrangement.spacedBy(AlkalineSpacing.segmentedGap),
        contentPadding = PaddingValues(bottom = AlkalineSpacing.sm),
    ) {
        item(key = "header:$category") {
            Row(Modifier.fillMaxWidth().padding(start = AlkalineSpacing.xs, bottom = 14.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(category, style = MaterialTheme.typography.headlineSmallEmphasized)
                    Text(
                        categoryDescription(category),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                TextButton(
                    onClick = { settings.forEach { resetSetting(store, it) } },
                    enabled = anyModified,
                    shapes = ButtonDefaults.shapes(),
                ) {
                    Icon(AlkalineIcons.Reset, null, Modifier.size(ButtonDefaults.IconSize))
                    Spacer(Modifier.width(ButtonDefaults.IconSpacing))
                    Text("Reset section")
                }
            }
        }
        for ((group, members) in groups) {
            if (group.isNotEmpty()) {
                item(key = "group:$group") {
                    Text(
                        groupTitle(group),
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.padding(start = 20.dp, top = 14.dp, bottom = 6.dp),
                    )
                }
            }
            itemsIndexed(members, key = { _, setting -> setting.id() }) { index, setting ->
                SettingRow(
                    store = store,
                    snapshot = snapshot,
                    setting = setting,
                    shape = segmentShape(index, members.size),
                    expanded = expandedColor == setting.id(),
                    onToggleExpanded = { expandedColor = if (expandedColor == setting.id()) null else setting.id() },
                    keyCapture = controller.keyCapture,
                    launchSettings = controller.launchSettings,
                    conflicted = setting is Setting.KeySetting && (bindings[snapshot.get(setting)] ?: 0) > 1,
                    statusNote = if (setting == ClientSettings.HARDWARE_PROFILE) controller.hardwareStatus.ifEmpty { null } else null,
                    modifier = Modifier.animateItem(),
                )
            }
        }
    }
}

private fun groupTitle(group: String): String = when (group) {
    "mouse" -> "Mouse"
    "movement" -> "Movement"
    "gameplay" -> "Gameplay"
    "inventory" -> "Inventory"
    "multiplayer" -> "Multiplayer"
    "music" -> "Music"
    else -> "Miscellaneous"
}

private fun categoryIcon(category: String): ImageVector = when (category) {
    "General" -> AlkalineIcons.Layout
    "Video" -> AlkalineIcons.Monitor
    "Interface" -> AlkalineIcons.Palette
    "Advanced" -> AlkalineIcons.Code
    "Controls" -> AlkalineIcons.Keyboard
    RESOURCE_PACKS_CATEGORY -> AlkalineIcons.Image
    "Audio" -> AlkalineIcons.Music
    else -> AlkalineIcons.Tune
}

private fun categoryDescription(category: String): String = when (category) {
    "Video" -> "Presentation, pacing, and world rendering. Applied on the next frame."
    "Interface" -> "Color scheme, density, and what plays behind the menus."
    "Advanced" -> "Fine tuning and diagnostics. Defaults suit most players."
    "Controls" -> "Bindings follow key positions. Select one and press the new key or button; Esc cancels, Backspace clears."
    "Audio" -> "Volume by kind of sound, as vanilla groups them. Applied at once, to sounds already playing too."
    else -> ""
}
