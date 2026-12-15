package alkaline.ui.foundation

import alkaline.ui.theme.AlkalineSpacing
import alkaline.ui.theme.tabular
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.ButtonGroup
import androidx.compose.material3.ButtonGroupDefaults
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.ToggleButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * Remembers the most recent non-null [value] so animated exit transitions (for example inside OverlayLayer)
 * keep rendering dialog content cleanly while fading out.
 */
@Composable
internal fun <T> rememberLastNonNull(value: T?): T? {
    var last by remember { mutableStateOf(value) }
    if (value != null) last = value
    return last
}

/** Pill-shaped input container with animated M3E focus and hover border rings. */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun PillInputSurface(
    interaction: MutableInteractionSource,
    fillColor: Color,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val focused by interaction.collectIsFocusedAsState()
    val hovered by interaction.collectIsHoveredAsState()
    val borderWidth by animateDpAsState(
        when {
            focused -> 2.dp
            hovered -> 1.dp
            else -> 0.dp
        },
        MaterialTheme.motionScheme.fastSpatialSpec(),
        label = "pill-border-width",
    )
    val borderColor by animateColorAsState(
        when {
            focused -> scheme.primary
            hovered -> scheme.outlineVariant
            else -> Color.Transparent
        },
        MaterialTheme.motionScheme.fastEffectsSpec(),
        label = "pill-border-color",
    )
    Surface(
        shape = CircleShape,
        color = fillColor,
        border = if (borderWidth > 0.dp) BorderStroke(borderWidth, borderColor) else null,
        modifier = modifier,
        content = content,
    )
}

/**
 * A single-line pill text field with leading icon, placeholder, and optional trailing slot.
 * Used for search inputs, server addresses, profile names, and music queries.
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun PillField(
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String,
    icon: ImageVector,
    modifier: Modifier = Modifier,
    onSubmit: () -> Unit = {},
    trailing: @Composable () -> Unit = {},
) {
    val scheme = MaterialTheme.colorScheme
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    val hovered by interaction.collectIsHoveredAsState()
    val fillColor by animateColorAsState(
        if (focused || hovered) scheme.surfaceContainerHighest.copy(alpha = backdropAlpha(0.84f))
        else scheme.surfaceContainerHigh.copy(alpha = backdropAlpha(0.70f)),
        MaterialTheme.motionScheme.fastEffectsSpec(),
        label = "pill-fill",
    )
    PillInputSurface(
        interaction = interaction,
        fillColor = fillColor,
        modifier = modifier.height(52.dp),
    ) {
        Row(Modifier.padding(start = 18.dp, end = AlkalineSpacing.sm), verticalAlignment = Alignment.CenterVertically) {
            Icon(
                icon, null, Modifier.size(20.dp),
                tint = if (focused) scheme.primary else scheme.onSurfaceVariant,
            )
            Spacer(Modifier.width(AlkalineSpacing.md))
            Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                if (value.isEmpty()) {
                    Text(placeholder, style = MaterialTheme.typography.bodyLarge, color = scheme.onSurfaceVariant)
                }
                BasicTextField(
                    value = value,
                    onValueChange = onValueChange,
                    interactionSource = interaction,
                    singleLine = true,
                    textStyle = MaterialTheme.typography.bodyLarge.copy(color = scheme.onSurface),
                    cursorBrush = SolidColor(scheme.primary),
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Go),
                    keyboardActions = KeyboardActions(onGo = { onSubmit() }),
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            trailing()
        }
    }
}

/**
 * M3E Expressive navigation rail destination: spring-tinted pill indicator, icon, title, and optional tabular badge.
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun ExpressiveRailItem(
    label: String,
    icon: ImageVector?,
    selected: Boolean,
    badgeCount: Int = 0,
    onClick: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val container by animateColorAsState(
        when {
            selected -> scheme.secondaryContainer
            hovered -> scheme.surfaceContainerHighest.copy(alpha = 0.55f)
            else -> Color.Transparent
        },
        MaterialTheme.motionScheme.fastEffectsSpec(),
        label = "rail-item-bg",
    )
    val content by animateColorAsState(
        if (selected) scheme.onSecondaryContainer else scheme.onSurfaceVariant,
        MaterialTheme.motionScheme.fastEffectsSpec(),
        label = "rail-item-fg",
    )
    Row(
        Modifier.fillMaxWidth().height(46.dp).clip(CircleShape).background(container)
            .clickable(interactionSource = interaction, indication = null, onClick = onClick)
            .semantics { role = Role.Tab }
            .padding(start = 14.dp, end = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (icon != null) {
            Icon(icon, null, Modifier.size(20.dp), tint = content)
            Spacer(Modifier.width(AlkalineSpacing.md))
        }
        Text(
            label,
            style = MaterialTheme.typography.labelLarge,
            color = content,
            fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        if (badgeCount > 0) {
            Box(
                Modifier.size(22.dp).background(scheme.primary, CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                Text(badgeCount.toString(), style = MaterialTheme.typography.labelSmall.tabular(), color = scheme.onPrimary)
            }
        }
    }
}

/** Connected M3E [ButtonGroup] of [ToggleButton]s with width-expanding interaction physics and overflow menu. */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun <T> SegmentedToggleGroup(
    options: List<Pair<T, String>>,
    selected: T,
    onSelect: (T) -> Unit,
    modifier: Modifier = Modifier,
) {
    ButtonGroup(
        overflowIndicator = { ButtonGroupDefaults.OverflowIndicator(it) },
        modifier = modifier,
        horizontalArrangement = Arrangement.spacedBy(ButtonGroupDefaults.ConnectedSpaceBetween),
    ) {
        for ((index, option) in options.withIndex()) {
            customItem(
                buttonGroupContent = {
                    val interaction = remember { MutableInteractionSource() }
                    ToggleButton(
                        checked = option.first == selected,
                        onCheckedChange = { if (it) onSelect(option.first) },
                        shapes = when (index) {
                            0 -> ButtonGroupDefaults.connectedLeadingButtonShapes()
                            options.lastIndex -> ButtonGroupDefaults.connectedTrailingButtonShapes()
                            else -> ButtonGroupDefaults.connectedMiddleButtonShapes()
                        },
                        interactionSource = interaction,
                        modifier = Modifier.animateWidth(interaction).semantics { role = Role.RadioButton },
                    ) {
                        Text(option.second, maxLines = 1)
                    }
                },
                menuContent = { state ->
                    DropdownMenuItem(
                        text = { Text(option.second) },
                        onClick = { onSelect(option.first); state.dismiss() },
                    )
                },
            )
        }
    }
}

