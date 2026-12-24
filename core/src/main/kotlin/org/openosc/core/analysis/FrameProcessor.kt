package org.openosc.core.analysis

import org.openosc.core.dsp.Analysis
import org.openosc.core.dsp.DecodedItem
import org.openosc.core.dsp.FftWindow
import org.openosc.core.dsp.MathOperation
import org.openosc.core.dsp.MeasurementSet
import org.openosc.core.dsp.Spectrum
import org.openosc.core.model.Frame
import org.openosc.core.model.FrameKind
import kotlin.math.abs

/** Channel number used for the math result. */
const val MATH_CHANNEL = 3

sealed class DecoderConfig {
    /** Threshold in volts; null = halfway between the signal's extremes. */
    abstract val threshold: Float?

    data class Uart(
        val channel: Int = 1,
        val baud: Double = 115200.0,
        val autoBaud: Boolean = true,
        val dataBits: Int = 8,
        val parity: Int = 0,
        val stopBits: Double = 1.0,
        val invert: Boolean = false,
        override val threshold: Float? = null,
    ) : DecoderConfig()

    data class I2c(val sclChannel: Int = 1, val sdaChannel: Int = 2, override val threshold: Float? = null) : DecoderConfig()

    /** 1-Wire (DS18B20 and friends) at standard speed on one channel. */
    data class OneWire(val channel: Int = 1, override val threshold: Float? = null) : DecoderConfig()

    /** NEC infrared remote codes on an IR receiver's output. */
    data class NecIr(val channel: Int = 1, val activeLow: Boolean = true, override val threshold: Float? = null) : DecoderConfig()

    /**
     * Classic CAN on one channel: CAN-H or CH1 − CH2 (math) with [dominantHigh], or CAN-L or a
     * transceiver's RX pin without it.
     */
    data class Can(
        val channel: Int = 1,
        val bitRate: Double = 500e3,
        val autoRate: Boolean = true,
        val dominantHigh: Boolean = true,
        override val threshold: Float? = null,
    ) : DecoderConfig()

    /** LIN on the bus wire (idle high): break, sync, protected id, data and checksum. */
    data class Lin(
        val channel: Int = 1,
        val baud: Double = 19200.0,
        val autoBaud: Boolean = true,
        override val threshold: Float? = null,
    ) : DecoderConfig()

    data class Spi(
        val sckChannel: Int = 1,
        val dataChannel: Int = 2,
        val cpol: Int = 0,
        val cpha: Int = 0,
        val bits: Int = 8,
        val msbFirst: Boolean = true,
        override val threshold: Float? = null,
    ) : DecoderConfig()

    /** One of the [Protocol]s. With two lines, [channel] is the first and the other input the second. */
    data class Custom(
        val protocol: Protocol,
        val channel: Int = 1,
        val invert: Boolean = false,
        /** Null: found from the signal. */
        val baud: Double? = null,
        override val threshold: Float? = null,
    ) : DecoderConfig()
}

/** A filter on a channel's own trace: [kind] is a low-pass, high-pass or notch at [hz]. */
data class ChannelFilter(val kind: MathOperation, val hz: Double)

