package com.localwifibrowser.discovery

import com.localwifibrowser.net.NetworkSnapshot
import com.localwifibrowser.net.prefix
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

class DiscoveryEngineTest {
    @Test
    fun cachedUrlStopsDiscovery() = runTest {
        val harness = harness(cacheKey = "wifi:7:10:20:30:40:50:60")
        harness.cache.values["wifi:7:10:20:30:40:50:60"] = "http://printer.local/admin"
        harness.resolutions["printer.local"] = listOf("192.168.1.50")
        harness.responses["http://printer.local/admin"] = ok()
        harness.services = { error("advertised discovery should not run") }
        val outcome = harness.engine().discover(useCache = true) as DiscoveryOutcome.Results
        assertEquals(listOf("http://printer.local/admin"), outcome.urls.map { it.url.canonical() })
        assertEquals(DiscoveryStage.CACHE, outcome.stage)
    }

    @Test
    fun rediscoverIgnoresCachedUrl() = runTest {
        val harness = harness(cacheKey = "wifi:7:10:20:30:40:50:60")
        harness.cache.values["wifi:7:10:20:30:40:50:60"] = "http://old.local/"
        harness.servicesResult = listOf(service("new.local", 8080, "192.168.1.51"))
        harness.resolutions["new.local"] = listOf("192.168.1.51")
        harness.responses["http://new.local:8080/"] = ok()
        val outcome = harness.engine().discover(useCache = false) as DiscoveryOutcome.Results
        assertEquals("http://new.local:8080/", outcome.urls.single().url.canonical())
        assertFalse(harness.probed.contains("http://old.local/"))
    }

    @Test
    fun multipleAdvertisedResultsAreDeduplicated() = runTest {
        val harness = harness()
        harness.servicesResult = listOf(
            service("printer.local", 8080, "192.168.1.50"),
            service("printer.local", 8080, "192.168.1.50"),
            service("camera.local", 8080, "192.168.1.51"),
        )
        harness.resolutions["printer.local"] = listOf("192.168.1.50")
        harness.resolutions["camera.local"] = listOf("192.168.1.51")
        harness.defaultProbe = ok()
        val outcome = harness.engine().discover(useCache = false) as DiscoveryOutcome.Results
        assertEquals(setOf("http://printer.local:8080/", "http://camera.local:8080/"), outcome.urls.map { it.url.canonical() }.toSet())
        assertTrue(outcome.urls.none { it.url.host == "192.168.1.50" })
    }

    @Test
    fun advertisedPortIsUsedInsteadOfPreferredPorts() = runTest {
        val harness = harness()
        harness.servicesResult = listOf(service("printer.local", 8080, "192.168.1.50"))
        harness.resolutions["printer.local"] = listOf("192.168.1.50")
        harness.defaultProbe = ok()
        harness.engine().discover(useCache = false)
        assertTrue(harness.probed.all { it.contains(":8080") })
        assertFalse(harness.probed.any { it.endsWith(":80/") || it.endsWith(":9999/") || it.endsWith(":443/") })
    }

    @Test
    fun reverseNameMustResolveToQueriedAddress() = runTest {
        val harness = harness(gateway = "192.168.1.1", dhcp = null)
        harness.names = listOf(
            ReverseName("wrong.local", "192.168.1.1", listOf("10.9.9.9")),
            ReverseName("gateway.local", "192.168.1.1", listOf("192.168.1.1")),
        )
        harness.resolutions["gateway.local"] = listOf("192.168.1.1")
        harness.responses["http://gateway.local/"] = ok()
        val outcome = harness.engine().discover(useCache = false) as DiscoveryOutcome.Results
        assertEquals("gateway.local", outcome.urls.single().url.host)
        assertFalse(harness.probed.any { it.contains("wrong.local") })
        assertFalse(harness.probed.any { it.contains("192.168.1.1") })
    }

    @Test
    fun localNamesStayVisibleAndSortFirst() = runTest {
        val harness = harness(gateway = "192.168.1.1", dhcp = null)
        harness.names = listOf(
            ReverseName("gateway.lan", "192.168.1.1", listOf("192.168.1.1")),
            ReverseName("gateway.local", "192.168.1.1", listOf("192.168.1.1")),
        )
        harness.resolutions["gateway.lan"] = listOf("192.168.1.1")
        harness.resolutions["gateway.local"] = listOf("192.168.1.1")
        harness.defaultProbe = ok()
        val outcome = harness.engine().discover(useCache = false) as DiscoveryOutcome.Results
        assertEquals("gateway.local", outcome.urls.first().url.host)
        assertEquals(setOf("gateway.local", "gateway.lan"), outcome.urls.map { it.url.host }.toSet())
    }

