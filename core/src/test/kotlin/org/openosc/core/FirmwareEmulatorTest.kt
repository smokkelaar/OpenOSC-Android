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
    private lateinit var storage: File // The meter's /openosc for MMEM (empty at the start of each test).
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val output = StringBuffer()

    @Before
    fun startEmulator() {
        val path = System.getProperty("openosc.emulator") ?: System.getenv("OPENOSC_EMULATOR")
        assumeTrue("OPENOSC_EMULATOR not set: firmware emulator tests skipped", path != null && File(path).canExecute())
        port = freePort()
        controlPort = freePort()
        storage = java.nio.file.Files.createTempDirectory("openosc-card").toFile()
        val p = ProcessBuilder(
            path, "--bind", "127.0.0.1", "--port", "$port", "--control-port", "$controlPort", "--reenumerate-ms", "1500",
            "--storage", storage.path,
        )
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
        if (::storage.isInitialized) storage.deleteRecursively()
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

    /** Collects the instrument errors the session's checked commands meet. */
    private fun errorsOf(s: ScpiSession): MutableList<String> {
        val out = java.util.Collections.synchronizedList(ArrayList<String>())
        scope.launch { s.errors.collect { out += it } }
        return out
    }

    /**
     * Every scope control the app has, as the app sends it, is taken by the firmware's engine:
     * no -222 for a V/div the meter lacks, no -224 for a word it does not know.
     */
    @Test
    fun everyScopeControlIsTakenByTheFirmware() = runBlocking {
        val s = tracedSession()
        val errors = errorsOf(s)
        val engine = ScopeEngine(s, scope)
        engine.start()
        expect("a frame", 5000) { engine.frame.first { it != null } }
        suspend fun step(block: () -> Unit) {
            block()
            delay(60) // One at a time: a burst of the same setting collapses to its newest value.
        }
        suspend fun settled(what: String, check: (org.openosc.core.model.ScopeSettings) -> Boolean) =
            expect(what, 5000) { engine.settings.first { it != null && check(it) } }

        // The vertical ranges: the meter's table at x1 and x10, and steps past both ends.
        for (probe in listOf(1.0, 10.0)) {
            step { engine.setProbe(1, probe) }
            settled("probe x$probe") { it.channel(1).probe == probe }
            for (v in org.openosc.core.scope.Ladders.voltRanges(probe)) {
                step { engine.setChannelScale(1, v) }
                settled("CH1 at $v V/div") { kotlin.math.abs(it.channel(1).scale / v - 1) < 1e-6 }
            }
            repeat(12) { step { engine.stepChannelScale(1, -1) } }
            repeat(12) { step { engine.stepChannelScale(1, +1) } }
        }
        step { engine.setProbe(1, 1.0) }
        step { engine.setChannelScale(1, 0.01) } // Below the table: its first step.
        settled("CH1 at 20 mV/div") { it.channel(1).scale == 0.02 }
        step { engine.setChannelScale(1, 0.5) }
        step { engine.setChannelOffset(1, 1.0) }
        step { engine.setChannelOffset(1, -9.0) } // Held at four divisions.
        step { engine.setChannelOffset(1, 0.0) }
        step { engine.setCoupling(1, true) }
        step { engine.setCoupling(1, false) }
        step { engine.setChannelEnabled(2, false) }
        step { engine.setChannelEnabled(2, true) }

        // Time base and trigger.
        for (t in listOf(10e-9, 1e-6, 1e-3, 0.1)) step { engine.setTimeScale(t) }
        repeat(3) { step { engine.stepTimeScale(-1) } }
        step { engine.setTimeScale(1e-3) }
        step { engine.setTriggerPosition(12.5) }
        step { engine.setTriggerPosition(50.0) }
        step { engine.setTriggerSource(2) }
        step { engine.setTriggerSource(1) }
        step { engine.setTriggerSlope(false) }
        step { engine.setTriggerSlope(true) }
        step { engine.setTriggerLevel(0.25) }
        step { engine.setNoiseReject(false) }
        step { engine.setNoiseReject(true) }
        for (mode in listOf("PULS", "RUNT", "SLOP")) {
            step { engine.setTriggerMode(mode) }
            for (w in listOf("ANY", "LESS", "GRE", "INS", "OUTS")) step { engine.setTriggerWhen(w) }
            step { engine.setTriggerTimeLow(10e-6) }
            step { engine.setTriggerTimeHigh(100e-6) }
            step { engine.setTriggerLevelLow(-0.2) }
            step { engine.setTriggerLevelHigh(0.5) }
            step { engine.setTriggerPolarity(false) }
            step { engine.setTriggerPolarity(true) }
        }
        step { engine.setTriggerMode("VID") }
        for (c in listOf("TRIG:VID:STAN NTSC", "TRIG:VID:STAN PAL", "TRIG:VID:SYNC ODD", "TRIG:VID:SYNC EVEN", "TRIG:VID:SYNC ALIN",
            "TRIG:VID:SYNC LINE", "TRIG:VID:LINE 23", "TRIG:VID:SYNC FIEL")) step { engine.command(c) }
        step { engine.setTriggerMode("EDGE") }
        for (sw in listOf(org.openosc.core.model.Sweep.NORMAL, org.openosc.core.model.Sweep.AUTO)) step { engine.setSweep(sw) }
        step { engine.setRoll(false) }
        step { engine.setRoll(true) }
        step { engine.setMemoryDepth(2048) }
        step { engine.setMemoryDepth(32768) }

        // Acquisition keys. Force only while armed: a held record has nothing to force.
        step { engine.single() }
        delay(300)
        step { engine.forceTrigger() }
        step { engine.stopAcquisition() }
        expect("stopped", 5000) { engine.status.first { it != null && it.stopped } }
        step { engine.forceTrigger() }
        step { engine.run() }
        step { engine.autoSetup() }
        delay(2000) // AutoSetup holds the scope for about 1.5 s.
        step { engine.setTriggerLevel(0.0) }
        delay(500)
        assertEquals(emptyList(), errors.toList(), "refused:\n" + errors.joinToString("\n") + "\n" + traffic.takeLast(40).joinToString("\n"))
        engine.stop()
    }

    /** The ZT703S generator: DAC level presets (no volts), and a refused setting says so and stays. */
    @Test
    fun generatorFollowsTheInstrument() = runBlocking {
        val s = tracedSession()
        val errors = errorsOf(s)
        val g = org.openosc.core.gen.GeneratorControl(s, scope)
        g.refresh()
        expect("the generator's model", 5000) { g.hasAmplitude.first { it != null } }
        assertEquals(false, g.hasAmplitude.value)
        val st = expect("the generator state", 5000) { g.state.first { it.level != null } }
        assertEquals("DED", st.level)
        assertEquals(null, st.amplitude)

        g.setLevelProfile("LOW")
        expect("the Low preset", 5000) { g.state.first { it.level == "LOW" } }
        g.setFrequency(10e6) // Beyond the DAC's sine.
        val refused = expect("the refusal", 5000) { g.message.first { it != null } }!!
        assertTrue(refused.contains("-222"), refused)
        expect("the frequency read back", 5000) { g.state.first { it.frequency == 1000.0 } }
        g.setShape(org.openosc.core.gen.GenShape.SQUARE)
        g.setDuty(25.0)
        expect("the refusal replaced", 5000) { g.message.first { it == null } }
        expect("a 25 % square", 5000) { g.state.first { it.shape == org.openosc.core.gen.GenShape.SQUARE && it.duty == 25.0 } }
        g.setOutput(true)
        expect("the output on", 5000) { g.state.first { it.output } }
        assertEquals(emptyList(), errors.toList())
    }

    /** The meter's files: listed in pages, read as blocks (a .GZ unpacked) and deleted. */
    @Test
    fun filesOnTheMetersCard() = runBlocking {
        val logs = File(storage, "LOGS").apply { mkdirs() }
        val captures = File(storage, "CAPTURES").apply { mkdirs() }
        val csv = (0 until 400).joinToString("\n", postfix = "\n") { "$it,${5.0 + it * 1e-4},V" }.toByteArray()
        File(logs, "DMM00001.CSV").writeBytes(csv)
        File(logs, "DMM00002.TMP").writeBytes(csv) // Still being written: not listed.
        java.util.zip.GZIPOutputStream(File(captures, "CAP00001.CSV.GZ").outputStream()).use { it.write(csv) }
        for (i in 1..30) File(captures, "CAP%05d.CSV".format(i + 1)).writeText("t,v\n$i,1\n")
        val files = org.openosc.core.files.FileStore(session())

        val log = files.list("LOGS")
        assertEquals(listOf("DMM00001.CSV"), log.map { it.name })
        assertEquals(csv.size.toLong(), log.single().size)
        assertTrue(files.download(log.single())!!.contentEquals(csv))
        // More names than one reply holds: the app pages through them.
        val caps = files.list("CAPTURES")
        assertEquals(31, caps.size)
        val gz = caps.single { it.gzip }
        assertTrue(files.download(gz)!!.contentEquals(csv))
        assertEquals(null, files.delete(log.single()))
        assertEquals(emptyList(), files.list("LOGS"))
        assertTrue(files.delete(log.single())!!.startsWith("-256"), "a second delete finds nothing")
        assertEquals(emptyList(), files.list("DECODE"))
    }

    /** DISP:DATA? gives the firmware's 320 x 240 BMP; a settings backup reads and writes back. */
    @Test
    fun screenshotAndSettingsBackup() = runBlocking {
        val s = session()
        val bmp = org.openosc.core.device.Screenshot.capture(s)!!
        assertEquals(66 + 320 * 240 * 2, bmp.size)
        assertEquals("BM", String(bmp, 0, 2, Charsets.ISO_8859_1))

        val backup = org.openosc.core.device.SettingsBackup
        val values = backup.read(s)
        assertEquals("65", values["display.brightness"])
        assertTrue(values.size >= 30, "settings: ${values.keys}")
        val changed = LinkedHashMap(values).apply { put("display.brightness", "40") }
        val refused = backup.write(s, changed)
        // Remote keeps the run mode (SYST:CORE); everything else is taken back as it was read.
        assertTrue(refused.all { it.startsWith("scope.run_mode:") }, "refused: $refused")
        assertEquals("40", s.query("SYST:SET? \"display.brightness\""))
        s.close()
    }

    /** Temperature is chosen at the meter (the firmware refuses it by remote); the thermocouple type is not. */
    @Test
    fun temperatureIsLeftToTheMeter() = runBlocking {
        val s = tracedSession()
        val meter = MeterControl(s, scope)
        meter.start()
        expect("a reading", 5000) { meter.reading.first { it?.value != null } }
        meter.select(MeterFunction.TEMP)
        assertTrue(meter.error.value!!.contains("meter's own function key"), meter.error.value)
        assertTrue(traffic.none { it.contains("CONF:TEMP") }, "nothing sent")
        meter.setThermocouple("J")
        expect("type J on the meter", 5000) { while (s.query("SYST:DMM:TEMP:TYPE?") != "J") delay(100) }
        assertTrue(meter.error.value?.startsWith("Thermocouple") != true, "${meter.error.value}")
        meter.stop()
    }
}
