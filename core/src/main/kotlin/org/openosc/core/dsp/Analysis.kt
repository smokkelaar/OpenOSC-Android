package org.openosc.core.dsp

import kotlin.math.sqrt

/** FFT window functions, matching the native enum. */
enum class FftWindow(val code: Int, val label: String) {
    RECT(0, "Rectangular"), HANN(1, "Hann"), HAMMING(2, "Hamming"), BLACKMAN(3, "Blackman"), FLATTOP(4, "Flat top")
}

class Spectrum(
    val dbv: FloatArray,
    val bins: Int,
    val binHz: Double,
    val peakHz: Double,
    val peakDbv: Double,
    /** The highest level each bin reached since max hold began, when it is on. */
    val hold: FloatArray? = null,
    /** Spectra averaged into [dbv] (1 = this frame only). */
    val averaged: Int = 1,
)

/** Measurements computed on the phone from the full-resolution samples. */
enum class Measurement(val label: String, val unit: String) {
    FREQ("Freq", "Hz"), PERIOD("Period", "s"), VPP("Vpp", "V"), MIN("Min", "V"), MAX("Max", "V"),
    MEAN("Mean", "V"), RMS("RMS", "V"), AC_RMS("AC RMS", "V"), TOP("Top", "V"), BASE("Base", "V"),
    AMPLITUDE("Ampl", "V"), DUTY("Duty", "%"), POS_WIDTH("+Width", "s"), NEG_WIDTH("-Width", "s"),
    RISE("Rise", "s"), FALL("Fall", "s"), OVERSHOOT("Overshoot", "%"), PRESHOOT("Preshoot", "%"), CYCLES("Cycles", ""),
}

class MeasurementSet(private val values: DoubleArray) {
    operator fun get(m: Measurement): Double? = values.getOrNull(m.ordinal)?.takeIf { !it.isNaN() }
}

enum class MathOperation(val code: Int, val label: String, val binary: Boolean) {
    ADD(0, "CH1 + CH2", true), SUB(1, "CH1 − CH2", true), MUL(2, "CH1 × CH2", true), DIV(3, "CH1 ÷ CH2", true),
    INTEGRATE(4, "∫ CH1", false), DERIVE(5, "d/dt CH1", false), INVERT(6, "−CH1", false),

    /** Phone-side filters on CH1 (zero phase), at ProcessingOptions.filterHz. */
    LOWPASS(7, "Low-pass CH1", false), HIGHPASS(8, "High-pass CH1", false), NOTCH(9, "Notch CH1", false);

    val isFilter: Boolean get() = code >= 7
}

enum class DecodedKind {
    DATA, START, STOP, ADDRESS, RESTART,

    /** 1-Wire reset and presence pulses. */
    RESET, PRESENCE,

    /** An infrared remote's device address and its repeat code. */
    DEVICE, REPEAT,

    /** CAN and LIN: frame identifier, data length, CRC or checksum, acknowledge, bus error, LIN sync. */
    ID, LENGTH, CHECKSUM, ACK, ERROR, SYNC,

    /** A field in words; [DecodedItem.note] has them. */
    TEXT,
}

data class DecodedItem(
    val tStart: Double,
    val tEnd: Double,
    val value: Int,
    val kind: DecodedKind,
    val parityError: Boolean = false,
    val framingError: Boolean = false,
    val nack: Boolean = false,
    val read: Boolean = false,
    val isBreak: Boolean = false,
    /** A 29-bit (extended) CAN identifier. */
    val wide: Boolean = false,
    /** Extra text: the kind of checksum, a bus error's name, "SOF" or "break". */
    val note: String? = null,
) {
    fun label(hex: Boolean = true): String = when (kind) {
        DecodedKind.START -> note ?: "S"
        DecodedKind.ID -> when {
            note == "LIN" -> "ID %02X".format(value)
            wide -> "ID %08X".format(value)
            else -> "ID %03X".format(value)
        } + if (read) " RTR" else ""
        DecodedKind.LENGTH -> "DLC $value"
        DecodedKind.CHECKSUM -> if (note == "CRC") "CRC %04X".format(value) else if (note == "PEC") "PEC %02X".format(value) else "CHK %02X".format(value)
        DecodedKind.ACK -> if (nack) "no ACK" else "ACK"
        DecodedKind.ERROR -> note ?: "ERR"
        DecodedKind.SYNC -> "SYNC"
        DecodedKind.TEXT -> note ?: ""
        DecodedKind.STOP -> "P"
        DecodedKind.RESTART -> "Sr"
        DecodedKind.ADDRESS -> "@" + "%02X".format(value) + if (read) " R" else " W"
        DecodedKind.RESET -> "RST"
        DecodedKind.PRESENCE -> if (nack) "no device" else "PRES"
        DecodedKind.DEVICE -> "@" + "%02X".format(value)
        DecodedKind.REPEAT -> "RPT"
        DecodedKind.DATA -> when {
            isBreak -> "BRK"
            hex -> "%02X".format(value)
            value in 32..126 -> "'${value.toChar()}'"
            else -> "%02X".format(value)
        }
    } + (if (nack && kind != DecodedKind.ACK) " NAK" else "") + (if ((parityError || framingError) && kind != DecodedKind.ERROR) " !" else "")
}

