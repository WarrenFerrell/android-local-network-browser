package com.localwifibrowser.browser

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NavigationTest {
    private val navigation = Navigation("http://device.local:9999/ui?mode=1", token = 2, generation = 9)

    @Test
    fun equivalentAddressOnTheSameWifiCanReopen() {
        assertTrue(navigation.matches(" DEVICE.local:9999/ui?mode=1 ", wifiGeneration = 9))
    }

    @Test
    fun changedAddressOrWifiCannotReuseValidation() {
        assertFalse(navigation.matches(navigation.url, wifiGeneration = 10))
        assertFalse(navigation.matches("http://device.local:9999/ui?mode=2", wifiGeneration = 9))
        assertFalse(navigation.matches("https://device.local:9999/ui?mode=1", wifiGeneration = 9))
        assertFalse(navigation.matches("http://device.local:8080/ui?mode=1", wifiGeneration = 9))
    }
}
