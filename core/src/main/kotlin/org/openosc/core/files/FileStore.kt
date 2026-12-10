package org.openosc.core.files

import org.openosc.core.proto.Lists
import org.openosc.core.scpi.ScpiSession
import java.io.ByteArrayInputStream
import java.util.zip.GZIPInputStream

data class RemoteFile(val folder: String, val name: String, val size: Long) {
    val path: String get() = "$folder/$name"
    val gzip: Boolean get() = name.endsWith(".GZ", ignoreCase = true)

    /** The name once a .GZ export is unpacked on the phone. */
    val plainName: String get() = if (gzip) name.dropLast(3) else name

    val mime: String get() = mimeOf(plainName)

    companion object {
        fun mimeOf(name: String): String = when (name.substringAfterLast('.', "").uppercase()) {
            "PNG" -> "image/png"
            "BMP" -> "image/bmp"
            "CSV" -> "text/csv"
            "TXT", "LOG" -> "text/plain"
            "JSON" -> "application/json"
            else -> "application/octet-stream"
        }
    }
}

/**
 * The instrument's files under /openosc (MMEM:CAT?, MMEM:DATA?, MMEM:DEL): screenshots,
 * DMM logs, waveform captures, decoder logs and Bode (FRA) results.
 */
class FileStore(private val session: ScpiSession) {
    suspend fun list(folder: String): List<RemoteFile> {
        val out = ArrayList<RemoteFile>()
        var start = 0
        var guard = 0
        while (guard++ < 200) {
            val page = Lists.catalogPage(session.query("MMEM:CAT? \"$folder\",$start")) ?: break
            page.items.forEach { (name, size) -> out += RemoteFile(folder, name, size) }
            if (out.size >= page.total) break
            // A name too long for a reply gives an empty page: skip that entry.
            start += if (page.count > 0) page.count else 1
        }
        return out.sortedByDescending { it.name }
    }

    /** The file's bytes, unpacked when it is a .GZ export. Null when the transfer failed. */
    suspend fun download(file: RemoteFile, unpack: Boolean = true): ByteArray? {
        // ~100 kB/s over the virtual COM port, at least 10 s.
        val timeout = 10_000L + file.size / 50
        val raw = session.queryBlock("MMEM:DATA? \"${file.path}\"", timeout) ?: return null
        return if (unpack && file.gzip) gunzip(raw) else raw
    }

    /** Deletes a file; returns the instrument's error, or null when it was deleted. */
    suspend fun delete(file: RemoteFile): String? = session.commandResult("MMEM:DEL \"${file.path}\"").firstOrNull()

    companion object {
        val FOLDERS = listOf("SCREENSHOTS", "LOGS", "CAPTURES", "DECODE", "FRA")

        fun gunzip(data: ByteArray): ByteArray = GZIPInputStream(ByteArrayInputStream(data)).use { it.readBytes() }
    }
}
