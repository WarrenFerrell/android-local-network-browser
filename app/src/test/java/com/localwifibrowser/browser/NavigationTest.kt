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
    fun initialLoadAndReloadUseTheirOwnConfiguredNoticeThresholds() {
        assertEquals(Browser.INITIAL_LOAD_NOTICE_MS, navigation.noticeAfterMs)
        assertEquals(Browser.RELOAD_TARGET_MS, navigation.copy(isReload = true).noticeAfterMs)
    }

    @Test
    fun repeatedGoForTheSameAddressCannotRestartAPendingLoad() {
        val pending = navigation.copy(hasCommitted = false)
        val now = pending.startedAtMs + Browser.PENDING_GO_RETRY_AFTER_MS - 1
        assertTrue(pending.coalescesGo(pending.url, pending.generation, now))
        assertFalse(pending.coalescesGo("http://device.local:9999/other", pending.generation, now))
        assertFalse(pending.coalescesGo(pending.url, pending.generation + 1, now))
        assertFalse(pending.coalescesGo(pending.url, pending.generation, now + 1))
    }

    @Test
    fun aDeliberateReloadIsAllowedAfterTheSettlePeriod() {
        val completedAtMs = 1_000L
        val completed = navigation.copy(finishedAtMs = completedAtMs)
        val settlesAt = completedAtMs + Browser.REPEATED_GO_SETTLE_MS
        assertTrue(completed.coalescesGo(completed.url, completed.generation, settlesAt - 1))
        assertFalse(completed.coalescesGo(completed.url, completed.generation, settlesAt))
    }
}
