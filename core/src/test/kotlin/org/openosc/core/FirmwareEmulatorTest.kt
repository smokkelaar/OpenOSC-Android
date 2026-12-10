package org.openosc.core

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.openosc.core.dmm.MeterControl
import org.openosc.core.dmm.MeterFunction
import org.openosc.core.model.FrameKind
import org.openosc.core.scope.EngineState
import org.openosc.core.scope.ScopeEngine
import org.openosc.core.scpi.ScpiSession
import org.openosc.core.scpi.SocketTransport
import java.io.File
import java.net.ServerSocket
import java.net.Socket
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * The app's core against the OpenOSC firmware's own SCPI engine (tools/firmware-emulator): the
 * replies, blocking DMM operations, frame leases, USB re-enumeration and link drops are the
 * firmware's, only the analog world is simulated. Runs when OPENOSC_EMULATOR names the binary
 * (CI builds it from the pinned firmware); skipped otherwise.
 */
class FirmwareEmulatorTest {
    private var process: Process? = null
    private var port = 0
    private var controlPort = 0
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val output = StringBuffer()

    @Before
    fun startEmulator() {
        val path = System.getProperty("openosc.emulator") ?: System.getenv("OPENOSC_EMULATOR")
        assumeTrue("OPENOSC_EMULATOR not set: firmware emulator tests skipped", path != null && File(path).canExecute())
        port = freePort()
        controlPort = freePort()
        val p = ProcessBuilder(path, "--bind", "127.0.0.1", "--port", "$port", "--control-port", "$controlPort", "--reenumerate-ms", "1500")
            .redirectErrorStream(true).start()
        process = p
        Thread { p.inputStream.bufferedReader().forEachLine { output.append(it).append('\n') } }.apply { isDaemon = true }.start()
        val deadline = System.currentTimeMillis() + 5000
        while (System.currentTimeMillis() < deadline) {
            try {
                Socket("127.0.0.1", controlPort).use { it.getInputStream().bufferedReader().readLine() }
                return
            } catch (_: Exception) {
                Thread.sleep(50)
            }
        }
        fail("the emulator did not start: $output")
    }

    @After
    fun stopEmulator() {
        scope.cancel()
        process?.destroy()
        process?.waitFor()
    }

    private fun freePort(): Int = ServerSocket(0).use { it.localPort }

    /** One line to the emulator's control port, its answer back. */
    private fun control(line: String): String = Socket("127.0.0.1", controlPort).use { s ->
        val reader = s.getInputStream().bufferedReader()
        reader.readLine() // greeting
        s.getOutputStream().write("$line\n".toByteArray())
        reader.readLine()
    }

    private suspend fun session() = ScpiSession(SocketTransport.connect("127.0.0.1", port))

    private suspend fun sessionWhenBack(timeoutMs: Long = 6000): ScpiSession {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (true) {
            try {
                val s = session()
                if (s.query("*IDN?", 1000) != null) return s
                s.close()
            } catch (_: Exception) {
            }
            if (System.currentTimeMillis() > deadline) fail("the emulator did not come back: $output")
            delay(100)
        }
    }

    @Test
    fun answersAsTheFirmware() = runBlocking {
        val s = session()
        val idn = s.query("*IDN?")!!
        assertTrue(idn.startsWith("OpenOSC,DS1052,") && idn.endsWith("-emu"), idn)
        // The grouped queries the app polls, field for field as the firmware builds them.
        assertEquals(9, s.query("ACQ:STAT?")!!.split('|').size)
        assertEquals(26, s.query("ACQ:SETT?")!!.split('|').size)
        assertEquals("32768", s.query("ACQ:MDEP?")!!.toDouble().toInt().toString())
        // A level outside the screen is refused as the instrument refuses it.
        s.command("TRIG:EDGE:LEV 30")
        assertEquals(listOf("-222,\"Data out of range\""), s.readErrors())
        s.close()
    }

    private val traffic = java.util.Collections.synchronizedList(ArrayList<String>())

    /** A session whose exchanges are kept, to show what led up to a failure. */
    private suspend fun tracedSession(): ScpiSession = session().also { s ->
        s.traceTraffic = true
        scope.launch { s.log.collect { traffic.add(it); if (traffic.size > 400) traffic.removeAt(0) } }
    }

