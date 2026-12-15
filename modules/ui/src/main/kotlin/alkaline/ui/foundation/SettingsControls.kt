package alkaline.ui.foundation

import alkaline.client.hardware.HardwareProfile
import alkaline.client.modules.Modules
import alkaline.client.settings.ClientSettings
import alkaline.client.settings.GuiScale
import alkaline.config.ConfigSnapshot
import alkaline.config.ConfigStore
import alkaline.config.Setting
import alkaline.ui.theme.AlkalineIcons
import alkaline.ui.theme.AlkalineMotion
import alkaline.ui.theme.AlkalineSpacing
import alkaline.ui.theme.segmentedCardShape
import alkaline.ui.theme.tabular
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.CornerBasedShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import java.util.Locale
import kotlin.math.roundToInt

/** Refresh rate of the display the game is on, in whole Hz (0 when unknown), for the HUD rate label. */
internal val LocalDisplayRate = compositionLocalOf { 0 }

/** Per-setting numeric presentation: slider increment, whether drag applies on release, and display text. */
internal data class IntSettingPresentation(
    val step: Int = 1,
    val deferUntilRelease: Boolean = false,
    val format: (value: Int, density: Float, displayRate: Int) -> String = { value, _, _ -> value.toString() },
)

internal data class FloatSettingPresentation(
    val step: Float = 0.05f,
    val format: (Float) -> String = { String.format(Locale.ROOT, "%.2f", it) },
)

/**
 * Extensible table mapping settings to slider steps, deferred-apply behavior, and formatted value labels.
 * Keeps schema-driven UI controls decoupled from specific client or module setting constants.
 */
internal class SettingPresentation(
    private val ints: Map<Setting.IntSetting, IntSettingPresentation>,
    private val floats: Map<Setting.FloatSetting, FloatSettingPresentation>,
    private val enumNames: Map<Enum<*>, String> = emptyMap(),
) {
    fun intSpec(setting: Setting.IntSetting): IntSettingPresentation = ints[setting] ?: DefaultIntSpec
    fun floatSpec(setting: Setting.FloatSetting): FloatSettingPresentation = floats[setting] ?: DefaultFloatSpec

    fun enumLabel(value: Enum<*>): String = enumNames[value]
        ?: value.name.lowercase(Locale.ROOT).split('_').joinToString(" ") { word ->
            word.replaceFirstChar { it.titlecase(Locale.ROOT) }
        }

    companion object {
        private val DefaultIntSpec = IntSettingPresentation()
        private val DefaultFloatSpec = FloatSettingPresentation()
    }
}

/** Built-in formatting rules for Alkaline's client and module settings. */
internal val DefaultSettingPresentation = SettingPresentation(
    ints = mapOf(
        ClientSettings.VIDEO_FRAME_LIMIT to IntSettingPresentation(
            step = 10,
            format = { v, _, _ -> if (v >= ClientSettings.FRAME_LIMIT_UNLIMITED) "Unlimited" else "$v fps" },
        ),
        ClientSettings.WORLD_RENDER_DISTANCE to IntSettingPresentation(
            format = { v, _, _ -> "$v chunks" },
        ),
        ClientSettings.HUD_RATE to IntSettingPresentation(
            step = 10,
            format = { v, _, hz ->
                if (v == ClientSettings.HUD_RATE_DISPLAY) {
                    if (hz > 0) "Refresh rate · $hz Hz" else "Refresh rate"
                } else {
                    "$v fps"
                }
            },
        ),
        ClientSettings.GUI_SCALE to IntSettingPresentation(
            // GUI scale re-lays out the whole interface, so apply on release instead of mid-drag.
            deferUntilRelease = true,
            format = { step, density, _ -> guiScaleLabel(step, density) },
        ),
        Modules.CHAT_FADE_SECONDS to IntSettingPresentation(format = { v, _, _ -> "$v s" }),
        Modules.CHAT_LINES to IntSettingPresentation(format = { v, _, _ -> "$v lines" }),
    ),
    floats = buildMap {
        put(ClientSettings.WORLD_FOV, FloatSettingPresentation(
            step = 1f,
            format = { v ->
                when (v.roundToInt()) {
                    70 -> "Normal"
                    110 -> "Quake Pro"
                    else -> v.roundToInt().toString()
                }
            },
        ))
        put(ClientSettings.WORLD_BRIGHTNESS, FloatSettingPresentation(
            step = 0.01f,
            format = { v ->
                when (v) {
                    0f -> "Moody"
                    1f -> "Bright"
                    else -> "+${(v * 100f).toInt()}%"
                }
            },
        ))
        put(ClientSettings.PANORAMA_SPEED, FloatSettingPresentation(
            format = { v -> String.format(Locale.ROOT, "%.2f×", v) },
        ))
        put(ClientSettings.WORLD_CLOUD_HEIGHT, FloatSettingPresentation(
            format = { v -> "y = ${128 + (v * 128f).roundToInt()}" },
        ))
        put(Modules.ZOOM_FACTOR, FloatSettingPresentation(
            step = 0.5f,
            format = { v -> String.format(Locale.ROOT, "%.1f×", v) },
        ))
        put(ClientSettings.MOUSE_SENSITIVITY, FloatSettingPresentation(
            step = 0.005f,
            format = { v ->
                // Vanilla's scale: 0.5 reads as 100%.
                when (v) {
                    0f -> "*yawn*"
                    1f -> "HYPERSPEED!!!"
                    else -> "${(v * 200f).toInt()}%"
                }
            },
        ))
        val volumeSpec = FloatSettingPresentation(
            format = { v -> if (v <= 0f) "Off" else formatPercent(v) },
        )
        for (volume in ClientSettings.AUDIO_VOLUMES) {
            put(volume, volumeSpec)
        }
    },
    enumNames = mapOf(
        ClientSettings.WindowSystem.X11 to "X11",
        HardwareProfile.AUTO to "Auto",
        HardwareProfile.BALANCED to "Balanced",
        HardwareProfile.STRONG_CPU to "GPU-limited",
        HardwareProfile.STRONG_GPU to "CPU-limited",
        HardwareProfile.LOW_END to "Low-end",
    ),
)

