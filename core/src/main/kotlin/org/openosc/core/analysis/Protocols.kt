package org.openosc.core.analysis

import org.openosc.core.dsp.Analysis
import org.openosc.core.dsp.DecodedItem
import org.openosc.core.dsp.DecodedKind

/** One stretch of a trace on one side of the threshold. The first and last are cut by the capture. */
internal class Run(val start: Double, val end: Double, val high: Boolean) {
    val width: Double get() = end - start
}

/** What a decoder made of a frame. [note] says why it may be missing something. */
data class DecodeResult(val items: List<DecodedItem>, val baud: Double? = null, val note: String? = null)

/** Protocols beyond the basic buses, decoded on the phone. */
enum class Protocol(
    val label: String,
    val group: String,
    val hint: String,
    /** What the second channel carries, when there is one; the first is [firstLine]. */
    val secondLine: String? = null,
    val firstLine: String = "Channel",
    /** Bit rates to snap to; empty when the protocol sets its own timing. */
    val rates: List<Double> = emptyList(),
    /** The shortest pulse, s, for protocols with a fixed timing. */
    val shortest: Double? = null,
    val invertLabel: String? = null,
) {
    MODBUS(
        "Modbus RTU", "Serial", "One line of the RS-485 pair (A inverted, B not), or the UART pin before the driver. Parity is found by itself.",
        rates = listOf(1200.0, 2400.0, 4800.0, 9600.0, 19200.0, 38400.0, 57600.0, 115200.0), invertLabel = "Inverted (the other RS-485 line)",
    ),
    DMX("DMX512", "Serial", "Stage lighting: the + line, or the UART pin. 1–2 ms/div shows the break and the first channels.", rates = listOf(250e3), invertLabel = "Inverted (the − line)"),
    MIDI("MIDI", "Serial", "The output of the optocoupler, or the UART pin.", rates = listOf(31250.0), invertLabel = "Inverted"),
    NMEA("NMEA 0183", "Serial", "GPS modules and ship instruments: time, position and the checksum of each sentence.", rates = listOf(4800.0, 9600.0, 19200.0, 38400.0, 57600.0, 115200.0), invertLabel = "Inverted (RS-232 or the other line)"),
    KLINE("K-Line / KWP2000", "Serial", "Car diagnosis on OBD-II pin 7 (12 V idle; use the 10× probe).", rates = listOf(9600.0, 10400.0)),
    PROFIBUS("PROFIBUS-DP", "Serial", "Line B against ground (idle high).", rates = listOf(9600.0, 19200.0, 45450.0, 93750.0, 187500.0, 500e3, 1.5e6), invertLabel = "Inverted (line A)"),
    MBUS("M-Bus", "Serial", "Utility meters: the UART side, or the bus voltage for what the master sends.", rates = listOf(300.0, 600.0, 1200.0, 2400.0, 4800.0, 9600.0, 19200.0, 38400.0), invertLabel = "Inverted"),
    SBUS("S.BUS", "Radio control", "FrSky and Futaba receivers: inverted 100 kbaud, one frame each 7–14 ms.", rates = listOf(100e3), invertLabel = "Already inverted back"),
    CRSF("CRSF / ELRS", "Radio control", "Crossfire and ExpressLRS receivers.", rates = listOf(115200.0, 400e3, 416666.0, 420e3)),
    DSHOT("DShot", "Radio control", "Flight controller to ESC, 150 to 1200. Bidirectional DShot is inverted.", shortest = 0.6e-6, invertLabel = "Bidirectional (inverted)"),
    SMBUS("SMBus + PEC", "Sensors and chips", "I²C with a packet error code: batteries, power supplies. The last byte is checked as the PEC.", secondLine = "SDA", firstLine = "SCL"),
    WS2812("WS2812 LEDs", "Sensors and chips", "The data line of addressable LEDs, colours as #RRGGBB (or RRGGBBWW). Needs samples of 0.1 µs or shorter.", shortest = 0.3e-6),
    SENT("SENT", "Sensors and chips", "Car sensors (SAE J2716): the status, six data nibbles and the CRC of each message.", shortest = 10e-6),
    SWD("SWD", "Sensors and chips", "ARM debug port: requests, acknowledges and data words.", secondLine = "SWDIO", firstLine = "SWCLK"),
    PS2("PS/2", "Sensors and chips", "Keyboards and mice.", secondLine = "Data", firstLine = "Clock", shortest = 30e-6),
    WIEGAND("Wiegand", "Sensors and chips", "Card readers: facility and card number of the 26-bit format, the bits of any other.", secondLine = "D1", firstLine = "D0", shortest = 20e-6),
    QUADRATURE("Rotary encoder", "Sensors and chips", "Counts the edges of A and B with the direction (A first is +).", secondLine = "B", firstLine = "A"),
    DALI("DALI", "Building and rail", "Lighting control on the bus (16 V idle) or a receiver's pin.", shortest = 416e-6, invertLabel = "Idle low"),
    DCC("DCC (model railway)", "Building and rail", "The track signal (NMRA): locomotive address, speed and functions. Use the 10× probe.", shortest = 58e-6),
    RC5("IR RC-5", "Remote controls", "The output of an IR receiver module.", shortest = 889e-6, invertLabel = "Active high (the LED's own drive)"),
    RC6("IR RC-6", "Remote controls", "The output of an IR receiver module.", shortest = 444e-6, invertLabel = "Active high (the LED's own drive)"),
}

