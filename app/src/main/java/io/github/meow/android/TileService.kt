package io.github.meow.android

import android.app.PendingIntent
import android.content.Intent
import android.graphics.drawable.Icon
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService as AndroidTileService
import android.widget.Toast
import androidx.annotation.RequiresApi
import io.github.meow.android.common.Global
import io.github.meow.android.common.compat.pendingIntentFlags
import io.github.meow.android.common.log.Log
import io.github.meow.android.common.util.intent
import io.github.meow.android.service.StatusProvider
import io.github.meow.android.service.util.requestQuickSettingsTileSync
import io.github.meow.android.util.StartClashResult
import io.github.meow.android.util.startClashService
import io.github.meow.android.util.stopClashService

@RequiresApi(Build.VERSION_CODES.N)
class TileService : AndroidTileService() {
    private val tileIcon by lazy { Icon.createWithResource(this, R.drawable.ic_logo_tile) }

    override fun onTileAdded() {
        super.onTileAdded()

        ensureCoordinatorRegistered()
        StatusProvider.recordTileSync()

        if (!updateTile()) {
            applicationContext.requestQuickSettingsTileSync(force = true)
        }
    }

    override fun onClick() {
        ensureCoordinatorRegistered()
        StatusProvider.recordTileSync()

        val now = SystemClock.elapsedRealtime()
        when (stateMachine.onClick(serviceSnapshot(), now)) {
            TileStateMachine.ClickAction.IgnoreDebounced -> return
            TileStateMachine.ClickAction.Start -> requestStart(now)
            TileStateMachine.ClickAction.Stop -> {
                stopClashService()
                stateMachine.onStopIssued(serviceSnapshot(), now)
            }
            TileStateMachine.ClickAction.None -> Unit
        }

        rescheduleWatchdog(now)
        if (!updateTile()) {
            applicationContext.requestQuickSettingsTileSync(force = true)
        }
    }

    private fun requestStart(now: Long) {
        try {
            when (startClashService()) {
                StartClashResult.Started -> {
                    // The service starts asynchronously in this process. Reflect the
                    // requested state immediately and let in-process callbacks confirm it.
                    stateMachine.onStartAccepted(now)
                }
                is StartClashResult.VpnConsentRequired -> {
                    stateMachine.onStartDeferredOrFailed()
                    startVpnRequest()
                }
                StartClashResult.BackgroundStartBlocked -> {
                    // Android silently rejects startForegroundService() (returning null)
                    // when background execution is restricted. Route through the translucent
                    // activity so the start runs from a foreground context; let onServiceStarted()
                    // confirm the active state so cancellation never wedges the tile.
                    stateMachine.onStartDeferredOrFailed()
                    Log.w("Background service start blocked from tile; falling back to VpnRequestActivity")
                    startVpnRequest()
                }
            }
        } catch (e: IllegalStateException) {
            // On Android 12+, ForegroundServiceStartNotAllowedException (an IllegalStateException
            // subclass) can be thrown from a restricted tile context.
            stateMachine.onStartDeferredOrFailed()
            Log.w("Start VPN from tile rejected ($e); falling back to VpnRequestActivity", e)
            startVpnRequest()
        } catch (e: Exception) {
            stateMachine.onStartDeferredOrFailed()
            showStartError("Start VPN from tile", e)
        }
    }

    private fun startVpnRequest() {
        val onLaunchError: (Exception) -> Unit = { e ->
            stateMachine.onStartDeferredOrFailed()
            rescheduleWatchdog(SystemClock.elapsedRealtime())
            if (!updateTile()) {
                applicationContext.requestQuickSettingsTileSync(force = true)
            }
            showStartError("Launch VPN request from tile", e)
        }

        // A TileService cannot receive the result of the system VPN confirmation dialog.
        // Route through a transparent activity whenever Android requires VPN consent again
        // (for example after the VPN authorization was revoked or taken over by another app).
        val launch = {
            try {
                val intent = VpnRequestActivity::class.intent
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)

                if (Build.VERSION.SDK_INT >= 34) {
                    val pendingIntent = PendingIntent.getActivity(
                        this,
                        0,
                        intent,
                        pendingIntentFlags(PendingIntent.FLAG_UPDATE_CURRENT)
                    )

                    startActivityAndCollapse(pendingIntent)
                } else {
                    @Suppress("DEPRECATION")
                    startActivityAndCollapse(intent)
                }
            } catch (e: Exception) {
                onLaunchError(e)
            }
        }

