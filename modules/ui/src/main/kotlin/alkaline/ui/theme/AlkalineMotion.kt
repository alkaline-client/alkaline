package alkaline.ui.theme

import androidx.compose.animation.ContentTransform
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.FiniteAnimationSpec
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.shape.CornerBasedShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp

/**
 * Reusable Material 3 Expressive motion specs and segmented shapes bound to [MaterialTheme.motionScheme].
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
object AlkalineMotion {
    @Composable
    fun <T> defaultSpatial() = MaterialTheme.motionScheme.defaultSpatialSpec<T>()

    @Composable
    fun <T> fastSpatial() = MaterialTheme.motionScheme.fastSpatialSpec<T>()

    @Composable
    fun <T> slowSpatial() = MaterialTheme.motionScheme.slowSpatialSpec<T>()

    @Composable
    fun <T> defaultEffects() = MaterialTheme.motionScheme.defaultEffectsSpec<T>()

    @Composable
    fun <T> fastEffects() = MaterialTheme.motionScheme.fastEffectsSpec<T>()

    @Composable
    fun fadeIn(fast: Boolean = false): EnterTransition =
        fadeIn(if (fast) fastEffects<Float>() else defaultEffects<Float>())

    @Composable
    fun fadeOut(fast: Boolean = true): ExitTransition =
        fadeOut(if (fast) fastEffects<Float>() else defaultEffects<Float>())

    @Composable
    fun modalEnter(): EnterTransition =
        scaleIn(initialScale = 0.92f, animationSpec = defaultSpatial<Float>()) + fadeIn(defaultEffects<Float>())

    @Composable
    fun modalExit(): ExitTransition =
        scaleOut(targetScale = 0.94f, animationSpec = fastSpatial<Float>()) + fadeOut(fastEffects<Float>())

    @Composable
    fun expandVertically(): EnterTransition =
        expandVertically(animationSpec = defaultSpatial<IntSize>()) + fadeIn(defaultEffects<Float>())

    @Composable
    fun shrinkVertically(): ExitTransition =
        shrinkVertically(animationSpec = fastSpatial<IntSize>()) + fadeOut(fastEffects<Float>())

    private const val SHARED_AXIS_FADE_DELAY_MILLIS = 45
    private const val SHARED_AXIS_FADE_DURATION_MILLIS = 180

    fun sharedAxisX(
        forward: Boolean,
        spatial: FiniteAnimationSpec<IntOffset>,
        fastSpatial: FiniteAnimationSpec<IntOffset>,
        outEffects: FiniteAnimationSpec<Float>,
    ): ContentTransform {
        val sign = if (forward) 1 else -1
        val inEffects = tween<Float>(
            durationMillis = SHARED_AXIS_FADE_DURATION_MILLIS,
            delayMillis = SHARED_AXIS_FADE_DELAY_MILLIS,
            easing = FastOutSlowInEasing,
        )
        return (slideInHorizontally(spatial) { sign * (it / 10) } + fadeIn(inEffects))
            .togetherWith(slideOutHorizontally(fastSpatial) { -sign * (it / 12) } + fadeOut(outEffects))
    }

    fun sharedAxisY(
        forward: Boolean,
        spatial: FiniteAnimationSpec<IntOffset>,
        fastSpatial: FiniteAnimationSpec<IntOffset>,
        outEffects: FiniteAnimationSpec<Float>,
    ): ContentTransform {
        val sign = if (forward) 1 else -1
        val inEffects = tween<Float>(
            durationMillis = SHARED_AXIS_FADE_DURATION_MILLIS,
            delayMillis = SHARED_AXIS_FADE_DELAY_MILLIS,
            easing = FastOutSlowInEasing,
        )
        return (slideInVertically(spatial) { sign * (it / 14) } + fadeIn(inEffects))
            .togetherWith(slideOutVertically(fastSpatial) { -sign * (it / 16) } + fadeOut(outEffects))
    }

    @Composable
    fun sharedAxisX(forward: Boolean = true): ContentTransform =
        sharedAxisX(forward, defaultSpatial(), fastSpatial(), fastEffects())

    @Composable
    fun sharedAxisY(forward: Boolean = true): ContentTransform =
        sharedAxisY(forward, defaultSpatial(), fastSpatial(), fastEffects())

    @Composable
    fun containerFade(): ContentTransform =
        (fadeIn(defaultEffects<Float>()) + scaleIn(initialScale = 0.97f, animationSpec = defaultSpatial<Float>()))
            .togetherWith(fadeOut(fastEffects<Float>()))

    @Composable
    fun cardSwap(): ContentTransform =
        expandVertically().togetherWith(shrinkVertically())
}

/**
 * Tracks whether an ordered selection moved forward relative to its previous index,
 * for directional shared-axis transitions between tabs or rail destinations.
 */
@Composable
fun rememberAxisDirection(index: Int): Boolean {
    var previous by remember { mutableIntStateOf(index) }
    val forward = index >= previous
    LaunchedEffect(index) { previous = index }
    return forward
}

/**
 * Per-corner rounded shape for stacked M3E segmented list items, usable directly with both Compose surfaces
 * and [alkaline.renderer.vulkan.ui.glass].
 */
fun segmentedCardShape(
    index: Int,
    count: Int,
    outer: Dp = 20.dp,
    inner: Dp = AlkalineSpacing.segmentedInner,
): CornerBasedShape = when {
    count <= 1 -> RoundedCornerShape(outer)
    index == 0 -> RoundedCornerShape(topStart = outer, topEnd = outer, bottomStart = inner, bottomEnd = inner)
    index == count - 1 -> RoundedCornerShape(topStart = inner, topEnd = inner, bottomStart = outer, bottomEnd = outer)
    else -> RoundedCornerShape(inner)
}
