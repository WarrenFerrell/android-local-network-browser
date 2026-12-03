package com.localwifibrowser.browser

import com.localwifibrowser.config.AppConfig.Browser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NavigationTest {
    private val navigation = Navigation("http://device.local:9999/ui?mode=1", token = 2, generation = 9, hasCommitted = true)

    @Test
    fun equivalentAddressOnTheSameWifiCanReopen() {
        assertTrue(navigation.canReload(" DEVICE.local:9999/ui?mode=1 ", wifiGeneration = 9))
    }

    @Test
    fun changedAddressOrWifiCannotReuseValidation() {
        assertFalse(navigation.canReload(navigation.url, wifiGeneration = 10))
        assertFalse(navigation.canReload("http://device.local:9999/ui?mode=2", wifiGeneration = 9))
        assertFalse(navigation.canReload("https://device.local:9999/ui?mode=1", wifiGeneration = 9))
        assertFalse(navigation.canReload("http://device.local:8080/ui?mode=1", wifiGeneration = 9))
    }

    @Test
    fun unfinishedPageIsNotTreatedAsACachedReload() {
        assertFalse(navigation.copy(hasCommitted = false).canReload(navigation.url, navigation.generation))
    }

    @Test
    fun initialLoadHasItsOwnLongerNoticeThreshold() {
        assertEquals(Browser.INITIAL_LOAD_NOTICE_MS, navigation.noticeAfterMs)
        assertEquals(Browser.RELOAD_TARGET_MS, navigation.copy(isReload = true).noticeAfterMs)
        assertTrue(Browser.PROXY_FIRST_RESPONSE_TIMEOUT_MS > Browser.RELOAD_TARGET_MS)
    }
}
