package io.github.meow.android.service

import android.annotation.TargetApi
import android.app.PendingIntent
import android.content.Intent
import android.net.ProxyInfo
import android.net.VpnService
import android.os.Build
import androidx.core.app.ServiceCompat
import io.github.meow.android.common.compat.pendingIntentFlags
import io.github.meow.android.common.constants.Components
import io.github.meow.android.common.log.Log
import io.github.meow.android.service.clash.clashRuntime
import io.github.meow.android.service.clash.module.*
import io.github.meow.android.service.model.AccessControlMode
import io.github.meow.android.service.store.ServiceStore
import io.github.meow.android.service.util.cancelAndJoinBlocking
import io.github.meow.android.service.util.parseCIDR
import io.github.meow.android.service.util.sendClashStarted
import io.github.meow.android.service.util.sendClashStopped
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.selects.select

class TunService : VpnService(), CoroutineScope by CoroutineScope(Dispatchers.Default) {
    private val self: TunService
        get() = this

    @Volatile
    private var reason: String? = null
    @Volatile
    private var revokedRequested: Boolean = false
    @Volatile
    private var runtimeTerminated: Boolean = false
    private var started: Boolean = false
    private val close = CloseModule(this)
    private val revoked = Channel<String>(Channel.CONFLATED)

    private val runtime = clashRuntime(onTerminated = {
        runtimeTerminated = true
        stopSelf()
    }) {
        val store = ServiceStore(self)

        val tun = install(TunModule(self))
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
            if (!close.isClosed && !revokedRequested) {
                if (store.activeProfile == null) {
                    throw NullPointerException("No profile selected")
                }

                // Wait for initial sideload GeoIP + profile load before opening TUN so
                // early packets are not leaked DIRECT against the empty default config.
                val ready = select<Boolean> {
                    config.initialLoaded.onAwait {
                        true
                    }
                    close.onEvent {
                        false
                    }
                    revoked.onReceive { msg ->
                        reason = msg
                        false
                    }
                    config.onEvent {
                        reason = it.message
                        false
                    }
                    sideload.onEvent {
                        reason = it.message
                        false
                    }
                }

                if (ready && !close.isClosed && !revokedRequested) {
                    tun.open()
                }
            }

            while (isActive && !close.isClosed && !revokedRequested && reason == null) {
                val quit = select<Boolean> {
                    close.onEvent {
                        true
                    }
                    revoked.onReceive { msg ->
                        reason = msg
                        true
                    }
                    tun.onEvent { msg ->
                        reason = msg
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
                    network.onEvent { n ->
                        if (Build.VERSION.SDK_INT in 22..28) @TargetApi(22) {
                            setUnderlyingNetworks(n?.let { arrayOf(it) })
                        }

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
                TunModule.requestStop()
                tun.close()
            }
        }
    }

    override fun onCreate() {
        super.onCreate()

        // Always enter foreground before any early stopSelf() so Android 12+/14
        // never throws ForegroundServiceDidNotStartInTimeException. Use a separate
        // notification ID on duplicate startup so the active service's notification
        // is neither overwritten nor removed.
        StaticNotificationModule.createNotificationChannel(this)

        if (StatusProvider.serviceRunning) {
            StaticNotificationModule.notifyLoadingNotification(this, R.id.nf_clash_duplicate)
            Log.w("TunService already running; stopping duplicate instance")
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
        revokedRequested = false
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

        if (runtimeTerminated || StatusProvider.serviceStopping || close.isClosed || revokedRequested) {
            if (runtimeTerminated) {
                stopSelf()
            }
            return START_NOT_STICKY
        }

        sendClashStarted()

        return START_NOT_STICKY
    }

    override fun onRevoke() {
        Log.w("TunService revoked by system")
        reason = "VPN revoked by system"
        revokedRequested = true
        StatusProvider.serviceStopping = true
        StatusProvider.notifyStopping()
        revoked.trySend("VPN revoked by system")
        if (!started) {
            stopSelf()
        }
    }

    override fun onDestroy() {
        close.unregister()

        if (started) {
            started = false

            // Stop advertising the service as running only after teardown finishes,
            // otherwise the Quick Settings tile could race a new start against a
            // half-destroyed service. The boot marker can be cleared immediately.
            StatusProvider.shouldStartClashOnBoot = false

            try {
                TunModule.requestStop()
                cancelAndJoinBlocking()
            } finally {
                ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
                StatusProvider.serviceRunning = false
                StatusProvider.serviceStopping = false
                StatusProvider.currentProfile = null
                sendClashStopped(reason)
            }

            Log.i("TunService destroyed: ${reason ?: "successfully"}")
        } else {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        }

        super.onDestroy()
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)

        runtime.requestGc()
    }

    private fun TunModule.open() {
        if (VpnService.prepare(self) != null) {
            throw IllegalStateException("VPN permission revoked")
        }

        val store = ServiceStore(self)

        val device = with(Builder()) {
            // Interface address
            addAddress(TUN_GATEWAY, TUN_SUBNET_PREFIX)

            // Route
            if (store.bypassPrivateNetwork) {
                resources.getStringArray(R.array.bypass_private_route).map(::parseCIDR).forEach {
                    addRoute(it.ip, it.prefix)
                }

                // Route of virtual DNS
                addRoute(TUN_DNS, 32)
            } else {
                addRoute(NET_ANY, 0)
            }

            // Access Control
            when (store.accessControlMode) {
                AccessControlMode.AcceptAll -> Unit
                AccessControlMode.AcceptSelected -> {
                    (store.accessControlPackages + packageName).forEach {
                        runCatching { addAllowedApplication(it) }
                    }
                }
                AccessControlMode.DenySelected -> {
                    (store.accessControlPackages - packageName).forEach {
                        runCatching { addDisallowedApplication(it) }
                    }
                }
            }

            // Blocking
            setBlocking(false)

            // Mtu
            setMtu(TUN_MTU)

            // Session Name
            setSession("Meow")

            // Virtual Dns Server
            addDnsServer(TUN_DNS)

            // Open MainActivity
            setConfigureIntent(
                PendingIntent.getActivity(
                    self,
                    R.id.nf_vpn_status,
                    Intent().setComponent(Components.MAIN_ACTIVITY),
                    pendingIntentFlags(PendingIntent.FLAG_UPDATE_CURRENT)
                )
            )

            // Metered
            if (Build.VERSION.SDK_INT >= 29) {
                setMetered(false)
            }

            // System Proxy
            if (Build.VERSION.SDK_INT >= 29 && store.systemProxy) {
                listenHttp()?.let {
                    setHttpProxy(
                        ProxyInfo.buildDirectProxy(
                            it.address.hostAddress,
                            it.port,
                            HTTP_PROXY_BLACK_LIST + if (store.bypassPrivateNetwork) HTTP_PROXY_LOCAL_LIST else emptyList()
                        )
                    )
                }
            }

            if (store.allowBypass) {
                allowBypass()
            }

            TunModule.TunDevice(
                fd = establish()?.detachFd()
                    ?: throw NullPointerException("Establish VPN rejected by system"),
                gateway = "$TUN_GATEWAY/$TUN_SUBNET_PREFIX",
                portal = TUN_PORTAL,
                dns = if (store.dnsHijacking) NET_ANY else TUN_DNS,
            )
        }

        attach(device)
    }

    companion object {
        private const val TUN_MTU = 9000
        private const val TUN_SUBNET_PREFIX = 30
        private const val TUN_GATEWAY = "172.19.0.1"
        private const val TUN_PORTAL = "172.19.0.2"
        private const val TUN_DNS = TUN_PORTAL
        private const val NET_ANY = "0.0.0.0"

        private val HTTP_PROXY_LOCAL_LIST: List<String> = listOf(
            "localhost",
            "*.local",
            "127.*",
            "10.*",
            "172.16.*",
            "172.17.*",
            "172.18.*",
            "172.19.*",
            "172.2*",
            "172.30.*",
            "172.31.*",
            "192.168.*"
        )
        private val HTTP_PROXY_BLACK_LIST: List<String> = listOf(
            "*zhihu.com",
            "*zhimg.com",
            "*jd.com",
            "100ime-iat-api.xfyun.cn",
        )
    }
}
