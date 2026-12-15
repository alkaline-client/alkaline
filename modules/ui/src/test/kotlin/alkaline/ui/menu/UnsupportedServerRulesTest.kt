package alkaline.ui.menu

import alkaline.client.ClientServices
import alkaline.client.settings.ClientSettings
import alkaline.config.ConfigStore
import java.nio.file.Files
import java.nio.file.Path
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** Client-side refusal pop-up when joining an online server speaking an unsupported protocol version. */
class UnsupportedServerRulesTest {
    private class Recorder : MenuActions {
        override fun quit() {}
        override val versionLabel = "test"
    }

    private val directory: Path = Files.createTempDirectory("alkaline-unsupported-test")
    private val store = ConfigStore(ClientSettings.SCHEMA, directory.resolve("settings.json"))
    private val controller = MenuController(
        store,
        Recorder(),
        ClientServices.open(directory, directory.resolve("minecraft")),
    )

    @AfterEach
    fun close() {
        store.close()
    }

    @Test
    fun `refusing an unsupported server returns to multiplayer and opens the popup`() {
        controller.join("play.example.net")
        assertEquals(PlayPhase.CONNECTING, controller.play)

        controller.refuseUnsupportedServer("play.example.net", "Paper 1.20.4", 765, "1.8.9, 26.3, 26.4")

        assertEquals(PlayPhase.MENU, controller.play)
        assertEquals(MenuPage.MULTIPLAYER, controller.page)
        assertNull(controller.playError)
        val popup = controller.unsupportedServer
        assertNotNull(popup)
        assertEquals("play.example.net", popup!!.address)
        assertEquals("Paper 1.20.4", popup.serverVersion)
        assertEquals(765, popup.serverProtocol)
        assertEquals("1.8.9, 26.3, 26.4", popup.supportedVersions)
    }

    @Test
    fun `Escape and OK both dismiss the popup`() {
        controller.refuseUnsupportedServer("old.example.net", "1.12.2", 340, "1.8.9, 26.3, 26.4")
        assertTrue(controller.back())
        assertNull(controller.unsupportedServer)

        controller.refuseUnsupportedServer("old.example.net", "1.12.2", 340, "1.8.9, 26.3, 26.4")
        controller.dismissUnsupportedServer()
        assertNull(controller.unsupportedServer)
    }

    @Test
    fun `joining another server clears any previous popup`() {
        controller.refuseUnsupportedServer("old.example.net", "1.12.2", 340, "1.8.9, 26.3, 26.4")
        controller.join("play.mcark.cc")
        assertNull(controller.unsupportedServer)
        assertEquals(PlayPhase.CONNECTING, controller.play)
    }
}
