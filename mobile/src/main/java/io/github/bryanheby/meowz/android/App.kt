package io.github.bryanheby.meowz.android

import android.app.ActivityManager
import android.app.Application
import androidx.core.content.getSystemService
import io.github.bryanheby.meowz.android.editor.SoraTextMateBootstrap
import timber.log.Timber

class App : Application() {
    override fun onCreate() {
        super.onCreate()
        Timber.plant(Timber.DebugTree())
        AppGraph.init(this)
        AppGraph.backend.onAppCreate(this)

        // onCreate runs in every process, and the standard VPN service lives in :vpn.
        // Only the UI process needs the editor's TextMate registries.
        if (!isMainProcess()) return

        // Sora Editor TextMate registries are process-global; populate once.
        SoraTextMateBootstrap.init(this)
    }

    private fun isMainProcess(): Boolean {
        val name = currentProcessName() ?: return true
        return name == packageName
    }

    private fun currentProcessName(): String? {
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P) {
            return getProcessName()
        }
        val pid = android.os.Process.myPid()
        return getSystemService<ActivityManager>()
            ?.runningAppProcesses
            ?.firstOrNull { it.pid == pid }
            ?.processName
    }
}
