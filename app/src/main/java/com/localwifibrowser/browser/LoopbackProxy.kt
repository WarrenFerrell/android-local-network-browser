package com.localwifibrowser.browser

import com.localwifibrowser.config.AppConfig.Browser
import com.localwifibrowser.config.NetworkProtocol
import com.localwifibrowser.config.NetworkProtocol.Http
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.URI
import java.net.UnknownHostException
import java.util.Collections
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class DestinationRejectedException(message: String) : IOException(message)
internal class ConnectionRetiredException : IOException("Browser connection was retired")

internal interface UpstreamSocketOwner {
    fun checkOpen()
    fun register(socket: Socket)
    fun close(socket: Socket)
}

/**
 * Loopback HTTP proxy. It accepts browser traffic only on 127.0.0.1 and opens
 * every upstream socket through the supplied connector, which is responsible for
 * Wi-Fi binding and destination policy.
 */
internal class LoopbackProxy(
    private val connectUpstream: (host: String, port: Int, owner: UpstreamSocketOwner) -> Socket,
    private val events: (String) -> Unit = {},
) : AutoCloseable {
    private val running = AtomicBoolean(true)
    private val server = ServerSocket(
        NetworkProtocol.EPHEMERAL_PORT, Browser.PROXY_ACCEPT_BACKLOG, InetAddress.getByName(NetworkProtocol.LOOPBACK_IPV4),
    )
    private val sockets = Collections.synchronizedList(mutableListOf<Socket>())
    private val responseGates = mutableMapOf<Pair<String, Int>, ResponseGate>()
    private val workers = Executors.newCachedThreadPool { runnable ->
        Thread(runnable, "local-wifi-proxy").apply { isDaemon = true }
    }
    private val tunnelTimers = ScheduledThreadPoolExecutor(1) { runnable ->
        Thread(runnable, "local-wifi-tunnel-cleanup").apply { isDaemon = true }
    }.apply { removeOnCancelPolicy = true }
    val port: Int = server.localPort

    fun start() {
        workers.execute {
            while (running.get()) {
                val client = try {
                    server.accept()
                } catch (_: IOException) {
                    break
                }
                try {
                    client.soTimeout = Browser.PROXY_HEADER_TIMEOUT_MS
                    track(client)
                    workers.execute {
                        try {
                            handle(client)
                        } catch (_: IOException) {
                            closeQuietly(client)
                        }
                    }
                } catch (_: IOException) {
                    closeQuietly(client)
                } catch (_: RejectedExecutionException) {
                    closeQuietly(client)
                }
            }
        }
    }

    override fun close() {
        if (!running.compareAndSet(true, false)) return
        closeQuietly(server)
        retireBrowserConnections()
        workers.shutdownNow()
        tunnelTimers.shutdownNow()
    }

    /** A new explicit navigation must not share live sockets with the old page. */
    fun retireBrowserConnections() {
        synchronized(sockets) {
            sockets.toList().forEach(::closeQuietly)
        }
    }

    private fun handle(client: Socket) {
        val input = client.getInputStream()
        val header = readHeaders(input) ?: run {
            closeQuietly(client)
            return
        }
        val request = parseRequestLine(header.startLine) ?: run {
            writeStatus(client, HttpURLConnection.HTTP_BAD_REQUEST, "Bad request")
            return
        }
        try {
            if (request.method == "CONNECT") {
                tunnel(client, request.target)
            } else {
                forward(client, input, header, request)
            }
        } catch (_: ConnectionRetiredException) {
            closeQuietly(client)
        } catch (rejected: DestinationRejectedException) {
            events("Blocked ${request.target}: ${rejected.message}")
            writeStatus(client, HttpURLConnection.HTTP_FORBIDDEN, "Destination is outside the selected Wi-Fi network")
        } catch (_: UnknownHostException) {
            events("Name did not resolve on the selected Wi-Fi for ${request.target}")
            writeStatus(client, HttpURLConnection.HTTP_BAD_GATEWAY, "Host name not found on the selected Wi-Fi network")
        } catch (error: IOException) {
            events("Connection failed for ${request.target}: ${error.message ?: error.javaClass.simpleName}")
            writeStatus(client, HttpURLConnection.HTTP_BAD_GATEWAY, "The local server could not be reached over Wi-Fi")
        }
    }

    private fun tunnel(client: Socket, target: String) {
        val (host, port) = splitAuthority(target) ?: throw DestinationRejectedException("Invalid tunnel target")
        events("Opening tunnel to $host:$port")
        val upstream = open(client, host, port)
        var relaying = false
        try {
            client.soTimeout = 0
            upstream.soTimeout = 0
            client.getOutputStream().apply {
                write(ascii("${Http.VERSION} ${HttpURLConnection.HTTP_OK} Connection Established${Http.HEADER_TERMINATOR}"))
                flush()
            }
            relay(client, upstream)
            relaying = true
        } finally {
            if (!relaying) closeQuietly(upstream)
        }
    }

    private fun forward(client: Socket, input: InputStream, header: HeaderBlock, request: RequestLine) {
        if (request.method !in SAFE_METHODS && request.method != "POST" && request.method != "PUT" && request.method != "PATCH" && request.method != "DELETE") {
            writeStatus(client, HttpURLConnection.HTTP_BAD_METHOD, "Method is not supported")
            return
        }
        val uri = runCatching { URI(request.target) }.getOrNull()
            ?: throw DestinationRejectedException("The request URL is invalid")
        if (!uri.scheme.equals("http", true) || uri.userInfo != null || uri.host.isNullOrBlank()) {
            throw DestinationRejectedException("Only local HTTP requests can be forwarded")
        }
        val port = if (uri.port == -1) Http.DEFAULT_PORT else uri.port
        if (port !in NetworkProtocol.MIN_PORT..NetworkProtocol.MAX_PORT) throw DestinationRejectedException("Invalid port")
        val path = (uri.rawPath?.takeIf { it.isNotEmpty() } ?: "/") +
            (uri.rawQuery?.let { "?$it" } ?: "")
        if (header.value("Transfer-Encoding") != null) {
            writeStatus(client, Http.LENGTH_REQUIRED, "Chunked uploads are not supported")
            return
        }
        val upgrade = header.value("Upgrade") != null
        val length = header.value("Content-Length")?.toLongOrNull() ?: 0L
        val clientLifetime = if (!upgrade) ClientLifetime(client, input) else null
        if (length == 0L) clientLifetime?.watch()
        val origin = buildString {
            append(request.method).append(' ').append(path).append(' ').append(Http.VERSION).append("\r\n")
            header.headers.forEach { (name, value) ->
                val lower = name.lowercase()
                if (lower in HOP_BY_HOP || lower == "host") return@forEach
                append(name).append(": ").append(value).append("\r\n")
            }
            append("Host: ").append(authority(uri.host, port, Http.DEFAULT_PORT)).append("\r\n")
            append(if (upgrade) "Connection: Upgrade\r\n" else "Connection: close\r\n")
            append("\r\n")
        }
        if (upgrade) {
            val upstream = open(client, uri.host, port)
            var relaying = false
            try {
                sendRequest(input, upstream, origin, length)
                client.soTimeout = 0
                upstream.soTimeout = 0
                events("WebSocket upgrade to ${uri.host}:$port")
                relay(client, upstream)
                relaying = true
            } finally {
                if (!relaying) closeQuietly(upstream)
            }
            return
        }

        val lifetime = checkNotNull(clientLifetime)
        val document = header.value("Sec-Fetch-Dest") == "document" ||
            header.value("Accept")?.contains("text/html", ignoreCase = true) == true
        val pageRequest = request.method == "GET" && (document || uri.rawPath == "/favicon.ico")
        val key = uri.host.trimEnd('.').lowercase() to port
        val gate = if (pageRequest) synchronized(responseGates) {
            responseGates.getOrPut(key, ::ResponseGate).apply { users++ }
        } else null
        var acquired = false
        fun release() {
            if (gate != null && acquired) {
                acquired = false
                gate.permit.release()
            }
        }
        try {
            if (gate != null) {
                acquired = gate.permit.tryAcquire(Browser.PROXY_ORIGIN_QUEUE_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                if (!acquired) {
                    events("Skipped ${request.target}: another request is waiting for this server")
                    writeStatus(client, HttpURLConnection.HTTP_UNAVAILABLE, "Another request is waiting for this server")
                    return
                }
            }
            if (lifetime.isDisconnected()) return
            val upstream = open(client, uri.host, port, lifetime)
            try {
                if (lifetime.isDisconnected()) return
                sendRequest(input, upstream, origin, length)
                if (length != 0L) lifetime.watch()
                forwardResponse(client, upstream, request, document, pageRequest, ::release)
            } finally {
                closeQuietly(upstream)
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            closeQuietly(client)
        } finally {
            release()
            if (gate != null) synchronized(responseGates) {
                if (--gate.users == 0) responseGates.remove(key)
            }
        }
    }

    private fun sendRequest(input: InputStream, upstream: Socket, headers: String, length: Long) {
        val output = upstream.getOutputStream()
        output.write(ascii(headers))
        if (length > 0) copyExactly(input, output, length)
        output.flush()
    }

    private fun forwardResponse(
        client: Socket, upstream: Socket, request: RequestLine, document: Boolean, pageRequest: Boolean,
        onFirstBytes: () -> Unit,
    ) {
        // HTTP request framing already marks the end of the request. A TCP FIN here
        // can make the origin discard the request before it sends its response.
        upstream.soTimeout = if (pageRequest) Browser.PROXY_FIRST_RESPONSE_TIMEOUT_MS else Browser.PROXY_RESPONSE_TIMEOUT_MS
        val target = request.target
        val input = BufferedInputStream(upstream.getInputStream(), Browser.PROXY_BUFFER_BYTES)
        val started = System.nanoTime()
        input.mark(1)
        val firstByte = try {
            input.read()
        } catch (_: SocketTimeoutException) {
            closeQuietly(upstream)
            events("Connected over Wi-Fi, but the server did not send HTTP headers for $target")
            writeStatus(
                client, Http.GATEWAY_TIMEOUT, "Connected to the server, but it did not send an HTTP response in time",
                errorDocument = document,
            )
            return
        }
        onFirstBytes()
        upstream.soTimeout = Browser.PROXY_RESPONSE_TIMEOUT_MS
        if (firstByte < 0) {
            events("The local server closed without responding to $target")
            writeStatus(client, HttpURLConnection.HTTP_BAD_GATEWAY, "The local server closed without responding")
            return
        }
        input.reset()
        val waitMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)
        if (document || waitMs >= Browser.LOG_SLOW_RESPONSE_MS) events("First HTTP response bytes after ${waitMs} ms: $target")
        var responseStarted = false
        try {
            val output = client.getOutputStream()
            var informationalCount = 0
            while (true) {
                val head = readHeaders(input) ?: throw IOException("Incomplete HTTP response headers")
                val status = responseStatus(head)
                val informational = status in Http.INFORMATIONAL_STATUS_CODES
                if (informational && ++informationalCount > Browser.PROXY_MAX_INFORMATIONAL_RESPONSES) {
                    throw IOException("Too many informational HTTP responses")
                }
                val framing = responseFraming(head, request.method, status)
                responseStarted = true
                writeResponseHeaders(output, head, informational)
                output.flush()
                if (informational) continue
                when (framing) {
                    ResponseBody.None -> Unit
                    is ResponseBody.Fixed -> copyExactly(input, output, framing.length)
                    ResponseBody.Chunked -> copyChunked(input, output)
                    ResponseBody.UntilClose -> input.copyTo(output, Browser.PROXY_BUFFER_BYTES)
                }
                output.flush()
                break
            }
        } catch (error: IOException) {
            events("Response interrupted for $target: ${error.message ?: error.javaClass.simpleName}")
            if (!responseStarted) {
                writeStatus(client, HttpURLConnection.HTTP_BAD_GATEWAY, "The local server did not send a complete HTTP response")
            }
        } finally {
            closeQuietly(client)
        }
    }

    private sealed interface ResponseBody {
        data object None : ResponseBody
        data class Fixed(val length: Long) : ResponseBody
        data object Chunked : ResponseBody
        data object UntilClose : ResponseBody
    }

    private fun responseStatus(head: HeaderBlock): Int {
        val parts = head.startLine.split(' ', limit = 3)
        val status = parts.getOrNull(1)?.toIntOrNull() ?: throw IOException("Missing HTTP response status")
        if (parts.first() !in Http.RESPONSE_VERSIONS || status !in Http.STATUS_CODES || status == Http.SWITCHING_PROTOCOLS) {
            throw IOException("Unsupported HTTP response status")
        }
        return status
    }

    private fun responseFraming(head: HeaderBlock, method: String, status: Int): ResponseBody {
        if (method == "HEAD" || status in Http.INFORMATIONAL_STATUS_CODES ||
            status == HttpURLConnection.HTTP_NO_CONTENT || status == HttpURLConnection.HTTP_NOT_MODIFIED
        ) return ResponseBody.None

        val encodings = head.tokens("Transfer-Encoding")
        val lengths = head.tokens("Content-Length")
        if (encodings.isNotEmpty()) {
            if (lengths.isNotEmpty()) throw IOException("Ambiguous HTTP response body length")
            return if (encodings.last().equals("chunked", ignoreCase = true)) ResponseBody.Chunked else ResponseBody.UntilClose
        }
        if (lengths.isEmpty()) return ResponseBody.UntilClose
        val length = lengths.first().takeIf { it.isNotEmpty() && it.all { c -> c in '0'..'9' } }?.toLongOrNull()
            ?: throw IOException("Invalid HTTP Content-Length")
        if (lengths.any { it != lengths.first() }) throw IOException("Conflicting HTTP Content-Length headers")
        return ResponseBody.Fixed(length)
    }

    private fun writeResponseHeaders(output: OutputStream, head: HeaderBlock, informational: Boolean) {
        val headers = buildString {
            append(head.startLine).append(Http.LINE_ENDING)
            for ((name, value) in head.headers) {
                if (name.lowercase() !in RESPONSE_CONNECTION_HEADERS) {
                    append(name).append(": ").append(value).append(Http.LINE_ENDING)
                }
            }
            if (!informational) append("Connection: close").append(Http.LINE_ENDING)
            append(Http.LINE_ENDING)
        }
        output.write(headers.toByteArray(Charsets.ISO_8859_1))
    }

    private fun copyChunked(input: InputStream, output: OutputStream) {
        val lineEnding = ascii(Http.LINE_ENDING)
        while (true) {
            val line = readCrlfLine(input, Browser.PROXY_MAX_HEADER_BYTES)
            val size = line.toString(Charsets.ISO_8859_1).substringBefore(';').trim()
                .takeIf { it.isNotEmpty() && it.all { c -> c in '0'..'9' || c in 'a'..'f' || c in 'A'..'F' } }
                ?.toLongOrNull(Http.CHUNK_SIZE_RADIX) ?: throw IOException("Invalid HTTP chunk size")
            output.write(line)
            output.write(lineEnding)
            if (size == 0L) {
                var remaining = Browser.PROXY_MAX_HEADER_BYTES
                do {
                    val trailer = readCrlfLine(input, remaining)
                    remaining -= trailer.size + lineEnding.size
                    output.write(trailer)
                    output.write(lineEnding)
                } while (trailer.isNotEmpty())
                return
            }
            copyExactly(input, output, size)
            if (lineEnding.any { input.read() != (it.toInt() and NetworkProtocol.OCTET_MASK) }) {
                throw IOException("Invalid HTTP chunk terminator")
            }
            output.write(lineEnding)
            output.flush()
        }
    }

    private fun readCrlfLine(input: InputStream, limit: Int): ByteArray {
        val line = ByteArrayOutputStream()
        while (line.size() + Http.LINE_ENDING.length <= limit) {
            when (val byte = input.read()) {
                -1 -> throw IOException("Incomplete HTTP line")
                '\r'.code -> {
                    if (input.read() != '\n'.code) throw IOException("Invalid HTTP line ending")
                    return line.toByteArray()
                }
                '\n'.code -> throw IOException("Invalid HTTP line ending")
                else -> line.write(byte)
            }
        }
        throw IOException("HTTP line exceeds the configured limit")
    }

    private fun open(client: Socket, host: String, port: Int, lifetime: ClientLifetime? = null): Socket {
        val owned = mutableListOf<Socket>()
        val owner = object : UpstreamSocketOwner {
            override fun checkOpen() {
                if (!running.get() || client.isClosed) throw ConnectionRetiredException()
            }

            override fun register(socket: Socket) {
                synchronized(sockets) {
                    try {
                        checkOpen()
                        track(socket)
                        owned += socket
                    } catch (error: IOException) {
                        closeQuietly(socket)
                        throw error
                    }
                }
                if (lifetime != null && !lifetime.attach(socket)) {
                    close(socket)
                    throw ConnectionRetiredException()
                }
            }

            override fun close(socket: Socket) {
                closeQuietly(socket)
                owned.remove(socket)
            }
        }
        var result: Socket? = null
        try {
            owner.checkOpen()
            val upstream = connectUpstream(host, port, owner)
            if (upstream !in owned) {
                closeQuietly(upstream)
                throw IOException("Upstream socket was not registered before connecting")
            }
            owner.checkOpen()
            result = upstream
            return upstream
        } finally {
            owned.filter { it !== result }.forEach(::closeQuietly)
        }
    }

    private fun relay(first: Socket, second: Socket) {
        val directions = AtomicInteger(RELAY_DIRECTIONS)
        val drainTimer = AtomicReference<ScheduledFuture<*>?>()
        val finished = AtomicBoolean(false)
        fun finish() {
            if (!finished.compareAndSet(false, true)) return
            drainTimer.getAndSet(null)?.cancel(false)
            closeQuietly(first)
            closeQuietly(second)
        }
        fun pump(source: Socket, destination: Socket) = Runnable {
            try {
                source.getInputStream().copyTo(destination.getOutputStream(), Browser.PROXY_BUFFER_BYTES)
                destination.shutdownOutput()
                if (directions.decrementAndGet() == 0) {
                    finish()
                } else {
                    // A normal half-close may be followed by final TLS bytes, but a
                    // silent peer must not retain this tunnel indefinitely.
                    val timer = tunnelTimers.schedule(::finish, Browser.PROXY_TUNNEL_DRAIN_MS, TimeUnit.MILLISECONDS)
                    if (!drainTimer.compareAndSet(null, timer) || finished.get()) timer.cancel(false)
                }
            } catch (_: IOException) {
                finish()
            } catch (_: RejectedExecutionException) {
                finish()
            }
        }
        try {
            workers.execute(pump(first, second))
            workers.execute(pump(second, first))
        } catch (_: RejectedExecutionException) {
            finish()
        }
    }

    private class ResponseGate {
        val permit = Semaphore(1, true)
        var users = 0
    }

    private inner class ClientLifetime(private val client: Socket, private val input: InputStream) {
        private var disconnected = false
        private var upstream: Socket? = null

        @Synchronized fun isDisconnected(): Boolean = disconnected

        @Synchronized fun attach(socket: Socket): Boolean {
            if (disconnected) return false
            upstream = socket
            return true
        }

        fun watch() {
            client.soTimeout = 0
            try {
                workers.execute {
                    val buffer = ByteArray(Browser.PROXY_BUFFER_BYTES)
                    try {
                        // This loopback connection carries one request. The browser
                        // closes it when the navigation or resource load is canceled.
                        while (input.read(buffer) >= 0) Unit
                    } catch (_: IOException) {
                    } finally {
                        synchronized(this) {
                            disconnected = true
                            upstream?.let(::closeQuietly)
                            closeQuietly(client)
                        }
                    }
                }
            } catch (_: RejectedExecutionException) {
                throw SocketException("Proxy is closed")
            }
        }
    }

    private fun track(socket: Socket) {
        synchronized(sockets) {
            if (!running.get()) {
                closeQuietly(socket)
                throw SocketException("Proxy is closed")
            }
            sockets += socket
        }
    }

    private data class RequestLine(val method: String, val target: String)
    private data class HeaderBlock(val startLine: String, val headers: List<Pair<String, String>>) {
        fun value(name: String): String? = headers.lastOrNull { it.first.equals(name, true) }?.second
        fun tokens(name: String): List<String> = headers.filter { it.first.equals(name, true) }
            .flatMap { it.second.split(',').map(String::trim) }
    }

    private fun readHeaders(input: InputStream): HeaderBlock? {
        val data = ByteArrayOutputStream()
        var terminatorMatched = 0
        while (data.size() <= Browser.PROXY_MAX_HEADER_BYTES) {
            val value = input.read()
            if (value == -1) return null
            data.write(value)
            terminatorMatched = when (value) {
                Http.HEADER_TERMINATOR[terminatorMatched].code -> terminatorMatched + 1
                Http.HEADER_TERMINATOR.first().code -> 1
                else -> 0
            }
            if (terminatorMatched == Http.HEADER_TERMINATOR.length) {
                val lines = data.toByteArray().toString(Charsets.ISO_8859_1)
                    .removeSuffix(Http.HEADER_TERMINATOR).split("\r\n")
                return HeaderBlock(
                    lines.first(),
                    lines.drop(1).filter { it.isNotEmpty() }.mapNotNull { line ->
                        val separator = line.indexOf(':')
                        if (separator <= 0) null else line.substring(0, separator).trim() to line.substring(separator + 1).trim()
                    },
                )
            }
        }
        throw IOException("HTTP headers are too large")
    }

    private fun parseRequestLine(line: String): RequestLine? {
        val parts = line.split(' ')
        if (parts.size < 2) return null
        return RequestLine(parts[0].uppercase(), parts[1])
    }

    private fun splitAuthority(target: String): Pair<String, Int>? {
        if (target.startsWith("[")) {
            val end = target.indexOf(']')
            if (end <= 1 || end + 1 >= target.length || target[end + 1] != ':') return null
            val port = target.substring(end + 2).toIntOrNull() ?: return null
            return target.substring(1, end) to port
        }
        val separator = target.lastIndexOf(':')
        if (separator <= 0) return null
        val port = target.substring(separator + 1).toIntOrNull() ?: return null
        return target.substring(0, separator) to port
    }

    private fun authority(host: String, port: Int, defaultPort: Int): String {
        val rendered = if (host.contains(':')) "[$host]" else host
        return if (port == defaultPort) rendered else "$rendered:$port"
    }

    private fun writeStatus(socket: Socket, status: Int, message: String, errorDocument: Boolean = false) {
        // A self-contained error page avoids WebView's default favicon request to
        // an origin that just timed out. The message here is supplied by the proxy.
        val body = ascii(if (errorDocument) """<!doctype html><link rel="icon" href="data:,"><p>$message</p>""" else message)
        val type = if (errorDocument) "text/html" else "text/plain"
        val response = "${Http.VERSION} $status $message\r\nContent-Type: $type; charset=utf-8\r\n" +
            "Content-Length: ${body.size}\r\nConnection: close\r\n\r\n"
        runCatching {
            socket.getOutputStream().apply {
                write(ascii(response))
                write(body)
                flush()
            }
        }
        closeQuietly(socket)
    }

    private fun copyExactly(input: InputStream, output: OutputStream, length: Long) {
        val buffer = ByteArray(Browser.PROXY_BUFFER_BYTES)
        var remaining = length
        while (remaining > 0) {
            val count = input.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
            if (count < 0) throw IOException("HTTP body ended before its declared length")
            output.write(buffer, 0, count)
            remaining -= count
        }
    }

    private fun ascii(value: String): ByteArray = value.toByteArray(Charsets.US_ASCII)

    private fun closeQuietly(socket: Socket) {
        runCatching { socket.close() }
        sockets.remove(socket)
    }

    private fun closeQuietly(serverSocket: ServerSocket) {
        runCatching { serverSocket.close() }
    }

    private companion object {
        const val RELAY_DIRECTIONS = 2
        val SAFE_METHODS = setOf("GET", "HEAD", "OPTIONS")
        val HOP_BY_HOP = setOf("connection", "proxy-connection", "keep-alive", "proxy-authorization", "te", "trailer", "transfer-encoding")
        val RESPONSE_CONNECTION_HEADERS = setOf("connection", "proxy-connection", "keep-alive")
    }
}
