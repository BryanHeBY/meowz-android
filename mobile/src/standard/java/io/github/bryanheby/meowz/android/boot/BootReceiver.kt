package io.github.bryanheby.meowz.android.boot

import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import io.github.bryanheby.meowz.android.Core
import io.github.bryanheby.meowz.android.MainActivity
import io.github.bryanheby.meowz.android.R
import io.github.bryanheby.meowz.android.core.BuildConfig as CoreBuildConfig
import io.github.bryanheby.meowz.android.bg.VpnService
import io.github.bryanheby.meowz.android.tile.StartRoute
import io.github.bryanheby.meowz.android.tile.TileConnectActivity
import io.github.bryanheby.meowz.android.tile.startRoute
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import timber.log.Timber
import io.github.bryanheby.meowz.android.core.R as CoreR

/**
 * Boot runs after first unlock in :vpn. The old component retains the proxy
 * opt-in across upgrades. The second component wakes the same process for
 * RT-only and defers to the old component when both are enabled.
 */
open class BootReceiver : BroadcastReceiver() {
    protected open val rustTierOnlyReceiver = false

    override fun onReceive(context: Context, intent: Intent) {
        // Not exported, so only the system can reach it; the check keeps the
        // start to boot should another action join the filter.
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return
        if (rustTierOnlyReceiver && StartOnBoot.isEnabled(context)) return
        val pending = goAsync()
        val app = context.applicationContext
        scope.launch {
            try {
                start(app)
            } catch (e: Exception) {
                Timber.w(e, "BootReceiver: start on boot failed")
                runCatching { notifyConnect(app, BootTargets(false, false), configureRustTier = false) }
                    .onFailure { Timber.w("BootReceiver: could not display startup failure") }
            } finally {
                pending.finish()
            }
        }
    }

    private fun start(context: Context) {
        val wantsProxy = StartOnBoot.isEnabled(context)
        val proxy = wantsProxy && Core.currentProfile != null
        val wantsRustTier = CoreBuildConfig.RUSTTIER_PRIVATE_TRIAL && StartOnBoot.isEnabled(context, rustTier = true)
        val targets = BootTargets(proxy, wantsRustTier && VpnService.hasRustTierBootNetwork(context))
        val needsRustTierSetup = wantsRustTier && !targets.rustTier
        android.util.Log.i("MeowzBoot", "proxyEnabled=$wantsProxy proxyReady=${targets.proxy} " +
            "rustTierEnabled=$wantsRustTier rustTierReady=${targets.rustTier}")
        if (targets.any) {
            val accepted = runCatching { android.net.VpnService.prepare(context) == null }.getOrDefault(false)
            val started = when (bootStart(targets.any, accepted)) {
                BootStart.Connect -> VpnService.startOnBoot(context, targets.proxy, targets.rustTier)
                BootStart.AskToConnect, BootStart.Skip -> false
            }
            if (!started) {
                notifyConnect(context, targets, configureRustTier = false)
                return
            }
        }
        if (needsRustTierSetup) notifyConnect(context, BootTargets(false, false), configureRustTier = true)
    }

    private fun notifyConnect(context: Context, targets: BootTargets, configureRustTier: Boolean) {
        val manager = NotificationManagerCompat.from(context)
        // Covers a POST_NOTIFICATIONS refusal on Android 13+ too.
        if (!manager.areNotificationsEnabled()) {
            Timber.i("BootReceiver: could not connect; notifications are off")
            return
        }
        manager.createNotificationChannel(
            NotificationChannelCompat.Builder(CHANNEL_ID, NotificationManagerCompat.IMPORTANCE_DEFAULT)
                .setName(context.getString(R.string.settings_boot_notification_channel))
                .setShowBadge(false)
                .build(),
        )
        val connect = PendingIntent.getActivity(
            context,
            0,
            (if (configureRustTier || !targets.any) Intent(context, MainActivity::class.java)
            else Intent(context, TileConnectActivity::class.java)
                .putExtra(TileConnectActivity.BOOT_START, true)
                .putExtra(TileConnectActivity.BOOT_PROXY, targets.proxy)
                .putExtra(TileConnectActivity.BOOT_RUST_TIER, targets.rustTier))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(CoreR.drawable.ic_stat_meowz_android)
            .setContentTitle(context.getString(R.string.boot_connect_title))
            .setContentText(context.getString(
                if (CoreBuildConfig.RUSTTIER_PRIVATE_TRIAL && configureRustTier)
                    R.string.boot_rusttier_setup else R.string.boot_connect_text,
            ))
            .setCategory(NotificationCompat.CATEGORY_ERROR)
            .setContentIntent(connect)
            .setAutoCancel(true)
            .build()
        // The platform notify, as ServiceNotification's: the compat one wants
        // a POST_NOTIFICATIONS check lint can see, and areNotificationsEnabled
        // above already is that check.
        context.getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, notification)
    }

    private companion object {
        const val CHANNEL_ID = "start-on-boot"

        /** `ServiceNotification` (the VPN's own) uses 1. */
        const val NOTIFICATION_ID = 2

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }
}

class RustTierBootReceiver : BootReceiver() {
    override val rustTierOnlyReceiver = true
}

private data class BootTargets(val proxy: Boolean, val rustTier: Boolean) {
    val any get() = proxy || rustTier
}

/** What a boot does with the VPN. */
internal enum class BootStart {
    /** Start it in the background, as the tile does. */
    Connect,

    /** Consent needs the user: post a notification that leads to it. */
    AskToConnect,

    /** Nothing to connect with; only picking a profile in the app helps. */
    Skip,
}

/** The tile's order of checks ([startRoute]): a missing profile wins over missing consent. */
internal fun bootStart(hasProfile: Boolean, hasConsent: Boolean): BootStart =
    when (startRoute(hasProfile, hasConsent)) {
        StartRoute.Direct -> BootStart.Connect
        StartRoute.Consent -> BootStart.AskToConnect
        StartRoute.OpenApp -> BootStart.Skip
    }
