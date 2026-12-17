package io.github.meow.android.service.util

import android.content.Context
import android.content.Intent
import android.os.Build
import android.service.quicksettings.TileService
import io.github.meow.android.common.constants.Components
import io.github.meow.android.common.constants.Intents
import io.github.meow.android.common.constants.Permissions
import io.github.meow.android.service.StatusProvider
import java.util.*

fun Context.sendBroadcastSelf(intent: Intent) {
    // State changes and stop commands must reach the UI promptly even when
    // its process is cached; otherwise they can be delayed by hundreds of milliseconds.
    sendBroadcast(
        intent
            .setPackage(this.packageName)
            .addFlags(Intent.FLAG_RECEIVER_FOREGROUND),
        Permissions.RECEIVE_SELF_BROADCASTS
    )
}

private fun Context.syncQuickSettingsTile() {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N && !StatusProvider.hasObservers()) {
        runCatching {
            TileService.requestListeningState(this, Components.TILE_SERVICE)
        }
    }
}

fun Context.sendProfileChanged(uuid: UUID) {
    val intent = Intent(Intents.ACTION_PROFILE_CHANGED)
        .putExtra(Intents.EXTRA_UUID, uuid.toString())

    sendBroadcastSelf(intent)
}

fun Context.sendProfileLoaded(uuid: UUID) {
    StatusProvider.notifyProfileLoaded(StatusProvider.currentProfile)
    syncQuickSettingsTile()

    val intent = Intent(Intents.ACTION_PROFILE_LOADED)
        .putExtra(Intents.EXTRA_UUID, uuid.toString())

    sendBroadcastSelf(intent)
}

fun Context.sendOverrideChanged() {
    val intent = Intent(Intents.ACTION_OVERRIDE_CHANGED)

    sendBroadcastSelf(intent)
}

fun Context.sendServiceRecreated() {
    sendBroadcastSelf(Intent(Intents.ACTION_SERVICE_RECREATED))
}

fun Context.sendClashStarted() {
    StatusProvider.notifyStarted()
    syncQuickSettingsTile()

    sendBroadcastSelf(Intent(Intents.ACTION_CLASH_STARTED))
}

fun Context.sendClashStopped(reason: String?) {
    StatusProvider.notifyStopped(reason)
    syncQuickSettingsTile()

    sendBroadcastSelf(
        Intent(Intents.ACTION_CLASH_STOPPED).putExtra(
            Intents.EXTRA_STOP_REASON,
            reason
        )
    )
}
