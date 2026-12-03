package com.localwifibrowser.discovery

import android.content.Context
import android.net.Network
import android.net.wifi.WifiManager
import com.localwifibrowser.config.AppConfig.Discovery
import com.localwifibrowser.config.NetworkProtocol
import com.localwifibrowser.config.NetworkProtocol.Dns
import com.localwifibrowser.net.canonicalIp
import java.net.DatagramPacket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.NetworkInterface
import java.net.SocketTimeoutException
import java.util.concurrent.TimeUnit
import kotlin.random.Random
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * One-shot mDNS queries bound to the selected Wi-Fi interface. Responses are optional;
 * a missing answer is a normal discovery result, not a failure.
 */
class InterfaceMdns(
    private val network: Network,
    private val interfaceName: String?,
    private val acquireMulticastLock: () -> WifiManager.MulticastLock?,
) : AdvertisedServiceSource, HostResolver {
    private val hostCache = MdnsHostCache()

    override suspend fun discover(): List<AdvertisedEndpoint> = io { browse() }

    override suspend fun resolve(host: String): List<String> = io {
        if (!host.endsWith(".local")) emptyList() else resolveHost(host)
    }

    suspend fun reverseNames(address: String): List<String> = io { reverse(address) }

    private suspend fun <T> io(block: suspend () -> T): T = withContext(Dispatchers.IO) { block() }

    private fun browse(): List<AdvertisedEndpoint> {
        val initial = exchange(
            listOf(
                DnsCodec.query(Dns.HTTP_BROWSE_ID, "${Dns.HTTP_SERVICE}.${Dns.LOCAL_DOMAIN}", DNS_PTR, false, true),
                DnsCodec.query(Dns.HTTPS_BROWSE_ID, "${Dns.HTTPS_SERVICE}.${Dns.LOCAL_DOMAIN}", DNS_PTR, false, true),
            ),
            Discovery.MDNS_WAIT_MS,
        )
        val instances = initial.filter { it.type == DNS_PTR && it.ptrName != null && it.name.isServiceType() }
        var records = initial
        val unresolved = instances.mapNotNull { it.ptrName }.filter { name ->
            records.none { it.type == DNS_SRV && it.name.equals(name, true) }
        }
        if (unresolved.isNotEmpty()) {
            records = records + exchange(
                unresolved.mapIndexed { index, name ->
                    DnsCodec.query(Dns.SERVICE_LOOKUP_ID_BASE + index, name, DNS_SRV, false, true)
                },
                Discovery.MDNS_WAIT_MS,
            )
        }
        val targets = records.filter { it.type == DNS_SRV }.mapNotNull { it.srvTarget }.distinct().filter { target ->
            records.none { (it.type == DNS_A || it.type == DNS_AAAA) && it.name.equals(target, true) }
        }
        if (targets.isNotEmpty()) {
            records = records + exchange(
                targets.flatMapIndexed { index, target ->
                    listOf(
                        DnsCodec.query(Dns.IPV4_LOOKUP_ID_BASE + index, target, DNS_A, false, true),
                        DnsCodec.query(Dns.IPV6_LOOKUP_ID_BASE + index, target, DNS_AAAA, false, true),
                    )
                },
                Discovery.MDNS_WAIT_MS,
            )
        }
        return assemble(records)
    }

    private fun resolveHost(host: String): List<String> {
        val name = host.trim('.').lowercase()
        hostCache.get(name)?.let { return it }
        val queryId = Random.nextInt(Dns.MULTICAST_ID + 1, Dns.ID_MASK - 1)
        val records = exchange(
            listOf(
                DnsCodec.query(queryId, name, DNS_A, false, true),
                DnsCodec.query(queryId + 1, name, DNS_AAAA, false, true),
            ),
            Discovery.MDNS_WAIT_MS,
            stopAfterAnswer = { it.isAddressAnswerFor(name) && it.ttl > 0 },
            accepts = { it.id == queryId || it.id == queryId + 1 || it.id == Dns.MULTICAST_ID },
        )
        return hostCache.remember(name, records)
    }

    private fun reverse(address: String): List<String> {
        val name = runCatching { DnsCodec.reverseName(address) }.getOrNull() ?: return emptyList()
        return exchange(listOf(DnsCodec.query(Dns.REVERSE_LOOKUP_ID, name, DNS_PTR, false, true)), Discovery.MDNS_WAIT_MS)
            .mapNotNull { it.ptrName?.trim('.')?.lowercase() }
            .distinct()
    }

    private fun exchange(
        packets: List<ByteArray>,
        waitMs: Long,
        stopAfterAnswer: ((DnsRecord) -> Boolean)? = null,
        accepts: (DnsMessage) -> Boolean = { true },
    ): List<DnsRecord> {
        val nif = interfaceName?.let(NetworkInterface::getByName) ?: return emptyList()
        val socket = MulticastSocket(NetworkProtocol.EPHEMERAL_PORT)
        val lock = runCatching { acquireMulticastLock()?.apply { setReferenceCounted(false); acquire() } }.getOrNull()
        return try {
            network.bindSocket(socket)
            socket.timeToLive = Dns.MDNS_TTL
            runCatching { socket.networkInterface = nif }
            val group = InetAddress.getByName(Dns.MDNS_GROUP)
            runCatching { socket.joinGroup(InetSocketAddress(group, Dns.MDNS_PORT), nif) }
            packets.forEach { packet -> socket.send(DatagramPacket(packet, packet.size, group, Dns.MDNS_PORT)) }
            val records = mutableListOf<DnsRecord>()
            val buffer = ByteArray(Discovery.MDNS_PACKET_BYTES)
            var deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(waitMs)
            var gotAnswer = false
            while (!Thread.currentThread().isInterrupted) {
                val remaining = deadline - System.nanoTime()
                if (remaining <= 0) break
                val remainingMs = TimeUnit.NANOSECONDS.toMillis(remaining - 1) + 1
                socket.soTimeout = remainingMs.coerceAtMost(Discovery.MDNS_POLL_MS).toInt()
                val packet = DatagramPacket(buffer, buffer.size)
                try {
                    socket.receive(packet)
                } catch (_: SocketTimeoutException) {
                    continue
                }
                val parsed = runCatching {
                    DnsCodec.parse(packet.data.copyOfRange(packet.offset, packet.offset + packet.length))
                }.getOrNull() ?: continue
                if (!parsed.isResponse || parsed.responseCode != Dns.NO_ERROR || !accepts(parsed)) continue
                val answers = parsed.allRecords
                records += answers
                if (!gotAnswer && stopAfterAnswer != null && answers.any(stopAfterAnswer)) {
                    // A and AAAA can arrive separately; don't wait the full browse window.
                    gotAnswer = true
                    deadline = minOf(deadline, System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(Discovery.MDNS_ANSWER_GRACE_MS))
                }
            }
            records
        } catch (_: Exception) {
            emptyList()
        } finally {
            runCatching { socket.close() }
            if (lock?.isHeld == true) runCatching { lock.release() }
        }
    }

    private fun assemble(records: List<DnsRecord>): List<AdvertisedEndpoint> = records
        .filter { it.type == DNS_PTR && it.name.isServiceType() }
        .mapNotNull { ptr ->
            val instance = ptr.ptrName ?: return@mapNotNull null
            val srv = records.firstOrNull { it.type == DNS_SRV && it.name.equals(instance, true) } ?: return@mapNotNull null
            val port = srv.srvPort ?: return@mapNotNull null
            if (port !in NetworkProtocol.MIN_PORT..NetworkProtocol.MAX_PORT) return@mapNotNull null
            val target = srv.srvTarget?.trim('.')?.lowercase().orEmpty()
            val addresses = records.mapNotNull { record ->
                if ((record.type == DNS_A || record.type == DNS_AAAA) && record.name.equals(target, true)) {
                    record.address?.let(::canonicalIp)
                } else {
                    null
                }
            }.distinct()
            val host = target.ifBlank { addresses.firstOrNull() ?: return@mapNotNull null }
            AdvertisedEndpoint(
                name = instance.substringBefore('.'),
                scheme = if (ptr.name.startsWith(Dns.HTTPS_SERVICE)) "https" else "http",
                host = host,
                port = port,
                addresses = addresses,
            )
        }
        .distinctBy { "${it.scheme}|${it.host}|${it.port}" }

    private fun String.isServiceType(): Boolean = startsWith(Dns.HTTP_SERVICE) || startsWith(Dns.HTTPS_SERVICE)

}

internal fun Context.wifiManager(): WifiManager? = applicationContext.getSystemService(WifiManager::class.java)
