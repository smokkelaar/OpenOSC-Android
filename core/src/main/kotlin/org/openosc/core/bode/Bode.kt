package org.openosc.core.bode

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.openosc.core.proto.Lists
import org.openosc.core.scpi.InOrder
import org.openosc.core.scpi.ScpiSession
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.pow

/** One measured frequency. Gain and phase are null when the point flags mark them invalid. */
data class BodePoint(val freq: Double, val gainDb: Double?, val phaseDeg: Double?, val flags: Int)

/** BODE:STAT?: `state,points,measured,sweep`. */
data class BodeStatus(val state: String, val points: Int, val measured: Int, val sweep: Long) {
    val running: Boolean get() = state == "RUN"
}

data class BodeData(val status: BodeStatus, val points: List<BodePoint>)

/** One row of the instrument's Bode setup (BODE:CONT). */
data class BodeSetupRow(val key: String, val label: String, val options: List<String>, val index: Int)

object BodeParser {
    /** The gain is valid when none of these flag bits is set. */
    const val INVALID_GAIN = 0x3F7

    /** Phase additionally needs CH2 to be strong enough. */
    const val WEAK_CH2 = 0x08

    fun status(s: String?): BodeStatus? {
        val f = s?.trim()?.split(',') ?: return null
        if (f.size < 4) return null
        return BodeStatus(
            f[0].trim().uppercase(),
            f[1].trim().toIntOrNull() ?: return null,
            f[2].trim().toIntOrNull() ?: return null,
            f[3].trim().toLongOrNull() ?: return null,
        )
    }

    /** BODE:DATA?: the status line and LF, then 16-byte little-endian rows (f, dB, deg as float32, flags as uint32). */
    fun data(block: ByteArray?): BodeData? {
        val b = block ?: return null
        val nl = b.indexOf('\n'.code.toByte())
        if (nl < 0) return null
        val st = status(String(b, 0, nl, Charsets.ISO_8859_1)) ?: return null
        val buf = ByteBuffer.wrap(b, nl + 1, b.size - nl - 1).order(ByteOrder.LITTLE_ENDIAN)
        val n = minOf(st.measured, buf.remaining() / 16)
        val points = ArrayList<BodePoint>(n)
        repeat(n) {
            val f = buf.float.toDouble()
            val g = buf.float.toDouble()
            val p = buf.float.toDouble()
            val flags = buf.int
            val gainOk = flags and INVALID_GAIN == 0 && g.isFinite()
            val phaseOk = gainOk && flags and WEAK_CH2 == 0 && p.isFinite()
            if (f.isFinite() && f > 0) points += BodePoint(f, if (gainOk) g else null, if (phaseOk) p else null, flags)
        }
        return BodeData(st, points)
    }
}

enum class FilterKind(val label: String) {
    LOW_PASS("Low-pass"), HIGH_PASS("High-pass"), BAND_PASS("Band-pass"), BAND_STOP("Band-stop"), FLAT("Flat"), UNKNOWN("—")
}

/** What the phone reads from a sweep: bandwidth, roll-off and stability margins. */
data class BodeSummary(
    val kind: FilterKind,
    val peakDb: Double,
    val peakHz: Double,
    val lowCornerHz: Double?,
    val highCornerHz: Double?,
    /** Roll-off past the corner, dB per decade (negative falls). */
    val slopeDbPerDecade: Double?,
    /** Filter order estimated from the slope (20 dB/decade per pole). */
    val order: Int?,
    val unityGainHz: Double?,
    /** 180° plus the phase at the 0 dB crossing. */
    val phaseMarginDeg: Double?,
    /** For a single pole: the RC time constant 1/(2π fc). */
    val timeConstant: Double?,
)

