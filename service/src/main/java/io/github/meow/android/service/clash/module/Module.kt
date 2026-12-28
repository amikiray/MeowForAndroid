package io.github.meow.android.service.clash.module

import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import io.github.meow.android.common.compat.registerReceiverCompat
import io.github.meow.android.common.constants.Permissions
import io.github.meow.android.common.log.Log
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.selects.SelectClause1
import kotlinx.coroutines.withContext

abstract class Module<E>(val service: Service) {
    private val events: Channel<E> = Channel(Channel.UNLIMITED)
    private val receivers: MutableList<BroadcastReceiver> = mutableListOf()

    val onEvent: SelectClause1<E>
        get() = events.onReceive

    protected suspend fun enqueueEvent(event: E) {
        events.send(event)
    }

    protected fun tryEnqueueEvent(event: E) {
        events.trySend(event)
    }

    protected fun receiveBroadcast(
        requireSelf: Boolean = true,
        capacity: Int = Channel.UNLIMITED,
        configure: IntentFilter.() -> Unit
    ): ReceiveChannel<Intent> {
        val filter = IntentFilter().apply(configure)
        val channel = Channel<Intent>(capacity)
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (context == null || intent == null) {
                    channel.close()

                    return
                }

                channel.trySend(intent)
            }
        }

        if (requireSelf) {
            service.registerReceiverCompat(
                receiver,
                filter,
                permission = Permissions.RECEIVE_SELF_BROADCASTS,
                exported = false
            )
        } else {
            // Protected system broadcasts (screen/package/timezone) are delivered to
            // RECEIVER_NOT_EXPORTED receivers on Android 13+, keeping external surface minimal.
            service.registerReceiverCompat(receiver, filter, exported = false)
        }

        receivers.add(receiver)

        return channel
    }

    suspend fun execute() {
        val moduleName = this.javaClass.simpleName

        try {
            Log.d("$moduleName: initialize")

            run()
        } finally {
            withContext(NonCancellable) {
                receivers.forEach {
                    runCatching { it.onReceive(null, null) }

                    runCatching { service.unregisterReceiver(it) }
                }
                receivers.clear()

                Log.d("$moduleName: destroyed")
            }
        }
    }

    protected abstract suspend fun run()
}