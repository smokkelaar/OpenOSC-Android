package org.openosc.core

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.openosc.core.scpi.InOrder
import kotlin.test.Test
import kotlin.test.assertEquals

class InOrderTest {
    @Test
    fun blocksRunInTheOrderTheyWereGiven() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val errors = ArrayList<String>()
        val order = InOrder(scope) { synchronized(errors) { errors += it.message ?: "" } }
        val seen = java.util.Collections.synchronizedList(ArrayList<Int>())
        repeat(500) { i ->
            order.submit {
                if (i % 7 == 0) delay(1) // A slow command must not let the next one overtake it.
                if (i == 250) error("refused")
                seen += i
            }
        }
        withTimeout(10000) { while (seen.size < 499) delay(10) }
        assertEquals((0 until 500).filter { it != 250 }, seen.toList())
        assertEquals(listOf("refused"), errors)
        scope.cancel()
    }
}
