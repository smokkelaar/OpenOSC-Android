package org.openosc.core.analysis

import java.util.Locale

/** A waveform read back from a CSV file: volts at t0 + i*dt. */
class CsvTrace(val channel: Int, val name: String, val t0: Double, val dt: Double, val v: FloatArray)

object CsvIo {
    /** The frame on screen as CSV: time, then each trace (min and max columns for peak data). */
    fun frameToCsv(traces: Map<Int, DisplayTrace>): String {
        val list = traces.values.sortedBy { it.channel }
        if (list.isEmpty()) return "time_s\n"
        val n = list.maxOf { it.count }
        val ref = list.first()
        val sb = StringBuilder()
        sb.append("time_s")
        for (t in list) {
            val name = channelName(t.channel)
            if (t.max != null) sb.append(',').append(name).append("_min_V,").append(name).append("_max_V") else sb.append(',').append(name).append("_V")
        }
        sb.append('\n')
        for (i in 0 until n) {
            sb.append(String.format(Locale.ROOT, "%.9e", ref.t0 + i * ref.dt))
            for (t in list) {
                if (i < t.count) {
                    sb.append(',').append(fmt(t.min[i]))
                    t.max?.let { sb.append(',').append(fmt(it[i])) }
                } else {
                    sb.append(',')
                    if (t.max != null) sb.append(',')
                }
            }
            sb.append('\n')
        }
        return sb.toString()
    }

    /**
     * Reads a waveform CSV from the instrument (CAPTURES), from this app, or from a desktop
     * tool: the first numeric column is time, the next ones are channels. Header and comment
     * lines are skipped; a header names the columns when present.
     */
    fun parseCapture(text: String, maxPoints: Int = 1_000_000): List<CsvTrace> {
        var header: List<String>? = null
        val rows = ArrayList<DoubleArray>()
        for (raw in text.lineSequence()) {
            val line = raw.trim()
            if (line.isEmpty() || line.startsWith("#")) continue
            val sep = if (line.contains(';') && !line.contains(',')) ';' else ','
            val f = line.split(sep).map { it.trim().trim('"') }
            val nums = f.map { it.toDoubleOrNull() }
            if (nums.size >= 2 && nums[0] != null && nums.drop(1).any { it != null }) {
                rows += DoubleArray(f.size) { nums[it] ?: Double.NaN }
                if (rows.size >= maxPoints) break
            } else if (rows.isEmpty()) {
                header = f
            }
        }
        if (rows.size < 2) return emptyList()
        val cols = rows.minOf { it.size }
        val t0 = rows[0][0]
        val diffs = DoubleArray(minOf(rows.size - 1, 1000)) { rows[it + 1][0] - rows[it][0] }.sorted()
        val dt = diffs[diffs.size / 2]
        if (!(dt > 0)) return emptyList()
        val out = ArrayList<CsvTrace>()
        for (c in 1 until cols) {
            val name = header?.getOrNull(c) ?: "CH$c"
            if (name.contains("max", ignoreCase = true)) continue // keep one column of a min/max pair
            val v = FloatArray(rows.size) { rows[it][c].toFloat() }
            if (v.all { it.isNaN() }) continue
            val ch = Regex("(?i)(?:ch|chan)\\s*(\\d)").find(name)?.groupValues?.get(1)?.toIntOrNull() ?: c
            out += CsvTrace(ch, name, t0, dt, v)
        }
        return out
    }

    private fun channelName(ch: Int) = if (ch == MATH_CHANNEL) "MATH" else "CH$ch"

    private fun fmt(v: Float) = String.format(Locale.ROOT, "%.5g", v)
}
