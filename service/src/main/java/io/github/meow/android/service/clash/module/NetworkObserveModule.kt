package io.github.meow.android.service.clash.module

import android.app.Service
import android.net.*
import android.os.Build
import androidx.core.content.getSystemService
import io.github.meow.android.common.log.Log
import io.github.meow.android.core.Clash
import io.github.meow.android.service.util.resolveDnsServers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.trySendBlocking
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap

class NetworkObserveModule(service: Service) : Module<Network?>(service) {
    private data class Action(
        val type: Type,
        val network: Network,
        val linkProperties: LinkProperties? = null,
        val score: Int? = null,
    ) {
        enum class Type { Available, Lost, Changed, CapabilitiesChanged }
    }

    private val connectivity = service.getSystemService<ConnectivityManager>()!!
    private val actions = Channel<Action>(Channel.UNLIMITED)
    private val lastScores = ConcurrentHashMap<Network, Int>()
    private val request = NetworkRequest.Builder().apply {
        addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
        addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_RESTRICTED)
    }.build()
    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            actions.trySendBlocking(Action(Action.Type.Available, network))
        }

        override fun onLost(network: Network) {
            lastScores.remove(network)
            actions.trySendBlocking(Action(Action.Type.Lost, network))
        }

        override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
            actions.trySendBlocking(Action(Action.Type.Changed, network, linkProperties = linkProperties))
        }

        override fun onCapabilitiesChanged(
            network: Network,
            networkCapabilities: NetworkCapabilities,
        ) {
            val score = scoreOf(networkCapabilities)
            if (lastScores.put(network, score) != score) {
                actions.trySendBlocking(
                    Action(Action.Type.CapabilitiesChanged, network, score = score)
                )
            }
        }
    }

    private fun scoreOf(cap: NetworkCapabilities?): Int {
        if (cap == null) return -1
        val transportIdx = TRANSPORT_PRIORITY.indexOfFirst { cap.hasTransport(it) }
        val validatedBonus =
            if (Build.VERSION.SDK_INT >= 23 &&
                cap.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
            ) 100 else 0
        return validatedBonus + transportIdx
    }

    override suspend fun run() {
        try {
            connectivity.registerNetworkCallback(request, callback)
        } catch (e: Exception) {
            Log.w("Observe network failed: $e", e)

            return
        }

        try {
            val networks = mutableSetOf<Network>()
            val linkProps = mutableMapOf<Network, LinkProperties>()
            val scores = mutableMapOf<Network, Int>()
            var lastDns: List<String>? = null
            var lastDefaultNetwork: Network? = null
            var hasEmittedDefault = false

            while (true) {
                val action = actions.receive()

                val resolveDefault = when (action.type) {
                    Action.Type.Available -> {
                        networks.add(action.network)
                        connectivity.getLinkProperties(action.network)?.let {
                            linkProps[action.network] = it
                        }
                        scores[action.network] = lastScores[action.network]
                            ?: scoreOf(connectivity.getNetworkCapabilities(action.network))
                        true
                    }
                    Action.Type.Lost -> {
                        networks.remove(action.network)
                        linkProps.remove(action.network)
                        scores.remove(action.network)
                        true
                    }
                    Action.Type.Changed -> {
                        if (action.network in networks && action.linkProperties != null) {
                            linkProps[action.network] = action.linkProperties
                        }
                        false
                    }
                    Action.Type.CapabilitiesChanged -> {
                        if (action.network in networks && action.score != null) {
                            scores[action.network] = action.score
                            true
                        } else {
                            false
                        }
                    }
                }

                // Order networks by validated status & transport priority so active Wi-Fi/Ethernet
                // DNS servers precede secondary/carrier networks, and drop unscoped link-local IPv6.
                val sortedNetworks = networks.sortedByDescending { net ->
                    scores[net] ?: scoreOf(connectivity.getNetworkCapabilities(net))
                }
                val defaultNetwork = sortedNetworks.firstOrNull()
                val dns = sortedNetworks.flatMap { net ->
                    linkProps[net]?.resolveDnsServers() ?: connectivity.resolveDnsServers(net)
                }.distinct()

                val defaultChanged = resolveDefault && (!hasEmittedDefault || defaultNetwork != lastDefaultNetwork)
                if (dns != lastDns || defaultChanged) {
                    lastDns = dns
                    Clash.notifyDnsChanged(dns)
                    Log.d("DNS: $dns")
                }

                if (defaultChanged) {
                    hasEmittedDefault = true
                    lastDefaultNetwork = defaultNetwork
                    enqueueEvent(defaultNetwork)
                    Log.d("Network: $defaultNetwork of $networks")
                }
            }
        } finally {
            withContext(NonCancellable) {
                enqueueEvent(null)

                Clash.notifyDnsChanged(emptyList())

                runCatching {
                    connectivity.unregisterNetworkCallback(callback)
                }
            }
        }
    }

    companion object {
        private val TRANSPORT_PRIORITY = sequence {
            yield(NetworkCapabilities.TRANSPORT_CELLULAR)

            if (Build.VERSION.SDK_INT >= 27) {
                yield(NetworkCapabilities.TRANSPORT_LOWPAN)
            }

            yield(NetworkCapabilities.TRANSPORT_BLUETOOTH)

            if (Build.VERSION.SDK_INT >= 26) {
                yield(NetworkCapabilities.TRANSPORT_WIFI_AWARE)
            }

            yield(NetworkCapabilities.TRANSPORT_WIFI)

            if (Build.VERSION.SDK_INT >= 31) {
                yield(NetworkCapabilities.TRANSPORT_USB)
            }

            yield(NetworkCapabilities.TRANSPORT_ETHERNET)
        }.toList()
    }
}