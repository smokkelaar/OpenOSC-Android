package org.openosc.core.analysis

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin
import kotlin.math.sqrt

enum class ComponentKind(val label: String) {
    OPEN("Open"), SHORT("Short"), RESISTOR("Resistor"), CAPACITOR("Capacitor"), INDUCTOR("Inductor"),
    DIODE("Diode"), ZENER("Zener / back-to-back diodes"), NONLINEAR("Non-linear"), UNKNOWN("—"),
}

/** What the curve tracer makes of a voltage/current pair. */
data class ComponentReport(
    val kind: ComponentKind,
    /** |Z| of the fundamental, ohms. */
    val impedance: Double?,
    /** Phase of the current against the voltage, degrees (+ capacitive, − inductive). */
    val phaseDeg: Double?,
    val resistance: Double?,
    val capacitance: Double?,
    val inductance: Double?,
    /** Forward voltage of a diode, volts. */
    val forwardVoltage: Double?,
    /** Distortion of the current against a pure sine, 0..1: high for diodes. */
    val nonlinearity: Double,
)

/**
 * A component tester with the generator and both channels: the generator drives a sine
 * through a sense resistor into the part, and [analyze] takes the voltage across the part and
 * the voltage across the sense resistor (current = V / R); [analyzeNodes] works from the two
 * node voltages the meter can see. The phone classifies the curve and works out R, C or L,
 * or a diode's forward voltage.
 */
object CurveTracer {
    fun analyze(v: FloatArray, vSense: FloatArray, dt: Double, frequency: Double, senseOhms: Double): ComponentReport? {
        val n = minOf(v.size, vSense.size)
        if (n < 32 || dt <= 0 || frequency <= 0 || senseOhms <= 0) return null
        // Whole periods only, so the DFT bin sits exactly on the drive frequency.
        val perPeriod = 1.0 / (frequency * dt)
        val periods = (n / perPeriod).toInt()
        val m = if (periods >= 1) (periods * perPeriod).toInt().coerceAtMost(n) else n
        val i = DoubleArray(m) { vSense[it] / senseOhms }
        val vv = DoubleArray(m) { v[it].toDouble() }
        val vMean = vv.average()
        val iMean = i.average()
        val vPk = vv.maxOf { abs(it - vMean) }
        val iPk = i.maxOf { abs(it - iMean) }

        // Fundamental phasors, and the distortion of both signals from their harmonics 2..7
        // (broadband noise and ADC steps barely touch these bins, a diode's clipping does).
        val w = 2 * PI * frequency * dt
        val (vr, vi) = phasor(vv, m, w)
        val (ir, ii) = phasor(i, m, w)
        val vAmp = 2 * hypot(vr, vi) / m
        val iAmp = 2 * hypot(ir, ii) / m
        val nonlin = maxOf(distortion(vv, m, w, vAmp), distortion(i, m, w, iAmp))

        // Open: almost no current. Short: almost no voltage across the part.
        val drive = vPk + iPk * senseOhms
        if (drive <= 0) return null
        if (iPk * senseOhms < 0.02 * drive) return ComponentReport(ComponentKind.OPEN, null, null, null, null, null, null, nonlin)
        if (vPk < 0.02 * drive) return ComponentReport(ComponentKind.SHORT, vAmp / iAmp.coerceAtLeast(1e-12), null, null, null, null, null, nonlin)

        var phase = Math.toDegrees(atan2(ii, ir) - atan2(vi, vr))
        while (phase > 180) phase -= 360
        while (phase < -180) phase += 360
        val z = if (iAmp > 0) vAmp / iAmp else null

        if (nonlin > 0.15) {
            // Diode-like: the current flows on one side only (or both, for zeners in series).
            var posI = 0.0
            var negI = 0.0
            for (k in 0 until m) {
                val c = i[k]
                if (c > 0) posI = maxOf(posI, c) else negI = maxOf(negI, -c)
            }
            val oneSided = minOf(posI, negI) < 0.2 * maxOf(posI, negI)
            // Forward voltage: where the current first reaches 10 % of its peak.
            val forwardSign = if (posI >= negI) 1.0 else -1.0
            val peak = maxOf(posI, negI)
            var vf: Double? = null
            var best = Double.MAX_VALUE
            for (k in 0 until m) {
                val c = i[k] * forwardSign
                if (c >= 0.1 * peak && abs(vv[k]) < best) {
                    best = abs(vv[k])
                    vf = abs(vv[k])
                }
            }
            val kind = if (oneSided) ComponentKind.DIODE else if (vf != null && vf > 1.0) ComponentKind.ZENER else ComponentKind.NONLINEAR
            return ComponentReport(kind, z, phase, null, null, null, vf, nonlin)
        }
        val zz = z ?: return ComponentReport(ComponentKind.UNKNOWN, null, phase, null, null, null, null, nonlin)
        val wRad = 2 * PI * frequency
        val rad = Math.toRadians(phase)
        // Z = |Z| e^{-jφ} with φ the current's lead: series R and X.
        val r = zz * cos(rad)
        val x = -zz * sin(rad)
        return when {
            abs(phase) < 20 -> ComponentReport(ComponentKind.RESISTOR, zz, phase, r, null, null, null, nonlin)
            phase >= 20 -> ComponentReport(ComponentKind.CAPACITOR, zz, phase, r.takeIf { it > 0.05 * zz }, 1 / (wRad * abs(x)), null, null, nonlin)
            else -> ComponentReport(ComponentKind.INDUCTOR, zz, phase, r.takeIf { it > 0.05 * zz }, null, abs(x) / wRad, null, nonlin)
        }
    }

