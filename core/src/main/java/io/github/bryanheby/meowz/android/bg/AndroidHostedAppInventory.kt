package io.github.bryanheby.meowz.android.bg

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager

/** PackageManager distinguishes retained uninstall records from invisible or unknown names. */
@Suppress("DEPRECATION")
internal fun hostedAppInventory(context: Context): HostedAppInventory {
    val manager = context.packageManager
    return HostedAppInventory(
        userUid = android.os.Process.myUid(),
        packageIdentity = { name ->
            try {
                val info = manager.getPackageInfo(name, 0)
                info.applicationInfo?.takeIf { it.flags and ApplicationInfo.FLAG_INSTALLED != 0 }
                    ?.let { HostedPackageIdentity(it.uid, info.sharedUserId) }
            } catch (_: PackageManager.NameNotFoundException) {
                null
            } catch (_: SecurityException) {
                null
            }
        },
        packagesForUid = { uid ->
            try {
                manager.getPackagesForUid(uid)?.toSet()
            } catch (_: SecurityException) {
                null
            }
        },
        missingReason = { name ->
            try {
                val info = manager.getApplicationInfo(name, PackageManager.MATCH_UNINSTALLED_PACKAGES)
                if (info.flags and ApplicationInfo.FLAG_INSTALLED == 0) HostedAppCaptureIssue.ConfirmedUninstalled
                else HostedAppCaptureIssue.UnverifiedUid
            } catch (_: PackageManager.NameNotFoundException) {
                HostedAppCaptureIssue.MissingOrInvisible
            } catch (_: SecurityException) {
                HostedAppCaptureIssue.UnverifiedUid
            }
        },
        visibleInstalledPackages = {
            try {
                manager.getInstalledApplications(0).asSequence()
                    .filter { it.flags and ApplicationInfo.FLAG_INSTALLED != 0 }
                    .associate { it.packageName to it.uid }
            } catch (_: SecurityException) {
                emptyMap()
            }
        },
    )
}

/** Local picker diagnostics use the same scope resolver as VPN preparation. */
fun hostedAppCaptureIssues(context: Context, mode: String, packages: Set<String>): Map<String, HostedAppCaptureIssue> =
    hostedInventoryCapture(VpnAppCapture.normalised(mode, packages), null, hostedAppInventory(context)).proxyIssues
