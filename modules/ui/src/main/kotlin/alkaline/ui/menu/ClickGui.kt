package alkaline.ui.menu

import alkaline.ui.foundation.EmptyState
import alkaline.ui.foundation.ExpressiveRailItem
import alkaline.ui.foundation.PagePanelMaxHeight
import alkaline.ui.foundation.PillField
import alkaline.ui.foundation.backdropAlpha
import alkaline.ui.foundation.fastBackground
import alkaline.ui.foundation.rememberConfig
import alkaline.ui.music.MusicSection
import alkaline.ui.plugins.PluginsSection
import alkaline.ui.theme.AlkalineIcons
import alkaline.ui.theme.AlkalineMotion
import alkaline.ui.theme.AlkalineSpacing
import androidx.compose.animation.AnimatedContent
import androidx.compose.ui.unit.IntOffset
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

/**
 * Alkaline's in-game ClickGUI shell: one frosted panel with a section rail (Modules, Plugins, Music,
 * and HUD editor) and the active section view.
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun ClickGui(controller: MenuController) {
    val profiles = controller.profiles ?: return
    val store = profiles.store()
    val snapshot by rememberConfig(store)
    val sections = remember {
        listOf(
            ClickGuiSection.MODULES to AlkalineIcons.Grid,
            ClickGuiSection.PLUGINS to AlkalineIcons.Plugin,
            ClickGuiSection.MUSIC to AlkalineIcons.Music,
        )
    }

    Box(Modifier.fillMaxSize().padding(horizontal = 72.dp, vertical = 48.dp), contentAlignment = Alignment.Center) {
        Panel(Modifier.widthIn(max = 1120.dp).fillMaxWidth().heightIn(max = PagePanelMaxHeight).fillMaxHeight()) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    when (controller.clickGuiSection) {
                        ClickGuiSection.MODULES -> "Modules"
                        ClickGuiSection.PLUGINS -> "Plugins"
                        ClickGuiSection.MUSIC -> "Music"
                    },
                    style = MaterialTheme.typography.headlineMediumEmphasized,
                    modifier = Modifier.padding(start = AlkalineSpacing.sm),
                )
                Spacer(Modifier.weight(1f))
                if (controller.clickGuiSection == ClickGuiSection.MODULES) {
                    ProfilePicker(controller)
                    Spacer(Modifier.width(AlkalineSpacing.sm))
                }
                FilledTonalIconButton(
                    onClick = { controller.closeOverlay() },
                    shapes = IconButtonDefaults.shapes(),
                    modifier = Modifier.size(AlkalineSpacing.touchTarget),
                ) {
                    Icon(AlkalineIcons.Close, "Close", Modifier.size(20.dp))
                }
            }
            Row(Modifier.fillMaxSize().padding(top = AlkalineSpacing.xs), horizontalArrangement = Arrangement.spacedBy(20.dp)) {
                val sidebarShape = MaterialTheme.shapes.large
                Box(
                    Modifier.width(184.dp).fillMaxHeight()
                        .fastBackground(sidebarShape, MaterialTheme.colorScheme.surfaceContainerLow.copy(alpha = backdropAlpha(0.45f))),
                ) {
                    Column(
                        Modifier.fillMaxSize().padding(AlkalineSpacing.sm),
                        verticalArrangement = Arrangement.spacedBy(AlkalineSpacing.xs),
                    ) {
                        for ((section, icon) in sections) {
                            ExpressiveRailItem(
                                label = section.name.lowercase().replaceFirstChar { it.uppercase() },
                                icon = icon,
                                selected = controller.clickGuiSection == section,
                                onClick = { controller.clickGuiSection = section },
                            )
                        }
                        Spacer(Modifier.weight(1f))
                        ExpressiveRailItem(
                            label = "HUD editor",
                            icon = AlkalineIcons.Layout,
                            selected = false,
                            onClick = { controller.openHudEditor() },
                        )
                    }
                }
                val spatial = AlkalineMotion.defaultSpatial<IntOffset>()
                val fastSpatial = AlkalineMotion.fastSpatial<IntOffset>()
                val outEffects = AlkalineMotion.fastEffects<Float>()
                AnimatedContent(
                    targetState = controller.clickGuiSection,
                    transitionSpec = {
                        AlkalineMotion.sharedAxisY(targetState.ordinal >= initialState.ordinal, spatial, fastSpatial, outEffects)
                    },
                    modifier = Modifier.weight(1f).fillMaxHeight(),
                    label = "clickgui-section",
                ) { section ->
                    when (section) {
                        ClickGuiSection.MODULES -> ModuleGallery(controller, store, snapshot)
                        ClickGuiSection.PLUGINS -> controller.plugins?.let { host ->
                            PluginsSection(
                                host = host,
                                keyCapture = controller.keyCapture,
                                canMoveHud = controller.play != PlayPhase.MENU,
                                onMoveHud = { elementId ->
                                    controller.openHudEditor()
                                    controller.hudEditor.selected = elementId
                                },
                                onOpenUrl = controller.actions::openUrl,
                            )
                        } ?: SectionEmptyState(AlkalineIcons.Plugin, "Plugins are unavailable", "This build does not load plugins.")
                        ClickGuiSection.MUSIC -> controller.music?.let { music ->
                            MusicSection(music, onOpenUrl = controller.actions::openUrl)
                        } ?: SectionEmptyState(AlkalineIcons.Music, "Music is unavailable", "This build has no music player.")
                    }
                }
            }
        }
    }
}

@Composable
internal fun SectionEmptyState(icon: ImageVector, title: String, body: String) {
    EmptyState(
        icon = icon,
        title = title,
        body = body,
        iconSpacing = AlkalineSpacing.lg,
        bodySpacing = AlkalineSpacing.xs,
        bodyStyle = MaterialTheme.typography.bodyMedium,
        bodyMaxWidth = 380.dp,
    )
}

/**
 * Active profile pill with dropdown to switch, create, rename, or delete profiles inline.
 */