object Protocols {
    fun run(cfg: DecoderConfig.Custom, traces: Map<Int, DisplayTrace>): DecodeResult {
        val p = cfg.protocol
        val t = traces[cfg.channel] ?: return DecodeResult(emptyList(), note = "Turn CH${cfg.channel} on")
        val v = t.samples()
        val thr = cfg.threshold ?: Analysis.midLevel(v)
        if (p.secondLine != null) {
            val t2 = traces[3 - cfg.channel] ?: return DecodeResult(emptyList(), note = "Turn CH${3 - cfg.channel} on")
            val w = t2.samples()
            val thr2 = cfg.threshold ?: Analysis.midLevel(w)
            val clock = lazy { runs(v, t.t0, t.dt, thr) }
            val shortest = p.shortest ?: clock.value.drop(1).dropLast(1).minOfOrNull { it.width }
            val items = when (p) {
                Protocol.SMBUS -> SignalProtocols.smbus(Analysis.decodeI2c(v, w, t.t0, t.dt, thr, thr2) ?: emptyList())
                Protocol.SWD -> SignalProtocols.swd(clock.value, w, t.t0, t.dt, thr2)
                Protocol.PS2 -> SignalProtocols.ps2(clock.value, w, t.t0, t.dt, thr2)
                Protocol.WIEGAND -> SignalProtocols.wiegand(clock.value, runs(w, t2.t0, t2.dt, thr2))
                else -> SignalProtocols.quadrature(clock.value, runs(w, t2.t0, t2.dt, thr2))
            }
            return DecodeResult(items, note = tooCoarse(shortest, t.dt))
        }
        if (p.rates.isNotEmpty()) {
            val baud = cfg.baud ?: when (p.rates.size) {
                1 -> p.rates[0]
                else -> Decoding.rawBitRate(v, t.dt, thr)?.let { BusDecoders.snap(it, p.rates.toDoubleArray()) } ?: p.rates[p.rates.size / 2]
            }
            fun uart(parity: Int, stop: Double, invert: Boolean = cfg.invert) = Analysis.decodeUart(v, t.t0, t.dt, thr, baud, 8, parity, stop, invert) ?: emptyList()
            val char = 11 / baud
            val items = when (p) {
                Protocol.MODBUS -> listOf(0, 2, 1).map { SerialProtocols.modbus(uart(it, 1.0), char) }
                    .maxBy { r -> r.count { it.kind == DecodedKind.CHECKSUM && !it.parityError } * 1000 - r.count { it.parityError || it.framingError } }
                Protocol.DMX -> SerialProtocols.dmx(uart(0, 1.0))
                Protocol.MIDI -> SerialProtocols.midi(uart(0, 1.0))
                Protocol.NMEA -> SerialProtocols.nmea(uart(0, 1.0))
                Protocol.KLINE -> SerialProtocols.kline(uart(0, 1.0))
                Protocol.PROFIBUS -> SerialProtocols.profibus(uart(2, 1.0))
                Protocol.MBUS -> SerialProtocols.mbus(uart(2, 1.0))
                Protocol.SBUS -> SerialProtocols.sbus(uart(2, 1.0, !cfg.invert))
                else -> SerialProtocols.crsf(uart(0, 1.0), char)
            }
            return DecodeResult(items, baud, tooCoarse(1 / baud, t.dt))
        }
        val runs = runs(v, t.t0, t.dt, thr)
        val items = when (p) {
            Protocol.DSHOT -> SignalProtocols.dshot(runs, cfg.invert)
            Protocol.WS2812 -> SignalProtocols.ws2812(runs)
            Protocol.SENT -> SignalProtocols.sent(runs)
            Protocol.DALI -> SignalProtocols.dali(runs, cfg.invert)
            Protocol.DCC -> SignalProtocols.dcc(runs)
            Protocol.RC5 -> SignalProtocols.rc5(runs, activeLow = !cfg.invert)
            else -> SignalProtocols.rc6(runs, activeLow = !cfg.invert)
        }
        return DecodeResult(items, note = tooCoarse(p.shortest, t.dt))
    }

    /** A warning when [shortest] (a bit or a pulse, s) spans too few samples to be read well. */
    fun tooCoarse(shortest: Double?, dt: Double): String? {
        if (shortest == null || shortest <= 0 || dt <= 0) return null
        val n = shortest / dt
        return if (n < 3) "Only %.1f samples in the shortest pulse: use a faster time base or more points.".format(java.util.Locale.ROOT, n) else null
    }

    /** The stretches of [v] above and below [threshold], with interpolated edges and some hysteresis against noise. */
    internal fun runs(v: FloatArray, t0: Double, dt: Double, threshold: Float): List<Run> {
        val out = ArrayList<Run>()
        if (v.size < 2) return out
        var lo = v[0]
        var hi = v[0]
        for (x in v) {
            if (x < lo) lo = x
            if (x > hi) hi = x
        }
        val h = (hi - lo) * 0.08f
        var high = v[0] > threshold
        var start = t0
        for (i in 1 until v.size) {
            val x = v[i]
            if (if (high) x < threshold - h else x > threshold + h) {
                // The crossing of the threshold itself lies at or just before this sample.
                var k = i
                while (k > 1 && (v[k - 1] > threshold) != high) k--
                val a = v[k - 1]
                val b = v[k]
                val f = if (b != a) ((threshold - a) / (b - a)).toDouble().coerceIn(0.0, 1.0) else 0.5
                val at = t0 + (k - 1 + f) * dt
                out += Run(start, at, high)
                start = at
                high = !high
            }
        }
        out += Run(start, t0 + (v.size - 1) * dt, high)
        return out
    }

    internal fun text(from: Double, to: Double, s: String, bad: Boolean = false) = DecodedItem(from, to, 0, DecodedKind.TEXT, framingError = bad, note = s)

    internal fun check(b: DecodedItem, value: Int, ok: Boolean, note: String? = null) =
        b.copy(value = value, kind = DecodedKind.CHECKSUM, parityError = !ok, framingError = false, note = note)
}
