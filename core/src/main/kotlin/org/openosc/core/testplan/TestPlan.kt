package org.openosc.core.testplan

import org.openosc.core.dmm.MeterFunction
import org.openosc.core.dmm.StableDetector
import org.openosc.core.dsp.Measurement
import org.openosc.core.dsp.MeasurementSet
import org.openosc.core.scope.Units
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max

enum class StepKind { METER, SCOPE, CHECK }

/**
 * One step of a test procedure: a meter reading or a scope measurement that must land
 * between [min] and [max] (either may be open), or a question the person answers (CHECK).
 */
data class TestStep(
    val kind: StepKind,
    val name: String,
    /** METER: the function the meter is switched to for this step; null keeps the current one. */
    val function: MeterFunction? = null,
    /** SCOPE: the channel and measurement. */
    val channel: Int = 1,
    val measurement: Measurement? = null,
    val min: Double? = null,
    val max: Double? = null,
) {
    val unit: String get() = when (kind) {
        StepKind.METER -> function?.unit ?: ""
        StepKind.SCOPE -> measurement?.unit ?: ""
        StepKind.CHECK -> ""
    }

    fun pass(v: Double): Boolean = (min == null || v >= min) && (max == null || v <= max)

    fun limits(): String = when {
        kind == StepKind.CHECK -> "yes / no"
        min != null && max != null -> "${Units.format(min, unit, 4)} … ${Units.format(max, unit, 4)}"
        min != null -> "≥ ${Units.format(min, unit, 4)}"
        max != null -> "≤ ${Units.format(max, unit, 4)}"
        else -> "any value"
    }

    /** What the step reads, e.g. "Meter V DC" or "CH1 Freq". */
    fun source(): String = when (kind) {
        StepKind.METER -> "Meter " + (function?.label ?: "")
        StepKind.SCOPE -> "CH$channel " + (measurement?.label ?: "")
        StepKind.CHECK -> "Check"
    }.trim()
}

data class TestPlan(val name: String, val steps: List<TestStep>)

data class StepResult(val index: Int, val value: Double?, val pass: Boolean?, val atMs: Long, val note: String = "")

/**
 * Test procedures as plain text, one step per line, so they can be written in any editor or
 * sent in a chat:
 * ```
 * # Power board
 * METER VDC 4.9 5.1 | 5 V rail at TP1
 * METER OHM - 1 | Ground continuity
 * SCOPE CH1 FREQ 990 1010 | Clock at TP4
 * CHECK | Power LED is on
 * ```
 * Limits take SI prefixes (4k7, 100m, 2.5M); "-" leaves one open. The first comment line
 * names the plan.
 */
object TestPlanText {
    data class Parsed(val plan: TestPlan, val errors: List<String>)

    val EXAMPLE = """
        # Example: 5 V board
        METER VDC 4.75 5.25 | 5 V rail at TP1
        METER VDC 3.2 3.4 | 3.3 V rail at TP2
        METER OHM - 2 | Ground continuity, connector to TP0
        SCOPE CH1 FREQ 7.9M 8.1M | Crystal at TP4
        SCOPE CH1 VPP 2.5 - | Clock swing at TP4
        CHECK | Power LED lights
    """.trimIndent()

