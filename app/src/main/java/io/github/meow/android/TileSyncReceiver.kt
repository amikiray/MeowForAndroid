package io.github.meow.android

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import io.github.meow.android.common.log.Log
import io.github.meow.android.common.util.componentName
import io.github.meow.android.service.StatusProvider
import io.github.meow.android.service.util.requestQuickSettingsTileSync
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Resynchronizes the Quick Settings tile after app updates or device boot, when Android
 * terminates the previous process without invoking Service.onDestroy() and SystemUI can
 * otherwise retain a stale ACTIVE tile state.
 */
class TileSyncReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            Intent.ACTION_MY_PACKAGE_REPLACED, Intent.ACTION_BOOT_COMPLETED -> {
                val appContext = context.applicationContext

                // Only clear the persisted boot marker when auto-restart is disabled;
                // otherwise RestartReceiver owns reading it for the same broadcast.
                if (!StatusProvider.serviceRunning && !isAutoRestartEnabled(appContext)) {
                    StatusProvider.shouldStartClashOnBoot = false
                }

                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) {
                    return
                }

                val syncBefore = StatusProvider.tileSyncGeneration
                appContext.requestQuickSettingsTileSync(force = true)

                // SystemUI processes PACKAGE_REPLACED / boot initialization concurrently
                // and can drop an immediate requestListeningState() before indexing the
                // TileService. Wait briefly for a real tile sync, finishing immediately
                // once TileService confirms onStartListening() or retrying once on timeout.
                val pendingResult = goAsync()
                val finished = AtomicBoolean(false)
                lateinit var retryTask: Runnable
                lateinit var onSynced: Runnable

                fun finishOnce() {
                    if (finished.compareAndSet(false, true)) {
                        StatusProvider.removeTileSyncListener(onSynced)
                        mainHandler.removeCallbacks(retryTask)
                        pendingResult.finish()
                    }
                }

                onSynced = Runnable {
                    if (StatusProvider.tileSyncGeneration != syncBefore) {
                        finishOnce()
                    }
                }

                retryTask = Runnable {
                    try {
                        if (StatusProvider.tileSyncGeneration == syncBefore) {
                            Log.d("TileSyncReceiver: retrying tile sync after ${intent.action}")
                            appContext.requestQuickSettingsTileSync(force = true)
                        }
                    } finally {
                        finishOnce()
                    }
                }

                StatusProvider.addTileSyncListener(onSynced)
                if (StatusProvider.tileSyncGeneration != syncBefore) {
                    finishOnce()
                } else {
                    mainHandler.postDelayed(retryTask, SYNC_RETRY_DELAY_MS)
                }
            }
        }
    }

    private fun isAutoRestartEnabled(context: Context): Boolean {
        val status = context.packageManager.getComponentEnabledSetting(
            RestartReceiver::class.componentName
        )
        return status == PackageManager.COMPONENT_ENABLED_STATE_ENABLED
    }

    companion object {
        private const val SYNC_RETRY_DELAY_MS = 1_500L
        private val mainHandler = Handler(Looper.getMainLooper())
    }
}
