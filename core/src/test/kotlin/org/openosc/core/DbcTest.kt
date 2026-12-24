package org.openosc.core

import org.openosc.core.analysis.BusDecoders
import org.openosc.core.analysis.Dbc
import org.openosc.core.analysis.DecodeCsv
import org.openosc.core.dsp.DecodedItem
import org.openosc.core.dsp.DecodedKind
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class DbcTest {
    private val dbc = Dbc.parse(
        """
        VERSION ""
        BU_: ECU DASH

        BO_ 291 Engine: 8 ECU
         SG_ Speed : 0|16@1+ (0.25,0) [0|16383] "rpm" DASH
         SG_ Coolant : 16|8@1+ (1,-40) [-40|215] "degC" DASH
         SG_ Torque : 31|16@0- (0.5,0) [-1000|1000] "Nm" DASH
         SG_ Gear : 48|3@1+ (1,0) [0|7] "" DASH

        BO_ 2566844672 Cruise: 8 ECU
         SG_ Page M : 0|4@1+ (1,0) [0|15] "" DASH
         SG_ SetSpeed m1 : 8|8@1+ (1,0) [0|255] "km/h" DASH
         SG_ Distance m2 : 8|8@1+ (1,0) [0|255] "m" DASH

        VAL_ 291 Gear 0 "Park" 1 "Reverse" 4 "Drive" ;
        """.trimIndent(),
    )

    private val engine = listOf(0xC8, 0x19, 0x82, 0xFF, 0x38, 0, 4, 0)

    @Test
    fun signalsOfBothByteOrders() {
        val m = assertNotNull(dbc.find(291, false))
        assertEquals(listOf("Speed = 1650 rpm", "Coolant = 90 degC", "Torque = -100 Nm", "Gear = Drive"), dbc.values(m, engine))
        // A short message leaves out what it does not hold.
        assertEquals(listOf("Speed = 1650 rpm"), dbc.values(m, engine.take(2)))
        assertNull(dbc.find(291, true))
    }

    @Test
    fun multiplexedSignalsOfAnExtendedMessage() {
        val m = assertNotNull(dbc.find(2566844672L.and(0x1FFFFFFF).toInt(), true))
        assertEquals(listOf("Page = 1", "SetSpeed = 100 km/h"), dbc.values(m, listOf(1, 100)))
        assertEquals(listOf("Page = 2", "Distance = 100 m"), dbc.values(m, listOf(2, 100)))
    }

    @Test
    fun framesFromTheDecoder() {
        val bits = List(12) { 1 } + BusDecoders.encodeCan(291, engine.map { it.toByte() }.toByteArray()) + List(12) { 1 } + BusDecoders.encodeCan(0x555, byteArrayOf(1)) + List(12) { 1 }
        val v = FloatArray(bits.size * 10) { if (bits[it / 10] == 0) 3.5f else 2.5f }
        val items = BusDecoders.decodeCan(v, 0.0, 2e-7, 3f, 500e3, dominantHigh = true)
        assertEquals(listOf("Engine: Speed = 1650 rpm, Coolant = 90 degC, Torque = -100 Nm, Gear = Drive"), dbc.describe(items))
    }

    @Test
    fun table() {
        val csv = DecodeCsv.toCsv(listOf(DecodedItem(1e-3, 2e-3, 0x41, DecodedKind.DATA), DecodedItem(2e-3, 3e-3, 0, DecodedKind.TEXT, framingError = true, note = "a \"b\", c")))
        assertEquals("start_s,end_s,type,value,text,error\n0.001000000,0.002000000,data,0x41,\"41\",0\n0.002000000,0.003000000,text,,\"a \"\"b\"\", c !\",1\n", csv)
    }
}
