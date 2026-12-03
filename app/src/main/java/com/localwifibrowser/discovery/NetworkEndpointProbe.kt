package com.localwifibrowser.discovery

import android.net.Network
import java.io.IOException
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import javax.net.ssl.SSLException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

class NetworkEndpointProbe(private val network: Network) : EndpointProbe {
    override suspend fun probe(url: HttpUrl): ProbeResponse = withContext(Dispatchers.IO) {
        val head = request(url, "HEAD")
        val retry = head.httpStatus == 405 || head.httpStatus == 501 ||
            head.failure == ProbeFailure.NOT_HTTP || head.failure == ProbeFailure.UNREACHABLE
        if (!retry) return@withContext head
        val get = request(url, "GET")
        if (get.httpStatus != null || get.failure == ProbeFailure.TLS) get else head
    }

    private fun request(url: HttpUrl, method: String): ProbeResponse {
        val connection = (network.openConnection(URL(url.canonical())) as HttpURLConnection).apply {
            instanceFollowRedirects = false
            connectTimeout = 2_000
            readTimeout = 2_000
            requestMethod = method
            setRequestProperty("Accept", "*/*")
            setRequestProperty("Connection", "close")
            useCaches = false
            allowUserInteraction = false
        }
        return try {
            val status = connection.responseCode
            if (status !in 100..599) {
                ProbeResponse(failure = ProbeFailure.NOT_HTTP)
            } else {
                val location = connection.getHeaderField("Location")
                runCatching {
                    val stream = if (status >= 400) connection.errorStream else connection.inputStream
                    stream?.use { input ->
                        val buffer = ByteArray(512)
                        input.read(buffer)
                    }
                }
                ProbeResponse(httpStatus = status, location = location)
            }
        } catch (_: SSLException) {
            ProbeResponse(failure = ProbeFailure.TLS)
        } catch (_: SocketTimeoutException) {
            ProbeResponse(failure = ProbeFailure.TIMEOUT)
        } catch (_: IOException) {
            ProbeResponse(failure = ProbeFailure.UNREACHABLE)
        } finally {
            connection.disconnect()
        }
    }
}
