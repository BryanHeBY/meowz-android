package io.github.bryanheby.meowz.android.ui.screens.settings

import android.content.Context
import android.content.Intent
import androidx.compose.runtime.Immutable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import io.github.bryanheby.meowz.android.boot.StartOnBootPreference
import io.github.bryanheby.meowz.android.preference.ExitIpPreference
import io.github.bryanheby.meowz.android.preference.VpnNotificationStore
import io.github.bryanheby.meowz.android.preference.ThemeMode
import io.github.bryanheby.meowz.android.utils.Action
import io.github.bryanheby.meowz.android.preference.ThemeModePreference
import io.github.bryanheby.meowz.android.ui.util.AppVersions
import io.github.bryanheby.meowz.android.update.AppRelease
import io.github.bryanheby.meowz.android.update.isNewerVersion
import java.io.IOException
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import timber.log.Timber

@Immutable
data class SettingsUiState(
    val appVersion: String = "",
    val engineVersion: String = "",
    val showExitIp: Boolean = false,
    /** Settings' "Start on boot" switch: connect the VPN once the device boots. */
    val startOnBoot: Boolean = false,
    val vpnNotificationDetails: Boolean = true,
    val themeMode: ThemeMode = ThemeMode.SYSTEM,
    /** An update check is waiting on GitHub. */
    val checkingForUpdate: Boolean = false,
    /** A newer release the last check found, until the user answers its dialog. */
    val update: AppRelease? = null,
)

/**
 * Settings snackbars. A newer release is state
 * ([SettingsUiState.update]), so its dialog survives rotation.
 */
sealed interface SettingsEvent {
    data class UpToDate(val version: String) : SettingsEvent
    data class UpdateCheckFailed(val reason: String) : SettingsEvent
    data object NotificationPreferenceFailed : SettingsEvent
    data object BootPreferenceFailed : SettingsEvent
}

class SettingsViewModel(
    private val versions: AppVersions,
    private val exitIp: ExitIpPreference,
    private val theme: ThemeModePreference,
    private val startOnBoot: StartOnBootPreference,
    private val context: Context,
    /**
     * The newest GitHub release. Null in the Play build, which may only
     * update through Play: the route opens the store listing instead.
     */
    private val latestRelease: (suspend () -> AppRelease)?,
    private val installedVersion: String,
) : ViewModel() {

    private val versionPair = MutableStateFlow("" to "")
    private val checking = MutableStateFlow(false)
    private val bootPreferenceWrites = Mutex()
    private val notificationDetails = MutableStateFlow(VpnNotificationStore.default.detailsEnabled())

    private data class Switches(val exitIp: Boolean, val onBoot: Boolean, val details: Boolean)
    private val update = MutableStateFlow<AppRelease?>(null)

    private val _events = MutableSharedFlow<SettingsEvent>(extraBufferCapacity = 4)
    val events: SharedFlow<SettingsEvent> = _events.asSharedFlow()

    private val switches = combine(
        exitIp.enabled,
        startOnBoot.enabled,
        notificationDetails,
    ) { showExitIp, onBoot, details ->
        Switches(showExitIp == true, onBoot, details)
    }

    val uiState: StateFlow<SettingsUiState> = combine(
        versionPair,
        switches,
        checking,
        update,
        theme.mode,
    ) { (app, engine), (showExitIp, onBoot, details), isChecking, newer, mode ->
        SettingsUiState(
            appVersion = app,
            engineVersion = engine,
            showExitIp = showExitIp,
            startOnBoot = onBoot,
            vpnNotificationDetails = details,
            themeMode = mode,
            checkingForUpdate = isChecking,
            update = newer,
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), SettingsUiState())

    init {
        viewModelScope.launch { versionPair.value = versions.read() }
    }

    fun onShowExitIpChange(show: Boolean) = exitIp.set(show)

    fun onVpnNotificationDetailsChange(enabled: Boolean) {
        try {
            VpnNotificationStore.default.save(enabled)
            notificationDetails.value = enabled
            context.sendBroadcast(Intent(Action.NOTIFICATION_CHANGED).setPackage(context.packageName))
        } catch (e: IOException) {
            Timber.w(e, "Cannot save VPN notification mode")
            _events.tryEmit(SettingsEvent.NotificationPreferenceFailed)
        }
    }

    fun onThemeModeChange(mode: ThemeMode) = theme.set(mode)

    fun onStartOnBootChange(enabled: Boolean) = saveBootPreference(startOnBoot, enabled)

    private fun saveBootPreference(preference: StartOnBootPreference, enabled: Boolean) {
        viewModelScope.launch {
            try {
                bootPreferenceWrites.withLock {
                    withContext(Dispatchers.IO) { preference.set(enabled) }
                }
            } catch (failure: RuntimeException) {
                if (failure is kotlinx.coroutines.CancellationException) throw failure
                Timber.w(failure, "Cannot save startup setting")
                _events.tryEmit(SettingsEvent.BootPreferenceFailed)
            }
        }
    }

    /** A tap on "Check for updates"; ignored while a check is already running. */
    fun checkForUpdates() {
        val fetch = latestRelease ?: return
        if (checking.value) return
        checking.value = true
        viewModelScope.launch {
            try {
                val release = fetch()
                if (isNewerVersion(release.version, installedVersion)) {
                    update.value = release
                } else {
                    _events.tryEmit(SettingsEvent.UpToDate(installedVersion))
                }
            } catch (e: IOException) {
                Timber.w(e, "update check failed")
                _events.tryEmit(SettingsEvent.UpdateCheckFailed(e.message ?: e::class.java.simpleName))
            } finally {
                checking.value = false
            }
        }
    }

    fun onUpdateDialogClosed() {
        update.value = null
    }
}
