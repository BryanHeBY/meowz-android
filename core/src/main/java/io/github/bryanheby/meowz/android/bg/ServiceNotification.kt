package io.github.bryanheby.meowz.android.bg

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import io.github.bryanheby.meowz.android.core.MeowzAndroidCore
import io.github.bryanheby.meowz.android.core.R
import io.github.bryanheby.meowz.android.preference.VpnNotificationStore
import io.github.bryanheby.meowz.android.utils.Action
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import timber.log.Timber

/**
 * The ongoing notification that makes the VPN a foreground service: profile
 * name, live ↑/↓ speed and session totals, a Stop action, and a tap that opens the app.
 *
 * Owned by [BaseService] and only touched from the main thread: created and
 * put in the foreground at the top of the first start, told about state
 * changes, and destroyed at the end of every stop except a restart's — a
 * restart (reload, profile switch) keeps it, and the service with it in the
 * foreground, across the gap where no VPN runs.
 */
class ServiceNotification(
    private val service: Service,
    channelId: String = CHANNEL_ID,
) {
    companion object {
        const val CHANNEL_ID = "service-vpn"

        fun ensureChannel(context: Context, channelId: String = CHANNEL_ID) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val manager = context.getSystemService(NotificationManager::class.java)
                manager.createNotificationChannel(NotificationChannel(
                    channelId, context.getString(R.string.notification_channel_vpn),
                    NotificationManager.IMPORTANCE_LOW,
                ).apply { setShowBadge(false) })
            }
        }
        private const val NOTIFICATION_ID = 1
        private const val REFRESH_MILLIS = 1000L
    }

    private val notificationManager = service.getSystemService(NotificationManager::class.java)
    private val power = service.getSystemService(PowerManager::class.java)
    private val scope = CoroutineScope(Dispatchers.Main.immediate + SupervisorJob())
    private var ticker: Job? = null
    private var connected = false
    private var connectedAt = 0L
    private var traffic: NotificationTraffic? = null
    private var profileName = ""
    private var detailsEnabled = VpnNotificationStore.default.detailsEnabled()

    private val builder = NotificationCompat.Builder(service, channelId)
        .setSmallIcon(R.drawable.ic_stat_meowz_android)
        .setContentTitle(service.getText(R.string.app_name))
        .setContentText(service.getText(R.string.notification_connecting))
        .setCategory(NotificationCompat.CATEGORY_SERVICE)
        // The pre-O stand-in for the channel's LOW importance.
        .setPriority(NotificationCompat.PRIORITY_LOW)
        .setOngoing(true)
        .setSilent(true)
        .setOnlyAlertOnce(true)
        .setShowWhen(false)
        // A once-a-second ticker has no business buzzing a paired watch.
        .setLocalOnly(true)
        // Android 12+ may hold an FGS notification back for ~10 s; whether
        // traffic is being tunnelled should be visible the moment it is.
        .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
        // :core cannot name :mobile's MainActivity. The launcher intent finds
        // it and, like the launcher, brings an existing task forward.
        .setContentIntent(
            runCatching {
                service.packageManager.getLaunchIntentForPackage(service.packageName)
            }.getOrNull()?.let {
                PendingIntent.getActivity(service, 0, it, PendingIntent.FLAG_IMMUTABLE)
            },
        )
        // Package-scoped because BaseService registers its close receiver
        // RECEIVER_NOT_EXPORTED; the PendingIntent sends as this app.
        .addAction(
            0,
            service.getText(R.string.notification_stop),
            PendingIntent.getBroadcast(
                service,
                0,
                Intent(Action.CLOSE).setPackage(service.packageName),
                PendingIntent.FLAG_IMMUTABLE,
            ),
        )

    // Nobody reads the speed with the screen off, so the ticker sleeps rather
    // than wake :vpn and the notification service every second.
    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == Action.NOTIFICATION_CHANGED) {
                detailsEnabled = VpnNotificationStore.default.detailsEnabled()
                refreshContent()
            }
            updateTicker()
        }
    }

    init {
        ensureChannel(service, channelId)
        ContextCompat.registerReceiver(
            service,
            screenReceiver,
            IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_SCREEN_OFF)
                addAction(Action.NOTIFICATION_CHANGED)
            },
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
    }

    /**
     * Posts the notification and promotes the service to the foreground, or
     * only replaces the notification if a restart left it there.
     *
     * Every start must reach this: callers use startForegroundService, whose
     * watchdog kills `:vpn` unless startForeground() follows within seconds.
     * It never throws. The platform answers the watchdog once the
     * FOREGROUND_SERVICE permission and the manifest's type check out — both
     * static — and only then applies the type and background-start policies,
     * so a refusal here costs the foreground priority, never the VPN.
     *
     * A repeat while still in the foreground is harmless: if the
     * background-start policy refuses it, the platform throws (caught below)
     * but leaves the service where it was. It is not skipped on the belief
     * that the service is still there, because that belief can be stale — a
     * "Restricted" battery setting demotes the service without telling it,
     * and a start that then finds it in the background arms the watchdog.
     */
    fun startForeground() {
        // systemExempted is the type Android documents for VPN apps (it holds
        // while the user's VPN consent stands) and, unlike specialUse, needs
        // no Play Console justification. API 29-33 do not check the type.
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SYSTEM_EXEMPTED
        } else {
            0
        }
        try {
            ServiceCompat.startForeground(service, NOTIFICATION_ID, builder.build(), type)
        } catch (e: Exception) {
            // e.g. ForegroundServiceStartNotAllowedException, or a
            // SecurityException once another VPN app has taken the consent. A
            // first start then runs without foreground priority; a repeat
            // keeps the foreground it had.
            Timber.w(e, "startForeground refused")
        }
    }

    /** The profile is only looked up after the start has been answered. */
    fun setProfileName(name: String) {
        profileName = name
        refreshContent()
    }

    private fun refreshContent() {
        builder.setContentTitle(if (detailsEnabled && profileName.isNotEmpty()) profileName
            else service.getString(R.string.app_name))
        val snapshot = traffic
        if (connected && detailsEnabled && snapshot != null) {
            val totals = service.getString(
                R.string.notification_proxy_totals, snapshot.uploaded, snapshot.downloaded,
            )
            builder.setContentText(service.getString(
                R.string.notification_compact_traffic, snapshot.speed, snapshot.combined,
            ))
                .setSubText(totals)
                .setStyle(NotificationCompat.BigTextStyle().bigText(
                    "${snapshot.speed}\n$totals\n" +
                        service.getString(R.string.notification_connected_duration, snapshot.elapsed),
                ))
        } else {
            builder.setSubText(null).setStyle(null)
            when {
                !connected -> builder.setContentText(service.getText(R.string.notification_connecting))
                detailsEnabled -> builder.setContentText(Speed.IDLE.text)
                else -> builder.setContentText(service.getText(R.string.notification_vpn_active))
            }
        }
        post()
    }

    /** A restart is underway: neither speed nor the old session totals apply. */
    fun showConnecting() {
        connected = false
        traffic = null
        updateTicker()
        refreshContent()
    }

    fun onStateChanged(state: io.github.bryanheby.meowz.android.vpn.ServiceState) {
        val nowConnected = state == io.github.bryanheby.meowz.android.vpn.ServiceState.Connected
        if (nowConnected == connected) return
        connected = nowConnected
        connectedAt = if (connected) SystemClock.elapsedRealtime() else 0L
        traffic = null
        // Do not leave stale totals after a stop or restart.
        refreshContent()
        updateTicker()
    }

    fun destroy() {
        scope.cancel()
        service.unregisterReceiver(screenReceiver)
        service.stopForeground(Service.STOP_FOREGROUND_REMOVE)
        // stopForeground() does nothing if startForeground() was refused, and
        // the updates were then posted as an ordinary notification.
        notificationManager.cancel(NOTIFICATION_ID)
    }

    private fun updateTicker() {
        val run = connected && detailsEnabled && power.isInteractive
        if (run == (ticker != null)) return
        if (run) {
            ticker = scope.launch { tick() }
        } else {
            ticker?.cancel()
            ticker = null
        }
    }

    private suspend fun tick() {
        val meter = SpeedMeter()
        while (true) {
            val tx = MeowzAndroidCore.nativeGetUploadTraffic()
            val rx = MeowzAndroidCore.nativeGetDownloadTraffic()
            val now = SystemClock.elapsedRealtime()
            val speed = meter.sample(tx = tx, rx = rx, nowMillis = now)
            val sample = NotificationTraffic.from(speed ?: Speed.IDLE, tx, rx, now - connectedAt)
            if (sample != traffic) {
                traffic = sample
                refreshContent()
            }
            delay(REFRESH_MILLIS)
        }
    }

    private fun post() {
        // Without POST_NOTIFICATIONS (Android 13+) the notification only shows
        // in the task manager; don't rebuild and re-post it every second for
        // nobody.
        if (!NotificationManagerCompat.from(service).areNotificationsEnabled()) return
        notificationManager.notify(NOTIFICATION_ID, builder.build())
    }
}
