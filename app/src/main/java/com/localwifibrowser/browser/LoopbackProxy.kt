package com.localwifibrowser.browser

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.URI
import java.net.UnknownHostException
import java.util.Collections
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class DestinationRejectedException(message: String) : IOException(message)

/**
 * Loopback HTTP proxy. It accepts browser traffic only on 127.0.0.1 and opens
 * every upstream socket through the supplied connector, which is responsible for
 * Wi-Fi binding and destination policy.
 */
class LoopbackProxy(
    private val connectUpstream: (host: String, port: Int) -> Socket,
    private val events: (String) -> Unit = {},
) : AutoCloseable {
    private val running = AtomicBoolean(true)
    private val server = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
    private val sockets = Collections.synchronizedList(mutableListOf<Socket>())
    private val workers = Executors.newCachedThreadPool { runnable ->
        Thread(runnable, "local-wifi-proxy").apply { isDaemon = true }
    }
    val port: Int = server.localPort

    fun start() {
        workers.execute {
            while (running.get()) {
                val client = try {
                    server.accept()
                } catch (_: IOException) {
                    break
                }
                client.soTimeout = HEADER_TIMEOUT_MS
                track(client)
                workers.execute {
                    try {
                        handle(client)
                    } catch (_: IOException) {
                        closeQuietly(client)
                    }
                }
            }
        }
    }

    override fun close() {
        if (!running.compareAndSet(true, false)) return
        closeQuietly(server)
        synchronized(sockets) {
            sockets.toList().forEach(::closeQuietly)
            sockets.clear()
        }
        workers.shutdownNow()
    }

    private fun handle(client: Socket) {
        val input = client.getInputStream()
        val header = readHeaders(input) ?: run {
            closeQuietly(client)
            return
        }
        val request = parseRequestLine(header.startLine) ?: run {
            writeStatus(client, 400, "Bad request")
            return
        }
        try {
            if (request.method == "CONNECT") {
                tunnel(client, request.target)
            } else {
                forward(client, input, header, request)
            }
        } catch (rejected: DestinationRejectedException) {
            events("Blocked ${request.target}: ${rejected.message}")
            writeStatus(client, 403, "Destination is outside the selected Wi-Fi network")
        } catch (_: UnknownHostException) {
            events("Name did not resolve on the selected Wi-Fi for ${request.target}")
            writeStatus(client, 502, "Host name not found on the selected Wi-Fi network")
        } catch (error: IOException) {
            events("Connection failed for ${request.target}: ${error.message ?: error.javaClass.simpleName}")
            writeStatus(client, 502, "The local server could not be reached over Wi-Fi")
        }
    }

    private fun tunnel(client: Socket, target: String) {
        val (host, port) = splitAuthority(target) ?: throw DestinationRejectedException("Invalid tunnel target")
        events("Opening tunnel to $host:$port")
        val upstream = open(host, port)
        client.soTimeout = 0
        upstream.soTimeout = 0
        client.getOutputStream().apply {
            write(ascii("HTTP/1.1 200 Connection Established\r\n\r\n"))
            flush()
        }
        relay(client, upstream)
    }

    private fun forward(client: Socket, input: InputStream, header: HeaderBlock, request: RequestLine) {
        if (request.method !in SAFE_METHODS && request.method != "POST" && request.method != "PUT" && request.method != "PATCH" && request.method != "DELETE") {
            writeStatus(client, 405, "Method is not supported")
            return
        }
        val uri = runCatching { URI(request.target) }.getOrNull()
            ?: throw DestinationRejectedException("The request URL is invalid")
        if (!uri.scheme.equals("http", true) || uri.userInfo != null || uri.host.isNullOrBlank()) {
            throw DestinationRejectedException("Only local HTTP requests can be forwarded")
        }
        val port = if (uri.port == -1) 80 else uri.port
        if (port !in 1..65535) throw DestinationRejectedException("Invalid port")
        val path = (uri.rawPath?.takeIf { it.isNotEmpty() } ?: "/") +
            (uri.rawQuery?.let { "?$it" } ?: "")
        if (header.value("Transfer-Encoding") != null) {
            writeStatus(client, 411, "Chunked uploads are not supported")
            return
        }
        val upstream = open(uri.host, port)
        val upgrade = header.value("Upgrade") != null
        val origin = buildString {
            append(request.method).append(' ').append(path).append(" HTTP/1.1\r\n")
            header.headers.forEach { (name, value) ->
                val lower = name.lowercase()
                if (lower in HOP_BY_HOP || lower == "host") return@forEach
                append(name).append(": ").append(value).append("\r\n")
            }
            append("Host: ").append(authority(uri.host, port, 80)).append("\r\n")
            append(if (upgrade) "Connection: Upgrade\r\n" else "Connection: close\r\n")
            append("\r\n")
        }
        var relaying = false
        try {
            val upstreamOutput = upstream.getOutputStream()
            upstreamOutput.write(ascii(origin))
            val length = header.value("Content-Length")?.toLongOrNull() ?: 0L
            if (length > 0) copyExactly(input, upstreamOutput, length)
            upstreamOutput.flush()
            if (upgrade) {
                client.soTimeout = 0
                upstream.soTimeout = 0
                events("WebSocket upgrade to ${uri.host}:$port")
                relay(client, upstream)
                relaying = true
            } else {
                val document = header.value("Sec-Fetch-Dest") == "document" ||
                    header.value("Accept")?.contains("text/html", ignoreCase = true) == true
                forwardResponse(client, upstream, request.target, document)
            }
        } finally {
            if (!relaying) closeQuietly(upstream)
        }
    }

    private fun forwardResponse(client: Socket, upstream: Socket, target: String, document: Boolean) {
        // HTTP request framing already marks the end of the request. A TCP FIN here
        // can make the origin discard the request before it sends its response.
        upstream.soTimeout = RESPONSE_TIMEOUT_MS
        val input = upstream.getInputStream()
        val buffer = ByteArray(8192)
        val started = System.nanoTime()
        val count = try {
            input.read(buffer)
        } catch (_: SocketTimeoutException) {
            events("Connected over Wi-Fi, but the server did not send HTTP headers for $target")
            writeStatus(client, 504, "Connected to the server, but it did not send an HTTP response in time")
            return
        }
        if (count < 0) {
            events("The local server closed without responding to $target")
            writeStatus(client, 502, "The local server closed without responding")
            return
        }
        val waitMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)
        if (document || waitMs >= 1_000) events("First HTTP response bytes after ${waitMs} ms: $target")
        try {
            val output = client.getOutputStream()
            output.write(buffer, 0, count)
            input.copyTo(output)
            output.flush()
        } catch (error: IOException) {
            // A response has already started. Do not append a second HTTP status.
            events("Response interrupted for $target: ${error.message ?: error.javaClass.simpleName}")
        } finally {
            closeQuietly(client)
        }
    }

    private fun open(host: String, port: Int): Socket {
        val upstream = connectUpstream(host, port)
        track(upstream)
        return upstream
    }

    private fun relay(first: Socket, second: Socket) {
        workers.execute { copyUntilEof(first.getInputStream(), second.getOutputStream()) { runCatching { second.shutdownOutput() } } }
        workers.execute { copyUntilEof(second.getInputStream(), first.getOutputStream()) { runCatching { first.shutdownOutput() } } }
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
    }

    private fun readHeaders(input: InputStream): HeaderBlock? {
        val data = ByteArrayOutputStream()
        while (data.size() <= MAX_HEADER_BYTES) {
            val value = input.read()
            if (value == -1) return null
            data.write(value)
            val bytes = data.toByteArray()
            val size = bytes.size
            if (size >= 4 &&
                bytes[size - 4] == CR &&
                bytes[size - 3] == LF &&
                bytes[size - 2] == CR &&
                bytes[size - 1] == LF
            ) {
                val lines = bytes.toString(Charsets.ISO_8859_1).removeSuffix("\r\n\r\n").split("\r\n")
                return HeaderBlock(
                    lines.first(),
                    lines.drop(1).filter { it.isNotEmpty() }.mapNotNull { line ->
                        val separator = line.indexOf(':')
                        if (separator <= 0) null else line.substring(0, separator).trim() to line.substring(separator + 1).trim()
                    },
                )
            }
        }
        throw IOException("Request headers are too large")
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

    private fun writeStatus(socket: Socket, status: Int, message: String) {
        val body = ascii(message)
        val response = "HTTP/1.1 $status $message\r\nContent-Type: text/plain; charset=utf-8\r\n" +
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
        val buffer = ByteArray(8192)
        var remaining = length
        while (remaining > 0) {
            val count = input.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
            if (count < 0) throw IOException("Request ended before its body")
            output.write(buffer, 0, count)
            remaining -= count
        }
    }

    private fun copyUntilEof(input: InputStream, output: OutputStream, afterEof: () -> Unit = {}) {
        val buffer = ByteArray(8192)
        try {
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                output.write(buffer, 0, count)
                output.flush()
            }
        } catch (_: IOException) {
        } finally {
            afterEof()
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
        const val MAX_HEADER_BYTES = 16 * 1024
        const val HEADER_TIMEOUT_MS = 10_000
        const val RESPONSE_TIMEOUT_MS = 30_000
        val CR = '\r'.code.toByte()
        val LF = '\n'.code.toByte()
        val SAFE_METHODS = setOf("GET", "HEAD", "OPTIONS")
        val HOP_BY_HOP = setOf("connection", "proxy-connection", "keep-alive", "proxy-authorization", "te", "trailer", "transfer-encoding")
    }
}
