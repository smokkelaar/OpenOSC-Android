package org.openosc.core.analysis

import org.openosc.core.dsp.DecodedItem
import org.openosc.core.dsp.DecodedKind
import java.util.Locale

/** One signal of a CAN message: where its bits are and what they mean. */
data class DbcSignal(
    val name: String,
    val start: Int,
    val length: Int,
    val littleEndian: Boolean,
    val signed: Boolean,
    val factor: Double,
    val offset: Double,
    val unit: String,
    /** The multiplexer itself ([isMultiplexer]), or a signal only present for one value of it. */
    val isMultiplexer: Boolean = false,
    val multiplexValue: Long? = null,
    val names: Map<Long, String> = emptyMap(),
) {
    /** The raw bits in [data], or null when the message is too short for them. */
    fun raw(data: List<Int>): Long? {
        var v = 0L
        var bit = start
        for (k in 0 until length) {
            val byte = bit / 8
            if (bit < 0 || byte >= data.size) return null
            val b = (data[byte] shr (bit % 8) and 1).toLong()
            if (littleEndian) {
                v = v or (b shl k)
                bit++
            } else {
                // Motorola: from the most significant bit down through the byte, then on to bit 7 of the next.
                v = (v shl 1) or b
                bit = if (bit % 8 == 0) bit + 15 else bit - 1
            }
        }
        return if (signed && length < 64 && v shr (length - 1) and 1L == 1L) v - (1L shl length) else v
    }

    fun text(raw: Long): String {
        names[raw]?.let { return it }
        val v = raw * factor + offset
        val s = if (v == Math.rint(v) && kotlin.math.abs(v) < 1e15) v.toLong().toString() else String.format(Locale.ROOT, "%.6g", v).let { if ('e' in it) it else it.trimEnd('0').trimEnd('.') }
        return if (unit.isBlank()) s else "$s $unit"
    }
}

data class DbcMessage(val id: Int, val extended: Boolean, val name: String, val signals: List<DbcSignal>)

/** A CAN database (.dbc): turns identifiers and data bytes into named values with units. */
class Dbc(val messages: List<DbcMessage>) {
    private val byId = messages.associateBy { it.id to it.extended }

    fun find(id: Int, extended: Boolean): DbcMessage? = byId[id to extended]

    /** The signals of [message] in [data], as "name = value unit". */
    fun values(message: DbcMessage, data: List<Int>): List<String> {
        val mux = message.signals.firstOrNull { it.isMultiplexer }?.raw(data)
        return message.signals.mapNotNull { s ->
            if (s.multiplexValue != null && s.multiplexValue != mux) return@mapNotNull null
            s.raw(data)?.let { "${s.name} = ${s.text(it)}" }
        }
    }

    /** A line for each CAN frame among decoded [items] that the database knows. */
    fun describe(items: List<DecodedItem>): List<String> {
        val out = ArrayList<String>()
        for ((i, d) in items.withIndex()) {
            if (d.kind != DecodedKind.ID || d.note != null) continue
            val m = find(d.value, d.wide) ?: continue
            val data = items.drop(i + 1).takeWhile { it.kind != DecodedKind.ID && it.kind != DecodedKind.START }.filter { it.kind == DecodedKind.DATA }.map { it.value }
            out += "${m.name}: " + if (d.read) "requested" else values(m, data).joinToString(", ").ifEmpty { "no signals" }
        }
        return out
    }

    companion object {
        private val message = Regex("""^BO_\s+(\d+)\s+(\w+)\s*:\s*(\d+)""")
        private val signal = Regex("""^\s*SG_\s+(\w+)\s*(M|m\d+M?)?\s*:\s*(\d+)\|(\d+)@([01])([+-])\s*\(\s*([^,\s]+)\s*,\s*([^)\s]+)\s*\)\s*\[[^\]]*]\s*"([^"]*)"""")
        private val valueNames = Regex("""^VAL_\s+(\d+)\s+(\w+)\s+(.*)""")
        private val valueName = Regex("""(-?\d+)\s+"([^"]*)"""")

        /** Reads a .dbc file's messages, signals and value names; the rest of it is left aside. */
        fun parse(text: String): Dbc {
            class Draft(val id: Long, val name: String, val signals: ArrayList<DbcSignal> = ArrayList())
            val drafts = LinkedHashMap<Long, Draft>()
            var current: Draft? = null
            for (line in text.lineSequence()) {
                message.find(line)?.let { m ->
                    val id = m.groupValues[1].toLongOrNull() ?: return@let
                    current = Draft(id, m.groupValues[2]).also { drafts[id] = it }
                } ?: signal.find(line)?.let { m ->
                    val g = m.groupValues
                    val length = g[4].toIntOrNull()?.takeIf { it in 1..64 } ?: return@let
                    current?.signals?.add(
                        DbcSignal(
                            g[1], g[3].toIntOrNull() ?: return@let, length, g[5] == "1", g[6] == "-",
                            g[7].toDoubleOrNull() ?: 1.0, g[8].toDoubleOrNull() ?: 0.0, g[9],
                            isMultiplexer = g[2] == "M", multiplexValue = g[2].removeSuffix("M").removePrefix("m").toLongOrNull(),
                        ),
                    )
                } ?: valueNames.find(line)?.let { m ->
                    val d = drafts[m.groupValues[1].toLongOrNull()] ?: return@let
                    val k = d.signals.indexOfFirst { it.name == m.groupValues[2] }
                    if (k >= 0) d.signals[k] = d.signals[k].copy(names = valueName.findAll(m.groupValues[3]).associate { it.groupValues[1].toLong() to it.groupValues[2] })
                }
            }
            // Bit 31 of the identifier marks an extended (29-bit) one.
            return Dbc(drafts.values.map { DbcMessage((it.id and 0x1FFFFFFF).toInt(), it.id and 0x80000000L != 0L, it.name, it.signals) })
        }
    }
}

object DecodeCsv {
    private fun quote(s: String) = "\"" + s.replace("\"", "\"\"") + "\""

    /** Decoded items as a table: times relative to the trigger, the value and the text as shown. */
    fun toCsv(items: List<DecodedItem>): String = buildString {
        append("start_s,end_s,type,value,text,error\n")
        for (d in items) {
            append(String.format(Locale.ROOT, "%.9f,%.9f,", d.tStart, d.tEnd))
            append(d.kind.name.lowercase()).append(',')
            append(if (d.kind == DecodedKind.TEXT) "" else "0x%X".format(d.value)).append(',')
            append(quote(d.label())).append(',')
            append(if (d.parityError || d.framingError || d.nack || d.kind == DecodedKind.ERROR) 1 else 0).append('\n')
        }
    }
}
