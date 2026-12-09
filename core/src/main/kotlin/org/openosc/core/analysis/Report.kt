package org.openosc.core.analysis

import org.openosc.core.dsp.Measurement
import org.openosc.core.model.ScopeSettings
import org.openosc.core.scope.Units

/**
 * The text block printed under a saved or shared scope picture, so the image documents
 * itself: settings, the chosen measurements per channel and the signal guess.
 */
object Report {
    fun lines(p: ProcessedFrame?, s: ScopeSettings?, measurements: List<Measurement>, timestamp: String, device: String?): List<String> {
        val out = mutableListOf<String>()
        out += listOfNotNull("OpenOSC", device?.takeIf { it.isNotBlank() }, timestamp).joinToString("  ·  ")
        if (s != null) {
            val trig = "trig CH${s.triggerSource} ${if (s.triggerRising) "↑" else "↓"} ${Units.format(s.triggerLevel, "V", 3)}" +
                (if (s.triggerMode != "EDGE") " ${s.triggerMode}" else "")
            out += "${Units.format(s.timeScale, "s", 3)}/div   $trig"
        }
        for (ch in 1..2) {
            val c = s?.channel(ch)
            if (c != null && !c.enabled) continue
            val head = "CH$ch" + (c?.let { " ${Units.format(it.scale, "V", 3)}/div ${if (it.acCoupled) "AC" else "DC"}" + (if (it.probe != 1.0) " ×${Units.format(it.probe, "", 3).trim()}" else "") } ?: "")
            val m = p?.measurements?.get(ch)
            val values = if (m == null) "" else measurements.mapNotNull { k ->
                m[k]?.let { v -> "${k.label} ${if (k.unit == "%") "%.1f %%".format(v) else Units.format(v, k.unit, 4)}" }
            }.joinToString("   ")
            out += if (values.isEmpty()) head else "$head   $values"
        }
        p?.delay?.let { (d, ph) ->
            if (d != null || ph != null) out += listOfNotNull(d?.let { "CH1→CH2 delay ${Units.format(it, "s", 3)}" }, ph?.let { "phase ${"%.1f".format(it)}°" }).joinToString("   ")
        }
        p?.insight?.let { out += "CH${it.channel}: ${it.kind.label}" + (it.details.firstOrNull()?.let { d -> " — $d" } ?: "") }
        return out
    }
}