        try {
            if (isLocked) {
                unlockAndRun(launch)
            } else {
                launch()
            }
        } catch (e: Exception) {
            onLaunchError(e)
        }
    }

    private fun showStartError(context: String, e: Exception) {
        Log.w("$context: $e", e)

        Toast.makeText(this, R.string.unable_to_start_vpn, Toast.LENGTH_LONG).show()
    }

    override fun onStartListening() {
        super.onStartListening()

        ensureCoordinatorRegistered()
        StatusProvider.recordTileSync()
        listeningInstances.add(this)
        StatusProvider.setTileListening(this, true)

        updateTile()
    }

    override fun onStopListening() {
        super.onStopListening()

        detachInstance()
    }

    override fun onUnbind(intent: Intent?): Boolean {
        detachInstance()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        detachInstance()

        super.onDestroy()
    }

    private fun detachInstance() {
        listeningInstances.remove(this)
        StatusProvider.setTileListening(this, false)
    }

    private fun updateTile(): Boolean {
        val tile = qsTile ?: return false
        val presentation = stateMachine.resolve(serviceSnapshot(), SystemClock.elapsedRealtime())

        tile.state = if (presentation.state.tileActive)
            Tile.STATE_ACTIVE
        else
            Tile.STATE_INACTIVE

        tile.label = if (presentation.state == TileStateMachine.State.Running &&
            presentation.profile.isNotEmpty()
        )
            presentation.profile
        else
            getText(R.string.launch_name)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            tile.subtitle = when (presentation.state) {
                TileStateMachine.State.Stopped -> getText(R.string.stopped)
                TileStateMachine.State.Starting, TileStateMachine.State.Restarting ->
                    getText(R.string.starting)
                TileStateMachine.State.Running -> getText(R.string.running)
                TileStateMachine.State.Stopping -> getText(R.string.stopping)
            }
        }

        tile.icon = tileIcon

        tile.updateTile()
        return true
    }

    companion object {
        // TileService runs in `:background` alongside TunService/ClashService, so keeping
        // transition state at process scope preserves debounce, in-flight cancellation,
        // and pending restarts across ACTIVE_TILE unbind/rebind cycles.
        private val mainHandler = Handler(Looper.getMainLooper())
        private val stateMachine = TileStateMachine()
        private val listeningInstances = LinkedHashSet<TileService>()
        private var coordinatorRegistered = false

        private val watchdogRunnable = Runnable {
            val now = SystemClock.elapsedRealtime()
            val expired = stateMachine.onWatchdogTick(serviceSnapshot(), now)
            rescheduleWatchdog(now)
            if (expired) {
                Log.w("TileService: transient state timed out; resyncing tile")
                if (listeningInstances.isNotEmpty()) {
                    updateListeningTiles()
                } else {
                    Global.application.requestQuickSettingsTileSync(force = true)
                }
            }
        }

        private val serviceObserver: StatusProvider.ServiceStateObserver =
            object : StatusProvider.ServiceStateObserver {
                override fun onServiceStarted() {
                    val now = SystemClock.elapsedRealtime()
                    when (stateMachine.onServiceStarted(now)) {
                        TileStateMachine.ServiceEventAction.Stop -> {
                            // The initial stop may have raced Service.onCreate(). CloseModule
                            // registers synchronously before sendClashStarted(), so retrying now
                            // reaches the running service directly in-process.
                            Global.application.stopClashService()
                            stateMachine.onStopIssued(serviceSnapshot(), now)
                        }
                        TileStateMachine.ServiceEventAction.Start,
                        TileStateMachine.ServiceEventAction.None -> Unit
                    }

                    rescheduleWatchdog(now)
                    updateListeningTiles()
                }

                override fun onServiceStopping() {
                    val now = SystemClock.elapsedRealtime()
                    stateMachine.onServiceStopping()
                    rescheduleWatchdog(now)
                    updateListeningTiles()
                }

                override fun onServiceStopped(reason: String?) {
                    val now = SystemClock.elapsedRealtime()
                    when (stateMachine.onServiceStopped()) {
                        TileStateMachine.ServiceEventAction.Start -> startAfterTeardown(now)
                        TileStateMachine.ServiceEventAction.Stop,
                        TileStateMachine.ServiceEventAction.None -> Unit
                    }

                    rescheduleWatchdog(now)
                    updateListeningTiles()
                }

                override fun onProfileLoaded(profile: String?) {
                    updateListeningTiles()
                }
            }

        private fun ensureCoordinatorRegistered() {
            if (!coordinatorRegistered) {
                coordinatorRegistered = true
                StatusProvider.addObserver(serviceObserver)
            }
        }

        private fun serviceSnapshot(): TileStateMachine.ServiceSnapshot {
            return TileStateMachine.ServiceSnapshot(
                running = StatusProvider.serviceRunning,
                stopping = StatusProvider.serviceStopping,
                currentProfile = StatusProvider.currentProfile,
            )
        }

        private fun startAfterTeardown(now: Long) {
            // Only fall back to launching VpnRequestActivity when a tile is actively
            // listening; after the shade is closed, attempt a silent service start only.
            val listeningTile = listeningInstances.lastOrNull()
            if (listeningTile != null) {
                listeningTile.requestStart(now)
                return
            }

            try {
                when (Global.application.startClashService()) {
                    StartClashResult.Started -> stateMachine.onStartAccepted(now)
                    StartClashResult.BackgroundStartBlocked -> {
                        stateMachine.onStartDeferredOrFailed()
                        Log.w("Background service start blocked during deferred tile restart")
                    }
                    is StartClashResult.VpnConsentRequired -> {
                        stateMachine.onStartDeferredOrFailed()
                        Log.w("VPN consent required during deferred tile restart")
                    }
                }
            } catch (e: Exception) {
                stateMachine.onStartDeferredOrFailed()
                Log.w("Deferred tile restart failed: $e", e)
            }
        }

        private fun updateListeningTiles() {
            listeningInstances.toList().forEach { it.updateTile() }
        }

        private fun rescheduleWatchdog(now: Long) {
            mainHandler.removeCallbacks(watchdogRunnable)
            val delay = stateMachine.nextWatchdogDelayMs(now) ?: return
            mainHandler.postDelayed(watchdogRunnable, delay)
        }
    }
}
