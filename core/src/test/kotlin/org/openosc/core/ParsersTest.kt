package org.openosc.core

import org.openosc.core.model.FrameKind
import org.openosc.core.proto.Parsers
import org.openosc.core.scope.Ladders
import org.openosc.core.scope.Units
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ParsersTest {
    @Test
    fun frameBlock() {
        // yinc 0.0375 V (1 V/div), yorg 0, yref 128: code 128 = 0 V, code 155 = 1.0125 V.
        val head = "42,2\nCHAN1,0,0,4,1,1.0E-6,-2.0E-6,0,0.0375,0,128\nCHAN2,0,1,2,1,2.0E-6,-2.0E-6,0,0.0375,-53.333,128\n"
        val payload = byteArrayOf(128.toByte(), 155.toByte(), 101, 128.toByte()) + byteArrayOf(75, 81, 80, 90)
        val f = Parsers.parseFrameBlock(head.toByteArray() + payload, FrameKind.WAVE)
        assertNotNull(f)
        assertEquals(42L, f.seq)
        assertEquals(2, f.traces.size)
        val t1 = f.trace(1)!!
        assertEquals(4, t1.count)
        assertEquals(0f, t1.min[0], 1e-6f)
        assertEquals(1.0125f, t1.min[1], 1e-4f)
        assertEquals(-2e-6, t1.t0, 1e-12)
        val t2 = f.trace(2)!!
        assertTrue(t2.isPeak)
        assertEquals(2, t2.count)
        // (75 + 53.333 - 128) * 0.0375 = 0.0125
        assertEquals(0.0125f, t2.min[0], 1e-3f)
        assertEquals(2.0, t2.pre.voltsPerDiv / 1.0, 1.0)
    }

    @Test
    fun shortBlockIsRejected() {
        val head = "1,1\nCHAN1,0,0,10,1,1.0E-6,0,0,0.0375,0,128\n"
        assertNull(Parsers.parseFrameBlock(head.toByteArray() + ByteArray(5)))
    }

    @Test
    fun settingsAndStatus() {
        val line = "5.000000E-04|0.000000E+00|CHAN1|POS|1.000000E-01|0|5.000000E+01|16384|1|0|" +
            "1|DC|1.000000E+00|1.000000E+00|0.000000E+00|0|AC|1.000000E+01|5.000000E+00|-2.000000E+00|EDGE|ANY|NAN|NAN|NAN|NAN"
        val s = Parsers.parseSettings(line)
        assertNotNull(s)
        assertEquals(5e-4, s.timeScale, 1e-12)
        assertEquals(1, s.triggerSource)
        assertTrue(s.triggerRising)
        assertEquals(0.1, s.triggerLevel!!, 1e-9)
        assertEquals(16384, s.memoryDepth)
        assertTrue(s.channel(1).enabled)
        assertTrue(!s.channel(2).enabled)
        assertTrue(s.channel(2).acCoupled)
        assertEquals(10.0, s.channel(2).probe, 1e-9)
        assertNull(s.triggerTimeLow)

        val st = Parsers.parseStatus("TD|NORM|2.500000E+08|1,0|0,5,0,0|1.000000E+03|NAN|CLEAN,3|0")
        assertNotNull(st)
        assertEquals("TD", st.triggerState)
        assertEquals(org.openosc.core.model.Sweep.NORMAL, st.sweep)
        assertTrue(st.interleaveActive)
        assertEquals(1000.0, st.counterHz[0]!!, 1e-9)
        assertNull(st.counterHz[1])
        assertEquals("CLEAN", st.counterQuality)
    }

    @Test
    fun capabilities() {
        val i = Parsers.parseDeviceInfo("OpenOSC,ZT703S,ABC,0.30.1", "MODEL=ZT703S,FW=0.30.1,CHAN=2,REC=65536,PAR=1,DATA=WAVE;ENV;MEAS;SPEC,CAL=ZERO;GAIN;INT,FOO=1")
        assertEquals("ZT703S", i.model)
        assertEquals(65536, i.maxRecord)
        assertTrue(i.parallel && i.hasEnvelope && i.hasSpectrum && i.hasMeasure)
        assertEquals(setOf("ZERO", "GAIN", "INT"), i.calibrations)
    }

    @Test
    fun measurements() {
        val m = Parsers.parseMeasurements("1.000E+03,2.0,0.707,1.0E-03,0,-1,1,0.707,50,10,NAN,999.9,2,1,-1,0,EDGE")
        assertNotNull(m)
        assertEquals(1000.0, m.frequency!!, 1e-9)
        assertEquals("EDGE", m.frequencySource)
    }

    @Test
    fun ladders() {
        assertEquals(1e-3, Ladders.nearest(0.0011), 1e-12)
        assertEquals(2e-3, Ladders.step(1e-3, 1, Ladders.TIME_MIN, Ladders.TIME_MAX), 1e-12)
        assertEquals(5e-3, Ladders.step(2e-3, 1, Ladders.TIME_MIN, Ladders.TIME_MAX), 1e-12)
        assertEquals(1e-2, Ladders.step(5e-3, 1, Ladders.TIME_MIN, Ladders.TIME_MAX), 1e-12)
        assertEquals(5e-4, Ladders.step(1e-3, -1, Ladders.TIME_MIN, Ladders.TIME_MAX), 1e-12)
        assertEquals(1e-3, Ladders.step(2e-3, -1, Ladders.TIME_MIN, Ladders.TIME_MAX), 1e-12)
        assertEquals(20.0, Ladders.step(20.0, 1, Ladders.TIME_MIN, Ladders.TIME_MAX), 1e-12)
        assertEquals("1.25 kHz", Units.format(1250.0, "Hz"))
        assertEquals("500 µs", Units.format(5e-4, "s"))
        assertEquals("-20.0 mV", Units.format(-0.02, "V"))
        assertEquals("--", Units.format(null, "V"))
    }
}
