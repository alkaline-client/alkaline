package alkaline.ui.menu

import alkaline.client.worlds.IntegratedServer
import alkaline.renderer.vulkan.ui.glass
import alkaline.ui.foundation.AlertModalDialog
import alkaline.ui.foundation.LocalFrosted
import alkaline.ui.foundation.LocalLiquidGlass
import alkaline.ui.foundation.backdropAlpha
import alkaline.ui.foundation.rememberLastNonNull
import alkaline.ui.foundation.stripLegacyFormatting
import alkaline.ui.theme.AlkalineSpacing
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.LinearWavyProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

/**
 * Mojang EULA acceptance prompt shown once before starting the integrated local server.
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun EulaPrompt(controller: MenuController) {
    AlertModalDialog(
        title = "Minecraft EULA",
        width = 420.dp,
        actions = {
            TextButton(
                onClick = { controller.actions.openUrl(IntegratedServer.EULA_URL) },
                shapes = ButtonDefaults.shapes(),
            ) { Text("Read") }
            TextButton(
                onClick = { controller.answerEula(false) },
                shapes = ButtonDefaults.shapes(),
            ) { Text("Cancel") }
            Button(
                onClick = { controller.answerEula(true) },
                shapes = ButtonDefaults.shapes(),
            ) { Text("Agree") }
        },
    ) {
        Text(
            "Singleplayer runs a Minecraft server on this computer, which Mojang's End User License " +
                "Agreement covers. Agree to it to play.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/**
 * Prompt shown when a multiplayer server offers a session resource pack.
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun ServerPackPrompt(controller: MenuController) {
    val active = rememberLastNonNull(controller.serverPackOffer) ?: return
    AlertModalDialog(
        title = "Use this server's resource pack?",
        width = 400.dp,
        actions = {
            TextButton(
                onClick = { controller.answerServerPack(false) },
                shapes = ButtonDefaults.shapes(),
            ) { Text("Decline") }
            Button(
                onClick = { controller.answerServerPack(true) },
                shapes = ButtonDefaults.shapes(),
            ) { Text("Use pack") }
        },
    ) {
        Text(
            "${stripLegacyFormatting(active.server)} has its own textures and sounds. They apply while you play " +
                "here and are removed when you leave.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/** Top-center progress pill shown while an accepted server resource pack downloads and applies. */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun ServerPackProgress(controller: MenuController, modifier: Modifier) {
    val progress = controller.serverPackProgress ?: return
    val scheme = MaterialTheme.colorScheme
    val liquid = LocalLiquidGlass.current && LocalFrosted.current
    Surface(
        shape = MaterialTheme.shapes.medium,
        color = scheme.surfaceContainerHigh.copy(alpha = backdropAlpha(0.88f).coerceAtLeast(0.78f)),
        border = if (liquid) null else BorderStroke(1.dp, scheme.outlineVariant.copy(alpha = 0.40f)),
        modifier = modifier.padding(top = AlkalineSpacing.lg).width(268.dp).glass(MaterialTheme.shapes.medium),
    ) {
        Column(Modifier.padding(horizontal = AlkalineSpacing.lg, vertical = AlkalineSpacing.md)) {
            Text(
                controller.serverPackStatus,
                style = MaterialTheme.typography.labelLarge,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.padding(top = AlkalineSpacing.sm))
            if (progress < 0f) {
                LinearWavyProgressIndicator(Modifier.fillMaxWidth())
            } else {
                LinearWavyProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth())
            }
        }
    }
}

/**
 * Shown when the player attempts to join a server whose protocol version Alkaline does not support.
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun UnsupportedServerPrompt(controller: MenuController) {
    val active = rememberLastNonNull(controller.unsupportedServer) ?: return
    val cleanVersion = stripLegacyFormatting(active.serverVersion).trim()
    val reported = when {
        cleanVersion.isNotEmpty() && active.serverProtocol >= 0 -> "$cleanVersion (protocol ${active.serverProtocol})"
        cleanVersion.isNotEmpty() -> cleanVersion
        active.serverProtocol >= 0 -> "protocol ${active.serverProtocol}"
        else -> "an unknown version"
    }
    AlertModalDialog(
        title = "Unsupported server version",
        width = 440.dp,
        actions = {
            Button(
                onClick = { controller.dismissUnsupportedServer() },
                shapes = ButtonDefaults.shapes(),
            ) { Text("OK") }
        },
    ) {
        Text(
            "${active.address} uses $reported, which Alkaline does not support.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.padding(top = AlkalineSpacing.sm))
        Text(
            "Supported Minecraft versions: ${active.supportedVersions}.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}
