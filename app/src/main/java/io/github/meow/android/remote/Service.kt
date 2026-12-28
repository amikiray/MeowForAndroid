package io.github.meow.android.remote

import android.app.Application
import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.os.IBinder
import android.os.SystemClock
import io.github.meow.android.common.log.Log
import io.github.meow.android.common.util.intent
import io.github.meow.android.service.RemoteService
import io.github.meow.android.service.remote.IRemoteService
import io.github.meow.android.service.remote.unwrap
import io.github.meow.android.util.unbindServiceSilent
import java.util.concurrent.TimeUnit

class Service(private val context: Application, val crashed: () -> Unit) {
    val remote = Resource<IRemoteService>()

    private val connection = object : ServiceConnection {
        private var lastCrashed: Long = -1

        override fun onServiceConnected(name: ComponentName?, service: IBinder) {
            remote.set(service.unwrap(IRemoteService::class))
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            remote.set(null)

            val now = SystemClock.elapsedRealtime()
            if (lastCrashed >= 0 && now - lastCrashed < TOGGLE_CRASHED_INTERVAL) {
                unbind()

                crashed()
            }

            lastCrashed = now

            Log.w("RemoteManager crashed")
        }

        override fun onBindingDied(name: ComponentName?) {
            Log.w("RemoteManager binding died; rebinding")
            unbind()
            bind()
        }

        override fun onNullBinding(name: ComponentName?) {
            Log.w("RemoteManager returned null binding")
            unbind()
            crashed()
        }
    }

    fun bind() {
        try {
            val ok = context.bindService(
                RemoteService::class.intent,
                connection,
                Context.BIND_AUTO_CREATE
            )
            if (!ok) {
                Log.w("bindService(RemoteService) returned false")
                unbind()
                crashed()
            }
        } catch (e: Exception) {
            unbind()

            crashed()
        }
    }

    fun unbind() {
        context.unbindServiceSilent(connection)

        remote.set(null)
    }

    companion object {
        private val TOGGLE_CRASHED_INTERVAL = TimeUnit.SECONDS.toMillis(10)
    }
}