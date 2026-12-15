package alkaline.ui.menu

import alkaline.renderer.vulkan.ui.LocalGlassFade
import alkaline.renderer.vulkan.ui.glass
import alkaline.ui.foundation.LocalFrosted
import alkaline.ui.foundation.backdropAlpha
import alkaline.ui.foundation.fadeState
import androidx.compose.animation.AnimatedVisibilityScope
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FiniteAnimationSpec
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.geometry.lerp
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.util.lerp
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

/** Fraction of container flight elapsed before the arriving content begins fading in over the container. */
private const val REVEAL_OVERLAP_THRESHOLD = 0.72f

private val Morphing = setOf(MenuPage.SINGLEPLAYER, MenuPage.MULTIPLAYER, MenuPage.SETTINGS)

/**
 * Container transform between a title action button and the menu page panel it opens.
 * One rounded rectangle (with GPU glass) interpolates bounds, color, and corner radius in the layout phase
 * so pages do not recompose per frame (decision 0021).
 */
internal class MorphState {
    internal val sources = HashMap<MenuPage, Rect>()
    internal val targets = HashMap<MenuPage, Rect>()
    internal val sourceColors = HashMap<MenuPage, Color>()

    var page by mutableStateOf<MenuPage?>(null)
        private set
    var revealing by mutableStateOf<MenuPage?>(null)
        private set

    internal var from = Rect.Zero
    internal var to = Rect.Zero
    internal var fromColor = Color.Transparent
    internal var toColor = Color.Transparent
    internal var fromRadius = 0f
    internal var toRadius = 0f
    internal var prepared = false
        private set
    internal var started by mutableStateOf(false)
        private set
    internal val progress = Animatable(0f)
    internal val reveal = Animatable(1f)

    fun flying(page: MenuPage): Boolean = this.page == page

    fun contentAlpha(page: MenuPage): Float = when {
        revealing == page -> reveal.value
        this.page == page -> 0f
        else -> 1f
    }

    /** Synchronously primes flight state during the transition composition so no 1-frame flash occurs. */
    internal fun prepare(
        previous: MenuPage,
        next: MenuPage,
        panelColor: Color,
        buttonRadius: Float,
        panelRadius: Float,
    ) {
        val opens = previous == MenuPage.TITLE && next in Morphing
        val closes = next == MenuPage.TITLE && previous in Morphing
        page = null
        revealing = null
        prepared = false
        started = false
        if (!opens && !closes) return
        val morphed = if (opens) next else previous
        val start = (if (opens) sources[morphed] else targets[morphed]) ?: return
        val arrivals = if (opens) targets else sources
        arrivals.remove(morphed)
        from = start
        to = start
        fromColor = if (opens) sourceColors[morphed] ?: panelColor else panelColor
        toColor = if (opens) panelColor else sourceColors[morphed] ?: panelColor
        fromRadius = if (opens) buttonRadius else panelRadius
        toRadius = if (opens) panelRadius else buttonRadius
        page = morphed
        prepared = true
    }

    internal suspend fun animate(
        previous: MenuPage,
        next: MenuPage,
        spatial: FiniteAnimationSpec<Float>,
        effects: FiniteAnimationSpec<Float>,
    ) {
        val morphed = page
        if (!prepared || morphed == null) return
        val opens = previous == MenuPage.TITLE && next in Morphing
        val arrivals = if (opens) targets else sources
        val start = from
        progress.snapTo(0f)
        reveal.snapTo(0f)
        started = true
        var frames = 0
        while (arrivals[morphed] == null && frames++ < 30) withFrameNanos { }
        to = arrivals[morphed] ?: start
        if (!opens) toColor = sourceColors[morphed] ?: toColor
        try {
            coroutineScope {
                val revealJob = launch {
                    snapshotFlow { progress.value }.first { it >= REVEAL_OVERLAP_THRESHOLD }
                    revealing = morphed
                    reveal.animateTo(1f, effects)
                }
                progress.animateTo(1f, spatial)
                page = null
                revealJob.join()
            }
        } finally {
            page = null
            revealing = null
            prepared = false
            started = false
        }
    }
}

