package io.github.meow.android.service.clash.module

import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import io.github.meow.android.common.compat.registerReceiverCompat
import io.github.meow.android.common.constants.Intents
import io.github.meow.android.common.constants.Permissions
import io.github.meow.android.common.log.Log
import io.github.meow.android.service.StatusProvider
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.selects.SelectClause1

/**
 * Listens for stop requests synchronously from Service.onCreate() so stop requests
 * sent right after ACTION_CLASH_STARTED cannot race async runtime initialization.
 */
class CloseModule(private val service: Service) {
    object RequestClose

    private val events = Channel<RequestClose>(Channel.CONFLATED)
    private var receiver: BroadcastReceiver? = null

    @Volatile
    var isClosed: Boolean = false
        private set

    val onEvent: SelectClause1<RequestClose>
        get() = events.onReceive

    fun triggerClose(): Boolean {
        if (isClosed)
            return false

        isClosed = true
        StatusProvider.serviceStopping = true
        StatusProvider.notifyStopping()

        Log.d("User request close")

        events.trySend(RequestClose)
        return true
    }

    fun register() {
        if (receiver != null)
            return

        val broadcastReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                triggerClose()
            }
        }

        service.registerReceiverCompat(
            broadcastReceiver,
            IntentFilter(Intents.ACTION_CLASH_REQUEST_STOP),
            permission = Permissions.RECEIVE_SELF_BROADCASTS,
            exported = false
        )
        receiver = broadcastReceiver
        active = this
    }

    fun unregister() {
        if (active === this) {
            active = null
        }

        val broadcastReceiver = receiver ?: return
        receiver = null

        service.unregisterReceiver(broadcastReceiver)
    }

    companion object {
        @Volatile
        private var active: CloseModule? = null

        /**
         * Signals the running service in-process when called from `:background`,
         * bypassing AMS broadcast queue latency. Returns false if no service is registered.
         */
        fun requestClose(): Boolean {
            return active?.triggerClose() ?: false
        }
    }
}