package alkaline.ui.menu

import alkaline.ui.foundation.ModalDialogSurface
import alkaline.ui.theme.AlkalineIcons
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp

/** Four-line sign editor modal; text is sent to the server when the overlay closes. */
@Composable
internal fun SignEditor(controller: MenuController) {
    val scheme = MaterialTheme.colorScheme
    DisposableEffect(Unit) {
        controller.typing = true
        onDispose { controller.typing = false }
    }
    Box(
        Modifier.fillMaxSize().background(scheme.scrim.copy(alpha = 0.60f)).pointerInput(Unit) {
            awaitPointerEventScope {
                while (true) {
                    awaitPointerEvent().changes.forEach { it.consume() }
                }
            }
        },
        contentAlignment = Alignment.Center,
    ) {
        ModalDialogSurface(360.dp) {
            Column(Modifier.padding(20.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                Text("Edit sign message", style = MaterialTheme.typography.titleMedium)
                val focus = remember { FocusRequester() }
                for (line in 0 until 4) {
                    Box(
                        Modifier.padding(top = if (line == 0) 16.dp else 6.dp).fillMaxWidth()
                            .background(scheme.surfaceContainerHighest.copy(alpha = 0.8f), MaterialTheme.shapes.small)
                            .padding(horizontal = 14.dp, vertical = 10.dp),
                    ) {
                        BasicTextField(
                            value = controller.signLines[line],
                            onValueChange = { next ->
                                controller.signLines = controller.signLines.toMutableList().also { it[line] = next.take(15) }
                            },
                            singleLine = true,
                            textStyle = MaterialTheme.typography.bodyLarge.copy(color = scheme.onSurface, textAlign = TextAlign.Center),
                            cursorBrush = SolidColor(scheme.primary),
                            modifier = Modifier.fillMaxWidth().let { if (line == 0) it.focusRequester(focus) else it },
                        )
                    }
                }
                LaunchedEffect(Unit) { runCatching { focus.requestFocus() } }
                Box(Modifier.padding(top = 18.dp)) {
                    HoverAction(AlkalineIcons.Check, "Done", 40.dp, Modifier, onClick = { controller.closeOverlay() })
                }
            }
        }
    }
}
