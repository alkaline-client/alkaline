package alkaline.ui.hud

import alkaline.renderer.vulkan.ui.LocalGlassFade
import alkaline.ui.foundation.Tooltip
import alkaline.ui.foundation.rememberCombinedGlassFade
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.isShiftPressed
import androidx.compose.ui.input.pointer.onPointerEvent
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.OffsetMapping
import androidx.compose.ui.text.input.TransformedText
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.isSpecified
import kotlin.math.roundToInt

internal val ChatWidth = 420.dp
internal val ChatShape = RoundedCornerShape(16.dp)
private val ChatPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp)
private val ChatScrim = Color.Black.copy(alpha = 0.42f)

/** Remaining characters are shown once a line gets this close to [ChatInput.MAX_LENGTH], where vanilla cuts silently. */
private const val COUNT_FROM = 20

/** The part of a chat line under the pointer, and where the pointer is (root coordinates). */
private class ChatHover {
    var serial by mutableStateOf(-1L)
    var action by mutableStateOf<HudChatAction?>(null)
    var at by mutableStateOf(Offset.Zero)

    fun clear(owner: Long) {
        if (serial == owner) {
            serial = -1L
            action = null
        }
    }
}

/**
 * The chat element while the chat is open: one frosted surface holding the whole scrollback (GuiNewChat keeps 100
 * messages), newest at the bottom, and under it the line being typed. Parts of messages the server made clickable
 * underline under the pointer and show their hover text; Tab's candidates sit above the field, and a clicked link
 * asks before it opens.
 */
@Composable
internal fun ChatBox(slice: HudChatSlice, chat: ChatInput) {
    val density = LocalDensity.current
    val style = MaterialTheme.typography.bodyMedium.copy(shadow = TextShadow, color = Color.White)
    // One message row: the text's line and the gap to the next row.
    val row = with(density) {
        (if (style.lineHeight.isSpecified) style.lineHeight.toDp() else style.fontSize.toDp() * 1.4f) + 2.dp
    }
    val scrollback = rememberLazyListState()
    DisposableEffect(chat, scrollback) {
        // The list is reversed: its later items are the older messages.
        chat.scroller = { lines -> scrollback.dispatchRawDelta(lines * with(density) { row.toPx() }) }
        onDispose { chat.scroller = null }
    }
    // Items are keyed by arrival, so a reader scrolled up stays on what they read; at the bottom, follow new lines.
    LaunchedEffect(slice.chat.firstOrNull()?.serial) {
        if (scrollback.firstVisibleItemIndex <= 1) scrollback.scrollToItem(0)
    }
    // Only the surface fades in; the lines stay where the closed chat showed them, so the chat reads as opening.
    val appear = remember { Animatable(0f) }
    val appearSpec = MaterialTheme.motionScheme.fastEffectsSpec<Float>()
    LaunchedEffect(Unit) { appear.animateTo(1f, appearSpec) }
    val appearFade = remember(appear) { derivedStateOf { appear.value } }
    val hover = remember { ChatHover() }
    var origin by remember { mutableStateOf(Offset.Zero) }
    Box(
        Modifier.width(ChatWidth).onGloballyPositioned { origin = it.positionInRoot() },
    ) {
        CompositionLocalProvider(LocalGlassFade provides rememberCombinedGlassFade(appearFade)) {
            Column(
                Modifier.fillMaxWidth().hudGlass(16.dp).clip(ChatShape)
                    .drawBehind {
                        drawRect(ChatScrim.copy(alpha = ChatScrim.alpha * (0.8f + 0.2f * appear.value)))
                    }
                    .padding(vertical = 8.dp),
            ) {
                if (slice.chat.isNotEmpty()) {
                    LazyColumn(
                        Modifier.fillMaxWidth().heightIn(max = row * chat.visibleLines),
                        state = scrollback,
                        reverseLayout = true,
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 2.dp),
                    ) {
                        items(slice.chat, key = { it.serial }) { line -> ChatMessage(line, style, chat, hover) }
                    }
                }
                if (chat.suggestions.isNotEmpty()) Suggestions(chat)
                if (chat.pendingUrl != null) LinkPrompt(chat) else ChatField(chat, style)
            }
        }
        val shown = hover.action?.hover
        if (shown != null) {
            val at = hover.at - origin
            val gap = with(density) { 12.dp.roundToPx() }
            Tooltip(
                shown.split('\n'),
                Modifier.layout { measurable, constraints ->
                    val placeable = measurable.measure(constraints.copy(minWidth = 0, minHeight = 0, maxWidth = Int.MAX_VALUE))
                    layout(0, 0) {
                        // Above and right of the pointer, like GuiScreen.drawHoveringText, so the line stays readable.
                        placeable.place(at.x.roundToInt() + gap, at.y.roundToInt() - placeable.height - gap / 2)
                    }
                },
            )
        }
    }
}

