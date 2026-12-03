package com.localwifibrowser

import android.accessibilityservice.AccessibilityServiceInfo
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import android.os.ParcelFileDescriptor
import java.io.InputStreamReader
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class BrowserLaunchTest {
    @Before
    fun grantLocalNetworkAccess() {
        shell("pm grant com.localwifibrowser android.permission.ACCESS_LOCAL_NETWORK")
    }

    @Test
    fun showsAddressBarWithoutAHardcodedServer() {
        val launch = shell("am start -W -n com.localwifibrowser/.browser.BrowserActivity")
        assertTrue(launch, launch.contains("Status: ok"))
        val address = waitForId("com.localwifibrowser:id/address")
        val rediscover = waitForId("com.localwifibrowser:id/rediscover")
        assertNotNull(visibleIds(), address)
        assertNotNull(visibleIds(), rediscover)
        val shown = address?.text?.toString().orEmpty()
        val hint = InstrumentationRegistry.getInstrumentation().targetContext.getString(R.string.address_hint)
        assertTrue(shown, shown.isEmpty() || shown == hint)
    }

    private fun waitForId(id: String): AccessibilityNodeInfo? {
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        automation.serviceInfo = AccessibilityServiceInfo().apply {
            flags = AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS or
                AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS
            eventTypes = AccessibilityEvent.TYPES_ALL_MASK
            feedbackType = AccessibilityServiceInfo.FEEDBACK_GENERIC
        }
        val deadline = System.currentTimeMillis() + VIEW_WAIT_MS
        while (System.currentTimeMillis() < deadline) {
            val roots = automation.windows.orEmpty().map { it.root } + automation.rootInActiveWindow
            val found = roots.firstNotNullOfOrNull { find(it, id) }
            if (found != null) return found
            Thread.sleep(VIEW_POLL_MS)
        }
        return null
    }

    private fun find(node: AccessibilityNodeInfo?, id: String): AccessibilityNodeInfo? {
        if (node == null) return null
        if (node.viewIdResourceName == id) return node
        for (index in 0 until node.childCount) {
            find(node.getChild(index), id)?.let { return it }
        }
        return null
    }

    private fun visibleIds(): String {
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        val roots = automation.windows.orEmpty().map { it.root } + automation.rootInActiveWindow
        return roots.joinToString(" | ") { root -> collect(root).joinToString(",") }
    }

    private fun collect(node: AccessibilityNodeInfo?): List<String> {
        if (node == null) return emptyList()
        val own = listOf(node.viewIdResourceName ?: node.className?.toString() ?: "?")
        return own + (0 until node.childCount).flatMap { collect(node.getChild(it)) }
    }

    private fun shell(command: String): String {
        val output = InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(command)
        return ParcelFileDescriptor.AutoCloseInputStream(output).use { stream ->
            InputStreamReader(stream).readText()
        }
    }

    private companion object {
        const val VIEW_WAIT_MS = 5_000L
        const val VIEW_POLL_MS = 200L
    }
}
