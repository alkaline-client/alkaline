package alkaline.ui.hud

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import java.util.Random
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.roundToInt

private enum class ArmorFill { FULL, HALF, EMPTY }

/**
 * Abstracts the texture source for vanilla status bars so 1.8.9's icons.png atlas and 26.3+'s split
 * HUD sprites share one single layout, RNG shake, and wave calculation.
 */
private interface StatusSpriteDrawer {
    fun DrawScope.armor(fill: ArmorFill, at: Offset, unit: Float)
    fun DrawScope.heartContainer(at: Offset, unit: Float)
    fun DrawScope.absorptionHeart(half: Boolean, at: Offset, unit: Float)
    fun DrawScope.healthHeart(half: Boolean, at: Offset, unit: Float)
    fun DrawScope.foodEmpty(at: Offset, unit: Float)
    fun DrawScope.food(half: Boolean, at: Offset, unit: Float)
    fun DrawScope.air(popping: Boolean, at: Offset, unit: Float)
    fun DrawScope.xpBar(experience: Float, at: Offset, unit: Float)
}

private class LegacyAtlasDrawer(
    private val icons: ImageBitmap,
    private val stats: HudVitals,
    private val hurt: Boolean,
) : StatusSpriteDrawer {
    private val heartStyle = 16 + when (stats.heartEffect) { 1 -> 36; 2 -> 72; else -> 0 }
    private val foodStyle = if (stats.hungerEffect) 52 else 16

    override fun DrawScope.armor(fill: ArmorFill, at: Offset, unit: Float) {
        val u = when (fill) {
            ArmorFill.FULL -> 34
            ArmorFill.HALF -> 25
            ArmorFill.EMPTY -> 16
        }
        sprite(icons, u, 9, 9, 9, at, unit)
    }

    override fun DrawScope.heartContainer(at: Offset, unit: Float) {
        sprite(icons, if (hurt) 25 else 16, 0, 9, 9, at, unit)
    }

    override fun DrawScope.absorptionHeart(half: Boolean, at: Offset, unit: Float) {
        sprite(icons, heartStyle + if (half) 153 else 144, 0, 9, 9, at, unit)
    }

    override fun DrawScope.healthHeart(half: Boolean, at: Offset, unit: Float) {
        sprite(icons, heartStyle + if (half) 45 else 36, 0, 9, 9, at, unit)
    }

    override fun DrawScope.foodEmpty(at: Offset, unit: Float) {
        sprite(icons, if (stats.hungerEffect) 133 else 16, 27, 9, 9, at, unit)
    }

    override fun DrawScope.food(half: Boolean, at: Offset, unit: Float) {
        sprite(icons, foodStyle + if (half) 45 else 36, 27, 9, 9, at, unit)
    }

    override fun DrawScope.air(popping: Boolean, at: Offset, unit: Float) {
        sprite(icons, if (popping) 25 else 16, 18, 9, 9, at, unit)
    }

    override fun DrawScope.xpBar(experience: Float, at: Offset, unit: Float) {
        sprite(icons, 0, 64, 182, 5, at, unit)
        val filled = (experience * 183f).toInt()
        if (filled > 0) sprite(icons, 0, 69, filled, 5, at, unit)
    }
}

private object ModernHudPaths {
    const val CONTAINER = "gui/sprites/hud/heart/container"
    const val CONTAINER_BLINK = "gui/sprites/hud/heart/container_blinking"
    const val CONTAINER_HARDCORE = "gui/sprites/hud/heart/container_hardcore"
    const val CONTAINER_HARDCORE_BLINK = "gui/sprites/hud/heart/container_hardcore_blinking"
    const val FOOD_EMPTY = "gui/sprites/hud/food_empty"
    const val FOOD_EMPTY_HUNGER = "gui/sprites/hud/food_empty_hunger"
    const val FOOD_FULL = "gui/sprites/hud/food_full"
    const val FOOD_FULL_HUNGER = "gui/sprites/hud/food_full_hunger"
    const val FOOD_HALF = "gui/sprites/hud/food_half"
    const val FOOD_HALF_HUNGER = "gui/sprites/hud/food_half_hunger"
    const val AIR = "gui/sprites/hud/air"
    const val AIR_BURSTING = "gui/sprites/hud/air_bursting"
    const val ARMOR_FULL = "gui/sprites/hud/armor_full"
    const val ARMOR_HALF = "gui/sprites/hud/armor_half"
    const val ARMOR_EMPTY = "gui/sprites/hud/armor_empty"
    const val XP_BG = "gui/sprites/hud/experience_bar_background"
    const val XP_PROGRESS = "gui/sprites/hud/experience_bar_progress"

