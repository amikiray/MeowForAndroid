package io.github.meow.android.service

import android.content.Intent
import android.os.Binder
import android.os.IBinder
import androidx.core.app.ServiceCompat
import io.github.meow.android.common.log.Log
import io.github.meow.android.service.clash.clashRuntime
import io.github.meow.android.service.clash.module.*
import io.github.meow.android.service.store.ServiceStore
import io.github.meow.android.service.util.cancelAndJoinBlocking
import io.github.meow.android.service.util.sendClashStarted
import io.github.meow.android.service.util.sendClashStopped
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.isActive
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext

class ClashService : BaseService() {
    private val self: ClashService
        get() = this

    @Volatile
    private var reason: String? = null
    @Volatile
    private var runtimeTerminated: Boolean = false
    private var started: Boolean = false
    private val close = CloseModule(this)

    private val runtime = clashRuntime(onTerminated = {
        runtimeTerminated = true
        stopSelf()
    }) {
        val store = ServiceStore(self)

        val sideload = install(SideloadDatabaseModule(self))
        val config = install(ConfigurationModule(self, awaitDependencies = sideload::awaitInitial))
        val network = install(NetworkObserveModule(self))

        if (store.dynamicNotification)
            install(DynamicNotificationModule(self))
        else
            install(StaticNotificationModule(self))

        install(AppListCacheModule(self))
        install(TimeZoneModule(self))
        install(SuspendModule(self))

        try {
            while (isActive && !close.isClosed) {
                val quit = select<Boolean> {
                    close.onEvent {
                        true
                    }
                    config.onEvent {
                        reason = it.message

                        true
                    }
                    sideload.onEvent {
                        reason = it.message

                        true
                    }
                    network.onEvent {
                        false
                    }
                }

                if (quit) break
            }
        } catch (e: Exception) {
            Log.e("Create clash runtime: ${e.message}", e)

            reason = e.message
        } finally {
            withContext(NonCancellable) {
                StatusProvider.serviceStopping = true
                StatusProvider.notifyStopping()
            }
        }
    }

    override fun onCreate() {
        super.onCreate()

        StaticNotificationModule.createNotificationChannel(this)

        if (StatusProvider.serviceRunning) {
            StaticNotificationModule.notifyLoadingNotification(this, R.id.nf_clash_duplicate)
            Log.w("ClashService already running; stopping duplicate instance")
            if (!StatusProvider.serviceStopping) {
                sendClashStarted()
            }
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            stopSelf()
            return
        }

        StaticNotificationModule.notifyLoadingNotification(this)

        close.register()

        started = true
        runtimeTerminated = false
        StatusProvider.serviceStopping = false
        StatusProvider.serviceRunning = true

        runtime.launch()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!started) {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }

        if (runtimeTerminated || StatusProvider.serviceStopping || close.isClosed) {
            if (runtimeTerminated) {
                stopSelf()
            }
            return START_NOT_STICKY
        }

        sendClashStarted()

        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder {
        return Binder()
    }

    override fun onDestroy() {
        close.unregister()

        if (started) {
            started = false

            // See TunService.onDestroy(): keep the running state until teardown ends,
            // but stop marking the service as a boot-time auto-start target now.
            StatusProvider.shouldStartClashOnBoot = false

            try {
                cancelAndJoinBlocking()
            } finally {
                ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
                StatusProvider.serviceRunning = false
                StatusProvider.serviceStopping = false
                StatusProvider.currentProfile = null
                sendClashStopped(reason)
            }

            Log.i("ClashService destroyed: ${reason ?: "successfully"}")
        } else {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        }

        super.onDestroy()
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)

        runtime.requestGc()
    }
}
