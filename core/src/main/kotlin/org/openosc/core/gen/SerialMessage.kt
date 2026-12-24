package org.openosc.core.gen

/** In the order the serial decoder numbers them. */
enum class SerialParity(val label: String) { NONE("None"), ODD("Odd"), EVEN("Even") }

/** A UART message as a table for the arbitrary waveform generator, to test a receiver with. */
object SerialMessage {
    /** One pass through [levels] (-1 low, 1 high) takes 1/[frequency] seconds. */
    class Table(val levels: FloatArray, val frequency: Double)

    /** Idle bits after the message, more than one character so that a receiver finds the start again. */
    const val PAUSE_BITS = 12

    /** The slowest generator (the ZT703S DAC) takes this many points a second. */
    private const val MAX_RATE = 6_250_000
    private const val MAX_POINTS_PER_BIT = 16

    private fun charBits(parity: SerialParity) = if (parity == SerialParity.NONE) 10 else 11

    fun maxBytes(maxPoints: Int, parity: SerialParity): Int = (maxPoints - PAUSE_BITS) / charBits(parity)

    /** The bytes of [text] in UTF-8, with \r, \n, \t, \0, \\ and \xNN. Null when an escape is wrong. */
    fun bytes(text: String): ByteArray? {
        val out = java.io.ByteArrayOutputStream()
        var i = 0
        while (i < text.length) {
            if (text[i] != '\\') {
                val end = text.indexOf('\\', i).let { if (it < 0) text.length else it }
                out.write(text.substring(i, end).toByteArray())
                i = end
                continue
            }
            when (text.getOrNull(i + 1)) {
                'r' -> out.write(13)
                'n' -> out.write(10)
                't' -> out.write(9)
                '0' -> out.write(0)
                '\\' -> out.write('\\'.code)
                'x' -> {
                    val hex = text.drop(i + 2).take(2)
                    if (hex.length < 2 || hex.any { it.digitToIntOrNull(16) == null }) return null
                    out.write(hex.toInt(16))
                    i += 2
                }
                else -> return null
            }
            i += 2
        }
        return out.toByteArray()
    }

    /**
     * Every bit takes the same whole number of points, so the edges are exactly on time.
     * Null when [data] is empty or does not fit in [maxPoints].
     */
    fun table(
        data: ByteArray,
        baud: Int,
        maxPoints: Int,
        minPoints: Int = 2,
        parity: SerialParity = SerialParity.NONE,
        inverted: Boolean = false,
    ): Table? {
        if (data.isEmpty() || baud <= 0) return null
        val bits = ArrayList<Boolean>(data.size * charBits(parity) + PAUSE_BITS)
        for (b in data) {
            bits += false
            for (k in 0 until 8) bits += (b.toInt() shr k) and 1 == 1
            val odd = Integer.bitCount(b.toInt() and 0xFF) % 2 == 1
            if (parity != SerialParity.NONE) bits += if (parity == SerialParity.EVEN) odd else !odd
            bits += true
        }
        repeat(PAUSE_BITS) { bits += true }
        val perBit = minOf(maxPoints / bits.size, MAX_RATE / baud, MAX_POINTS_PER_BIT)
        if (perBit < 1 || perBit * bits.size < minPoints) return null
        val levels = FloatArray(bits.size * perBit) { i -> if (bits[i / perBit] != inverted) 1f else -1f }
        return Table(levels, baud.toDouble() / bits.size)
    }
}
