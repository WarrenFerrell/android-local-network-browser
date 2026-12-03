package com.localwifibrowser.discovery

import com.localwifibrowser.net.NetworkSnapshot
import com.localwifibrowser.net.canonicalIp
import com.localwifibrowser.net.isIpLiteral
import com.localwifibrowser.net.sameIp
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withTimeout
import kotlin.time.Duration

enum class DiscoveryStage {
    CACHE,
    ADVERTISED,
    REVERSE,
    GATEWAY,
    DHCP,
    MANUAL,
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
) {
    suspend fun discover(useCache: Boolean): DiscoveryOutcome = guarded {
        withTimeout(overallTimeout) {
            if (useCache) {
                val cached = verifyCache()
                if (cached != null) return@withTimeout cached
            }
            val advertised = verifyAdvertised()
            if (advertised != null) return@withTimeout advertised
            val named = verifyReverseNames()
            if (named != null) return@withTimeout named
            val gateway = verifyAddress(snapshot.gateway, DiscoveryStage.GATEWAY)
            if (gateway != null) return@withTimeout gateway
            if (snapshot.dhcp != null && !sameIp(snapshot.dhcp, snapshot.gateway.orEmpty())) {
                val dhcp = verifyAddress(snapshot.dhcp, DiscoveryStage.DHCP)
                if (dhcp != null) return@withTimeout dhcp
            }
            DiscoveryOutcome.NeedsManual("No local web server responded. Enter its URL to continue.")
        }
    }

    suspend fun validateManual(raw: String): DiscoveryOutcome = guarded {
        val url = HttpUrl.parse(raw)
            ?: return@guarded DiscoveryOutcome.NeedsManual("Enter an HTTP or HTTPS URL on this Wi-Fi network.")
        var reason = "The local server did not return an HTTP response."
        val verified = validate(url, DiscoveryStage.MANUAL, depth = 0) { reason = it }
            ?: return@guarded DiscoveryOutcome.NeedsManual(reason)
        remember(verified.url)
        DiscoveryOutcome.Results(listOf(verified), DiscoveryStage.MANUAL)
    }

    fun remember(url: HttpUrl) {
        val key = snapshot.cacheKey ?: return
        cache.write(key, url.canonical())
    }

    private suspend fun verifyCache(): DiscoveryOutcome.Results? {
        val key = snapshot.cacheKey ?: return null
        return stageOrNull {
            val saved = cache.read(key) ?: return@stageOrNull null
            val url = HttpUrl.parse(saved) ?: return@stageOrNull null
            val verified = validate(url, DiscoveryStage.CACHE, depth = 0) ?: return@stageOrNull null
            DiscoveryOutcome.Results(listOf(verified), DiscoveryStage.CACHE)
        }
    }

    private suspend fun verifyAdvertised(): DiscoveryOutcome.Results? = stageOrNull {
        val candidates = services.discover().flatMap { endpoint ->
            if (endpoint.port !in 1..65535) return@flatMap emptyList()
            buildList {
                if (!endpoint.hostIsLiteral()) add(HttpUrl(endpoint.scheme, endpoint.host.normalizedHost(), endpoint.port, "/"))
                endpoint.addresses.forEach { address ->
                    val literal = canonicalIp(address) ?: return@forEach
                    add(HttpUrl(endpoint.scheme, literal, endpoint.port, "/"))
                }
            }
        }
        finishStage(candidates, DiscoveryStage.ADVERTISED)
    }

    private suspend fun verifyReverseNames(): DiscoveryOutcome.Results? = stageOrNull {
        val addresses = listOfNotNull(snapshot.gateway, snapshot.dhcp)
            .mapNotNull { canonicalIp(it) }
            .distinct()
        if (addresses.isEmpty()) return@stageOrNull null
        val candidates = reverse.lookupAll(addresses)
            .map { it.copy(name = it.name.normalizedHost()) }
            .filter { name ->
                name.name.isNotEmpty() &&
                    !name.nameIsLiteral() &&
                    name.forwardAddresses.any { sameIp(it, name.queriedAddress) }
            }
            .sortedByDescending { it.name.endsWith(".local") }
            .flatMap { name -> ports.map { port -> HttpUrl(port.scheme, name.name, port.port, "/") } }
        finishStage(candidates, DiscoveryStage.REVERSE)
    }

    private suspend fun verifyAddress(address: String?, stage: DiscoveryStage): DiscoveryOutcome.Results? {
        val literal = address?.let(::canonicalIp) ?: return null
        if (!snapshot.allows(literal)) return null
        return stageOrNull {
            finishStage(ports.map { HttpUrl(it.scheme, literal, it.port, "/") }, stage)
        }
    }

    private suspend fun finishStage(candidates: List<HttpUrl>, stage: DiscoveryStage): DiscoveryOutcome.Results? {
        checkCurrent()
        val unique = LinkedHashMap<String, HttpUrl>()
        candidates.forEach { unique.putIfAbsent(it.canonical(), it) }
        val verified = coroutineScope {
            unique.values.map { candidate ->
                async { validate(candidate, stage, depth = 0) }
            }.awaitAll().filterNotNull()
        }
        val deduped = dedupe(verified)
        if (deduped.isEmpty()) return null
        checkCurrent()
        return DiscoveryOutcome.Results(deduped, stage)
    }

    private suspend fun validate(
        url: HttpUrl,
        stage: DiscoveryStage,
        depth: Int,
        onRejected: (String) -> Unit = {},
    ): VerifiedUrl? {
        fun reject(reason: String): VerifiedUrl? {
            onRejected(reason)
            return null
        }
        checkCurrent()
        val addresses = resolveAddresses(url.host)
        if (addresses.isEmpty()) return reject("Couldn't find ${url.host} on this Wi-Fi network.")
        if (!addresses.all(snapshot::allows)) {
            return reject("The ${if (depth == 0) "address is" else "redirect goes"} outside this Wi-Fi network.")
        }
        val response = try {
            probe.probe(url)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            return reject("Couldn't connect to the server on this Wi-Fi network.")
        }
        checkCurrent()
        val status = response.httpStatus
        if (response.failure != null || status == null || status !in 100..599) {
            return reject(when (response.failure) {
                ProbeFailure.TIMEOUT -> "The server did not respond in time on this Wi-Fi network."
                ProbeFailure.TLS -> "The server's HTTPS certificate or hostname could not be verified."
                ProbeFailure.UNREACHABLE -> "Couldn't connect to the server on this Wi-Fi network."
                ProbeFailure.NOT_HTTP, null -> "The local server did not return an HTTP response."
            })
        }
        if (status in 300..399) {
            if (depth >= 2) return reject("The local server redirected too many times.")
            val redirected = response.location?.let { HttpUrl.resolve(url, it) }
                ?: return reject("The local server returned an invalid redirect.")
            val preserved = if (!url.hostIsLiteral && redirected.hostIsLiteral && addresses.any { sameIp(it, redirected.host) }) {
                redirected.copy(host = url.host)
            } else {
                redirected
            }
            return validate(preserved, stage, depth + 1, onRejected)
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

    private suspend fun <T> stageOrNull(block: suspend () -> T): T? {
        checkCurrent()
        return try {
            withTimeout(stageTimeout) { block() }
        } catch (timeout: kotlinx.coroutines.TimeoutCancellationException) {
            currentCoroutineContext().ensureActive()
            null
        }
    }

    private fun checkCurrent() {
        if (!isCurrent()) throw StaleDiscovery()
    }

    private suspend fun guarded(block: suspend () -> DiscoveryOutcome): DiscoveryOutcome =
        try {
            val outcome = block()
            if (!isCurrent()) DiscoveryOutcome.Cancelled else outcome
        } catch (_: StaleDiscovery) {
            DiscoveryOutcome.Cancelled
        } catch (timeout: kotlinx.coroutines.TimeoutCancellationException) {
            if (!isCurrent() || !currentCoroutineContext().isActive) throw timeout
            DiscoveryOutcome.NeedsManual("Discovery timed out before a local web server responded.")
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
