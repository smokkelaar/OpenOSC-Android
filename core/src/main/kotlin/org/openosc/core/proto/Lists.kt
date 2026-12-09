package org.openosc.core.proto

/** Paged list replies: MMEM:CAT?, SYST:SET:KEYS? and `<menu>:CONT:OPT?` all start with `total,count`. */
data class Page<T>(val total: Int, val count: Int, val items: List<T>)

object Lists {
    /** Splits a CSV reply, keeping commas inside double quotes, and unquotes each field. */
    fun splitCsv(s: String): List<String> {
        val out = ArrayList<String>()
        val cur = StringBuilder()
        var quoted = false
        var i = 0
        while (i < s.length) {
            val c = s[i]
            when {
                c == '"' && quoted && i + 1 < s.length && s[i + 1] == '"' -> {
                    cur.append('"')
                    i++
                }
                c == '"' -> quoted = !quoted
                c == ',' && !quoted -> {
                    out += cur.toString().trim()
                    cur.setLength(0)
                }
                else -> cur.append(c)
            }
            i++
        }
        out += cur.toString().trim()
        return out
    }

    /** `total,count,"name",...`: the names of one page (SYST:SET:KEYS?, CONT:OPT?). */
    fun namesPage(reply: String?): Page<String>? {
        val f = splitCsv(reply ?: return null)
        if (f.size < 2) return null
        val total = f[0].toIntOrNull() ?: return null
        val count = f[1].toIntOrNull() ?: return null
        val names = f.drop(2).take(count).filter { it.isNotEmpty() }
        return Page(total, count, names)
    }

    /** `total,count,"name",size,...`: one page of MMEM:CAT?. */
    fun catalogPage(reply: String?): Page<Pair<String, Long>>? {
        val f = splitCsv(reply ?: return null)
        if (f.size < 2) return null
        val total = f[0].toIntOrNull() ?: return null
        val count = f[1].toIntOrNull() ?: return null
        val items = ArrayList<Pair<String, Long>>(count)
        var i = 2
        while (i + 1 < f.size && items.size < count) {
            items += f[i] to (f[i + 1].toLongOrNull() ?: 0L)
            i += 2
        }
        return Page(total, count, items)
    }

    /** `index,"name"` (a menu choice) or a bare integer (a numeric row). */
    fun choice(reply: String?): Pair<Int, String?>? {
        val f = splitCsv(reply ?: return null)
        val index = f.getOrNull(0)?.toIntOrNull() ?: return null
        return index to f.getOrNull(1)
    }
}
