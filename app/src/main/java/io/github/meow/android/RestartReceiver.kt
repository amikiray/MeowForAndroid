package io.github.meow.android

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import io.github.meow.android.common.log.Log
import io.github.meow.android.service.StatusProvider
import io.github.meow.android.util.StartClashResult
import io.github.meow.android.util.startClashService

class RestartReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED -> {
                if (!StatusProvider.shouldStartClashOnBoot)
                    return

                runCatching {
                    when (context.startClashService()) {
                        StartClashResult.Started -> Unit
                        StartClashResult.BackgroundStartBlocked ->
                            Log.w("RestartReceiver: background service start blocked")
                        is StartClashResult.VpnConsentRequired ->
                            Log.w("RestartReceiver: VPN consent required; cannot auto-start")
                    }
                }.onFailure {
                    Log.w("RestartReceiver: startClashService failed: $it", it)
                }
            }
        }
    }
}