    /**
     * The common-ground wiring of the meter: the generator drives the part through the sense
     * resistor, CH1 sits on the part (to COM) and CH2 on the generator output, so the current
     * is (CH2 − CH1) / R.
     */
    fun analyzeNodes(vPart: FloatArray, vDrive: FloatArray, dt: Double, frequency: Double, senseOhms: Double): ComponentReport? {
        val n = minOf(vPart.size, vDrive.size)
        return analyze(vPart.copyOf(n), FloatArray(n) { vDrive[it] - vPart[it] }, dt, frequency, senseOhms)
    }

    /** The V–I curve for drawing (volts, amps), thinned to at most [maxPoints]. */
    fun curve(vPart: FloatArray, vDrive: FloatArray, senseOhms: Double, maxPoints: Int = 800): Pair<FloatArray, FloatArray> {
        val n = minOf(vPart.size, vDrive.size)
        val step = maxOf(1, n / maxPoints)
        val count = (n + step - 1) / step
        val x = FloatArray(count)
        val y = FloatArray(count)
        for (k in 0 until count) {
            val j = k * step
            x[k] = vPart[j]
            y[k] = ((vDrive[j] - vPart[j]) / senseOhms).toFloat()
        }
        return x to y
    }

    private fun phasor(x: DoubleArray, m: Int, w: Double): Pair<Double, Double> {
        var re = 0.0
        var im = 0.0
        for (k in 0 until m) {
            re += x[k] * cos(w * k)
            im -= x[k] * sin(w * k)
        }
        return re to im
    }

    private fun distortion(x: DoubleArray, m: Int, w: Double, fundamental: Double): Double {
        var harm = 0.0
        for (h in 2..7) {
            val (re, im) = phasor(x, m, w * h)
            val a = 2 * hypot(re, im) / m
            harm += a * a
        }
        val total = harm + fundamental * fundamental
        return if (total > 0) sqrt(harm / total) else 0.0
    }
}

/**
 * Steadies the readout over the last [size] frames: the kind most of them agree on, and the
 * median of each value among those.
 */
class ComponentAverager(private val size: Int = 8) {
    private val recent = ArrayDeque<ComponentReport>()

    fun clear() = recent.clear()

    fun add(r: ComponentReport): ComponentReport {
        recent.addLast(r)
        while (recent.size > size) recent.removeFirst()
        val kind = recent.groupingBy { it.kind }.eachCount().maxByOrNull { it.value }!!.key
        val same = recent.filter { it.kind == kind }
        fun med(f: (ComponentReport) -> Double?): Double? {
            val v = same.mapNotNull(f).sorted()
            return if (v.isEmpty()) null else if (v.size % 2 == 1) v[v.size / 2] else (v[v.size / 2 - 1] + v[v.size / 2]) / 2
        }
        return ComponentReport(
            kind, med { it.impedance }, med { it.phaseDeg }, med { it.resistance }, med { it.capacitance },
            med { it.inductance }, med { it.forwardVoltage }, med { it.nonlinearity } ?: 0.0,
        )
    }
}
