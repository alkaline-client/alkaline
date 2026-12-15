package alkaline.ui.foundation

import alkaline.client.modules.HudPlacement
import alkaline.config.ConfigSnapshot
import alkaline.config.ConfigStore
import alkaline.config.Setting
import alkaline.renderer.vulkan.ui.LocalUiPost
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember

/** Observes [store]'s save state as Compose state. */
@Composable
fun rememberSaveState(store: ConfigStore): State<ConfigStore.SaveState> {
    val state = remember(store) { mutableStateOf(store.saveState()) }
    val post = LocalUiPost.current
    DisposableEffect(store, post) {
        val listener = ConfigStore.SaveListener { next -> post { state.value = next } }
        store.addSaveListener(listener)
        state.value = store.saveState()
        onDispose { store.removeSaveListener(listener) }
    }
    return state
}

/** Observes [store]'s snapshots as Compose state; writes go directly to [store]. */
@Composable
fun rememberConfig(store: ConfigStore): State<ConfigSnapshot> {
    val state = remember(store) { mutableStateOf(store.snapshot()) }
    val post = LocalUiPost.current
    DisposableEffect(store, post) {
        val listener = ConfigStore.Listener { _, current -> post { state.value = current } }
        store.addListener(listener)
        state.value = store.snapshot()
        onDispose { store.removeListener(listener) }
    }
    return state
}

/** Writes [value] to [setting], logging and ignoring validation rejections from UI input. */
internal fun <T> ConfigStore.update(setting: Setting<T>, value: T) {
    runCatching { set(setting, value) }.onFailure { System.err.println("Rejected ${setting.id()}: ${it.message}") }
}

/** Resets [setting] in [store] back to its schema default. */
internal fun <T> resetSetting(store: ConfigStore, setting: Setting<T>) =
    store.update(setting, setting.defaultValue())

/** Resets all four placement settings (anchor, x, y, scale) of a HUD element to their defaults. */
internal fun resetPlacement(store: ConfigStore, placement: HudPlacement) {
    resetSetting(store, placement.anchor())
    resetSetting(store, placement.x())
    resetSetting(store, placement.y())
    resetSetting(store, placement.scale())
}
