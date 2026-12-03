package com.localwifibrowser.config

import com.localwifibrowser.discovery.SchemePort

/** App defaults and limits. Timing values use milliseconds unless indicated. */
internal object AppConfig {
    object Browser {
        const val RELOAD_TARGET_MS = 10_000L
        const val INITIAL_LOAD_NOTICE_MS = 10_000L
        const val REPEATED_GO_SETTLE_MS = 750L
        const val PENDING_GO_RETRY_AFTER_MS = 30_000L
        const val DIAGNOSTIC_LOG_LIMIT = 8
        const val PROXY_ACCEPT_BACKLOG = 50
        const val PROXY_MAX_HEADER_BYTES = 16 * 1024
        const val PROXY_MAX_INFORMATIONAL_RESPONSES = 8
        const val PROXY_BUFFER_BYTES = 8 * 1024
        const val PROXY_HEADER_TIMEOUT_MS = 10_000
        const val PROXY_FIRST_RESPONSE_TIMEOUT_MS = 10_000
        const val PROXY_ORIGIN_QUEUE_TIMEOUT_MS = 2_000L
        const val PROXY_RESPONSE_TIMEOUT_MS = 30_000
        const val PROXY_TUNNEL_DRAIN_MS = 1_000L
        const val LOG_SLOW_RESPONSE_MS = 1_000L
        const val UPSTREAM_CONNECT_BUDGET_MS = 1_500L
        const val MAX_UPSTREAM_ADDRESS_ATTEMPTS = 4
    }

    object Discovery {
        const val DIAGNOSTIC_LOG_LIMIT = 16
        const val STAGE_TIMEOUT_MS = 6_000L
        const val TOTAL_TIMEOUT_MS = 24_000L
        const val MAX_REDIRECTS = 2
        val PREFERRED_PORTS = listOf(
            SchemePort("http", 9_999),
            SchemePort("http", NetworkProtocol.Http.DEFAULT_PORT),
            SchemePort("https", NetworkProtocol.Http.DEFAULT_TLS_PORT),
        )
        const val NSD_BROWSE_MS = 2_000L
        const val NSD_RESOLVE_MS = 2_000L
        const val HEAD_TIMEOUT_MS = 1_500
        const val GET_TIMEOUT_MS = 2_000
        const val MDNS_WAIT_MS = 1_200L
        const val MDNS_POLL_MS = 200L
        const val MDNS_ANSWER_GRACE_MS = 60L
        const val MDNS_PACKET_BYTES = 4 * 1024
        const val MDNS_CACHE_TTL_SECONDS = 30L
        const val MDNS_CACHE_ENTRIES = 64
        const val MDNS_CACHE_LOAD_FACTOR = 0.75f
        const val DNS_MAX_NAME_STEPS = 64
    }

    object Wifi {
        const val INITIAL_STATUS_DELAY_MS = 700L
        const val NSD_HOSTNAME_T_EXTENSION = 17
    }
}
