package io.github.meow.android

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import io.github.meow.android.common.log.Log
import io.github.meow.android.remote.StatusClient
import io.github.meow.android.service.StatusProvider
import io.github.meow.android.service.util.requestQuickSettingsTileSync
import io.github.meow.android.util.StartClashResult
import io.github.meow.android.util.startClashService

class RestartReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED -> {
                val appContext = context.applicationContext
                if (!StatusProvider.shouldStartClashOnBoot) {
                    appContext.requestQuickSettingsTileSync(force = true)
                    return
                }

                var started = false
                runCatching {
                    when (context.startClashService()) {
                        StartClashResult.Started -> started = true
                        StartClashResult.BackgroundStartBlocked ->
                            Log.w("RestartReceiver: background service start blocked")
                        is StartClashResult.VpnConsentRequired ->
                            Log.w("RestartReceiver: VPN consent required; cannot auto-start")
                    }
                }.onFailure {
                    Log.w("RestartReceiver: startClashService failed: $it", it)
                }

                if (!started) {
                    // Clear the stale boot marker unless another path (e.g. Always-on VPN)
                    // already started the service, so a failed update auto-start does not
                    // unexpectedly restart Clash on a later reboot.
                    if (!StatusClient(appContext).status().running) {
                        StatusProvider.shouldStartClashOnBoot = false
                    }
                    appContext.requestQuickSettingsTileSync(force = true)
                }
            }
        }
    }
}
