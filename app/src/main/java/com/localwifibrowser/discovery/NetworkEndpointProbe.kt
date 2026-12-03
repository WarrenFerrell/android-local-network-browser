package com.localwifibrowser.discovery

import android.net.Network
import com.localwifibrowser.config.AppConfig
import com.localwifibrowser.config.NetworkProtocol
import java.io.IOException
import java.net.HttpURLConnection
import java.net.Proxy
import java.net.SocketTimeoutException
import java.net.URL
import javax.net.ssl.SSLException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

class NetworkEndpointProbe(private val network: Network) : EndpointProbe {
    override suspend fun probe(url: HttpUrl): ProbeResponse = withContext(Dispatchers.IO) {
        probeHeadThenGet { method ->
            currentCoroutineContext().ensureActive()
            request(url, method)
        }
    }

    private fun request(url: HttpUrl, method: String): ProbeResponse {
        val connection = (network.openConnection(URL(url.canonical()), Proxy.NO_PROXY) as HttpURLConnection).apply {
            instanceFollowRedirects = false
            // Leave time in the discovery stage for GET on servers that ignore HEAD.
            connectTimeout = if (method == "HEAD") AppConfig.Discovery.HEAD_TIMEOUT_MS else AppConfig.Discovery.GET_TIMEOUT_MS
            readTimeout = connectTimeout
            requestMethod = method
            setRequestProperty("Accept", "*/*")
            setRequestProperty("Connection", "close")
            useCaches = false
            allowUserInteraction = false
        }
        return try {
            val status = connection.responseCode
            if (status !in NetworkProtocol.Http.STATUS_CODES) {
                ProbeResponse(failure = ProbeFailure.NOT_HTTP)
            } else {
                ProbeResponse(httpStatus = status, location = connection.getHeaderField("Location"))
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

internal inline fun probeHeadThenGet(request: (String) -> ProbeResponse): ProbeResponse {
    val head = request("HEAD")
    val retry = head.httpStatus == HttpURLConnection.HTTP_BAD_METHOD ||
        head.httpStatus == HttpURLConnection.HTTP_NOT_IMPLEMENTED ||
        head.failure in setOf(ProbeFailure.NOT_HTTP, ProbeFailure.UNREACHABLE, ProbeFailure.TIMEOUT)
    if (!retry) return head
    // The fallback result is authoritative: a 405/501 from HEAD alone does not
    // show that the page can be retrieved.
    return request("GET")
}
