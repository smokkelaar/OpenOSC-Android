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
 * Starts the firmware emulator (tools/firmware-emulator) for each test, on free ports and with an
 * empty folder as the meter's files, and gives the tests sessions to it. The binary comes from the
 * environment variable [variable] (or the system property [property]); without it the tests are
 * skipped.
 */
abstract class EmulatorHarness(private val variable: String, private val property: String) {
    private var process: Process? = null
    private var port = 0
    private var controlPort = 0
    protected lateinit var storage: File // The meter's /openosc for MMEM (empty at the start of each test).
    protected val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    protected val output = StringBuffer()

    /** More emulator options for a test class (for example `--envelope-stall-ms 1055`, the real meter's WAV:ENV? hold). */
    protected open val emulatorArgs: List<String> = emptyList()

    @Before
    fun startEmulator() {
        val path = System.getProperty(property) ?: System.getenv(variable)
        assumeTrue("$variable not set: firmware emulator tests skipped", path != null && File(path).canExecute())
        port = freePort()
        controlPort = freePort()
        storage = java.nio.file.Files.createTempDirectory("openosc-card").toFile()
        val p = ProcessBuilder(
            path, "--bind", "127.0.0.1", "--port", "$port", "--control-port", "$controlPort", "--reenumerate-ms", "1500",
            "--storage", storage.path, *emulatorArgs.toTypedArray(),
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
    protected fun control(line: String): String = Socket("127.0.0.1", controlPort).use { s ->
        val reader = s.getInputStream().bufferedReader()
        reader.readLine() // greeting
        s.getOutputStream().write("$line\n".toByteArray())
        reader.readLine()
    }

    protected suspend fun session() = ScpiSession(SocketTransport.connect("127.0.0.1", port))

    protected suspend fun sessionWhenBack(timeoutMs: Long = 6000): ScpiSession {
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

    protected val traffic = java.util.Collections.synchronizedList(ArrayList<String>())

    /** A session whose exchanges are kept, to show what led up to a failure. */
    protected suspend fun tracedSession(): ScpiSession = session().also { s ->
        s.traceTraffic = true
        scope.launch { s.log.collect { traffic.add(it); if (traffic.size > 400) traffic.removeAt(0) } }
    }

    protected suspend fun <T> expect(what: String, timeoutMs: Long, block: suspend () -> T): T = try {
        withTimeout(timeoutMs) { block() }
    } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
        fail("$what not within $timeoutMs ms. Last traffic:\n" + traffic.takeLast(60).joinToString("\n") + "\nEmulator:\n" + output.takeLast(3000))
    }

    /** Collects the instrument errors the session's checked commands meet. */
    protected fun errorsOf(s: ScpiSession): MutableList<String> {
        val out = java.util.Collections.synchronizedList(ArrayList<String>())
        scope.launch { s.errors.collect { out += it } }
        return out
    }
}
