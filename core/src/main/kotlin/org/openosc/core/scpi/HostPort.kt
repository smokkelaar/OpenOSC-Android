package org.openosc.core.scpi

/** "host", "host:port", "[v6]" or "[v6]:port" as typed in the Wi-Fi address field. */
data class HostPort(val host: String, val port: Int) {
    companion object {
        fun parse(text: String, defaultPort: Int): HostPort? {
            val t = text.trim()
            if (t.isEmpty()) return null
            if (t.startsWith("[")) {
                val end = t.indexOf(']')
                if (end < 2) return null
                val rest = t.substring(end + 1)
                val port = if (rest.isEmpty()) defaultPort else rest.removePrefix(":").toIntOrNull()?.takeIf { rest.startsWith(":") } ?: return null
                return HostPort(t.substring(1, end), port).takeIf { port in 1..65535 }
            }
            if (t.count { it == ':' } == 1) {
                val host = t.substringBefore(':')
                val port = t.substringAfter(':').toIntOrNull() ?: return null
                return HostPort(host, port).takeIf { host.isNotEmpty() && port in 1..65535 }
            }
            return HostPort(t, defaultPort) // A name, an IPv4 address or a bare IPv6 address.
        }
    }
}
