package alkaline.ui.foundation

import alkaline.renderer.vulkan.ui.GlassMotion
import alkaline.renderer.vulkan.ui.LocalGlassFade
import alkaline.renderer.vulkan.ui.glass
import alkaline.ui.theme.AlkalineSpacing
import androidx.compose.animation.AnimatedVisibilityScope
import androidx.compose.animation.EnterExitState
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.FiniteAnimationSpec
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.drawOutline
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.dp

/** Page panels stop growing here and center, so a tall window does not stretch them into a column. */
internal val PagePanelMaxHeight = 620.dp

/**
 * The Glass surfaces setting. Without blur, a surface over the menu background carries its own legibility
 * through [backdropAlpha].
 */
internal val LocalFrosted = staticCompositionLocalOf { true }

/** Whether glass is the Liquid style (a lens rather than frosted blur). */
internal val LocalLiquidGlass = staticCompositionLocalOf { false }

private const val LIQUID_SURFACE_ALPHA = 0.45f

/**
 * Surface alpha over the menu background: translucent over frosted glass, nearly solid without it,
 * and reduced under Liquid Glass so the refracting rim stays visible.
 */
@Composable
internal fun backdropAlpha(alpha: Float): Float = when {
    !LocalFrosted.current -> maxOf(alpha, 0.94f)
    LocalLiquidGlass.current -> alpha * LIQUID_SURFACE_ALPHA
    else -> alpha
}

/** Draws [color] with [BlendMode.Src] inside [shape], bypassing Skia CPU's slower translucent SrcOver path. */
internal fun Modifier.fastBackground(shape: Shape, color: Color): Modifier = drawWithCache {
    val outline = shape.createOutline(size, layoutDirection, this)
    onDrawBehind {
        drawOutline(outline, color, blendMode = BlendMode.Src)
    }
}

/** Clears [shape] to transparent in the Compose layer so GPU-tinted frosted glass shows through cleanly. */
internal fun Modifier.clearShape(shape: Shape): Modifier = drawWithCache {
    val outline = shape.createOutline(size, layoutDirection, this)
    onDrawBehind {
        drawOutline(outline, Color.Transparent, blendMode = BlendMode.Clear)
    }
}

/**
 * Container and content colors for an interactive control: calm at rest, primary container while hovered,
 * secondary container while selected.
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun hoverColors(
    hovered: Boolean,
    selected: Boolean = false,
    prominent: Boolean = false,
): Pair<State<Color>, State<Color>> {
    val scheme = MaterialTheme.colorScheme
    val container = when {
        prominent && hovered -> scheme.primary
        prominent -> scheme.primaryContainer.copy(alpha = backdropAlpha(0.84f))
        hovered -> scheme.primaryContainer.copy(alpha = 0.92f)
        selected -> scheme.secondaryContainer.copy(alpha = 0.9f)
        else -> scheme.surfaceContainerHigh.copy(alpha = backdropAlpha(0.74f))
    }
    val content = when {
        prominent && hovered -> scheme.onPrimary
        prominent -> scheme.onPrimaryContainer
        hovered -> scheme.onPrimaryContainer
        selected -> scheme.onSecondaryContainer
        else -> scheme.onSurface
    }
    val spec = MaterialTheme.motionScheme.fastEffectsSpec<Color>()
    return animateColorAsState(container, spec, label = "hover-container") to
        animateColorAsState(content, spec, label = "hover-content")
}

/** A control's liquid motion: pointer tracking modifier and spring-driven [GlassMotion] values. */
internal class LiquidMotion(val tracking: Modifier, val glass: GlassMotion)

