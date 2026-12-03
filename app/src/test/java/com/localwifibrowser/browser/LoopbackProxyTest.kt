package com.localwifibrowser.browser

import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class LoopbackProxyTest {
    @Test
    fun keepsHttpRequestSocketOpenUntilTheOriginResponds() {
        val response = throughHttpOrigin { socket ->
            val input = socket.getInputStream().bufferedReader(Charsets.US_ASCII)
            assertEquals("GET / HTTP/1.1", input.readLine())
            while (true) {
                val line = input.readLine() ?: error("Origin did not receive complete headers")
                if (line.isEmpty()) break
            }
            // Simulate an origin that abandons the request when its peer sends a FIN.
            socket.soTimeout = 200
            try {
                if (input.read() == -1) return@throughHttpOrigin
                error("Unexpected GET body")
            } catch (_: SocketTimeoutException) {
                socket.getOutputStream().write(
                    "HTTP/1.1 200 OK\r\nContent-Length: 2\r\nConnection: close\r\n\r\nok".toByteArray(),
                )
            }
        }
        assertTrue(response, response.startsWith("HTTP/1.1 200") && response.endsWith("\r\n\r\nok"))
    }

    @Test
    fun reportsAnOriginThatClosesWithoutAResponse() {
        val response = throughHttpOrigin { socket ->
            val input = socket.getInputStream().bufferedReader(Charsets.US_ASCII)
            while (!input.readLine().isNullOrEmpty()) Unit
        }
        assertTrue(response, response.startsWith("HTTP/1.1 502") && response.contains("closed without responding"))
    }

    private fun throughHttpOrigin(origin: (Socket) -> Unit): String {
        val loopback = InetAddress.getLoopbackAddress()
        return ServerSocket(0, 1, loopback).use { server ->
            server.soTimeout = 3_000
            val fixture = FutureTask {
                server.accept().use { socket ->
                    socket.soTimeout = 3_000
                    origin(socket)
                }
            }
            Thread(fixture).apply { isDaemon = true }.start()
            LoopbackProxy({ _, _ -> Socket(loopback, server.localPort) }).use { proxy ->
                proxy.start()
                val response = Socket("127.0.0.1", proxy.port).use { client ->
                    client.soTimeout = 3_000
                    client.getOutputStream().write("GET http://device.local/ HTTP/1.1\r\nHost: device.local\r\n\r\n".toByteArray())
                    client.getInputStream().readBytes().toString(Charsets.US_ASCII)
                }
                fixture.get(3, TimeUnit.SECONDS)
                response
            }
        }
    }

    @Test
    fun forwardsHttpAndRejectsDestinationBeforeConnecting() {
        val accepted = AtomicInteger()
        val upstream = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val listener = Thread {
            val socket = upstream.accept()
            accepted.incrementAndGet()
            val reader = BufferedReader(InputStreamReader(socket.getInputStream(), Charsets.US_ASCII))
            val request = reader.readLine()
            val response = "HTTP/1.1 200 OK\r\nContent-Length: 5\r\nConnection: close\r\n\r\nhello"
            socket.getOutputStream().write(response.toByteArray(Charsets.US_ASCII))
            socket.close()
            assertEquals("GET /hello?x=1 HTTP/1.1", request)
        }
        listener.isDaemon = true
        listener.start()
        val proxy = LoopbackProxy({ host, _ ->
            if (host != "device.local") throw DestinationRejectedException("outside Wi-Fi")
            Socket("127.0.0.1", upstream.localPort)
        })
        proxy.start()
        try {
            Socket("127.0.0.1", proxy.port).use { blocked ->
                blocked.soTimeout = 3_000
                blocked.getOutputStream().write("GET http://blocked.local/secret HTTP/1.1\r\nHost: blocked.local\r\n\r\n".toByteArray())
                val denied = blocked.getInputStream().readBytes().toString(Charsets.US_ASCII)
                assertTrue(denied.startsWith("HTTP/1.1 403"))
            }
            assertEquals(0, accepted.get())
            Socket("127.0.0.1", proxy.port).use { client ->
                client.soTimeout = 3_000
                client.getOutputStream().write("GET http://device.local/hello?x=1 HTTP/1.1\r\nHost: device.local\r\nConnection: close\r\n\r\n".toByteArray())
                val response = client.getInputStream().readBytes().toString(Charsets.US_ASCII)
                assertTrue(response.contains("\r\n\r\nhello"))
            }
            listener.join(3_000)
            assertEquals(1, accepted.get())
        } finally {
            proxy.close()
            upstream.close()
        }
    }

    @Test
    fun tunnelsBytesInBothDirections() {
        val upstream = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val listener = Thread {
            val socket = upstream.accept()
            val input = socket.getInputStream()
            val value = input.read()
            socket.getOutputStream().write(byteArrayOf(value.plus(1).toByte()))
            socket.getOutputStream().flush()
            socket.close()
        }
        listener.isDaemon = true
        listener.start()
        val proxy = LoopbackProxy({ _, _ -> Socket("127.0.0.1", upstream.localPort) })
        proxy.start()
        try {
            Socket("127.0.0.1", proxy.port).use { client ->
                client.soTimeout = 3_000
                val output = client.getOutputStream()
                output.write("CONNECT device.local:443 HTTP/1.1\r\nHost: device.local:443\r\n\r\n".toByteArray())
                output.flush()
                val input = client.getInputStream()
                val established = ByteArray(64)
                var total = 0
                while (total < 4 || !String(established, 0, total, Charsets.US_ASCII).contains("\r\n\r\n")) {
                    val count = input.read(established, total, established.size - total)
                    assertTrue(count > 0)
                    total += count
                }
                assertTrue(String(established, 0, total, Charsets.US_ASCII).contains("200"))
                output.write(byteArrayOf(7))
                output.flush()
                assertEquals(8, input.read())
            }
        } finally {
            proxy.close()
            upstream.close()
        }
    }

    @Test
    fun closeReleasesTheListener() {
        val proxy = LoopbackProxy({ _, _ -> error("not used") })
        proxy.start()
        val port = proxy.port
        proxy.close()
        assertThrows(Exception::class.java) {
            Socket("127.0.0.1", port).use { it.getOutputStream().write(1) }
        }
    }
}
