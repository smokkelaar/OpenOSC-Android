package org.openosc.core

import org.openosc.core.scpi.HostPort
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class HostPortTest {
    @Test
    fun parsesTheAddressField() {
        assertEquals(HostPort("192.168.4.1", 5025), HostPort.parse(" 192.168.4.1 ", 5025))
        assertEquals(HostPort("10.0.2.2", 5030), HostPort.parse("10.0.2.2:5030", 5025))
        assertEquals(HostPort("openosc.local", 5025), HostPort.parse("openosc.local", 5025))
        assertEquals(HostPort("fe80::1", 5025), HostPort.parse("fe80::1", 5025))
        assertEquals(HostPort("::1", 6000), HostPort.parse("[::1]:6000", 5025))
        assertEquals(HostPort("::1", 5025), HostPort.parse("[::1]", 5025))
        assertNull(HostPort.parse("pc:port", 5025))
        assertNull(HostPort.parse("pc:70000", 5025))
        assertNull(HostPort.parse("", 5025))
    }
}