internal val LocalSettingPresentation = staticCompositionLocalOf { DefaultSettingPresentation }

internal fun guiScaleLabel(step: Int, density: Float): String {
    val effective = (density * 100f).roundToInt()
    if (step == GuiScale.AUTO) return "Auto · $effective%"
    val requested = (GuiScale.requested(step) * 100f).roundToInt()
    return if (requested > effective) "$requested% → $effective%" else "$requested%"
}

/** Expressive segmented list shape: a large outer radius on the group and small radii between rows. */
internal fun segmentShape(index: Int, count: Int): CornerBasedShape =
    segmentedCardShape(index, count, outer = 22.dp)

/**
 * Schema-driven row rendering any [Setting] in [store] with reset button, optional restart badge,
 * inline color editor expansion, and keybinding capture support.
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun SettingRow(
    store: ConfigStore,
    snapshot: ConfigSnapshot,
    setting: Setting<*>,
    shape: Shape,
    expanded: Boolean,
    onToggleExpanded: () -> Unit,
    keyCapture: KeyCaptureHost? = null,
    launchSettings: ConfigSnapshot? = null,
    conflicted: Boolean = false,
    statusNote: String? = null,
    modifier: Modifier = Modifier,
) {
    val modified = snapshot.value(setting) != setting.defaultValue()
    val awaitingRestart = setting.restartRequired() &&
        launchSettings != null &&
        snapshot.value(setting) != launchSettings.value(setting)
    Surface(
        shape = shape,
        color = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = backdropAlpha(0.66f)),
        modifier = modifier.fillMaxWidth(),
    ) {
        Column {
            Row(
                Modifier.fillMaxWidth().padding(
                    start = 20.dp, end = AlkalineSpacing.sm,
                    top = AlkalineSpacing.md, bottom = AlkalineSpacing.md,
                ),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f).padding(end = AlkalineSpacing.lg)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(setting.title(), style = MaterialTheme.typography.titleSmall)
                        if (setting.restartRequired()) {
                            Spacer(Modifier.width(AlkalineSpacing.sm))
                            RestartChip(awaitingRestart)
                        }
                    }
                    if (setting.description().isNotEmpty()) {
                        Text(
                            setting.description(),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    if (!statusNote.isNullOrEmpty()) {
                        Text(
                            statusNote,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.padding(top = 2.dp),
                        )
                    }
                }
                if (setting is Setting.KeySetting && keyCapture != null) {
                    KeyBindingControl(keyCapture, store, snapshot.get(setting), setting, conflicted)
                } else {
                    SettingControl(store, snapshot, setting, expanded, onToggleExpanded)
                }
                IconButton(
                    onClick = { resetSetting(store, setting) },
                    enabled = modified,
                    shapes = IconButtonDefaults.shapes(),
                    modifier = Modifier.size(AlkalineSpacing.touchTarget),
                ) {
                    Icon(
                        AlkalineIcons.Reset,
                        "Reset ${setting.title()}",
                        Modifier.size(20.dp),
                        tint = if (modified) MaterialTheme.colorScheme.primary else Color.Transparent,
                    )
                }
            }
            if (setting is Setting.ColorSetting) {
                AnimatedVisibility(
                    visible = expanded,
                    enter = AlkalineMotion.expandVertically(),
                    exit = AlkalineMotion.shrinkVertically(),
                ) {
                    ColorEditor(snapshot.get(setting)) { store.update(setting, it) }
                }
            }
        }
    }
}

@Composable
private fun RestartChip(awaiting: Boolean) {
    val color = if (awaiting) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.outline
    Row(
        Modifier.border(1.dp, color, CircleShape).padding(horizontal = 8.dp, vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(AlkalineIcons.Restart, null, Modifier.size(12.dp), tint = color)
        Spacer(Modifier.width(4.dp))
        Text(
            if (awaiting) "Restart pending" else "Needs restart",
            style = MaterialTheme.typography.labelSmall,
            color = color,
        )
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun SettingControl(
    store: ConfigStore,
    snapshot: ConfigSnapshot,
    setting: Setting<*>,
    expanded: Boolean,
    onToggleExpanded: () -> Unit,
) {
    val presentation = LocalSettingPresentation.current
    when (setting) {
        is Setting.BooleanSetting -> Switch(
            checked = snapshot.get(setting),
            onCheckedChange = { store.update(setting, it) },
        )
        is Setting.IntSetting -> {
            val stored = snapshot.get(setting)
            val spec = presentation.intSpec(setting)
            val span = (setting.max() - setting.min()) / spec.step
            var dragging by remember(setting) { mutableStateOf<Int?>(null) }
            val value = dragging ?: stored
            val density = LocalDensity.current.density
            val displayRate = LocalDisplayRate.current
            NumericSlider(
                value = value.toFloat(),
                range = setting.min().toFloat()..setting.max().toFloat(),
                steps = if (span in 2..32) span - 1 else 0,
                label = spec.format(value, density, displayRate),
                onChange = {
                    val next = (setting.min() + ((it - setting.min()) / spec.step).roundToInt() * spec.step)
                        .coerceIn(setting.min(), setting.max())
                    if (spec.deferUntilRelease) dragging = next else store.update(setting, next)
                },
                onChangeFinished = {
                    dragging?.let { store.update(setting, it) }
                    dragging = null
                },
            )
        }
        is Setting.FloatSetting -> {
            val value = snapshot.get(setting)
            val spec = presentation.floatSpec(setting)
            NumericSlider(
                value = value,
                range = setting.min()..setting.max(),
                steps = 0,
                label = spec.format(value),
                onChange = {
                    store.update(setting, ((it / spec.step).roundToInt() * spec.step).coerceIn(setting.min(), setting.max()))
                },
            )
        }
        is Setting.EnumSetting<*> -> EnumControl(store, snapshot, setting, presentation)
        is Setting.ColorSetting -> {
            val argb = snapshot.get(setting)
            val rotation = animateFloatAsState(
                if (expanded) 180f else 0f,
                MaterialTheme.motionScheme.fastSpatialSpec(),
                label = "chevron",
            )
            Row(
                Modifier.height(AlkalineSpacing.touchTarget).clip(CircleShape)
                    .clickable(onClick = onToggleExpanded).padding(horizontal = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Swatch(argb, 28)
                Spacer(Modifier.width(10.dp))
                Text(String.format(Locale.ROOT, "#%08X", argb), style = MaterialTheme.typography.labelLarge.tabular())
                Icon(
                    AlkalineIcons.ChevronDown,
                    if (expanded) "Collapse" else "Edit color",
                    Modifier.size(20.dp).graphicsLayer { rotationZ = rotation.value },
                )
            }
        }
        is Setting.StringSetting -> TextControl(store, snapshot.get(setting), setting)
        is Setting.OptionSetting -> OptionControl(store, snapshot.get(setting), setting)
        is Setting.KeySetting -> Text(bindingLabel(snapshot.get(setting)), style = MaterialTheme.typography.labelLarge)
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun KeyBindingControl(
    keyCapture: KeyCaptureHost,
    store: ConfigStore,
    binding: String,
    setting: Setting.KeySetting,
    conflicted: Boolean,
) {
    val listening = keyCapture.capturingBinding == setting.id()
    val container by animateColorAsState(
        if (listening) MaterialTheme.colorScheme.primaryContainer else Color.Transparent,
        MaterialTheme.motionScheme.fastEffectsSpec(),
        label = "binding-bg",
    )
    OutlinedButton(
        onClick = { if (listening) keyCapture.finishCapture(null) else keyCapture.startCapture(store, setting) },
        shapes = ButtonDefaults.shapes(),
        colors = ButtonDefaults.outlinedButtonColors(containerColor = container),
        modifier = Modifier.widthIn(min = 152.dp).height(AlkalineSpacing.touchTarget),
    ) {
        Text(
            if (listening) "Press a key…" else bindingLabel(binding),
            style = MaterialTheme.typography.labelLarge,
            color = when {
                listening -> MaterialTheme.colorScheme.onPrimaryContainer
                conflicted -> MaterialTheme.colorScheme.error
                binding == Setting.KeySetting.NONE -> MaterialTheme.colorScheme.onSurfaceVariant
                else -> MaterialTheme.colorScheme.onSurface
            },
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/** Human-readable key or mouse button label ("W", "Left Shift", "Right button", or "Not bound"). */
internal fun bindingLabel(binding: String): String = when {
    binding == Setting.KeySetting.NONE -> "Not bound"
    binding.startsWith("key:") -> binding.substring(4)
    else -> when (binding.substring(6)) {
        "left" -> "Left button"
        "right" -> "Right button"
        "middle" -> "Middle button"
        "x1" -> "Mouse 4"
        "x2" -> "Mouse 5"
        else -> binding
    }
}