/**
 * Observes pointer position, hover, and press without consuming pointer events, driving spring values
 * for Liquid Glass refraction controls.
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun liquidMotion(interaction: MutableInteractionSource, hovered: Boolean): LiquidMotion {
    val pressed by interaction.collectIsPressedAsState()
    var pointerX by remember { mutableStateOf(0f) }
    var pointerY by remember { mutableStateOf(0f) }
    val lean = spring<Float>(dampingRatio = 0.45f, stiffness = 300f)
    val pressSpring = spring<Float>(dampingRatio = 0.48f, stiffness = 460f)
    val flowX = animateFloatAsState(if (hovered) pointerX else 0f, lean, label = "liquid-flow-x")
    val flowY = animateFloatAsState(if (hovered) pointerY else 0f, lean, label = "liquid-flow-y")
    val press = animateFloatAsState(if (pressed) 1f else 0f, pressSpring, label = "liquid-press")
    val hover = animateFloatAsState(
        if (hovered) 1f else 0f,
        MaterialTheme.motionScheme.fastEffectsSpec(),
        label = "liquid-hover",
    )
    val tracking = remember {
        Modifier.pointerInput(Unit) {
            awaitPointerEventScope {
                while (true) {
                    val event = awaitPointerEvent(PointerEventPass.Initial)
                    val position = event.changes.firstOrNull()?.position ?: continue
                    if (size.width > 0 && size.height > 0) {
                        pointerX = (position.x / size.width * 2f - 1f).coerceIn(-1f, 1f)
                        pointerY = (position.y / size.height * 2f - 1f).coerceIn(-1f, 1f)
                    }
                }
            }
        }
    }
    val glass = remember(flowX, flowY, press, hover) { GlassMotion(flowX, flowY, press, hover) }
    return LiquidMotion(tracking, glass)
}

@Composable
internal fun AnimatedVisibilityScope.fadeState(
    inSpec: FiniteAnimationSpec<Float>,
    outSpec: FiniteAnimationSpec<Float>,
): State<Float> =
    transition.animateFloat(
        transitionSpec = {
            if (targetState == EnterExitState.Visible) inSpec else outSpec
        },
        label = "fade",
    ) { if (it == EnterExitState.Visible) 1f else 0f }

@Composable
internal fun rememberCombinedGlassFade(local: State<Float>): State<Float> {
    val parent = LocalGlassFade.current
    return remember(parent, local) {
        if (parent == null) local else derivedStateOf { parent.value * local.value }
    }
}

/**
 * Fades GPU glass backdrops inside this [AnimatedVisibilityScope] with the same timing as its fadeIn/fadeOut,
 * since Compose alpha does not reach GPU glass regions automatically. Multiplies any enclosing [LocalGlassFade].
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun AnimatedVisibilityScope.FadingGlass(
    inSpec: FiniteAnimationSpec<Float> = MaterialTheme.motionScheme.defaultEffectsSpec(),
    outSpec: FiniteAnimationSpec<Float> = MaterialTheme.motionScheme.fastEffectsSpec(),
    content: @Composable () -> Unit,
) {
    CompositionLocalProvider(LocalGlassFade provides rememberCombinedGlassFade(fadeState(inSpec, outSpec)), content = content)
}

/**
 * Shared frosted/liquid/solid panel surface used across menu pages, ClickGUI, and plugin screens.
 * When [flying] is true, a container-transform flight stands in for the panel's chrome.
 */
@Composable
internal fun GlassPanel(
    modifier: Modifier = Modifier,
    flying: Boolean = false,
    contentModifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit,
) {
    val shape = MaterialTheme.shapes.extraLarge
    val frosted = LocalFrosted.current
    val liquid = LocalLiquidGlass.current && frosted
    val panelColor = MaterialTheme.colorScheme.surfaceContainer.copy(alpha = backdropAlpha(0.66f))
    val baseModifier = modifier
        .glass(shape, tint = if (frosted && !flying) panelColor.toArgb() else 0, enabled = !flying)
        .then(
            when {
                flying -> Modifier
                frosted -> Modifier.clearShape(shape)
                else -> Modifier.fastBackground(shape, panelColor)
            },
        )
    Surface(
        shape = shape,
        color = Color.Transparent,
        border = if (flying || liquid) null else BorderStroke(
            1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = if (frosted) 0.35f else 0.45f),
        ),
        tonalElevation = 0.dp,
        shadowElevation = if (flying || frosted) 0.dp else 4.dp,
        modifier = baseModifier,
    ) {
        Column(
            contentModifier.padding(28.dp),
            verticalArrangement = Arrangement.spacedBy(AlkalineSpacing.md),
        ) {
            content()
        }
    }
}
