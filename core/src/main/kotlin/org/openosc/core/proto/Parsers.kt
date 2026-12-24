package org.openosc.core.proto

import org.openosc.core.model.ChannelSettings
import org.openosc.core.model.DeviceInfo
import org.openosc.core.model.FirmwareMeasurements
import org.openosc.core.model.Frame
import org.openosc.core.model.FrameKind
import org.openosc.core.model.Preamble
import org.openosc.core.model.ScopeSettings
import org.openosc.core.model.ScopeStatus
import org.openosc.core.model.Sweep
import org.openosc.core.model.Trace

/** Parsers for the OpenOSC desktop SCPI extensions (docs/SCPI_DESKTOP.md in the firmware). */
object Parsers {
    /** A numeric field; NAN, empty and SCPI's 9.9E37 "not a number" read as null. */
    fun num(s: String?): Double? {
        val t = s?.trim()?.trim('"') ?: return null
        if (t.isEmpty() || t.equals("NAN", ignoreCase = true)) return null
        val v = t.toDoubleOrNull() ?: return null
        return if (v.isNaN() || v.isInfinite() || v >= 9.8e37) null else v
    }

    fun bool(s: String?): Boolean? = when (s?.trim()?.uppercase()) {
        "1", "ON" -> true
        "0", "OFF" -> false
        else -> null
    }

    /**
     * A WAV:FRAM?, WAV:ENV? or WAV:VIEW? payload: `seq,nch` LF, then per channel
     * `CHANn,<preamble>` LF, then the channel payloads in the same order.
     */
    fun parseFrameBlock(data: ByteArray, kind: FrameKind = FrameKind.WAVE): Frame? {
        var pos = indexOf(data, '\n'.code.toByte(), 0)
        if (pos < 0) return null
        val head = String(data, 0, pos, Charsets.ISO_8859_1).trim().split(',')
        if (head.size < 2) return null
        val seq = head[0].trim().toLongOrNull() ?: return null
        val nch = head[1].trim().toIntOrNull() ?: return null
        if (nch !in 1..4) return null
        pos++
        val headers = ArrayList<Pair<Int, Preamble>>(nch)
        repeat(nch) {
            val nl = indexOf(data, '\n'.code.toByte(), pos)
            if (nl < 0) return null
            val f = String(data, pos, nl - pos, Charsets.ISO_8859_1).trim().split(',')
            pos = nl + 1
            if (f.isEmpty() || !f[0].startsWith("CHAN")) return null
            val ch = f[0].substring(4).toIntOrNull() ?: return null
            val pre = Preamble.parse(f, 1) ?: return null
            headers += ch to pre
        }
        val traces = ArrayList<Trace>(nch)
        for ((ch, pre) in headers) {
            val bpp = pre.bytesPerPoint
            val need = pre.points * bpp
            if (pos + need > data.size) return null
            val yo = (pre.yorg + pre.yref).toFloat()
            val yi = pre.yinc.toFloat()
            val n = pre.points
            val min = FloatArray(n)
            var max: FloatArray? = null
            var mean: FloatArray? = null
            if (pre.isPeak) {
                val mx = FloatArray(n)
                for (i in 0 until n) {
                    min[i] = ((data[pos + bpp * i].toInt() and 0xFF) - yo) * yi
                    mx[i] = ((data[pos + bpp * i + 1].toInt() and 0xFF) - yo) * yi
                }
                max = mx
                if (pre.type == 2) {
                    // Signed little-endian codes × 256, where the bytes have 128 added.
                    mean = FloatArray(n) { i ->
                        val at = pos + bpp * i + 2
                        val code = (data[at].toInt() and 0xFF) or (data[at + 1].toInt() shl 8)
                        (code / 256f + 128f - yo) * yi
                    }
                }
            } else {
                for (i in 0 until n) min[i] = ((data[pos + i].toInt() and 0xFF) - yo) * yi
            }
            pos += need
            traces += Trace(ch, pre, min, max, mean)
        }
        return Frame(seq, traces, kind)
    }

    private fun indexOf(data: ByteArray, b: Byte, from: Int): Int {
        for (i in from until data.size) if (data[i] == b) return i
        return -1
    }

    /** ACQ:SETT?: 26 fields separated by `|` (see [SETTINGS_FIELDS]). */
    fun parseSettings(line: String): ScopeSettings? {
        val f = line.trim().split('|')
        if (f.size < 20) return null
        fun s(i: Int) = f.getOrNull(i)?.trim()?.trim('"')
        fun channel(base: Int) = ChannelSettings(
            enabled = bool(s(base)) ?: false,
            acCoupled = s(base + 1)?.uppercase()?.startsWith("AC") ?: false,
            probe = num(s(base + 2)) ?: 1.0,
            scale = num(s(base + 3)) ?: 1.0,
            offset = num(s(base + 4)) ?: 0.0,
        )
        return ScopeSettings(
            timeScale = num(s(0)) ?: return null,
            timeOffset = num(s(1)) ?: 0.0,
            triggerSource = s(2)?.removePrefix("CHAN")?.toIntOrNull() ?: 1,
            triggerRising = s(3)?.uppercase()?.startsWith("NEG") != true,
            triggerLevel = num(s(4)),
            noiseReject = bool(s(5)) ?: false,
            triggerPosition = num(s(6)) ?: 50.0,
            memoryDepth = num(s(7))?.toInt(),
            rollAllowed = bool(s(8)) ?: true,
            interleave = s(9),
            channels = listOf(channel(10), channel(15)),
            triggerMode = s(20) ?: "EDGE",
            triggerWhen = s(21),
            triggerTimeLow = num(s(22)),
            triggerTimeHigh = num(s(23)),
            triggerLevelLow = num(s(24)),
            triggerLevelHigh = num(s(25)),
        )
    }

