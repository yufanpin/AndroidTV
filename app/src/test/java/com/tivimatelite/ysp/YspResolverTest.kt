package com.tivimatelite.ysp

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream

class YspResolverTest {

    @Test
    fun `extractPid parses webview yangshipin URL`() {
        val url = "webview://https://yangshipin.cn/tv/home?pid=600001859"
        assertEquals("600001859", YspResolver.extractPid(url))
    }

    @Test
    fun `extractPid parses ysp scheme with pid`() {
        assertEquals("600001814", YspResolver.extractPid("ysp://600001814"))
    }

    @Test
    fun `extractPid resolves slug to pid`() {
        assertEquals("600001859", YspResolver.extractPid("ysp://cctv1"))
        assertEquals("600002309", YspResolver.extractPid("ysp://bjws"))
    }

    @Test
    fun `extractPid returns null for non ysp url`() {
        assertNull(YspResolver.extractPid("http://example.com/live.m3u8"))
    }

    @Test
    fun `isYspUrl recognizes all supported schemes`() {
        assertTrue(YspResolver.isYspUrl("ysp://600001859"))
        assertTrue(YspResolver.isYspUrl("yspweb://600001859"))
        assertTrue(YspResolver.isYspUrl("cctv://600001859"))
        assertTrue(YspResolver.isYspUrl("webview://https://yangshipin.cn/tv/home?pid=600001859"))
    }

    @Test
    fun `isYspUrl rejects plain http and non yangshipin webview`() {
        assertFalse(YspResolver.isYspUrl("http://example.com/live.m3u8"))
        assertFalse(YspResolver.isYspUrl("webview://https://other.com/?pid=123"))
    }

    @Test
    fun `channel table covers all CCTV and major satellites`() {
        assertTrue("channel table too small", YspChannels.all().size >= 55)
        assertNotNull(YspChannels.findByPid("600001859"))
        assertEquals("CCTV-1", YspChannels.findByPid("600001859")?.name)
        assertEquals("CCTV-4", YspChannels.findByPid("600001814")?.name)
        assertNull(YspChannels.findByPid("000000000"))
    }

    @Test
    fun `buildRequestUrl contains signed parameters`() {
        val ch = YspChannels.findByPid("600001859")!!
        val url = YspResolver.buildRequestUrlForTest(ch)
        assertTrue(url.startsWith("https://bkliveinfo.ysp.cctv.cn/"))
        for (key in listOf("cnlid=2024078201", "livepid=600001859", "cKey=--01", "guid=", "fntick=", "flowid=", "spvcode=")) {
            assertTrue("missing $key in $url", url.contains(key))
        }
    }
}
