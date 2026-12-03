package com.localwifibrowser.discovery

import com.localwifibrowser.config.AppConfig
import com.localwifibrowser.config.NetworkProtocol
import com.localwifibrowser.net.NetworkSnapshot
import com.localwifibrowser.net.canonicalIp
import com.localwifibrowser.net.isIpLiteral
import com.localwifibrowser.net.sameIp
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration

enum class DiscoveryStage {
    CACHE,
    ADVERTISED,
    REVERSE,
    GATEWAY,
    DHCP,
}

data class AdvertisedEndpoint(
    val name: String,
    val scheme: String,
    val host: String,
    val port: Int,
    val addresses: List<String>,
)

data class ReverseName(
    val name: String,
    val queriedAddress: String,
    val forwardAddresses: List<String>,
)

enum class ProbeFailure {
    TIMEOUT,
    TLS,
    UNREACHABLE,
    NOT_HTTP,
}

data class ProbeResponse(
    val httpStatus: Int? = null,
    val location: String? = null,
    val failure: ProbeFailure? = null,
)

data class VerifiedUrl(
    val url: HttpUrl,
    val addresses: List<String>,
    val stage: DiscoveryStage,
)

sealed class DiscoveryOutcome {
    data class Results(val urls: List<VerifiedUrl>, val stage: DiscoveryStage) : DiscoveryOutcome()
    data class NeedsManual(val reason: String) : DiscoveryOutcome()
    data object Cancelled : DiscoveryOutcome()
}

interface UrlCache {
    fun read(cacheKey: String): String?
    fun write(cacheKey: String, url: String)
}

interface AdvertisedServiceSource {
    suspend fun discover(): List<AdvertisedEndpoint>
}

interface ReverseNameSource {
    suspend fun lookup(address: String): List<ReverseName>
}

interface HostResolver {
    suspend fun resolve(host: String): List<String>
}

interface EndpointProbe {
    suspend fun probe(url: HttpUrl): ProbeResponse
}

