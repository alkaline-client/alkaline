package alkaline.ui.menu

import alkaline.client.worlds.IntegratedServer
import alkaline.renderer.vulkan.ui.glass
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp

/**
 * Before the first singleplayer world: the local server runs under Mojang's EULA, so the player agrees to it
 * themselves, once. One calm card in the server pack prompt's style; Agree is the primary action.
 */
@Composable
internal fun EulaPrompt(controller: MenuController) {
    if (controller.eulaPending == null) return
    val scheme = MaterialTheme.colorScheme
    Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.35f)), contentAlignment = Alignment.Center) {
        Surface(
            shape = RoundedCornerShape(24.dp),
            color = scheme.surfaceContainer.copy(alpha = backdropAlpha(0.82f)),
            modifier = Modifier.width(400.dp).glass(24.dp),
        ) {
            Column(Modifier.padding(24.dp)) {
                Text("Minecraft EULA", style = MaterialTheme.typography.titleMedium)
                Spacer(Modifier.padding(top = 8.dp))
                Text(
                    "Singleplayer runs a Minecraft server on this computer, which Mojang's End User License " +
                        "Agreement covers. Agree to it to play.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = scheme.onSurfaceVariant,
                )
                Row(
                    Modifier.fillMaxWidth().padding(top = 20.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                ) {
                    TextButton(onClick = { controller.actions.openUrl(IntegratedServer.EULA_URL) }) { Text("Read") }
                    TextButton(onClick = { controller.answerEula(false) }) { Text("Cancel") }
                    Button(onClick = { controller.answerEula(true) }) { Text("Agree") }
                }
            }
        }
    }
}
