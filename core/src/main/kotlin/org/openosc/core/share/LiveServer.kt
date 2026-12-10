package org.openosc.core.share

import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStream
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.security.SecureRandom
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** One channel as the browser draws it: volts at t0 + i·dt, with its V/div and offset. */
class LiveTrace(
    val name: String,
    val color: String,
    val t0: Double,
    val dt: Double,
    val values: FloatArray,
    val voltsPerDiv: Double,
    val offset: Double,
)

/** What the browser shows: the traces of the latest frame, the meter, a few readouts. */
class LiveSnapshot(
    val title: String,
    val traces: List<LiveTrace>,
    val timePerDiv: Double?,
    val windowStart: Double?,
    val meter: String?,
    val lines: List<String>,
)

/**
 * Who may open the live page. RANDOM: a new key in the address every time sharing starts.
 * FIXED: the user's own key (a password in the address), the same after a restart. OPEN: no
 * key, anyone on the network can watch.
 */
enum class LiveAccess { RANDOM, FIXED, OPEN }

/**
 * Shows the phone's live scope and meter in any browser on the same network: the phone keeps
 * the USB or Bluetooth link and serves a small page that redraws the trace a few times a
 * second, for a laptop on the bench, a projector in class or a second pair of eyes. Read-only
 * and off by default. Every request needs the [token] in the address, unless it is null (open).
 */
