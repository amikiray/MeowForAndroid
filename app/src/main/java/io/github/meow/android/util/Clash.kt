package io.github.meow.android.util

import android.content.Context
import android.content.Intent
import android.net.VpnService
import io.github.meow.android.common.compat.startForegroundServiceCompat
import io.github.meow.android.common.constants.Intents
import io.github.meow.android.common.util.intent
import io.github.meow.android.service.ClashService
import io.github.meow.android.service.PreferenceProvider
import io.github.meow.android.service.TunService
import io.github.meow.android.service.clash.module.CloseModule
import io.github.meow.android.service.store.ServiceStore
import io.github.meow.android.service.util.sendBroadcastSelf

sealed class StartClashResult {
    object Started : StartClashResult()
    object BackgroundStartBlocked : StartClashResult()
    data class VpnConsentRequired(val intent: Intent) : StartClashResult()
}

fun Context.startClashService(): StartClashResult {
    val startTun = ServiceStore(this).enableVpn

    val serviceIntent = if (startTun) {
        val vpnRequest = VpnService.prepare(this)
        if (vpnRequest != null)
            return StartClashResult.VpnConsentRequired(vpnRequest)

        TunService::class.intent
    } else {
        ClashService::class.intent
    }

    return if (startForegroundServiceCompat(serviceIntent) != null)
        StartClashResult.Started
    else
        StartClashResult.BackgroundStartBlocked
}

fun Context.stopClashService() {
    if (PreferenceProvider.isServiceProcess() && CloseModule.requestClose()) {
        return
    }

    sendBroadcastSelf(Intent(Intents.ACTION_CLASH_REQUEST_STOP))
}