package com.localwifibrowser.discovery

import com.localwifibrowser.config.AppConfig
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class MdnsHostCacheTest {
    @Test
    fun usesOnlyPositiveAnswersForTheRequestedName() {
        val cache = MdnsHostCache { 0 }
        val name = "device.local"
        val records = listOf(
            DnsRecord("other.local", DNS_A, 120, address = "192.168.1.40"),
            DnsRecord(name, DNS_A, 0, address = "192.168.1.41"),
            DnsRecord("DEVICE.local", DNS_A, 120, address = "192.168.1.42"),
        )
        assertEquals(listOf("192.168.1.42"), cache.remember(name, records))
        assertEquals(listOf("192.168.1.42"), cache.get(name))
        assertNull(cache.get("other.local"))
        assertEquals(emptyList<String>(), cache.remember("missing.local", emptyList()))
        assertNull(cache.get("missing.local"))
    }

    @Test
    fun expiresAtTheShortestTtlOrConfiguredLimit() {
        var now = 0L
        val cache = MdnsHostCache { now }
        val configuredTtl = AppConfig.Discovery.MDNS_CACHE_TTL_SECONDS
        val shortTtl = (configuredTtl - 1).coerceIn(1, 2)
        val longTtl = configuredTtl + 1
        cache.remember("short.local", listOf(
            DnsRecord("short.local", DNS_A, longTtl, address = "192.168.1.40"),
            DnsRecord("short.local", DNS_A, shortTtl, address = "192.168.1.41"),
        ))
        cache.remember("long.local", listOf(DnsRecord("long.local", DNS_A, longTtl, address = "192.168.1.42")))
        now = TimeUnit.SECONDS.toNanos(shortTtl)
        assertNull(cache.get("short.local"))
        now = TimeUnit.SECONDS.toNanos(configuredTtl) - 1
        assertEquals(listOf("192.168.1.42"), cache.get("long.local"))
        now++
        assertNull(cache.get("long.local"))
    }
}
