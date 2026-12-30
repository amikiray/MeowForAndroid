package io.github.meow.android

import android.app.Application
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import io.github.meow.android.common.Global
import io.github.meow.android.common.compat.currentProcessName
import io.github.meow.android.common.log.Log
import io.github.meow.android.remote.Remote
import io.github.meow.android.service.StatusProvider
import io.github.meow.android.service.util.requestQuickSettingsTileSync
import io.github.meow.android.service.util.sendServiceRecreated

@Suppress("unused")
class MainApplication : Application() {
    override fun attachBaseContext(base: Context?) {
        super.attachBaseContext(base)

        Global.init(this)
    }

    override fun onCreate() {
        super.onCreate()

        val processName = currentProcessName

        Log.d("Process $processName started")

        if (processName == packageName) {
            Remote.launch()
        } else {
            sendServiceRecreated()
            scheduleUncleanDeathTileSync()
        }
    }

    private fun scheduleUncleanDeathTileSync() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N || !StatusProvider.shouldStartClashOnBoot) {
            return
        }

        // If `service_running.lock` survived into a fresh `:background` process, the
        // previous process terminated without `Service.onDestroy()` (OOM/crash/update).
        // If no service restarts and no tile sync runs promptly, resync the active tile.
        val syncBefore = StatusProvider.tileSyncGeneration
        Handler(Looper.getMainLooper()).postDelayed({
            if (!StatusProvider.serviceRunning &&
                !StatusProvider.serviceStopping &&
                StatusProvider.shouldStartClashOnBoot &&
                StatusProvider.tileSyncGeneration == syncBefore
            ) {
                requestQuickSettingsTileSync(force = true)
            }
        }, UNCLEAN_DEATH_TILE_SYNC_DELAY_MS)
    }

    fun finalize() {
        Global.destroy()
    }

    companion object {
        private const val UNCLEAN_DEATH_TILE_SYNC_DELAY_MS = 500L
    }
}