@Composable
private fun ProfilePicker(controller: MenuController) {
    var open by remember { mutableStateOf(false) }
    var editing by remember { mutableStateOf<String?>(null) } // "new" or "rename"
    var name by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    Box {
        Surface(
            shape = CircleShape,
            color = MaterialTheme.colorScheme.surfaceContainerHighest.copy(alpha = 0.7f),
            modifier = Modifier.clip(CircleShape).clickable { open = true; editing = null; error = null },
        ) {
            Row(
                Modifier.padding(start = 16.dp, end = 10.dp, top = 8.dp, bottom = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    "Profile",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.width(8.dp))
                Text(controller.activeProfile, style = MaterialTheme.typography.labelLarge)
                Icon(AlkalineIcons.ChevronDown, null, Modifier.size(18.dp))
            }
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            for (profile in controller.profileNames) {
                DropdownMenuItem(
                    text = { Text(profile, fontWeight = if (profile == controller.activeProfile) FontWeight.Bold else null) },
                    leadingIcon = if (profile == controller.activeProfile) {
                        { Icon(AlkalineIcons.Check, null, Modifier.size(18.dp)) }
                    } else null,
                    onClick = {
                        error = controller.profileAction { it.activate(profile) }
                        if (error == null) open = false
                    },
                )
            }
            HorizontalDivider()
            if (editing != null) {
                Column(Modifier.padding(horizontal = 12.dp, vertical = 6.dp).width(260.dp)) {
                    PillField(
                        value = name,
                        onValueChange = { name = it.take(24) },
                        placeholder = if (editing == "new") "New profile name" else "New name",
                        icon = AlkalineIcons.Edit,
                        onSubmit = {
                            error = controller.profileAction {
                                if (editing == "new") it.create(name, true) else it.rename(controller.activeProfile, name)
                            }
                            if (error == null) {
                                editing = null
                                open = false
                            }
                        },
                    )
                }
            } else {
                DropdownMenuItem(
                    text = { Text("New profile from this one") },
                    leadingIcon = { Icon(AlkalineIcons.Add, null, Modifier.size(18.dp)) },
                    onClick = { editing = "new"; name = ""; error = null },
                )
                DropdownMenuItem(
                    text = { Text("Rename") },
                    leadingIcon = { Icon(AlkalineIcons.Edit, null, Modifier.size(18.dp)) },
                    onClick = { editing = "rename"; name = controller.activeProfile; error = null },
                )
                DropdownMenuItem(
                    text = { Text("Delete") },
                    leadingIcon = { Icon(AlkalineIcons.Delete, null, Modifier.size(18.dp)) },
                    enabled = controller.profileNames.size > 1,
                    onClick = {
                        error = controller.profileAction { it.delete(controller.activeProfile) }
                        if (error == null) open = false
                    },
                )
            }
            error?.let {
                Text(
                    it,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp).widthIn(max = 260.dp),
                )
            }
        }
    }
}