/** Kotlin-friendly wrappers around [NativeDsp]. All return null when the native library is missing. */
object Analysis {
    val available: Boolean get() = NativeDsp.available

    fun spectrum(samples: FloatArray, dt: Double, window: FftWindow): Spectrum? {
        if (!NativeDsp.available || samples.size < 8 || dt <= 0) return null
        var pow2 = 1
        while (pow2 * 2 <= samples.size && pow2 < (1 shl 20)) pow2 *= 2
        val out = FloatArray(pow2 / 2 + 1)
        val info = DoubleArray(3)
        val bins = NativeDsp.spectrum(samples, samples.size, dt, window.code, out, info)
        if (bins <= 0) return null
        return Spectrum(out, bins, info[0], info[1], info[2])
    }

    fun measure(samples: FloatArray, dt: Double): MeasurementSet? {
        if (!NativeDsp.available || samples.size < 2) return null
        val out = DoubleArray(Measurement.entries.size)
        NativeDsp.measureAll(samples, samples.size, dt, out)
        return MeasurementSet(out)
    }

    /** Delay (s) and phase (degrees) of b relative to a. */
    fun delay(a: FloatArray, b: FloatArray, dt: Double): Pair<Double?, Double?>? {
        if (!NativeDsp.available) return null
        val out = DoubleArray(2)
        NativeDsp.measureDelay(a, b, minOf(a.size, b.size), dt, out)
        return out[0].takeIf { !it.isNaN() } to out[1].takeIf { !it.isNaN() }
    }

    fun math(a: FloatArray, b: FloatArray?, dt: Double, op: MathOperation): FloatArray? {
        if (!NativeDsp.available) return null
        val n = if (b != null) minOf(a.size, b.size) else a.size
        val out = FloatArray(n)
        NativeDsp.math(a, if (op.binary) b else null, n, dt, op.code, out)
        return out
    }

    fun resample(src: FloatArray, srcT0: Double, srcDt: Double, outT0: Double, outDt: Double, outCount: Int, sinc: Boolean): FloatArray? {
        if (!NativeDsp.available) return null
        val out = FloatArray(outCount)
        NativeDsp.resample(src, src.size, srcT0, srcDt, outT0, outDt, out, outCount, sinc)
        return out
    }

    private fun events(flat: DoubleArray, count: Int, t0: Double): List<DecodedItem> = List(count) { i ->
        val k = flat[i * 5 + 3].toInt()
        val flags = flat[i * 5 + 4].toInt()
        DecodedItem(
            tStart = t0 + flat[i * 5],
            tEnd = t0 + flat[i * 5 + 1],
            value = flat[i * 5 + 2].toInt(),
            kind = when (k) {
                1 -> DecodedKind.START
                2 -> DecodedKind.STOP
                3 -> DecodedKind.ADDRESS
                4 -> DecodedKind.RESTART
                else -> DecodedKind.DATA
            },
            parityError = flags and 1 != 0,
            framingError = flags and 2 != 0,
            nack = flags and 4 != 0,
            read = flags and 8 != 0,
            isBreak = flags and 16 != 0,
        )
    }

    fun decodeUart(
        v: FloatArray, t0: Double, dt: Double, threshold: Float, baud: Double, dataBits: Int = 8,
        parity: Int = 0, stopBits: Double = 1.0, invert: Boolean = false, msbFirst: Boolean = false, max: Int = 4096,
    ): List<DecodedItem>? {
        if (!NativeDsp.available) return null
        val out = DoubleArray(max * 5)
        val n = NativeDsp.decodeUart(v, v.size, dt, threshold, baud, dataBits, parity, stopBits, invert, msbFirst, out, max)
        return events(out, n, t0)
    }

    fun decodeI2c(scl: FloatArray, sda: FloatArray, t0: Double, dt: Double, thrScl: Float, thrSda: Float, max: Int = 4096): List<DecodedItem>? {
        if (!NativeDsp.available) return null
        val out = DoubleArray(max * 5)
        val n = NativeDsp.decodeI2c(scl, sda, minOf(scl.size, sda.size), dt, thrScl, thrSda, out, max)
        return events(out, n, t0)
    }

    fun decodeSpi(
        sck: FloatArray, data: FloatArray, t0: Double, dt: Double, thrSck: Float, thrData: Float,
        cpol: Int = 0, cpha: Int = 0, bits: Int = 8, msbFirst: Boolean = true, frameGap: Double = 0.0, max: Int = 4096,
    ): List<DecodedItem>? {
        if (!NativeDsp.available) return null
        val out = DoubleArray(max * 5)
        val n = NativeDsp.decodeSpi(sck, data, minOf(sck.size, data.size), dt, thrSck, thrData, cpol, cpha, bits, msbFirst, frameGap, out, max)
        return events(out, n, t0)
    }

    /** RMS of a buffer (cheap, used for the auto threshold of decoders). */
    fun midLevel(v: FloatArray): Float {
        if (v.isEmpty()) return 0f
        var lo = v[0]
        var hi = v[0]
        for (x in v) {
            if (x < lo) lo = x
            if (x > hi) hi = x
        }
        return (lo + hi) / 2f
    }

    @Suppress("unused")
    private fun rms(v: FloatArray): Double = sqrt(v.fold(0.0) { a, x -> a + x * x } / v.size)
}
