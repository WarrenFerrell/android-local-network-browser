package com.localwifibrowser.discovery

import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class DiscoveryCallbackExecutorTest {
    @Test
    fun lateAndroidCallbacksAfterDiscoveryCancellationDoNotThrowOrRun() {
        val executor = newDiscoveryCallbackExecutor()
        try {
            assertEquals(42, executor.submit<Int> { 42 }.get(2, TimeUnit.SECONDS))
        } finally {
            executor.shutdownNow()
        }
        var ran = false
        executor.execute { ran = true }
        assertFalse(ran)
    }
}
