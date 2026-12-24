package org.openosc.core

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.openosc.core.analysis.FrameProcessor
import org.openosc.core.analysis.ProcessingOptions
import org.openosc.core.demo.DemoInstrument
import org.openosc.core.model.FrameKind
import org.openosc.core.proto.Parsers
import org.openosc.core.scope.ScopeEngine
import org.openosc.core.scpi.ScpiSession
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class HdMeanTest {
    @Test
    fun `the mean has its own scale and finer steps`() {
        // 0.0375 V per code. Bucket 1: codes -2..3 with mean 0.5; bucket 2: -128..-127 with mean -127.75.
        val head = "7,1\nCHAN1,0,2,2,1,1.0E-6,0,0,0.0375,0,128\n"
        fun mean(code: Double) = (code * 256).toInt().let { byteArrayOf(it.toByte(), (it shr 8).toByte()) }
        val payload = byteArrayOf(126, 131.toByte()) + mean(0.5) + byteArrayOf(0, 1) + mean(-127.75)
        val t = assertNotNull(Parsers.parseFrameBlock(head.toByteArray() + payload, FrameKind.WAVE)).trace(1)!!
        assertEquals(-0.075f, t.min[0], 1e-5f)
        assertEquals(0.1125f, t.max!![0], 1e-5f)
        assertEquals(0.01875f, t.mean!![0], 1e-5f)
        assertEquals(-127.75f * 0.0375f, t.mean!![1], 1e-4f)
        assertNull(Parsers.parseFrameBlock(head.toByteArray() + payload.copyOf(7)))
    }

    @Test
    fun `switching to the means while running gives one line, and back the band`() = runBlocking<Unit> {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val engine = ScopeEngine(ScpiSession(DemoInstrument()), scope)
            engine.pointsCap = 256
            engine.start()
            val processor = FrameProcessor()
            val averaged = ProcessingOptions(averaging = 4)
            suspend fun next(mean: Boolean) = withTimeout(10_000) {
                engine.frame.first { f -> f != null && f.kind == FrameKind.WAVE && f.traces.all { it.isPeak && (it.mean != null) == mean } }!!
            }
            assertNotNull(processor.process(next(false), averaged).traces[1]!!.max)
            assertTrue(engine.hdAvailable.value)
            engine.hd = true
            val f = next(true)
            for (t in f.traces) for (i in 0 until t.count) assertTrue(t.mean!![i] in t.min[i]..t.max!![i], "bucket $i")
            assertNull(processor.process(f, averaged).traces[1]!!.max)
            engine.hd = false
            assertNotNull(processor.process(next(false), averaged).traces[1]!!.max)
        } finally {
            scope.cancel()
        }
    }
}
