package alkaline.ui.menu

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color

private const val OVERLAY_IN_MILLIS = 180
private const val OVERLAY_OUT_MILLIS = 140

/**
 * A screen over the game: it fades in and out, frosted surfaces included, so opening or closing it reads as one
 * layer arriving or leaving rather than a cut. [dim] darkens the world behind it (vanilla's drawDefaultBackground);
 * pass 0 when the content draws its own wash.
 */
@Composable
internal fun OverlayLayer(visible: Boolean, dim: Float, content: @Composable BoxScope.() -> Unit) {
    AnimatedVisibility(
        visible = visible,
        enter = fadeIn(tween(OVERLAY_IN_MILLIS)),
        exit = fadeOut(tween(OVERLAY_OUT_MILLIS)),
    ) {
        FadingGlass(OVERLAY_IN_MILLIS, 0, OVERLAY_OUT_MILLIS) {
            Box(Modifier.fillMaxSize().then(if (dim > 0f) Modifier.background(Color.Black.copy(alpha = dim)) else Modifier)) {
                content()
            }
        }
    }
}
