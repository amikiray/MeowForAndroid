package io.github.meow.android

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.drawable.Icon
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.widget.Toast
import androidx.annotation.RequiresApi
import io.github.meow.android.common.compat.pendingIntentFlags
import io.github.meow.android.common.compat.registerReceiverCompat
import io.github.meow.android.common.constants.Intents
import io.github.meow.android.common.constants.Permissions
import io.github.meow.android.common.log.Log
import io.github.meow.android.common.util.intent
import io.github.meow.android.remote.StatusClient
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
        // start once ACTION_CLASH_STOPPED confirms teardown has finished.
        Restarting(true),
    }

    private var state = State.Stopped
    private var currentProfile = ""
    private var receiverRegistered = false

    override fun onClick() {
        // Use the state kept in sync by service broadcasts and onStartListening().
        // A ContentProvider query here would block while the background process is
        // being unfrozen, making the tile feel unresponsive.
        when (state) {
            State.Stopped -> requestStart()
            State.Starting, State.Running -> {
                stopClashService()
                state = State.Stopping
                currentProfile = ""
            }
            State.Stopping -> {
                state = State.Restarting
                currentProfile = ""
            }
            State.Restarting -> {
                state = State.Stopping
                currentProfile = ""
            }
        }

        updateTile()
    }

    private fun requestStart() {
        try {
            when (startClashService()) {
                StartClashResult.Started -> {
                    // The service starts asynchronously. Show the requested state now and
                    // let service broadcasts confirm or correct it when it starts/stops.
                    state = State.Starting
                    currentProfile = ""
                }
                is StartClashResult.VpnConsentRequired -> startVpnRequest()
                StartClashResult.BackgroundStartBlocked -> {
                    // Android silently rejects startForegroundService() (returning null)
                    // when background execution is restricted. Route through the translucent
                    // activity so the start runs from a foreground context.
                    Log.w("Background service start blocked from tile; falling back to VpnRequestActivity")
                    startVpnRequest()
                }
            }
        } catch (e: IllegalStateException) {
            // On Android 12+, ForegroundServiceStartNotAllowedException (an IllegalStateException
            // subclass) can be thrown from a restricted tile context.
            Log.w("Start VPN from tile rejected ($e); falling back to VpnRequestActivity", e)
            startVpnRequest()
        } catch (e: Exception) {
            showStartError("Start VPN from tile", e)
        }
    }

    private fun startVpnRequest() {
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

        if (!receiverRegistered) {
            registerReceiverCompat(
                receiver,
                IntentFilter().apply {
                    addAction(Intents.ACTION_CLASH_STARTED)
                    addAction(Intents.ACTION_CLASH_STOPPED)
                    addAction(Intents.ACTION_PROFILE_LOADED)
                    addAction(Intents.ACTION_SERVICE_RECREATED)
                },
                permission = Permissions.RECEIVE_SELF_BROADCASTS,
                exported = false
            )
            receiverRegistered = true
        }

        refreshStatus()

        updateTile()
    }

    override fun onStopListening() {
        super.onStopListening()

        if (receiverRegistered) {
            receiverRegistered = false
            unregisterReceiver(receiver)
        }
    }

    private fun updateTile() {
        val tile = qsTile ?: return

        tile.state = if (state.tileActive)
            Tile.STATE_ACTIVE
        else
            Tile.STATE_INACTIVE

        tile.label = if (currentProfile.isEmpty())
            getText(R.string.launch_name)
        else
            currentProfile

        tile.icon = Icon.createWithResource(this, R.drawable.ic_logo_service)

        tile.updateTile()
    }

    private fun refreshStatus() {
        val status = StatusClient(this).status()

        state = if (status.running) State.Running else State.Stopped
        currentProfile = status.profile ?: ""
    }

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                Intents.ACTION_CLASH_STARTED -> {
                    when (state) {
                        State.Stopped, State.Starting -> {
                            state = State.Running
                            currentProfile = ""
                        }
                        State.Running -> Unit
                        State.Stopping, State.Restarting -> {
                            // The initial stop broadcast may have raced Service.onCreate().
                            // CloseModule registers synchronously before ACTION_CLASH_STARTED,
                            // so retrying now is guaranteed to reach the running service.
                            stopClashService()
                            currentProfile = ""
                        }
                    }
                }
                Intents.ACTION_CLASH_STOPPED -> {
                    val shouldRestart = state == State.Restarting
                    state = State.Stopped
                    currentProfile = ""

                    if (shouldRestart) {
                        requestStart()
                    }
                }
                Intents.ACTION_SERVICE_RECREATED -> {
                    // Starting the service can cold-launch the background process. Only treat
                    // recreation as an unexpected stop when we thought the service was running.
                    if (state == State.Running) {
                        state = State.Stopped
                        currentProfile = ""
                    }
                }
                Intents.ACTION_PROFILE_LOADED -> {
                    if (state != State.Stopping && state != State.Restarting) {
                        refreshStatus()
                    }
                }
            }

            updateTile()
        }
    }
}
