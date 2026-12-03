package com.localwifibrowser.browser

import com.localwifibrowser.config.AppConfig.Browser
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.CountDownLatch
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

    @Test
    fun cancelingAnUnansweredPageClosesTheOriginBeforeTheNextPageConnects() {
        val loopback = InetAddress.getLoopbackAddress()
        ServerSocket(0, 1, loopback).use { server ->
            LoopbackProxy({ _, _, owner -> owner.connectFixture(loopback, server.localPort) }).use { proxy ->
                proxy.start()
                server.soTimeout = TEST_SOCKET_TIMEOUT_MS
                Socket("127.0.0.1", proxy.port).use { first ->
                    requestPage(first, "/first")
                    server.accept().use { origin ->
                        origin.soTimeout = NO_OVERLAP_WAIT_MS
                        assertEquals("GET /first HTTP/1.1", readRequest(origin))
                        Socket("127.0.0.1", proxy.port).use { next ->
                            next.soTimeout = TEST_SOCKET_TIMEOUT_MS
                            requestPage(next, "/second")
                            server.soTimeout = NO_OVERLAP_WAIT_MS
                            assertThrows(SocketTimeoutException::class.java) { server.accept().close() }
                            first.close()
                            origin.soTimeout = CANCEL_CLOSE_TIMEOUT_MS
                            assertEquals(-1, origin.getInputStream().read())
                            server.soTimeout = TEST_SOCKET_TIMEOUT_MS
                            server.accept().use { second ->
                                second.soTimeout = TEST_SOCKET_TIMEOUT_MS
                                assertEquals("GET /second HTTP/1.1", readRequest(second))
                                second.getOutputStream().write(
                                    "HTTP/1.1 204 No Content\r\nConnection: close\r\n\r\n".toByteArray(),
                                )
                            }
                            assertTrue(next.getInputStream().readBytes().toString(Charsets.US_ASCII).startsWith("HTTP/1.1 204"))
                        }
                    }
                }
            }
        }
    }

    @Test
    fun unansweredPageTimesOutAndReleasesItsOriginWithoutRetrying() {
        val response = throughHttpOrigin(page = true) { socket ->
            assertEquals("GET / HTTP/1.1", readRequest(socket))
            assertEquals(-1, socket.getInputStream().read())
        }
        assertTrue(response, response.startsWith("HTTP/1.1 504"))
    }

    @Test
    fun closesTheOriginAfterReadingContentLengthWithoutWaitingForEof() {
        val response = throughHttpOrigin { socket ->
            readRequest(socket)
            sendResponseAndWaitForProxyClose(
                socket, "HTTP/1.1 200 OK\r\nContent-Length: 5\r\nConnection: keep-alive\r\n\r\nhello",
            )
        }
        assertTrue(response, response.contains("Connection: close\r\n") && response.endsWith("\r\n\r\nhello"))
        assertTrue(response, !response.contains("keep-alive"))
    }

    @Test
    fun closesTheOriginAfterTheFinalChunkAndTrailers() {
        val chunks = "5;test=value\r\nhello\r\n0\r\nExample-Checksum: done\r\n\r\n"
        val response = throughHttpOrigin { socket ->
            readRequest(socket)
            sendResponseAndWaitForProxyClose(
                socket, "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\nTrailer: Example-Checksum\r\n\r\n$chunks",
            )
        }
        assertTrue(response, response.contains("Transfer-Encoding: chunked\r\n") && response.endsWith(chunks))
    }

    @Test
    fun headEndsAtHeadersEvenIfContentLengthDescribesAGetBody() {
        val response = throughHttpOrigin(method = "HEAD") { socket ->
            assertEquals("HEAD / HTTP/1.1", readRequest(socket))
            sendResponseAndWaitForProxyClose(socket, "HTTP/1.1 200 OK\r\nContent-Length: 5\r\n\r\n")
        }
        assertTrue(response, response.endsWith("Connection: close\r\n\r\n"))
    }

    @Test
    fun forwardsInformationalHeadersThenFinishesANoBodyResponse() {
        val response = throughHttpOrigin { socket ->
            readRequest(socket)
            sendResponseAndWaitForProxyClose(
                socket, "HTTP/1.1 103 Early Hints\r\nLink: </page.css>; rel=preload\r\n\r\nHTTP/1.1 204 No Content\r\n\r\n",
            )
        }
        assertTrue(response, response.startsWith("HTTP/1.1 103") && "\r\n\r\nHTTP/1.1 204" in response)
    }

    private fun sendResponseAndWaitForProxyClose(socket: Socket, response: String) {
        socket.soTimeout = CANCEL_CLOSE_TIMEOUT_MS
        socket.getOutputStream().write(response.toByteArray(Charsets.US_ASCII))
        // The origin deliberately doesn't close its write side.
        assertEquals(-1, socket.getInputStream().read())
    }

    private fun requestPage(client: Socket, path: String) {
        client.getOutputStream().write(
            "GET http://device.local$path HTTP/1.1\r\nHost: device.local\r\nAccept: text/html\r\n\r\n".toByteArray(),
        )
    }

    private fun readRequest(origin: Socket): String {
        val reader = origin.getInputStream().bufferedReader(Charsets.US_ASCII)
        val request = checkNotNull(reader.readLine())
        while (true) {
            if (checkNotNull(reader.readLine()).isEmpty()) return request
        }
    }

    private fun throughHttpOrigin(page: Boolean = false, method: String = "GET", origin: (Socket) -> Unit): String {
        val loopback = InetAddress.getLoopbackAddress()
        return ServerSocket(0, 1, loopback).use { server ->
            server.soTimeout = TEST_SOCKET_TIMEOUT_MS
            val fixture = FutureTask {
                server.accept().use { socket ->
                    socket.soTimeout = TEST_SOCKET_TIMEOUT_MS
                    origin(socket)
                }
            }
            Thread(fixture).apply { isDaemon = true }.start()
            LoopbackProxy({ _, _, owner -> owner.connectFixture(loopback, server.localPort) }).use { proxy ->
                proxy.start()
                val response = Socket("127.0.0.1", proxy.port).use { client ->
                    client.soTimeout = TEST_SOCKET_TIMEOUT_MS
                    if (page) requestPage(client, "/") else {
                        client.getOutputStream().write("$method http://device.local/ HTTP/1.1\r\nHost: device.local\r\n\r\n".toByteArray())
                    }
                    client.getInputStream().readBytes().toString(Charsets.US_ASCII)
                }
                fixture.get(TEST_SOCKET_TIMEOUT_MS.toLong(), TimeUnit.MILLISECONDS)
                response
            }
        }
    }

    private companion object {
        const val TEST_SOCKET_TIMEOUT_MS = Browser.PROXY_FIRST_RESPONSE_TIMEOUT_MS + 2_000
        const val NO_OVERLAP_WAIT_MS = 200
        const val CANCEL_CLOSE_TIMEOUT_MS = 750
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
        val proxy = LoopbackProxy({ host, _, owner ->
            if (host != "device.local") throw DestinationRejectedException("outside Wi-Fi")
            owner.connectFixture(InetAddress.getByName("127.0.0.1"), upstream.localPort)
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
        val proxy = LoopbackProxy({ _, _, owner ->
            owner.connectFixture(InetAddress.getByName("127.0.0.1"), upstream.localPort)
        })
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
    fun navigationRetiresPreviousTunnelsBeforeTwoSuccessiveReloads() {
        val loopback = InetAddress.getLoopbackAddress()
        ServerSocket(0, 1, loopback).use { server ->
            server.soTimeout = TEST_SOCKET_TIMEOUT_MS
            LoopbackProxy({ _, _, owner -> owner.connectFixture(loopback, server.localPort) }).use { proxy ->
                proxy.start()
                repeat(3) { round ->
                    Socket("127.0.0.1", proxy.port).use { client ->
                        client.soTimeout = CANCEL_CLOSE_TIMEOUT_MS
                        client.getOutputStream().write(
                            "CONNECT device.local:9999 HTTP/1.1\r\nHost: device.local:9999\r\n\r\n".toByteArray(),
                        )
                        server.accept().use { upstream ->
                            upstream.soTimeout = CANCEL_CLOSE_TIMEOUT_MS
                            assertTrue(readRequest(client).startsWith("HTTP/1.1 200"))
                            client.getOutputStream().write(round)
                            assertEquals(round, upstream.getInputStream().read())
                            proxy.retireBrowserConnections()
                            assertEquals(-1, upstream.getInputStream().read())
                            assertEquals(-1, client.getInputStream().read())
                        }
                    }
                }
            }
        }
    }

    @Test
    fun halfClosedTunnelDrainsFinalBytesButDoesNotWaitForeverForAnotherFin() {
        val loopback = InetAddress.getLoopbackAddress()
        ServerSocket(0, 1, loopback).use { server ->
            server.soTimeout = TEST_SOCKET_TIMEOUT_MS
            LoopbackProxy({ _, _, owner -> owner.connectFixture(loopback, server.localPort) }).use { proxy ->
                proxy.start()
                Socket("127.0.0.1", proxy.port).use { client ->
                    client.soTimeout = (Browser.PROXY_TUNNEL_DRAIN_MS + CANCEL_CLOSE_TIMEOUT_MS).toInt()
                    client.getOutputStream().write(
                        "CONNECT device.local:9999 HTTP/1.1\r\nHost: device.local:9999\r\n\r\n".toByteArray(),
                    )
                    server.accept().use { upstream ->
                        upstream.soTimeout = CANCEL_CLOSE_TIMEOUT_MS
                        assertTrue(readRequest(client).startsWith("HTTP/1.1 200"))
                        client.shutdownOutput()
                        assertEquals(-1, upstream.getInputStream().read())
                        upstream.getOutputStream().write(9)
                        assertEquals(9, client.getInputStream().read())
                        assertEquals(-1, client.getInputStream().read())
                    }
                }
            }
        }
    }

    @Test
    fun retirementClosesSocketsStillBeingConnected() {
        val connecting = CountDownLatch(1)
        val release = CountDownLatch(1)
        val socket = Socket()
        LoopbackProxy({ _, _, owner ->
            owner.register(socket)
            connecting.countDown()
            release.await(TEST_SOCKET_TIMEOUT_MS.toLong(), TimeUnit.MILLISECONDS)
            owner.checkOpen()
            socket
        }).use { proxy ->
            proxy.start()
            try {
                Socket("127.0.0.1", proxy.port).use { client ->
                    client.soTimeout = TEST_SOCKET_TIMEOUT_MS
                    requestPage(client, "/connecting")
                    assertTrue(connecting.await(TEST_SOCKET_TIMEOUT_MS.toLong(), TimeUnit.MILLISECONDS))
                    proxy.retireBrowserConnections()
                    assertTrue(socket.isClosed)
                    assertEquals(-1, client.getInputStream().read())
                }
            } finally {
                release.countDown()
            }
        }
    }

    private fun UpstreamSocketOwner.connectFixture(address: InetAddress, port: Int): Socket = Socket().also {
        register(it)
        it.connect(InetSocketAddress(address, port), TEST_SOCKET_TIMEOUT_MS)
    }

    @Test
    fun closeReleasesTheListener() {
        val proxy = LoopbackProxy({ _, _, _ -> error("not used") })
        proxy.start()
        val port = proxy.port
        proxy.close()
        assertThrows(Exception::class.java) {
            Socket("127.0.0.1", port).use { it.getOutputStream().write(1) }
        }
    }
}
