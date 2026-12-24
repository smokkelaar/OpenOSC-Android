package org.openosc.core.analysis

import org.openosc.core.dsp.Analysis
import kotlin.math.abs

object Decoding {
    val standardBauds = doubleArrayOf(
        300.0, 600.0, 1200.0, 2400.0, 4800.0, 9600.0, 14400.0, 19200.0, 28800.0, 31250.0, 38400.0,
        57600.0, 74880.0, 115200.0, 230400.0, 250000.0, 460800.0, 500000.0, 921600.0, 1000000.0,
        1500000.0, 2000000.0, 3000000.0,
    )

    /**
     * Estimates a UART bit rate from the shortest runs between threshold crossings: the
     * narrowest pulses are single bits. Snaps to a standard rate within 6 %.
     */
    fun estimateBaud(v: FloatArray, dt: Double, threshold: Float): Double? {
        val raw = rawBitRate(v, dt, threshold) ?: return null
        val snap = standardBauds.minByOrNull { abs(it - raw) / it } ?: return raw
        return if (abs(snap - raw) / snap < 0.06) snap else raw
    }

    /** The bit rate from the shortest runs between threshold crossings, not snapped. */
    fun rawBitRate(v: FloatArray, dt: Double, threshold: Float): Double? {
        if (v.size < 16 || dt <= 0) return null
        val runs = ArrayList<Int>()
        var state = v[0] >= threshold
        var len = 0
        var first = true
        for (x in v) {
            val s = x >= threshold
            if (s == state) {
                len++
            } else {
                if (!first) runs += len // the first run is cut by the capture start
                first = false
                state = s
                len = 1
            }
        }
        if (runs.size < 4) return null
        runs.sort()
        // The 10th percentile resists single-sample glitches.
        val shortest = runs[(runs.size / 10).coerceAtMost(runs.size - 1)]
        if (shortest < 2) return null
        // Refine with all runs close to a whole number of that bit time.
        var sum = 0.0
        var bits = 0.0
        for (r in runs) {
            val k = Math.round(r.toDouble() / shortest).toDouble()
            if (k in 1.0..12.0 && abs(r - k * shortest) < 0.35 * shortest) {
                sum += r
                bits += k
            }
        }
        val bitSamples = if (bits > 0) sum / bits else shortest.toDouble()
        return 1.0 / (bitSamples * dt)
    }

    fun run(cfg: DecoderConfig, traces: Map<Int, DisplayTrace>): DecodeResult {
        when (cfg) {
            is DecoderConfig.Uart -> {
                val t = traces[cfg.channel] ?: return DecodeResult(emptyList())
                val v = t.samples()
                val thr = cfg.threshold ?: Analysis.midLevel(v)
                val baud = if (cfg.autoBaud) estimateBaud(v, t.dt, thr) ?: cfg.baud else cfg.baud
                val items = Analysis.decodeUart(v, t.t0, t.dt, thr, baud, cfg.dataBits, cfg.parity, cfg.stopBits, cfg.invert) ?: emptyList()
                return DecodeResult(items, baud, Protocols.tooCoarse(1 / baud, t.dt))
            }
            is DecoderConfig.I2c -> {
                val c = traces[cfg.sclChannel] ?: return DecodeResult(emptyList())
                val d = traces[cfg.sdaChannel] ?: return DecodeResult(emptyList())
                val cv = c.samples()
                val dv = d.samples()
                val items = Analysis.decodeI2c(cv, dv, c.t0, c.dt, cfg.threshold ?: Analysis.midLevel(cv), cfg.threshold ?: Analysis.midLevel(dv))
                return DecodeResult(items ?: emptyList())
            }
            is DecoderConfig.OneWire -> {
                val t = traces[cfg.channel] ?: return DecodeResult(emptyList())
                val v = t.samples()
                return DecodeResult(SoftDecoders.decodeOneWire(v, t.t0, t.dt, cfg.threshold ?: Analysis.midLevel(v)))
            }
            is DecoderConfig.NecIr -> {
                val t = traces[cfg.channel] ?: return DecodeResult(emptyList())
                val v = t.samples()
                return DecodeResult(SoftDecoders.decodeNec(v, t.t0, t.dt, cfg.threshold ?: Analysis.midLevel(v), cfg.activeLow))
            }
            is DecoderConfig.Can -> {
                val t = traces[cfg.channel] ?: return DecodeResult(emptyList())
                val v = t.samples()
                val thr = cfg.threshold ?: Analysis.midLevel(v)
                val rate = if (cfg.autoRate) rawBitRate(v, t.dt, thr)?.let { BusDecoders.snap(it, BusDecoders.canRates) } ?: cfg.bitRate else cfg.bitRate
                return DecodeResult(BusDecoders.decodeCan(v, t.t0, t.dt, thr, rate, cfg.dominantHigh), rate, Protocols.tooCoarse(1 / rate, t.dt))
            }
            is DecoderConfig.Lin -> {
                val t = traces[cfg.channel] ?: return DecodeResult(emptyList())
                val v = t.samples()
                val thr = cfg.threshold ?: Analysis.midLevel(v)
                val baud = if (cfg.autoBaud) rawBitRate(v, t.dt, thr)?.let { BusDecoders.snap(it, BusDecoders.linRates) } ?: cfg.baud else cfg.baud
                return DecodeResult(BusDecoders.decodeLin(v, t.t0, t.dt, thr, baud), baud, Protocols.tooCoarse(1 / baud, t.dt))
            }
            is DecoderConfig.Custom -> return Protocols.run(cfg, traces)
            is DecoderConfig.Spi -> {
                val c = traces[cfg.sckChannel] ?: return DecodeResult(emptyList())
                val d = traces[cfg.dataChannel] ?: return DecodeResult(emptyList())
                val cv = c.samples()
                val dv = d.samples()
                val items = Analysis.decodeSpi(
                    cv, dv, c.t0, c.dt, cfg.threshold ?: Analysis.midLevel(cv), cfg.threshold ?: Analysis.midLevel(dv),
                    cfg.cpol, cfg.cpha, cfg.bits, cfg.msbFirst,
                )
                return DecodeResult(items ?: emptyList())
            }
        }
    }
}
