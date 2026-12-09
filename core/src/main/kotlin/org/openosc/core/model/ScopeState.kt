package org.openosc.core.model

enum class Sweep(val scpi: String) {
    AUTO("AUTO"), NORMAL("NORM"), SINGLE("SING");

    companion object {
        fun parse(s: String?): Sweep? = when (s?.trim()?.uppercase()) {
            "AUTO" -> AUTO
            "NORM", "NORMAL" -> NORMAL
            "SING", "SINGLE" -> SINGLE
            else -> null
        }
    }
}

data class ChannelSettings(
    val enabled: Boolean = true,
    val acCoupled: Boolean = false,
    val probe: Double = 1.0,
    /** V/div at the probe tip (probe factor included). */
    val scale: Double = 1.0,
    /** Volts. */
    val offset: Double = 0.0,
)

/** ACQ:SETT? in one record. Unavailable fields are null. */
data class ScopeSettings(
    val timeScale: Double = 1e-3,
    val timeOffset: Double = 0.0,
    val triggerSource: Int = 1,
    val triggerRising: Boolean = true,
    val triggerLevel: Double? = 0.0,
    val noiseReject: Boolean = false,
    /** Trigger position across the screen and record, percent. */
    val triggerPosition: Double = 50.0,
    val memoryDepth: Int? = null,
    val rollAllowed: Boolean = true,
    val interleave: String? = null,
    val channels: List<ChannelSettings> = listOf(ChannelSettings(), ChannelSettings()),
    val triggerMode: String = "EDGE",
    val triggerWhen: String? = null,
    val triggerTimeLow: Double? = null,
    val triggerTimeHigh: Double? = null,
    val triggerLevelLow: Double? = null,
    val triggerLevelHigh: Double? = null,
) {
    fun channel(ch: Int): ChannelSettings = channels[ch - 1]
}

/** ACQ:STAT? in one record. */
data class ScopeStatus(
    /** TD, WAIT, RUN, AUTO or STOP. */
    val triggerState: String = "RUN",
    val sweep: Sweep = Sweep.AUTO,
    val sampleRate: Double? = null,
    val interleaveActive: Boolean = false,
    val counterHz: List<Double?> = listOf(null, null),
    val counterQuality: String? = null,
    val remote: String? = null,
) {
    val stopped: Boolean get() = triggerState == "STOP"
}

/** SYST:CAP? and the identity of the connected instrument. */
data class DeviceInfo(
    val idn: String = "",
    val model: String = "",
    val firmware: String = "",
    val channels: Int = 2,
    val maxRecord: Int? = null,
    val dataKinds: Set<String> = emptySet(),
    val calibrations: Set<String> = emptySet(),
    val parallel: Boolean = false,
    val raw: Map<String, String> = emptyMap(),
) {
    val hasFrame: Boolean get() = "WAVE" in dataKinds || dataKinds.isEmpty()
    val hasEnvelope: Boolean get() = "ENV" in dataKinds
    val hasMeasure: Boolean get() = "MEAS" in dataKinds
    val hasSpectrum: Boolean get() = "SPEC" in dataKinds
    val hasDecoder: Boolean get() = "DEC" in dataKinds
}

/** WAV:MEAS? readouts computed by the instrument. */
data class FirmwareMeasurements(
    val frequency: Double?,
    val peakToPeak: Double?,
    val rms: Double?,
    val period: Double?,
    val mean: Double?,
    val min: Double?,
    val max: Double?,
    val acRms: Double?,
    val duty: Double?,
    val risingEdges: Double?,
    val counterHz: Double?,
    val amplitude: Double?,
    val top: Double?,
    val bottom: Double?,
    val clipped: Boolean,
    val frequencySource: String,
)