    private suspend fun <T> expect(what: String, timeoutMs: Long, block: suspend () -> T): T = try {
        withTimeout(timeoutMs) { block() }
    } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
        fail("$what not within $timeoutMs ms. Last traffic:\n" + traffic.takeLast(60).joinToString("\n") + "\nEmulator:\n" + output.takeLast(3000))
    }

    @Test
    fun engineStreamsFramesFromTheFirmwareEngine() = runBlocking {
        val engine = ScopeEngine(tracedSession(), scope)
        engine.start()
        val first = withTimeout(5000) { engine.frame.first { it != null && it.kind == FrameKind.WAVE } }!!
        assertEquals(EngineState.Running, engine.state.value)
        // CH2's 3.3 V pulses clip at the default 0.5 V/div (8-bit codes span about +-5 divisions)...
        assertTrue(first.trace(2)!!.min.maxOrNull()!! in 2.3f..2.45f, "ch2 clipped at ${first.trace(2)!!.min.maxOrNull()}")
        // ...and fit at 1 V/div.
        engine.setChannelScale(2, 1.0)
        withTimeout(5000) { engine.settings.first { it != null && it.channel(2).scale == 1.0 } }
        val f = withTimeout(5000) {
            var fr = engine.frame.value
            while (fr == null || fr.trace(2)!!.min.maxOrNull()!! < 2.6f) { delay(20); fr = engine.frame.value }
            fr
        }
        // CH1: the emulator's 1 V sine; CH2: 0..3.3 V pulses.
        val t1 = f.trace(1)!!
        val t2 = f.trace(2)!!
        assertTrue(t1.min.maxOrNull()!! in 0.9f..1.15f, "ch1 max ${t1.min.maxOrNull()}")
        assertTrue(t1.min.minOrNull()!! in -1.15f..-0.9f, "ch1 min ${t1.min.minOrNull()}")
        assertTrue(t2.min.maxOrNull()!! in 3.1f..3.5f, "ch2 max ${t2.min.maxOrNull()}")
        assertTrue(t1.t0 < 0.0 && t1.tEnd > 0.0, "the trigger lies in the window")
        assertEquals(1e-3, engine.settings.value!!.timeScale, 1e-12)

        engine.stepTimeScale(+1)
        withTimeout(5000) { engine.settings.first { it != null && it.timeScale == 2e-3 } }

        engine.stopAcquisition()
        val rec = expect("the stopped record", 8000) { engine.record.first { it != null } }!!
        assertEquals(32768, rec.trace(1)!!.count)
        assertTrue(engine.status.value!!.stopped)

        engine.run()
        withTimeout(5000) { engine.status.first { it != null && !it.stopped } }
        assertTrue(engine.stats.value.skipped < 5, "skipped ${engine.stats.value.skipped}")
        engine.stop()
    }

    /** SINGLE pressed on the meter while the app shows a stopped record: the new record replaces it. */
    @Test
    fun aSingleCaptureWhileStoppedIsFetched() = runBlocking {
        val engine = ScopeEngine(tracedSession(), scope)
        engine.start()
        expect("a frame", 5000) { engine.frame.first { it != null } }
        engine.stopAcquisition()
        val first = expect("the stopped record", 8000) { engine.record.first { it != null } }!!
        // The capture is over before the next status poll could see it run (the meter's own key).
        engine.command("SING")
        val second = expect("the single capture's record", 5000) { engine.record.first { it != null && it !== first } }!!
        assertTrue(second.seq != first.seq, "a new record: ${first.seq} then ${second.seq}")
        engine.stop()
    }

    /** The Meter screen: the scope stream and the DMM's blocking operations on one link. */
    @Test
    fun meterAndScopeShareTheLink() = runBlocking {
        val session = session()
        val engine = ScopeEngine(session, scope)
        val meter = MeterControl(session, scope)
        engine.start()
        withTimeout(5000) { engine.frame.first { it != null } }
        meter.start()
        val dc = withTimeout(5000) { meter.reading.first { it?.value != null } }!!
        assertEquals(MeterFunction.VDC, dc.function)
        assertEquals(5.012, dc.value!!, 0.01)

        meter.select(MeterFunction.VAC) // Blocks the session up to 8 s on the instrument.
        val ac = withTimeout(12000) { meter.reading.first { it?.function == MeterFunction.VAC && it.value != null } }!!
        assertEquals(230.4, ac.value!!, 1.0)
        // Frames keep coming once the operation is over.
        val before = engine.stats.value.lastFrameMs
        withTimeout(5000) { while (engine.stats.value.lastFrameMs == before) delay(20) }
        assertEquals(EngineState.Running, engine.state.value)
        assertEquals(null, meter.error.value)
        meter.stop()
        engine.stop()
    }

    @Test
    fun aDroppedLinkIsNoticed() = runBlocking {
        val engine = ScopeEngine(session(), scope)
        engine.start()
        withTimeout(5000) { engine.frame.first { it != null } }
        assertEquals("OK", control("DROP 3000"))
        withTimeout(8000) { engine.state.first { it is EngineState.Failed } }
        engine.stop()
        // Back after the drop: a new session finds the instrument as it was.
        val s = sessionWhenBack()
        assertEquals("1e-3", s.query("TIM:SCAL?"))
        s.close()
    }

    @Test
    fun modeChangeReenumeratesUsb() = runBlocking {
        val s = session()
        s.command("SYST:MODE DMM")
        // The scope's port goes away; the DMM profile comes back on the same link.
        val back = run {
            delay(300)
            sessionWhenBack()
        }
        assertNotNull(back)
        assertTrue(back.query("*IDN?")!!.startsWith("OpenOSC,XDM1041,"))
        assertEquals("\"VOLT\"", back.query("FUNC?"))
        back.command("SYST:MODE SCOP")
        delay(300)
        val scopeAgain = sessionWhenBack()
        assertTrue(scopeAgain.query("*IDN?")!!.startsWith("OpenOSC,DS1052,"))
        scopeAgain.close()
    }
}
