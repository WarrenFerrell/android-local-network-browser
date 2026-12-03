package com.localwifibrowser.config

/** Fixed wire-format values, separate from app settings. */
internal object NetworkProtocol {
    const val LOOPBACK_IPV4 = "127.0.0.1"
    const val IPV4_LIMITED_BROADCAST = "255.255.255.255"
    const val EPHEMERAL_PORT = 0
    const val MIN_PORT = 1
    const val MAX_PORT = 65_535
    const val BITS_PER_OCTET = Byte.SIZE_BITS
    const val OCTET_MASK = 0xff
    const val IPV4_OCTETS = 4
    const val NIBBLE_BITS = 4
    const val NIBBLE_MASK = 0x0f

    object Http {
        const val DEFAULT_PORT = 80
        const val DEFAULT_TLS_PORT = 443
        const val VERSION = "HTTP/1.1"
        const val LINE_ENDING = "\r\n"
        const val HEADER_TERMINATOR = LINE_ENDING + LINE_ENDING
        const val CHUNK_SIZE_RADIX = 16
        const val LENGTH_REQUIRED = 411
        const val GATEWAY_TIMEOUT = 504
        const val SWITCHING_PROTOCOLS = 101
        val RESPONSE_VERSIONS = setOf("HTTP/1.0", VERSION)
        val INFORMATIONAL_STATUS_CODES = 100..199
        val STATUS_CODES = 100..599
        val REDIRECT_STATUS_CODES = 300..399
    }

    object Dns {
        const val TYPE_A = 1
        const val TYPE_PTR = 12
        const val TYPE_AAAA = 28
        const val TYPE_SRV = 33
        const val ID_MASK = 0xffff
        const val MAX_LABEL_BYTES = 63
        const val RESPONSE_FLAG = 0x8000
        const val RESPONSE_CODE_MASK = 0x000f
        const val NO_ERROR = 0
        const val RECURSION_DESIRED = 0x0100
        const val CLASS_IN = 1
        const val UNICAST_RESPONSE_FLAG = 0x8000
        const val COMPRESSION_POINTER_MASK = 0xc0
        const val COMPRESSION_OFFSET_MASK = 0x3f
        const val MULTICAST_ID = 0
        const val MDNS_GROUP = "224.0.0.251"
        const val MDNS_PORT = 5353
        const val MDNS_TTL = 255
        const val HTTP_SERVICE = "_http._tcp"
        const val HTTPS_SERVICE = "_https._tcp"
        const val LOCAL_DOMAIN = "local"

        // Transaction IDs reserved by the interface-scoped legacy mDNS client.
        const val HTTP_BROWSE_ID = 1
        const val HTTPS_BROWSE_ID = 2
        const val REVERSE_LOOKUP_ID = 9
        const val SERVICE_LOOKUP_ID_BASE = 100
        const val IPV4_LOOKUP_ID_BASE = 200
        const val IPV6_LOOKUP_ID_BASE = 300
    }
}
