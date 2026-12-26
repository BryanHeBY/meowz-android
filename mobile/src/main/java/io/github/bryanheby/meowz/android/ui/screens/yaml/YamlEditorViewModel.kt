package io.github.bryanheby.meowz.android.ui.screens.yaml

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import io.github.bryanheby.meowz.android.analytics.Analytics
import io.github.bryanheby.meowz.android.contract.MeowzConfigValidator
import io.github.bryanheby.meowz.android.contract.MeowzProfileStore
import io.github.bryanheby.meowz.android.ui.nav.Dest
import kotlinx.coroutines.CancellationException
import androidx.navigation.toRoute
import io.github.bryanheby.meowz.android.contract.ProfileRecord
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/** Kept in the ViewModel across recreation. Never parcel a multi-megabyte document into saved state. */
class YamlDocument(var text: String) {
    internal var selection: Selection? = null
    internal data class Selection(val line: Int, val column: Int, val endLine: Int, val endColumn: Int)
}

class YamlEditorViewModel internal constructor(
    private val load: suspend () -> ProfileRecord?,
    private val validate: suspend (String) -> String?,
    private val write: suspend (ProfileRecord, String) -> ProfileRecord,
    private val restore: suspend (ProfileRecord) -> ProfileRecord,
    private val copyProfile: suspend (String) -> ProfileRecord?,
    private val analytics: Analytics? = null,
) : ViewModel() {
    constructor(
        savedStateHandle: SavedStateHandle,
        profiles: MeowzProfileStore,
        validator: MeowzConfigValidator,
        analytics: Analytics,
    ) : this(
        load = { profiles.getById(savedStateHandle.toRoute<Dest.YamlEditor>().profileId) },
        validate = { validator.validate(it) },
        write = profiles::updateYaml,
        restore = profiles::revertYaml,
        copyProfile = { profiles.duplicate(savedStateHandle.toRoute<Dest.YamlEditor>().profileId, it) },
        analytics = analytics,
    )

    private val _profileName = MutableStateFlow("")
    val profileName = _profileName.asStateFlow()
    private val _readOnly = MutableStateFlow(true)
    val readOnly = _readOnly.asStateFlow()
    private val _document = MutableStateFlow<YamlDocument?>(null)
    val document = _document.asStateFlow()
    private val _canRevert = MutableStateFlow(false)
    val canRevert = _canRevert.asStateFlow()
    private val _dirty = MutableStateFlow(false)
    val dirty = _dirty.asStateFlow()
    private val _error = MutableStateFlow<String?>(null)
    val error = _error.asStateFlow()
    private var baseline: ProfileRecord? = null
    private var preview: Job? = null
    private var editRevision = 0L
    private var busy = false

    init { retryLoad() }

    fun retryLoad() {
        if (baseline != null) return
        operation("Could not open this profile.") {
            val profile = load() ?: throw java.io.IOException()
            _profileName.value = profile.name
            _readOnly.value = profile.url.isNotEmpty()
            setBaseline(profile)
            _document.value = YamlDocument(profile.yamlContent)
        }
    }

    private fun setBaseline(profile: ProfileRecord) {
        baseline = profile
        _canRevert.value = profile.yamlBackup.isNotEmpty() && profile.yamlBackup != profile.yamlContent
    }

    fun onEdit(text: String) {
        val profile = baseline ?: return
        if (_readOnly.value) return
        _document.value?.text = text
        val revision = ++editRevision
        _dirty.value = text != profile.yamlContent
        _error.value = null
        preview?.cancel()
        preview = viewModelScope.launch {
            delay(300)
            val failure = try {
                validate(text)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                "Could not validate the config. Save to retry."
            }
            if (editRevision == revision) _error.value = failure
        }
    }

    fun save(onDone: () -> Unit) {
        val profile = baseline ?: return
        if (_readOnly.value || !_dirty.value || busy) return
        val text = _document.value?.text ?: return
        val revision = editRevision
        preview?.cancel()
        operation("Could not save this revision. The profile may have changed.") {
            val failure = validate(text)
            if (revision != editRevision) return@operation
            if (failure != null) {
                _error.value = failure
                return@operation
            }
            setBaseline(write(profile, text))
            _dirty.value = _document.value?.text != text
            analytics?.profileYamlEdit()
            if (revision == editRevision) onDone()
        }
    }

    fun revert(onDone: () -> Unit) {
        val profile = baseline ?: return
        if (!_canRevert.value || busy) return
        val revision = editRevision
        preview?.cancel()
        operation("Could not restore this revision. The profile may have changed.") {
            val reverted = restore(profile)
            setBaseline(reverted)
            analytics?.profileYamlRevert()
            if (editRevision == revision) {
                _document.value = YamlDocument(reverted.yamlContent)
                _dirty.value = false
                onDone()
            } else {
                _dirty.value = _document.value?.text != reverted.yamlContent
            }
        }
    }

    fun duplicate(name: String, onDone: (Long) -> Unit) {
        if (baseline == null) return
        operation("Could not copy this profile.") {
            val copy = copyProfile(name) ?: throw java.io.IOException()
            analytics?.profileDuplicate()
            onDone(copy.id)
        }
    }

    private fun operation(failure: String, block: suspend () -> Unit) {
        if (busy) return
        busy = true
        _error.value = null
        viewModelScope.launch {
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                _error.value = failure
            } finally {
                busy = false
            }
        }
    }
}