object BodeAnalysis {
    fun analyze(points: List<BodePoint>): BodeSummary? {
        val g = points.filter { it.gainDb != null }.sortedBy { it.freq }
        if (g.size < 3) return null
        val peak = g.maxBy { it.gainDb!! }
        val peakDb = peak.gainDb!!
        val ref = peakDb - 3.0
        val iPeak = g.indexOf(peak)
        var high: Double? = null
        for (i in iPeak until g.size - 1) {
            if (g[i].gainDb!! >= ref && g[i + 1].gainDb!! < ref) {
                high = interpLog(g[i], g[i + 1], ref)
                break
            }
        }
        var low: Double? = null
        for (i in iPeak downTo 1) {
            if (g[i].gainDb!! >= ref && g[i - 1].gainDb!! < ref) {
                low = interpLog(g[i - 1], g[i], ref)
                break
            }
        }
        val first = g.first().gainDb!!
        val last = g.last().gainDb!!
        val kind = when {
            low == null && high == null -> if (peakDb - minOf(first, last) < 3) FilterKind.FLAT else FilterKind.UNKNOWN
            low != null && high != null -> FilterKind.BAND_PASS
            high != null -> FilterKind.LOW_PASS
            else -> FilterKind.HIGH_PASS
        }.let { k ->
            // A notch: both ends high, a deep dip in the middle.
            val min = g.minBy { it.gainDb!! }
            if (k != FilterKind.BAND_PASS && first > min.gainDb!! + 10 && last > min.gainDb + 10 && min != g.first() && min != g.last()) {
                FilterKind.BAND_STOP
            } else {
                k
            }
        }
        val slope = when (kind) {
            FilterKind.LOW_PASS, FilterKind.BAND_PASS -> high?.let { fc -> slopeOver(g, fc * 3, Double.MAX_VALUE) }
            FilterKind.HIGH_PASS -> low?.let { fc -> slopeOver(g, 0.0, fc / 3) }
            else -> null
        }
        val order = slope?.let { s -> (abs(s) / 20.0).let { o -> if (o >= 0.6) Math.round(o).toInt() else null } }
        var unity: Double? = null
        var margin: Double? = null
        // A 0 dB crossing only means something for a loop or amplifier with real gain; a
        // passive filter hovering around 0 dB in its passband would give noise.
        if (peakDb >= 3.0) for (i in 0 until g.size - 1) {
            val a = g[i]
            val b = g[i + 1]
            if (a.gainDb!! >= 0 && b.gainDb!! < 0) {
                unity = interpLog(a, b, 0.0)
                val pa = a.phaseDeg
                val pb = b.phaseDeg
                if (pa != null && pb != null) {
                    val t = (a.gainDb - 0.0) / (a.gainDb - b.gainDb)
                    margin = 180.0 + (pa + (pb - pa) * t)
                }
                break
            }
        }
        val fc = if (kind == FilterKind.LOW_PASS) high else if (kind == FilterKind.HIGH_PASS) low else null
        val tau = if (order == 1 && fc != null) 1.0 / (2 * Math.PI * fc) else null
        return BodeSummary(kind, peakDb, peak.freq, low, high, slope, order, unity, margin, tau)
    }

    /** Frequency where the gain crosses [level], interpolated on a log-frequency axis. */
    private fun interpLog(a: BodePoint, b: BodePoint, level: Double): Double {
        val ga = a.gainDb!!
        val gb = b.gainDb!!
        if (ga == gb) return a.freq
        val t = (ga - level) / (ga - gb)
        val la = log10(a.freq)
        val lb = log10(b.freq)
        return 10.0.pow(la + (lb - la) * t)
    }

    /** Least-squares slope of gain against log10(f) between two frequencies, dB per decade. */
    private fun slopeOver(g: List<BodePoint>, fMin: Double, fMax: Double): Double? {
        val sel = g.filter { it.freq in fMin..fMax }
        if (sel.size < 3) return null
        val xs = sel.map { log10(it.freq) }
        val ys = sel.map { it.gainDb!! }
        val mx = xs.average()
        val my = ys.average()
        var num = 0.0
        var den = 0.0
        for (i in xs.indices) {
            num += (xs[i] - mx) * (ys[i] - my)
            den += (xs[i] - mx) * (xs[i] - mx)
        }
        return if (den > 0) num / den else null
    }

    fun toCsv(points: List<BodePoint>): String = buildString {
        append("frequency_Hz,gain_dB,phase_deg,flags\n")
        for (p in points) {
            append(p.freq).append(',').append(p.gainDb ?: "").append(',').append(p.phaseDeg ?: "").append(',').append(p.flags).append('\n')
        }
    }
}

