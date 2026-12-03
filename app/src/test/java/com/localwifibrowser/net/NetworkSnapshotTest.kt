package com.localwifibrowser.net

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NetworkSnapshotTest {
    private val snapshot = NetworkSnapshot(
        generation = 3,
        prefixes = listOf(prefix("192.168.1.0/24")),
        gateway = "10.0.0.1",
        dhcp = "192.168.1.1",
        cacheKey = null,
        interfaceName = "wlan0",
        ownAddresses = listOf("192.168.1.20"),
    )

    @Test
    fun allowsOnLinkGatewayAndDhcpButNotWanLoopbackOrItself() {
        assertTrue(snapshot.allows("192.168.1.50"))
        assertTrue(snapshot.allows("10.0.0.1"))
        assertTrue(snapshot.allows("192.168.1.1"))
        assertFalse(snapshot.allows("192.168.1.20"))
        assertFalse(snapshot.allows("8.8.8.8"))
        assertFalse(snapshot.allows("127.0.0.1"))
        assertFalse(snapshot.allows("224.0.0.251"))
    }

    @Test
    fun cacheIdentityRequiresRealNetworkIdAndBssid() {
        assertEquals("wifi:4:aa:bb:cc:dd:ee:ff", wifiCacheKey(4, "AA:BB:CC:DD:EE:FF"))
        assertNull(wifiCacheKey(-1, "aa:bb:cc:dd:ee:ff"))
        assertNull(wifiCacheKey(4, "02:00:00:00:00:00"))
        assertNull(wifiCacheKey(4, null))
    }
}
