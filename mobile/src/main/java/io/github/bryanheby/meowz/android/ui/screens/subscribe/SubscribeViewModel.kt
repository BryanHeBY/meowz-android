package io.github.bryanheby.meowz.android.ui.screens.subscribe

import androidx.compose.runtime.Immutable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import io.github.bryanheby.meowz.android.analytics.Analytics
import io.github.bryanheby.meowz.android.contract.ProfileActivation
import io.github.bryanheby.meowz.android.contract.MeowzConfigValidator
import io.github.bryanheby.meowz.android.contract.MeowzProfileStore
import io.github.bryanheby.meowz.android.contract.ProfileRecord
import io.github.bryanheby.meowz.android.subscription.SubscriptionFailure
import io.github.bryanheby.meowz.android.subscription.AutoUpdateSchedule
import kotlinx.coroutines.CancellationException
import io.github.bryanheby.meowz.android.subscription.SubscriptionUserInfo
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/**
 * Compose skips recomposition only for stable types. The Room entity has `var`
 * fields throughout, so it is mapped to this immutable view before reaching any
 * composable.
 */
@Immutable
data class ProfileUi(
    val id: Long,
    val name: String,
    val url: String,
    val selected: Boolean,
    val lastUpdated: Long,
    val hasYaml: Boolean,
    val hasBackup: Boolean,
    val userInfo: SubscriptionUserInfo,
    val autoUpdate: Boolean,
    val updateIntervalHours: Int,
    val hasLocalEdits: Boolean,
    /** The config has `rule-providers:`; see [declaresRuleSets]. */
    val declaresRuleSets: Boolean,
    val activation: ProfileActivation = ProfileActivation.Unknown,
    val revision: Long = 0,
    val rejectedRevision: Long = 0,
    val appliedRevision: Long = 0,
)

@Immutable
data class SubscribeUiState(
    val profiles: List<ProfileUi> = emptyList(),
    val busy: Boolean = false,
    /** The running profile's rule sets, for the selected one's "Update rule sets" row. */
    val ruleSets: RuleSetsUi = RuleSetsUi(),
)

/**
 * One-shot user feedback; not state, so it is not replayed on rotation.
 *
 * The events carry data, not sentences — the route turns them into localized
 * text, so no string formatting leaks into the ViewModel.
 */
sealed interface SubscribeEvent {
    data class Imported(val name: String) : SubscribeEvent
    data class Updated(val name: String) : SubscribeEvent
    data class Duplicated(val name: String) : SubscribeEvent
    data class ImportFailed(val reason: String) : SubscribeEvent
    data class RefreshFailed(val reason: String) : SubscribeEvent
    data class Failure(val reason: String) : SubscribeEvent
    data class RuleSetsUpdated(val count: Int) : SubscribeEvent
    data class RuleSetsUpdateFailed(val count: Int) : SubscribeEvent
}

