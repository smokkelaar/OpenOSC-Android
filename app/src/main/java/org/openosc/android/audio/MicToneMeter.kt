package org.openosc.android.audio

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import org.openosc.core.bode.PhoneSweepMath
import org.openosc.core.bode.ToneMeter
import kotlin.math.max

/**
 * The phone's microphone as a tone meter for the acoustic sweep. It records continuously into
 * a two-second ring and measures the tone over samples taken after each request, with the
 * unprocessed audio source where the phone has one (no automatic gain or noise suppression).
 */
class MicToneMeter private constructor(private val record: AudioRecord, private val rate: Int) : ToneMeter {
    private val ring = FloatArray(rate * 2)
    private val lock = Any()

    @Volatile private var written = 0L

    @Volatile private var running = true
    private val thread = Thread({ loop() }, "openosc-mic").apply { isDaemon = true }

    init {
        thread.start()
    }

    private fun loop() {
        val buf = ShortArray(1024)
        try {
            record.startRecording()
            while (running) {
                val n = record.read(buf, 0, buf.size)
                if (n < 0) break
                if (n == 0) continue
                synchronized(lock) {
                    for (i in 0 until n) ring[((written + i) % ring.size).toInt()] = buf[i] / 32768f
                    written += n
                }
            }
        } catch (_: Exception) {
        }
    }

    override suspend fun amplitude(freq: Double, minPeriods: Int): Double? {
        val need = max(rate / 10, (minPeriods * rate / freq).toInt()).coerceAtMost(ring.size - 1)
        val start = written
        withTimeoutOrNull(3000L + need * 1000L / rate) {
            while (written - start < need) delay(10)
        } ?: return null
        val x = FloatArray(need)
        synchronized(lock) {
            val end = written
            for (i in 0 until need) x[i] = ring[((end - need + i) % ring.size).toInt()]
        }
        return PhoneSweepMath.phasor(x, 1.0 / rate, freq)[2]
    }

    override fun close() {
        running = false
        try {
            thread.join(500)
            record.stop()
        } catch (_: Exception) {
        }
        record.release()
    }

    companion object {
        const val RATE = 48_000

        fun hasPermission(context: Context): Boolean =
            context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

        /** Null without the permission or a working microphone. */
        @SuppressLint("MissingPermission")
        fun open(context: Context): MicToneMeter? {
            if (!hasPermission(context)) return null
            val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            val source = if (am?.getProperty(AudioManager.PROPERTY_SUPPORT_AUDIO_SOURCE_UNPROCESSED) == "true") {
                MediaRecorder.AudioSource.UNPROCESSED
            } else {
                MediaRecorder.AudioSource.VOICE_RECOGNITION
            }
            val min = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            if (min <= 0) return null
            val rec = try {
                AudioRecord(source, RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, max(min, RATE))
            } catch (_: Exception) {
                return null
            }
            if (rec.state != AudioRecord.STATE_INITIALIZED) {
                rec.release()
                return null
            }
            return MicToneMeter(rec, RATE)
        }
    }
}
