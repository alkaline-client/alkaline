package alkaline.ui.hud

import alkaline.client.modules.HudAnchor
import alkaline.client.modules.HudPlacement
import alkaline.config.ConfigStore
import alkaline.config.Setting
import alkaline.renderer.vulkan.ui.glass
import alkaline.ui.foundation.LocalFrosted
import alkaline.ui.foundation.backdropAlpha
import alkaline.ui.foundation.fastBackground
import alkaline.ui.foundation.rememberConfig
import alkaline.ui.foundation.resetPlacement
import alkaline.ui.foundation.update
import alkaline.ui.theme.AlkalineIcons
import alkaline.ui.theme.AlkalineSpacing
import alkaline.ui.theme.tabular
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs
import kotlin.math.roundToInt

/** Live state of the HUD editor: selected element, snapping toggle, and laid-out element bounds. */
class HudEditor {
    var selected by mutableStateOf<String?>(null)
    var snapping by mutableStateOf(true)
    /** Written during layout and read only while dragging, so plain (non-Compose) state avoids recomposition loops. */
    internal val bounds = ConcurrentHashMap<String, Rect>()
    internal var guidesX by mutableStateOf<List<Float>>(emptyList())
    internal var guidesY by mutableStateOf<List<Float>>(emptyList())
}

/** The element targeted by the HUD editor toolbar. */
internal class EditorSelection(
    val title: String,
    val placement: HudPlacement,
    val enabled: Setting.BooleanSetting,
    val store: ConfigStore,
)

/** Screen position of an element's top-left corner for an anchor and offset, in pixels. */
internal fun anchoredPosition(
    anchor: HudAnchor,
    x: Float,
    y: Float,
    width: Float,
    height: Float,
    screenWidth: Int,
    screenHeight: Int,
): Offset = Offset(
    anchor.horizontal() * (screenWidth - width) + x,
    anchor.vertical() * (screenHeight - height) + y,
)

/**
 * Snaps a dragged element's edges, center, and 8dp neighbor gaps to screen margins and other elements.
 * Updates [editor] alignment guides in place and clamps the result within screen bounds.
 */
internal fun snapPosition(
    editor: HudEditor,
    id: String,
    moved: Offset,
    width: Float,
    height: Float,
    screenWidth: Float,
    screenHeight: Float,
    density: Float,
): Offset {
    val threshold = 6f * density
    val margin = 12f * density
    val gap = 8f * density
    val xs = mutableListOf(margin, screenWidth / 2f, screenWidth - margin)
    val ys = mutableListOf(margin, screenHeight / 2f, screenHeight - margin)
    val xStarts = mutableListOf<Float>()
    val yStarts = mutableListOf<Float>()
    for ((other, rect) in editor.bounds) {
        if (other == id) continue
        xs += listOf(rect.left, rect.center.x, rect.right)
        ys += listOf(rect.top, rect.center.y, rect.bottom)
        xStarts += listOf(rect.right + gap, rect.left - gap - width)
        yStarts += listOf(rect.bottom + gap, rect.top - gap - height)
    }
    fun snapAxis(start: Float, size: Float, candidates: List<Float>, startCandidates: List<Float>): Pair<Float, Float?> {
        var bestGuide: Float? = null
        var bestShift = threshold
        for (candidate in candidates) {
            for (edge in floatArrayOf(start, start + size / 2f, start + size)) {
                val shift = candidate - edge
                if (abs(shift) < abs(bestShift)) {
                    bestShift = shift
                    bestGuide = candidate
                }
            }
        }
        for (targetStart in startCandidates) {
            val shift = targetStart - start
            if (abs(shift) < abs(bestShift)) {
                bestShift = shift
                bestGuide = targetStart
            }
        }
        return if (bestGuide == null) start to null else start + bestShift to bestGuide
    }
    val (x, guideX) = snapAxis(moved.x, width, xs, xStarts)
    val (y, guideY) = snapAxis(moved.y, height, ys, yStarts)
    editor.guidesX = listOfNotNull(guideX)
    editor.guidesY = listOfNotNull(guideY)
    return Offset(
        x.coerceIn(0f, (screenWidth - width).coerceAtLeast(0f)),
        y.coerceIn(0f, (screenHeight - height).coerceAtLeast(0f)),
    )
}

