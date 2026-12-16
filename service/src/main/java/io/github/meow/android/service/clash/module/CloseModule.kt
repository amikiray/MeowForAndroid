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
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.selects.SelectClause1

/**
 * Listens for stop requests synchronously from Service.onCreate() so stop broadcasts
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

    fun register() {
        if (receiver != null)
            return

        val broadcastReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (isClosed)
                    return

                isClosed = true

                Log.d("User request close")

                events.trySend(RequestClose)
            }
        }

        service.registerReceiverCompat(
            broadcastReceiver,
            IntentFilter(Intents.ACTION_CLASH_REQUEST_STOP),
            permission = Permissions.RECEIVE_SELF_BROADCASTS,
            exported = false
        )
        receiver = broadcastReceiver
    }

    fun unregister() {
        val broadcastReceiver = receiver ?: return
        receiver = null

        service.unregisterReceiver(broadcastReceiver)
    }
}