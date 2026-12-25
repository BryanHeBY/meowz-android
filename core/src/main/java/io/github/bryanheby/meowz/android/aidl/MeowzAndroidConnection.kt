package io.github.bryanheby.meowz.android.aidl

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import android.os.RemoteException
import io.github.bryanheby.meowz.android.bg.ForwardingControl
import io.github.bryanheby.meowz.android.diagnostics.FaultDiagnostics
import io.github.bryanheby.meowz.android.diagnostics.FaultKind
import io.github.bryanheby.meowz.android.diagnostics.FaultProcess
import io.github.bryanheby.meowz.android.preference.DnsIssue
import java.io.IOException
import timber.log.Timber

class MeowzAndroidConnection(private val listenForBandwidth: Boolean = false) : ServiceConnection {

    interface Callback {
        fun lifecycleChanged(binding: Long, snapshot: VpnServiceSnapshot?, msg: String?)
        fun trafficUpdated(profileId: Long, stats: TrafficStats)
        fun trafficPersisted(profileId: Long)
        fun forwardingChanged(flags: Int)
        fun dnsActivationRejected(issue: DnsIssue)
    }

    private var callback: Callback? = null
    // Volatile: proxy probes read it from IO threads.
    @Volatile private var service: IMeowzAndroidService? = null
    private var attachment: Attachment? = null
    private var generation = 0L
    private var bound = false
    private var bindContext: Context? = null

    private inner class Attachment(val generation: Long) : IMeowzAndroidServiceCallback.Stub() {
        private var revision = -1L
        private var messageRevision = -1L

        override fun stateChanged(snapshot: VpnServiceSnapshot?, msg: String?) =
            withAttachment { if (snapshot != null) publish(snapshot, msg) }

        override fun trafficUpdated(profileId: Long, stats: TrafficStats?) =
            withAttachment { if (stats != null) callback?.trafficUpdated(profileId, stats) }

        override fun trafficPersisted(profileId: Long) =
            withAttachment { callback?.trafficPersisted(profileId) }

        override fun forwardingChanged(flags: Int) =
            withAttachment { callback?.forwardingChanged(flags) }

        override fun dnsActivationRejected(issue: String) =
            withAttachment { callback?.dnsActivationRejected(DnsIssue.fromWire(issue)) }

        fun publish(snapshot: VpnServiceSnapshot, msg: String? = null) {
            if (snapshot.revision < revision) return
            val newMessage = !msg.isNullOrEmpty() && messageRevision != snapshot.revision
            if (snapshot.revision == revision && !newMessage) return
            revision = snapshot.revision
            if (newMessage) messageRevision = revision
            callback?.lifecycleChanged(generation, snapshot, msg.takeIf { newMessage })
        }

        private inline fun withAttachment(block: () -> Unit) {
            synchronized(this@MeowzAndroidConnection) {
                if (attachment === this) block()
            }
        }
    }

    @Synchronized
    fun connect(context: Context, callback: Callback) {
        this.callback = callback
        if (bound) return
        bindContext = context
        val intent = Intent(context, io.github.bryanheby.meowz.android.bg.VpnService::class.java)
            .setAction(io.github.bryanheby.meowz.android.utils.Action.SERVICE)
        bound = try {
            context.bindService(intent, this, Context.BIND_AUTO_CREATE)
        } catch (e: SecurityException) {
            // A :vpn launch failure only returns false; the bind throws
            // when it is denied outright. Either way nothing is bound.
            Timber.w(e, "bindService refused")
            false
        }
    }

    @Synchronized
    fun disconnect(context: Context) {
        bindContext = null
        val previous = attachment
        val remote = service
        detach()
        if (previous != null) try {
            remote?.unregisterCallback(previous)
        } catch (_: RemoteException) { }
        if (bound) context.unbindService(this)
        bound = false
        callback = null
    }

