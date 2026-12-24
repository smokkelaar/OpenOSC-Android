package org.openosc.core.demo

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withTimeoutOrNull
import org.openosc.core.scope.Ladders
import org.openosc.core.scpi.Transport
import java.io.ByteArrayOutputStream
import java.util.Locale
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.random.Random

private const val DIODE_STEPS = 2048

/**
 * A simulated ZT703S that speaks the same SCPI subset as OpenOSC firmware, so the whole app
 * (and the tests) can run without hardware. All data is synthetic: CH1 is a 1 kHz sine with
 * a little harmonic distortion and noise, CH2 a 5 kHz pulse train with finite edges.
 */
class DemoInstrument(
    private val clock: () -> Long = { System.nanoTime() },
    private val random: Random = Random(1234),
) : Transport {
    override val description: String = "Demo instrument (simulated)"

    private val out = Channel<ByteArray>(Channel.UNLIMITED)
    private var pending: ByteArray? = null
    private var pendingAt = 0
    private val lineBuf = StringBuilder()
    @Volatile private var closed = false

    // ---------------------------------------------------------------- state
    private var timeScale = 500e-6
    private var triggerPos = 50.0
    private var trigSource = 1
    private var trigRising = true
    private var trigLevel = 0.0
    private var noiseReject = false
    private var trigMode = "EDGE"
    private var trigWhen = "ANY"
    private var trigTimeLow = 1e-6
    private var trigTimeHigh = 1e-3
    private var trigLevelLow = 0.5
    private var trigLevelHigh = 2.5
    private var vidStandard = "PAL"
    private var vidSync = "FIEL"
    private var vidLine = 1
    private var sweep = "AUTO"
    private var running = true
    private var singleArmed = false
    private var rollAllowed = true
    private var memDepth = 16384
    private val chOn = booleanArrayOf(true, true)
    private val chAc = booleanArrayOf(false, false)
    private val chProbe = doubleArrayOf(1.0, 1.0)
    private val chScale = doubleArrayOf(1.0, 1.0)
    private val chOffset = doubleArrayOf(0.0, -2.0)
    private var wavSource = 1
    private var wavStart = 1
    private var wavStop = 16384
    private var wavPoints = 0
    private var peakMode = false
    private var meanMode = false
    private var seq = 0L
    private var ese = 0
    private val errors = ArrayDeque<String>()
    private var held: Array<FloatArray>? = null
    private var parallel = false

    // DMM and generator
    private var dmmFunction = "VOLT"
    private var genShape = "SIN"
    private var genFreq = 1000.0
    private var genAmplitude = 3.3
    private var genDuty = 50.0
    private var genOn = false
    private var arbCodes = IntArray(0)
    private var levelProfile = "DED"
    private var tcType = "K"
    private var arbRate = 1000.0

    // Component tester simulation (DEMO:PART kind,senseOhms; the app sends it in demo mode only).
    private var demoPart: String? = null
    private var demoSense = 1000.0
    private var diodeTable: DoubleArray? = null

    val signalFrequency1 = 1000.0
    val signalFrequency2 = 5000.0

    // CH2's demo signal (DEMO:SIG2 PWM|UART|CAN|LIN or a Protocol's name): a bus for the protocol decoders.
    private var sig2 = "PWM"
    private var busBits: List<IntArray> = emptyList()
    private var busRate = 0.0
    private var busPeriod = 0.0
    private var busHigh = 3.3
    private var busLow = 0.0

    // A message of one of the phone's other decoders: on CH2, or on both channels when it has two lines.
    private var protocolSignal: ProtocolSignal? = null

    private fun setBus(kind: String) {
        sig2 = kind
        protocolSignal = org.openosc.core.analysis.Protocol.entries.firstOrNull { it.name == kind }?.let { ProtocolSignal.of(it) }
        if (protocolSignal != null) {
            busBits = emptyList()
            return
        }
        fun uart(bytes: List<Int>) = bytes.flatMap { b -> listOf(0) + List(8) { (b shr it) and 1 } + listOf(1) }
        when (kind) {
            "UART" -> {
                busRate = 115200.0
                busPeriod = 2e-3
                busBits = listOf(uart("Hello from OpenOSC\r\n".map { it.code }).toIntArray())
                busHigh = 3.3
                busLow = 0.0
            }
            "CAN" -> {
                // An OBD-II reply (engine speed), a body frame and an extended diagnostic request,
                // as CAN-H: 2.5 V recessive, 3.5 V dominant, logic 1 = recessive.
                busRate = 500e3
                busPeriod = 1e-3
                busBits = listOf(
                    org.openosc.core.analysis.BusDecoders.encodeCan(0x7E8, byteArrayOf(0x04, 0x41, 0x0C, 0x1A, 0xF8.toByte())),
                    org.openosc.core.analysis.BusDecoders.encodeCan(0x3B5, byteArrayOf(0x10, 0x00, 0x7F, 0x22)),
                    org.openosc.core.analysis.BusDecoders.encodeCan(0x18DB33F1, byteArrayOf(0x02, 0x01, 0x0D), extended = true),
                ).map { it.toIntArray() }
                busHigh = 2.5 // recessive
                busLow = 3.5 // dominant
            }
            "LIN" -> {
                // A LIN frame as seen on a transceiver's RX pin: break, sync, id 0x21, four data bytes.
                busRate = 19200.0
                busPeriod = 10e-3
                val pid = org.openosc.core.analysis.BusDecoders.linPid(0x21)
                val data = listOf(0x80, 0x3C, 0x00, 0x11)
                val chk = org.openosc.core.analysis.BusDecoders.linChecksum(data, pid)
                busBits = listOf((List(13) { 0 } + listOf(1) + uart(listOf(0x55, pid) + data + chk)).toIntArray())
                busHigh = 3.3
                busLow = 0.0
            }
            else -> {
                sig2 = "PWM"
                busBits = emptyList()
            }
        }
    }

    // CH1 on a car (DEMO:CAR REST|RUN|DIODE|CRANK|WHEEL|INJECTOR|INJWEAK|LAMBDA|LAZY|OFF) for the car checks.
    private var car = "OFF"

    // CH1 on a photodiode under a lamp (DEMO:LIGHT STEADY|CHEAP|PWM|OFF) for the flicker check.
    private var light = "OFF"

    // CH1 on an I²C clock at 100 kHz with these pull-ups on 200 pF (DEMO:I2C <ohms>|OFF), 0 = off.
    private var i2cPullUp = 0.0

    // CH1 and CH2 on a board's 3.3 and 1.8 V rails as it is switched on (DEMO:RAILS GOOD|DIP|OVER|OFF).
    private var rails = "OFF"

    // CH1 on an 18650 cell with a 2.2 Ω load switched on and off (DEMO:BATTERY ON|OFF).
    private var battery = false

    // CH1 on the shunt of a coil pulse tester (DEMO:COIL GOOD|SAT|OFF).
    private var coil = "OFF"

    // CH1 on the switch node of a 12 → 5 V buck at 500 kHz (DEMO:SMPS GOOD|DCM|SKIP|LOOP|OFF).
    private var smps = "OFF"

    // CH1 on a throttle position sensor swept by hand (DEMO:POT GOOD|WORN|OFF).
    private var pot = "OFF"

    // CH2 on the output of an amplifier fed with CH1's sine (DEMO:AMP GOOD|XOVER|CLIP|DC|OFF).
    private var amp = "OFF"

    // CH1 and CH2 on a brushless motor's phases A and B against C (DEMO:MOTOR GOOD|SHORT|OFF).
    private var motor = "OFF"

    // CH1 on a 230/12 V mains transformer (DEMO:MAINS CLEAN|FLAT|BAD|OFF).
    private var mains = "OFF"

    // CH1 on a 1 MHz clock (DEMO:CLOCK SSC|PJ|CLEAN|OFF): spread-spectrum, periodic jitter or clean.
    private var demoClock = "OFF"

    private fun carLevel(t: Double): Double {
        fun bridge(fe: Double, open: Boolean): Double {
            val a = sin(2 * PI * fe * t)
            val b = sin(2 * PI * fe * t - 2 * PI / 3)
            val c = sin(2 * PI * fe * t + 2 * PI / 3)
            return (if (open) max(b, c) else max(a, max(b, c))) - min(a, min(b, c))
        }
        val noise = 0.02 * random.nextGaussian()
        return noise + when (car) {
            "REST" -> 12.45
            "WHEEL" -> org.openosc.core.analysis.SpeedCheck.wheelSignal(t, 850.0, 60, 2, 3.0)
            "INJECTOR" -> org.openosc.core.analysis.CarSensors.injectorSignal(t)
            "INJWEAK" -> org.openosc.core.analysis.CarSensors.injectorSignal(t, weak = true)
            "IGNITION" -> org.openosc.core.analysis.Ignition.demoPrimary(t)
            "IGNWEAK" -> org.openosc.core.analysis.Ignition.demoPrimary(t, weak = true)
            "CAMCRANK", "CAMJUMP" -> org.openosc.core.analysis.CamCrank.demoCrank(t)
            "LAMBDA" -> org.openosc.core.analysis.CarSensors.lambdaSignal(t)
            "LAZY" -> org.openosc.core.analysis.CarSensors.lambdaSignal(t, lazy = true)
            // 0.27 is the healthy bridge's ripple in these units: scale it to 0.15 V.
            "RUN" -> 14.2 + (bridge(210.0, false) - 1.654) * 0.15 / 0.27
            "DIODE" -> 13.9 + (bridge(210.0, true) - 1.378) * 0.15 / 0.27
            "CRANK" -> when {
                t < 0 -> 12.6
                t < 1.4 -> {
                    // Four cylinders at 190 rpm, the third one weak.
                    val f = 190.0 / 60 * 2
                    val k = (t * f).toInt()
                    val ph = t * f - k
                    val depth = if (k % 4 == 2) 0.35 else 0.6
                    val dip = if (ph < 0.6) depth * (1 - kotlin.math.cos(2 * PI * ph / 0.6)) / 2 else 0.0
                    10.5 - 0.7 * exp(-t / 0.04) - dip
                }
                else -> 14.1 - 1.4 * exp(-(t - 1.4) / 0.25)
            }
            else -> 0.0
        }
    }

    /** The bus on CH2 at time [t]: one message per period, starting at t = 0 of each period. */
    private fun busLevel(t: Double, phase: Double): Double {
        val shifted = t + phase / (2 * PI) * busPeriod
        val k = floor(shifted / busPeriod).toLong()
        var x = shifted - k * busPeriod
        if (x < 0) x += busPeriod
        val bits = busBits[(((k % busBits.size) + busBits.size) % busBits.size).toInt()]
        val i = (x * busRate).toInt()
        val bit = if (i < bits.size) bits[i] else 1
        return (if (bit == 1) busHigh else busLow) + 0.015 * random.nextGaussian()
    }

    private val extras = DemoExtras({ clock() / 1_000_000 }, random, ::screenBmp, ::captureCsv)

    // ---------------------------------------------------------------- transport

    // Definite-length block arguments (#<d><len><bytes>) arrive in the middle of a line.
    private var blockDigits = -1
    private var blockLenText = StringBuilder()
    private var blockRemaining = 0
    private var blockOut = ByteArrayOutputStream()
    private var lastBlock: ByteArray? = null
    private var expectDigitCount = false

    override suspend fun write(data: ByteArray) {
        if (closed) throw java.io.IOException("closed")
        for (b in data) {
            val c = (b.toInt() and 0xFF).toChar()
            when {
                blockRemaining > 0 -> {
                    blockOut.write(b.toInt())
                    if (--blockRemaining == 0) lastBlock = blockOut.toByteArray()
                }
                expectDigitCount -> {
                    expectDigitCount = false
                    blockDigits = c.digitToIntOrNull() ?: 0
                    blockLenText.setLength(0)
                    if (blockDigits == 0) lineBuf.append("#0")
                }
                blockDigits > 0 -> {
                    blockLenText.append(c)
                    if (blockLenText.length == blockDigits) {
                        blockDigits = -1
                        blockRemaining = blockLenText.toString().toIntOrNull() ?: 0
                        blockOut = ByteArrayOutputStream()
                        if (blockRemaining == 0) lastBlock = ByteArray(0)
                        lineBuf.append("#BLOCK")
                    }
                }
                c == '#' && lineBuf.endsWith(" ") -> expectDigitCount = true
                c == '\n' -> {
                    val line = lineBuf.toString().trim()
                    lineBuf.setLength(0)
                    if (line.isNotEmpty()) for (part in line.split(';')) handle(part.trim())
                    lastBlock = null
                }
                c != '\r' -> lineBuf.append(c)
            }
        }
    }

    override suspend fun read(buffer: ByteArray): Int {
        if (closed) return -1
        var chunk = pending
        if (chunk == null) {
            chunk = withTimeoutOrNull(50) { out.receive() } ?: return 0
            pending = chunk
            pendingAt = 0
        }
        val n = min(buffer.size, chunk.size - pendingAt)
        System.arraycopy(chunk, pendingAt, buffer, 0, n)
        pendingAt += n
        if (pendingAt >= chunk.size) pending = null
        return n
    }

    override fun close() {
        closed = true
    }

    private fun reply(text: String) {
        out.trySend((text + "\n").toByteArray(Charsets.ISO_8859_1))
    }

    private fun replyBlock(payload: ByteArray) {
        val len = payload.size.toString().padStart(9, '0')
        val bos = ByteArrayOutputStream(payload.size + 16)
        bos.write("#9$len".toByteArray(Charsets.ISO_8859_1))
        bos.write(payload)
        bos.write('\n'.code)
        out.trySend(bos.toByteArray())
    }

    private fun error(code: Int, text: String) {
        if (errors.size < 16) errors.addLast("$code,\"$text\"")
    }

    private fun num(v: Double): String = String.format(Locale.ROOT, "%.6E", v)

    // ---------------------------------------------------------------- acquisition model

    private val maxRate = 250e6
    private val recordN: Int get() = memDepth

    /** Raw sample interval: the record covers at least two screens, at most at the maximum rate. */
    private fun sampleInterval(): Double = max(1.0 / maxRate, 20.0 * timeScale / recordN)

    private fun recordStart(): Double = -(triggerPos / 100.0) * recordN * sampleInterval()

    private fun yinc(ch: Int) = chScale[ch - 1] * 3.0 / 80.0

    /** CH1's own signal: a 1 V sine with 5 % of the third harmonic. */
    private fun sine1(t: Double, phase: Double): Double {
        val w = 2 * PI * signalFrequency1
        return 1.0 * sin(w * t + phase) + 0.05 * sin(3 * w * t + 3 * phase)
    }

    private fun signal(ch: Int, t: Double, phase: Double): Double {
        val p = protocolSignal
        if (p != null && (ch == 2 || p.twoLines)) return (if (p.high(t, second = ch == 2 && p.twoLines)) 3.3 else 0.0) + 0.015 * random.nextGaussian()
        return analogSignal(ch, t, phase)
    }

    private fun analogSignal(ch: Int, t: Double, phase: Double): Double = when (ch) {
        1 -> if (battery) {
            org.openosc.core.analysis.BatteryIr.demoCell(t + clock() / 1e9) + 0.02 * random.nextGaussian()
        } else if (coil != "OFF") {
            org.openosc.core.analysis.CoilSaturation.demoShunt(coil, t) + 0.003 * random.nextGaussian()
        } else if (pot != "OFF") {
            org.openosc.core.analysis.PotSweep.demoPot(pot, t + clock() / 1e9) + 0.01 * random.nextGaussian()
        } else if (smps != "OFF") {
            org.openosc.core.analysis.SwitchNode.demoNode(smps, t) + 0.03 * random.nextGaussian()
        } else if (motor != "OFF") {
            org.openosc.core.analysis.MotorCheck.demoLine(motor, 1, t) + 0.02 * random.nextGaussian()
        } else if (mains != "OFF") {
            org.openosc.core.analysis.MainsQuality.demoMains(mains, t + phase / (2 * PI * 50.0)) + 0.02 * random.nextGaussian()
        } else if (demoClock != "OFF") {
            org.openosc.core.analysis.Timing.demoClock(demoClock, t) + 0.01 * random.nextGaussian()
        } else if (rails != "OFF") {
            org.openosc.core.analysis.PowerUp.demoRail(rails, 1, t) + 0.01 * random.nextGaussian()
        } else if (i2cPullUp > 0) {
            org.openosc.core.analysis.I2cBus.clockSignal(t, 100e3, i2cPullUp) + 0.01 * random.nextGaussian()
        } else if (light != "OFF") {
            org.openosc.core.analysis.LightFlicker.lamp(light, t + phase / (2 * PI * 1000.0)) + 0.003 * random.nextGaussian()
        } else if (car != "OFF") carLevel(if (car == "CRANK" || car.startsWith("INJ") || car.startsWith("IGN") || car.startsWith("CAM")) t else t + phase / (2 * PI * 1000.0)) else {
            sine1(t, phase) + 0.01 * random.nextGaussian()
        }
        else -> if (motor != "OFF") {
            org.openosc.core.analysis.MotorCheck.demoLine(motor, 2, t) + 0.02 * random.nextGaussian()
        } else if (rails != "OFF") {
            org.openosc.core.analysis.PowerUp.demoRail(rails, 2, t) + 0.01 * random.nextGaussian()
        } else if (amp != "OFF") {
            org.openosc.core.analysis.AmpDistortion.demoOut(amp, sine1(t - 20e-6, phase)) + 0.02 * random.nextGaussian()
        } else if (car == "CAMCRANK" || car == "CAMJUMP") {
            org.openosc.core.analysis.CamCrank.demoCam(t, if (car == "CAMJUMP") 12.0 else 0.0) + 0.02 * random.nextGaussian()
        } else if (busBits.isNotEmpty()) busLevel(t, phase) else {
            val period = 1.0 / signalFrequency2
            var x = ((t + phase / (2 * PI) * period) / period) % 1.0
            if (x < 0) x += 1.0
            val duty = 0.3
            val edge = 0.01 // 1 % of the period per edge
            val v = when {
                x < edge -> x / edge
                x < duty -> 1.0
                x < duty + edge -> 1.0 - (x - duty) / edge
                else -> 0.0
            }
            3.3 * v + 0.015 * random.nextGaussian()
        }
    }

    /**
     * The part on the demo's component tester or impedance sweep: the generator (0..3.3 V sine)
     * drives it through the sense resistor; CH1 sits on the part and CH2 on the generator
     * output. FILTER is a two-pole 1 kHz low-pass for the Bode sweep instead: CH1 on its input
     * (the generator), CH2 on its output. AC coupling removes each channel's DC.
     */
    private fun partAcquire(part: String, n: Int, dt: Double, t0: Double): Array<FloatArray> {
        val w = 2 * PI * genFreq
        val r = demoSense
        val a = FloatArray(n)
        val b = FloatArray(n)
        if (part == "THRU" && genShape == "ARB" && arbCodes.isNotEmpty()) {
            // Both probes on the generator playing its table (the servo tester's pulses, say).
            val m = arbCodes.size
            for (i in 0 until n) {
                var x = ((t0 + i * dt) * genFreq) % 1.0
                if (x < 0) x += 1.0
                val v = arbCodes[(x * m).toInt().coerceIn(0, m - 1)] * 3.3 / 4000
                a[i] = (v + 0.004 * random.nextGaussian()).toFloat()
                b[i] = (v + 0.004 * random.nextGaussian()).toFloat()
            }
            return arrayOf(a, b)
        }
        if (part == "FILTER" || part == "THRU") {
            // Butterworth: H = 1 / (1 − x² + j·x/Q), x = f/1 kHz, Q = 0.707. THRU: both probes on the generator.
            val x = genFreq / 1000.0
            val re = 1 - x * x
            val im = x / 0.7071
            val mag = if (part == "THRU") 1.0 else 1 / hypot(re, im)
            val ph = if (part == "THRU") 0.0 else -atan2(im, re)
            val dcA = if (chAc[0]) 0.0 else 1.65
            val dcB = if (chAc[1]) 0.0 else 1.65
            for (i in 0 until n) {
                val t = t0 + i * dt
                a[i] = (dcA + 1.65 * sin(w * t) + 0.004 * random.nextGaussian()).toFloat()
                b[i] = (dcB + 1.65 * mag * sin(w * t + ph) + 0.004 * random.nextGaussian()).toFloat()
            }
            return arrayOf(a, b)
        }
        if (genShape == "SQU" && (part == "RES" || part == "CAP" || part == "IND")) return squareAcquire(part, n, dt, t0)
        if (part == "CABLE") return cableAcquire(n, dt, t0)
        // The part's impedance at the drive frequency and at DC (re, im in ohms).
        val (zr, zi) = partImpedance(part, w)
        val (z0r, _) = partImpedance(part, 0.0)
        // Divider share Z/(R+Z) as a phasor, and the DC share.
        val dr = r + zr
        val den = dr * dr + zi * zi
        val shRe = (zr * dr + zi * zi) / den
        val shIm = (zi * dr - zr * zi) / den
        val mag = hypot(shRe, shIm)
        val ph = atan2(shIm, shRe)
        val dc = if (z0r.isInfinite()) 1.0 else z0r / (r + z0r)
        val table = if (part == "DIODE") diodeTable ?: buildDiodeTable(r).also { diodeTable = it } else null
        for (i in 0 until n) {
            val t = t0 + i * dt
            val drive = 1.65 + 1.65 * sin(w * t)
            val v = if (table != null) lookup(table, drive) else 1.65 * dc + 1.65 * mag * sin(w * t + ph)
            a[i] = (v + 0.004 * random.nextGaussian()).toFloat()
            b[i] = (drive + 0.004 * random.nextGaussian()).toFloat()
        }
        if (chAc[0]) {
            val m = if (table != null) a.average().toFloat() else (1.65 * dc).toFloat()
            for (i in 0 until n) a[i] -= m
        }
        if (chAc[1]) for (i in 0 until n) b[i] -= 1.65f
        return arrayOf(a, b)
    }

    /**
     * A 0..3.3 V square from the generator through the sense resistor into a resistor, the 1 µF
     * capacitor (an RC low-pass, τ = R·C) or the 100 mH coil (τ = L / (R + 40 Ω)): the periodic
     * steady state of the first-order step response, so the RC step check has a real edge to fit.
     */
    private fun squareAcquire(part: String, n: Int, dt: Double, t0: Double): Array<FloatArray> {
        val r = demoSense
        val vh = 3.3
        val period = 1.0 / genFreq
        val half = period / 2
        val tau = when (part) {
            "CAP" -> r * 1e-6
            "IND" -> 0.1 / (r + 40.0)
            else -> 0.0
        }
        val q = if (tau > 0) exp(-half / tau) else 0.0
        // The state variable (capacitor voltage, or coil current scaled to volts across R + 40 Ω)
        // runs from lo to hi in the high half and back in the low half.
        val hi = vh / (1 + q)
        val lo = vh * q / (1 + q)
        val a = FloatArray(n)
        val b = FloatArray(n)
        for (i in 0 until n) {
            val t = t0 + i * dt
            var x = t % period
            if (x < 0) x += period
            val high = x < half
            val drive = if (high) vh else 0.0
            val state = when {
                tau <= 0 -> drive
                high -> vh - (vh - lo) * exp(-x / tau)
                else -> hi * exp(-(x - half) / tau)
            }
            val v = when (part) {
                "CAP" -> state
                "IND" -> drive - state * r / (r + 40.0) // the coil's voltage: drive minus the drop on R
                else -> drive * 1000.0 / (r + 1000.0)
            }
            a[i] = (v + 0.004 * random.nextGaussian()).toFloat()
            b[i] = (drive + 0.004 * random.nextGaussian()).toFloat()
        }
        if (chAc[0]) {
            val m = a.average().toFloat()
            for (i in 0 until n) a[i] -= m
        }
        if (chAc[1]) for (i in 0 until n) b[i] -= 1.65f
        return arrayOf(a, b)
    }

    /**
     * 30 m of open-ended 50 Ω coax (velocity factor 0.66) at CH1, fed by the generator's
     * square through 50 Ω (CH2 on the generator): the TDR check's demo. The sample clock is
     * not locked to the edge, so ETS fills in between samples.
     */
    private fun cableAcquire(n: Int, dt: Double, t0: Double): Array<FloatArray> {
        val period = 1.0 / genFreq
        val half = period / 2
        val jitter = random.nextDouble(-0.5, 0.5) * dt
        val a = FloatArray(n)
        val b = FloatArray(n)
        val open = org.openosc.core.analysis.TdrCheck.End.OPEN
        for (i in 0 until n) {
            val t = t0 + i * dt + jitter
            var x = t % period
            if (x < 0) x += period
            fun at(y: Double) = org.openosc.core.analysis.TdrCheck.inputVoltage(y, 30.0, 0.66, 50.0, 50.0, open, 3.3, 12e-9)
            val v = at(x) - at(x - half) + at(x + period - half) - at(x + period) // the previous falling edge's tail
            a[i] = (v + 0.004 * random.nextGaussian()).toFloat()
            b[i] = ((if (x < half) 3.3 else 0.0) + 0.004 * random.nextGaussian()).toFloat()
        }
        if (chAc[0]) {
            val m = a.average().toFloat()
            for (i in 0 until n) a[i] -= m
        }
        if (chAc[1]) for (i in 0 until n) b[i] -= 1.65f
        return arrayOf(a, b)
    }

    /**
     * Impedance of a demo part at angular frequency [w] (0 for DC): a 1 kΩ resistor, a 1 µF
     * capacitor, a 100 mH coil with 40 Ω winding, or a woofer (Re 6.4 Ω, Le 0.4 mH, Fs 55 Hz,
     * Qms 3.5, Qes 0.45) whose motional part is a parallel RLC.
     */
    private fun partImpedance(part: String, w: Double): Pair<Double, Double> = when (part) {
        "RES" -> 1000.0 to 0.0
        "CAP" -> if (w == 0.0) Double.POSITIVE_INFINITY to 0.0 else 0.0 to -1 / (w * 1e-6)
        "IND" -> 40.0 to w * 0.1
        "SPEAKER" -> {
            val re = 6.4
            if (w == 0.0) {
                re to 0.0
            } else {
                val ws = 2 * PI * 55.0
                val res = re * 3.5 / 0.45
                // Zmot = Res / (1 + j·Qms·(w/ws − ws/w))
                val y = 3.5 * (w / ws - ws / w)
                val d = 1 + y * y
                (re + res / d) to (w * 0.4e-3 - res * y / d)
            }
        }
        else -> 1e9 to 0.0
    }

    /** A silicon diode (Is 2.5 nA, n·Vt 50 mV) behind [r]: its voltage for drives of −4..4 V. */
    private fun buildDiodeTable(r: Double): DoubleArray = DoubleArray(DIODE_STEPS + 1) { k ->
        val vg = -4.0 + 8.0 * k / DIODE_STEPS
        var lo = min(0.0, vg)
        var hi = max(0.0, vg)
        repeat(60) {
            val mid = (lo + hi) / 2
            if (mid + r * 2.5e-9 * (exp(mid / 0.05) - 1) > vg) hi = mid else lo = mid
        }
        (lo + hi) / 2
    }

    private fun lookup(table: DoubleArray, vg: Double): Double {
        val x = ((vg + 4.0) / 8.0 * DIODE_STEPS).coerceIn(0.0, DIODE_STEPS - 1e-9)
        val k = x.toInt()
        val f = x - k
        return table[k] * (1 - f) + table[k + 1] * f
    }

    /** One new acquisition in volts for both channels, aligned on the trigger at t = 0. */
    private fun acquire(): Array<FloatArray> {
        val n = recordN
        val dt = sampleInterval()
        val t0 = recordStart()
        val part = demoPart
        if (part != null && genOn) return partAcquire(part, n, dt, t0)
        val wall = clock() / 1e9
        val jitter = random.nextDouble(-0.5, 0.5) * dt // the sample clock is not locked to the signal
        // Phase that puts the trigger source's crossing of the level at t = 0.
        val phase = DoubleArray(2)
        if (trigSource == 1) {
            val a = (trigLevel / 1.0).coerceIn(-0.99, 0.99)
            phase[0] = if (trigRising) asin(a) else PI - asin(a)
            phase[1] = (wall * 2 * PI * 0.37) % (2 * PI)
        } else {
            phase[1] = 0.0
            phase[0] = (wall * 2 * PI * 0.21) % (2 * PI)
        }
        val out = Array(2) { c ->
            val ch = c + 1
            val ac = chAc[c]
            FloatArray(n) { i ->
                val t = t0 + i * dt + jitter
                // The amplifier's output follows its input on CH1, so it shares CH1's phase.
                var v = signal(ch, t, if (ch == 2 && amp != "OFF") phase[0] else phase[c])
                if (ac && ch == 2) v -= 3.3 * 0.3
                v.toFloat()
            }
        }
        if (glitchFrames > 0) {
            // A short spike on CH1 somewhere in the right half of the screen, well above the signal.
            glitchFrames--
            val at = n / 2 + random.nextInt(n / 4)
            val len = (n / 400).coerceAtLeast(3)
            val top = out[0].max()
            val bottom = out[0].min()
            for (i in at until minOf(n, at + len)) out[0][i] = top + 0.7f * (top - bottom)
        }
        return out
    }

    /** DEMO:GLITCH n: the next n frames carry a spike on CH1 (for the odd-frame hunter). */
    private var glitchFrames = 0

    private fun currentRecord(): Array<FloatArray> {
        val h = held
        if (!running && h != null && h[0].size == recordN) return h
        val a = acquire()
        seq++
        held = a
        if (singleArmed || sweep == "SING") {
            running = false
            singleArmed = false
        }
        return a
    }

    private fun code(ch: Int, v: Float): Int {
        val yi = yinc(ch)
        val yorg = chOffset[ch - 1] / yi
        return (v / yi + yorg + 128).roundToInt().coerceIn(0, 255)
    }

    private fun preamble(ch: Int, type: Int, points: Int, xinc: Double, xorig: Double): String {
        val yi = yinc(ch)
        return "0,$type,$points,1,${num(xinc)},${num(xorig)},0,${num(yi)},${num(chOffset[ch - 1] / yi)},128"
    }

    private fun frameBlock(rec: Array<FloatArray>, startIdx: Int, stopIdx: Int, points: Int, withMean: Boolean = meanMode): ByteArray {
        val n = recordN
        val first = (startIdx - 1).coerceIn(0, n - 1)
        val last = (stopIdx - 1).coerceIn(first, n - 1)
        val count = last - first + 1
        val stride = if (points in 1 until count) ceil(count.toDouble() / points).toInt() else 1
        val mean = withMean && stride > 1
        val peak = (peakMode || mean) && stride > 1
        val outN = if (stride > 1) ceil(count.toDouble() / stride).toInt() else count
        val dt = sampleInterval()
        val xorig = recordStart() + first * dt
        val enabled = (1..2).filter { chOn[it - 1] }
        val head = StringBuilder()
        head.append("$seq,${enabled.size}\n")
        for (ch in enabled) head.append("CHAN$ch,${preamble(ch, if (mean) 2 else if (peak) 1 else 0, outN, dt * stride, xorig)}\n")
        val bos = ByteArrayOutputStream(head.length + outN * 2 * enabled.size)
        bos.write(head.toString().toByteArray(Charsets.ISO_8859_1))
        for (ch in enabled) {
            val v = rec[ch - 1]
            for (k in 0 until outN) {
                val a = first + k * stride
                val b = min(last, a + stride - 1)
                if (peak) {
                    var lo = Float.MAX_VALUE
                    var hi = -Float.MAX_VALUE
                    var sum = 0
                    for (i in a..b) {
                        lo = min(lo, v[i])
                        hi = max(hi, v[i])
                        if (mean) sum += code(ch, v[i]) - 128
                    }
                    bos.write(code(ch, lo))
                    bos.write(code(ch, hi))
                    if (mean) {
                        val m = sum * 256 / (b - a + 1)
                        bos.write(m and 0xFF)
                        bos.write(m shr 8 and 0xFF)
                    }
                } else {
                    bos.write(code(ch, v[a]))
                }
            }
        }
        return bos.toByteArray()
    }

    private fun envelopeBlock(rec: Array<FloatArray>, buckets: Int): ByteArray {
        val n = recordN
        val b = buckets.coerceIn(100, n)
        val stride = ceil(n.toDouble() / b).toInt()
        val outN = ceil(n.toDouble() / stride).toInt()
        val enabled = (1..2).filter { chOn[it - 1] }
        val dt = sampleInterval()
        val head = StringBuilder("$seq,${enabled.size}\n")
        for (ch in enabled) head.append("CHAN$ch,${preamble(ch, 1, outN, dt * stride, recordStart())}\n")
        val bos = ByteArrayOutputStream()
        bos.write(head.toString().toByteArray(Charsets.ISO_8859_1))
        for (ch in enabled) {
            val v = rec[ch - 1]
            for (k in 0 until outN) {
                val a = k * stride
                val e = min(n - 1, a + stride - 1)
                var lo = Float.MAX_VALUE
                var hi = -Float.MAX_VALUE
                for (i in a..e) {
                    lo = min(lo, v[i])
                    hi = max(hi, v[i])
                }
                bos.write(code(ch, lo))
                bos.write(code(ch, hi))
            }
        }
        return bos.toByteArray()
    }

    private fun measurements(rec: Array<FloatArray>, ch: Int): String {
        val v = rec[ch - 1]
        val first = (wavStart - 1).coerceIn(0, v.size - 1)
        val last = (wavStop - 1).coerceIn(first, v.size - 1)
        var lo = Double.MAX_VALUE
        var hi = -Double.MAX_VALUE
        var sum = 0.0
        var sq = 0.0
        for (i in first..last) {
            lo = min(lo, v[i].toDouble())
            hi = max(hi, v[i].toDouble())
            sum += v[i]
            sq += v[i].toDouble() * v[i]
        }
        val n = (last - first + 1).toDouble()
        val mean = sum / n
        val rms = sqrt(sq / n)
        val f = if (ch == 1) signalFrequency1 else signalFrequency2
        val duty = if (ch == 1) 50.0 else 30.0
        return listOf(
            num(f), num(hi - lo), num(rms), num(1 / f), num(mean), num(lo), num(hi),
            num(sqrt(max(0.0, sq / n - mean * mean))), num(duty), "NAN", "NAN", num(f), num(hi - lo), num(hi), num(lo), "0", "EDGE",
        ).joinToString(",")
    }

    // ---------------------------------------------------------------- command handling

    private fun handle(raw: String) {
        if (raw.isEmpty()) return
        val sp = raw.indexOf(' ')
        val header = (if (sp < 0) raw else raw.substring(0, sp)).uppercase().removePrefix(":")
        val arg = if (sp < 0) "" else raw.substring(sp + 1).trim()
        val query = header.endsWith("?")
        val h = header.removeSuffix("?")
        fun dArg(): Double? = arg.trim().uppercase().let { a ->
            val mult = when {
                a.endsWith("MV") -> 1e-3
                a.endsWith("US") -> 1e-6
                a.endsWith("NS") -> 1e-9
                a.endsWith("MS") -> 1e-3
                else -> 1.0
            }
            a.trimEnd('V', 'S', 'U', 'N', 'M').toDoubleOrNull()?.times(mult)
        }
        fun bArg(): Boolean? = when (arg.uppercase()) {
            "1", "ON" -> true
            "0", "OFF" -> false
            else -> null
        }
        val chMatch = Regex("^CHAN(\\d)(:.*)$").find(h)
        if (chMatch != null) {
            val ch = chMatch.groupValues[1].toInt()
            if (ch !in 1..2) {
                error(-114, "Header suffix out of range")
                if (query) reply("NAN")
                return
            }
            channel(ch, chMatch.groupValues[2].removePrefix(":"), query, ::dArg, ::bArg, arg)
            return
        }
        when (h) {
            "*IDN" -> reply("OpenOSC,ZT703S (demo),DEMO0001,demo")
            "*CLS" -> errors.clear()
            "*RST" -> Unit
            "*OPC" -> if (query) reply("1")
            "*ESE" -> if (query) reply(ese.toString()) else ese = arg.toIntOrNull() ?: 0
            "SYST:ERR" -> reply(errors.removeFirstOrNull() ?: "0,\"No error\"")
            "SYST:CAP" -> reply(
                "MODEL=ZT703S,FW=demo,CHAN=2,REC=$memDepth,GEN=DAC,DMM=6000,INTL=SEL,PAR=1," +
                    "DATA=WAVE;ENV;VIEW;MEAS;BODE;BODECTL,CAL=ZERO;GAIN",
            )
            "SYST:PAR" -> if (query) reply(if (parallel) "1" else "0") else parallel = bArg() ?: parallel
            "SYST:REM" -> reply("0")
            "RUN" -> {
                running = true
                singleArmed = sweep == "SING" // As on the meter: RUN arms another single capture.
            }
            "STOP" -> running = false
            "SING" -> {
                sweep = "SING" // The meter stays in Single until another sweep is chosen.
                running = true
                singleArmed = true
            }
            "TFOR", "TRIG:FORC" -> seq++
            "AUT", "AUTO", "AUTOSCALE" -> {
                timeScale = 500e-6
                chScale[0] = 0.5
                chScale[1] = 1.0
                chOffset[0] = 0.0
                chOffset[1] = -1.5
                triggerPos = 50.0
                trigLevel = 0.0
                trigSource = 1
                if (demoPart != null && genOn) {
                    // A part on the generator's 0..3.3 V: both traces centred, two periods on screen.
                    val raw = 0.1 / genFreq
                    val decade = Math.pow(10.0, floor(kotlin.math.log10(raw)))
                    timeScale = doubleArrayOf(1.0, 2.0, 5.0, 10.0).first { it * decade >= raw * 0.9999 } * decade
                    chOffset[0] = -1.65
                    chOffset[1] = -1.65
                    trigLevel = 1.65
                }
            }
            "TIM:SCAL" -> if (query) reply(num(timeScale)) else dArg()?.let {
                if (it < 1e-8 || it > 20) error(-222, "Data out of range") else timeScale = it
            }
            "TIM:OFFS" -> if (query) reply(num((0.5 - triggerPos / 100.0) * 10 * timeScale)) else dArg()?.let {
                triggerPos = (50.0 - it / (10 * timeScale) * 100.0).coerceIn(0.0, 100.0)
            }
            "TRIG:POS" -> if (query) reply(num(triggerPos)) else dArg()?.let { triggerPos = it.coerceIn(0.0, 100.0) }
            "TRIG:STAT" -> reply(
                when {
                    !running -> "STOP"
                    rolling() -> "RUN"
                    sweep == "AUTO" -> "AUTO"
                    else -> "TD"
                },
            )
            "TRIG:SWE", "TRIG:EDGE:SWE" -> if (query) reply(sweep) else sweep = when (arg.uppercase().take(4)) {
                "NORM" -> "NORM"
                "SING" -> "SING"
                else -> "AUTO"
            }
            "TRIG:EDGE:SOUR" -> if (query) reply("CHAN$trigSource") else arg.uppercase().removePrefix("CHAN").toIntOrNull()?.let {
                if (it in 1..2 && chOn[it - 1]) trigSource = it else error(-221, "Settings conflict")
            }
            "TRIG:EDGE:SLOP" -> if (query) reply(if (trigRising) "POS" else "NEG") else trigRising = !arg.uppercase().startsWith("NEG")
            "TRIG:EDGE:LEV" -> if (query) reply(num(trigLevel)) else dArg()?.let { trigLevel = it }
            "TRIG:EDGE:NREJ" -> if (query) reply(if (noiseReject) "1" else "0") else noiseReject = bArg() ?: noiseReject
            "TRIG:MODE" -> if (query) reply(trigMode) else arg.uppercase().take(4).let { m ->
                trigMode = when (m) {
                    "EDGE" -> "EDGE"
                    "PULS" -> "PULS"
                    "RUNT" -> "RUNT"
                    "SLOP" -> "SLOP"
                    "VID", "VIDE" -> "VID"
                    else -> {
                        error(-224, "Illegal parameter value")
                        trigMode
                    }
                }
            }
            "TRIG:WHEN" -> if (query) reply(trigWhen) else trigWhen = arg.uppercase().let { a ->
                listOf("ANY", "LESS", "GRE", "INS", "OUTS").firstOrNull { a.startsWith(it.take(3)) } ?: trigWhen
            }
            "TRIG:TIME:LOW" -> if (query) reply(num(trigTimeLow)) else dArg()?.let { trigTimeLow = it }
            "TRIG:TIME:UPP" -> if (query) reply(num(trigTimeHigh)) else dArg()?.let { trigTimeHigh = it }
            "TRIG:LEV:LOW" -> if (query) reply(num(trigLevelLow)) else dArg()?.let { trigLevelLow = it }
            "TRIG:LEV:HIGH" -> if (query) reply(num(trigLevelHigh)) else dArg()?.let { trigLevelHigh = it }
            "TRIG:POL" -> if (query) reply(if (trigRising) "POS" else "NEG") else trigRising = !arg.uppercase().startsWith("NEG")
            "TRIG:VID:STAN" -> if (query) reply(vidStandard) else vidStandard = if (arg.uppercase().startsWith("NTSC")) "NTSC" else "PAL"
            "TRIG:VID:SYNC" -> if (query) reply(vidSync) else vidSync = arg.uppercase().let { a ->
                listOf("FIEL", "ODD", "EVEN", "ALIN", "LINE").firstOrNull { a.startsWith(it) } ?: vidSync
            }
            "TRIG:VID:LINE" -> if (query) reply(vidLine.toString()) else arg.toIntOrNull()?.let { vidLine = it }
            "ACQ:MDEP" -> if (query) reply(recordN.toString()) else dArg()?.let { memDepth = it.toInt().coerceIn(1024, 65536) }
            "ACQ:ROLL" -> if (query) reply(if (rollAllowed) "1" else "0") else rollAllowed = bArg() ?: rollAllowed
            "ACQ:INT" -> if (query) reply("0")
            "ACQ:INT:STAT" -> reply("0,0")
            "ACQ:PROG" -> reply("0,$seq,0,0")
            "ACQ:SRAT" -> reply(num(1.0 / sampleInterval()))
            "ACQ:FRAM" -> reply(seq.toString())
            "MEAS:FCNT" -> reply(num(if (trigSource == 1) signalFrequency1 else signalFrequency2))
            "MEAS:FCNT:QUAL" -> reply("CLEAN,0")
            "ACQ:SETT" -> reply(
                listOf(
                    num(timeScale), num((0.5 - triggerPos / 100.0) * 10 * timeScale), "CHAN$trigSource",
                    if (trigRising) "POS" else "NEG", num(trigLevel), if (noiseReject) "1" else "0", num(triggerPos),
                    recordN.toString(), if (rollAllowed) "1" else "0", "0",
                    *channelFields(1), *channelFields(2),
                    trigMode, trigWhen, num(trigTimeLow), num(trigTimeHigh), num(trigLevelLow), num(trigLevelHigh),
                ).joinToString("|"),
            )
            "ACQ:STAT" -> {
                val stat = when {
                    !running -> "STOP"
                    rolling() -> "RUN"
                    sweep == "AUTO" -> "AUTO"
                    else -> "TD"
                }
                reply(
                    listOf(
                        stat, sweep, num(1.0 / sampleInterval()), "0,0", "0,$seq,0,0",
                        num(signalFrequency1), num(signalFrequency2), "CLEAN,0", "0",
                    ).joinToString("|"),
                )
            }
            "WAV:MODE", "WAV:FORM" -> Unit
            "WAV:SOUR" -> if (query) reply("CHAN$wavSource") else arg.uppercase().removePrefix("CHAN").toIntOrNull()?.let { wavSource = it }
            "WAV:STAR" -> if (query) reply(wavStart.toString()) else arg.toIntOrNull()?.let { wavStart = it }
            "WAV:STOP" -> if (query) reply(wavStop.toString()) else arg.toIntOrNull()?.let { wavStop = it }
            "WAV:POIN" -> if (query) reply(wavPoints.toString()) else arg.toIntOrNull()?.let { wavPoints = max(0, it) }
            "WAV:POIN:MODE" -> if (query) {
                reply(if (meanMode) "MEAN" else if (peakMode) "PEAK" else "STR")
            } else {
                peakMode = arg.uppercase().startsWith("PEAK")
                meanMode = arg.uppercase().startsWith("MEAN")
            }
            "WAV:SNAP" -> Unit
            "WAV:SEQ" -> reply(seq.toString())
            "WAV:PRE" -> {
                val n = recordN
                val dt = sampleInterval()
                if (wavPoints == 0) {
                    reply(preamble(wavSource, 0, n, dt, recordStart()))
                } else {
                    val count = wavStop - wavStart + 1
                    val stride = max(1, ceil(count.toDouble() / wavPoints).toInt())
                    reply(preamble(wavSource, if (stride == 1) 0 else if (meanMode) 2 else if (peakMode) 1 else 0, ceil(count.toDouble() / stride).toInt(), dt * stride, recordStart() + (wavStart - 1) * dt))
                }
            }
            "WAV:FRAM" -> {
                if (chOn.none { it }) {
                    error(-230, "Data corrupt or stale")
                    reply("NAN")
                } else if (wavStart < 1 || wavStop > recordN || wavStop < wavStart) {
                    error(-222, "Data out of range")
                    reply("NAN")
                } else {
                    replyBlock(frameBlock(currentRecord(), wavStart, wavStop, wavPoints))
                }
            }
            "WAV:ENV" -> replyBlock(envelopeBlock(held ?: currentRecord(), arg.toIntOrNull() ?: 1500))
            "WAV:VIEW" -> replyBlock(frameBlock(held ?: currentRecord(), wavStart, wavStop, arg.toIntOrNull() ?: 320, withMean = false))
            "WAV:MEAS" -> reply(measurements(held ?: currentRecord(), wavSource))
            // DMM (parallel mode or DMM profile)
            "DMM:FUNC", "FUNC" -> reply("\"$dmmFunction\"")
            "DMM:MEAS", "DMM:READ", "DMM:FETC", "MEAS", "READ" -> reply(num(dmmReading()))
            "DMM:AUTO" -> if (query) reply("1")
            "DMM:RANG" -> if (query) reply("1")
            "SYST:DMM:RES" -> reply("0,${num(dmmReading())},0,NAN,0,1,1,0,0,$seq,0")
            "SOUR:FUNC" -> if (query) reply(genShape) else genShape = arg.uppercase().take(3).let { if (it == "POS") "POS" else it }
            "SOUR:ARB:DATA" -> if (query) {
                val bb = java.nio.ByteBuffer.allocate(arbCodes.size * 2).order(java.nio.ByteOrder.LITTLE_ENDIAN)
                arbCodes.forEach { bb.putShort(it.toShort()) }
                replyBlock(bb.array())
            } else {
                val blk = lastBlock
                if (blk == null) {
                    error(-104, "Data type error")
                } else if (blk.size % 2 != 0 || blk.size / 2 !in 2..1024) {
                    error(-223, "Too much data")
                } else {
                    val bb = java.nio.ByteBuffer.wrap(blk).order(java.nio.ByteOrder.LITTLE_ENDIAN)
                    val codes = IntArray(blk.size / 2) { bb.short.toInt() }
                    if (codes.any { it !in 0..4095 }) error(-222, "Data out of range") else arbCodes = codes
                }
            }
            "SOUR:ARB:POIN" -> reply(arbCodes.size.toString())
            "DEMO:SIG2" -> if (query) reply(sig2) else setBus(arg.trim().uppercase())
            "DEMO:I2C" -> if (query) reply(num(i2cPullUp)) else i2cPullUp = arg.trim().toDoubleOrNull()?.coerceIn(100.0, 1e6) ?: 0.0
            "DEMO:BATTERY" -> if (query) reply(if (battery) "ON" else "OFF") else battery = arg.trim().uppercase() == "ON"
            "DEMO:COIL" -> if (query) reply(coil) else coil = arg.trim().uppercase().takeIf { it in listOf("GOOD", "SAT") } ?: "OFF"
            "DEMO:AMP" -> if (query) reply(amp) else amp = arg.trim().uppercase().takeIf { it in listOf("GOOD", "XOVER", "CLIP", "DC") } ?: "OFF"
            "DEMO:POT" -> if (query) reply(pot) else pot = arg.trim().uppercase().takeIf { it in listOf("GOOD", "WORN") } ?: "OFF"
            "DEMO:SMPS" -> if (query) reply(smps) else smps = arg.trim().uppercase().takeIf { it in listOf("GOOD", "DCM", "SKIP", "LOOP") } ?: "OFF"
            "DEMO:MOTOR" -> if (query) reply(motor) else motor = arg.trim().uppercase().takeIf { it in listOf("GOOD", "SHORT") } ?: "OFF"
            "DEMO:MAINS" -> if (query) reply(mains) else mains = arg.trim().uppercase().takeIf { it in listOf("CLEAN", "FLAT", "BAD") } ?: "OFF"
            "DEMO:CLOCK" -> if (query) reply(demoClock) else demoClock = arg.trim().uppercase().takeIf { it in listOf("SSC", "PJ", "CLEAN") } ?: "OFF"
            "DEMO:RAILS" -> if (query) reply(rails) else rails = arg.trim().uppercase().takeIf { it in listOf("GOOD", "DIP", "OVER") } ?: "OFF"
            "DEMO:LIGHT" -> if (query) reply(light) else light = arg.trim().uppercase().takeIf { it in listOf("STEADY", "CHEAP", "PWM") } ?: "OFF"
            "DEMO:CAR" -> if (query) reply(car) else car = arg.trim().uppercase().takeIf { it in listOf("REST", "RUN", "DIODE", "CRANK", "WHEEL", "INJECTOR", "INJWEAK", "IGNITION", "IGNWEAK", "CAMCRANK", "CAMJUMP", "LAMBDA", "LAZY") } ?: "OFF"
            "DEMO:GLITCH" -> if (query) reply(glitchFrames.toString()) else glitchFrames = arg.trim().toIntOrNull()?.coerceIn(0, 100) ?: 1
            "DEMO:PART" -> if (query) reply(demoPart ?: "OFF") else {
                val parts = arg.split(',').map { it.trim().uppercase() }
                demoPart = parts[0].takeIf { it in listOf("RES", "CAP", "IND", "DIODE", "SPEAKER", "FILTER", "THRU", "CABLE") }
                parts.getOrNull(1)?.toDoubleOrNull()?.takeIf { it > 0 }?.let { demoSense = it }
                diodeTable = null
            }
            "SOUR:LEV:PROF" -> if (query) reply(levelProfile) else levelProfile = arg.uppercase().take(4).let { if (it == "DEDI") "DED" else it }
            "SYST:DMM:TEMP:TYPE" -> if (query) reply(tcType) else arg.trim().uppercase().let { t ->
                if (t.length == 1 && t[0] in "BEJKNRST") tcType = t else error(-224, "Illegal parameter value")
            }
            "SOUR:ARB:SOUR" -> reply(if (arbCodes.isEmpty()) "NONE" else "REM")
            "SOUR:ARB:SRAT" -> if (query) reply(num(arbRate)) else dArg()?.let { arbRate = it }
            "SOUR:FREQ" -> if (query) reply(num(genFreq)) else dArg()?.let { genFreq = it.coerceIn(0.1, 10e6) }
            "SOUR:VOLT" -> if (query) reply(num(genAmplitude)) else dArg()?.let { genAmplitude = it.coerceIn(0.0, 3.3) }
            "SOUR:PULS:DCYC" -> if (query) reply(num(genDuty)) else dArg()?.let { genDuty = it.coerceIn(1.0, 99.0) }
            "OUTP" -> if (query) reply(if (genOn) "1" else "0") else genOn = bArg() ?: genOn
            else -> {
                if (extras.handle(h, query, arg, ::reply, ::replyBlock, ::error)) return
                if (h.startsWith("DMM:CONF:") || h.startsWith("CONF:")) {
                    dmmFunction = when {
                        h.contains("VOLT:AC") -> "VOLT AC"
                        h.contains("VOLT") -> "VOLT"
                        h.contains("CURR:AC") -> "CURR AC"
                        h.contains("CURR") -> "CURR"
                        h.contains("RES") -> "RES"
                        h.contains("CONT") -> "CONT"
                        h.contains("DIOD") -> "DIOD"
                        h.contains("CAP") -> "CAP"
                        h.contains("TEMP") -> "TEMP"
                        else -> dmmFunction
                    }
                    return
                }
                error(-113, "Undefined header")
                if (query) reply("NAN")
            }
        }
    }

    /** The instrument's screen as the firmware sends it for DISP:DATA?: a 320×240 24-bit BMP. */
    private fun screenBmp(): ByteArray {
        val w = 320
        val hgt = 240
        val px = IntArray(w * hgt) { 0x101418 }
        fun dot(x: Int, y: Int, c: Int) {
            if (x in 0 until w && y in 0 until hgt) px[y * w + x] = c
        }
        val top = 20
        val plotH = 200
        for (x in 0 until w) for (y in top until top + plotH) {
            if (x % 32 == 0 || (y - top) % 25 == 0) px[y * w + x] = 0x2A3440
        }
        val rec = held ?: currentRecord()
        val colors = intArrayOf(0xFFD54F, 0x4DD0E1)
        for (c in 0..1) {
            if (!chOn[c]) continue
            val v = rec[c]
            val perDiv = chScale[c]
            var lastY = -1
            for (x in 0 until w) {
                val i = (x.toLong() * v.size / w).toInt()
                val y = top + plotH / 2 - ((v[i] + chOffset[c]) / perDiv * 25).roundToInt()
                val yc = y.coerceIn(top, top + plotH - 1)
                if (lastY >= 0) {
                    for (yy in min(lastY, yc)..max(lastY, yc)) dot(x, yy, colors[c])
                } else {
                    dot(x, yc, colors[c])
                }
                lastY = yc
            }
        }
        for (x in 0 until w) for (y in 0 until top) px[y * w + x] = 0x1B2430
        for (x in 0 until w) for (y in top + plotH until hgt) px[y * w + x] = 0x1B2430
        val rowBytes = w * 3
        val size = 54 + rowBytes * hgt
        val bmp = java.nio.ByteBuffer.allocate(size).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        bmp.put('B'.code.toByte()).put('M'.code.toByte()).putInt(size).putInt(0).putInt(54)
        bmp.putInt(40).putInt(w).putInt(hgt).putShort(1).putShort(24).putInt(0).putInt(rowBytes * hgt)
        bmp.putInt(2835).putInt(2835).putInt(0).putInt(0)
        for (y in hgt - 1 downTo 0) {
            for (x in 0 until w) {
                val c = px[y * w + x]
                bmp.put((c and 0xFF).toByte()).put((c shr 8 and 0xFF).toByte()).put((c shr 16 and 0xFF).toByte())
            }
        }
        return bmp.array()
    }

    /** A waveform export as the instrument writes it to CAPTURES. */
    private fun captureCsv(): String {
        val rec = held ?: currentRecord()
        val dt = sampleInterval()
        val t0 = recordStart()
        val sb = StringBuilder("time_s,ch1_V,ch2_V\n")
        val step = max(1, rec[0].size / 2000)
        var i = 0
        while (i < rec[0].size) {
            sb.append(String.format(Locale.ROOT, "%.9e,%.4f,%.4f\n", t0 + i * dt, rec[0][i], rec[1][i]))
            i += step
        }
        return sb.toString()
    }

    private fun rolling() = rollAllowed && timeScale >= 0.2 && sweep == "AUTO"

    private fun dmmReading(): Double {
        val noise = random.nextGaussian()
        return when (dmmFunction) {
            "VOLT" -> 3.2984 + 0.0004 * noise
            "VOLT AC" -> 229.7 + 0.2 * noise
            "CURR" -> 0.01523 + 0.00002 * noise
            "CURR AC" -> 0.2351 + 0.0003 * noise
            "RES" -> 4698.0 + 1.5 * noise
            "CONT" -> 0.8 + 0.05 * abs(noise)
            "DIOD" -> 0.6312 + 0.0005 * noise
            "CAP" -> 100.4e-9 + 0.1e-9 * noise
            "TEMP" -> 23.4 + 0.05 * noise
            else -> 0.0
        }
    }

    private fun channelFields(ch: Int): Array<String> = arrayOf(
        if (chOn[ch - 1]) "1" else "0", if (chAc[ch - 1]) "AC" else "DC", num(chProbe[ch - 1]), num(chScale[ch - 1]), num(chOffset[ch - 1]),
    )

    private fun channel(ch: Int, sub: String, query: Boolean, dArg: () -> Double?, bArg: () -> Boolean?, arg: String) {
        val i = ch - 1
        when (sub) {
            "DISP" -> if (query) reply(if (chOn[i]) "1" else "0") else bArg()?.let {
                chOn[i] = it
                if (!chOn[trigSource - 1]) trigSource = if (chOn[0]) 1 else 2
            }
            "COUP" -> if (query) reply(if (chAc[i]) "AC" else "DC") else chAc[i] = arg.uppercase().startsWith("AC")
            // As the firmware: the range stays, so V/div and offset follow the probe factor.
            "PROB" -> if (query) reply(num(chProbe[i])) else dArg()?.let {
                if (it !in listOf(1.0, 10.0, 100.0)) {
                    error(-222, "Data out of range")
                } else {
                    val ratio = it / chProbe[i]
                    chProbe[i] = it
                    chScale[i] *= ratio
                    chOffset[i] *= ratio
                }
            }
            // Only the meter's ranges (VoltageRanges times the probe); anything else is refused.
            "SCAL" -> if (query) reply(num(chScale[i])) else dArg()?.let {
                val mv = it / chProbe[i] * 1000
                if (Ladders.VOLT_RANGES_MV.none { r -> abs(r - mv) <= 1e-6 * r }) error(-222, "Data out of range") else chScale[i] = it
            }
            "OFFS" -> if (query) reply(num(chOffset[i])) else dArg()?.let { chOffset[i] = it.coerceIn(-4 * chScale[i], 4 * chScale[i]) }
            "FCNT" -> reply(num(if (ch == 1) signalFrequency1 else signalFrequency2))
            else -> {
                error(-113, "Undefined header")
                if (query) reply("NAN")
            }
        }
    }

    private fun Random.nextGaussian(): Double {
        // Box-Muller.
        val u1 = nextDouble().coerceAtLeast(1e-12)
        val u2 = nextDouble()
        return sqrt(-2.0 * kotlin.math.ln(u1)) * kotlin.math.cos(2 * PI * u2)
    }

    @Suppress("unused")
    private fun floorInt(v: Double) = floor(v).toInt()
}
