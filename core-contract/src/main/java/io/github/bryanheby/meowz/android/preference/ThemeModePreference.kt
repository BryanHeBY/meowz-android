package io.github.bryanheby.meowz.android.preference

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * The app's theme mode as a flow, read synchronously so Activities can apply
 * the mode in `attachBaseContext` before their first frame.
 */
class ThemeModePreference(
    read: () -> ThemeMode,
    private val write: (ThemeMode) -> Unit,
) {
    private val _mode = MutableStateFlow(read())
    val mode: StateFlow<ThemeMode> = _mode.asStateFlow()

    fun set(mode: ThemeMode) {
        _mode.value = mode
        write(mode)
    }
}
