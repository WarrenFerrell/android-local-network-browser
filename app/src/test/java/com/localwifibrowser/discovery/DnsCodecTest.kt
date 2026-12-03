package com.localwifibrowser.discovery

import org.junit.Assert.assertEquals
import org.junit.Test

class DnsCodecTest {
    @Test
    fun parsesAddressAndCompressedPointer() {
        val message = byteArrayOf(
            0, 1, -124, 0, 0, 0, 0, 1, 0, 0, 0, 0,
            3, 'w'.code.toByte(), 'w'.code.toByte(), 'w'.code.toByte(),
            5, 'l'.code.toByte(), 'o'.code.toByte(), 'c'.code.toByte(), 'a'.code.toByte(), 'l'.code.toByte(), 0,
            0, 1, 0, 1, 0, 0, 0, 30, 0, 4, 192.toByte(), 168.toByte(), 1, 5,
        )
        val parsed = DnsCodec.parse(message)
        assertEquals("192.168.1.5", parsed.answers.single().address)
        val compressed = message + byteArrayOf(
            -64, 12, 0, 12, 0, 1, 0, 0, 0, 30, 0, 2, -64, 12,
        )
        val withAdditional = compressed.copyOf()
        withAdditional[11] = 1
        val extra = DnsCodec.parse(withAdditional)
        assertEquals("www.local", extra.additionals.single().ptrName)
    }

    @Test
    fun parsesServiceRecord() {
        val target = byteArrayOf(4, 'h'.code.toByte(), 'o'.code.toByte(), 's'.code.toByte(), 't'.code.toByte(), 5,
            'l'.code.toByte(), 'o'.code.toByte(), 'c'.code.toByte(), 'a'.code.toByte(), 'l'.code.toByte(), 0)
        val message = ByteArray(12 + 1 + 2 + 2 + 4 + 2 + 6 + target.size)
        message[3] = 0x80.toByte()
        message[7] = 1
        message[12] = 0
        var cursor = 13
        message[cursor++] = 0
        message[cursor++] = 33
        message[cursor++] = 0
        message[cursor++] = 1
        cursor += 4
        val rdlen = 6 + target.size
        message[cursor++] = (rdlen shr 8).toByte()
        message[cursor++] = rdlen.toByte()
        cursor += 4
        message[cursor++] = 0x1f
        message[cursor++] = 0x49
        target.copyInto(message, cursor)
        val record = DnsCodec.parse(message).answers.single()
        assertEquals(8009, record.srvPort)
        assertEquals("host.local", record.srvTarget)
    }

    @Test
    fun buildsReverseNames() {
        assertEquals("1.2.168.192.in-addr.arpa", DnsCodec.reverseName("192.168.2.1"))
    }
}