/**
 * The chat while it is closed: the recent lines on one quiet surface with the open chat's width limit, padding,
 * shape and type, so opening the chat reads as this surface growing rather than another element replacing it.
 * The surface follows its newest line's fade and resizes smoothly as lines arrive and leave; a new line rises into
 * place. [tick] is null in the HUD editor, where nothing fades.
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun RecentChat(visible: List<HudChat>, tick: Long?, fadeTicks: Long) {
    // GuiNewChat fades a line over its last second.
    fun alphaOf(line: HudChat) = if (tick == null) 1f else ((fadeTicks - (tick - line.ageTicks)) / 20f).coerceIn(0f, 1f)
    val surface = visible.maxOf(::alphaOf)
    val style = MaterialTheme.typography.bodyMedium.copy(shadow = TextShadow, color = Color.White)
    val riseSpec = MaterialTheme.motionScheme.defaultSpatialSpec<Float>()
    Column(
        Modifier.widthIn(max = ChatWidth).hudGlass(16.dp, surface).clip(ChatShape)
            .background(ChatScrim.copy(alpha = ChatScrim.alpha * 0.8f * surface))
            .animateContentSize(MaterialTheme.motionScheme.defaultSpatialSpec())
            .padding(ChatPadding),
    ) {
        for (line in visible.asReversed()) {
            key(line.serial) {
                val rise = remember { Animatable(if (tick == null) 1f else 0f) }
                LaunchedEffect(Unit) { rise.animateTo(1f, riseSpec) }
                ChatLineText(
                    line, style,
                    Modifier.padding(vertical = 1.dp).graphicsLayer {
                        alpha = alphaOf(line) * rise.value
                        translationY = (1f - rise.value) * 6.dp.toPx()
                    },
                )
            }
        }
    }
}

/** A line's text, and when it stands for repeats, a quiet count after it. */
@Composable
private fun ChatLineText(
    line: HudChat,
    style: TextStyle,
    modifier: Modifier = Modifier,
    text: AnnotatedString = remember(line.text) { formatted(line.text, Color.White) },
    onTextLayout: (TextLayoutResult) -> Unit = {},
    textModifier: Modifier = Modifier,
) {
    Row(modifier, verticalAlignment = Alignment.Top) {
        Text(text, style = style, onTextLayout = onTextLayout, modifier = Modifier.weight(1f, fill = false).then(textModifier))
        if (line.repeats > 1) {
            Text(
                "×${line.repeats}",
                style = MaterialTheme.typography.labelSmall,
                color = Color.White.copy(alpha = 0.85f),
                modifier = Modifier.padding(start = 6.dp, top = 2.dp).clip(RoundedCornerShape(6.dp))
                    .background(Color.White.copy(alpha = 0.14f)).padding(horizontal = 5.dp, vertical = 1.dp),
            )
        }
    }
}

