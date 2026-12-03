package com.localwifibrowser.discovery

import org.junit.Assert.assertEquals
import org.junit.Test

class NetworkEndpointProbeTest {
    @Test
    fun triesGetWhenHeadTimesOut() {
        val methods = mutableListOf<String>()
        val result = probeHeadThenGet { method ->
            methods += method
            if (method == "HEAD") ProbeResponse(failure = ProbeFailure.TIMEOUT) else ProbeResponse(httpStatus = 200)
        }
        assertEquals(listOf("HEAD", "GET"), methods)
        assertEquals(ProbeResponse(httpStatus = 200), result)
    }

    @Test
    fun returnsGetFailureWhenHeadIsUnsupported() {
        val failure = ProbeResponse(failure = ProbeFailure.TIMEOUT)
        assertEquals(failure, probeHeadThenGet { method ->
            if (method == "HEAD") ProbeResponse(httpStatus = 405) else failure
        })
    }

    @Test
    fun doesNotRetryForAnAuthenticationChallengeOrTlsFailure() {
        for (result in listOf(ProbeResponse(httpStatus = 401), ProbeResponse(failure = ProbeFailure.TLS))) {
            assertEquals(result, probeHeadThenGet { method ->
                assertEquals("HEAD", method)
                result
            })
        }
    }
}