class DiscoveryEngine(
    private val snapshot: NetworkSnapshot,
    private val cache: UrlCache,
    private val services: AdvertisedServiceSource,
    private val reverse: ReverseNameSource,
    private val resolver: HostResolver,
    private val probe: EndpointProbe,
    private val ports: List<SchemePort>,
    private val stageTimeout: Duration,
    private val overallTimeout: Duration,
    private val isCurrent: () -> Boolean,
    private val trace: (String) -> Unit = {},
) {
    suspend fun discover(useCache: Boolean): DiscoveryOutcome = guarded {
        withTimeoutOrNull(overallTimeout) {
            if (useCache) {
                val cached = verifyCache()
                if (cached != null) return@withTimeoutOrNull cached
            }
            val advertised = verifyAdvertised()
            if (advertised != null) return@withTimeoutOrNull advertised
            val named = verifyReverseNames()
            if (named != null) return@withTimeoutOrNull named
            val gateway = verifyAddress(snapshot.gateway, DiscoveryStage.GATEWAY)
            if (gateway != null) return@withTimeoutOrNull gateway
            if (snapshot.dhcp != null && snapshot.gateway != null && sameIp(snapshot.dhcp, snapshot.gateway)) {
                trace("DHCP: same address as the gateway (already checked)")
            } else {
                val dhcp = verifyAddress(snapshot.dhcp, DiscoveryStage.DHCP)
                if (dhcp != null) return@withTimeoutOrNull dhcp
            }
            DiscoveryOutcome.NeedsManual("No server found automatically. Enter the address and tap Go.")
        } ?: DiscoveryOutcome.NeedsManual("Automatic discovery timed out. Enter the address and tap Go.")
    }

    private suspend fun verifyCache(): DiscoveryOutcome.Results? {
        val key = snapshot.cacheKey ?: run {
            trace("CACHE: Wi-Fi identity unavailable")
            return null
        }
        return finishStage(DiscoveryStage.CACHE) { listOfNotNull(cache.read(key)?.let { HttpUrl.parse(it) }) }
    }

    private suspend fun verifyAdvertised(): DiscoveryOutcome.Results? = finishStage(DiscoveryStage.ADVERTISED) {
        services.discover().flatMap { endpoint ->
            if (endpoint.port !in NetworkProtocol.MIN_PORT..NetworkProtocol.MAX_PORT) return@flatMap emptyList()
            buildList {
                if (!endpoint.hostIsLiteral()) add(HttpUrl(endpoint.scheme, endpoint.host.normalizedHost(), endpoint.port, "/"))
                endpoint.addresses.forEach { address ->
                    val literal = canonicalIp(address) ?: return@forEach
                    add(HttpUrl(endpoint.scheme, literal, endpoint.port, "/"))
                }
            }
        }
    }

    private suspend fun verifyReverseNames(): DiscoveryOutcome.Results? = finishStage(DiscoveryStage.REVERSE) {
        val addresses = listOfNotNull(snapshot.gateway, snapshot.dhcp)
            .mapNotNull { canonicalIp(it) }
            .distinct()
        reverse.lookupAll(addresses)
            .map { it.copy(name = it.name.normalizedHost()) }
            .filter { name ->
                name.name.isNotEmpty() &&
                    !name.nameIsLiteral() &&
                    name.forwardAddresses.any { sameIp(it, name.queriedAddress) }
            }
            .sortedByDescending { it.name.endsWith(".local") }
            .flatMap { name -> ports.map { port -> HttpUrl(port.scheme, name.name, port.port, "/") } }
    }

    private suspend fun verifyAddress(address: String?, stage: DiscoveryStage): DiscoveryOutcome.Results? {
        val literal = address?.let(::canonicalIp)
        if (literal == null) {
            trace("$stage: no usable address supplied by Android")
            return null
        }
        trace("$stage: checking $literal")
        return finishStage(stage) { ports.map { HttpUrl(it.scheme, literal, it.port, "/") } }
    }

    private suspend fun finishStage(
        stage: DiscoveryStage, candidates: suspend () -> List<HttpUrl>,
    ): DiscoveryOutcome.Results? {
        checkCurrent()
        val verified = ConcurrentLinkedQueue<VerifiedUrl>()
        val completed = withTimeoutOrNull(stageTimeout) {
            coroutineScope {
                candidates().distinctBy(HttpUrl::canonical).forEach { candidate ->
                    launch { validate(candidate, stage, depth = 0)?.let(verified::add) }
                }
            }
            true
        } == true
        checkCurrent()
        // A silent port or service must not erase the results that already responded.
        val deduped = dedupe(verified.toList())
        val summary = if (deduped.isEmpty()) "no verified server" else "${deduped.size} verified server(s)"
        trace("$stage: $summary${if (completed) "" else " before the stage timed out"}")
        return deduped.takeIf { it.isNotEmpty() }?.let { DiscoveryOutcome.Results(it, stage) }
    }

    private suspend fun validate(url: HttpUrl, stage: DiscoveryStage, depth: Int): VerifiedUrl? {
        checkCurrent()
        val addresses = resolveAddresses(url.host)
        if (addresses.isEmpty() || !addresses.all(snapshot::allows)) {
            val reason = if (addresses.isEmpty()) "name not resolved on Wi-Fi" else "outside selected Wi-Fi"
            trace("$stage ${url.canonical()}: $reason")
            return null
        }
        val response = try {
            probe.probe(url)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            trace("$stage ${url.canonical()}: probe failed")
            return null
        }
        checkCurrent()
        val status = response.httpStatus
        val result = response.failure?.name?.lowercase() ?: status?.let { "HTTP $it" } ?: "no HTTP response"
        trace("$stage ${url.canonical()}: $result")
        if (response.failure != null || status == null || status !in NetworkProtocol.Http.STATUS_CODES) return null
        if (status in NetworkProtocol.Http.REDIRECT_STATUS_CODES) {
            if (depth >= AppConfig.Discovery.MAX_REDIRECTS) return null
            val redirected = response.location?.let { HttpUrl.resolve(url, it) }
                ?: return null
            val preserved = if (!url.hostIsLiteral && redirected.hostIsLiteral && addresses.any { sameIp(it, redirected.host) }) {
                redirected.copy(host = url.host)
            } else {
                redirected
            }
            return validate(preserved, stage, depth + 1)
        }
        return VerifiedUrl(url, addresses, stage)
    }

    private suspend fun resolveAddresses(host: String): List<String> =
        try {
            if (isIpLiteral(host)) listOf(host) else resolver.resolve(host)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            emptyList()
        }

    private suspend fun ReverseNameSource.lookupAll(addresses: List<String>): List<ReverseName> =
        addresses.flatMap { address -> lookup(address) }

    private suspend fun checkCurrent() {
        currentCoroutineContext().ensureActive()
        if (!isCurrent()) throw StaleDiscovery()
    }

    private suspend fun guarded(block: suspend () -> DiscoveryOutcome): DiscoveryOutcome =
        try {
            val outcome = block()
            if (!isCurrent()) DiscoveryOutcome.Cancelled else outcome
        } catch (_: StaleDiscovery) {
            DiscoveryOutcome.Cancelled
        } catch (cancelled: CancellationException) {
            throw cancelled
        }

    private class StaleDiscovery : RuntimeException()
}

internal fun dedupe(items: List<VerifiedUrl>): List<VerifiedUrl> {
    val unique = LinkedHashMap<String, VerifiedUrl>()
    items.forEach { unique.putIfAbsent(it.url.canonical(), it) }
    val values = unique.values.toList()
    val named = values.filter { !it.url.hostIsLiteral }
    val dropped = values.filter { item ->
        item.url.hostIsLiteral && named.any { name ->
            name.url.scheme == item.url.scheme &&
                name.url.port == item.url.port &&
                name.url.path == item.url.path &&
                name.addresses.any { sameIp(it, item.url.host) }
        }
    }.map { it.url.canonical() }.toSet()
    return values
        .filter { it.url.canonical() !in dropped }
        .sortedWith(compareByDescending<VerifiedUrl> { it.url.host.endsWith(".local") }.thenBy { it.url.canonical() })
}

private fun AdvertisedEndpoint.hostIsLiteral(): Boolean = isIpLiteral(host)

private fun ReverseName.nameIsLiteral(): Boolean = isIpLiteral(name)

private fun String.normalizedHost(): String = trim().trimEnd('.').lowercase()