    @Synchronized
    override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
        if (!bound) return
        val remote = IMeowzAndroidService.Stub.asInterface(binder) ?: return
        val current = Attachment(++generation)
        service = remote
        attachment = current
        try {
            remote.registerCallback(current)
            if (listenForBandwidth) remote.startListeningForBandwidth(current, 1000)
            callback?.forwardingChanged(remote.forwardingFlags)
            current.publish(remote.lifecycle)
        } catch (e: RemoteException) {
            Timber.w(e)
            detach()
        }
    }

    @Synchronized
    override fun onServiceDisconnected(name: ComponentName?) {
        if (!bound) return
        FaultDiagnostics.record(FaultProcess.UI, FaultKind.VPN_BINDER_LOST)
        detach()
        // The binding stays registered. Android calls onServiceConnected
        // again when the service process is available.
    }

    @Synchronized
    override fun onBindingDied(name: ComponentName?) {
        val context = bindContext ?: return
        val listener = callback ?: return
        disconnect(context)
        connect(context, listener)
    }

    @Synchronized
    fun refresh() {
        val remote = service ?: return
        try {
            attachment?.publish(remote.lifecycle)
        } catch (e: RemoteException) {
            Timber.w(e)
            detach()
        }
    }

    private fun detach() {
        attachment = null
        service = null
        callback?.forwardingChanged(0)
        callback?.lifecycleChanged(++generation, null, null)
    }

    /**
     * Runs one proxy-detail probe in `:vpn` and returns its JSON answer,
     * blocking until it ends. Throws [IOException] when the service is not
     * bound or its process died mid-probe.
     */
    fun probeProxy(id: Long, proxy: String, kind: String, arg: String): String {
        val service = service ?: throw IOException("the VPN service is not bound")
        return try {
            service.probeProxy(id, proxy, kind, arg)
        } catch (e: RemoteException) {
            throw IOException("the VPN service went away", e)
        } ?: throw IOException("the VPN service gave no answer")
    }

    fun cancelProxyProbe(id: Long) {
        try {
            service?.cancelProxyProbe(id)
        } catch (_: RemoteException) {
            // Gone with its process, and its probes with it.
        }
    }

    /** Saves the DNS preference and applies it to a matching running session. */
    fun setDnsSettings(settings: String, selectedId: Long): String? {
        val service = service ?: throw IOException("The VPN service is unavailable")
        return try {
            service.setDnsSettings(settings, selectedId)
        } catch (e: RemoteException) {
            throw IOException("Could not confirm the DNS change", e)
        }
    }

    fun dnsStatus(): String? = try {
        service?.dnsStatus
    } catch (_: RemoteException) {
        null
    }

    fun rustTierTrialSnapshot(observePeers: Boolean): String? {
        val bound = service ?: return null
        return try {
            bound.getRustTierTrialSnapshot(observePeers)?.takeIf { service === bound }
        } catch (_: RemoteException) {
            null
        }
    }

    fun rustTierTrialCommand(
        attachment: Long, selectionGeneration: Long, physicalEpoch: Long, commandJson: String,
    ): String? {
        val bound = service ?: return null
        return try {
            bound.runRustTierTrialCommand(attachment, selectionGeneration, physicalEpoch, commandJson)
                ?.takeIf { service === bound }
        } catch (_: RemoteException) {
            null
        }
    }

    fun applyZeroTier(): Int = callForwarding { applyZeroTier() }

    fun setProxyForwarding(enabled: Boolean): Int = callForwarding { setProxyForwarding(enabled) }

    private inline fun callForwarding(call: IMeowzAndroidService.() -> Int): Int = try {
        service?.call() ?: ForwardingControl.OFFLINE
    } catch (_: RemoteException) {
        // Do not report success or restart automatically on lost IPC.
        ForwardingControl.FAILED
    }

    /** The running session's stats; null when no VPN runs or `:vpn` is not bound. */
    fun sessionStats(): SessionStats? = try {
        service?.sessionStats
    } catch (_: RemoteException) {
        // Gone with its process, and the session with it.
        null
    }
}
