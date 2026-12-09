package io.github.meow.android.util

import android.content.Context
import android.content.Intent
import android.net.VpnService
import io.github.meow.android.common.compat.startForegroundServiceCompat
import io.github.meow.android.common.constants.Intents
import io.github.meow.android.common.util.intent
import io.github.meow.android.design.store.UiStore
import io.github.meow.android.service.ClashService
import io.github.meow.android.service.TunService
import io.github.meow.android.service.util.sendBroadcastSelf

fun Context.startClashService(): Intent? {
    val startTun = UiStore(this).enableVpn

    if (startTun) {
        val vpnRequest = VpnService.prepare(this)
        if (vpnRequest != null)
            return vpnRequest

        startForegroundServiceCompat(TunService::class.intent)
    } else {
        startForegroundServiceCompat(ClashService::class.intent)
    }

    return null
}

fun Context.stopClashService() {
    sendBroadcastSelf(Intent(Intents.ACTION_CLASH_REQUEST_STOP))
}