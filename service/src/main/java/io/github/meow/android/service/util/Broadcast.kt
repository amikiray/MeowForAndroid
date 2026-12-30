package io.github.meow.android.service.util

import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.service.quicksettings.TileService
import androidx.annotation.RequiresApi
import io.github.meow.android.common.constants.Components
import io.github.meow.android.common.constants.Intents
import io.github.meow.android.common.constants.Permissions
import io.github.meow.android.service.StatusProvider
import java.util.*

private const val TILE_SYNC_COALESCE_MS = 300L
private val tileSyncHandler = Handler(Looper.getMainLooper())
private val tileSyncLock = Any()
private var lastTileSyncRequestAt = Long.MIN_VALUE
private var pendingTileSync: Runnable? = null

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

/**
 * Requests SystemUI to bind and refresh the active Quick Settings tile.
 *
 * Non-forced calls skip IPC while a tile instance is already actively listening in-process,
 * and coalesce rapid consecutive updates (such as `sendClashStarted` followed shortly by
 * `sendProfileLoaded`) onto a trailing-edge timer so SystemUI does not drop the second bind.
 */
fun Context.requestQuickSettingsTileSync(
    force: Boolean = false,
    immediate: Boolean = false,
) {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) {
        return
    }

    val appContext = applicationContext
    val now = SystemClock.elapsedRealtime()

    if (!force && StatusProvider.hasListeningObservers()) {
        if (immediate) {
            synchronized(tileSyncLock) {
                pendingTileSync?.let(tileSyncHandler::removeCallbacks)
                pendingTileSync = null
            }
        }
        return
    }

    if (force || immediate) {
        synchronized(tileSyncLock) {
            pendingTileSync?.let(tileSyncHandler::removeCallbacks)
            pendingTileSync = null
            lastTileSyncRequestAt = now
        }
        dispatchQuickSettingsTileSync(appContext)
        return
    }

    var dispatchNow = false

    synchronized(tileSyncLock) {
        val elapsed = if (lastTileSyncRequestAt == Long.MIN_VALUE) {
            TILE_SYNC_COALESCE_MS
        } else {
            now - lastTileSyncRequestAt
        }
        if (elapsed >= TILE_SYNC_COALESCE_MS) {
            pendingTileSync?.let(tileSyncHandler::removeCallbacks)
            pendingTileSync = null
            lastTileSyncRequestAt = now
            dispatchNow = true
        } else if (pendingTileSync == null) {
            val delayMs = TILE_SYNC_COALESCE_MS - elapsed
            lateinit var task: Runnable
            task = Runnable {
                val shouldDispatch = synchronized(tileSyncLock) {
                    if (pendingTileSync !== task) {
                        false
                    } else {
                        pendingTileSync = null
                        lastTileSyncRequestAt = SystemClock.elapsedRealtime()
                        true
                    }
                }
                if (shouldDispatch && !StatusProvider.hasListeningObservers()) {
                    dispatchQuickSettingsTileSync(appContext)
                }
            }
            pendingTileSync = task
            tileSyncHandler.postDelayed(task, delayMs)
        }
    }

    if (dispatchNow) {
        dispatchQuickSettingsTileSync(appContext)
    }
}

@RequiresApi(Build.VERSION_CODES.N)
private fun dispatchQuickSettingsTileSync(context: Context) {
    runCatching {
        TileService.requestListeningState(context, Components.TILE_SERVICE)
    }
}

fun Context.sendProfileChanged(uuid: UUID) {
    val intent = Intent(Intents.ACTION_PROFILE_CHANGED)
        .putExtra(Intents.EXTRA_UUID, uuid.toString())

    sendBroadcastSelf(intent)
}

fun Context.sendProfileLoaded(uuid: UUID) {
    StatusProvider.notifyProfileLoaded(StatusProvider.currentProfile)
    requestQuickSettingsTileSync()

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
    requestQuickSettingsTileSync()

    sendBroadcastSelf(Intent(Intents.ACTION_CLASH_STARTED))
}

fun Context.sendClashStopped(reason: String?) {
    StatusProvider.notifyStopped(reason)
    requestQuickSettingsTileSync(immediate = true)

    sendBroadcastSelf(
        Intent(Intents.ACTION_CLASH_STOPPED).putExtra(
            Intents.EXTRA_STOP_REASON,
            reason
        )
    )
}
