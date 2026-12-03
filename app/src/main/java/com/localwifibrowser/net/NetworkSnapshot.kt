package com.localwifibrowser.net

import java.net.InetAddress

data class IpPrefixRule(val address: ByteArray, val prefixLength: Int) {
    fun contains(ip: String): Boolean {
        val candidate = literalBytes(ip) ?: return false
        if (candidate.size != address.size || prefixLength < 0) return false
        var remaining = prefixLength
        var index = 0
        while (remaining > 0 && index < address.size) {
            val bits = minOf(8, remaining)
            val mask = if (bits == 8) 0xFF else (0xFF shl (8 - bits)) and 0xFF
            val left = address[index].toInt() and mask
            val right = candidate[index].toInt() and mask
            if (left != right) return false
            remaining -= bits
            index += 1
        }
        return true
    }
}

data class NetworkSnapshot(
    val generation: Long,
    val prefixes: List<IpPrefixRule>,
    val gateway: String?,
    val dhcp: String?,
    val cacheKey: String?,
    val interfaceName: String?,
    val ownAddresses: List<String>,
    val dnsServers: List<String> = emptyList(),
) {
    fun allows(ip: String): Boolean {
        val canonical = canonicalIp(ip) ?: return false
        if (isUnusableDestination(canonical)) return false
        if (ownAddresses.any { sameIp(it, canonical) }) return false
        if (gateway != null && sameIp(gateway, canonical)) return true
        if (dhcp != null && sameIp(dhcp, canonical)) return true
        return prefixes.any { it.contains(canonical) }
    }

    fun isOwn(ip: String): Boolean = ownAddresses.any { sameIp(it, ip) }
}

fun wifiCacheKey(networkId: Int, bssid: String?): String? {
    if (networkId < 0 || bssid.isNullOrBlank()) return null
    val normalized = bssid.trim().lowercase()
    if (normalized == "02:00:00:00:00:00" || normalized == "00:00:00:00:00:00") return null
    if (!MAC_ADDRESS.matches(normalized)) return null
    return "wifi:$networkId:$normalized"
}

fun canonicalIp(value: String): String? {
    if (!isIpLiteral(value)) return null
    return runCatching { InetAddress.getByName(value).hostAddress?.substringBefore('%') }.getOrNull()
}

fun sameIp(left: String, right: String): Boolean {
    if (left.equals(right, ignoreCase = true)) return true
    val a = literalBytes(left) ?: return false
    val b = literalBytes(right) ?: return false
    return a.contentEquals(b)
}

fun isIpLiteral(value: String): Boolean {
    val host = value.trim().trim('[', ']')
    if (host.isEmpty()) return false
    if (host.count { it == '.' } == 3) {
        return host.split('.').all { (it.toIntOrNull() ?: -1) in 0..255 }
    }
    if (!host.contains(':')) return false
    return host.all { it.isDigit() || it in 'a'..'f' || it in 'A'..'F' || it == ':' || it == '.' }
}

fun prefix(cidr: String): IpPrefixRule {
    val (address, length) = cidr.split("/")
    val bytes = literalBytes(address) ?: error("Not an IP prefix: $cidr")
    return IpPrefixRule(bytes, length.toInt())
}

private fun literalBytes(value: String): ByteArray? {
    if (!isIpLiteral(value)) return null
    return runCatching { InetAddress.getByName(value).address }.getOrNull()
}

private fun isUnusableDestination(canonical: String): Boolean {
    val bytes = literalBytes(canonical) ?: return true
    val address = InetAddress.getByAddress(bytes)
    if (address.isAnyLocalAddress || address.isLoopbackAddress || address.isMulticastAddress) return true
    if (canonical == "255.255.255.255" || canonical == "0.0.0.0") return true
    return false
}

private val MAC_ADDRESS = Regex("""[0-9a-f]{2}(?::[0-9a-f]{2}){5}""")
