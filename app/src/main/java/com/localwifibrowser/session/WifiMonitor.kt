package com.localwifibrowser.session

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.RouteInfo
import android.net.wifi.WifiInfo
import android.os.Build
import android.os.Build.VERSION_CODES
import android.os.Handler
import android.os.Looper
import com.localwifibrowser.config.AppConfig
import com.localwifibrowser.config.NetworkProtocol.OCTET_MASK
import com.localwifibrowser.discovery.wifiManager
import com.localwifibrowser.net.IpPrefixRule
import com.localwifibrowser.net.NetworkSnapshot
import com.localwifibrowser.net.canonicalIp
import com.localwifibrowser.net.wifiCacheKey
import java.net.Inet4Address
import java.net.Inet6Address
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow

data class WifiSession(val network: Network, val snapshot: NetworkSnapshot)

data class WifiEvent(val generation: Long, val session: WifiSession?)

class WifiMonitor(context: Context) {
    private val connectivity = context.getSystemService(ConnectivityManager::class.java)
    private val wifi = context.wifiManager()

    fun events(): Flow<WifiEvent> = callbackFlow {
        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()
        val records = LinkedHashMap<Network, Observed>()
        var selected: Network? = null
        var generation = 0L
        var published: String? = null
        var sawSession = false

        fun publish() {
            val network = selected
            val observed = network?.let(records::get)
            val capabilities = observed?.capabilities
            val link = observed?.link
            val usable = network != null && observed?.blocked == false && capabilities != null && link != null &&
                capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
                !capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
            if (!usable) {
                if (published != null || !sawSession) {
                    generation += 1
                    published = null
                    sawSession = true
                    trySend(WifiEvent(generation, null))
                }
                return
            }
            val snapshot = snapshotOf(generation + 1, capabilities, link)
            val fingerprint = fingerprint(snapshot)
            if (fingerprint == published) return
            generation += 1
            published = fingerprint
            sawSession = true
            trySend(WifiEvent(generation, WifiSession(network, snapshot.copy(generation = generation))))
        }

        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                records.getOrPut(network) { Observed() }
                if (selected == null || records[selected] == null) selected = network
            }

            override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
                records.getOrPut(network) { Observed() }.capabilities = networkCapabilities
                if (selected == null) selected = network
                publish()
            }

            override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
                records.getOrPut(network) { Observed() }.link = linkProperties
                if (selected == null) selected = network
                publish()
            }

            override fun onBlockedStatusChanged(network: Network, blocked: Boolean) {
                records.getOrPut(network) { Observed() }.blocked = blocked
                publish()
            }

            override fun onLost(network: Network) {
                records.remove(network)
                if (selected == network) {
                    selected = records.keys.firstOrNull()
                    published = null
                }
                publish()
            }
        }
        connectivity.registerNetworkCallback(request, callback)
        Handler(Looper.getMainLooper()).postDelayed({
            if (!sawSession) publish()
        }, AppConfig.Wifi.INITIAL_STATUS_DELAY_MS)
        awaitClose { connectivity.unregisterNetworkCallback(callback) }
    }

    private fun snapshotOf(generation: Long, capabilities: NetworkCapabilities, link: LinkProperties): NetworkSnapshot {
        val prefixes = buildList {
            link.linkAddresses.forEach { address ->
                if (address.prefixLength > 0) add(IpPrefixRule(address.address.address, address.prefixLength))
            }
            link.routes.forEach { route ->
                if (route.hasSelectedGateway() || route.isDefaultRoute || route.destination.prefixLength <= 0) return@forEach
                add(IpPrefixRule(route.destination.address.address, route.destination.prefixLength))
            }
        }.distinctBy { it.address.contentHashCode().toString() + ":" + it.prefixLength + ":" + it.address.size }
        val info = wifiInfo(capabilities)
        return NetworkSnapshot(
            generation = generation,
            prefixes = prefixes,
            gateway = gateway(link.routes),
            dhcp = if (Build.VERSION.SDK_INT >= VERSION_CODES.R) link.dhcpServerAddress?.hostAddress?.substringBefore('%') else null,
            cacheKey = wifiCacheKey(info?.networkId ?: -1, info?.bssid),
            interfaceName = link.interfaceName,
            ownAddresses = link.linkAddresses.mapNotNull { canonicalIp(it.address.hostAddress.orEmpty()) },
            dnsServers = link.dnsServers.mapNotNull { canonicalIp(it.hostAddress.orEmpty()) },
        )
    }

    private fun gateway(routes: List<RouteInfo>): String? {
        val usable = routes.filter { route -> route.hasSelectedGateway() }
        val selected = usable.firstOrNull { it.isDefaultRoute && it.gateway is Inet4Address }?.gateway
            ?: usable.firstOrNull { it.gateway is Inet4Address }?.gateway
            ?: usable.firstOrNull { it.gateway is Inet6Address && it.gateway?.isLinkLocalAddress == false }?.gateway
        return selected?.hostAddress?.substringBefore('%')?.let(::canonicalIp)
    }

    private fun RouteInfo.hasSelectedGateway(): Boolean {
        val selected = gateway ?: return false
        if (selected.isAnyLocalAddress || selected.isMulticastAddress) return false
        return if (Build.VERSION.SDK_INT >= VERSION_CODES.Q) hasGateway() else true
    }

    private fun wifiInfo(capabilities: NetworkCapabilities): WifiInfo? = runCatching {
        if (Build.VERSION.SDK_INT >= VERSION_CODES.Q) capabilities.transportInfo as? WifiInfo
        else wifi?.connectionInfo
    }.getOrNull()

    private fun fingerprint(snapshot: NetworkSnapshot): String = listOf(
        snapshot.interfaceName,
        snapshot.gateway,
        snapshot.dhcp,
        snapshot.cacheKey,
        snapshot.ownAddresses.sorted().joinToString(),
        snapshot.dnsServers.sorted().joinToString(),
        snapshot.prefixes.joinToString { prefix ->
            prefix.address.joinToString(".") { (it.toInt() and OCTET_MASK).toString() } + "/" + prefix.prefixLength
        },
    ).joinToString("|")

    private class Observed {
        var capabilities: NetworkCapabilities? = null
        var link: LinkProperties? = null
        var blocked: Boolean = false
    }
}
