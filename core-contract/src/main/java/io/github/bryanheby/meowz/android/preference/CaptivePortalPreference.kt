package io.github.bryanheby.meowz.android.preference

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

sealed interface AddCaptivePortalRuleResult {
    data class Added(val rule: String) : AddCaptivePortalRuleResult
    data object Duplicate : AddCaptivePortalRuleResult
    data object Invalid : AddCaptivePortalRuleResult
    data object SaveFailed : AddCaptivePortalRuleResult
}

/**
 * [CaptivePortalStore] as a flow for Settings. Synchronous initial read keeps
 * the switch in its real position when Settings opens; changes apply on the
 * next VPN connect (the TUN app-exclusion list and engine routing rules are
 * fixed at start).
 */
class CaptivePortalPreference(
    private val store: CaptivePortalStore,
) {
    private val _config = MutableStateFlow(store.load())
    val config: StateFlow<CaptivePortalConfig> = _config.asStateFlow()

    private val writes = Mutex()

    suspend fun setEnabled(enabled: Boolean) = writes.withLock {
        save(_config.value.copy(enabled = enabled))
    }

    suspend fun addCustomRule(raw: String): AddCaptivePortalRuleResult = writes.withLock {
        val normalized = normalizeCaptivePortalRule(raw) ?: return@withLock AddCaptivePortalRuleResult.Invalid
        val current = _config.value
        if (normalized in BUILTIN_CAPTIVE_PORTAL_DOMAINS || normalized in current.customDomains) {
            return@withLock AddCaptivePortalRuleResult.Duplicate
        }
        save(current.copy(customDomains = current.customDomains + normalized))
        AddCaptivePortalRuleResult.Added(normalized)
    }

    suspend fun removeCustomRule(rule: String) = writes.withLock {
        val current = _config.value
        if (rule !in current.customDomains) return@withLock
        save(current.copy(customDomains = current.customDomains - rule))
    }

    private suspend fun save(updated: CaptivePortalConfig) = withContext(Dispatchers.IO) {
        store.save(updated)
        _config.value = updated
    }
}
