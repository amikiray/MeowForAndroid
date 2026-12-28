package io.github.meow.android.service.util

import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network

fun LinkProperties.resolveDnsServers(): List<String> {
    return dnsServers
        .filterNot { it.isLinkLocalAddress }
        .map { it.asSocketAddressText(53) }
}

fun ConnectivityManager.resolveDnsServers(network: Network?): List<String> {
    val properties = getLinkProperties(network) ?: return emptyList()

    return properties.resolveDnsServers()
}

fun ConnectivityManager.resolvePrimaryDns(network: Network?): String? {
    return resolveDnsServers(network).firstOrNull()
}
