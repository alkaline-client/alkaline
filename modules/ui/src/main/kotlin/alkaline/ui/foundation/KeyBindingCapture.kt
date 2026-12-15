package alkaline.ui.foundation

import alkaline.config.ConfigStore
import alkaline.config.Setting
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/**
 * Contract for controls that listen for the player's next key or mouse button press.
 * Decouples schema-driven setting controls from the top-level menu controller.
 */
internal interface KeyCaptureHost {
    val capturingBinding: String?
    fun startCapture(store: ConfigStore, setting: Setting.KeySetting)
    fun finishCapture(binding: String?)
}

/**
 * Holds active keybinding capture state. The host thread checks [isCapturing] on every key and mouse press
 * while UI updates run on the UI thread.
 */
internal class KeyBindingCapture(defaultStore: ConfigStore) : KeyCaptureHost {
    override var capturingBinding by mutableStateOf<String?>(null)
        private set

    @Volatile
    private var capturing: Setting.KeySetting? = null
    private var targetStore: ConfigStore = defaultStore

    fun isCapturing(): Boolean = capturing != null

    override fun startCapture(store: ConfigStore, setting: Setting.KeySetting) {
        targetStore = store
        capturing = setting
        capturingBinding = setting.id()
    }

    override fun finishCapture(binding: String?) {
        val setting = capturing ?: return
        capturing = null
        capturingBinding = null
        if (binding != null) targetStore.update(setting, binding)
    }
}