    @Test
    fun gatewayIsUsedOnlyAfterNamesFail() = runTest {
        val harness = harness(gateway = "192.168.1.1", dhcp = "192.168.1.2")
        harness.responses["http://192.168.1.1:9999/"] = ok()
        val outcome = harness.engine().discover(useCache = false) as DiscoveryOutcome.Results
        assertEquals("http://192.168.1.1:9999/", outcome.urls.single().url.canonical())
        assertEquals(DiscoveryStage.GATEWAY, outcome.stage)
        assertFalse(harness.probed.any { it.contains("192.168.1.2") })
    }

    @Test
    fun dhcpIsUsedWhenGatewayDoesNotRespond() = runTest {
        val harness = harness(gateway = "192.168.1.1", dhcp = "192.168.1.2")
        harness.responses["http://192.168.1.2/"] = ok()
        val outcome = harness.engine().discover(useCache = false) as DiscoveryOutcome.Results
        assertEquals(DiscoveryStage.DHCP, outcome.stage)
        assertEquals("192.168.1.2", outcome.urls.single().url.host)
    }

    @Test
    fun identicalGatewayAndDhcpAreNotProbedTwice() = runTest {
        val harness = harness(gateway = "192.168.1.1", dhcp = "192.168.1.1")
        harness.responses["http://192.168.1.1/"] = ok()
        harness.engine().discover(useCache = false)
        assertEquals(1, harness.probed.count { it == "http://192.168.1.1/" })
    }

    @Test
    fun namesWithoutPortsUseConfiguredPairs() = runTest {
        val harness = harness(gateway = "192.168.1.1", dhcp = null)
        harness.names = listOf(ReverseName("gateway.local", "192.168.1.1", listOf("192.168.1.1")))
        harness.resolutions["gateway.local"] = listOf("192.168.1.1")
        harness.defaultProbe = ok()
        harness.engine().discover(useCache = false)
        assertEquals(
            setOf("http://gateway.local/", "https://gateway.local/", "http://gateway.local:9999/"),
            harness.probed.toSet(),
        )
    }

    @Test
    fun manualEntryPreservesUrlAndRejectsWanDestination() = runTest {
        val harness = harness()
        val rejected = harness.engine().validateManual("http://8.8.8.8/secret") as DiscoveryOutcome.NeedsManual
        assertTrue(rejected.reason.contains("outside this Wi-Fi"))
        assertTrue(harness.probed.isEmpty())
        harness.responses["http://192.168.1.40:9999/admin?stay=1"] = ok()
        val accepted = harness.engine().validateManual("http://192.168.1.40:9999/admin?stay=1") as DiscoveryOutcome.Results
        assertEquals("http://192.168.1.40:9999/admin?stay=1", accepted.urls.single().url.canonical())
        assertEquals("http://192.168.1.40:9999/admin?stay=1", harness.cache.values["wifi:1:aa:bb:cc:dd:ee:ff"])
    }

    @Test
    fun manualEntryDistinguishesNameLookupFailureFromAProbeTimeout() = runTest {
        val harness = harness()
        val url = "http://device.local:9999/"
        val unresolved = harness.engine().validateManual(url) as DiscoveryOutcome.NeedsManual
        assertTrue(unresolved.reason.contains("Couldn't find device.local"))
        assertTrue(harness.probed.isEmpty())

        harness.resolutions["device.local"] = listOf("192.168.1.50")
        harness.responses[url] = ProbeResponse(failure = ProbeFailure.TIMEOUT)
        val timedOut = harness.engine().validateManual(url) as DiscoveryOutcome.NeedsManual
        assertTrue(timedOut.reason.contains("did not respond in time"))
        assertEquals(listOf(url), harness.probed)
    }

    @Test
    fun cacheIsIsolatedByNetworkIdentity() = runTest {
        val foreign = harness(cacheKey = "wifi:2:11:22:33:44:55:66", gateway = null, dhcp = null)
        foreign.cache.values["wifi:1:aa:bb:cc:dd:ee:ff"] = "http://192.168.1.9/"
        foreign.defaultProbe = ok()
        val outcome = foreign.engine().discover(useCache = true)
        assertTrue(outcome is DiscoveryOutcome.NeedsManual)
        assertEquals(listOf("wifi:2:11:22:33:44:55:66"), foreign.cache.reads)
        val anonymous = harness(cacheKey = null, gateway = null, dhcp = null)
        anonymous.cache.values["wifi:1:aa:bb:cc:dd:ee:ff"] = "http://192.168.1.9/"
        anonymous.engine().discover(useCache = true)
        assertTrue(anonymous.cache.reads.isEmpty())
        anonymous.engine().remember(HttpUrl.parse("http://192.168.1.9/")!!)
        assertTrue(anonymous.cache.writes.isEmpty())
    }

