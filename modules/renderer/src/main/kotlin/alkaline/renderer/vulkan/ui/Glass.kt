package alkaline.renderer.vulkan.ui

import androidx.compose.foundation.shape.CornerBasedShape
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import java.util.LinkedHashMap

/**
 * A rounded rectangle, in UI pixels, under which the renderer draws a blurred copy of the menu background.
 * Compose cannot blur what lies behind it (the Vulkan scene is not part of its canvas), so surfaces declare
 * their shape with [glass] and the GPU composites a frosted backdrop beneath the UI layer.
 */
@Immutable
data class GlassRegion @JvmOverloads constructor(
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float,
    val cornerRadius: Float,
    /** Straight-alpha ARGB tint mixed over the blurred backdrop. */
    val tint: Int,
    /** How much of the backdrop shows, 0..1, for surfaces that fade (chat lines). */
    val opacity: Float = 1f,
    /** HUD elements decide per element whether they blur; menu surfaces follow the Glass surfaces setting. */
    val hud: Boolean = false,
    /** Where the pointer is over a control that flows like liquid, -1..1 per axis from its center (Liquid Glass). */
    val flowX: Float = 0f,
    val flowY: Float = 0f,
    /** How pressed that control is, 0..1. */
    val press: Float = 0f,
    /** How hovered it is, 0..1. Panels leave all four at 0 and stay still. */
    val hover: Float = 0f,
    /** Per-corner radii in UI pixels (top-right, bottom-right, bottom-left); top-left uses [cornerRadius]. */
    val cornerTopEnd: Float = cornerRadius,
    val cornerBottomEnd: Float = cornerRadius,
    val cornerBottomStart: Float = cornerRadius,
)

/**
 * A control's liquid motion under Liquid Glass, already spring-animated by the caller: the pointer's position over
 * it, -1..1 per axis from its center (0 when away), and how pressed and how hovered it is, 0..1.
 */
class GlassMotion(val flowX: State<Float>, val flowY: State<Float>, val press: State<Float>, val hover: State<Float>)

private sealed interface GlassCorners {
    data class FromShape(
        val shape: CornerBasedShape,
        val density: androidx.compose.ui.unit.Density,
        val layoutDirection: LayoutDirection,
    ) : GlassCorners

    data class Fixed(val topStart: Float, val topEnd: Float, val bottomEnd: Float, val bottomStart: Float) : GlassCorners
}

private class GlassStyle(
    val corners: GlassCorners,
    val tint: Int,
    val opacity: Float,
)

/** A named rectangle, in UI pixels, where the renderer should place 3D content under the UI layer. */
@Immutable
data class SceneAnchor(val left: Float, val top: Float, val right: Float, val bottom: Float) {
    val width: Float get() = right - left
    val height: Float get() = bottom - top
}

internal class GlassRegistry {
    private val regions = LinkedHashMap<Any, GlassRegion>()
    private val anchors = LinkedHashMap<String, SceneAnchor>()
    @Volatile
    var regionVersion: Long = 0L
        private set
    @Volatile
    var anchorVersion: Long = 0L
        private set

    @Synchronized
    fun update(key: Any, region: GlassRegion?) {
        if (region == null) {
            if (regions.remove(key) != null) regionVersion++
        } else {
            val previous = regions.put(key, region)
            if (previous != region) regionVersion++
        }
    }

    @Synchronized
    fun anchor(name: String, anchor: SceneAnchor?) {
        if (anchor == null) {
            if (anchors.remove(name) != null) anchorVersion++
        } else {
            val previous = anchors.put(name, anchor)
            if (previous != anchor) anchorVersion++
        }
    }

    @Synchronized
    fun snapshot(): List<GlassRegion> = ArrayList(regions.values)

    @Synchronized
    fun anchorSnapshot(): Map<String, SceneAnchor> = HashMap(anchors)
}

internal val LocalGlassRegistry = staticCompositionLocalOf<GlassRegistry?> { null }

/** Dispatches background-thread state updates onto the Compose UI loop; defaults to inline for tests. */
val LocalUiPost = staticCompositionLocalOf<(() -> Unit) -> Unit> { { it() } }

/**
 * How visible the content around a glass surface is, 0..1, while it fades in or out as a whole (a menu page,
 * the joining card). Compose alpha cannot reach the GPU backdrop, so surfaces scale their opacity by it; null
 * when nothing is fading.
 */
val LocalGlassFade = staticCompositionLocalOf<State<Float>?> { null }

private fun packFloats(a: Float, b: Float): Long =
    (java.lang.Float.floatToRawIntBits(a).toLong() shl 32) or
        (java.lang.Float.floatToRawIntBits(b).toLong() and 0xFFFF_FFFFL)

/**
 * Requests a frosted backdrop with the element's bounds and uniform [cornerRadius].
 */
fun Modifier.glass(
    cornerRadius: Dp,
    tint: Int = 0x00000000,
    enabled: Boolean = true,
    hud: Boolean = false,
    opacity: Float = 1f,
    fades: Boolean = true,
    motion: GlassMotion? = null,
): Modifier = glass(cornerRadius, cornerRadius, cornerRadius, cornerRadius, tint, enabled, hud, opacity, fades, motion)