/** Writes a dropped element's nearest screen-third anchor and dp offset back to [store]. */
internal fun commitPlacement(
    store: ConfigStore,
    placement: HudPlacement,
    topLeft: Offset,
    width: Float,
    height: Float,
    screenWidth: Float,
    screenHeight: Float,
    density: Float,
) {
    val centerX = topLeft.x + width / 2f
    val centerY = topLeft.y + height / 2f
    val column = if (centerX < screenWidth / 3f) 0 else if (centerX < screenWidth * 2f / 3f) 1 else 2
    val row = if (centerY < screenHeight / 3f) 0 else if (centerY < screenHeight * 2f / 3f) 1 else 2
    val anchor = HudAnchor.of(column, row)
    val x = (topLeft.x - anchor.horizontal() * (screenWidth - width)) / density
    val y = (topLeft.y - anchor.vertical() * (screenHeight - height)) / density
    store.update(placement.anchor(), anchor)
    store.update(placement.x(), x.coerceIn(-HudPlacement.MAX_OFFSET, HudPlacement.MAX_OFFSET))
    store.update(placement.y(), y.coerceIn(-HudPlacement.MAX_OFFSET, HudPlacement.MAX_OFFSET))
}

@Composable
internal fun EditorGuides(editor: HudEditor) {
    val color = MaterialTheme.colorScheme.tertiary
    val dash = remember { PathEffect.dashPathEffect(floatArrayOf(8f, 6f)) }
    Canvas(Modifier.fillMaxSize()) {
        for (x in editor.guidesX) {
            drawLine(color, Offset(x, 0f), Offset(x, size.height), 1.5f, pathEffect = dash)
        }
        for (y in editor.guidesY) {
            drawLine(color, Offset(0f, y), Offset(size.width, y), 1.5f, pathEffect = dash)
        }
    }
}

/** Floating M3E pill toolbar for scaling, resetting, hiding, and snapping HUD elements. */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun EditorToolbar(
    editor: HudEditor,
    selection: EditorSelection?,
    onDone: () -> Unit,
    modifier: Modifier,
) {
    val frosted = LocalFrosted.current
    val shape = CircleShape
    val barColor = MaterialTheme.colorScheme.surfaceContainer.copy(alpha = backdropAlpha(0.80f))
    Surface(
        shape = shape,
        color = Color.Transparent,
        border = if (frosted) null else BorderStroke(
            1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f),
        ),
        shadowElevation = if (frosted) 0.dp else 4.dp,
        modifier = modifier.height(56.dp)
            .glass(28.dp, tint = if (frosted) barColor.toArgb() else 0)
            .then(if (frosted) Modifier else Modifier.fastBackground(shape, barColor)),
    ) {
        Row(
            Modifier.padding(start = AlkalineSpacing.lg, end = AlkalineSpacing.sm),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(AlkalineSpacing.sm),
        ) {
            if (selection != null) {
                val store = selection.store
                val placement = selection.placement
                val snapshot by rememberConfig(store)
                val scale = snapshot.get(placement.scale())
                Text(selection.title, style = MaterialTheme.typography.titleSmall, modifier = Modifier.widthIn(min = 96.dp))
                FilledTonalIconButton(
                    onClick = { store.update(placement.scale(), (scale - 0.1f).coerceAtLeast(HudPlacement.MIN_SCALE)) },
                    shapes = IconButtonDefaults.shapes(),
                    modifier = Modifier.size(AlkalineSpacing.touchTarget),
                ) { Text("−") }
                Text(
                    String.format(Locale.ROOT, "%d%%", (scale * 100f).roundToInt()),
                    style = MaterialTheme.typography.labelLarge.tabular(),
                    textAlign = TextAlign.Center,
                    modifier = Modifier.width(48.dp),
                )
                FilledTonalIconButton(
                    onClick = { store.update(placement.scale(), (scale + 0.1f).coerceAtMost(HudPlacement.MAX_SCALE)) },
                    shapes = IconButtonDefaults.shapes(),
                    modifier = Modifier.size(AlkalineSpacing.touchTarget),
                ) { Text("+") }
                TextButton(
                    onClick = { resetPlacement(store, placement) },
                    shapes = ButtonDefaults.shapes(),
                ) { Text("Reset") }
                TextButton(
                    onClick = {
                        store.update(selection.enabled, false)
                        editor.selected = null
                    },
                    shapes = ButtonDefaults.shapes(),
                ) { Text("Hide") }
            } else {
                Text("Drag elements to move them. Scroll to resize.", style = MaterialTheme.typography.bodyMedium)
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Snap", style = MaterialTheme.typography.labelLarge)
                Spacer(Modifier.width(AlkalineSpacing.sm))
                Switch(checked = editor.snapping, onCheckedChange = { editor.snapping = it })
            }
            Button(onClick = onDone, shapes = ButtonDefaults.shapes()) {
                Icon(AlkalineIcons.Check, null, Modifier.size(18.dp))
                Spacer(Modifier.width(AlkalineSpacing.sm))
                Text("Done")
            }
        }
    }
}
