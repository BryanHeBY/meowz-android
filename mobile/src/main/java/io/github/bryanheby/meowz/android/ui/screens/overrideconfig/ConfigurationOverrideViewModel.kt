package io.github.bryanheby.meowz.android.ui.screens.overrideconfig

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import io.github.bryanheby.meowz.android.contract.MeowzOverrideStore
import io.github.bryanheby.meowz.android.contract.MeowzProfileStore
import io.github.bryanheby.meowz.android.preference.DnsFallbackOverride
import io.github.bryanheby.meowz.android.preference.DnsPreference
import io.github.bryanheby.meowz.android.preference.DnsMode
import io.github.bryanheby.meowz.android.preference.DnsSettings
import io.github.bryanheby.meowz.android.preference.DnsIssue
import io.github.bryanheby.meowz.android.preference.ConfigurationOverride
import io.github.bryanheby.meowz.android.preference.ProfileOverrideValues
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber

internal data class OverrideProfilePreview(
    val id: Long,
    val name: String,
    val subscription: Boolean,
    val profileValues: ProfileOverrideValues?,
    val override: ConfigurationOverride?,
)

internal data class OverrideForm(
    val saved: ConfigurationOverride,
    val draft: ConfigurationOverride = saved,
    val global: ConfigurationOverride,
    val savedDns: DnsSettings?,
    val draftDns: DnsSettings? = savedDns,
    val dnsSelectedId: Long? = null,
    val invalidDnsPreference: Boolean = false,
    val saving: Boolean = false,
    val expected: ConfigurationOverride = saved,
) {
    fun draftFor(section: OverrideSection): ConfigurationOverride = section.patch(saved, draft)

    fun afterSectionSave(section: OverrideSection, persisted: ConfigurationOverride): OverrideForm {
        // A dirty section keeps both its draft and its original comparison
        // value. Refreshing it to the latest saved value would let a later
        // save overwrite a competing edit without detecting the conflict.
        val dirty = OverrideSection.entries.filter { it != section && !it.matches(draft, saved) }
        return copy(
            saved = persisted,
            draft = dirty.fold(persisted) { state, item -> item.patch(state, draft) },
            expected = dirty.fold(persisted) { state, item -> item.patch(state, expected) },
            saving = false,
        )
    }

    fun canSave(section: OverrideSection) = !saving && saved != draftFor(section)
    val canSaveDns get() = !saving && draftDns?.complete == true && draftDns.mode != DnsMode.SPLIT &&
        (invalidDnsPreference || savedDns != draftDns.normalized() ||
            (draftDns.requiresProfile && draftDns.profileId != dnsSelectedId))
}

internal typealias OverrideSection = io.github.bryanheby.meowz.android.preference.OverrideSection

internal sealed interface OverrideEvent {
    data object Saved : OverrideEvent
    data object DnsSaved : OverrideEvent
    data object SaveFailed : OverrideEvent
    data object GeoIpUnavailable : OverrideEvent
    data class DnsFailed(val issue: DnsIssue) : OverrideEvent
}