/** Opaque M3E elevated card surface for modal prompts and editors over a dimmed scrim. */
@Composable
internal fun ModalDialogSurface(
    width: Dp,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    Surface(
        shape = MaterialTheme.shapes.extraLarge,
        color = scheme.surfaceContainerHigh,
        contentColor = scheme.onSurface,
        border = BorderStroke(1.dp, scheme.outlineVariant.copy(alpha = 0.40f)),
        tonalElevation = 6.dp,
        shadowElevation = 8.dp,
        modifier = modifier.width(width),
        content = content,
    )
}

/** Centered M3E modal dialog with title, body slot, and end-aligned action row. */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun AlertModalDialog(
    title: String,
    width: Dp,
    actions: @Composable RowScope.() -> Unit,
    body: @Composable ColumnScope.() -> Unit,
) {
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        ModalDialogSurface(width) {
            Column(Modifier.padding(24.dp)) {
                Text(title, style = MaterialTheme.typography.titleLargeEmphasized)
                Spacer(Modifier.padding(top = AlkalineSpacing.sm))
                body()
                Row(
                    Modifier.fillMaxWidth().padding(top = 20.dp),
                    horizontalArrangement = Arrangement.spacedBy(AlkalineSpacing.sm, Alignment.End),
                    content = actions,
                )
            }
        }
    }
}

/** Centered empty-list or unavailable-section placeholder with icon, title, detail text, and optional actions. */
@Composable
internal fun EmptyState(
    icon: ImageVector,
    title: String,
    body: String,
    modifier: Modifier = Modifier.fillMaxSize(),
    iconSize: Dp = 40.dp,
    iconSpacing: Dp = AlkalineSpacing.md,
    bodySpacing: Dp = 0.dp,
    bodyStyle: TextStyle = MaterialTheme.typography.bodySmall,
    bodyMaxWidth: Dp = Dp.Unspecified,
    action: @Composable () -> Unit = {},
) {
    Column(
        modifier,
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Icon(icon, null, Modifier.size(iconSize), tint = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.height(iconSpacing))
        Text(title, style = MaterialTheme.typography.titleMedium)
        if (bodySpacing > 0.dp) Spacer(Modifier.height(bodySpacing))
        val textModifier = if (bodyMaxWidth != Dp.Unspecified) Modifier.widthIn(max = bodyMaxWidth) else Modifier
        Text(body, style = bodyStyle, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = textModifier)
        action()
    }
}

/** Hover tooltip card for inventory items and interactive chat links. */
@Composable
internal fun Tooltip(lines: List<String>, modifier: Modifier) {
    val base = MaterialTheme.colorScheme.onSurface
    Surface(
        shape = MaterialTheme.shapes.small,
        color = MaterialTheme.colorScheme.surfaceContainerHighest.copy(alpha = 0.94f),
        modifier = modifier.widthIn(max = 320.dp),
    ) {
        Column(Modifier.padding(horizontal = 10.dp, vertical = 6.dp)) {
            for ((index, line) in lines.withIndex()) {
                Text(
                    remember(line, base) { parseLegacyText(line, base) },
                    style = if (index == 0) MaterialTheme.typography.labelLarge else MaterialTheme.typography.bodySmall,
                )
            }
        }
    }
}

/** Formats an epoch timestamp as "Just now", "5 minutes ago", "Yesterday", "12 days ago", or a date. */
internal fun relativeTime(millis: Long, now: Long = System.currentTimeMillis()): String {
    if (millis <= 0L) return "Never played"
    val minutes = (now - millis) / 60_000L
    return when {
        minutes < 1 -> "Just now"
        minutes < 60 -> "$minutes minute${if (minutes == 1L) "" else "s"} ago"
        minutes < 60 * 24 -> (minutes / 60).let { "$it hour${if (it == 1L) "" else "s"} ago" }
        minutes < 60 * 48 -> "Yesterday"
        minutes < 60 * 24 * 60 -> "${minutes / (60 * 24)} days ago"
        else -> DateTimeFormatter.ofPattern("d MMM yyyy")
            .format(Instant.ofEpochMilli(millis).atZone(ZoneId.systemDefault()))
    }
}