    /** ACQ:STAT?: TRIG:STAT|TRIG:SWE|ACQ:SRAT|ACQ:INT:STAT|ACQ:PROG|CHAN1:FCNT|CHAN2:FCNT|MEAS:FCNT:QUAL|SYST:REM. */
    fun parseStatus(line: String): ScopeStatus? {
        val f = line.trim().split('|')
        if (f.size < 2) return null
        fun s(i: Int) = f.getOrNull(i)?.trim()?.trim('"')
        val state = s(0)?.uppercase() ?: return null
        if (state == "NAN") return null
        return ScopeStatus(
            triggerState = state,
            sweep = Sweep.parse(s(1)) ?: Sweep.AUTO,
            sampleRate = num(s(2)),
            interleaveActive = s(3)?.substringBefore(',')?.trim() == "1",
            counterHz = listOf(num(s(5)), num(s(6))),
            counterQuality = s(7)?.substringBefore(',')?.takeIf { it != "NAN" },
            remote = s(8),
        )
    }

    /** *IDN? plus SYST:CAP? (`KEY=value,...`; DATA and CAL are `;` lists). */
    fun parseDeviceInfo(idn: String?, cap: String?): DeviceInfo {
        val raw = LinkedHashMap<String, String>()
        val c = cap?.trim().orEmpty()
        if (c.contains('=')) {
            for (field in c.split(',')) {
                val eq = field.indexOf('=')
                if (eq > 0) raw[field.substring(0, eq).trim()] = field.substring(eq + 1).trim()
            }
        }
        val idnParts = idn?.split(',')?.map { it.trim() }.orEmpty()
        return DeviceInfo(
            idn = idn?.trim().orEmpty(),
            model = raw["MODEL"] ?: idnParts.getOrNull(1).orEmpty(),
            firmware = raw["FW"] ?: idnParts.getOrNull(3).orEmpty(),
            channels = raw["CHAN"]?.toIntOrNull() ?: 2,
            maxRecord = raw["REC"]?.toIntOrNull(),
            dataKinds = raw["DATA"]?.split(';')?.filter { it.isNotBlank() }?.toSet().orEmpty(),
            calibrations = raw["CAL"]?.split(';')?.filter { it.isNotBlank() }?.toSet().orEmpty(),
            parallel = raw["PAR"] == "1",
            raw = raw,
        )
    }

    /** WAV:MEAS?: 17 comma-separated fields. */
    fun parseMeasurements(line: String): FirmwareMeasurements? {
        val f = line.trim().split(',')
        if (f.size < 15) return null
        return FirmwareMeasurements(
            frequency = num(f[0]),
            peakToPeak = num(f[1]),
            rms = num(f[2]),
            period = num(f[3]),
            mean = num(f[4]),
            min = num(f[5]),
            max = num(f[6]),
            acRms = num(f[7]),
            duty = num(f[8]),
            risingEdges = num(f[9]),
            counterHz = num(f.getOrNull(11)),
            amplitude = num(f.getOrNull(12)),
            top = num(f.getOrNull(13)),
            bottom = num(f.getOrNull(14)),
            clipped = f.getOrNull(15)?.trim() == "1",
            frequencySource = f.getOrNull(16)?.trim() ?: "NONE",
        )
    }

    val SETTINGS_FIELDS = listOf(
        "TIM:SCAL?", "TIM:OFFS?", "TRIG:EDGE:SOUR?", "TRIG:EDGE:SLOP?", "TRIG:EDGE:LEV?",
        "TRIG:EDGE:NREJ?", "TRIG:POS?", "ACQ:MDEP?", "ACQ:ROLL?", "ACQ:INT?",
        "CHAN1:DISP?", "CHAN1:COUP?", "CHAN1:PROB?", "CHAN1:SCAL?", "CHAN1:OFFS?",
        "CHAN2:DISP?", "CHAN2:COUP?", "CHAN2:PROB?", "CHAN2:SCAL?", "CHAN2:OFFS?",
        "TRIG:MODE?", "TRIG:WHEN?", "TRIG:TIME:LOW?", "TRIG:TIME:UPP?", "TRIG:LEV:LOW?", "TRIG:LEV:HIGH?",
    )

    val STATUS_FIELDS = listOf(
        "TRIG:STAT?", "TRIG:SWE?", "ACQ:SRAT?", "ACQ:INT:STAT?", "ACQ:PROG?",
        "CHAN1:FCNT?", "CHAN2:FCNT?", "MEAS:FCNT:QUAL?", "SYST:REM?",
    )
}