/** One received line; the parts that do something underline while hovered and act on a click. */
@Composable
private fun ChatMessage(line: HudChat, style: TextStyle, chat: ChatInput, hover: ChatHover) {
    val hovered = if (hover.serial == line.serial) hover.action else null
    val text = remember(line.text, hovered) { underlined(formatted(line.text, Color.White), hovered) }
    var layout by remember { mutableStateOf<TextLayoutResult?>(null) }
    var coordinates by remember { mutableStateOf<LayoutCoordinates?>(null) }
    val pointer = if (line.actions.isEmpty()) Modifier else Modifier.pointerInput(line) {
        awaitPointerEventScope {
            while (true) {
                val event = awaitPointerEvent()
                val change = event.changes.firstOrNull() ?: continue
                val action = layout?.let { actionAt(line.actions, it, change.position) }
                when (event.type) {
                    PointerEventType.Exit -> hover.clear(line.serial)
                    PointerEventType.Press -> if (action != null) {
                        chat.click(action.click, action.value, action.insertion, event.keyboardModifiers.isShiftPressed)
                        change.consume()
                    }
                    else -> if (action == null) {
                        hover.clear(line.serial)
                    } else {
                        hover.serial = line.serial
                        hover.action = action
                        hover.at = (coordinates?.positionInRoot() ?: Offset.Zero) + change.position
                    }
                }
            }
        }
    }
    DisposableEffect(line.serial) { onDispose { hover.clear(line.serial) } }
    ChatLineText(
        line, style,
        Modifier.fillMaxWidth().padding(vertical = 1.dp),
        text = text,
        onTextLayout = { layout = it },
        // On the text itself, so pointer positions match its layout.
        textModifier = Modifier.onGloballyPositioned { coordinates = it }.then(pointer),
    )
}

/** The action under [position], when it is over a glyph of a line rather than past the line's end. */
private fun actionAt(actions: List<HudChatAction>, layout: TextLayoutResult, position: Offset): HudChatAction? {
    if (position.y < 0f || position.y > layout.size.height) return null
    val lineIndex = layout.getLineForVerticalPosition(position.y)
    if (position.x < layout.getLineLeft(lineIndex) || position.x > layout.getLineRight(lineIndex)) return null
    val offset = layout.getOffsetForPosition(position)
    return actions.lastOrNull { offset >= it.start && offset < it.end }
}

/** Underlines the hovered part when a click does something there. */
private fun underlined(text: AnnotatedString, action: HudChatAction?): AnnotatedString {
    if (action == null || (action.click == null && action.insertion == null)) return text
    val start = action.start.coerceIn(0, text.length)
    val end = action.end.coerceIn(start, text.length)
    return buildAnnotatedString {
        append(text)
        addStyle(SpanStyle(textDecoration = TextDecoration.Underline), start, end)
    }
}

/** Tab's candidates, the one in the field highlighted and kept in view; the next Tab moves along them. */
@Composable
private fun Suggestions(chat: ChatInput) {
    val scheme = MaterialTheme.colorScheme
    val row = rememberLazyListState()
    LaunchedEffect(chat.suggestion) {
        if (chat.suggestion >= 0) row.animateScrollToItem(chat.suggestion)
    }
    val uniqueSuggestions = remember(chat.suggestions) { chat.suggestions.distinct() }
    LazyRow(
        Modifier.fillMaxWidth(),
        state = row,
        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        itemsIndexed(uniqueSuggestions, key = { _, candidate -> candidate }) { index, candidate ->
            val selected = index == chat.suggestion
            Text(
                candidate,
                style = MaterialTheme.typography.labelLarge,
                color = if (selected) scheme.onPrimaryContainer else Color.White.copy(alpha = 0.75f),
                modifier = Modifier.clip(RoundedCornerShape(8.dp))
                    .background(if (selected) scheme.primaryContainer else Color.Transparent)
                    .padding(horizontal = 8.dp, vertical = 3.dp),
            )
        }
    }
}

/**
 * The line being typed, in its own inset field at the foot of the chat: a command's name takes the accent color so
 * it reads apart from its arguments, and the characters left show near the 100-character limit.
 */
