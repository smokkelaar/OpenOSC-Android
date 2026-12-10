package org.openosc.core.gen

/**
 * An RC servo and ESC tester on the generator. One arbitrary table holds a pulse of 7.5 % of
 * its length (1.5 ms in a 20 ms frame); the pulse width then follows the repetition frequency
 * alone (width = 0.075 / f), so moving the servo is one SOUR:FREQ with no upload, no gap in the
 * pulses and a resolution far below a microsecond. The frame stays between about 11 and 29 ms,
 * which servos and ESCs accept.
 */
object ServoTester {
    const val POINTS = 200
    const val HIGH_POINTS = 15
    const val FRACTION = HIGH_POINTS.toDouble() / POINTS

    /** The level of the ZT703S's dedicated square (DAC code 4000 of 4095, about 3.3 V). */
    const val HIGH_CODE = 4000

    const val MIN_WIDTH = 0.8e-3
    const val MAX_WIDTH = 2.2e-3
    const val CENTRE = 1.5e-3

    fun table(): IntArray = IntArray(POINTS) { if (it < HIGH_POINTS) HIGH_CODE else 0 }

    /** The repetition frequency that gives a pulse of [width] seconds. */
    fun frequencyFor(width: Double): Double = FRACTION / width.coerceIn(MIN_WIDTH, MAX_WIDTH)

    /** The pulse width at repetition frequency [f]. */
    fun widthAt(f: Double): Double = FRACTION / f

    /** Servo position for a pulse width: −100 % at 1.0 ms, 0 at 1.5 ms, +100 % at 2.0 ms. */
    fun position(width: Double): Int = Math.round((width - CENTRE) / 0.5e-3 * 100).toInt()

    /** A triangle between 1.0 and 2.0 ms with [period] seconds per full swing, at time [t]. */
    fun sweepWidth(t: Double, period: Double = 4.0): Double {
        var x = (t / period) % 1.0
        if (x < 0) x += 1.0
        val tri = if (x < 0.5) 2 * x else 2 - 2 * x
        return 1.0e-3 + tri * 1.0e-3
    }
}
