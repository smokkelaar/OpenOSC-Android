package org.openosc.core.dsp

/**
 * JNI binding of the C++ DSP library (dsp/ in this repository). On Android the library is
 * packaged in the APK; on the JVM tests load the host build from java.library.path.
 */
object NativeDsp {
    val available: Boolean by lazy {
        try {
            System.loadLibrary("openoscdsp")
            version() >= 1
        } catch (t: Throwable) {
            // JVM test runners that ignore java.library.path can name the host build directly.
            try {
                val path = System.getProperty("openosc.dsp.lib")
                if (path != null) {
                    System.load(path)
                    version() >= 1
                } else {
                    false
                }
            } catch (t2: Throwable) {
                false
            }
        }
    }

    @JvmStatic external fun version(): Int

    /** dBV RMS spectrum; returns the bin count. info = [binHz, peakHz, peakDbv]. */
    @JvmStatic external fun spectrum(samples: FloatArray, n: Int, dt: Double, window: Int, out: FloatArray, info: DoubleArray): Int

    @JvmStatic external fun resample(
        src: FloatArray, srcCount: Int, srcT0: Double, srcDt: Double,
        outT0: Double, outDt: Double, out: FloatArray, outCount: Int, sinc: Boolean,
    )

    @JvmStatic external fun measureAll(v: FloatArray, n: Int, dt: Double, out: DoubleArray)

    @JvmStatic external fun measureDelay(a: FloatArray, b: FloatArray, n: Int, dt: Double, out: DoubleArray)

    @JvmStatic external fun math(a: FloatArray, b: FloatArray?, n: Int, dt: Double, op: Int, out: FloatArray)

    @JvmStatic external fun average(acc: FloatArray, x: FloatArray, n: Int, count: Int)

    @JvmStatic external fun decodeUart(
        v: FloatArray, n: Int, dt: Double, threshold: Float, baud: Double, dataBits: Int, parity: Int,
        stopBits: Double, invert: Boolean, msbFirst: Boolean, out: DoubleArray, maxEvents: Int,
    ): Int

    @JvmStatic external fun decodeI2c(
        scl: FloatArray, sda: FloatArray, n: Int, dt: Double, thrScl: Float, thrSda: Float, out: DoubleArray, maxEvents: Int,
    ): Int

    @JvmStatic external fun decodeSpi(
        sck: FloatArray, data: FloatArray, n: Int, dt: Double, thrSck: Float, thrData: Float,
        cpol: Int, cpha: Int, bits: Int, msbFirst: Boolean, frameGap: Double, out: DoubleArray, maxEvents: Int,
    ): Int
}
