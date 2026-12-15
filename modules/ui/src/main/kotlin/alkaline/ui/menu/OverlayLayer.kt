package alkaline.ui.menu

import alkaline.renderer.vulkan.ui.LocalGlassFade
import alkaline.ui.foundation.rememberCombinedGlassFade
import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput

/**
 * A screen over the game: it fades in and out with M3E motion specs, frosted surfaces included, so opening
 * or closing it reads as one layer arriving or leaving rather than a cut. Uses group alpha compositing so
 * overlapping child surfaces never bleed through during fades. [dim] darkens the world behind it; pass 0 when
 * the content draws its own wash. Pass [replaceBackdrop] when nothing else in the Compose layer sits behind
 * this scrim so Skia fills it directly instead of alpha-blending every pixel.
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun OverlayLayer(
    visible: Boolean,
    dim: Float,
    replaceBackdrop: Boolean = false,
    content: @Composable BoxScope.() -> Unit,
) {
    val scrimColor = MaterialTheme.colorScheme.scrim
    val inSpec = MaterialTheme.motionScheme.defaultEffectsSpec<Float>()
    val outSpec = MaterialTheme.motionScheme.fastEffectsSpec<Float>()
    val alpha = remember { Animatable(if (visible) 1f else 0f) }
    var mounted by remember { mutableStateOf(visible) }
    LaunchedEffect(visible) {
        if (visible) {
            mounted = true
            alpha.animateTo(1f, inSpec)
        } else if (mounted) {
            alpha.animateTo(0f, outSpec)
            mounted = false
        }
    }
    if (!mounted) return

    val localFade = remember(alpha) { derivedStateOf { alpha.value } }
    val glassFade = rememberCombinedGlassFade(localFade)
    CompositionLocalProvider(LocalGlassFade provides glassFade) {
        val dimModifier = when {
            dim <= 0f -> Modifier
            replaceBackdrop -> Modifier.drawBehind {
                drawRect(scrimColor.copy(alpha = dim), blendMode = BlendMode.Src)
            }
            else -> Modifier.background(scrimColor.copy(alpha = dim))
        }
        Box(
            Modifier.fillMaxSize()
                .graphicsLayer {
                    this.alpha = alpha.value
                }
                .then(dimModifier)
                .then(
                    if (visible) {
                        Modifier.pointerInput(Unit) {
                            awaitPointerEventScope {
                                while (true) {
                                    awaitPointerEvent().changes.forEach { it.consume() }
                                }
                            }
                        }
                    } else {
                        Modifier
                    },
                ),
        ) {
            content()
        }
    }
}
