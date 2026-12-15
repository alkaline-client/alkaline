package alkaline.ui.menu

import alkaline.renderer.vulkan.ui.glass
import alkaline.ui.foundation.GlassPanel
import alkaline.ui.foundation.FadingGlass
import alkaline.ui.foundation.LocalFrosted
import alkaline.ui.foundation.LocalLiquidGlass
import alkaline.ui.foundation.hoverColors
import alkaline.ui.foundation.liquidMotion
import alkaline.ui.theme.AlkalineIcons
import alkaline.ui.theme.AlkalineLogo
import alkaline.ui.theme.AlkalineSpacing
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.slideInVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt
import kotlinx.coroutines.delay

/**
 * Title page: Alkaline mark and four primary actions, staggered in on first appearance and
 * faded in smoothly when returning from a sub-page.
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun TitlePage(controller: MenuController) {
    val stagger = remember { controller.firstTitleEntrance() }
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Column(
            Modifier.width(340.dp),
            verticalArrangement = Arrangement.spacedBy(AlkalineSpacing.md),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Staggered(0, stagger) {
                val mark = DpSize(84.dp * AlkalineLogo.ASPECT, 84.dp)
                val shadow = rememberLogoShadow(mark, pad = 24.dp, blur = 10.dp, offsetY = 2.dp)
                Box(Modifier.padding(bottom = 32.dp).size(mark), contentAlignment = Alignment.Center) {
                    Image(
                        shadow,
                        contentDescription = null,
                        modifier = Modifier.requiredSize(mark.width + 48.dp, mark.height + 48.dp),
                    )
                    Icon(AlkalineLogo.Mark, "Alkaline", Modifier.size(mark), tint = MaterialTheme.colorScheme.onSurface)
                }
            }
            val heroHeight = 56.dp
            val utilityHeight = 48.dp
            Staggered(1, stagger) {
                HoverAction(AlkalineIcons.Play, "Singleplayer", heroHeight, morph = MenuPage.SINGLEPLAYER, prominent = true) {
                    controller.open(MenuPage.SINGLEPLAYER)
                }
            }
            Staggered(2, stagger) {
                HoverAction(AlkalineIcons.Globe, "Multiplayer", heroHeight, morph = MenuPage.MULTIPLAYER) {
                    controller.open(MenuPage.MULTIPLAYER)
                }
            }
            Spacer(Modifier.height(AlkalineSpacing.xs))
            Staggered(3, stagger) {
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(AlkalineSpacing.md),
                ) {
                    HoverAction(
                        AlkalineIcons.Tune, "Settings", utilityHeight,
                        modifier = Modifier.weight(1f), morph = MenuPage.SETTINGS,
                    ) { controller.open(MenuPage.SETTINGS) }
                    HoverAction(
                        AlkalineIcons.Power, "Quit", utilityHeight,
                        modifier = Modifier.weight(1f),
                    ) { controller.actions.quit() }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun Staggered(index: Int, animate: Boolean, content: @Composable () -> Unit) {
    if (!animate) {
        content()
        return
    }
    var visible by remember(index) { mutableStateOf(false) }
    LaunchedEffect(index) {
        if (index > 0) delay(index * 60L)
        visible = true
    }
    AnimatedVisibility(
        visible = visible,
        enter = fadeIn(MaterialTheme.motionScheme.defaultEffectsSpec()) +
            slideInVertically(MaterialTheme.motionScheme.defaultSpatialSpec()) { it / 3 },
    ) {
        FadingGlass { content() }
    }
}

/**
 * Tonal or prominent glass action button with hover highlight, M3E pressed shape morphing,
 * optional Liquid Glass motion, and container-transform [morph] registration.
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun HoverAction(
    icon: ImageVector?,
    label: String,
    height: Dp,
    modifier: Modifier = Modifier.fillMaxWidth(),
    morph: MenuPage? = null,
    prominent: Boolean = false,
    onClick: () -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val liquid = LocalLiquidGlass.current && LocalFrosted.current
    val (container, content) = hoverColors(hovered && !liquid, prominent = prominent)
    val state = if (morph != null) LocalMorph.current else null
    val flying = morph != null && state?.flying(morph) == true
    val motion = if (liquid) liquidMotion(interaction, hovered) else null
    FilledTonalButton(
        onClick = onClick,
        shapes = ButtonDefaults.shapesFor(height),
        contentPadding = ButtonDefaults.contentPaddingFor(height),
        interactionSource = interaction,
        border = if (liquid || prominent) null else BorderStroke(
            1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = if (LocalFrosted.current) 0.35f else 0.50f),
        ),
        colors = ButtonDefaults.filledTonalButtonColors(
            containerColor = if (liquid) Color.Transparent else container.value,
            contentColor = content.value,
        ),
        modifier = (if (morph == null || state == null) modifier else modifier.morphSource(state, morph, container.value)
            .graphicsLayer { alpha = if (state.flying(morph)) 0f else 1f })
            .height(height)
            .then(if (motion != null) motion.tracking else Modifier)
            .glass(
                height / 2, enabled = !flying, tint = if (liquid) container.value.toArgb() else 0,
                motion = motion?.glass,
            ),
    ) {
        Row(
            if (morph == null) Modifier else Modifier.morphContent(state, morph),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (icon != null) {
                Icon(icon, null, Modifier.size(ButtonDefaults.iconSizeFor(height)))
                Spacer(Modifier.width(ButtonDefaults.iconSpacingFor(height)))
            }
            Text(label, style = ButtonDefaults.textStyleFor(height))
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun BackHeader(controller: MenuController, title: String) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(AlkalineSpacing.md)) {
        FilledTonalIconButton(
            onClick = { controller.back() },
            shapes = IconButtonDefaults.shapes(),
            modifier = Modifier.size(AlkalineSpacing.touchTarget),
        ) {
            Icon(AlkalineIcons.Back, "Back", Modifier.size(20.dp))
        }
        Text(title, style = MaterialTheme.typography.headlineMediumEmphasized)
    }
}

/** Panel wrapping [GlassPanel] with optional container-transform [morph] hooks. */
@Composable
internal fun Panel(
    modifier: Modifier = Modifier,
    morph: MenuPage? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    val state = if (morph != null) LocalMorph.current else null
    val flying = morph != null && state?.flying(morph) == true
    GlassPanel(
        modifier = if (morph == null) modifier else modifier.morphTarget(state, morph),
        flying = flying,
        contentModifier = if (morph == null) Modifier else Modifier.morphContent(state, morph),
        content = content,
    )
}