    // Index: ((kind * 2 + hardcore) * 2 + half) * 2 + blink, where kind 0=normal,1=frozen,2=poisoned,3=withered,4=absorbing
    private val HEARTS: Array<String> = Array(40) { idx ->
        val blink = (idx and 1) != 0
        val half = ((idx shr 1) and 1) != 0
        val hardcore = ((idx shr 2) and 1) != 0
        val kind = when (idx shr 3) {
            1 -> "frozen_"
            2 -> "poisoned_"
            3 -> "withered_"
            4 -> "absorbing_"
            else -> ""
        }
        val mode = if (hardcore) "hardcore_" else ""
        val size = if (half) "half" else "full"
        val suffix = if (blink) "_blinking" else ""
        "gui/sprites/hud/heart/$kind$mode$size$suffix"
    }

    fun heart(kindIndex: Int, hardcore: Boolean, half: Boolean, hurt: Boolean): String =
        HEARTS[(((kindIndex * 2 + if (hardcore) 1 else 0) * 2 + if (half) 1 else 0) * 2 + if (hurt) 1 else 0)]
}

private class ModernSpriteDrawer(
    private val sprites: HudSprites,
    stats: HudVitals,
    private val hurt: Boolean,
) : StatusSpriteDrawer {
    private val container = sprites.texture(
        when {
            stats.hardcore && hurt -> ModernHudPaths.CONTAINER_HARDCORE_BLINK
            stats.hardcore -> ModernHudPaths.CONTAINER_HARDCORE
            hurt -> ModernHudPaths.CONTAINER_BLINK
            else -> ModernHudPaths.CONTAINER
        },
    )
    private val baseHeartKind = when {
        stats.freezing >= 1f -> 1
        stats.heartEffect == 1 -> 2
        stats.heartEffect == 2 -> 3
        else -> 0
    }
    private val emptyFood = sprites.texture(if (stats.hungerEffect) ModernHudPaths.FOOD_EMPTY_HUNGER else ModernHudPaths.FOOD_EMPTY)
    private val fullFood = sprites.texture(if (stats.hungerEffect) ModernHudPaths.FOOD_FULL_HUNGER else ModernHudPaths.FOOD_FULL)
    private val halfFood = sprites.texture(if (stats.hungerEffect) ModernHudPaths.FOOD_HALF_HUNGER else ModernHudPaths.FOOD_HALF)
    private val airBubble = sprites.texture(ModernHudPaths.AIR)
    private val airBursting = sprites.texture(ModernHudPaths.AIR_BURSTING)
    private val armorFull = sprites.texture(ModernHudPaths.ARMOR_FULL)
    private val armorHalf = sprites.texture(ModernHudPaths.ARMOR_HALF)
    private val armorEmpty = sprites.texture(ModernHudPaths.ARMOR_EMPTY)
    private val xpBg = sprites.texture(ModernHudPaths.XP_BG)
    private val xpProgress = sprites.texture(ModernHudPaths.XP_PROGRESS)
    private val absorbingFull = sprites.texture(ModernHudPaths.heart(4, stats.hardcore, false, hurt))
    private val absorbingHalf = sprites.texture(ModernHudPaths.heart(4, stats.hardcore, true, hurt))
    private val healthFull = sprites.texture(ModernHudPaths.heart(baseHeartKind, stats.hardcore, false, hurt))
    private val healthHalf = sprites.texture(ModernHudPaths.heart(baseHeartKind, stats.hardcore, true, hurt))

    override fun DrawScope.armor(fill: ArmorFill, at: Offset, unit: Float) {
        val icon = when (fill) {
            ArmorFill.FULL -> armorFull
            ArmorFill.HALF -> armorHalf
            ArmorFill.EMPTY -> armorEmpty
        }
        modernSprite(icon, 9f, 9f, at, unit)
    }

    override fun DrawScope.heartContainer(at: Offset, unit: Float) {
        modernSprite(container, 9f, 9f, at, unit)
    }

    override fun DrawScope.absorptionHeart(half: Boolean, at: Offset, unit: Float) {
        modernSprite(if (half) absorbingHalf else absorbingFull, 9f, 9f, at, unit)
    }

    override fun DrawScope.healthHeart(half: Boolean, at: Offset, unit: Float) {
        modernSprite(if (half) healthHalf else healthFull, 9f, 9f, at, unit)
    }

    override fun DrawScope.foodEmpty(at: Offset, unit: Float) {
        modernSprite(emptyFood, 9f, 9f, at, unit)
    }

    override fun DrawScope.food(half: Boolean, at: Offset, unit: Float) {
        modernSprite(if (half) halfFood else fullFood, 9f, 9f, at, unit)
    }

    override fun DrawScope.air(popping: Boolean, at: Offset, unit: Float) {
        modernSprite(if (popping) airBursting else airBubble, 9f, 9f, at, unit)
    }

    override fun DrawScope.xpBar(experience: Float, at: Offset, unit: Float) {
        modernSprite(xpBg, 182f, 5f, at, unit)
        val filled = (experience * 183f).toInt().coerceAtMost(182)
        if (filled > 0) {
            modernSprite(xpProgress, 182f, 5f, at, unit, clipX = filled / 182f)
        }
    }
}