    @Test
    fun networkChangeDropsLateResults() = runTest {
        val harness = harness()
        harness.servicesResult = listOf(service("printer.local", 80, "192.168.1.50"))
        harness.beforeProbe = { harness.current = false }
        val outcome = harness.engine().discover(useCache = false)
        assertEquals(DiscoveryOutcome.Cancelled, outcome)
    }

    @Test
    fun redirectOffNetworkRejectsCandidate() = runTest {
        val harness = harness(gateway = "192.168.1.1", dhcp = null)
        harness.responses["http://192.168.1.1/"] = ProbeResponse(302, "http://1.2.3.4/leave")
        val outcome = harness.engine().discover(useCache = false)
        assertTrue(outcome is DiscoveryOutcome.NeedsManual)
        assertFalse(harness.probed.any { it.contains("1.2.3.4") })
    }

    @Test
    fun redirectToResolvedAddressKeepsHostname() = runTest {
        val harness = harness()
        harness.servicesResult = listOf(service("printer.local", 80, "192.168.1.50"))
        harness.resolutions["printer.local"] = listOf("192.168.1.50")
        harness.responses["http://printer.local/"] = ProbeResponse(302, "http://192.168.1.50/ui")
        harness.responses["http://printer.local/ui"] = ok()
        val outcome = harness.engine().discover(useCache = false) as DiscoveryOutcome.Results
        assertEquals("http://printer.local/ui", outcome.urls.single().url.canonical())
    }

    @Test
    fun stageTimeoutContinuesToManualEntry() = runTest {
        val harness = harness(gateway = null, dhcp = null)
        harness.services = { delay(60.seconds); emptyList() }
        val outcome = harness.engine(stage = 50.milliseconds, overall = 400.milliseconds).discover(useCache = false)
        assertTrue((outcome as DiscoveryOutcome.NeedsManual).reason.contains("timed out", ignoreCase = true) ||
            outcome.reason.contains("No local", ignoreCase = true))
    }

    private fun ok() = ProbeResponse(httpStatus = 200)

    private fun service(host: String, port: Int, address: String) = AdvertisedEndpoint(host, "http", host, port, listOf(address))

    private fun harness(cacheKey: String? = "wifi:1:aa:bb:cc:dd:ee:ff", gateway: String? = "192.168.1.1", dhcp: String? = "192.168.1.1") =
        Harness(cacheKey, gateway, dhcp)

    private class Harness(cacheKey: String?, gateway: String?, dhcp: String?) {
        val cache = MemoryCache()
        val probed = mutableListOf<String>()
        val resolutions = mutableMapOf<String, List<String>>()
        val responses = mutableMapOf<String, ProbeResponse>()
        var servicesResult = emptyList<AdvertisedEndpoint>()
        var names = emptyList<ReverseName>()
        var current = true
        var defaultProbe = ProbeResponse(failure = ProbeFailure.UNREACHABLE)
        var beforeProbe: () -> Unit = {}
        var services: suspend () -> List<AdvertisedEndpoint> = { servicesResult }
        val snapshot = NetworkSnapshot(
            generation = 1,
            prefixes = listOf(prefix("192.168.1.0/24")),
            gateway = gateway,
            dhcp = dhcp,
            cacheKey = cacheKey,
            interfaceName = "wlan0",
            ownAddresses = listOf("192.168.1.20"),
        )

        fun engine(stage: kotlin.time.Duration = 2.seconds, overall: kotlin.time.Duration = 8.seconds) = DiscoveryEngine(
            snapshot = snapshot,
            cache = cache,
            services = object : AdvertisedServiceSource {
                override suspend fun discover() = services()
            },
            reverse = object : ReverseNameSource {
                override suspend fun lookup(address: String) = names.filter { it.queriedAddress == address }
            },
            resolver = object : HostResolver {
                override suspend fun resolve(host: String) = resolutions[host].orEmpty()
            },
            probe = object : EndpointProbe {
                override suspend fun probe(url: HttpUrl): ProbeResponse {
                    beforeProbe()
                    probed += url.canonical()
                    return responses[url.canonical()] ?: defaultProbe
                }
            },
            ports = DEFAULT_PORTS,
            stageTimeout = stage,
            overallTimeout = overall,
            isCurrent = { current },
        )
    }

    private class MemoryCache : UrlCache {
        val values = mutableMapOf<String, String>()
        val reads = mutableListOf<String>()
        val writes = mutableListOf<String>()
        override fun read(cacheKey: String): String? {
            reads += cacheKey
            return values[cacheKey]
        }
        override fun write(cacheKey: String, url: String) {
            writes += cacheKey
            values[cacheKey] = url
        }
    }
}