/**
 * The instrument's Bode analyser (SYST:CAP? DATA BODE, control with BODECTL). The meter
 * sweeps its generator and measures CH1 (input) against CH2 (output); the phone polls
 * the progress, pulls the points and analyses them.
 */
class BodeControl(private val session: ScpiSession, private val scope: CoroutineScope) {
    private val _status = MutableStateFlow<BodeStatus?>(null)
    private val _data = MutableStateFlow<BodeData?>(null)
    private val _setup = MutableStateFlow<List<BodeSetupRow>>(emptyList())
    private val _message = MutableStateFlow<String?>(null)
    val status: StateFlow<BodeStatus?> = _status
    val data: StateFlow<BodeData?> = _data
    val setup: StateFlow<List<BodeSetupRow>> = _setup
    val message: StateFlow<String?> = _message
    private var job: Job? = null
    private var have = ""
    private val setupLock = Mutex()
    @Volatile private var setupWanted = 0

    /** Actions and rows reach the meter in the order they were given (OPEN before RUN). */
    private val orders = InOrder(scope) { _message.value = it.message }

    fun start(intervalMs: Long = 500) {
        if (job?.isActive == true) return
        job = scope.launch {
            loadSetupNow()
            while (isActive) {
                try {
                    val st = BodeParser.status(session.query("BODE:STAT?"))
                    _status.value = st
                    if (st != null) {
                        val key = "${st.sweep},${st.measured}"
                        if (st.measured > 0 && key != have) {
                            val d = BodeParser.data(session.queryBlock("BODE:DATA?", 5000))
                            if (d != null) {
                                _data.value = d
                                have = "${d.status.sweep},${d.status.measured}"
                            }
                        }
                    } else {
                        _message.value = "This firmware does not answer BODE:STAT?"
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    _message.value = e.message
                }
                delay(intervalMs)
            }
        }
    }

    fun stop() {
        job?.cancel()
        job = null
    }

    /** OPEN, RUN, STOP, SETUP, PLOT, RESULTS, SAVECSV or EXIT. */
    fun action(name: String) {
        orders.submit {
            val errs = session.commandResult("BODE:ACT $name")
            _message.value = errs.firstOrNull()?.let { "BODE:ACT $name: $it" }
            // The rows are served while the panel is open and no sweep runs; a run does not change them.
            if (name == "OPEN") loadSetupNow()
        }
    }

    fun setRow(key: String, index: Int) {
        _setup.value = _setup.value.map { if (it.key == key) it.copy(index = index) else it }
        orders.submit {
            val errs = session.commandResult("BODE:CONT $key,$index")
            _message.value = errs.firstOrNull()?.let { "BODE:CONT $key: $it" }
            loadSetupNow() // a drive level changes the frequencies on offer
        }
    }

    fun loadSetup() {
        scope.launch { loadSetupNow() }
    }

    /**
     * Reads the rows one load at a time; a load asked for while another runs replaces it, so an older
     * read (the panel still closed) never overwrites a newer one. While a sweep runs the instrument
     * refuses the rows (-221): the last ones stay.
     */
    private suspend fun loadSetupNow() {
        val wanted = ++setupWanted
        setupLock.withLock {
            if (wanted != setupWanted) return // A newer load follows.
            val rows = readSetup()
            if (rows.isEmpty() && _status.value?.running == true) return
            if (wanted == setupWanted) _setup.value = rows
        }
    }

    private suspend fun readSetup(): List<BodeSetupRow> {
        val rows = ArrayList<BodeSetupRow>()
        for ((key, label) in ROWS) {
            val options = ArrayList<String>()
            var start = 0
            while (true) {
                val page = Lists.namesPage(session.query("BODE:CONT:OPT? $key,$start")) ?: break
                options += page.items
                if (page.count <= 0 || options.size >= page.total || options.size > 200) break
                start += page.count
            }
            val index = Lists.choice(session.query("BODE:CONT? $key"))?.first ?: -1
            if (options.isNotEmpty()) rows += BodeSetupRow(key, label, options, index)
        }
        return rows
    }

    companion object {
        val ROWS = listOf(
            "START" to "Start",
            "STOP" to "Stop",
            "DENSITY" to "Points/decade",
            "SETTLE" to "Settle",
            "AVERAGES" to "Averages",
            "DRIVE" to "Drive",
        )
    }
}
