package com.localwifibrowser.browser

import com.localwifibrowser.config.AppConfig
import java.net.InetAddress
import java.net.SocketTimeoutException
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class WifiUpstreamConnectorTest {
    private val v6 = InetAddress.getByName("fd00::10")
    private val secondV6 = InetAddress.getByName("fd00::11")
    private val v4 = InetAddress.getByName("192.168.1.10")

    @Test
    fun triesTheOtherFamilyAfterAConnectTimeoutWithinOneBudget() {
        var elapsed = 0L
        val attempted = mutableListOf<InetAddress>()
        val connected = connectToVettedAddress(listOf(v6, secondV6, v4), { elapsed }) { address, timeout ->
            attempted += address
            assertEquals((AppConfig.Browser.UPSTREAM_CONNECT_BUDGET_MS / 3).toInt(), timeout)
            if (address == v6) {
                elapsed += TimeUnit.MILLISECONDS.toNanos(timeout.toLong())
                throw SocketTimeoutException()
            }
            address
        }
        assertEquals(listOf(v6, v4), attempted)
        assertEquals(v4, connected)
    }

    @Test
    fun doesNotTryAnotherAddressIfWifiBindingPolicyRejectsTheSocket() {
        val attempted = mutableListOf<InetAddress>()
        assertThrows(DestinationRejectedException::class.java) {
            connectToVettedAddress(listOf(v6, v4), { 0 }) { address, _ ->
                attempted += address
                throw DestinationRejectedException("Wrong source network")
            }
        }
        assertEquals(listOf(v6), attempted)
    }
}