    fun parse(text: String): Parsed {
        var name = "Test plan"
        var named = false
        val steps = ArrayList<TestStep>()
        val errors = ArrayList<String>()
        for ((n, raw) in text.lines().withIndex()) {
            val line = raw.trim()
            if (line.isEmpty()) continue
            if (line.startsWith("#")) {
                if (!named) {
                    name = line.trimStart('#').trim().ifEmpty { name }
                    named = true
                }
                continue
            }
            val head = line.substringBefore('|').trim()
            val label = line.substringAfter('|', "").trim()
            val f = head.split(Regex("\\s+"))
            fun lim(s: String?): Double? = if (s == null || s == "-" || s == "*") null else Units.parse(s)
            fun bad(msg: String) = errors.add("Line ${n + 1}: $msg")
            when (f[0].uppercase()) {
                "METER", "DMM" -> {
                    val fn = f.getOrNull(1)?.let { function(it) }
                    if (f.size < 2 || fn == null) {
                        bad("meter function (VDC, VAC, ADC, AAC, OHM, CONT, DIODE, CAP, TEMP) missing")
                        continue
                    }
                    if (f.getOrNull(2)?.let { it != "-" && lim(it) == null } == true || f.getOrNull(3)?.let { it != "-" && lim(it) == null } == true) {
                        bad("limits must be numbers or -")
                        continue
                    }
                    steps += TestStep(StepKind.METER, label.ifEmpty { fn.label }, function = fn, min = lim(f.getOrNull(2)), max = lim(f.getOrNull(3)))
                }
                "SCOPE" -> {
                    val ch = f.getOrNull(1)?.uppercase()?.removePrefix("CH")?.toIntOrNull()
                    val m = f.getOrNull(2)?.let { measurement(it) }
                    if (ch == null || ch !in 1..2 || m == null) {
                        bad("expected SCOPE CH1|CH2 <measurement> <min> <max>")
                        continue
                    }
                    if (f.getOrNull(3)?.let { it != "-" && lim(it) == null } == true || f.getOrNull(4)?.let { it != "-" && lim(it) == null } == true) {
                        bad("limits must be numbers or -")
                        continue
                    }
                    steps += TestStep(StepKind.SCOPE, label.ifEmpty { "CH$ch ${m.label}" }, channel = ch, measurement = m, min = lim(f.getOrNull(3)), max = lim(f.getOrNull(4)))
                }
                "CHECK", "ASK" -> steps += TestStep(StepKind.CHECK, label.ifEmpty { f.drop(1).joinToString(" ").ifEmpty { "Check" } })
                else -> bad("starts with METER, SCOPE or CHECK")
            }
        }
        return Parsed(TestPlan(name, steps), errors)
    }

    fun format(plan: TestPlan): String = buildString {
        append("# ").append(plan.name).append('\n')
        for (s in plan.steps) {
            fun num(v: Double?) = v?.let { String.format(Locale.ROOT, "%.6g", it) } ?: "-"
            when (s.kind) {
                StepKind.METER -> append("METER ${s.function?.name ?: "VDC"} ${num(s.min)} ${num(s.max)} | ${s.name}")
                StepKind.SCOPE -> append("SCOPE CH${s.channel} ${s.measurement?.name ?: "FREQ"} ${num(s.min)} ${num(s.max)} | ${s.name}")
                StepKind.CHECK -> append("CHECK | ${s.name}")
            }
            append('\n')
        }
    }

    private fun function(s: String): MeterFunction? {
        val u = s.uppercase()
        return MeterFunction.entries.firstOrNull { it.name == u } ?: when (u) {
            "V", "VOLT", "DCV" -> MeterFunction.VDC
            "ACV" -> MeterFunction.VAC
            "A", "DCA", "CURR" -> MeterFunction.ADC
            "ACA" -> MeterFunction.AAC
            "R", "RES", "OHMS", "Ω" -> MeterFunction.OHM
            "BEEP" -> MeterFunction.CONT
            "DIOD", "D" -> MeterFunction.DIODE
            "C", "F" -> MeterFunction.CAP
            "T", "°C" -> MeterFunction.TEMP
            else -> null
        }
    }

    private fun measurement(s: String): Measurement? {
        val u = s.uppercase().replace("-", "_")
        return Measurement.entries.firstOrNull { it.name == u || it.label.uppercase() == s.uppercase() } ?: when (u) {
            "F", "FREQUENCY" -> Measurement.FREQ
            "AMPL", "AMP" -> Measurement.AMPLITUDE
            "AVG", "AVERAGE" -> Measurement.MEAN
            "ACRMS" -> Measurement.AC_RMS
            else -> null
        }
    }
}

/**
 * Runs a test plan hands-free: each step locks in once its reading has settled (like the
 * meter's AutoHold), judges it against the limits and moves on. The next step of the same
 * kind waits until the probes moved, so one test point is never counted twice.
 */
class TestRun(val plan: TestPlan, private val clock: () -> Long = System::currentTimeMillis) {
    private val results = arrayOfNulls<StepResult>(plan.steps.size)
    var index = 0
        private set
    private var detector = StableDetector()
    private var holdOff: Pair<StepKind, Double>? = null

    init {
        detector = detectorFor(current)
    }