private object LogoShadowCache {
    @Volatile
    var cachedKey: Long = 0L

    @Volatile
    var cachedBitmap: ImageBitmap? = null

    @Synchronized
    fun getOrRender(markW: Int, markH: Int, pad: Int, blurPx: Float, offsetY: Float): ImageBitmap {
        val sigmaBits = java.lang.Float.floatToRawIntBits(blurPx)
        val key = (markW.toLong() shl 48) xor (markH.toLong() shl 32) xor (pad.toLong() shl 16) xor sigmaBits.toLong()
        cachedBitmap?.let { if (cachedKey == key) return it }
        val totalW = (markW + pad * 2).coerceAtLeast(1)
        val totalH = (markH + pad * 2).coerceAtLeast(1)
        val sigma = if (blurPx > 0f) blurPx * 0.57735f + 0.5f else 0f
        val bitmap = org.jetbrains.skia.Surface.makeRasterN32Premul(totalW, totalH).use { surface ->
            org.jetbrains.skia.PathBuilder().use { builder ->
                for (contour in AlkalineLogo.contours) {
                    builder.moveTo(pad + contour[0] * markW, pad + offsetY + contour[1] * markH)
                    var i = 2
                    while (i + 1 < contour.size) {
                        builder.lineTo(pad + contour[i] * markW, pad + offsetY + contour[i + 1] * markH)
                        i += 2
                    }
                    builder.closePath()
                }
                builder.detach().use { path ->
                    org.jetbrains.skia.ImageFilter.makeBlur(sigma, sigma, org.jetbrains.skia.FilterTileMode.DECAL).use { blurFilter ->
                        org.jetbrains.skia.Paint().use { paint ->
                            paint.color = Color.Black.copy(alpha = 0.3f).toArgb()
                            paint.isAntiAlias = true
                            paint.imageFilter = blurFilter
                            surface.canvas.drawPath(path, paint)
                        }
                    }
                }
            }
            surface.makeImageSnapshot().use { it.toComposeImageBitmap() }
        }
        cachedKey = key
        cachedBitmap = bitmap
        return bitmap
    }
}

@Composable
private fun rememberLogoShadow(mark: DpSize, pad: Dp, blur: Dp, offsetY: Dp): ImageBitmap {
    val density = LocalDensity.current
    val markW = with(density) { mark.width.toPx().roundToInt() }
    val markH = with(density) { mark.height.toPx().roundToInt() }
    val padPx = with(density) { pad.toPx().roundToInt() }
    val blurPx = with(density) { blur.toPx() }
    val offsetYPx = with(density) { offsetY.toPx() }
    return remember(markW, markH, padPx, blurPx, offsetYPx) {
        LogoShadowCache.getOrRender(markW, markH, padPx, blurPx, offsetYPx)
    }
}