private fun DrawScope.modernSprite(
    image: ImageBitmap?,
    logicalWidth: Float,
    logicalHeight: Float,
    at: Offset,
    scale: Float,
    clipX: Float = 1f,
) {
    if (image == null || clipX <= 0f) return
    val srcWidth = (image.width * clipX).roundToInt().coerceIn(1, image.width)
    val dstWidth = (logicalWidth * clipX * scale).roundToInt().coerceAtLeast(1)
    val dstHeight = (logicalHeight * scale).roundToInt().coerceAtLeast(1)
    drawImage(
        image,
        IntOffset.Zero,
        IntSize(srcWidth, image.height),
        IntOffset(at.x.roundToInt(), at.y.roundToInt()),
        IntSize(dstWidth, dstHeight),
        filterQuality = FilterQuality.None,
    )
}

/** Vanilla status bars (GuiIngame.renderPlayerStats) using legacy icons.png or modern 26.3+ HUD sprites. */
@Composable
internal fun Status(frame: HudFrame, preview: Boolean) {
    Status(
        HudVitals(
            frame.health, frame.maxHealth, frame.hardcore, frame.hurtTicks, frame.food, frame.saturation,
            frame.absorption, frame.heartEffect, frame.hungerEffect, frame.regeneration, frame.riding,
            frame.armor, frame.air, frame.experience, frame.level, frame.gameMode, frame.freezing, frame.tick,
        ),
        preview,
    )
}

