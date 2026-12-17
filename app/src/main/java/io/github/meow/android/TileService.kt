package io.github.meow.android

import android.app.PendingIntent
import android.content.Intent
import android.graphics.drawable.Icon
import android.os.Build
import android.os.SystemClock
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.widget.Toast
import androidx.annotation.RequiresApi
import io.github.meow.android.common.compat.pendingIntentFlags
import io.github.meow.android.common.log.Log
import io.github.meow.android.common.util.intent
import io.github.meow.android.service.StatusProvider
import io.github.meow.android.util.StartClashResult
import io.github.meow.android.util.startClashService
import io.github.meow.android.util.stopClashService

@RequiresApi(Build.VERSION_CODES.N)
class TileService : TileService() {
    private enum class State(val tileActive: Boolean) {
        Stopped(false),
        Starting(true),
        Running(true),
        Stopping(false),
        // User requested a start while a previous stop is still tearing down;
        // start once onServiceStopped() confirms teardown has finished.
        Restarting(true),
    }

    private var state = State.Stopped
    private var currentProfile = ""
    private var lastClickAt = 0L
    private var listening = false
    private var observerRegistered = false
    private val tileIcon by lazy { Icon.createWithResource(this, R.drawable.ic_logo_service) }

    override fun onClick() {
        val now = SystemClock.elapsedRealtime()
        if (lastClickAt != 0L && now - lastClickAt < CLICK_DEBOUNCE_MS) {
            return
        }
        lastClickAt = now

        when (state) {
            State.Stopped -> requestStart()
            State.Starting, State.Running -> {
                transitionTo(State.Stopping)
                stopClashService()
            }
            State.Stopping -> transitionTo(State.Restarting)
            State.Restarting -> transitionTo(State.Stopping)
        }

        updateTile()
    }

    private fun transitionTo(newState: State, profile: String = "") {
        state = newState
        currentProfile = profile
    }

    private fun requestStart() {
        try {
            when (startClashService()) {
                StartClashResult.Started -> {
                    // The service starts asynchronously in this process. Reflect the
                    // requested state immediately and let in-process callbacks confirm it.
                    transitionTo(State.Starting)
                }
                is StartClashResult.VpnConsentRequired -> startVpnRequest()
                StartClashResult.BackgroundStartBlocked -> {
                    // Android silently rejects startForegroundService() (returning null)
                    // when background execution is restricted. Route through the translucent
                    // activity so the start runs from a foreground context.
                    Log.w("Background service start blocked from tile; falling back to VpnRequestActivity")
                    startVpnRequest(markStarting = true)
                }
            }
        } catch (e: IllegalStateException) {
            // On Android 12+, ForegroundServiceStartNotAllowedException (an IllegalStateException
            // subclass) can be thrown from a restricted tile context.
            Log.w("Start VPN from tile rejected ($e); falling back to VpnRequestActivity", e)
            startVpnRequest(markStarting = true)
        } catch (e: Exception) {
            showStartError("Start VPN from tile", e)
        }
    }

    private fun startVpnRequest(markStarting: Boolean = false) {
        // A TileService cannot receive the result of the system VPN confirmation dialog.
        // Route through a transparent activity whenever Android requires VPN consent again
        // (for example after the VPN authorization was revoked or taken over by another app).
        val launch = {
            if (markStarting) {
                transitionTo(State.Starting)
                updateTile()
            }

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
                transitionTo(State.Stopped)
                updateTile()
                showStartError("Launch VPN request from tile", e)
            }
        }

        if (isLocked) {
            unlockAndRun(launch)
        } else {
            launch()
        }
    }

    private fun showStartError(context: String, e: Exception) {
        Log.w("$context: $e", e)

        Toast.makeText(this, R.string.unable_to_start_vpn, Toast.LENGTH_LONG).show()
    }

    override fun onStartListening() {
        super.onStartListening()

        listening = true

        if (!observerRegistered) {
            StatusProvider.addObserver(serviceObserver)
            observerRegistered = true
        }

        refreshStatus()

        updateTile()
    }

    override fun onStopListening() {
        super.onStopListening()

        listening = false

        // Keep observing if a pending restart is waiting for teardown to finish so
        // collapsing the shade right after tapping does not drop the restart.
        if (observerRegistered && state != State.Restarting) {
            observerRegistered = false
            StatusProvider.removeObserver(serviceObserver)
        }
    }

    override fun onDestroy() {
        if (observerRegistered) {
            observerRegistered = false
            StatusProvider.removeObserver(serviceObserver)
        }

        super.onDestroy()
    }

    private fun updateTile() {
        val tile = qsTile ?: return

        tile.state = if (state.tileActive)
            Tile.STATE_ACTIVE
        else
            Tile.STATE_INACTIVE

        tile.label = if (state == State.Running && currentProfile.isNotEmpty())
            currentProfile
        else
            getText(R.string.launch_name)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            tile.subtitle = when (state) {
                State.Stopped -> getText(R.string.stopped)
                State.Starting, State.Restarting -> getText(R.string.starting)
                State.Running -> getText(R.string.running)
                State.Stopping -> getText(R.string.stopping)
            }
        }

        tile.icon = tileIcon

        tile.updateTile()
    }

    private fun refreshStatus() {
        // TileService runs in `:background` alongside TunService/ClashService, so
        // reading StatusProvider is an in-process volatile read with zero IPC.
        when {
            StatusProvider.serviceStopping -> {
                if (state != State.Restarting) {
                    transitionTo(State.Stopping)
                }
            }
            StatusProvider.serviceRunning -> {
                transitionTo(State.Running, StatusProvider.currentProfile ?: "")
            }
            else -> transitionTo(State.Stopped)
        }
    }

    private val serviceObserver: StatusProvider.ServiceStateObserver =
        object : StatusProvider.ServiceStateObserver {
        override fun onServiceStarted() {
            when (state) {
                State.Stopped, State.Starting -> {
                    transitionTo(State.Running, StatusProvider.currentProfile ?: "")
                }
                State.Running -> {
                    val loaded = StatusProvider.currentProfile
                    if (!loaded.isNullOrEmpty()) {
                        currentProfile = loaded
                    }
                }
                State.Stopping, State.Restarting -> {
                    // The initial stop may have raced Service.onCreate(). CloseModule
                    // registers synchronously before sendClashStarted(), so retrying now
                    // reaches the running service directly in-process.
                    stopClashService()
                    currentProfile = ""
                }
            }

            updateTile()
        }

        override fun onServiceStopping() {
            if (state == State.Running || state == State.Starting) {
                transitionTo(State.Stopping)
                updateTile()
            }
        }

        override fun onServiceStopped(reason: String?) {
            val shouldRestart = state == State.Restarting
            transitionTo(State.Stopped)

            if (shouldRestart) {
                requestStart()
            }

            updateTile()

            if (!listening && observerRegistered) {
                observerRegistered = false
                StatusProvider.removeObserver(this)
            }
        }

        override fun onProfileLoaded(profile: String?) {
            if (state == State.Stopping || state == State.Restarting || StatusProvider.serviceStopping) {
                return
            }

            if (StatusProvider.serviceRunning) {
                transitionTo(State.Running, profile ?: StatusProvider.currentProfile ?: "")
                updateTile()
            }
        }
    }

    companion object {
        private const val CLICK_DEBOUNCE_MS = 350L
    }
}
