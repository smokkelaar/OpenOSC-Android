package org.openosc.core.demo

import org.openosc.core.proto.Lists
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import java.util.zip.GZIPOutputStream
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.sqrt
import kotlin.random.Random

/**
 * The demo's Bode analyser, file store and settings paths. The simulated device under test
 * is a 2nd-order Butterworth low-pass at 1 kHz between CH1 and CH2.
 */
internal class DemoExtras(
    private val nowMs: () -> Long,
    private val random: Random,
    private val screen: () -> ByteArray,
    private val capture: () -> String,
) {
    // ------------------------------------------------------------------ Bode
    private val bodeOptions = linkedMapOf(
        "START" to listOf("10 Hz", "20 Hz", "50 Hz", "100 Hz"),
        "STOP" to listOf("10 kHz", "20 kHz", "50 kHz", "100 kHz", "200 kHz"),
        "DENSITY" to listOf("5", "10", "20", "40"),
        "SETTLE" to listOf("1 period", "2 periods", "5 periods"),
        "AVERAGES" to listOf("1", "2", "4", "8"),
        "DRIVE" to listOf("Low", "Medium", "High"),
    )
    private val bodeIndex = mutableMapOf("START" to 0, "STOP" to 3, "DENSITY" to 1, "SETTLE" to 0, "AVERAGES" to 0, "DRIVE" to 1)
    private var bodeState = "IDLE"
    private var bodeSweep = 0L
    private var bodeStartMs = 0L
    private var bodeStoppedAt = -1
    private var bodeOpen = false

    private fun bodeFrequencies(): DoubleArray {
        fun parseHz(s: String): Double {
            val p = s.split(' ')
            val v = p[0].toDouble()
            return if (p.getOrNull(1)?.startsWith("k") == true) v * 1e3 else v
        }
        val f1 = parseHz(bodeOptions["START"]!![bodeIndex["START"]!!])
        val f2 = parseHz(bodeOptions["STOP"]!![bodeIndex["STOP"]!!])
        val density = bodeOptions["DENSITY"]!![bodeIndex["DENSITY"]!!].toInt()
        val decades = log10(f2 / f1)
        val n = (decades * density).toInt() + 1
        return DoubleArray(n) { i -> f1 * 10.0.pow(i.toDouble() / density) }
    }

    private fun bodeMeasured(total: Int): Int = when (bodeState) {
        "RUN" -> {
            val m = ((nowMs() - bodeStartMs) / 60).toInt().coerceAtMost(total)
            if (m >= total) {
                bodeState = "DONE"
            }
            m
        }
        "DONE" -> total
        "STOPPED" -> bodeStoppedAt.coerceAtLeast(0)
        else -> 0
    }

    private fun bodeStatus(): String {
        val total = bodeFrequencies().size
        val m = bodeMeasured(total)
        return "$bodeState,$total,$m,$bodeSweep"
    }

    private fun bodeData(): ByteArray {
        val f = bodeFrequencies()
        val m = bodeMeasured(f.size)
        val head = "$bodeState,${f.size},$m,$bodeSweep\n".toByteArray(Charsets.ISO_8859_1)
        val buf = ByteBuffer.allocate(head.size + 16 * m).order(ByteOrder.LITTLE_ENDIAN)
        buf.put(head)
        val fc = 1000.0
        val q = 1 / sqrt(2.0)
        for (i in 0 until m) {
            val x = f[i] / fc
            val re = 1 - x * x
            val im = x / q
            val mag = 1 / sqrt(re * re + im * im)
            val gain = 20 * log10(mag) + 0.05 * gaussian()
            val phase = -atan2(im, re) * 180 / PI + 0.3 * gaussian()
            val flags = if (gain < -55) 0x08 else 0
            buf.putFloat(f[i].toFloat())
            buf.putFloat(gain.toFloat())
            buf.putFloat(phase.toFloat())
            buf.putInt(flags)
        }
        return buf.array()
    }

    // ------------------------------------------------------------------ files
    private val files = linkedMapOf<String, MutableMap<String, () -> ByteArray>>(
        "SCREENSHOTS" to linkedMapOf("SCR00001.BMP" to { screen() }),
        "LOGS" to linkedMapOf("DMM00001.CSV" to { dmmLog().toByteArray() }),
        "CAPTURES" to linkedMapOf(
            "CAP00001.CSV.GZ" to { gzip(capture().toByteArray()) },
            "CAP00002.CSV.GZ" to { gzip(capture().toByteArray()) },
        ),
        "DECODE" to linkedMapOf(),
        "FRA" to linkedMapOf("FRA00001.CSV" to { fraCsv().toByteArray() }),
    )
    private val sizes = HashMap<String, Int>()

    private fun dmmLog(): String = buildString {
        append("time_s,value,unit\n")
        for (i in 0 until 120) append(String.format(Locale.ROOT, "%d,%.4f,V\n", i, 3.2984 + 0.0004 * gaussian()))
    }

    private fun fraCsv(): String = buildString {
        append("frequency_Hz,gain_dB,phase_deg,flags\n")
        val f = bodeFrequencies()
        for (x in f) append(String.format(Locale.ROOT, "%.3f,%.3f,%.2f,0\n", x, -10 * log10(1 + (x / 1000).pow(4)), -2 * atan2(x / 1000, 1.0) * 180 / PI))
    }

    private fun gzip(b: ByteArray): ByteArray {
        val bos = ByteArrayOutputStream()
        GZIPOutputStream(bos).use { it.write(b) }
        return bos.toByteArray()
    }

    private fun size(folder: String, name: String, gen: () -> ByteArray): Int = sizes.getOrPut("$folder/$name") { gen().size }

    // ------------------------------------------------------------------ settings paths
    private val settings = linkedMapOf(
        "display.brightness" to "65",
        "display.language" to "\"English\"",
        "display.swap_channels" to "false",
        "generator.reference_output" to "true",
        "scope.keys.keep_offset" to "false",
        "power.auto_off_minutes" to "15",
        "dmm.beep" to "true",
    )
    private val choices = mapOf("display.language" to listOf("English", "Nederlands", "Deutsch", "Français"))

    private fun page(items: List<String>, start: Int, size: Int, quote: Boolean = true): String {
        val s = start.coerceIn(0, items.size)
        val part = items.subList(s, minOf(items.size, s + size))
        val body = part.joinToString(",") { if (quote) "\"$it\"" else it }
        return "${items.size},${part.size}" + if (body.isEmpty()) "" else ",$body"
    }

    // ------------------------------------------------------------------ dispatch

    /** Handles the command when it belongs here; false passes it on. */
    fun handle(
        h: String,
        query: Boolean,
        arg: String,
        reply: (String) -> Unit,
        replyBlock: (ByteArray) -> Unit,
        error: (Int, String) -> Unit,
    ): Boolean {
        val a = Lists.splitCsv(arg)
        when (h) {
            "BODE:ACT" -> when (arg.uppercase()) {
                "OPEN" -> bodeOpen = true
                "RUN" -> {
                    bodeOpen = true
                    bodeState = "RUN"
                    bodeSweep++
                    bodeStartMs = nowMs()
                }
                "STOP" -> if (bodeState == "RUN") {
                    bodeStoppedAt = bodeMeasured(bodeFrequencies().size)
                    bodeState = "STOPPED"
                }
                "EXIT" -> bodeOpen = false
                "SETUP", "PLOT", "RESULTS", "SAVECSV" -> Unit
                else -> error(-224, "Illegal parameter value")
            }
            "BODE:STAT" -> reply(bodeStatus())
            "BODE:DATA" -> replyBlock(bodeData())
            "BODE:CONT" -> {
                val key = a.getOrNull(0)?.uppercase() ?: ""
                val opts = bodeOptions[key]
                if (opts == null) {
                    error(-224, "Illegal parameter value")
                    if (query) reply("NAN")
                } else if (query) {
                    val i = bodeIndex[key]!!
                    reply("$i,\"${opts[i]}\"")
                } else if (bodeState == "RUN") {
                    error(-221, "Settings conflict")
                } else {
                    val i = a.getOrNull(1)?.toIntOrNull()
                    if (i == null || i !in opts.indices) error(-222, "Data out of range") else bodeIndex[key] = i
                }
            }
            "BODE:CONT:OPT" -> {
                val opts = bodeOptions[a.getOrNull(0)?.uppercase() ?: ""]
                if (opts == null) {
                    error(-224, "Illegal parameter value")
                    reply("NAN")
                } else {
                    reply(page(opts, a.getOrNull(1)?.toIntOrNull() ?: 0, 3))
                }
            }
            "MMEM:CAT" -> {
                val folder = files[a.getOrNull(0)?.uppercase() ?: ""]
                if (folder == null) {
                    error(-256, "File name not found")
                    reply("0,0")
                } else {
                    val names = folder.keys.toList()
                    val start = (a.getOrNull(1)?.toIntOrNull() ?: 0).coerceIn(0, names.size)
                    val part = names.subList(start, minOf(names.size, start + 2))
                    val folderName = a[0].uppercase()
                    val body = part.joinToString(",") { "\"$it\",${size(folderName, it, folder[it]!!)}" }
                    reply("${names.size},${part.size}" + if (body.isEmpty()) "" else ",$body")
                }
            }
            "MMEM:DATA" -> {
                val path = a.getOrNull(0) ?: ""
                val gen = files[path.substringBefore('/').uppercase()]?.get(path.substringAfter('/'))
                if (gen == null) {
                    error(-256, "File name not found")
                    reply("NAN")
                } else {
                    replyBlock(gen())
                }
            }
            "MMEM:DEL" -> {
                val path = a.getOrNull(0) ?: ""
                val folder = files[path.substringBefore('/').uppercase()]
                if (folder?.remove(path.substringAfter('/')) == null) error(-256, "File name not found")
            }
            "DISP:DATA", "HCOP:DATA" -> replyBlock(screen())
            "SYST:SET:KEYS" -> {
                val path = a.getOrNull(0) ?: ""
                val start = a.getOrNull(1)?.toIntOrNull() ?: 0
                val items = when {
                    path.isEmpty() -> settings.keys.toList()
                    choices.containsKey(path) -> choices[path]!!
                    else -> settings.keys.filter { it.startsWith("$path.") }
                }
                reply(page(items, start, 3))
            }
            "SYST:SET" -> {
                val path = a.getOrNull(0) ?: ""
                if (!settings.containsKey(path)) {
                    error(-224, "Illegal parameter value")
                    if (query) reply("NAN")
                } else if (query) {
                    reply(settings[path]!!)
                } else {
                    val raw = arg.substringAfter(',', "").trim()
                    val old = settings[path]!!
                    val v = when {
                        raw.equals("ON", true) || raw == "1" && (old == "true" || old == "false") -> "true"
                        raw.equals("OFF", true) || raw == "0" && (old == "true" || old == "false") -> "false"
                        raw.startsWith("\"") -> "\"" + raw.trim('"') + "\""
                        raw.toDoubleOrNull() != null && old.toDoubleOrNull() != null -> raw
                        else -> null
                    }
                    if (v == null) error(-224, "Illegal parameter value") else settings[path] = v
                }
            }
            else -> return false
        }
        return true
    }

    private fun gaussian(): Double {
        val u1 = random.nextDouble().coerceAtLeast(1e-12)
        val u2 = random.nextDouble()
        return sqrt(-2.0 * kotlin.math.ln(u1)) * kotlin.math.cos(2 * PI * u2)
    }
}
