package com.localwifibrowser.discovery

import com.localwifibrowser.config.AppConfig
import com.localwifibrowser.config.NetworkProtocol.BITS_PER_OCTET
import com.localwifibrowser.config.NetworkProtocol.Dns
import com.localwifibrowser.config.NetworkProtocol.IPV4_OCTETS
import com.localwifibrowser.config.NetworkProtocol.NIBBLE_BITS
import com.localwifibrowser.config.NetworkProtocol.NIBBLE_MASK
import com.localwifibrowser.config.NetworkProtocol.OCTET_MASK
import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets

internal const val DNS_A = Dns.TYPE_A
internal const val DNS_PTR = Dns.TYPE_PTR
internal const val DNS_AAAA = Dns.TYPE_AAAA
internal const val DNS_SRV = Dns.TYPE_SRV

internal data class DnsRecord(
    val name: String,
    val type: Int,
    val ttl: Long,
    val ptrName: String? = null,
    val address: String? = null,
    val srvPort: Int? = null,
    val srvTarget: String? = null,
)

internal data class DnsMessage(
    val id: Int,
    val responseCode: Int,
    val isResponse: Boolean,
    val answers: List<DnsRecord>,
    val additionals: List<DnsRecord>,
) {
    val allRecords: List<DnsRecord> get() = answers + additionals
}

internal object DnsCodec {
    fun query(
        id: Int,
        name: String,
        type: Int,
        recursionDesired: Boolean,
        unicastResponse: Boolean,
    ): ByteArray {
        val out = ByteArrayOutputStream()
        out.writeShort(id and Dns.ID_MASK)
        out.writeShort(if (recursionDesired) Dns.RECURSION_DESIRED else 0)
        out.writeShort(1)
        out.writeShort(0)
        out.writeShort(0)
        out.writeShort(0)
        out.write(encodeName(name))
        out.writeShort(type)
        out.writeShort(Dns.CLASS_IN or if (unicastResponse) Dns.UNICAST_RESPONSE_FLAG else 0)
        return out.toByteArray()
    }

    fun parse(message: ByteArray): DnsMessage {
        val reader = Reader(message)
        val id = reader.u16()
        val flags = reader.u16()
        val questions = reader.u16()
        val answerCount = reader.u16()
        val authorityCount = reader.u16()
        val additionalCount = reader.u16()
        repeat(questions) { reader.skipQuestion() }
        val answers = List(answerCount) { reader.record() }
        repeat(authorityCount) { reader.record() }
        val additionals = List(additionalCount) { reader.record() }
        return DnsMessage(id, flags and Dns.RESPONSE_CODE_MASK, flags and Dns.RESPONSE_FLAG != 0, answers, additionals)
    }

    fun reverseName(address: String): String {
        val bytes = java.net.InetAddress.getByName(address).address
        return if (bytes.size == IPV4_OCTETS) {
            bytes.reversed().joinToString(".") { (it.toInt() and OCTET_MASK).toString() } + ".in-addr.arpa"
        } else {
            bytes.reversed().joinToString(".") { byte ->
                val value = byte.toInt() and OCTET_MASK
                "%x.%x".format(value and NIBBLE_MASK, value ushr NIBBLE_BITS)
            } + ".ip6.arpa"
        }
    }

    private fun encodeName(name: String): ByteArray {
        val out = ByteArrayOutputStream()
        name.trim('.').split('.').forEach { label ->
            val bytes = label.toByteArray(StandardCharsets.US_ASCII)
            require(bytes.size in 1..Dns.MAX_LABEL_BYTES) { "Invalid DNS label" }
            out.write(bytes.size)
            out.write(bytes)
        }
        out.write(0)
        return out.toByteArray()
    }

    private class Reader(private val data: ByteArray) {
        private var position = 0

        fun u16(): Int {
            return (octet() shl BITS_PER_OCTET) or octet()
        }

        private fun u32(): Long {
            var value = 0L
            repeat(Int.SIZE_BYTES) { value = (value shl BITS_PER_OCTET) or octet().toLong() }
            return value
        }

        private fun octet(): Int = data[position++].toInt() and OCTET_MASK

        fun skipQuestion() {
            name()
            position += Short.SIZE_BYTES * 2 // QTYPE and QCLASS
        }

        fun record(): DnsRecord {
            val owner = name()
            val type = u16()
            position += Short.SIZE_BYTES // CLASS
            val ttl = u32()
            val length = u16()
            val start = position
            val record = when (type) {
                DNS_A -> DnsRecord(owner, type, ttl, address = ipv4())
                DNS_AAAA -> DnsRecord(owner, type, ttl, address = ipv6(length))
                DNS_PTR -> DnsRecord(owner, type, ttl, ptrName = name())
                DNS_SRV -> {
                    position += Short.SIZE_BYTES * 2 // Priority and weight
                    val port = u16()
                    DnsRecord(owner, type, ttl, srvPort = port, srvTarget = name())
                }
                else -> DnsRecord(owner, type, ttl)
            }
            position = start + length
            return record
        }

        private fun ipv4(): String = List(IPV4_OCTETS) { octet() }.joinToString(".")

        private fun ipv6(length: Int): String {
            val bytes = data.copyOfRange(position, position + length)
            position += length
            return java.net.InetAddress.getByAddress(bytes).hostAddress?.substringBefore('%').orEmpty()
        }

        private fun name(): String {
            val labels = ArrayList<String>()
            var offset = position
            var storedReturn = false
            var hops = 0
            while (hops++ < AppConfig.Discovery.DNS_MAX_NAME_STEPS && offset < data.size) {
                val length = data[offset].toInt() and OCTET_MASK
                when {
                    length == 0 -> {
                        offset += 1
                        if (!storedReturn) position = offset
                        return labels.joinToString(".")
                    }
                    length and Dns.COMPRESSION_POINTER_MASK == Dns.COMPRESSION_POINTER_MASK -> {
                        val pointer = ((length and Dns.COMPRESSION_OFFSET_MASK) shl BITS_PER_OCTET) or
                            (data[offset + 1].toInt() and OCTET_MASK)
                        if (!storedReturn) {
                            position = offset + Short.SIZE_BYTES
                            storedReturn = true
                        }
                        offset = pointer
                    }
                    else -> {
                        offset += 1
                        labels += String(data, offset, length, StandardCharsets.UTF_8)
                        offset += length
                        if (!storedReturn) position = offset
                    }
                }
            }
            return labels.joinToString(".")
        }
    }
}

private fun ByteArrayOutputStream.writeShort(value: Int) {
    write((value ushr BITS_PER_OCTET) and OCTET_MASK)
    write(value and OCTET_MASK)
}
