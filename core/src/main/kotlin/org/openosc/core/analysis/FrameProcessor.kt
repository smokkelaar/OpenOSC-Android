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
}

data class ProcessingOptions(
    /** Frames averaged (1 = off). */
    val averaging: Int = 1,
    val math: MathOperation? = null,
    /** Channel for the spectrum: 0 = off, 1, 2 or [MATH_CHANNEL]. */
    val fftChannel: Int = 0,
    val fftWindow: FftWindow = FftWindow.HANN,
    val measure: Boolean = true,
    val decoder: DecoderConfig? = null,
    /** Single-phase power from a voltage and a current channel, or null. */
    val power: PowerConfig? = null,
    /** Equivalent-time sampling factor for repetitive signals (1 = off). */
    val ets: Int = 1,
    /** Channel whose rising mid-level crossing aligns the frames for equivalent-time sampling. */
    val etsChannel: Int = 1,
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
            var min = t.min
            var max = t.max
            if (o.averaging > 1 && native) {
                val key = Triple(t.count, t.dt, t.t0)
                val prevKey = accKey[t.channel]
                val prev = acc[t.channel]
                if (prev == null || prevKey == null || prevKey.first != key.first ||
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

        val c1 = traces[1]
        val c2 = traces[2]
        if (o.math != null && native && c1 != null) {
            val b = if (o.math.binary) c2 else null
            if (!o.math.binary || (b != null && b.count == c1.count)) {
                Analysis.math(c1.samples(), b?.samples(), c1.dt, o.math)?.let { traces[MATH_CHANNEL] = DisplayTrace(MATH_CHANNEL, c1.t0, c1.dt, it, null) }
            }
        }

        val meas = HashMap<Int, MeasurementSet>()
        if (o.measure && native) {
            for ((ch, t) in traces) Analysis.measure(t.samples(), t.dt)?.let { meas[ch] = it }
        }

        var spectrum: Spectrum? = null
        var harmonics: HarmonicReport? = null
        if (o.fftChannel != 0 && native) {
            traces[o.fftChannel]?.let { t ->
                spectrum = Analysis.spectrum(t.samples(), t.dt, o.fftWindow)
                spectrum?.let { harmonics = Harmonics.analyze(it) }
            }
        }

        var decoded: List<DecodedItem> = emptyList()
        var baud: Double? = null
        if (o.decoder != null && native) {
            val r = Decoding.run(o.decoder, traces)
            decoded = r.first
            baud = r.second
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
        return ProcessedFrame(frame, traces, meas, spectrum, o.fftChannel, harmonics, decoded, baud, delay, insight, power, etsCoverage)
    }
}
