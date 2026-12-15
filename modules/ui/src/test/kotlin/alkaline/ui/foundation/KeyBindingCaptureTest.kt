package alkaline.ui.foundation

import alkaline.client.settings.ClientSettings
import alkaline.config.ConfigStore
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.nio.file.Files

class KeyBindingCaptureTest {
    private val dir = Files.createTempDirectory("alkaline-keycapture-test")
    private val store = ConfigStore(ClientSettings.SCHEMA, dir.resolve("settings.json"))
    private val capture = KeyBindingCapture(store)

    @AfterEach
    fun cleanup() {
        store.close()
    }

    @Test
    fun startAndFinishCommitBindingToTargetStore() {
        val setting = ClientSettings.KEY_JUMP
        assertFalse(capture.isCapturing())
        assertNull(capture.capturingBinding)

        capture.startCapture(store, setting)
        assertTrue(capture.isCapturing())
        assertEquals(setting.id(), capture.capturingBinding)

        capture.finishCapture("key:R")
        assertFalse(capture.isCapturing())
        assertNull(capture.capturingBinding)
        assertEquals("key:R", store.snapshot().get(setting))
    }

    @Test
    fun finishingWithNullCancelsWithoutChangingStoredValue() {
        val setting = ClientSettings.KEY_JUMP
        val before = store.snapshot().get(setting)

        capture.startCapture(store, setting)
        capture.finishCapture(null)

        assertFalse(capture.isCapturing())
        assertNull(capture.capturingBinding)
        assertEquals(before, store.snapshot().get(setting))
    }
}