internal class ConfigurationOverrideViewModel(
    val profileId: Long?,
    private val store: MeowzOverrideStore,
    private val dns: DnsPreference,
    profiles: MeowzProfileStore,
    private val checkFallbackGeoIp: suspend () -> Boolean = { true },
    private val previewProfileOverrides: suspend (String) -> ProfileOverrideValues? = { null },
) : ViewModel() {
    private val form = MutableStateFlow<OverrideForm?>(null)
    private val _events = Channel<OverrideEvent>(Channel.BUFFERED)
    val events = _events.receiveAsFlow()

    private val selected = if (profileId == null) profiles.observeSelected() else {
        profiles.observeAll().map { rows -> rows.firstOrNull { it.id == profileId } }
    }
    private val preview = selected
        .map { it?.let { profile -> PreviewSource(profile.id, profile.name, profile.url.isNotEmpty(), profile.yamlContent) } }
        .distinctUntilChanged()
        .map { profile ->
            profile?.let {
                OverrideProfilePreview(
                    it.id,
                    it.name,
                    it.subscription,
                    previewProfileOverrides(it.yaml),
                    if (profileId == null) readProfileOverride(it.id) else ConfigurationOverride(),
                )
            }
        }
        .flowOn(Dispatchers.IO)

    val uiState = combine(form, preview, ::Pair)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null to null)

    private val dnsGeneration = MutableStateFlow(0)

    @OptIn(ExperimentalCoroutinesApi::class)
    val dnsStatus = dnsGeneration.flatMapLatest {
        flow {
            if (profileId == null) {
                while (true) {
                    emit(dns.status())
                    delay(2_000)
                }
            }
        }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(), null)

    init {
        viewModelScope.launch {
            try {
                val (saved, global) = withContext(Dispatchers.IO) {
                    store.load(profileId) to if (profileId == null) ConfigurationOverride() else store.load()
                }
                val dnsSaved = if (profileId == null) dns.load() else null
                form.value = OverrideForm(
                    saved, global = global, savedDns = dnsSaved?.settings,
                    invalidDnsPreference = dnsSaved?.invalid == true,
                )
                if (profileId == null) selected.map { it?.id }.distinctUntilChanged().collect { id ->
                    form.update { current ->
                        current?.let { if (it.dnsSelectedId == id) it else it.copy(dnsSelectedId = id, draftDns = it.savedDns) }
                    }
                }
            } catch (e: IOException) {
                Timber.w(e, "Reading configuration overrides failed")
                _events.send(OverrideEvent.SaveFailed)
            }
        }
    }

    fun edit(value: ConfigurationOverride) {
        val current = form.value ?: return
        if (!current.saving) form.value = current.copy(draft = value)
    }

    fun editDns(settings: DnsSettings) {
        val current = form.value ?: return
        if (!current.saving) form.value = current.copy(draftDns = settings)
    }

    fun save(section: OverrideSection) {
        val current = form.value?.takeIf { it.canSave(section) } ?: return
        val candidate = current.draftFor(section)
        form.value = current.copy(saving = true)
        viewModelScope.launch {
            try {
                val persisted = withContext(Dispatchers.IO) {
                    if (section == OverrideSection.DNS_FALLBACK &&
                        (candidate.dnsFallback as? DnsFallbackOverride.Replace)?.geoIpCountry != null &&
                        !checkFallbackGeoIp()
                    ) null else store.saveSection(profileId, section, current.expected, candidate)
                }
                if (persisted == null) {
                    form.update { it?.copy(saving = false) }
                    _events.send(OverrideEvent.GeoIpUnavailable)
                    return@launch
                }
                form.update { it?.afterSectionSave(section, persisted) }
                _events.send(OverrideEvent.Saved)
            } catch (e: IOException) {
                Timber.w(e, "Saving configuration override failed")
                form.update { it?.copy(saving = false) }
                _events.send(OverrideEvent.SaveFailed)
            }
        }
    }

    private suspend fun readProfileOverride(id: Long): ConfigurationOverride? = try {
        store.load(id)
    } catch (e: IOException) {
        Timber.w(e, "Reading selected profile overrides failed")
        null
    }

    fun saveDns(displayedProfileId: Long?) {
        val current = form.value?.takeIf { it.canSaveDns && it.dnsSelectedId == displayedProfileId } ?: return
        val draft = current.draftDns?.normalized() ?: return
        form.value = current.copy(saving = true)
        viewModelScope.launch {
            val error = try {
                dns.save(draft, current.dnsSelectedId)
            } catch (e: IOException) {
                Timber.w(e, "Saving the DNS preference could not be confirmed")
                DnsIssue.SERVICE_UNAVAILABLE
            }
            dnsGeneration.value += 1
            if (error != null) {
                form.update { it?.copy(saving = false) }
                _events.send(OverrideEvent.DnsFailed(error))
            } else {
                val saved = draft.copy(profileId = current.dnsSelectedId.takeIf { draft.requiresProfile })
                form.update { it?.copy(savedDns = saved, draftDns = saved, invalidDnsPreference = false, saving = false) }
                _events.send(OverrideEvent.DnsSaved)
            }
        }
    }

    private data class PreviewSource(val id: Long, val name: String, val subscription: Boolean, val yaml: String)
}