class SubscribeViewModel(
    private val profiles: MeowzProfileStore,
    private val validator: MeowzConfigValidator,
    private val analytics: Analytics,
    private val ruleSets: RuleSetUpdater,
) : ViewModel() {

    private val busy = MutableStateFlow(false)

    private val _events = MutableSharedFlow<SubscribeEvent>(extraBufferCapacity = 4)
    val events: SharedFlow<SubscribeEvent> = _events.asSharedFlow()

    /**
     * Mapped apart from [uiState] so the YAML scans (configs run to
     * megabytes) rerun only when Room has news, not on every busy or
     * rule-set change, and off the main thread.
     */
    private val profileList = profiles.observeAll().map { list ->
        list.map {
            ProfileUi(
                id = it.id,
                name = it.name,
                url = it.url,
                selected = it.selected,
                lastUpdated = it.lastUpdated,
                hasYaml = it.yamlContent.isNotEmpty(),
                hasBackup = it.yamlBackup.isNotEmpty(),
                userInfo = it.userInfo,
                autoUpdate = it.autoUpdate,
                updateIntervalHours = it.updateIntervalHours,
                hasLocalEdits = AutoUpdateSchedule.hasLocalEdits(it),
                declaresRuleSets = declaresRuleSets(it.yamlContent),
                activation = it.activation,
                revision = it.revision,
                rejectedRevision = it.rejectedRevision,
                appliedRevision = it.appliedRevision,
            )
        }
    }.flowOn(Dispatchers.Default)

    val uiState: StateFlow<SubscribeUiState> =
        combine(profileList, busy, ruleSets.state) { list, isBusy, sets ->
            SubscribeUiState(profiles = list, busy = isBusy, ruleSets = sets)
        }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), SubscribeUiState())

    fun add(
        name: String,
        url: String,
        autoUpdate: Boolean = true,
        intervalHours: Int = AutoUpdateSchedule.DEFAULT_INTERVAL_HOURS,
    ) = withBusy {
        val added = profiles.add(subscriptionName(name), url)
        profiles.setAutoUpdate(added.id, autoUpdate, intervalHours)
        selectIfNone(added.id)
        analytics.subscriptionAdd()
        _events.tryEmit(SubscribeEvent.Imported(added.name))
    }

    fun update(id: Long, entered: String, url: String, autoUpdate: Boolean, intervalHours: Int) = withBusy {
        val name = subscriptionName(entered)
        val before = profiles.getById(id)
        // Saving normally re-downloads the config, but not when only the
        // schedule changed: switching auto-update is not a request for fresh
        // nodes, and the download would discard any YAML edits.
        val scheduleOnly = before != null && name == before.name && url == before.url &&
            (autoUpdate != before.autoUpdate || intervalHours != before.updateIntervalHours)
        // A local profile's dialog edits only the name and passes the stored
        // schedule back, so it lands here with an empty URL: renamed, no fetch.
        if (!scheduleOnly) profiles.update(id, name, url)
        profiles.setAutoUpdate(id, autoUpdate, intervalHours)
        analytics.subscriptionEdit()
    }

    /**
     * Copies [id]'s config into a new local profile named [name]. That is how
     * a subscription gets edited: its own config is read-only, since every
     * download replaces it. The copy is not selected; the original keeps
     * running until the user picks the copy.
     */
    fun duplicate(id: Long, name: String) = withBusy {
        val copy = profiles.duplicate(id, name) ?: return@withBusy
        analytics.profileDuplicate()
        _events.tryEmit(SubscribeEvent.Duplicated(copy.name))
    }

    fun delete(id: Long) = withBusy {
        profiles.delete(id)
        analytics.subscriptionDelete()
    }

    fun select(id: Long) = withBusy {
        profiles.select(id)
        analytics.profileSelect()
    }

    fun refresh(id: Long) {
        viewModelScope.launch {
            busy.value = true
            try {
                if (profiles.refresh(id) == io.github.bryanheby.meowz.android.repo.SubscriptionRefresh.Updated) {
                    analytics.subscriptionRefresh()
                    _events.tryEmit(SubscribeEvent.Updated(profiles.getById(id)?.name.orEmpty()))
                } else {
                    _events.tryEmit(SubscribeEvent.RefreshFailed("The current subscription was kept because the refresh no longer applies."))
                }
            } catch (e: Exception) {
                _events.tryEmit(SubscribeEvent.RefreshFailed(e.publicReason()))
            } finally {
                busy.value = false
            }
        }
    }

    /**
     * Updates the running profile's rule sets. Not [withBusy]: the row shows
     * its own progress, and the other actions stay usable meanwhile.
     */
    fun updateRuleSets(profileId: Long) {
        viewModelScope.launch {
            val event = try {
                ruleSets.updateAll(profileId) ?: return@launch
            } catch (e: IOException) {
                SubscribeEvent.Failure(e.publicReason())
            }
            _events.tryEmit(event)
        }
    }

    /**
     * Imports a YAML file the user picked. The engine validates the profile's
     * structure here and checks its effective DNS settings on activation.
     */
    fun import(name: String, yaml: String) {
        viewModelScope.launch {
            busy.value = true
            try {
                val error = validator.validateStructure(yaml)
                if (error != null) {
                    _events.tryEmit(SubscribeEvent.ImportFailed("Configuration validation failed."))
                    return@launch
                }
                selectIfNone(profiles.addLocal(name, yaml).id)
                analytics.configImport()
                _events.tryEmit(SubscribeEvent.Imported(name))
            } catch (e: Exception) {
                _events.tryEmit(SubscribeEvent.ImportFailed(e.publicReason()))
            } finally {
                busy.value = false
            }
        }
    }

    fun onExported() = analytics.configExport()

    /**
     * A profile added while none is picked becomes the picked one: the list
     * to pick from is a page away from Home, whose switch stays disabled
     * until there is one, so a first subscription would otherwise leave Home
     * still asking for one.
     */
    private suspend fun selectIfNone(id: Long) {
        if (profiles.getSelected() == null) profiles.select(id)
    }

    suspend fun yamlOf(id: Long): String? = exportableYaml { profiles.getById(id) }

    private fun withBusy(block: suspend () -> Unit) {
        viewModelScope.launch {
            busy.value = true
            try {
                block()
            } catch (e: Exception) {
                _events.tryEmit(SubscribeEvent.Failure(e.publicReason()))
            } finally {
                busy.value = false
            }
        }
    }
}

internal fun Exception.publicReason(): String = when (this) {
    is CancellationException -> throw this
    is SubscriptionFailure -> stage.hint
    else -> "Could not complete the profile operation."
}

internal suspend fun exportableYaml(load: suspend () -> ProfileRecord?): String? = try {
    load()?.yamlContent?.takeIf(String::isNotBlank)
} catch (e: CancellationException) {
    throw e
} catch (_: Exception) {
    null
}
