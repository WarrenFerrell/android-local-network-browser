package com.localwifibrowser.net

import com.localwifibrowser.config.NetworkProtocol.BITS_PER_OCTET
import com.localwifibrowser.config.NetworkProtocol.IPV4_LIMITED_BROADCAST
import com.localwifibrowser.config.NetworkProtocol.IPV4_OCTETS
import com.localwifibrowser.config.NetworkProtocol.OCTET_MASK
import java.net.InetAddress

data class IpPrefixRule(val address: ByteArray, val prefixLength: Int) {
    fun contains(ip: String): Boolean {
        val candidate = literalBytes(ip) ?: return false
        if (candidate.size != address.size || prefixLength < 0) return false
        var remaining = prefixLength
        var index = 0
        while (remaining > 0 && index < address.size) {
            val bits = minOf(BITS_PER_OCTET, remaining)
            val mask = (OCTET_MASK shl (BITS_PER_OCTET - bits)) and OCTET_MASK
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
    if (normalized == REDACTED_BSSID || normalized == EMPTY_BSSID) return null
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
    if (host.count { it == '.' } == IPV4_OCTETS - 1) {
        return host.split('.').all { (it.toIntOrNull() ?: -1) in 0..OCTET_MASK }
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
    return address.isAnyLocalAddress || address.isLoopbackAddress || address.isMulticastAddress ||
        canonical == IPV4_LIMITED_BROADCAST
}

private const val REDACTED_BSSID = "02:00:00:00:00:00"
private const val EMPTY_BSSID = "00:00:00:00:00:00"
private val MAC_ADDRESS = Regex("""[0-9a-f]{2}(?::[0-9a-f]{2}){5}""")
