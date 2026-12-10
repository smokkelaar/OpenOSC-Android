package org.openosc.core.scope

import org.openosc.core.model.ChannelSettings
import org.openosc.core.model.ScopeSettings
import org.openosc.core.model.Sweep

/**
 * Named scope setups kept on the phone: both channels (on, coupling, probe, V/div, offset),
 * the time base, the trigger (mode, source, slope, levels, times, position) and the sweep.
 * One setup per line, `name|key=value;key=value…`, so the list survives as one preference.
 */
data class ScopeSetup(val name: String, val settings: ScopeSettings, val sweep: Sweep?) {
    fun encode(): String {
        val s = settings
        val kv = LinkedHashMap<String, String>()
        kv["ts"] = s.timeScale.toString()
        kv["tp"] = s.triggerPosition.toString()
        kv["src"] = s.triggerSource.toString()
        kv["rise"] = s.triggerRising.toString()
        s.triggerLevel?.let { kv["lev"] = it.toString() }
        kv["mode"] = s.triggerMode
        s.triggerWhen?.let { kv["when"] = it }
        s.triggerTimeLow?.let { kv["tlo"] = it.toString() }
        s.triggerTimeHigh?.let { kv["thi"] = it.toString() }
        s.triggerLevelLow?.let { kv["llo"] = it.toString() }
        s.triggerLevelHigh?.let { kv["lhi"] = it.toString() }
        kv["nr"] = s.noiseReject.toString()
        kv["roll"] = s.rollAllowed.toString()
        for ((i, c) in s.channels.withIndex()) {
            val p = "c${i + 1}"
            kv["${p}on"] = c.enabled.toString()
            kv["${p}ac"] = c.acCoupled.toString()
            kv["${p}pr"] = c.probe.toString()
            kv["${p}sc"] = c.scale.toString()
            kv["${p}of"] = c.offset.toString()
        }
        sweep?.let { kv["sw"] = it.name }
        return clean(name) + "|" + kv.entries.joinToString(";") { "${it.key}=${it.value}" }
    }

    /** Sets the instrument to this setup: channels first, then the time base and the trigger. */
    fun apply(e: ScopeEngine) {
        val s = settings
        for ((i, c) in s.channels.withIndex()) {
            val ch = i + 1
            e.setChannelEnabled(ch, c.enabled)
            e.setCoupling(ch, c.acCoupled)
            e.setProbe(ch, c.probe)
            e.setChannelScale(ch, c.scale)
            e.setChannelOffset(ch, c.offset)
        }
        e.setRoll(s.rollAllowed)
        e.setTimeScale(s.timeScale)
        e.setTriggerMode(s.triggerMode)
        e.setTriggerSource(s.triggerSource)
        e.setTriggerSlope(s.triggerRising)
        s.triggerLevel?.let { e.setTriggerLevel(it) }
        s.triggerWhen?.let { e.setTriggerWhen(it) }
        s.triggerTimeLow?.let { e.setTriggerTimeLow(it) }
        s.triggerTimeHigh?.let { e.setTriggerTimeHigh(it) }
        s.triggerLevelLow?.let { e.setTriggerLevelLow(it) }
        s.triggerLevelHigh?.let { e.setTriggerLevelHigh(it) }
        e.setNoiseReject(s.noiseReject)
        e.setTriggerPosition(s.triggerPosition)
        sweep?.let { e.setSweep(it) }
    }

    companion object {
        private fun clean(name: String) = name.replace('|', '/').replace('\n', ' ').trim().ifEmpty { "Setup" }

        fun decode(line: String): ScopeSetup? {
            val bar = line.indexOf('|')
            if (bar <= 0) return null
            val name = line.substring(0, bar)
            val kv = line.substring(bar + 1).split(';').mapNotNull { p ->
                val eq = p.indexOf('=')
                if (eq <= 0) null else p.substring(0, eq) to p.substring(eq + 1)
            }.toMap()
            fun d(k: String) = kv[k]?.toDoubleOrNull()
            fun b(k: String) = kv[k]?.toBooleanStrictOrNull()
            val ts = d("ts") ?: return null
            val d0 = ScopeSettings()
            val channels = (1..2).map { ch ->
                val c = d0.channel(ch)
                ChannelSettings(
                    enabled = b("c${ch}on") ?: c.enabled,
                    acCoupled = b("c${ch}ac") ?: c.acCoupled,
                    probe = d("c${ch}pr") ?: c.probe,
                    scale = d("c${ch}sc") ?: c.scale,
                    offset = d("c${ch}of") ?: c.offset,
                )
            }
            val s = d0.copy(
                timeScale = ts,
                triggerPosition = d("tp") ?: d0.triggerPosition,
                triggerSource = kv["src"]?.toIntOrNull() ?: d0.triggerSource,
                triggerRising = b("rise") ?: d0.triggerRising,
                triggerLevel = d("lev"),
                triggerMode = kv["mode"] ?: d0.triggerMode,
                triggerWhen = kv["when"],
                triggerTimeLow = d("tlo"),
                triggerTimeHigh = d("thi"),
                triggerLevelLow = d("llo"),
                triggerLevelHigh = d("lhi"),
                noiseReject = b("nr") ?: d0.noiseReject,
                rollAllowed = b("roll") ?: d0.rollAllowed,
                channels = channels,
            )
            return ScopeSetup(name, s, kv["sw"]?.let { n -> Sweep.entries.firstOrNull { it.name == n } })
        }

        fun decodeAll(text: String?): List<ScopeSetup> = text?.lines()?.mapNotNull { decode(it) } ?: emptyList()

        fun encodeAll(list: List<ScopeSetup>): String = list.joinToString("\n") { it.encode() }
    }
}
