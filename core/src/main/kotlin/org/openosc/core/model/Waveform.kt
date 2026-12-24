package org.openosc.core.model

/**
 * WAV:PRE? scaling of one channel: `format,type,points,count,xinc,xorig,xref,yinc,yorig,yref`.
 *
 * type 0 sends one byte per point; type 1 (peak mode) sends a min and a max byte per bucket and
 * [points] counts buckets; type 2 (firmware 0.24) adds the bucket's mean in codes × 256. Volts = (code - yorg - yref) * yinc. Time of point i = xorig + i*xinc,
 * relative to the trigger.
 */
data class Preamble(
    val format: Int,
    val type: Int,
    val points: Int,
    val count: Int,
    val xinc: Double,
    val xorig: Double,
    val xref: Double,
    val yinc: Double,
    val yorg: Double,
    val yref: Double,
) {
    val isPeak: Boolean get() = type == 1 || type == 2

    /** Bytes per point on the wire. */
    val bytesPerPoint: Int get() = when (type) {
        1 -> 2
        2 -> 4
        else -> 1
    }

    /** Volts per division (the meter has 80/3 codes per division). */
    val voltsPerDiv: Double get() = yinc * CODES_PER_DIV

    /** Channel offset in volts (CHAN:OFFS). */
    val offset: Double get() = yorg * yinc

    fun volts(code: Int): Float = ((code - yorg - yref) * yinc).toFloat()

    companion object {
        const val CODES_PER_DIV = 80.0 / 3.0

        /** Parses the ten preamble fields starting at [from]. Null when they do not make sense. */
        fun parse(fields: List<String>, from: Int = 0): Preamble? {
            if (fields.size < from + 10) return null
            fun d(i: Int) = fields[from + i].trim().toDoubleOrNull()
            fun n(i: Int) = d(i)?.toInt()
            val p = Preamble(
                format = n(0) ?: return null,
                type = n(1) ?: return null,
                points = n(2) ?: return null,
                count = n(3) ?: return null,
                xinc = d(4) ?: return null,
                xorig = d(5) ?: return null,
                xref = d(6) ?: return null,
                yinc = d(7) ?: return null,
                yorg = d(8) ?: return null,
                yref = d(9) ?: return null,
            )
            return if (p.points > 0 && p.xinc > 0.0 && p.yinc > 0.0) p else null
        }

        fun parse(line: String): Preamble? = parse(line.trim().split(','))
    }
}

/** One channel of a frame, in volts. [max] is set for peak (min/max) data, [mean] when the meter averaged each bucket too. */
class Trace(
    /** Channel as the meter's screen names it, 1 or 2 (the input, unless Swap CH1/CH2 is on). */
    val channel: Int,
    val pre: Preamble,
    val min: FloatArray,
    val max: FloatArray?,
    val mean: FloatArray? = null,
) {
    val count: Int get() = min.size
    val isPeak: Boolean get() = max != null
    val dt: Double get() = pre.xinc
    val t0: Double get() = pre.xorig
    val tEnd: Double get() = pre.xorig + (count - 1) * pre.xinc

    fun timeAt(i: Int): Double = pre.xorig + i * pre.xinc
}

enum class FrameKind { WAVE, ENVELOPE, VIEW, RECORD }

/** One acquisition (both channels of the same trigger). */
class Frame(
    val seq: Long,
    val traces: List<Trace>,
    val kind: FrameKind = FrameKind.WAVE,
    val receivedAtMs: Long = System.currentTimeMillis(),
) {
    fun trace(channel: Int): Trace? = traces.firstOrNull { it.channel == channel }
}