data class ProcessingOptions(
    /** Frames averaged (1 = off). */
    val averaging: Int = 1,
    val math: MathOperation? = null,
    /** Channel for the spectrum: 0 = off, 1, 2 or [MATH_CHANNEL]. */
    val fftChannel: Int = 0,
    val fftWindow: FftWindow = FftWindow.HANN,
    /** Spectra averaged in power (1 = off): the noise floor settles and steady tones stand out. */
    val fftAverage: Int = 1,
    /** Corner (low- and high-pass) or centre (notch) of the math channel's filter. */
    val filterHz: Double = 1000.0,
    /** Keep the highest level of every bin: catches a tone that comes and goes. */
    val fftMaxHold: Boolean = false,
    val measure: Boolean = true,
    val decoder: DecoderConfig? = null,
    /** Single-phase power from a voltage and a current channel, or null. */
    val power: PowerConfig? = null,
    /** Equivalent-time sampling factor for repetitive signals (1 = off). */
    val ets: Int = 1,
    /** Channel whose rising mid-level crossing aligns the frames for equivalent-time sampling. */
    val etsChannel: Int = 1,
    /**
     * The meter's time base error in ppm, from a calibration against a reference clock: every
     * sample interval is scaled by 1 + ppm·10⁻⁶, so frequencies and times come out right.
     */
    val timebasePpm: Double = 0.0,
    /** Filters on CH1 and CH2 themselves: everything after them (math, measurements, spectrum, decoder) sees the result. */
    val channelFilters: Map<Int, ChannelFilter> = emptyMap(),
)

/** A trace ready to draw: volts at t0 + i*dt; [max] set for min/max (peak) data. */
class DisplayTrace(val channel: Int, val t0: Double, val dt: Double, val min: FloatArray, val max: FloatArray?) {
    val count: Int get() = min.size
    val tEnd: Double get() = t0 + (count - 1) * dt

    /** Representative samples for analysis: the raw points, or the bucket midpoints of peak data. */
    fun samples(): FloatArray {
        val mx = max ?: return min
        return FloatArray(min.size) { (min[it] + mx[it]) * 0.5f }
    }
}

class ProcessedFrame(
    val source: Frame,
    val traces: Map<Int, DisplayTrace>,
    val measurements: Map<Int, MeasurementSet>,
    val spectrum: Spectrum?,
    val spectrumChannel: Int,
    val harmonics: HarmonicReport?,
    val decoded: List<DecodedItem>,
    val decodedBaud: Double?,
    /** Delay (s) and phase (degrees) of CH2 against CH1. */
    val delay: Pair<Double?, Double?>?,
    val insight: SignalInsight?,
    val power: PowerReport? = null,
    /** Equivalent-time sampling: the share of the fine grid filled, or null when it is off. */
    val etsCoverage: Double? = null,
    /** Why the decoder may be missing something, such as too few samples per bit. */
    val decodeNote: String? = null,
)

/**
 * The phone-side processing chain for each frame: averaging, the math channel, measurements on
 * every sample, the spectrum with harmonic analysis, protocol decoding and a signal guess.
 * Heavy work runs in the native library; this class only orchestrates and keeps the averaging state.
 */
class FrameProcessor {
    private val acc = HashMap<Int, Pair<FloatArray, FloatArray?>>()
    private val accKey = HashMap<Int, Triple<Int, Double, Double>>()
    private var accCount = 0
    private var ets: EtsAccumulator? = null

    // Spectrum averaging (power) and max hold across frames; they start over when the bins change.
    private var specPow: DoubleArray? = null
    private var specHold: FloatArray? = null
    private var specKey: Triple<Int, Double, Int>? = null
    private var specCount = 0

    /** Clears the spectrum average and max hold. */
    fun resetSpectrum() {
        specPow = null
        specHold = null
        specCount = 0
    }