@Composable
private fun NumericSlider(
    value: Float,
    range: ClosedFloatingPointRange<Float>,
    steps: Int,
    label: String,
    onChange: (Float) -> Unit,
    onChangeFinished: (() -> Unit)? = null,
) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Slider(
            value = value, onValueChange = onChange, valueRange = range, steps = steps,
            onValueChangeFinished = onChangeFinished, modifier = Modifier.width(220.dp),
        )
        Text(
            label, style = MaterialTheme.typography.labelLarge.tabular(),
            modifier = Modifier.width(118.dp).padding(start = AlkalineSpacing.md), maxLines = 1,
        )
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun <E : Enum<E>> EnumControl(
    store: ConfigStore,
    snapshot: ConfigSnapshot,
    setting: Setting.EnumSetting<E>,
    presentation: SettingPresentation,
) {
    val selected = snapshot.get(setting)
    val options = remember(setting, presentation) { setting.values().map { it to presentation.enumLabel(it) } }
    if (options.size <= 4) {
        SegmentedToggleGroup(options, selected, onSelect = { store.update(setting, it) })
        return
    }
    var open by remember(setting) { mutableStateOf(false) }
    val selectedLabel = presentation.enumLabel(selected)
    Box {
        OutlinedButton(onClick = { open = true }, shapes = ButtonDefaults.shapes(), modifier = Modifier.widthIn(min = 152.dp)) {
            Text(selectedLabel, style = MaterialTheme.typography.labelLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Spacer(Modifier.width(AlkalineSpacing.xs))
            Icon(AlkalineIcons.ChevronDown, null, Modifier.size(18.dp))
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            for ((value, label) in options) {
                DropdownMenuItem(
                    text = { Text(label) },
                    onClick = {
                        store.update(setting, value)
                        open = false
                    },
                )
            }
        }
    }
}

/** Fixed list of named options: connected toggle buttons for up to 4 choices, a dropdown menu for more. */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun OptionControl(store: ConfigStore, selected: String, setting: Setting.OptionSetting) {
    val options = setting.options()
    if (options.size <= 4) {
        val pairs = remember(options) { options.map { it to it } }
        SegmentedToggleGroup(pairs, selected, onSelect = { store.update(setting, it) })
        return
    }
    var open by remember(setting) { mutableStateOf(false) }
    Box {
        OutlinedButton(onClick = { open = true }, shapes = ButtonDefaults.shapes(), modifier = Modifier.widthIn(min = 152.dp)) {
            Text(selected, style = MaterialTheme.typography.labelLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Spacer(Modifier.width(AlkalineSpacing.xs))
            Icon(AlkalineIcons.ChevronDown, null, Modifier.size(18.dp))
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            for (option in options) {
                DropdownMenuItem(
                    text = { Text(option) },
                    onClick = {
                        store.update(setting, option)
                        open = false
                    },
                )
            }
        }
    }
}

/** Single-line text setting saved as it is typed, with M3E hover and focus border rings. */
@Composable
private fun TextControl(store: ConfigStore, value: String, setting: Setting.StringSetting) {
    val scheme = MaterialTheme.colorScheme
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    val hovered by interaction.collectIsHoveredAsState()
    val fillColor = scheme.surfaceContainerHighest.copy(alpha = if (focused || hovered) 0.85f else 0.7f)
    PillInputSurface(
        interaction = interaction,
        fillColor = fillColor,
        modifier = Modifier.width(220.dp).height(AlkalineSpacing.touchTarget),
    ) {
        Box(Modifier.padding(horizontal = AlkalineSpacing.lg), contentAlignment = Alignment.CenterStart) {
            BasicTextField(
                value = value,
                onValueChange = { if (it.length <= setting.maxLength() && '\n' !in it) store.update(setting, it) },
                interactionSource = interaction,
                singleLine = true,
                textStyle = MaterialTheme.typography.bodyMedium.copy(color = scheme.onSurface),
                cursorBrush = SolidColor(scheme.primary),
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}
