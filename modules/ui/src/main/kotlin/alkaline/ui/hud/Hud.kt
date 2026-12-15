package alkaline.ui.hud

import alkaline.client.modules.HudPlacement
import alkaline.client.modules.Module
import alkaline.client.modules.Modules
import alkaline.config.ConfigSnapshot
import alkaline.config.ConfigStore
import alkaline.config.Setting
import alkaline.ui.foundation.rememberConfig
import alkaline.ui.foundation.update
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.onPointerEvent
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt

/**
 * A HUD element provided outside Alkaline's built-in modules (for example by a plugin):
 * its enabled switch and placement live in [store], and [content] renders it.
 */
class HudContribution(
    val id: String,
    val title: String,
    val enabled: Setting.BooleanSetting,
    val placement: HudPlacement,
    val store: ConfigStore,
    val content: @Composable () -> Unit,
)

/**
 * The in-game HUD: enabled HUD modules at their profile placements, plugin [items] at theirs,
 * and vanilla fixed overlays (titles, action bar, boss bars, player list). When [editor] is non-null,
 * elements can be dragged with snapping and resized with the scroll wheel.
 */
@Composable
fun GameHud(
    frame: HudFrame,
    profile: ConfigStore,
    editor: HudEditor?,
    modifier: Modifier = Modifier,
    items: List<HudContribution> = emptyList(),
    onDone: () -> Unit = {},
) {
    val hud = remember(frame) { HudState().apply { this.frame = frame } }
    GameHud(hud, profile, editor, modifier, items, onDone)
}

@Composable
fun GameHud(
    hud: HudState,
    profile: ConfigStore,
    editor: HudEditor?,
    modifier: Modifier = Modifier,
    items: List<HudContribution> = emptyList(),
    onDone: () -> Unit = {},
) {
    val snapshot by rememberConfig(profile)
    Box(modifier.fillMaxSize()) {
        if (editor == null) {
            FixedOverlays(hud)
        }
        for (module in Modules.all()) {
            // Typing in chat shows it even where the Chat module is off.
            val typingChat = module == Modules.CHAT && LocalChatInput.current?.open == true
            if (module.kind() != Module.Kind.HUD || !(snapshot.get(module.enabled()) || typingChat)) continue
            key(module.id()) {
                PlacedElement(module.id(), module.placement(), snapshot, profile, editor) {
                    HudElement(module, hud, snapshot, editor != null)
                }
            }
        }
        for (item in items) {
            key(item.id) {
                val itemSnapshot by rememberConfig(item.store)
                if (itemSnapshot.get(item.enabled)) {
                    PlacedElement(item.id, item.placement, itemSnapshot, item.store, editor, item.content)
                }
            }
        }
        if (editor != null) {
            EditorGuides(editor)
            val module = editor.selected?.let { Modules.find(it) }?.takeIf { it.placement() != null }
            val item = items.firstOrNull { it.id == editor.selected }
            EditorToolbar(
                editor = editor,
                selection = when {
                    module != null -> EditorSelection(module.title(), module.placement(), module.enabled(), profile)
                    item != null -> EditorSelection(item.title, item.placement, item.enabled, item.store)
                    else -> null
                },
                onDone = onDone,
                modifier = Modifier.align(Alignment.TopCenter).padding(top = 20.dp),
            )
        }
    }
}

@OptIn(ExperimentalComposeUiApi::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun PlacedElement(
    id: String,
    placement: HudPlacement,
    snapshot: ConfigSnapshot,
    store: ConfigStore,
    editor: HudEditor?,
    content: @Composable () -> Unit,
) {
    val density = LocalDensity.current.density
    val anchor = snapshot.get(placement.anchor())
    val scale = snapshot.get(placement.scale())
    val offsetX = snapshot.get(placement.x()) * density
    val offsetY = snapshot.get(placement.y()) * density
    var dragging by remember(id) { mutableStateOf(false) }
    var drag by remember(id) { mutableStateOf<Offset?>(null) }
    val dragLift = animateFloatAsState(
        if (dragging) 1.03f else 1f,
        MaterialTheme.motionScheme.fastSpatialSpec(),
        label = "hud-drag-lift",
    )
    // left, top, width, height, screenWidth, screenHeight
    val current = remember(id) { FloatArray(6) }
    val latestScale by rememberUpdatedState(scale)
    // A hidden element must not keep attracting snaps.
    DisposableEffect(id, editor) {
        onDispose { editor?.bounds?.remove(id) }
    }
    Box(Modifier.layout { measurable, constraints ->
        val placeable = measurable.measure(Constraints())
        val width = placeable.width * scale
        val height = placeable.height * scale
        val position = drag ?: anchoredPosition(
            anchor, offsetX, offsetY, width, height, constraints.maxWidth, constraints.maxHeight,
        )
        current[0] = position.x
        current[1] = position.y
        current[2] = width
        current[3] = height
        current[4] = constraints.maxWidth.toFloat()
        current[5] = constraints.maxHeight.toFloat()
        editor?.bounds?.put(id, Rect(position, Size(width, height)))
        layout(constraints.maxWidth, constraints.maxHeight) {
            placeable.placeWithLayer(position.x.roundToInt(), position.y.roundToInt()) {
                val lift = dragLift.value
                scaleX = scale * lift
                scaleY = scale * lift
                transformOrigin = TransformOrigin(0f, 0f)
            }
        }
    }) {
        val selected = editor?.selected == id
        val outline = MaterialTheme.colorScheme.primary
        val editModifier = if (editor == null) {
            Modifier
        } else {
            Modifier
                .border(
                    if (selected) 2.dp else 1.dp,
                    outline.copy(alpha = if (selected) 1f else 0.45f),
                    MaterialTheme.shapes.small,
                )
                .pointerInput(id) {
                    detectDragGestures(
                        onDragStart = {
                            editor.selected = id
                            dragging = true
                            drag = Offset(current[0], current[1])
                        },
                        onDrag = { change, amount ->
                            change.consume()
                            val start = drag ?: Offset(current[0], current[1])
                            val moved = start + amount * latestScale
                            drag = if (editor.snapping) {
                                snapPosition(editor, id, moved, current[2], current[3], current[4], current[5], density)
                            } else {
                                editor.guidesX = emptyList()
                                editor.guidesY = emptyList()
                                moved
                            }
                        },
                        onDragEnd = {
                            drag?.let {
                                commitPlacement(store, placement, it, current[2], current[3], current[4], current[5], density)
                            }
                            dragging = false
                            drag = null
                            editor.guidesX = emptyList()
                            editor.guidesY = emptyList()
                        },
                        onDragCancel = {
                            dragging = false
                            drag = null
                        },
                    )
                }
                .onPointerEvent(PointerEventType.Scroll) { event ->
                    val delta = event.changes.firstOrNull()?.scrollDelta?.y ?: 0f
                    if (delta != 0f) {
                        editor.selected = id
                        val next = (latestScale - delta * 0.05f).coerceIn(HudPlacement.MIN_SCALE, HudPlacement.MAX_SCALE)
                        store.update(placement.scale(), (next * 20f).roundToInt() / 20f)
                    }
                }
        }
        Box(editModifier) { content() }
    }
}