    private fun smoothSpectrum(s: Spectrum, o: ProcessingOptions): Spectrum {
        if (o.fftAverage <= 1 && !o.fftMaxHold) {
            resetSpectrum()
            return s
        }
        val key = Triple(s.bins, s.binHz, o.fftChannel)
        if (key != specKey) {
            specKey = key
            resetSpectrum()
        }
        var out = s.dbv
        if (o.fftAverage > 1) {
            val first = specPow == null
            val p = specPow ?: DoubleArray(s.bins)
            specCount = minOf(specCount + 1, o.fftAverage)
            val a = 1.0 / specCount
            for (i in 0 until s.bins) {
                val pw = Math.pow(10.0, s.dbv[i] / 10.0)
                p[i] = if (first) pw else p[i] + a * (pw - p[i])
            }
            specPow = p
            out = FloatArray(s.dbv.size) { i -> if (i < s.bins) (10 * Math.log10(p[i].coerceAtLeast(1e-30))).toFloat() else s.dbv[i] }
        } else {
            specPow = null
            specCount = 1
        }
        // Max hold follows each frame's own spectrum, so a short burst stays even while averaging.
        val hold = if (o.fftMaxHold) {
            val h = specHold?.takeIf { it.size == s.dbv.size } ?: s.dbv.copyOf()
            for (i in h.indices) if (s.dbv[i] > h[i]) h[i] = s.dbv[i]
            specHold = h
            h.copyOf()
        } else {
            specHold = null
            null
        }
        if (o.fftAverage <= 1) return Spectrum(out, s.bins, s.binHz, s.peakHz, s.peakDbv, hold, 1)
        // The peak of the average, past the DC bins, refined between bins.
        var peak = 2.coerceAtMost(s.bins - 1)
        for (i in peak until s.bins) if (out[i] > out[peak]) peak = i
        var f = peak * s.binHz
        if (peak in 1 until s.bins - 1) {
            val y0 = out[peak - 1].toDouble()
            val y1 = out[peak].toDouble()
            val y2 = out[peak + 1].toDouble()
            val den = y0 - 2 * y1 + y2
            if (den < 0) f += (0.5 * (y0 - y2) / den).coerceIn(-0.5, 0.5) * s.binHz
        }
        return Spectrum(out, s.bins, s.binHz, f, out[peak].toDouble(), hold, specCount.coerceAtLeast(1))
    }
    private var etsSeq = Long.MIN_VALUE

    fun resetAveraging() {
        acc.clear()
        accKey.clear()
        accCount = 0
        ets?.reset()
    }