class LiveServer(
    private val snapshot: () -> LiveSnapshot?,
    private val token: String? = newToken(),
) {
    private var server: ServerSocket? = null
    private var pool = Executors.newCachedThreadPool { r -> Thread(r, "openosc-live").apply { isDaemon = true } }

    /** Requests answered, for the status line. */
    @Volatile var requests = 0L
        private set

    val running: Boolean get() = server?.isClosed == false
    val port: Int get() = server?.localPort ?: -1
    val path: String get() = token?.let { "/?t=$it" } ?: "/"

    /** Starts listening on [port] (0 picks a free one); returns the port. */
    fun start(port: Int = 8080): Int {
        if (running) return this.port
        if (pool.isShutdown) pool = Executors.newCachedThreadPool { r -> Thread(r, "openosc-live").apply { isDaemon = true } }
        val s = try {
            ServerSocket(port)
        } catch (_: Exception) {
            ServerSocket(0)
        }
        server = s
        pool.execute {
            while (!s.isClosed) {
                val c = try {
                    s.accept()
                } catch (_: SocketException) {
                    break
                }
                pool.execute { serve(c) }
            }
        }
        return s.localPort
    }

    fun stop() {
        try {
            server?.close()
        } catch (_: Exception) {
        }
        server = null
        pool.shutdown()
        pool.awaitTermination(500, TimeUnit.MILLISECONDS)
    }

    private fun serve(c: Socket) {
        c.use { sock ->
            sock.soTimeout = 5000
            val reader = BufferedReader(InputStreamReader(sock.getInputStream(), Charsets.ISO_8859_1))
            val line = reader.readLine() ?: return
            while (true) {
                val h = reader.readLine() ?: break
                if (h.isEmpty()) break
            }
            val parts = line.split(' ')
            val target = parts.getOrNull(1) ?: "/"
            val path = target.substringBefore('?')
            val query = target.substringAfter('?', "")
            val t = query.split('&').firstOrNull { it.startsWith("t=") }?.removePrefix("t=")
            val out = sock.getOutputStream()
            if (parts.getOrNull(0) != "GET") return respond(out, 405, "text/plain", "GET only")
            if (token != null && t != token) return respond(out, 403, "text/plain", "Open the address shown in the app (it carries a key).")
            requests++
            when (path) {
                "/" -> respond(out, 200, "text/html; charset=utf-8", page(token))
                "/data" -> respond(out, 200, "application/json", json(snapshot()))
                else -> respond(out, 404, "text/plain", "Not found")
            }
        }
    }

    private fun respond(out: OutputStream, code: Int, type: String, body: String) {
        val bytes = body.toByteArray(Charsets.UTF_8)
        val status = when (code) {
            200 -> "OK"
            403 -> "Forbidden"
            404 -> "Not Found"
            else -> "Method Not Allowed"
        }
        out.write(
            ("HTTP/1.1 $code $status\r\nContent-Type: $type\r\nContent-Length: ${bytes.size}\r\n" +
                "Cache-Control: no-store\r\nConnection: close\r\n\r\n").toByteArray(Charsets.ISO_8859_1),
        )
        out.write(bytes)
        out.flush()
    }

    companion object {
        /** At most this many points per trace go to the browser (min/max kept per bucket). */
        const val MAX_POINTS = 1200

        /** A key a person can type: 4 to 32 letters, digits, '-', '_' or '.', so it goes into an address as it is. */
        fun validKey(key: String): Boolean = key.length in 4..32 && key.all { (it in 'a'..'z') || (it in 'A'..'Z') || (it in '0'..'9') || it in "-_." }

        /** The key for [access]: a new random one, the [kept] one (a new one when that is not valid), or none. */
        fun keyFor(access: LiveAccess, kept: String?): String? = when (access) {
            LiveAccess.RANDOM -> newToken()
            LiveAccess.FIXED -> kept?.takeIf { validKey(it) } ?: newToken()
            LiveAccess.OPEN -> null
        }

        fun newToken(): String {
            val r = SecureRandom()
            val abc = "abcdefghjkmnpqrstuvwxyz23456789"
            return String(CharArray(8) { abc[r.nextInt(abc.length)] })
        }

        /** The phone's addresses on the local network (Wi-Fi, hotspot, Ethernet). */
        fun localAddresses(): List<String> = try {
            NetworkInterface.getNetworkInterfaces().toList()
                .filter { it.isUp && !it.isLoopback }
                .flatMap { it.inetAddresses.toList() }
                .filter { it is java.net.Inet4Address && it.isSiteLocalAddress }
                .map(InetAddress::getHostAddress)
                .distinct()
        } catch (_: Exception) {
            emptyList()
        }

        private fun num(v: Double?): String = if (v == null || !v.isFinite()) "null" else String.format(Locale.ROOT, "%.6g", v)

        private fun str(s: String): String = buildString {
            append('"')
            for (ch in s) {
                when {
                    ch == '"' -> append("\\\"")
                    ch == '\\' -> append("\\\\")
                    ch == '\n' -> append("\\n")
                    ch < ' ' -> append(String.format(Locale.ROOT, "\\u%04x", ch.code))
                    else -> append(ch)
                }
            }
            append('"')
        }

        /** Min/max decimation so short spikes survive the trip to the browser. */
        fun decimate(v: FloatArray, max: Int = MAX_POINTS): FloatArray {
            if (v.size <= max) return v
            val buckets = max / 2
            val out = FloatArray(buckets * 2)
            for (b in 0 until buckets) {
                val a = (b.toLong() * v.size / buckets).toInt()
                val e = ((b + 1L) * v.size / buckets).toInt().coerceAtLeast(a + 1)
                var lo = v[a]
                var hi = v[a]
                var iLo = a
                var iHi = a
                for (i in a until e) {
                    if (v[i] < lo) { lo = v[i]; iLo = i }
                    if (v[i] > hi) { hi = v[i]; iHi = i }
                }
                // Keep the time order of the two extremes.
                out[2 * b] = if (iLo <= iHi) lo else hi
                out[2 * b + 1] = if (iLo <= iHi) hi else lo
            }
            return out
        }

        fun json(s: LiveSnapshot?): String = buildString {
            if (s == null) return "{\"title\":\"Not connected\",\"traces\":[],\"lines\":[]}"
            append("{\"title\":").append(str(s.title))
            append(",\"timePerDiv\":").append(num(s.timePerDiv))
            append(",\"windowStart\":").append(num(s.windowStart))
            append(",\"meter\":").append(s.meter?.let { str(it) } ?: "null")
            append(",\"lines\":[").append(s.lines.joinToString(",") { str(it) }).append(']')
            append(",\"traces\":[")
            s.traces.forEachIndexed { i, t ->
                if (i > 0) append(',')
                val d = decimate(t.values)
                val dt = t.dt * t.values.size / d.size
                append("{\"name\":").append(str(t.name)).append(",\"color\":").append(str(t.color))
                append(",\"t0\":").append(num(t.t0)).append(",\"dt\":").append(num(dt))
                append(",\"vdiv\":").append(num(t.voltsPerDiv)).append(",\"offset\":").append(num(t.offset))
                append(",\"v\":[")
                for (k in d.indices) {
                    if (k > 0) append(',')
                    append(String.format(Locale.ROOT, "%.4g", d[k]))
                }
                append("]}")
            }
            append("]}")
        }

        private fun page(token: String?): String = PAGE.replace("__QUERY__", token?.let { "?t=$it" } ?: "")

        private val PAGE = """
<!DOCTYPE html>
<html lang="en"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
<title>OpenOSC live</title>
<style>
 body{margin:0;background:#0B0F14;color:#E6EDF3;font-family:system-ui,sans-serif}
 header{display:flex;gap:16px;align-items:baseline;padding:10px 16px}
 h1{font-size:18px;margin:0;font-weight:600} #st{color:#8B98A5;font-size:13px}
 #wrap{padding:0 16px} canvas{width:100%;height:62vh;background:#131A22;border-radius:12px;display:block}
 #meter{font:700 48px ui-monospace,monospace;margin:12px 16px 0}
 #lines{font:14px ui-monospace,monospace;color:#8B98A5;margin:8px 16px 24px;white-space:pre-wrap}
</style></head><body>
<header><h1 id="title">OpenOSC live</h1><span id="st">connecting…</span></header>
<div id="wrap"><canvas id="c"></canvas></div><div id="meter"></div><div id="lines"></div>
<script>
const c=document.getElementById('c'),g=c.getContext('2d');let last=0;
function fmt(v,u){if(v==null)return'--';const a=Math.abs(v),p=[[1e9,'G'],[1e6,'M'],[1e3,'k'],[1,''],[1e-3,'m'],[1e-6,'µ'],[1e-9,'n']];
 for(const [s,n] of p){if(a>=s*0.9995||s==1e-9)return (v/s).toPrecision(3)+' '+n+u}}
function draw(d){const w=c.clientWidth*devicePixelRatio,h=c.clientHeight*devicePixelRatio;c.width=w;c.height=h;
 g.strokeStyle='#243241';g.lineWidth=1;for(let i=0;i<=10;i++){const x=i*w/10;g.beginPath();g.moveTo(x,0);g.lineTo(x,h);g.stroke()}
 for(let i=0;i<=8;i++){const y=i*h/8;g.beginPath();g.moveTo(0,y);g.lineTo(w,y);g.stroke()}
 g.strokeStyle='#3A4A5C';g.beginPath();g.moveTo(w/2,0);g.lineTo(w/2,h);g.moveTo(0,h/2);g.lineTo(w,h/2);g.stroke();
 const tpd=d.timePerDiv,ts=d.windowStart;
 for(const t of d.traces){if(!t.v.length)continue;g.strokeStyle=t.color;g.lineWidth=2*devicePixelRatio;g.beginPath();
  const span=tpd?10*tpd:(t.v.length-1)*t.dt,start=ts!=null?ts:t.t0;
  t.v.forEach((v,i)=>{const x=((t.t0+i*t.dt)-start)/span*w,y=h/2-(v+(t.offset||0))/(t.vdiv||1)*h/8;i?g.lineTo(x,y):g.moveTo(x,y)});g.stroke()}
 g.font=(13*devicePixelRatio)+'px ui-monospace,monospace';let y=18*devicePixelRatio;
 for(const t of d.traces){g.fillStyle=t.color;g.fillText(t.name+'  '+fmt(t.vdiv,'V')+'/div',8*devicePixelRatio,y);y+=18*devicePixelRatio}
 if(tpd){g.fillStyle='#E6EDF3';g.textAlign='right';g.fillText(fmt(tpd,'s')+'/div',w-8*devicePixelRatio,18*devicePixelRatio);g.textAlign='left'}}
async function tick(){try{const r=await fetch('/data__QUERY__',{cache:'no-store'});const d=await r.json();
 document.getElementById('title').textContent=d.title;document.getElementById('meter').textContent=d.meter||'';
 document.getElementById('lines').textContent=d.lines.join('\n');draw(d);const now=performance.now();
 document.getElementById('st').textContent=last?Math.round(1000/(now-last))+' fps':'live';last=now}
 catch(e){document.getElementById('st').textContent='connection lost, retrying…'}setTimeout(tick,150)}
tick();
</script></body></html>
""".trimIndent()
    }
}
