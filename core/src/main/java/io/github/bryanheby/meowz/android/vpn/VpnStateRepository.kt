package io.github.bryanheby.meowz.android.vpn

import android.content.Context
import android.content.Intent
import io.github.bryanheby.meowz.android.aidl.MeowzAndroidConnection
import io.github.bryanheby.meowz.android.aidl.SessionStats
import io.github.bryanheby.meowz.android.aidl.TrafficStats
import io.github.bryanheby.meowz.android.aidl.VpnServiceSnapshot
import io.github.bryanheby.meowz.android.bg.BaseService
import io.github.bryanheby.meowz.android.bg.ForwardingControl
import io.github.bryanheby.meowz.android.net.ProxyProbeTransport
import io.github.bryanheby.meowz.android.preference.DnsIssue
import io.github.bryanheby.meowz.android.utils.Action
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Turns the AIDL service callbacks into flows the UI can collect.
 *
 * The binding stays activity-scoped, exactly as it was before: binding with
 * `BIND_AUTO_CREATE` from a process-lifetime owner would keep the `:vpn`
 * process alive forever.
 */
class VpnStateRepository(
    private val recorder: DailyTrafficRecorder = DailyTrafficRecorder(),
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
) : MeowzAndroidConnection.Callback, ProxyProbeTransport {

    private val connection = MeowzAndroidConnection(listenForBandwidth = true)

    /**
     * Records run one at a time, in callback order: the recorder derives deltas
     * from the previous sample, so concurrent or reordered records would lose
     * or double-count traffic.
     */
    private val recordDispatcher = Dispatchers.IO.limitedParallelism(1)

    private val _lifecycle = MutableStateFlow(VpnLifecycle())
    val lifecycle: StateFlow<VpnLifecycle> = _lifecycle.asStateFlow()

    private val _state = MutableStateFlow(BaseService.State.Idle)
    val state: StateFlow<BaseService.State> = _state.asStateFlow()

    private val _traffic = MutableStateFlow(TrafficStats())
    val traffic: StateFlow<TrafficStats> = _traffic.asStateFlow()

    private val _profileName = MutableStateFlow("")
    val profileName: StateFlow<String> = _profileName.asStateFlow()

    private val _hostedMode = MutableStateFlow<io.github.bryanheby.meowz.android.aidl.HostedVpnModeState?>(null)
    val hostedMode = _hostedMode.asStateFlow()

    private val _proxyForwarding = MutableStateFlow(true)
    val proxyForwarding = _proxyForwarding.asStateFlow()
    private val _overlayForwarding = MutableStateFlow(false)
    val overlayForwarding = _overlayForwarding.asStateFlow()

    override fun forwardingChanged(flags: Int) {
        _proxyForwarding.value = flags and ForwardingControl.PROXY != 0
        _overlayForwarding.value = flags and ForwardingControl.ZEROTIER != 0
    }

    suspend fun rustTierTrialUiSnapshot(observePeers: Boolean): String? =
        withContext(Dispatchers.IO) { connection.rustTierTrialSnapshot(observePeers) }

    @androidx.annotation.WorkerThread
    fun runRustTierTrialUiCommand(
        attachment: Long, selectionGeneration: Long, physicalEpoch: Long, command: String,
    ): String? = connection.rustTierTrialCommand(attachment, selectionGeneration, physicalEpoch, command)

    suspend fun applyZeroTier(): Int = withContext(Dispatchers.IO) { connection.applyZeroTier() }

    suspend fun setProxyForwarding(enabled: Boolean): Int =
        withContext(Dispatchers.IO) { connection.setProxyForwarding(enabled) }

    /** Service-reported failures, surfaced once each (snackbar, not state). */
    private val _messages = MutableSharedFlow<String>(extraBufferCapacity = 4)
    val messages: SharedFlow<String> = _messages.asSharedFlow()

    private val _serviceIssue = MutableStateFlow<String?>(null)
    val serviceIssue = _serviceIssue.asStateFlow()

    private val _dnsIssues = MutableSharedFlow<DnsIssue>(extraBufferCapacity = 4)
    val dnsIssues: SharedFlow<DnsIssue> = _dnsIssues.asSharedFlow()

    override fun dnsActivationRejected(issue: DnsIssue) {
        _dnsIssues.tryEmit(issue)
    }

    fun bind(context: Context) = connection.connect(context, this)

    fun unbind(context: Context) = connection.disconnect(context)

    /**
     * Re-reads the binder after a resume. The `:vpn` process can be killed while
     * the app is backgrounded, in which case the last state we saw is stale.
     */
    fun refresh() = connection.refresh()

    fun requestStop(context: Context) {
        context.sendBroadcast(Intent(Action.CLOSE).setPackage(context.packageName))
    }

    override fun lifecycleChanged(binding: Long, snapshot: VpnServiceSnapshot?, msg: String?) {
        val next = if (snapshot == null) {
            VpnLifecycle()
        } else {
            VpnLifecycle(
                state = BaseService.State.entries[snapshot.state],
                binding = binding,
                runId = snapshot.runId,
                profileId = snapshot.profileId,
                profileName = snapshot.profileName,
                controller = snapshot.controller,
                tunAddresses = snapshot.tunAddresses,
            )
        }
        if (next.session != null && next.session != _lifecycle.value.session) recorder.reset()
        val previousState = _lifecycle.value.state
        _hostedMode.value = snapshot?.hostedMode
        _lifecycle.value = next
        _state.value = next.state
        if (next.profileName.isNotEmpty()) _profileName.value = next.profileName
        if (!msg.isNullOrEmpty()) {
            _serviceIssue.value = msg
        } else if (next.state == BaseService.State.Connecting || next.state == BaseService.State.Connected) {
            if (snapshot?.hostedMode?.let { it.proxyFailure != null || it.systemFailure != null } != true) {
                _serviceIssue.value = null
            }
        } else if (snapshot != null && next.state == BaseService.State.Stopped &&
            previousState == BaseService.State.Stopping
        ) {
            _serviceIssue.value = null
        }
        if (!msg.isNullOrEmpty()) _messages.tryEmit(msg)
    }

    override fun trafficUpdated(profileId: Long, stats: TrafficStats) {
        _traffic.value = stats
        scope.launch(recordDispatcher) { recorder.record(stats) }
    }

    override fun trafficPersisted(profileId: Long) = Unit

    override fun probe(id: Long, proxy: String, kind: String, arg: String): String =
        connection.probeProxy(id, proxy, kind, arg)

    override fun cancel(id: Long) = connection.cancelProxyProbe(id)

    fun applyDnsSettings(settings: String, selectedId: Long): String? = connection.setDnsSettings(settings, selectedId)

    fun dnsStatus(): String? = connection.dnsStatus()

    /** See [MeowzAndroidConnection.sessionStats]; a binder call, so not on Main. */
    fun sessionStats(): SessionStats? = connection.sessionStats()
}
