package io.github.bryanheby.meowz.android.preference

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * Whether Home's exit-IP card is enabled. Null until the first disk read lands
 * so nothing contacts lookup services before the user's preference is known.
 */
class ExitIpPreference(
    scope: CoroutineScope,
    private val read: () -> Boolean,
    private val write: (Boolean) -> Unit,
) {
    private val _enabled = MutableStateFlow<Boolean?>(null)
    val enabled: StateFlow<Boolean?> = _enabled.asStateFlow()

    init {
        scope.launch(Dispatchers.IO) {
            val stored = read()
            _enabled.compareAndSet(null, stored)
        }
    }

    fun set(enabled: Boolean) {
        _enabled.value = enabled
        write(enabled)
    }
}
