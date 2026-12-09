package org.openosc.core.device

import org.openosc.core.proto.Lists
import org.openosc.core.scpi.ScpiSession

/** The live screen of the instrument (DISP:DATA?): a 320×240 BMP. */
object Screenshot {
    suspend fun capture(session: ScpiSession): ByteArray? = session.queryBlock("DISP:DATA?", 15_000)
}

/**
 * A backup of every setting the firmware exposes through settings paths
 * (SYST:SET:KEYS?, SYST:SET? and SYST:SET), as a small JSON file on the phone.
 */
object SettingsBackup {
    suspend fun keys(session: ScpiSession, path: String = ""): List<String> {
        val out = ArrayList<String>()
        var start = 0
        var guard = 0
        while (guard++ < 500) {
            val page = Lists.namesPage(session.query("SYST:SET:KEYS? \"$path\",$start")) ?: break
            out += page.items
            if (page.count <= 0 || out.size >= page.total) break
            start += page.count
        }
        return out.distinct()
    }

    /** Reads every setting. Values are kept as the JSON literals the instrument returns. */
    suspend fun read(session: ScpiSession, progress: (Int, Int) -> Unit = { _, _ -> }): LinkedHashMap<String, String> {
        val keys = keys(session)
        val out = LinkedHashMap<String, String>()
        keys.forEachIndexed { i, k ->
            progress(i, keys.size)
            val v = session.query("SYST:SET? \"$k\"")
            if (v != null && v.isNotEmpty() && !v.equals("NAN", ignoreCase = true)) out[k] = v
        }
        progress(keys.size, keys.size)
        return out
    }

    /** Applies the settings; returns `path: error` for each one the instrument refused. */
    suspend fun write(
        session: ScpiSession,
        values: Map<String, String>,
        progress: (Int, Int) -> Unit = { _, _ -> },
    ): List<String> {
        val failed = ArrayList<String>()
        var i = 0
        for ((k, v) in values) {
            progress(i++, values.size)
            val errs = session.commandResult("SYST:SET \"$k\",${scpiValue(v)}")
            if (errs.isNotEmpty()) failed += "$k: ${errs.first()}"
        }
        progress(values.size, values.size)
        return failed
    }

    /** A JSON literal as a SYST:SET argument: true/false become ON/OFF, strings stay quoted. */
    fun scpiValue(json: String): String {
        val t = json.trim()
        return when {
            t == "true" -> "ON"
            t == "false" -> "OFF"
            t.startsWith("\"") -> "\"" + Json.unquote(t).replace("\"", "\"\"") + "\""
            else -> t
        }
    }

    fun toJson(values: Map<String, String>, idn: String, savedAt: String): String = buildString {
        append("{\n")
        append("  \"format\": \"openosc-settings-1\",\n")
        append("  \"instrument\": ").append(Json.quote(idn)).append(",\n")
        append("  \"saved\": ").append(Json.quote(savedAt)).append(",\n")
        append("  \"settings\": {")
        values.entries.forEachIndexed { i, (k, v) ->
            append(if (i == 0) "\n" else ",\n")
            append("    ").append(Json.quote(k)).append(": ").append(Json.literal(v))
        }
        append("\n  }\n}\n")
    }

    /** The settings object of a backup file, values as JSON literals. */
    fun fromJson(text: String): Map<String, String> {
        val root = Json.parseObject(text)
        val settings = root["settings"] ?: throw IllegalArgumentException("No \"settings\" in this file")
        return Json.parseObject(settings)
    }
}

/** Just enough JSON for flat objects of literals. */
internal object Json {
    fun quote(s: String): String = buildString {
        append('"')
        for (c in s) {
            when (c) {
                '"' -> append("\\\"")
                '\\' -> append("\\\\")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> if (c < ' ') append(String.format("\\u%04x", c.code)) else append(c)
            }
        }
        append('"')
    }

    fun unquote(s: String): String {
        val t = s.trim()
        if (t.length < 2 || !t.startsWith('"') || !t.endsWith('"')) return t
        val b = StringBuilder()
        var i = 1
        while (i < t.length - 1) {
            val c = t[i]
            if (c == '\\' && i + 1 < t.length - 1) {
                i++
                when (val e = t[i]) {
                    'n' -> b.append('\n')
                    'r' -> b.append('\r')
                    't' -> b.append('\t')
                    'u' -> {
                        b.append(t.substring(i + 1, minOf(i + 5, t.length - 1)).toIntOrNull(16)?.toChar() ?: '?')
                        i += 4
                    }
                    else -> b.append(e)
                }
            } else {
                b.append(c)
            }
            i++
        }
        return b.toString()
    }

    /** Keeps a value that already is a JSON literal; quotes anything else (a bare SCPI word). */
    fun literal(v: String): String {
        val t = v.trim()
        if (t == "true" || t == "false" || t == "null") return t
        if (t.startsWith("\"") && t.endsWith("\"") && t.length >= 2) return t
        if (t.toDoubleOrNull() != null) return t
        return quote(t)
    }

    /** Parses one object level: keys to the raw JSON text of each value (nested objects kept whole). */
    fun parseObject(text: String): Map<String, String> {
        val s = text.trim()
        require(s.startsWith("{")) { "Not a JSON object" }
        val out = LinkedHashMap<String, String>()
        var i = 1
        fun ws() {
            while (i < s.length && s[i].isWhitespace()) i++
        }
        fun string(): String {
            val start = i
            require(s[i] == '"') { "Expected a string at $i" }
            i++
            while (i < s.length && s[i] != '"') {
                if (s[i] == '\\') i++
                i++
            }
            i++
            return s.substring(start, i)
        }
        fun value(): String {
            ws()
            val start = i
            when (s[i]) {
                '"' -> string()
                '{', '[' -> {
                    var depth = 0
                    var inStr = false
                    while (i < s.length) {
                        val c = s[i]
                        if (inStr) {
                            if (c == '\\') i++ else if (c == '"') inStr = false
                        } else {
                            when (c) {
                                '"' -> inStr = true
                                '{', '[' -> depth++
                                '}', ']' -> {
                                    depth--
                                    if (depth == 0) {
                                        i++
                                        return s.substring(start, i)
                                    }
                                }
                            }
                        }
                        i++
                    }
                }
                else -> while (i < s.length && s[i] != ',' && s[i] != '}' && !s[i].isWhitespace()) i++
            }
            return s.substring(start, i)
        }
        while (true) {
            ws()
            if (i >= s.length || s[i] == '}') break
            val key = unquote(string())
            ws()
            require(i < s.length && s[i] == ':') { "Expected ':' after $key" }
            i++
            out[key] = value().trim()
            ws()
            if (i < s.length && s[i] == ',') i++
        }
        return out
    }
}
