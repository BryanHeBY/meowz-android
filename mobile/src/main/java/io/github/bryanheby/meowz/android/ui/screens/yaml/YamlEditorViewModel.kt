package io.github.bryanheby.meowz.android.ui.screens.yaml

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import io.github.bryanheby.meowz.android.analytics.Analytics
import io.github.bryanheby.meowz.android.contract.MeowzConfigValidator
import io.github.bryanheby.meowz.android.contract.MeowzProfileStore
import io.github.bryanheby.meowz.android.ui.nav.Dest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import androidx.navigation.toRoute

@OptIn(FlowPreview::class, kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class YamlEditorViewModel(
    savedStateHandle: SavedStateHandle,
    private val profiles: MeowzProfileStore,
    private val validator: MeowzConfigValidator,
    private val analytics: Analytics,
) : ViewModel() {

    private val profileId: Long = savedStateHandle.toRoute<Dest.YamlEditor>().profileId

    private val _profileName = MutableStateFlow("")
    val profileName: StateFlow<String> = _profileName.asStateFlow()

    private val _readOnly = MutableStateFlow(false)

    /**
     * A subscription's config is only viewed: it belongs to its provider and
     * every download replaces it, so the user edits a copy instead.
     */
    val readOnly: StateFlow<Boolean> = _readOnly.asStateFlow()

    private val _initialText = MutableStateFlow<String?>(null)

    /** Null until the profile has been read; the editor waits for it. */
    val initialText: StateFlow<String?> = _initialText.asStateFlow()

    private val _canRevert = MutableStateFlow(false)
    val canRevert: StateFlow<Boolean> = _canRevert.asStateFlow()

    private val _dirty = MutableStateFlow(false)
    val dirty: StateFlow<Boolean> = _dirty.asStateFlow()

    private val edits = MutableSharedFlow<String>(
        replay = 1,
        extraBufferCapacity = 1,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )

    /**
     * Null means valid. `mapLatest` cancels an in-flight validation when the
     * user keeps typing, so a slow result can never overwrite a newer one.
     */
    private val saveError = MutableStateFlow<String?>(null)
    private var saving = false
    private var editRevision = 0L
    val error: StateFlow<String?> = combine(
        edits.debounce(VALIDATION_DEBOUNCE_MS).mapLatest { text -> validator.validate(text) }.onStart { emit(null) },
        saveError,
    ) { preview, submitted -> submitted ?: preview }
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    init {
        viewModelScope.launch {
            try {
                val profile = profiles.getById(profileId)
                _profileName.value = profile?.name.orEmpty()
                // Before the text: the editor view is created once, when the text
                // arrives, and takes its editability from that first composition.
                _readOnly.value = profile?.url.orEmpty().isNotEmpty()
                _initialText.value = profile?.yamlContent.orEmpty()
                _canRevert.value = !profile?.yamlBackup.isNullOrEmpty() &&
                    profile?.yamlBackup != profile?.yamlContent
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                saveError.value = error.message?.takeIf(String::isNotBlank) ?: error::class.java.simpleName
                _initialText.value = ""
            }
        }
    }

    fun onEdit(text: String) {
        editRevision++
        saveError.value = null
        _dirty.value = text != _initialText.value
        edits.tryEmit(text)
    }

    fun save(text: String, onDone: () -> Unit) {
        // The screen offers no Save then, and the DAO would ignore it anyway.
        if (_readOnly.value || saving) return
        saving = true
        val revision = editRevision
        viewModelScope.launch {
            try {
                val failure = validator.validate(text)
                if (revision != editRevision) return@launch
                if (failure != null) {
                    saveError.value = failure
                    return@launch
                }
                profiles.updateYaml(profileId, text)
                analytics.profileYamlEdit()
                val backup = runCatching { profiles.getById(profileId)?.yamlBackup }.getOrNull()
                _canRevert.value = !backup.isNullOrEmpty() && backup != text
                _initialText.value = text
                if (revision == editRevision) {
                    _dirty.value = false
                    onDone()
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                saveError.value = error.message?.takeIf(String::isNotBlank) ?: error::class.java.simpleName
            } finally {
                saving = false
            }
        }
    }

    fun revert(onDone: (String) -> Unit) {
        if (saving) return
        saving = true
        viewModelScope.launch {
            try {
                val reverted = profiles.revertYaml(profileId)
                analytics.profileYamlRevert()
                _initialText.value = reverted
                _dirty.value = false
                _canRevert.value = false
                onDone(reverted)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                saveError.value = error.message?.takeIf(String::isNotBlank) ?: error::class.java.simpleName
            } finally {
                saving = false
            }
        }
    }

    /** Set once a copy is on its way, so a second tap can't make another. */
    private var duplicating = false

    /**
     * Copies this profile's config into a new local profile named [name] and
     * hands its id to [onDone], which opens it for editing.
     */
    fun duplicate(name: String, onDone: (Long) -> Unit) {
        if (duplicating) return
        duplicating = true
        viewModelScope.launch {
            try {
                val copy = profiles.duplicate(profileId, name)
                if (copy == null) {
                    return@launch
                }
                analytics.profileDuplicate()
                onDone(copy.id)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                saveError.value = error.message?.takeIf(String::isNotBlank) ?: error::class.java.simpleName
            } finally {
                duplicating = false
            }
        }
    }

    private companion object {
        const val VALIDATION_DEBOUNCE_MS = 300L
    }
}