internal val LocalMorph = staticCompositionLocalOf<MorphState?> { null }

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun MorphDriver(state: MorphState, page: MenuPage, buttonHeight: Dp) {
    val panelColor = MaterialTheme.colorScheme.surfaceContainer.copy(alpha = backdropAlpha(0.66f))
    val spatial: FiniteAnimationSpec<Float> = MaterialTheme.motionScheme.defaultSpatialSpec()
    val effects: FiniteAnimationSpec<Float> = MaterialTheme.motionScheme.fastEffectsSpec()
    val density = LocalDensity.current
    val panelRadius = with(density) { MaterialTheme.shapes.extraLarge.topStart.toPx(Size.Zero, density) }
    var lastPage by remember { mutableStateOf(page) }
    var transitionFrom by remember { mutableStateOf(page) }
    if (lastPage != page) {
        val previous = lastPage
        lastPage = page
        transitionFrom = previous
        with(density) {
            state.prepare(
                previous, page, panelColor,
                (buttonHeight / 2).toPx(),
                panelRadius,
            )
        }
    }
    LaunchedEffect(page) {
        if (transitionFrom != page) {
            state.animate(transitionFrom, page, spatial, effects)
        }
    }
}

@Composable
internal fun MorphContainer(state: MorphState) {
    if (state.page == null) return
    val frosted = LocalFrosted.current
    val p = if (state.started) state.progress.value.coerceIn(0f, 1f) else 0f
    val radiusPx = lerp(state.fromRadius, state.toRadius, p)
    val radiusDp = with(LocalDensity.current) { radiusPx.toDp() }
    val currentColor = lerp(state.fromColor, state.toColor, p)
    val glassTint = if (frosted) currentColor.toArgb() else 0
    Box(
        Modifier
            .layout { measurable, constraints ->
                val layoutProgress = if (state.started) state.progress.value.coerceIn(0f, 1f) else 0f
                val bounds = lerp(state.from, state.to, layoutProgress)
                val placeable = measurable.measure(
                    Constraints.fixed(
                        bounds.width.roundToInt().coerceAtLeast(0),
                        bounds.height.roundToInt().coerceAtLeast(0),
                    ),
                )
                layout(constraints.maxWidth, constraints.maxHeight) {
                    placeable.place(bounds.left.roundToInt(), bounds.top.roundToInt())
                }
            }
            .glass(radiusDp, tint = glassTint, enabled = frosted, fades = false)
            .drawBehind {
                val drawProgress = if (state.started) state.progress.value.coerceIn(0f, 1f) else 0f
                val radius = CornerRadius(lerp(state.fromRadius, state.toRadius, drawProgress))
                if (frosted) {
                    drawRoundRect(Color.Transparent, cornerRadius = radius, blendMode = BlendMode.Clear)
                } else {
                    drawRoundRect(
                        lerp(state.fromColor, state.toColor, drawProgress),
                        cornerRadius = radius,
                        blendMode = BlendMode.Src,
                    )
                }
            },
    )
}

internal fun Modifier.morphSource(state: MorphState?, page: MenuPage, color: Color): Modifier {
    if (state == null) return this
    state.sourceColors[page] = color
    return onGloballyPositioned { state.sources[page] = it.boundsInRoot() }
}

internal fun Modifier.morphTarget(state: MorphState?, page: MenuPage): Modifier =
    if (state == null) this else onGloballyPositioned { state.targets[page] = it.boundsInRoot() }

internal fun Modifier.morphContent(state: MorphState?, page: MenuPage): Modifier =
    if (state == null) this else graphicsLayer {
        alpha = state.contentAlpha(page)
        compositingStrategy = CompositingStrategy.ModulateAlpha
    }

/**
 * Fades one menu page in or out (GPU glass included) using ModulateAlpha rather than a costly
 * window-sized offscreen layer on the CPU Skia backend.
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun MorphPage(visibility: AnimatedVisibilityScope, content: @Composable () -> Unit) {
    val fade = visibility.fadeState(
        inSpec = MaterialTheme.motionScheme.defaultEffectsSpec(),
        outSpec = MaterialTheme.motionScheme.fastEffectsSpec(),
    )
    CompositionLocalProvider(LocalGlassFade provides fade) {
        Box(
            Modifier.fillMaxSize().graphicsLayer {
                alpha = fade.value
                compositingStrategy = CompositingStrategy.ModulateAlpha
            },
        ) { content() }
    }
}
