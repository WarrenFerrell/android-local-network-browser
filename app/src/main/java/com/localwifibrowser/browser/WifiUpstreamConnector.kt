package com.localwifibrowser.browser

import android.net.Network
import com.localwifibrowser.config.AppConfig
import com.localwifibrowser.config.NetworkProtocol
import com.localwifibrowser.net.NetworkSnapshot
import com.localwifibrowser.net.isIpLiteral
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit

internal class WifiUpstreamConnector(
    private val network: Network,
    private val snapshot: NetworkSnapshot,
    private val resolve: (String) -> List<InetAddress>,
    private val events: (String) -> Unit,
) {
    fun connect(host: String, port: Int, owner: UpstreamSocketOwner): Socket {
        if (port !in NetworkProtocol.MIN_PORT..NetworkProtocol.MAX_PORT) throw DestinationRejectedException("Invalid port")
        owner.checkOpen()
        val started = System.nanoTime()
        val addresses = if (isIpLiteral(host)) {
            listOfNotNull(runCatching { InetAddress.getByName(host) }.getOrNull())
        } else {
            resolve(host)
        }
        owner.checkOpen()
        if (addresses.isEmpty()) throw UnknownHostException(host)
        if (addresses.any { !snapshot.allows(it.hostAddress.orEmpty()) }) {
            throw DestinationRejectedException("$host is outside the selected Wi-Fi network")
        }
        val resolved = System.nanoTime()
        return connectToVettedAddress(addresses) { address, timeoutMs ->
            val socket = Socket()
            try {
                owner.register(socket)
                network.bindSocket(socket)
                socket.connect(InetSocketAddress(address, port), timeoutMs)
                val local = socket.localAddress?.hostAddress?.substringBefore('%')
                if (local == null || !snapshot.isOwn(local)) {
                    throw DestinationRejectedException("Traffic did not leave through the selected Wi-Fi network")
                }
                val dnsMs = TimeUnit.NANOSECONDS.toMillis(resolved - started)
                val tcpMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - resolved)
                events("Wi-Fi $local → $host:$port (${address.hostAddress}): lookup ${dnsMs} ms, TCP ${tcpMs} ms")
                socket
            } catch (error: Exception) {
                owner.close(socket)
                owner.checkOpen()
                throw error
            }
        }
    }
}

/** Try alternatives only before sending any request bytes, within one connect budget. */
internal fun <T> connectToVettedAddress(
    vettedAddresses: List<InetAddress>,
    nowNanos: () -> Long = System::nanoTime,
    connect: (InetAddress, Int) -> T,
): T {
    val distinct = vettedAddresses.distinct()
    val first = distinct.first()
    val otherFamily = distinct.firstOrNull { it.address.size != first.address.size }
    val candidates = (listOfNotNull(first, otherFamily) + distinct).distinct()
        .take(AppConfig.Browser.MAX_UPSTREAM_ADDRESS_ATTEMPTS)
    val deadline = nowNanos() + TimeUnit.MILLISECONDS.toNanos(AppConfig.Browser.UPSTREAM_CONNECT_BUDGET_MS)
    var failure: IOException? = null
    for ((index, address) in candidates.withIndex()) {
        val leftMs = TimeUnit.NANOSECONDS.toMillis(deadline - nowNanos())
        if (leftMs <= 0) break
        val attemptMs = (leftMs / (candidates.size - index)).toInt().coerceAtLeast(1)
        try {
            return connect(address, attemptMs)
        } catch (rejected: DestinationRejectedException) {
            throw rejected
        } catch (retired: ConnectionRetiredException) {
            throw retired
        } catch (error: IOException) {
            failure = error
        }
    }
    throw failure ?: SocketTimeoutException("Wi-Fi connection attempts timed out")
}