    val current: TestStep? get() = plan.steps.getOrNull(index)

    /** The step waits for the probes to leave the previous test point before it reads. */
    val waitingForMove: Boolean get() = !detector.isArmed
    val done: Boolean get() = index >= plan.steps.size
    fun results(): List<StepResult?> = results.toList()
    val passed: Int get() = results.count { it?.pass == true }
    val failed: Int get() = results.count { it?.pass == false }
    val skipped: Int get() = results.count { it != null && it.pass == null }

    /** A meter reading; returns the step's result when it locked in. */
    fun offerMeter(function: MeterFunction?, value: Double?, overload: Boolean): StepResult? {
        val s = current ?: return null
        if (s.kind != StepKind.METER) return null
        if (s.function != null && function != s.function) return null
        val v = if (overload) null else value
        return detector.offer(v)?.let { record(it, "") }
    }

    /** The scope's measurements of a frame; returns the step's result when it locked in. */
    fun offerScope(measurements: Map<Int, MeasurementSet>): StepResult? {
        val s = current ?: return null
        if (s.kind != StepKind.SCOPE) return null
        val v = measurements[s.channel]?.get(s.measurement ?: return null)
        return detector.offer(v)?.let { record(it, "") }
    }

    /** The answer to a CHECK step (or a manual verdict on any step). */
    fun answer(pass: Boolean): StepResult? {
        current ?: return null
        return record(null, if (pass) "yes" else "no", pass)
    }

    fun skip(): StepResult? {
        current ?: return null
        return record(null, "skipped", null)
    }

    /** Back to the previous step, clearing its result. */
    fun back() {
        if (index == 0) return
        index--
        results[index] = null
        holdOff = null
        detector = detectorFor(current)
    }

    private fun record(v: Double?, note: String, verdict: Boolean? = v?.let { current!!.pass(it) }): StepResult {
        val s = current!!
        val r = StepResult(index, v, verdict, clock(), note)
        results[index] = r
        holdOff = if (v != null) s.kind to v else null
        index++
        detector = detectorFor(current)
        return r
    }

    private fun detectorFor(s: TestStep?): StableDetector {
        if (s == null || s.kind == StepKind.CHECK) return StableDetector()
        // Volts and amps near zero mean lifted probes; ohms and continuity read open as overload.
        val ref = max(abs(s.min ?: 0.0), abs(s.max ?: 0.0))
        val zeroIsOpen = s.kind == StepKind.SCOPE || s.function in setOf(MeterFunction.VDC, MeterFunction.VAC, MeterFunction.ADC, MeterFunction.AAC)
        val floor = if (zeroIsOpen && ref > 0) ref * 0.02 else 1e-9
        val d = if (s.kind == StepKind.SCOPE) StableDetector(window = 5, relTol = 0.01, zeroFloor = floor) else StableDetector(zeroFloor = floor)
        holdOff?.let { (kind, v) -> if (kind == s.kind) d.holdAt(v) }
        return d
    }

    fun csv(zone: ZoneId = ZoneId.systemDefault()): String = buildString {
        val iso = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss", Locale.ROOT)
        append("plan,").append(csvText(plan.name)).append('\n')
        append("step,name,source,limits,value,unit,result,time,note\n")
        for ((i, s) in plan.steps.withIndex()) {
            val r = results[i]
            append(i + 1).append(',').append(csvText(s.name)).append(',').append(csvText(s.source())).append(',').append(csvText(s.limits())).append(',')
            append(r?.value?.let { String.format(Locale.ROOT, "%.6g", it) } ?: "").append(',').append(s.unit).append(',')
            append(
                when {
                    r == null -> "not run"
                    r.pass == true -> "PASS"
                    r.pass == false -> "FAIL"
                    else -> "SKIPPED"
                },
            ).append(',')
            append(r?.let { iso.format(Instant.ofEpochMilli(it.atMs).atZone(zone)) } ?: "").append(',').append(csvText(r?.note ?: "")).append('\n')
        }
        append("summary,").append("$passed passed $failed failed $skipped skipped").append('\n')
    }

    private fun csvText(s: String) = if (s.any { it == ',' || it == '"' || it == '\n' }) "\"" + s.replace("\"", "\"\"") + "\"" else s
}
