package com.localwifibrowser.discovery

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class HttpUrlTest {
    @Test
    fun preservesExplicitPortPathAndQuery() {
        val url = HttpUrl.parse("https://Printer.Local:8443/panel?x=1")
        assertEquals("https://printer.local:8443/panel?x=1", url?.canonical())
    }

    @Test
    fun rejectsUserInfoAndNonHttpSchemes() {
        assertNull(HttpUrl.parse("http://user:pass@192.168.1.2/"))
        assertNull(HttpUrl.parse("javascript:alert(1)"))
    }

    @Test
    fun addsDefaultSchemeWithoutGuessingAHost() {
        assertEquals("http://192.168.1.9:9999/status", HttpUrl.parse("192.168.1.9:9999/status")?.canonical())
    }

    @Test
    fun preferredPortsFallBackWhenEmpty() {
        assertEquals(DEFAULT_PORTS, parsePreferredPorts("not a port, ftp:21"))
        assertEquals(listOf(SchemePort("http", 8080)), parsePreferredPorts("http:8080"))
    }
}
