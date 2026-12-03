package com.localwifibrowser.discovery

import com.localwifibrowser.net.isIpLiteral
import java.net.URI

data class HttpUrl(
    val scheme: String,
    val host: String,
    val port: Int,
    val path: String,
) {
    val hostIsLiteral: Boolean get() = isIpLiteral(host)

    fun canonical(): String {
        val hostText = if (host.contains(':') && !host.startsWith("[")) "[$host]" else host
        val implicitPort = if (scheme == "https") 443 else 80
        val portText = if (port == implicitPort) "" else ":$port"
        val pathText = when {
            path.isBlank() -> "/"
            path.startsWith("/") || path.startsWith("?") -> path
            else -> "/$path"
        }
        return "$scheme://$hostText$portText$pathText"
    }

    companion object {
        fun parse(raw: String): HttpUrl? {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) return null
            val withScheme = if ("://" in trimmed) trimmed else "http://$trimmed"
            val uri = runCatching { URI(withScheme) }.getOrNull() ?: return null
            if (uri.userInfo != null) return null
            val scheme = uri.scheme?.lowercase() ?: return null
            if (scheme != "http" && scheme != "https") return null
            val host = uri.host?.trim()?.trimEnd('.')?.lowercase() ?: return null
            if (host.isEmpty() || host.contains(' ')) return null
            val port = when {
                uri.port in 1..65535 -> uri.port
                uri.port == -1 && scheme == "https" -> 443
                uri.port == -1 -> 80
                else -> return null
            }
            val path = buildString {
                append(uri.rawPath?.takeIf { it.isNotEmpty() } ?: "/")
                if (!uri.rawQuery.isNullOrEmpty()) {
                    append('?')
                    append(uri.rawQuery)
                }
            }
            return HttpUrl(scheme, host, port, path)
        }

        fun resolve(base: HttpUrl, location: String): HttpUrl? {
            val target = location.trim()
            if (target.isEmpty() || target.any { it.isISOControl() }) return null
            val absolute = when {
                target.startsWith("http://", true) || target.startsWith("https://", true) -> target
                target.startsWith("//") -> "${base.scheme}:$target"
                else -> runCatching { URI(base.canonical()).resolve(target).toString() }.getOrNull()
            } ?: return null
            return parse(absolute)
        }
    }
}

data class SchemePort(val scheme: String, val port: Int)

fun parsePreferredPorts(raw: String?): List<SchemePort> {
    val parsed = raw.orEmpty()
        .split(',', '\n', ';')
        .mapNotNull { token ->
            val parts = token.trim().split(':')
            if (parts.size != 2) return@mapNotNull null
            val scheme = parts[0].trim().lowercase()
            val port = parts[1].trim().toIntOrNull() ?: return@mapNotNull null
            if (scheme != "http" && scheme != "https") return@mapNotNull null
            if (port !in 1..65535) return@mapNotNull null
            SchemePort(scheme, port)
        }
        .distinct()
    return parsed.ifEmpty { DEFAULT_PORTS }
}

val DEFAULT_PORTS = listOf(
    SchemePort("http", 80),
    SchemePort("https", 443),
    SchemePort("http", 9999),
)