    fun process(frame: Frame, o: ProcessingOptions): ProcessedFrame {
        val traces = LinkedHashMap<Int, DisplayTrace>()
        val native = Analysis.available
        if (o.averaging <= 1) resetAveraging() else accCount = minOf(accCount + 1, o.averaging)
        for (t in frame.traces) {
            // With the means of the meter the trace is one fine line; without, the band of min and max.
            var min = t.mean ?: t.min
            var max = if (t.mean != null) null else t.max
            if (o.averaging > 1 && native) {
                val key = Triple(t.count, t.dt, t.t0)
                val prevKey = accKey[t.channel]
                val prev = acc[t.channel]
                if (prev == null || prevKey == null || prevKey.first != key.first || (prev.second == null) != (max == null) ||
                    abs(prevKey.second - key.second) > 1e-15 || abs(prevKey.third - key.third) > 0.5 * t.dt
                ) {
                    acc[t.channel] = min.copyOf() to max?.copyOf()
                    accKey[t.channel] = key
                    accCount = 1
                } else {
                    org.openosc.core.dsp.NativeDsp.average(prev.first, min, min.size, accCount)
                    if (max != null && prev.second != null) org.openosc.core.dsp.NativeDsp.average(prev.second!!, max, max.size, accCount)
                }
                val a = acc[t.channel]!!
                min = a.first.copyOf()
                max = a.second?.copyOf()
            }
            traces[t.channel] = DisplayTrace(t.channel, t.t0, t.dt, min, max)
        }

        // Equivalent-time sampling rebuilds a repetitive signal from many frames, once enough
        // of its fine grid is filled; until then the plain frame shows.
        var etsCoverage: Double? = null
        if (o.ets > 1 && frame.kind == FrameKind.WAVE) {
            val acc = ets?.takeIf { it.factor == o.ets } ?: EtsAccumulator(o.ets).also { ets = it }
            if (frame.seq != etsSeq) {
                etsSeq = frame.seq
                acc.add(traces, o.etsChannel)
            }
            etsCoverage = acc.coverage()
            if (etsCoverage >= 0.6) acc.result()?.let { traces.putAll(it) }
        } else if (o.ets <= 1) {
            ets = null
        }
        if (o.timebasePpm != 0.0) {
            val k = 1 + o.timebasePpm * 1e-6
            for ((ch, t) in traces.entries.toList()) traces[ch] = DisplayTrace(ch, t.t0 * k, t.dt * k, t.min, t.max)
        }

        // Within a period of the corner from either end a filter lacks half of what it averages.
        val unsettled = HashMap<Int, Int>()
        for ((ch, f) in o.channelFilters) {
            val t = traces[ch] ?: continue
            // Past 45 % of the sample rate there is nothing to filter: the trace stays as it is.
            val y = org.openosc.core.dsp.Filters.zeroPhase(t.samples(), t.dt, f.hz, f.kind) ?: continue
            traces[ch] = DisplayTrace(ch, t.t0, t.dt, y, null)
            unsettled[ch] = (1 / (f.hz * t.dt)).toInt().takeIf { it < t.count / 4 } ?: 0
        }

        val c1 = traces[1]
        val c2 = traces[2]
        if (o.math != null && o.math.isFilter && c1 != null) {
            // Filters run in Kotlin; past 45 % of the sample rate the trace passes unchanged.
            val out = org.openosc.core.dsp.Filters.zeroPhase(c1.samples(), c1.dt, o.filterHz, o.math) ?: c1.samples()
            traces[MATH_CHANNEL] = DisplayTrace(MATH_CHANNEL, c1.t0, c1.dt, out, null)
        } else if (o.math != null && native && c1 != null) {
            val b = if (o.math.binary) c2 else null
            if (!o.math.binary || (b != null && b.count == c1.count)) {
                Analysis.math(c1.samples(), b?.samples(), c1.dt, o.math)?.let { traces[MATH_CHANNEL] = DisplayTrace(MATH_CHANNEL, c1.t0, c1.dt, it, null) }
            }
        }

        val meas = HashMap<Int, MeasurementSet>()
        if (o.measure && native) {
            for ((ch, t) in traces) {
                val v = t.samples()
                val skip = unsettled[ch] ?: 0
                Analysis.measure(if (skip > 0) v.copyOfRange(skip, v.size - skip) else v, t.dt)?.let { meas[ch] = it }
            }
        }

        var spectrum: Spectrum? = null
        var harmonics: HarmonicReport? = null
        if (o.fftChannel != 0 && native) {
            traces[o.fftChannel]?.let { t ->
                spectrum = Analysis.spectrum(t.samples(), t.dt, o.fftWindow)?.let { smoothSpectrum(it, o) }
                spectrum?.let { harmonics = Harmonics.analyze(it) }
            }
        }

        var decoded: List<DecodedItem> = emptyList()
        var baud: Double? = null
        var decodeNote: String? = null
        if (o.decoder != null && native) {
            val r = Decoding.run(o.decoder, traces)
            decoded = r.items
            baud = r.baud
            decodeNote = r.note
        }

        val delay = if (native && c1 != null && c2 != null && c1.count == c2.count) Analysis.delay(c1.samples(), c2.samples(), c1.dt) else null
        val insight = (o.fftChannel.takeIf { it != 0 } ?: 1).let { ch ->
            val t = traces[ch] ?: traces.values.firstOrNull()
            if (t != null) Insights.classify(t, meas[t.channel], if (ch == o.fftChannel) harmonics else null) else null
        }
        val power = o.power?.let { cfg ->
            val v = traces[cfg.voltageChannel]
            val i = traces[cfg.currentChannel]
            if (v != null && i != null && v.count == i.count) Power.analyze(v.samples(), i.samples(), v.dt, cfg) else null
        }
        return ProcessedFrame(frame, traces, meas, spectrum, o.fftChannel, harmonics, decoded, baud, delay, insight, power, etsCoverage, decodeNote)
    }
}
