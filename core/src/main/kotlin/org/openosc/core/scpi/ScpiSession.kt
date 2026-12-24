package org.openosc.core.scpi

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout

/**
 * SCPI request/reply session over one [Transport].
 *
 * Exchanges are serialized by a fair mutex, so a control command waits for at most the
 * exchange in progress. The instrument answers in order; when a reply times out the
 * stream may still deliver it later, so the next exchange first resynchronizes: it sets
 * a marker with `*ESE <token>`, asks `*ESE?` twice and drops every line until two marker
 * lines arrive in a row (the same scheme as the zoyi_gui desktop app).
 */
class ScpiSession(private val transport: Transport) {
    private val reader = ReplyReader(transport)
    private val mutex = Mutex()
    private var dirty = false
    private var token = 170

    private val _log = MutableSharedFlow<String>(extraBufferCapacity = 256, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    private val _errors = MutableSharedFlow<String>(extraBufferCapacity = 32, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    /** Traffic and diagnostics lines: "-> cmd", "<- reply", ". note", "! problem". */
    val log: SharedFlow<String> = _log

    /** Instrument errors from SYST:ERR? checks, such as `-222,"Data out of range"`. */
    val errors: SharedFlow<String> = _errors

    /** Echo every exchange to [log] (off by default: the frame loop runs many per second). */
    @Volatile
    var traceTraffic = false

    val description: String get() = transport.description

    fun note(line: String) {
        _log.tryEmit(line)
    }

    /** Sends a set-style command. With [checkError] a SYST:ERR? follows and errors surface on [errors]. */
    suspend fun command(cmd: String, checkError: Boolean = false) {
        mutex.withLock {
            prepare()
            send(if (checkError) listOf("*CLS", cmd) else listOf(cmd))
            if (checkError) drainErrors(cmd)
        }
    }

    /** Sends several set-style commands in one write. */
    suspend fun commands(cmds: List<String>, checkError: Boolean = false) {
        if (cmds.isEmpty()) return
        mutex.withLock {
            prepare()
            send(if (checkError) listOf("*CLS") + cmds else cmds)
            if (checkError) drainErrors(cmds.last())
        }
    }

    /** A text query. Returns null on timeout; an unsupported query typically answers "NAN". */
    suspend fun query(cmd: String, timeoutMs: Long = DEFAULT_TIMEOUT_MS): String? = mutex.withLock {
        prepare()
        send(listOf(cmd))
        when (val r = receive(cmd, timeoutMs)) {
            is Reply.Text -> r.line.trim()
            is Reply.Block -> {
                note("! $cmd answered with a block")
                null
            }
            null -> null
        }
    }

    /**
     * A block query, optionally preceded by set-style [before] commands in the same write
     * (WAV:SNAP before WAV:FRAM?). Returns null when the instrument answers NAN or times out.
     */
    suspend fun queryBlock(cmd: String, timeoutMs: Long, before: List<String> = emptyList()): ByteArray? =
        mutex.withLock {
            prepare()
            send(before + cmd)
            when (val r = receive(cmd, timeoutMs)) {
                is Reply.Block -> r.data
                is Reply.Text -> {
                    if (r.line.trim() != "NAN") note("! $cmd: unexpected text '${r.line.take(60)}'")
                    null
                }
                null -> null
            }
        }

    /**
     * Sends a command that starts an instrument operation (a DMM function, range or AUTO) and
     * waits for it with *OPC? in the same lock, so other users of the link queue behind it
     * instead of timing out. Set-style commands in [before] go first in the same write.
     * Returns the errors it queued.
     */
    suspend fun operation(cmd: String, timeoutMs: Long = 10_000, before: List<String> = emptyList()): List<String> = mutex.withLock {
        prepare()
        send(listOf("*CLS") + before + listOf(cmd, "*OPC?"))
        receive("*OPC?", timeoutMs)
        val out = mutableListOf<String>()
        repeat(8) {
            send(listOf("SYST:ERR?"))
            val line = (receive("SYST:ERR?", DEFAULT_TIMEOUT_MS) as? Reply.Text)?.line?.trim() ?: return@withLock out
            if (line.startsWith("0") || line.startsWith("+0")) return@withLock out
            out += line
        }
        out
    }

    /**
     * Sends a command with a definite-length binary block argument (`HEADER #<d><len><bytes>`),
     * optionally preceded by set-style commands, and returns the errors it queued.
     */
    suspend fun commandBlock(header: String, payload: ByteArray, before: List<String> = emptyList()): List<String> = mutex.withLock {
        prepare()
        send(listOf("*CLS") + before)
        val len = payload.size.toString()
        val head = "$header #${len.length}$len".toByteArray(Charsets.ISO_8859_1)
        val msg = ByteArray(head.size + payload.size + 1)
        System.arraycopy(head, 0, msg, 0, head.size)
        System.arraycopy(payload, 0, msg, head.size, payload.size)
        msg[msg.size - 1] = '\n'.code.toByte()
        if (traceTraffic) _log.tryEmit("-> $header #${len.length}$len <${payload.size} bytes>")
        transport.write(msg)
        val out = mutableListOf<String>()
        repeat(8) {
            send(listOf("SYST:ERR?"))
            val line = (receive("SYST:ERR?", 10_000) as? Reply.Text)?.line?.trim() ?: return@withLock out
            if (line.startsWith("0") || line.startsWith("+0")) return@withLock out
            out += line
        }
        out
    }

    /** Sends a set-style command and returns the errors it queued (empty when it was accepted). */
    suspend fun commandResult(cmd: String): List<String> = mutex.withLock {
        prepare()
        send(listOf("*CLS", cmd))
        val out = mutableListOf<String>()
        repeat(8) {
            send(listOf("SYST:ERR?"))
            val line = (receive("SYST:ERR?", DEFAULT_TIMEOUT_MS) as? Reply.Text)?.line?.trim() ?: return@withLock out
            if (line.startsWith("0") || line.startsWith("+0")) return@withLock out
            out += line
        }
        out
    }

    /** Reads the error queue (up to 8 entries) and returns the non-zero ones. */
    suspend fun readErrors(): List<String> = mutex.withLock {
        prepare()
        val out = mutableListOf<String>()
        repeat(8) {
            send(listOf("SYST:ERR?"))
            val line = (receive("SYST:ERR?", DEFAULT_TIMEOUT_MS) as? Reply.Text)?.line?.trim() ?: return@withLock out
            if (line.startsWith("0") || line.startsWith("+0")) return@withLock out
            out += line
        }
        out
    }

    fun close() {
        transport.close()
    }

    // ------------------------------------------------------------------ internals

    private suspend fun prepare() {
        if (dirty) resync()
    }

    private suspend fun send(lines: List<String>) {
        val text = lines.joinToString(separator = "\n", postfix = "\n")
        if (traceTraffic) lines.forEach { _log.tryEmit("-> $it") }
        transport.write(text.toByteArray(Charsets.ISO_8859_1))
    }

    private suspend fun receive(cmd: String, timeoutMs: Long): Reply? {
        var done = false
        try {
            val r = withTimeout(timeoutMs) { reader.readReply() }
            done = true
            if (traceTraffic) {
                _log.tryEmit(
                    when (r) {
                        is Reply.Text -> "<- ${r.line.take(120)}"
                        is Reply.Block -> "<- block ${r.data.size} bytes"
                    },
                )
            }
            return r
        } catch (e: TimeoutCancellationException) {
            note("! $cmd timed out after $timeoutMs ms")
            return null
        } finally {
            if (!done) dirty = true
        }
    }

    private suspend fun drainErrors(after: String) {
        repeat(8) {
            send(listOf("SYST:ERR?"))
            val line = (receive("SYST:ERR?", DEFAULT_TIMEOUT_MS) as? Reply.Text)?.line?.trim() ?: return
            if (line.startsWith("0") || line.startsWith("+0")) return
            _errors.tryEmit("$after: $line")
            note("! $after: $line")
        }
    }

    private suspend fun resync() {
        for (attempt in 1..3) {
            token = if (token >= 254) 171 else token + 1
            val marker = token.toString()
            reader.discardBuffered()
            transport.write("*ESE $marker\n*ESE?\n*ESE?\n".toByteArray(Charsets.ISO_8859_1))
            try {
                withTimeout(RESYNC_TIMEOUT_MS) {
                    var hits = 0
                    while (hits < 2) {
                        val line = reader.readLine().trim()
                        hits = if (line == marker) hits + 1 else 0
                    }
                }
                transport.write("*ESE 0\n".toByteArray(Charsets.ISO_8859_1))
                dirty = false
                note(". link resynchronized")
                return
            } catch (e: TimeoutCancellationException) {
                note("! resync attempt $attempt got no marker")
            } catch (e: CancellationException) {
                throw e
            }
        }
        throw LinkClosedException("the instrument stopped answering")
    }

    companion object {
        const val DEFAULT_TIMEOUT_MS = 2000L
        const val RESYNC_TIMEOUT_MS = 3000L
    }
}