@Composable
private fun ChatField(chat: ChatInput, style: TextStyle) {
    val scheme = MaterialTheme.colorScheme
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { runCatching { focus.requestFocus() } }
    val command = remember(scheme.primary) { CommandHighlight(scheme.primary) }
    Row(
        Modifier.fillMaxWidth().padding(start = 6.dp, end = 6.dp, top = 6.dp).clip(RoundedCornerShape(12.dp))
            .background(Color.White.copy(alpha = 0.08f)).padding(horizontal = 10.dp, vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
            if (chat.text.isEmpty()) {
                Text("Message or /command", style = style.copy(shadow = null), color = Color.White.copy(alpha = 0.45f))
            }
            BasicTextField(
                value = TextFieldValue(chat.text, TextRange(chat.anchor, chat.caret)),
                onValueChange = { chat.edit(it.text, it.selection.start, it.selection.end) },
                singleLine = true,
                textStyle = style,
                cursorBrush = SolidColor(scheme.primary),
                visualTransformation = command,
                modifier = Modifier.fillMaxWidth().focusRequester(focus).onPreviewKeyEvent { event ->
                    if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                    when (event.key) {
                        Key.Enter, Key.NumPadEnter -> chat.submit()
                        Key.Tab -> chat.tab()
                        Key.DirectionUp -> chat.older()
                        Key.DirectionDown -> chat.newer()
                        Key.PageUp -> chat.page(1)
                        Key.PageDown -> chat.page(-1)
                        else -> return@onPreviewKeyEvent false
                    }
                    true
                },
            )
        }
        val left = ChatInput.MAX_LENGTH - chat.text.length
        if (left <= COUNT_FROM) {
            Text(
                left.toString(),
                style = MaterialTheme.typography.labelMedium,
                color = if (left == 0) scheme.error else Color.White.copy(alpha = 0.6f),
                modifier = Modifier.padding(start = 8.dp),
            )
        }
    }
}

/** Colors a leading "/command" (up to the first space); characters keep their places, so no offset mapping. */
private class CommandHighlight(private val accent: Color) : VisualTransformation {
    override fun filter(text: AnnotatedString): TransformedText {
        if (!text.startsWith('/')) return TransformedText(text, OffsetMapping.Identity)
        val end = text.indexOf(' ').let { if (it < 0) text.length else it }
        val styled = buildAnnotatedString {
            append(text)
            addStyle(SpanStyle(color = accent, fontWeight = FontWeight.SemiBold), 0, end)
        }
        return TransformedText(styled, OffsetMapping.Identity)
    }

    override fun equals(other: Any?) = other is CommandHighlight && other.accent == accent
    override fun hashCode() = accent.hashCode()
}

/**
 * GuiConfirmOpenLink in the field's place: the address, Open as the one primary action, and Copy. Enter opens and
 * Escape goes back to typing.
 */
@Composable
private fun LinkPrompt(chat: ChatInput) {
    val url = chat.pendingUrl ?: return
    val focus = remember { FocusRequester() }
    LaunchedEffect(url) { runCatching { focus.requestFocus() } }
    Row(
        Modifier.fillMaxWidth().padding(start = 12.dp, end = 6.dp, top = 6.dp).focusRequester(focus).focusable()
            .onPreviewKeyEvent { event ->
                if (event.type == KeyEventType.KeyDown && (event.key == Key.Enter || event.key == Key.NumPadEnter)) {
                    chat.openPending()
                    true
                } else {
                    false
                }
            },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text("Open link from chat?", style = MaterialTheme.typography.labelLarge, color = Color.White)
            Text(
                url,
                style = MaterialTheme.typography.bodySmall,
                color = Color.White.copy(alpha = 0.7f),
                maxLines = 1,
                overflow = TextOverflow.MiddleEllipsis,
            )
        }
        TextButton(onClick = chat::copyPending) { Text("Copy") }
        Button(onClick = chat::openPending) { Text("Open") }
    }
}

/**
 * The wheel scrolls the scrollback from anywhere on screen while the chat is open, as GuiChat does. Nothing is
 * drawn; the field and the messages are part of the chat element.
 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
fun ChatWheel(chat: ChatInput) {
    Box(
        Modifier.fillMaxSize().onPointerEvent(PointerEventType.Scroll) { event ->
            // Compose scrolls down with positive deltas; up the scrollback is toward older messages.
            val delta = event.changes.firstOrNull()?.scrollDelta?.y ?: 0f
            if (delta != 0f) chat.wheel(if (delta < 0f) 1 else -1, event.keyboardModifiers.isShiftPressed)
        },
    )
}
