package com.localwifibrowser.discovery

import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets

internal const val DNS_A = 1
internal const val DNS_PTR = 12
internal const val DNS_AAAA = 28
internal const val DNS_SRV = 33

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
        out.writeShort(id and 0xFFFF)
        out.writeShort(if (recursionDesired) 0x0100 else 0)
        out.writeShort(1)
        out.writeShort(0)
        out.writeShort(0)
        out.writeShort(0)
        out.write(encodeName(name))
        out.writeShort(type)
        out.writeShort(if (unicastResponse) 0x8001 else 1)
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
        return DnsMessage(id, flags and 0x000F, flags and 0x8000 != 0, answers, additionals)
    }

    fun reverseName(address: String): String {
        val bytes = java.net.InetAddress.getByName(address).address
        return if (bytes.size == 4) {
            bytes.reversed().joinToString(".") { (it.toInt() and 0xFF).toString() } + ".in-addr.arpa"
        } else {
            bytes.reversed().joinToString(".") { byte ->
                val value = byte.toInt() and 0xFF
                "%x.%x".format(value and 0x0F, value ushr 4)
            } + ".ip6.arpa"
        }
    }

    private fun encodeName(name: String): ByteArray {
        val out = ByteArrayOutputStream()
        name.trim('.').split('.').forEach { label ->
            val bytes = label.toByteArray(StandardCharsets.US_ASCII)
            require(bytes.size in 1..63) { "Invalid DNS label" }
            out.write(bytes.size)
            out.write(bytes)
        }
        out.write(0)
        return out.toByteArray()
    }

    private class Reader(private val data: ByteArray) {
        private var position = 0

        fun u16(): Int {
            val value = ((data[position].toInt() and 0xFF) shl 8) or (data[position + 1].toInt() and 0xFF)
            position += 2
            return value
        }

        private fun u32(): Long {
            val value = ((data[position].toLong() and 0xFF) shl 24) or
                ((data[position + 1].toLong() and 0xFF) shl 16) or
                ((data[position + 2].toLong() and 0xFF) shl 8) or
                (data[position + 3].toLong() and 0xFF)
            position += 4
            return value
        }

        fun skipQuestion() {
            name()
            position += 4
        }

        fun record(): DnsRecord {
            val owner = name()
            val type = u16()
            position += 2
            val ttl = u32()
            val length = u16()
            val start = position
            val record = when (type) {
                DNS_A -> DnsRecord(owner, type, ttl, address = ipv4())
                DNS_AAAA -> DnsRecord(owner, type, ttl, address = ipv6(length))
                DNS_PTR -> DnsRecord(owner, type, ttl, ptrName = name())
                DNS_SRV -> {
                    position += 4
                    val port = u16()
                    DnsRecord(owner, type, ttl, srvPort = port, srvTarget = name())
                }
                else -> DnsRecord(owner, type, ttl)
            }
            position = start + length
            return record
        }

        private fun ipv4(): String = List(4) { data[position++].toInt() and 0xFF }.joinToString(".")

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
            while (hops++ < 64 && offset < data.size) {
                val length = data[offset].toInt() and 0xFF
                when {
                    length == 0 -> {
                        offset += 1
                        if (!storedReturn) position = offset
                        return labels.joinToString(".")
                    }
                    length and 0xC0 == 0xC0 -> {
                        val pointer = ((length and 0x3F) shl 8) or (data[offset + 1].toInt() and 0xFF)
                        if (!storedReturn) {
                            position = offset + 2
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
    write((value ushr 8) and 0xFF)
    write(value and 0xFF)
}