/**
 * Requests a frosted backdrop following a Compose [CornerBasedShape] (such as `MaterialTheme.shapes.large` or
 * `ListItemDefaults.segmentedShapes`), resolved at the element's laid-out size.
 */
fun Modifier.glass(
    shape: CornerBasedShape,
    tint: Int = 0x00000000,
    enabled: Boolean = true,
    hud: Boolean = false,
    opacity: Float = 1f,
    fades: Boolean = true,
    motion: GlassMotion? = null,
): Modifier = composed {
    val corners = GlassCorners.FromShape(shape, LocalDensity.current, LocalLayoutDirection.current)
    glassRegion(corners, tint, enabled, hud, opacity, fades, motion)
}

/**
 * Requests a frosted backdrop with per-corner radii in [Dp], matching M3E asymmetric/segmented shapes.
 */
fun Modifier.glass(
    topStart: Dp,
    topEnd: Dp,
    bottomEnd: Dp,
    bottomStart: Dp,
    tint: Int = 0x00000000,
    enabled: Boolean = true,
    hud: Boolean = false,
    opacity: Float = 1f,
    fades: Boolean = true,
    motion: GlassMotion? = null,
): Modifier = composed {
    val density = LocalDensity.current
    val corners = with(density) {
        GlassCorners.Fixed(topStart.toPx(), topEnd.toPx(), bottomEnd.toPx(), bottomStart.toPx())
    }
    glassRegion(corners, tint, enabled, hud, opacity, fades, motion)
}

private fun Modifier.glassRegion(
    corners: GlassCorners,
    tint: Int,
    enabled: Boolean,
    hud: Boolean,
    opacity: Float,
    fades: Boolean,
    motion: GlassMotion?,
): Modifier = composed {
    val registry = LocalGlassRegistry.current
    if (registry == null || !enabled) return@composed this
    val key = remember { Any() }
    val bounds = remember { arrayOfNulls<Rect>(1) }
    val lastPublished = remember { arrayOfNulls<GlassRegion>(1) }
    val fade = if (fades) LocalGlassFade.current else null
    val current = rememberUpdatedState(GlassStyle(corners, tint, opacity))
    fun publish() {
        val rect = bounds[0]
        val style = current.value
        val shown = style.opacity * (fade?.value ?: 1f)
        if (rect != null && rect.width > 0f && rect.height > 0f && shown > 0f) {
            val leftTop: Float
            val rightTop: Float
            val rightBot: Float
            val leftBot: Float
            when (val spec = style.corners) {
                is GlassCorners.FromShape -> {
                    val size = Size(rect.width, rect.height)
                    val tl = spec.shape.topStart.toPx(size, spec.density)
                    val tr = spec.shape.topEnd.toPx(size, spec.density)
                    val br = spec.shape.bottomEnd.toPx(size, spec.density)
                    val bl = spec.shape.bottomStart.toPx(size, spec.density)
                    if (spec.layoutDirection == LayoutDirection.Ltr) {
                        leftTop = tl; rightTop = tr; rightBot = br; leftBot = bl
                    } else {
                        leftTop = tr; rightTop = tl; rightBot = bl; leftBot = br
                    }
                }
                is GlassCorners.Fixed -> {
                    leftTop = spec.topStart
                    rightTop = spec.topEnd
                    rightBot = spec.bottomEnd
                    leftBot = spec.bottomStart
                }
            }
            val next = GlassRegion(
                rect.left, rect.top, rect.right, rect.bottom, leftTop, style.tint,
                shown.coerceAtMost(1f), hud,
                motion?.flowX?.value ?: 0f, motion?.flowY?.value ?: 0f, motion?.press?.value ?: 0f,
                motion?.hover?.value ?: 0f, rightTop, rightBot, leftBot,
            )
            if (next != lastPublished[0]) {
                lastPublished[0] = next
                registry.update(key, next)
            }
        } else if (lastPublished[0] != null) {
            lastPublished[0] = null
            registry.update(key, null)
        }
    }
    DisposableEffect(registry, key) {
        onDispose {
            lastPublished[0] = null
            registry.update(key, null)
        }
    }
    SideEffect { publish() }
    if (fade != null) {
        LaunchedEffect(fade) { snapshotFlow { fade.value }.collect { publish() } }
    }
    if (motion != null) {
        LaunchedEffect(motion) {
            snapshotFlow {
                packFloats(motion.flowX.value, motion.flowY.value) * 31L +
                    packFloats(motion.press.value, motion.hover.value)
            }.collect { publish() }
        }
    }
    onGloballyPositioned { coordinates ->
        bounds[0] = coordinates.boundsInRoot()
        publish()
    }
}

/** Publishes this element's bounds as a named [SceneAnchor] for renderer-drawn content. */
fun Modifier.sceneAnchor(name: String): Modifier = composed {
    val registry = LocalGlassRegistry.current ?: return@composed this
    DisposableEffect(registry, name) {
        onDispose { registry.anchor(name, null) }
    }
    onGloballyPositioned { coordinates ->
        val bounds = coordinates.boundsInRoot()
        registry.anchor(name, SceneAnchor(bounds.left, bounds.top, bounds.right, bounds.bottom))
    }
}
