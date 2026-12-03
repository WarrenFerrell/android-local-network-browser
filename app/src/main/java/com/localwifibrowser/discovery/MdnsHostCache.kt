package com.localwifibrowser.discovery

import com.localwifibrowser.net.canonicalIp

internal class MdnsHostCache(private val nowNanos: () -> Long = System::nanoTime) {
    private data class Entry(val addresses: List<String>, val expiresAt: Long)

    private val entries = LinkedHashMap<String, Entry>(16, 0.75f, true)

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
        val ttl = matches.minOfOrNull { it.ttl }?.coerceAtMost(30L) ?: 0L
        if (addresses.isNotEmpty() && ttl > 0) {
            entries[name] = Entry(addresses, nowNanos() + ttl * 1_000_000_000L)
            if (entries.size > 64) entries.remove(entries.keys.first())
        } else {
            entries.remove(name)
        }
        return addresses
    }
}

internal fun DnsRecord.isAddressAnswerFor(name: String): Boolean =
    (type == DNS_A || type == DNS_AAAA) && address != null && this.name.equals(name, ignoreCase = true)
