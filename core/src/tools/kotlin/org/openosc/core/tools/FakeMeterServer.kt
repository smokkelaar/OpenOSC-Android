package org.openosc.core.tools

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.openosc.core.demo.DemoInstrument
import java.io.File
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * A pretend ZT703S on the network: serves the [DemoInstrument] on a TCP port the way the
 * Wireless Module serves the meter's SCPI on 5025, so the real app (on a phone or in the
 * Android emulator, which reaches the PC as 10.0.2.2) can be tested end to end without
 * hardware. It logs every command the app sends, with the time since connect, and can act
 * out a meter that restarts, to see how the app copes.
 *
 *   ./gradlew -p core fakeMeter --args="--port 5025 --reboot-on SYST:PAR\s+ON --down 3"
 *
 * Options:
 *   --port N          TCP port (default 5025)
 *   --reboot-on REGEX simulate a restart when a command matches (case-insensitive)
 *   --reboot-after S  simulate a restart S seconds after each connect
 *   --down S          how long the "restarting" meter refuses connections (default 3)
 *   --latency MS      delay before each reply chunk (default 0)
 *   --bind ADDR       address to listen on (default 127.0.0.1; 0.0.0.0 for a real phone)
 *   --log FILE        also append the log to FILE
 */
private val HOT = setOf("WAV:SNAP", "WAV:FRAM?", "ACQ:STAT?", "ACQ:SETT?", "WAV:ENV?", "DMM:MEAS?", "DMM:FUNC?", "*OPC?", "SYST:ERR?", "*CLS")
private val TS = DateTimeFormatter.ofPattern("HH:mm:ss.SSS")
private var logFile: File? = null

private fun log(msg: String) {
    val line = "${LocalTime.now().format(TS)}  $msg"
    println(line)
    logFile?.appendText(line + "\n")
}

private class Options(args: Array<String>) {
    var port = 5025
    var rebootOn: Regex? = null
    var rebootAfter: Double? = null
    var down = 3.0
    var latency = 0L
    var bind = "127.0.0.1"

    init {
        var i = 0
        while (i < args.size) {
            val v = args.getOrNull(i + 1)
            when (args[i]) {
                "--port" -> port = v!!.toInt()
                "--reboot-on" -> rebootOn = Regex(v!!, RegexOption.IGNORE_CASE)
                "--reboot-after" -> rebootAfter = v!!.toDouble()
                "--down" -> down = v!!.toDouble()
                "--latency" -> latency = v!!.toLong()
                "--bind" -> bind = v!!
                "--log" -> logFile = File(v!!)
                else -> { println("unknown option ${args[i]}"); i-- }
            }
            i += 2
        }
    }
}

fun main(args: Array<String>) = runBlocking {
    val o = Options(args)
    log("fake ZT703S (DemoInstrument) on TCP ${o.port}; reboot-on=${o.rebootOn} reboot-after=${o.rebootAfter} down=${o.down}s latency=${o.latency}ms")
    log("Android emulator: connect over Wi-Fi to 10.0.2.2 (port ${o.port})")
    val boots = AtomicInteger(0)
    while (true) {
        val server = ServerSocket()
        server.reuseAddress = true
        server.bind(InetSocketAddress(o.bind, o.port))
        val sock = withContext(Dispatchers.IO) { server.accept() }
        server.close() // one client at a time, like the meter
        val reboot = serve(sock, o, boots.incrementAndGet())
        if (reboot) {
            log("    meter 'restarting': refusing connections for ${o.down} s")
            Thread.sleep((o.down * 1000).toLong())
            log("    meter 'booted' again, listening")
        }
    }
}

/** Serves one connection; returns true when it ended in a simulated restart. */
private suspend fun serve(sock: Socket, o: Options, boot: Int): Boolean = withContext(Dispatchers.IO) {
    sock.tcpNoDelay = true
    val t0 = System.nanoTime()
    fun since() = "%7.3f".format((System.nanoTime() - t0) / 1e9)
    log("CONNECT #$boot from ${sock.remoteSocketAddress}")
    val inst = DemoInstrument()
    val input = sock.getInputStream()
    val output = sock.getOutputStream()
    val counts = ConcurrentHashMap<String, Int>()
    var rxBytes = 0L
    var txBytes = 0L
    var reboot = false
    val stopAt = o.rebootAfter?.let { t0 + (it * 1e9).toLong() }

    val pump = launch {
        val buf = ByteArray(64 * 1024)
        try {
            while (isActive) {
                val n = inst.read(buf)
                if (n < 0) break
                if (n == 0) continue
                if (o.latency > 0) Thread.sleep(o.latency)
                output.write(buf, 0, n); output.flush()
                txBytes += n
            }
        } catch (_: Exception) {
        }
    }
    val stats = launch {
        while (isActive) {
            kotlinx.coroutines.delay(5000)
            val snap = counts.entries.sortedBy { it.key }.joinToString(" ") { "${it.key}=${it.value}" }
            counts.clear()
            log("  t+${since()} last 5 s: $snap  (tx ${txBytes / 1024} KiB total)")
        }
    }

    val line = StringBuilder()
    val buf = ByteArray(8192)
    sock.soTimeout = 100
    try {
        loop@ while (true) {
            if (stopAt != null && System.nanoTime() > stopAt) {
                log("!!! t+${since()} SIMULATED RESTART (reboot-after)"); reboot = true; break
            }
            val n = try { input.read(buf) } catch (_: java.net.SocketTimeoutException) { 0 }
            if (n < 0) { log("DISCONNECT by app at t+${since()}"); break }
            if (n == 0) continue
            rxBytes += n
            for (i in 0 until n) {
                val c = (buf[i].toInt() and 0xFF).toChar()
                if (c == '\n') {
                    for (cmd in line.toString().split(';').map { it.trim() }.filter { it.isNotEmpty() }) {
                        val head = cmd.substringBefore(' ').uppercase()
                        if (head in HOT) counts.merge(head, 1, Int::plus)
                        else log("  t+${since()} >> ${cmd.take(120)}")
                        val r = o.rebootOn
                        if (r != null && r.containsMatchIn(cmd)) {
                            log("!!! t+${since()} SIMULATED RESTART on '$cmd'"); reboot = true; break@loop
                        }
                    }
                    line.setLength(0)
                } else if (c != '\r' && line.length < 4096) line.append(c)
            }
            inst.write(buf.copyOf(n))
        }
    } catch (e: Exception) {
        log("link error at t+${since()}: $e")
    }
    stats.cancelAndJoin()
    pump.cancel()
    inst.close()
    try { sock.close() } catch (_: Exception) {}
    log("CLOSED #$boot after ${since()} s, rx $rxBytes B, tx $txBytes B")
    reboot
}
