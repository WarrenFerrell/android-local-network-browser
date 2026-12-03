package com.localwifibrowser.discovery

import android.content.Context
import android.net.DnsResolver
import android.net.Network
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.os.CancellationSignal
import androidx.annotation.RequiresApi
import com.localwifibrowser.net.canonicalIp
import com.localwifibrowser.net.isIpLiteral
import java.net.InetAddress
import java.util.Collections
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.random.Random
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Uses network-scoped platform discovery where the installed Android version supports it
 * and otherwise uses interface-scoped mDNS. Mechanisms that cannot be attributed to the
 * selected Wi-Fi network are skipped.
 */
class AndroidDiscoveryBackend(
    context: Context,
    private val network: Network,
    interfaceName: String?,
) : AdvertisedServiceSource, ReverseNameSource, HostResolver, AutoCloseable {
    private val nsd = context.getSystemService(NsdManager::class.java)
    private val executor = newDiscoveryCallbackExecutor()
    private val mdns = InterfaceMdns(network, interfaceName) {
        context.wifiManager()?.createMulticastLock("local-wifi-browser")
    }

    override suspend fun discover(): List<AdvertisedEndpoint> {
        val scoped = if (Build.VERSION.SDK_INT >= 33) {
            runCatching { browseWithNsd() }.getOrDefault(emptyList())
        } else {
            emptyList()
        }
        if (scoped.isNotEmpty()) return scoped
        return runCatching { mdns.discover() }.getOrDefault(emptyList())
    }

    override suspend fun lookup(address: String): List<ReverseName> {
        val names = (unicastPtr(address) + runCatching { mdns.reverseNames(address) }.getOrDefault(emptyList()))
            .map { it.trim('.').lowercase() }
            .filter { it.isNotEmpty() }
            .distinct()
        return names.map { name -> ReverseName(name, address, resolve(name)) }
    }

    override suspend fun resolve(host: String): List<String> = withContext(Dispatchers.IO) {
        if (isIpLiteral(host)) return@withContext listOfNotNull(canonicalIp(host))
        val multicast = if (host.endsWith(".local")) {
            runCatching { mdns.resolve(host) }.getOrDefault(emptyList())
        } else {
            emptyList()
        }
        if (multicast.isNotEmpty()) return@withContext multicast
        runCatching { network.getAllByName(host).mapNotNull { canonicalIp(it.hostAddress.orEmpty()) } }
            .getOrDefault(emptyList())
    }

    fun resolveBlocking(host: String): List<InetAddress> =
        kotlinx.coroutines.runBlocking(Dispatchers.IO) {
            resolve(host).mapNotNull { text -> runCatching { InetAddress.getByName(text) }.getOrNull() }
        }

    override fun close() {
        executor.shutdownNow()
    }

    @RequiresApi(33)
    private suspend fun browseWithNsd(): List<AdvertisedEndpoint> {
        val manager = nsd ?: return emptyList()
        val found = coroutineScope {
            listOf("_http._tcp" to "http", "_https._tcp" to "https").map { (type, scheme) ->
                async { scheme to listen(manager, type) }
            }.awaitAll()
        }
        return found.flatMap { (scheme, services) ->
            services.mapNotNull { service -> resolveService(manager, service)?.toEndpoint(scheme) }
        }
    }

    @RequiresApi(33)
    private suspend fun listen(manager: NsdManager, type: String): List<NsdServiceInfo> {
        val found = Collections.synchronizedList(mutableListOf<NsdServiceInfo>())
        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(serviceType: String) = Unit
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) = Unit
            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) = Unit
            override fun onDiscoveryStopped(serviceType: String) = Unit
            override fun onServiceLost(serviceInfo: NsdServiceInfo) = Unit
            override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                if (serviceInfo.network == network) found += serviceInfo
            }
        }
        return try {
            manager.discoverServices(type, NsdManager.PROTOCOL_DNS_SD, network, executor, listener)
            delay(SERVICE_WAIT_MS)
            found.toList()
        } finally {
            runCatching { manager.stopServiceDiscovery(listener) }
        }
    }

    @RequiresApi(33)
    private suspend fun resolveService(manager: NsdManager, info: NsdServiceInfo): NsdServiceInfo? =
        withTimeoutOrNull(RESOLVE_WAIT_MS) {
        suspendCancellableCoroutine { continuation ->
            val listener = object : NsdManager.ResolveListener {
                override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                    if (continuation.isActive) continuation.resume(null)
                }

                override fun onServiceResolved(serviceInfo: NsdServiceInfo) {
                    val accepted = serviceInfo.network == network && serviceInfo.port in 1..65535
                    if (continuation.isActive) continuation.resume(serviceInfo.takeIf { accepted })
                }
            }
            runCatching {
                if (Build.VERSION.SDK_INT >= 34) {
                    manager.resolveService(info, executor, listener)
                } else {
                    @Suppress("DEPRECATION")
                    manager.resolveService(info, listener)
                }
            }.onFailure {
                if (continuation.isActive) continuation.resume(null)
            }
        }
    }

    private fun NsdServiceInfo.toEndpoint(scheme: String): AdvertisedEndpoint? {
        val addresses = if (Build.VERSION.SDK_INT >= 34) {
            hostAddresses.mapNotNull { canonicalIp(it.hostAddress.orEmpty()) }
        } else {
            @Suppress("DEPRECATION")
            listOfNotNull(host?.hostAddress?.let(::canonicalIp))
        }
        val hostname = advertisedHostname(this)?.trim()?.trim('.')?.takeIf { it.isNotEmpty() }?.let {
            val lower = it.lowercase()
            if (lower.endsWith(".local")) lower else "$lower.local"
        }
        val hostName = hostname ?: addresses.firstOrNull() ?: return null
        return AdvertisedEndpoint(serviceName.orEmpty(), scheme, hostName, port, addresses)
    }

    private fun advertisedHostname(info: NsdServiceInfo): String? {
        if (Build.VERSION.SDK_INT < 33) return null
        if (android.os.ext.SdkExtensions.getExtensionVersion(Build.VERSION_CODES.TIRAMISU) < 17) return null
        return info.hostname
    }

    private suspend fun unicastPtr(address: String): List<String> {
        if (Build.VERSION.SDK_INT < 29) return emptyList()
        val query = runCatching {
            DnsCodec.query(Random.nextInt(1, 65535), DnsCodec.reverseName(address), DNS_PTR, true, false)
        }.getOrNull() ?: return emptyList()
        return suspendCancellableCoroutine { continuation ->
            val signal = CancellationSignal()
            continuation.invokeOnCancellation { signal.cancel() }
            runCatching {
                DnsResolver.getInstance().rawQuery(
                    network,
                    query,
                    DnsResolver.FLAG_NO_CACHE_LOOKUP,
                    executor,
                    signal,
                    object : DnsResolver.Callback<ByteArray> {
                        override fun onAnswer(answer: ByteArray, rcode: Int) {
                            val names = if (rcode == 0) {
                                runCatching { DnsCodec.parse(answer).answers.mapNotNull { it.ptrName } }
                                    .getOrDefault(emptyList())
                            } else {
                                emptyList()
                            }
                            if (continuation.isActive) continuation.resume(names)
                        }

                        override fun onError(error: DnsResolver.DnsException) {
                            if (continuation.isActive) continuation.resume(emptyList())
                        }
                    },
                )
            }.onFailure {
                if (continuation.isActive) continuation.resume(emptyList())
            }
        }
    }

    private companion object {
        const val SERVICE_WAIT_MS = 2_000L
        const val RESOLVE_WAIT_MS = 2_000L
    }
}

internal fun newDiscoveryCallbackExecutor(): ThreadPoolExecutor = ThreadPoolExecutor(
    1, 1, 0, TimeUnit.MILLISECONDS,
    LinkedBlockingQueue(),
    { runnable -> Thread(runnable, "local-wifi-discovery").apply { isDaemon = true } },
    // Android can dispatch stop and resolution callbacks after the session closes.
    // Throwing in execute() crashes Android's connectivity thread in this process.
    ThreadPoolExecutor.DiscardPolicy(),
)
