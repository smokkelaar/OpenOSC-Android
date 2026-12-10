package org.openosc.core

import kotlinx.coroutines.runBlocking
import org.openosc.core.bode.BodeAnalysis
import org.openosc.core.bode.BodeParser
import org.openosc.core.bode.FilterKind
import org.openosc.core.demo.DemoInstrument
import org.openosc.core.device.Screenshot
import org.openosc.core.device.SettingsBackup
import org.openosc.core.files.FileStore
import org.openosc.core.proto.Lists
import org.openosc.core.scpi.ScpiSession
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ToolsDemoTest {
    @Test
    fun listParsersKeepQuotedCommas() {
        assertEquals(listOf("a", "b,c", "d\"e"), Lists.splitCsv("a,\"b,c\",\"d\"\"e\""))
        val p = assertNotNull(Lists.catalogPage("5,2,\"SCR00001.PNG\",1234,\"SCR00002.PNG\",99"))
        assertEquals(5, p.total)
        assertEquals(listOf("SCR00001.PNG" to 1234L, "SCR00002.PNG" to 99L), p.items)
        assertEquals(2 to "Medium", Lists.choice("2,\"Medium\""))
        assertEquals(listOf("x", "y"), Lists.namesPage("7,2,\"x\",\"y\"")!!.items)
    }

    @Test
    fun bodeSweepOfTheDemoFilter() = runBlocking<Unit> {
        var now = 0L
        val demo = DemoInstrument(clock = { now })
        val s = ScpiSession(demo)
        s.command("BODE:CONT DENSITY,3") // 40 points per decade
        s.command("BODE:ACT RUN")
        assertEquals("RUN", BodeParser.status(s.query("BODE:STAT?"))!!.state)
        now += 60_000L * 1_000_000L // a minute later
        val st = assertNotNull(BodeParser.status(s.query("BODE:STAT?")))
        assertEquals("DONE", st.state)
        assertEquals(st.points, st.measured)
        val d = assertNotNull(BodeParser.data(s.queryBlock("BODE:DATA?", 2000)))
        assertEquals(st.points, d.points.size)
        val sum = assertNotNull(BodeAnalysis.analyze(d.points))
        assertEquals(FilterKind.LOW_PASS, sum.kind)
        assertEquals(1000.0, sum.highCornerHz!!, 30.0)
        assertEquals(-40.0, sum.slopeDbPerDecade!!, 3.0)
        assertEquals(2, sum.order)
        assertTrue(BodeAnalysis.toCsv(d.points).startsWith("frequency_Hz,gain_dB"))
    }

    @Test
    fun firstOrderHighPassAnalysis() {
        val pts = (0..60).map { i ->
            val f = 10.0 * Math.pow(10.0, i / 20.0)
            val x = f / 500.0
            val g = 20 * kotlin.math.log10(x / kotlin.math.sqrt(1 + x * x))
            org.openosc.core.bode.BodePoint(f, g, Math.toDegrees(kotlin.math.atan2(1.0, x)), 0)
        }
        val sum = assertNotNull(BodeAnalysis.analyze(pts))
        assertEquals(FilterKind.HIGH_PASS, sum.kind)
        assertEquals(500.0, sum.lowCornerHz!!, 10.0)
        assertEquals(1, sum.order)
        assertEquals(1 / (2 * Math.PI * 500.0), sum.timeConstant!!, 1e-5)
    }

    @Test
    fun filesListDownloadAndDelete() = runBlocking<Unit> {
        val s = ScpiSession(DemoInstrument())
        val store = FileStore(s)
        val caps = store.list("CAPTURES")
        assertEquals(2, caps.size) // paged two at a time by the demo
        val f = caps.first()
        assertTrue(f.gzip)
        val csv = String(assertNotNull(store.download(f)))
        assertTrue(csv.startsWith("time_s,ch1_V,ch2_V"))
        val shot = assertNotNull(store.download(store.list("SCREENSHOTS").first()))
        assertEquals('B'.code.toByte(), shot[0])
        assertNull(store.delete(f))
        assertEquals(1, store.list("CAPTURES").size)
        assertNotNull(store.delete(f)) // already gone
    }

    @Test
    fun screenshotIsABmp() = runBlocking<Unit> {
        val bmp = assertNotNull(Screenshot.capture(ScpiSession(DemoInstrument())))
        assertEquals("BM", String(bmp, 0, 2, Charsets.ISO_8859_1))
        assertEquals(54 + 320 * 240 * 3, bmp.size)
    }

    @Test
    fun settingsBackupRoundTrip() = runBlocking<Unit> {
        val s = ScpiSession(DemoInstrument())
        val values = SettingsBackup.read(s)
        assertEquals("65", values["display.brightness"])
        assertEquals("\"English\"", values["display.language"])
        val json = SettingsBackup.toJson(values, "OpenOSC demo", "2026-12-09T22:00:00")
        val back = SettingsBackup.fromJson(json)
        assertEquals(values, LinkedHashMap(back))
        // Change on the instrument, then restore.
        assertTrue(s.commandResult("SYST:SET \"display.brightness\",20").isEmpty())
        assertTrue(s.commandResult("SYST:SET \"display.swap_channels\",ON").isEmpty())
        assertEquals("20", s.query("SYST:SET? \"display.brightness\""))
        val failed = SettingsBackup.write(s, back + ("no.such.path" to "1"))
        assertEquals(1, failed.size)
        assertTrue(failed[0].startsWith("no.such.path"))
        assertEquals("65", s.query("SYST:SET? \"display.brightness\""))
        assertEquals("false", s.query("SYST:SET? \"display.swap_channels\""))
        assertEquals("ON", SettingsBackup.scpiValue("true"))
        assertEquals("\"a\"\"b\"", SettingsBackup.scpiValue("\"a\\\"b\""))
    }

    @Test
    fun qualifiedTriggerSettingsRoundTrip() = runBlocking<Unit> {
        val s = ScpiSession(DemoInstrument())
        s.commands(listOf("TRIG:MODE PULS", "TRIG:WHEN LESS", "TRIG:TIME:UPP 50us", "TRIG:LEV:HIGH 3.0"))
        val set = assertNotNull(org.openosc.core.proto.Parsers.parseSettings(s.query("ACQ:SETT?")!!))
        assertEquals("PULS", set.triggerMode)
        assertEquals("LESS", set.triggerWhen)
        assertEquals(50e-6, set.triggerTimeHigh!!, 1e-12)
        assertEquals(3.0, set.triggerLevelHigh!!, 1e-9)
        s.command("TRIG:MODE BOGUS")
        assertEquals(1, s.readErrors().size)
    }

    @Test
    fun arbitraryWaveformUpload() = runBlocking<Unit> {
        val s = ScpiSession(DemoInstrument())
        // A table whose bytes include LF (10) and '#' must survive the line parser.
        val codes = IntArray(256) { (it * 16 + 10).coerceAtMost(4095) }
        assertTrue(s.commandBlock("SOUR:ARB:DATA", org.openosc.core.gen.Arb.payload(codes)).isEmpty())
        assertEquals("256", s.query("SOUR:ARB:POIN?"))
        val back = assertNotNull(s.queryBlock("SOUR:ARB:DATA?", 2000))
        assertEquals(512, back.size)
        assertEquals(10, back[0].toInt())
        assertTrue(s.query("*IDN?")!!.startsWith("OpenOSC")) // the link is still in step
        val bad = s.commandBlock("SOUR:ARB:DATA", org.openosc.core.gen.Arb.payload(IntArray(4) { 5000 }))
        assertEquals(1, bad.size)
        assertTrue(bad[0].startsWith("-222"))
    }

    @Test
    fun arbShapesAndCapture() {
        val sh = org.openosc.core.gen.Arb.shape(org.openosc.core.gen.ArbShape.HEARTBEAT, 1024)
        val codes = org.openosc.core.gen.Arb.toCodes(sh)
        assertEquals(0, codes.min())
        assertEquals(4095, codes.max())
        val dt = 1e-5
        val wave = FloatArray(1000) { kotlin.math.sin(2 * Math.PI * it * dt * 1000).toFloat() } // 1 kHz, 100 samples a period
        val period = org.openosc.core.gen.Arb.onePeriod(wave, dt, 1e-3)
        assertEquals(100, period.size)
        assertEquals(255, org.openosc.core.gen.Arb.resample(period, 255).size)
    }
}
