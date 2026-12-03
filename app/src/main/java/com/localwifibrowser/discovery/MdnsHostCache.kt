package com.localwifibrowser.discovery

import com.localwifibrowser.config.AppConfig
import com.localwifibrowser.net.canonicalIp
import java.util.concurrent.TimeUnit

internal class MdnsHostCache(private val nowNanos: () -> Long = System::nanoTime) {
    private data class Entry(val addresses: List<String>, val expiresAt: Long)

    private val entries = LinkedHashMap<String, Entry>(
        AppConfig.Discovery.MDNS_CACHE_ENTRIES, AppConfig.Discovery.MDNS_CACHE_LOAD_FACTOR, true,
    )

    @Synchronized
    fun get(name: String): List<String>? {
        val entry = entries[name] ?: return null
        if (entry.expiresAt - nowNanos() > 0) return entry.addresses
        entries.remove(name)
        return null
    }

    @Synchronized
    fun remember(name: String, records: List<DnsRecord>): List<String> {
        val matches = records.filter { it.isAddressAnswerFor(name) && it.ttl > 0 }
        val addresses = matches.mapNotNull { it.address?.let(::canonicalIp) }.distinct()
        val ttl = matches.minOfOrNull { it.ttl }?.coerceAtMost(AppConfig.Discovery.MDNS_CACHE_TTL_SECONDS) ?: 0L
        if (addresses.isNotEmpty() && ttl > 0) {
            entries[name] = Entry(addresses, nowNanos() + TimeUnit.SECONDS.toNanos(ttl))
            if (entries.size > AppConfig.Discovery.MDNS_CACHE_ENTRIES) entries.remove(entries.keys.first())
        } else {
            entries.remove(name)
        }
        return addresses
    }

}

internal fun DnsRecord.isAddressAnswerFor(name: String): Boolean =
    (type == DNS_A || type == DNS_AAAA) && address != null && this.name.equals(name, ignoreCase = true)
