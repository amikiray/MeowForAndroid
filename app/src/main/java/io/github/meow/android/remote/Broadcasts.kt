package io.github.meow.android.remote

import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Handler
import android.os.Looper
import io.github.meow.android.common.compat.registerReceiverCompat
import io.github.meow.android.common.constants.Intents
import io.github.meow.android.common.constants.Permissions
import io.github.meow.android.common.log.Log
import io.github.meow.android.service.util.requestQuickSettingsTileSync

class Broadcasts(private val context: Application) {
    interface Observer {
        fun onServiceRecreated()
        fun onStarted()
        fun onStopped(cause: String?)
        fun onProfileChanged()
        fun onProfileLoaded()
    }

    @Volatile
    var clashRunning: Boolean = false

    private val mainHandler = Handler(Looper.getMainLooper())
    @Volatile
    private var registered = false
    @Volatile
    private var generation = 0
    private var lastBroadcastGeneration = 0
    @Volatile
    private var lastSyncedTileRunning: Boolean? = null
    private val receivers = mutableListOf<Observer>()
    private val broadcastReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.`package` != context?.packageName)
                return

            when (intent?.action) {
                Intents.ACTION_SERVICE_RECREATED -> {
                    lastBroadcastGeneration = generation
                    clashRunning = false
                    if (lastSyncedTileRunning != false) {
                        lastSyncedTileRunning = false
                        this@Broadcasts.context.requestQuickSettingsTileSync()
                    }

                    receivers.toList().forEach {
                        it.onServiceRecreated()
                    }
                }
                Intents.ACTION_CLASH_STARTED -> {
                    lastBroadcastGeneration = generation
                    clashRunning = true
                    lastSyncedTileRunning = true

                    receivers.toList().forEach {
                        it.onStarted()
                    }
                }
                Intents.ACTION_CLASH_STOPPED -> {
                    lastBroadcastGeneration = generation
                    clashRunning = false
                    lastSyncedTileRunning = false

                    receivers.toList().forEach {
                        it.onStopped(intent.getStringExtra(Intents.EXTRA_STOP_REASON))
                    }
                }
                Intents.ACTION_PROFILE_CHANGED ->
                    receivers.toList().forEach {
                        it.onProfileChanged()
                    }
                Intents.ACTION_PROFILE_LOADED -> {
                    receivers.toList().forEach {
                        it.onProfileLoaded()
                    }
                }
            }
        }
    }

    fun addObserver(observer: Observer) {
        receivers.add(observer)
    }

    fun removeObserver(observer: Observer) {
        receivers.remove(observer)
    }

    fun register() {
        if (registered)
            return

        try {
            val currentGen = generation + 1
            generation = currentGen

            context.registerReceiverCompat(
                broadcastReceiver,
                IntentFilter().apply {
                    addAction(Intents.ACTION_SERVICE_RECREATED)
                    addAction(Intents.ACTION_CLASH_STARTED)
                    addAction(Intents.ACTION_CLASH_STOPPED)
                    addAction(Intents.ACTION_PROFILE_CHANGED)
                    addAction(Intents.ACTION_PROFILE_LOADED)
                },
                permission = Permissions.RECEIVE_SELF_BROADCASTS,
                exported = false
            )
            registered = true

            val running = StatusClient(context).status().running
            if (lastSyncedTileRunning != running) {
                lastSyncedTileRunning = running
                context.requestQuickSettingsTileSync()
            }
            mainHandler.post {
                // Skip if unregistered, re-registered, or a live broadcast already superseded this snapshot.
                if (!registered || generation != currentGen || lastBroadcastGeneration == currentGen)
                    return@post

                if (clashRunning != running) {
                    clashRunning = running
                    val snapshot = receivers.toList()
                    if (running) {
                        snapshot.forEach { it.onStarted() }
                    } else {
                        snapshot.forEach { it.onStopped(null) }
                    }
                }
            }
        } catch (e: Exception) {
            Log.w("Register global receiver: $e", e)
        }
    }

    fun unregister() {
        if (!registered)
            return

        try {
            context.unregisterReceiver(broadcastReceiver)
            registered = false
            generation++

            clashRunning = false
        } catch (e: Exception) {
            Log.w("Unregister global receiver: $e", e)
        }
    }
}
