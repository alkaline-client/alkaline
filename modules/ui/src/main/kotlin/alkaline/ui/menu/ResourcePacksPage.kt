package alkaline.ui.menu

import alkaline.client.settings.ClientSettings
import alkaline.config.ConfigSnapshot
import alkaline.config.ConfigStore
import alkaline.ui.foundation.PixelImage
import alkaline.ui.foundation.backdropAlpha
import alkaline.ui.foundation.rgbaBitmap
import alkaline.ui.foundation.segmentShape
import alkaline.ui.foundation.update
import alkaline.ui.theme.AlkalineIcons
import alkaline.ui.theme.AlkalineMotion
import alkaline.ui.theme.AlkalineSpacing
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

/** The settings rail entry the pack list replaces generic setting rows for. */
internal const val RESOURCE_PACKS_CATEGORY = "Resource packs"

/**
 * Resource pack list rendered as one ordered list: active packs on top, built-in assets below them,
 * then available packs. Edits persist immediately and assets reload when Apply is pressed.
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun ResourcePacksContent(controller: MenuController, store: ConfigStore, snapshot: ConfigSnapshot, modifier: Modifier) {
    LaunchedEffect(Unit) { controller.actions.scanResourcePacks() }
    val selection = snapshot.get(ClientSettings.RESOURCE_PACKS)
    val selectedIds = selection.lines().map { it.trim() }.filter { it.isNotEmpty() }
    val byId = controller.resourcePacks.associateBy { it.id }
    val active = selectedIds.mapNotNull { byId[it] }
    val available = controller.resourcePacks.filter { it.id !in selectedIds }
    fun save(ids: List<String>) = store.update(ClientSettings.RESOURCE_PACKS, ids.joinToString("\n"))
    val pending = selection != controller.appliedResourcePacks
    val status = controller.resourcePackStatus
    val reloading = status.endsWith("…")

    LazyColumn(
        modifier,
        verticalArrangement = Arrangement.spacedBy(AlkalineSpacing.segmentedGap),
        contentPadding = PaddingValues(bottom = AlkalineSpacing.sm),
    ) {
        item(key = "header") {
            Row(Modifier.fillMaxWidth().padding(start = AlkalineSpacing.xs, bottom = 14.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(RESOURCE_PACKS_CATEGORY, style = MaterialTheme.typography.headlineSmallEmphasized)
                    Text(
                        "Packs higher in the list cover those below. OptiFine custom item textures are supported.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                FilledTonalIconButton(
                    onClick = { controller.actions.scanResourcePacks() },
                    shapes = IconButtonDefaults.shapes(),
                    modifier = Modifier.size(AlkalineSpacing.touchTarget),
                ) {
                    Icon(AlkalineIcons.Refresh, "Look for packs again", Modifier.size(20.dp))
                }
                Spacer(Modifier.width(AlkalineSpacing.xs))
                TextButton(onClick = { controller.actions.openResourcePacksFolder() }, shapes = ButtonDefaults.shapes()) {
                    Icon(AlkalineIcons.Folder, null, Modifier.size(ButtonDefaults.IconSize))
                    Spacer(Modifier.width(ButtonDefaults.IconSpacing))
                    Text("Open folder")
                }
            }
        }
        item(key = "apply") {
            AnimatedVisibility(
                visible = pending || status.isNotEmpty(),
                enter = AlkalineMotion.expandVertically(),
                exit = AlkalineMotion.shrinkVertically(),
            ) {
                Surface(
                    shape = MaterialTheme.shapes.large,
                    color = MaterialTheme.colorScheme.secondaryContainer,
                    modifier = Modifier.fillMaxWidth().padding(bottom = AlkalineSpacing.md),
                ) {
                    Row(Modifier.padding(start = 20.dp, end = AlkalineSpacing.md, top = 10.dp, bottom = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            status.ifEmpty { "Apply to reload the textures." },
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSecondaryContainer,
                            modifier = Modifier.weight(1f),
                        )
                        Button(
                            onClick = { controller.actions.applyResourcePacks() },
                            enabled = !reloading && (pending || !status.isEmpty()),
                            shapes = ButtonDefaults.shapes(),
                        ) {
                            Text("Apply")
                        }
                    }
                }
            }
        }
        item(key = "active-title") { SectionTitle("Active") }
        itemsIndexed(active, key = { _, pack -> "active:" + pack.id }) { index, pack ->
            PackRow(pack, segmentShape(index, active.size + 1), Modifier.animateItem()) {
                PackAction(AlkalineIcons.ChevronUp, "Move ${pack.name} up", index > 0) {
                    save(active.map { it.id }.toMutableList().apply { add(index - 1, removeAt(index)) })
                }
                PackAction(AlkalineIcons.ChevronDown, "Move ${pack.name} down", index < active.size - 1) {
                    save(active.map { it.id }.toMutableList().apply { add(index + 1, removeAt(index)) })
                }
                PackAction(AlkalineIcons.Close, "Remove ${pack.name}", true) {
                    save(active.map { it.id } - pack.id)
                }
            }
        }
        item(key = "vanilla") {
            Surface(
                shape = segmentShape(active.size, active.size + 1),
                color = MaterialTheme.colorScheme.surfaceContainerLow.copy(alpha = backdropAlpha(0.55f)),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Row(Modifier.padding(horizontal = 20.dp, vertical = 14.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text("Built-in assets", style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
                    Text("Always underneath", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
        item(key = "available-title") { SectionTitle("Available") }
        if (available.isEmpty()) {
            item(key = "empty") {
                Text(
                    if (controller.resourcePacks.isEmpty()) "No packs found. Put pack .zip files or folders in the pack folder, or in Minecraft's resourcepacks folder."
                    else "Every pack is active.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(start = 20.dp, top = AlkalineSpacing.xs),
                )
            }
        }
        itemsIndexed(available, key = { _, pack -> "available:" + pack.id }) { index, pack ->
            PackRow(pack, segmentShape(index, available.size), Modifier.animateItem()) {
                PackAction(AlkalineIcons.Add, "Use ${pack.name}", true) { save(listOf(pack.id) + active.map { it.id }) }
            }
        }
    }
}

@Composable
private fun SectionTitle(title: String) {
    Text(
        title,
        style = MaterialTheme.typography.labelLarge,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(start = 20.dp, top = 6.dp, bottom = 6.dp),
    )
}

@Composable
private fun PackRow(
    pack: ResourcePackInfo,
    shape: Shape,
    modifier: Modifier = Modifier,
    actions: @Composable () -> Unit,
) {
    Surface(
        shape = shape,
        color = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = backdropAlpha(0.66f)),
        modifier = modifier.fillMaxWidth(),
    ) {
        Row(Modifier.padding(start = 12.dp, end = 8.dp, top = 10.dp, bottom = 10.dp), verticalAlignment = Alignment.CenterVertically) {
            PackIcon(pack)
            Column(Modifier.weight(1f).padding(horizontal = 14.dp)) {
                Text(pack.name, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                val detail = if (pack.compatible) pack.description else "Made for another version · " + pack.description
                if (detail.isNotBlank()) {
                    Text(
                        detail,
                        style = MaterialTheme.typography.bodySmall,
                        color = if (pack.compatible) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.error,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            actions()
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun PackAction(icon: ImageVector, description: String, enabled: Boolean, onClick: () -> Unit) {
    IconButton(
        onClick = onClick,
        enabled = enabled,
        shapes = IconButtonDefaults.shapes(),
        modifier = Modifier.size(AlkalineSpacing.touchTarget),
    ) {
        Icon(icon, description, Modifier.size(20.dp))
    }
}

/** pack.png at 40dp with hard pixels, or a quiet placeholder. */
@Composable
private fun PackIcon(pack: ResourcePackInfo) {
    val bitmap = remember(pack.id, pack.icon) { pack.icon?.let(::rgbaBitmap) }
    val shape = MaterialTheme.shapes.small
    if (bitmap != null) {
        PixelImage(bitmap, 40.dp, shape)
    } else {
        Box(Modifier.size(40.dp).clip(shape).background(MaterialTheme.colorScheme.surfaceContainerHighest), contentAlignment = Alignment.Center) {
            Icon(AlkalineIcons.Image, null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}
