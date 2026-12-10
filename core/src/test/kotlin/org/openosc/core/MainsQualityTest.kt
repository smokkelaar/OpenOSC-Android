package org.openosc.core

import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import org.openosc.core.analysis.CheckKind
import org.openosc.core.analysis.Checks
import org.openosc.core.analysis.LogicFamily
import org.openosc.core.analysis.MainsQuality
import org.openosc.core.analysis.Verdict
import kotlin.math.PI
import kotlin.math.sin
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MainsQualityTest {
    private val rnd = Random(4)
    private val n = 16384
    private val dt = 0.4 / n

    /** 400 ms at 8-bit steps of 5 V/div. */
    private fun capture(f: (Double) -> Double): FloatArray {
        val lsb = 5.0 * 3 / 80
        val t0 = rnd.nextDouble()
        return FloatArray(n) { i -> (Math.round((f(t0 + i * dt) + 0.02 * rnd.nextDouble(-1.0, 1.0)) / lsb) * lsb).toFloat() }
    }

    @Test
    fun cleanMains() {
        val r = assertNotNull(MainsQuality.analyze(capture { MainsQuality.demoMains("CLEAN", it) }, dt, 19.17))
        assertEquals(50.02, r.frequency, 0.005)
        assertEquals(230.0, r.rms, 1.5)
        assertEquals(1.414, r.crest, 0.02)
        assertTrue(r.thd < 0.3, "${r.thd}")
        assertEquals(230.0, r.nominalVoltage)
        val c = MainsQuality.check(capture { MainsQuality.demoMains("CLEAN", it) }, dt, 19.17)
        assertEquals(Verdict.GOOD, c.verdict, c.toString())
        assertTrue(c.summary.startsWith("Clean mains"), c.summary)
    }

    @Test
    fun flatToppedAndBad() {
        val flat = MainsQuality.analyze(capture { MainsQuality.demoMains("FLAT", it) }, dt, 19.17)!!
        assertEquals(3.5, flat.harmonics[3], 0.15)
        assertEquals(2.5, flat.harmonics[5], 0.15)
        assertTrue(flat.crest < 1.38, "${flat.crest}")
        val c = MainsQuality.check(capture { MainsQuality.demoMains("FLAT", it) }, dt, 19.17)
        // THD 4.3 %: past half the limit, a warning.
        assertEquals(Verdict.WARN, c.verdict, c.toString())
        assertTrue(c.summary.contains("flat-topped"), c.summary)
        val bad = MainsQuality.check(capture { MainsQuality.demoMains("BAD", it) }, dt, 19.17)
        assertEquals(Verdict.BAD, bad.verdict, bad.toString())
        assertTrue(bad.summary.contains("harmonic 5"), bad.summary)
        assertTrue(bad.summary.contains("frequency"), bad.summary)
    }

    @Test
    fun sixtyHertzAndNoRatio() {
        val r = MainsQuality.analyze(capture { 120.0 / 10 * 1.414 * sin(2 * PI * 59.98 * it) }, dt, 10.0)!!
        assertEquals(60.0, r.nominalFrequency)
        assertEquals(120.0, r.nominalVoltage)
        val c = MainsQuality.check(capture { 12 * 1.414 * sin(2 * PI * 50.0 * it) }, dt, null)
        assertTrue(c.lines.any { it.label == "Secondary" }, c.toString())
        assertNull(MainsQuality.analyze(capture { 1.0 }, dt))
    }

    @Test
    fun ratiosAndSetup() {
        assertEquals(230.0 / 12, MainsQuality.parseRatio("230/12")!!, 1e-9)
        assertEquals(19.2, MainsQuality.parseRatio(" 19.2 ")!!, 1e-9)
        assertNull(MainsQuality.parseRatio(""))
        assertNull(MainsQuality.parseRatio("230/0"))
        val s = Checks.setup(CheckKind.MAINS, 230.0 / 12, LogicFamily.LVCMOS33)
        assertEquals(5.0, s.voltsPerDiv)
        assertTrue(s.ac)
    }
}

class MainsDemoTest {
    @Test
    fun theDemoTransformer() = kotlinx.coroutines.runBlocking {
        val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Default)
        val engine = org.openosc.core.scope.ScopeEngine(org.openosc.core.scpi.ScpiSession(org.openosc.core.demo.DemoInstrument()), scope)
        try {
            engine.start()
            kotlinx.coroutines.withTimeout(5000) { engine.frame.first { it != null } }
            val s = Checks.setup(CheckKind.MAINS, 230.0 / 12, LogicFamily.LVCMOS33)
            engine.setCoupling(1, true)
            engine.setChannelScale(1, s.voltsPerDiv)
            engine.setChannelOffset(1, 0.0)
            engine.setTimeScale(s.secondsPerDiv)
            engine.setTriggerLevel(s.triggerLevel)
            for ((mode, verdict) in listOf("CLEAN" to Verdict.GOOD, "BAD" to Verdict.BAD)) {
                engine.command("DEMO:MAINS $mode")
                kotlinx.coroutines.delay(400)
                val seq = engine.frame.value?.seq ?: 0
                val f = kotlinx.coroutines.withTimeout(8000) { engine.frame.first { it != null && it.seq > seq + 1 && it.kind == org.openosc.core.model.FrameKind.WAVE } }!!
                val t = f.trace(1)!!
                val c = MainsQuality.check(t.min, t.dt, 230.0 / 12)
                assertEquals(verdict, c.verdict, "$mode ${t.count} at ${t.dt}: $c")
            }
        } finally {
            engine.stop()
            scope.cancel()
        }
    }
}