@Composable
internal fun Status(vitals: HudVitals, preview: Boolean) {
    val stats = if (preview && vitals.health <= 0f) {
        val sample = HudFrame.SAMPLE
        HudVitals(
            sample.health, sample.maxHealth, sample.hardcore, sample.hurtTicks, sample.food, sample.saturation,
            sample.absorption, sample.heartEffect, sample.hungerEffect, sample.regeneration, sample.riding,
            sample.armor, sample.air, sample.experience, sample.level, sample.gameMode, sample.freezing, sample.tick,
        )
    } else vitals
    val sprites = LocalHudSprites.current
    val icons = sprites?.texture("gui/icons")
    val hasModernSprites = icons == null && sprites != null &&
        sprites.texture("gui/sprites/hud/heart/container") != null &&
        sprites.texture("gui/sprites/hud/food_empty") != null
    val hasSprites = icons != null || hasModernSprites
    val creative = stats.gameMode == 1 || stats.gameMode == 3
    if (creative && !preview) return
    val scheme = MaterialTheme.colorScheme
    // GuiIngame.renderPlayerStats: rows of ten hearts squeezed closer (down to 3 px apart) as rows increase.
    val rows = ceil((stats.maxHealth + stats.absorption) / 2f / 10f).toInt().coerceAtLeast(1)
    val spacing = max(10 - (rows - 2), 3)
    val extra = (rows - 1) * spacing
    val heartRandom = remember { java.util.Random() }
    Box(Modifier.size(Px * 182, Px * (26 + extra))) {
        if (hasSprites) {
            Canvas(Modifier.size(Px * 182, Px * (26 + extra))) {
                val unit = size.width / 182f
                val hurt = stats.hurtTicks > 0 && stats.tick / 3 % 2 == 1L
                val health = ceil(stats.health).toInt().coerceAtLeast(0)
                val base = 10f + extra
                heartRandom.setSeed(stats.tick * 312871L)
                val random = heartRandom
                val wave = if (stats.regeneration) (stats.tick % ceil(stats.maxHealth + 5f).toInt()).toInt() else -1
                val drawer: StatusSpriteDrawer = if (icons != null) {
                    LegacyAtlasDrawer(icons, stats, hurt)
                } else {
                    ModernSpriteDrawer(sprites, stats, hurt)
                }
                with(drawer) {
                    if (stats.armor > 0) {
                        for (index in 0 until 10) {
                            val fill = when {
                                index * 2 + 1 < stats.armor -> ArmorFill.FULL
                                index * 2 + 1 == stats.armor -> ArmorFill.HALF
                                else -> ArmorFill.EMPTY
                            }
                            armor(fill, Offset(index * 8f * unit, (base - extra - 10f) * unit), unit)
                        }
                    }
                    var golden = stats.absorption
                    for (index in ceil((stats.maxHealth + stats.absorption) / 2f).toInt() - 1 downTo 0) {
                        val row = ceil((index + 1) / 10f).toInt() - 1
                        var y = base - row * spacing
                        if (health <= 4) y += random.nextInt(2)
                        if (index == wave) y -= 2f
                        val position = Offset(index % 10 * 8f * unit, y * unit)
                        heartContainer(position, unit)
                        if (golden > 0f) {
                            val half = golden == stats.absorption && stats.absorption % 2f == 1f
                            absorptionHeart(half, position, unit)
                            golden -= 2f
                        } else {
                            when {
                                index * 2 + 1 < health -> healthHeart(half = false, position, unit)
                                index * 2 + 1 == health -> healthHeart(half = true, position, unit)
                            }
                        }
                    }
                    if (!stats.riding) {
                        val food = stats.food.coerceIn(0, 20)
                        for (index in 0 until 10) {
                            var y = base
                            if (stats.saturation <= 0f && stats.tick % (food * 3 + 1) == 0L) y += random.nextInt(3) - 1
                            val position = Offset((182f - 9f - index * 8f) * unit, y * unit)
                            foodEmpty(position, unit)
                            when {
                                index * 2 + 1 < food -> food(half = false, position, unit)
                                index * 2 + 1 == food -> food(half = true, position, unit)
                            }
                        }
                    }
                    if (stats.air < 300) {
                        val full = ceil((stats.air - 2) * 10.0 / 300.0).toInt()
                        val popping = ceil(stats.air * 10.0 / 300.0).toInt() - full
                        for (index in 0 until full + popping) {
                            air(
                                popping = index >= full,
                                Offset((182f - 9f - index * 8f) * unit, (base - 10f) * unit),
                                unit,
                            )
                        }
                    }
                    xpBar(stats.experience.coerceIn(0f, 1f), Offset(0f, (21f + extra) * unit), unit)
                }
            }
        }
        if (stats.level > 0) {
            Text(
                stats.level.toString(),
                style = MaterialTheme.typography.labelLarge.copy(
                    fontWeight = FontWeight.Bold,
                    shadow = Shadow(Color.Black, Offset(1.5f, 1.5f), 1f),
                ),
                color = Color(HudTextColors.xpBar()),
                textAlign = TextAlign.Center,
                modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = Px * 4),
            )
        }
        if (!hasSprites) {
            Text(
                "${stats.health.roundToInt()} ♥   ${stats.food} 🍗",
                style = MaterialTheme.typography.labelLarge,
                color = scheme.onSurface,
                modifier = Modifier.align(Alignment.Center),
            )
        }
    }
}
