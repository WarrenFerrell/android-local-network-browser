package com.localwifibrowser.browser

import android.net.Network
import com.localwifibrowser.net.NetworkSnapshot
import com.localwifibrowser.net.isIpLiteral
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.UnknownHostException

class WifiUpstreamConnector(
    private val network: Network,
    private val snapshot: NetworkSnapshot,
    private val resolve: (String) -> List<InetAddress>,
    private val events: (String) -> Unit,
) {
    fun connect(host: String, port: Int): Socket {
        if (port !in 1..65535) throw DestinationRejectedException("Invalid port")
        val addresses = if (isIpLiteral(host)) {
            listOfNotNull(runCatching { InetAddress.getByName(host) }.getOrNull())
        } else {
            resolve(host)
        }
        if (addresses.isEmpty()) throw UnknownHostException(host)
        if (addresses.any { !snapshot.allows(it.hostAddress.orEmpty()) }) {
            throw DestinationRejectedException("$host is outside the selected Wi-Fi network")
        }
        val socket = Socket()
        try {
            network.bindSocket(socket)
            socket.connect(InetSocketAddress(addresses.first(), port), CONNECT_TIMEOUT_MS)
            val local = socket.localAddress?.hostAddress?.substringBefore('%')
            if (local == null || !snapshot.isOwn(local)) {
                throw DestinationRejectedException("Traffic did not leave through the selected Wi-Fi network")
            }
            events("Wi-Fi source $local connected to $host:$port")
            return socket
        } catch (error: Exception) {
            runCatching { socket.close() }
            throw error
        }
    }

    private companion object {
        const val CONNECT_TIMEOUT_MS = 5_000
    }
}
