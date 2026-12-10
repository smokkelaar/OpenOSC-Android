package org.openosc.core

import org.openosc.core.share.LiveServer
import org.openosc.core.share.LiveSnapshot
import org.openosc.core.share.LiveTrace
import java.net.HttpURLConnection
import java.net.Proxy
import java.net.URL
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class LiveServerTest {
    private fun get(url: String): Pair<Int, String> {
        val c = URL(url).openConnection(Proxy.NO_PROXY) as HttpURLConnection
        return try {
            val code = c.responseCode
            code to ((if (code < 400) c.inputStream else c.errorStream)?.readBytes()?.toString(Charsets.UTF_8) ?: "")
        } finally {
            c.disconnect()
        }
    }

    @Test
    fun servesThePageAndDataWithTheKeyOnly() {
        val wave = FloatArray(5000) { kotlin.math.sin(it / 50.0).toFloat() }
        wave[2501] = 3f // a one-sample spike must survive decimation
        val snap = LiveSnapshot("OpenOSC live · test", listOf(LiveTrace("CH1", "#FFD54F", -5e-3, 2e-6, wave, 1.0, 0.0)), 1e-3, -5e-3, "3.300 V  V DC", listOf("CH1  Freq 3.18 kHz"))
        val srv = LiveServer({ snap }, token = "testkey1")
        val port = srv.start(0)
        try {
            assertEquals(403, get("http://127.0.0.1:$port/").first)
            assertEquals(403, get("http://127.0.0.1:$port/data?t=wrong").first)
            val (code, html) = get("http://127.0.0.1:$port${srv.path}")
            assertEquals(200, code)
            assertTrue(html.contains("<canvas") && html.contains("/data?t=testkey1"))
            val (c2, json) = get("http://127.0.0.1:$port/data?t=testkey1")
            assertEquals(200, c2)
            assertTrue(json.startsWith("{\"title\":\"OpenOSC live · test\""), json.take(80))
            assertTrue(json.contains("\"meter\":\"3.300 V  V DC\""))
            val values = Regex("\"v\":\\[([^\\]]*)]").find(json)!!.groupValues[1].split(',')
            assertTrue(values.size <= LiveServer.MAX_POINTS)
            assertTrue(values.any { it.toFloat() == 3f }, "the spike is kept")
            assertEquals(2L, srv.requests)
            // A copy of the page and its data for a look in a real browser (build/live-preview).
            java.io.File("build/live-preview").mkdirs()
            java.io.File("build/live-preview/index.html").writeText(html)
            val sq = FloatArray(4000) { if ((it / 400) % 2 == 0) 3.3f else 0f }
            val demo = LiveSnapshot(
                "OpenOSC live · ZT703S",
                listOf(
                    LiveTrace("CH1", "#FFD54F", -5e-3, 2.5e-6, FloatArray(4000) { kotlin.math.sin(2 * Math.PI * 1000 * (-5e-3 + it * 2.5e-6)).toFloat() }, 0.5, 0.0),
                    LiveTrace("CH2", "#4DD0E1", -5e-3, 2.5e-6, sq, 1.0, -2.0),
                ),
                1e-3, -5e-3, "3.2987 V  V DC",
                listOf("CH1  Freq 1.000 kHz   Vpp 2.000 V   RMS 707.1 mV", "CH2  Freq 1.250 kHz   Vpp 3.300 V   Duty 50.0 %"),
            )
            java.io.File("build/live-preview/data").writeText(LiveServer.json(demo))
        } finally {
            srv.stop()
        }
        assertTrue(!srv.running)
    }
    @Test
    fun openOrOwnKeyKeepsTheAddress() {
        val snap = LiveSnapshot("OpenOSC live · test", emptyList(), null, null, null, emptyList())
        // No key: the plain address, and the page asks for its data without one.
        val open = LiveServer({ snap }, token = LiveServer.keyFor(org.openosc.core.share.LiveAccess.OPEN, "ignored"))
        val port = open.start(0)
        try {
            assertEquals("/", open.path)
            val (code, html) = get("http://127.0.0.1:$port/")
            assertEquals(200, code)
            assertTrue(html.contains("fetch('/data',"), "the page fetches /data without a key")
            assertEquals(200, get("http://127.0.0.1:$port/data").first)
        } finally {
            open.stop()
        }
        // The user's own key: the same address every start.
        val fixed = LiveServer.keyFor(org.openosc.core.share.LiveAccess.FIXED, "bench-42")
        assertEquals("bench-42", fixed)
        val srv = LiveServer({ snap }, token = fixed)
        val p2 = srv.start(0)
        try {
            assertEquals("/?t=bench-42", srv.path)
            assertEquals(403, get("http://127.0.0.1:$p2/data").first)
            assertEquals(200, get("http://127.0.0.1:$p2/data?t=bench-42").first)
            assertTrue(get("http://127.0.0.1:$p2/?t=bench-42").second.contains("fetch('/data?t=bench-42',"))
        } finally {
            srv.stop()
        }
        // A key that cannot go into an address as it is, or is too short, is replaced by a random one.
        for (bad in listOf("ab", "with space", "naïve", "a&b=c", "x".repeat(33))) {
            assertTrue(!LiveServer.validKey(bad), bad)
            val k = LiveServer.keyFor(org.openosc.core.share.LiveAccess.FIXED, bad)!!
            assertTrue(k != bad && LiveServer.validKey(k), k)
        }
        assertTrue(LiveServer.keyFor(org.openosc.core.share.LiveAccess.RANDOM, "bench-42") != "bench-42")
    }
}
