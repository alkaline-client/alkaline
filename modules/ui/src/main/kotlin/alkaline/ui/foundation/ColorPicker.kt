package alkaline.ui.foundation

import alkaline.ui.theme.AlkalineSpacing
import alkaline.ui.theme.tabular
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import kotlin.math.abs
import kotlin.math.roundToInt

private val ColorPresets = intArrayOf(
    0xFFFFFFFF.toInt(), 0xFF000000.toInt(), 0xFF6FDACF.toInt(), 0xFFFFB86B.toInt(),
    0xFF7AA7FF.toInt(), 0xFFFF7A90.toInt(), 0xFFB98CFF.toInt(), 0xFF9BE37A.toInt(),
)

/** A color chip drawn over a light/gray backing so translucent colors remain distinguishable. */
@Composable
internal fun Swatch(argb: Int, sizeDp: Int) {
    val shape = RoundedCornerShape((sizeDp / 3.5f).dp)
    Box(
        Modifier.size(sizeDp.dp).clip(shape)
            .background(Brush.linearGradient(listOf(Color(0xFF9A9A9A), Color(0xFFE0E0E0), Color(0xFF9A9A9A), Color(0xFFE0E0E0))))
            .background(Color(argb))
            .border(1.dp, MaterialTheme.colorScheme.outline, shape),
    )
}

/** Hue/saturation/brightness/opacity editor with presets that preserve current opacity. */
@Composable
internal fun ColorEditor(argb: Int, onChange: (Int) -> Unit) {
    var hsv by remember { mutableStateOf(toHsv(argb)) }
    LaunchedEffect(argb) {
        if (fromHsv(hsv, argb ushr 24) != argb) hsv = toHsv(argb)
    }
    val alpha = argb ushr 24
    Column(
        Modifier.fillMaxWidth().padding(start = 20.dp, end = 20.dp, bottom = AlkalineSpacing.lg),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(AlkalineSpacing.xs), modifier = Modifier.padding(bottom = 6.dp)) {
            for (preset in ColorPresets) {
                val withAlpha = (preset and 0x00FFFFFF) or (alpha shl 24)
                Box(
                    Modifier.size(AlkalineSpacing.touchTarget).clip(CircleShape)
                        .clickable { hsv = toHsv(withAlpha); onChange(withAlpha) },
                    contentAlignment = Alignment.Center,
                ) {
                    Swatch(withAlpha, 28)
                }
            }
        }
        ColorSlider("Hue", hsv[0], 0f..360f, "${hsv[0].roundToInt()}°") {
            hsv = floatArrayOf(it, hsv[1], hsv[2])
            onChange(fromHsv(hsv, alpha))
        }
        ColorSlider("Saturation", hsv[1], 0f..1f, formatPercent(hsv[1])) {
            hsv = floatArrayOf(hsv[0], it, hsv[2])
            onChange(fromHsv(hsv, alpha))
        }
        ColorSlider("Brightness", hsv[2], 0f..1f, formatPercent(hsv[2])) {
            hsv = floatArrayOf(hsv[0], hsv[1], it)
            onChange(fromHsv(hsv, alpha))
        }
        ColorSlider("Opacity", alpha / 255f, 0f..1f, formatPercent(alpha / 255f)) {
            onChange((argb and 0x00FFFFFF) or ((it * 255f).roundToInt().coerceIn(0, 255) shl 24))
        }
    }
}

@Composable
private fun ColorSlider(
    label: String,
    value: Float,
    range: ClosedFloatingPointRange<Float>,
    display: String,
    onChange: (Float) -> Unit,
) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(label, style = MaterialTheme.typography.labelLarge, modifier = Modifier.width(96.dp))
        Slider(value = value, onValueChange = onChange, valueRange = range, modifier = Modifier.weight(1f))
        Text(
            display,
            style = MaterialTheme.typography.labelLarge.tabular(),
            modifier = Modifier.width(56.dp).padding(start = AlkalineSpacing.md),
        )
    }
}

internal fun formatPercent(value: Float): String = "${(value * 100f).roundToInt()}%"

internal fun toHsv(argb: Int): FloatArray {
    val r = (argb shr 16 and 0xFF) / 255f
    val g = (argb shr 8 and 0xFF) / 255f
    val b = (argb and 0xFF) / 255f
    val max = maxOf(r, g, b)
    val delta = max - minOf(r, g, b)
    val hue = when {
        delta == 0f -> 0f
        max == r -> 60f * (((g - b) / delta).mod(6f))
        max == g -> 60f * ((b - r) / delta + 2f)
        else -> 60f * ((r - g) / delta + 4f)
    }
    return floatArrayOf(hue, if (max == 0f) 0f else delta / max, max)
}

internal fun fromHsv(hsv: FloatArray, alpha: Int): Int {
    val (hue, saturation, value) = Triple(hsv[0], hsv[1], hsv[2])
    val chroma = value * saturation
    val x = chroma * (1f - abs((hue / 60f).mod(2f) - 1f))
    val m = value - chroma
    val (r, g, b) = when ((hue / 60f).toInt().coerceIn(0, 5)) {
        0 -> Triple(chroma, x, 0f)
        1 -> Triple(x, chroma, 0f)
        2 -> Triple(0f, chroma, x)
        3 -> Triple(0f, x, chroma)
        4 -> Triple(x, 0f, chroma)
        else -> Triple(chroma, 0f, x)
    }
    fun channel(c: Float) = ((c + m) * 255f).roundToInt().coerceIn(0, 255)
    return (alpha shl 24) or (channel(r) shl 16) or (channel(g) shl 8) or channel(b)
}
