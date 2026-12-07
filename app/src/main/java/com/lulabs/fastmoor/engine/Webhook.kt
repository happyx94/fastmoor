package com.lulabs.fastmoor.engine

import android.content.Context
import com.lulabs.fastmoor.adb.SelfAdb
import com.lulabs.fastmoor.core.Bg
import com.lulabs.fastmoor.core.EventLog
import com.lulabs.fastmoor.core.Prefs
import com.lulabs.fastmoor.util.Json
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.NetworkInterface
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import java.net.ServerSocket
import java.net.Socket
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicInteger

/**
 * Local webhook server for the `webhook` trigger: a plain [ServerSocket] on its own thread, started by the foreground
 * service (P2Listeners) only while the switch is on AND an enabled macro has a webhook trigger. Which connections are
 * answered is decided on the local side of the socket ([WebhookScope]): this phone (loopback) and Tailscale always;
 * Wi-Fi only on networks the user trusted by name; mobile data and everything else is dropped without a response.
 * `GET|POST /run/<token>` → queues `webhook` for the macro owning <token> (query + JSON/form body fields as data) and
 * answers 202 {"ok":true,"queued":true,"macro":…} (the run may still be skipped by its constraints, debounce or limits).
 * 404 unknown token / path, 405 other methods, 411 chunked, 413 body > 16 KB, 431 headers > 8 KB, 2 s read timeout,
 * ≤2 open connections per peer. Over a rate limit (20 / 10 s per peer, 60 / 10 s total, or 10 wrong tokens / min per peer)
 * the connection is closed at accept time with no response (EVT WEBHOOK_REJECT why=rate; curl sees code 000); only a
 * peer locked out between accept and its request line gets 429. Tokens are never logged. EVT: WEBHOOK_SERVER state=…, WEBHOOK_HIT,
 * WEBHOOK_REJECT why=network|untrusted_wifi|rate|conn.
 */
object Webhook {
    const val DEFAULT_PORT = 8765
    private const val K_ON = "webhook_enabled"
    private const val K_PORT = "webhook_port"
    private const val READ_TIMEOUT_MS = 2000
    private const val MAX_CONN = 4
    private const val MAX_CONN_PER_PEER = 2
    private const val K_WIFI = "webhook_wifi_names"

    @Volatile var running: Boolean = false
        private set
    @Volatile private var server: ServerSocket? = null
    @Volatile private var boundPort = 0
    @Volatile private var lastError: String? = null
    @Volatile private var wanted = false
    private val active = AtomicInteger(0)
    private val perPeer = HashMap<String, Int>()
    private val lock = Any()
    private val rng = SecureRandom()

    // ---- settings API for the Setup/Status UI ----
    fun enabled(ctx: Context): Boolean = Prefs.get(ctx).getBoolean(K_ON, false)

    fun setEnabled(ctx: Context, on: Boolean) {
        Prefs.get(ctx).edit().putBoolean(K_ON, on).apply()
        EventLog.add(ctx, "WEBHOOK_SWITCH", "on" to on)
        TriggerHub.refresh(ctx)
    }

    fun port(ctx: Context): Int = Prefs.get(ctx).getInt(K_PORT, DEFAULT_PORT).takeIf { it in 1024..65535 } ?: DEFAULT_PORT

    /** 1024–65535; restarts the server on the new port. */
    fun setPort(ctx: Context, port: Int): Boolean {
        if (port !in 1024..65535) return false
        Prefs.get(ctx).edit().putInt(K_PORT, port).apply()
        if (running && port != boundPort) { stop(); TriggerHub.refresh(ctx) }
        return true
    }

    /** Plain-English state for the Status page. */
    fun status(ctx: Context): String = when {
        !enabled(ctx) -> "Off"
        running -> "On — listening on port $boundPort"
        Engine.macros(ctx).none { m -> m.enabled && m.triggers.any { it.type == "webhook" } } -> "On — starts when a webhook macro is turned on"
        lastError != null -> "On — couldn't start: $lastError"
        else -> "On — waiting for Fastmoor's background service"
    }

    /** URLs that run the macro with [token]: Wi-Fi (only when this Wi-Fi is trusted), Tailscale, then loopback. */
    fun urls(ctx: Context, token: String): List<String> {
        val p = port(ctx)
        val wifi = if (currentWifiTrusted(ctx)) SelfAdb.wifiIpv4(ctx) else null
        return (listOfNotNull(wifi, SelfAdb.tailscaleIpv4()) + "127.0.0.1").distinct().map { "http://$it:$p/run/$token" }
    }

    // ---- trusted Wi-Fi networks (by name; reading the name needs the Location permission) ----
    fun trustedWifi(ctx: Context): List<String> = WebhookScope.parseNames(Prefs.get(ctx).getString(K_WIFI, null))

    fun setWifiTrusted(ctx: Context, name: String, trusted: Boolean) {
        val now = trustedWifi(ctx).filter { it != name } + (if (trusted) listOf(name) else emptyList())
        Prefs.get(ctx).edit().putString(K_WIFI, WebhookScope.joinNames(now)).apply()
        EventLog.add(ctx, "WEBHOOK_WIFI", "trusted" to trusted, "count" to now.size)
    }

    /** True only when the current Wi-Fi name is readable and on the trusted list. */
    fun currentWifiTrusted(ctx: Context): Boolean {
        val names = trustedWifi(ctx)
        if (names.isEmpty()) return false
        val ssid = DeviceState.ssid(ctx) ?: return false
        return ssid in names
    }

    private fun ifaceOf(a: java.net.InetAddress?): String? = try { a?.let { NetworkInterface.getByInetAddress(it)?.name } } catch (_: Exception) { null }

    private fun onWifi(ctx: Context, a: java.net.InetAddress?): Boolean {
        if (a == null) return false
        val cm = ctx.getSystemService(ConnectivityManager::class.java) ?: return false
        return try {
            cm.allNetworks.any { n ->
                cm.getNetworkCapabilities(n)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true &&
                    cm.getLinkProperties(n)?.linkAddresses?.any { it.address == a } == true
            }
        } catch (_: Exception) { false }
    }

    private fun peerOpen(ip: String): Boolean = synchronized(perPeer) {
        val n = perPeer[ip] ?: 0
        if (n >= MAX_CONN_PER_PEER) false else { perPeer[ip] = n + 1; true }
    }

    private fun peerClose(ip: String) = synchronized(perPeer) {
        val n = (perPeer[ip] ?: 1) - 1
        if (n <= 0) perPeer.remove(ip) else perPeer[ip] = n
    }

    /** New random token (24 bytes, 32 URL-safe chars). */
    fun newToken(): String = WebhookText.newToken(ByteArray(24).also { rng.nextBytes(it) })

    /** Fill in / keep webhook tokens on save (see [WebhookText.assignTokens]). */
    fun withTokens(m: Macro): Macro {
        if (m.triggers.none { it.type == "webhook" }) return m
        val taken = Store.macros().filter { it.id != m.id }.flatMap { o -> o.triggers.filter { it.type == "webhook" }.mapNotNull { it.params["token"] } }.toSet()
        return WebhookText.assignTokens(m, Store.get(m.id), taken) { newToken() }
    }

    // ---- lifecycle (called by P2Listeners inside FastmoorService) ----
    fun sync(ctx: Context, want: Boolean) {
        wanted = want
        if (want) start(ctx.applicationContext) else stop()
    }

    private fun start(app: Context) {
        synchronized(lock) {
            val port = port(app)
            if (server != null && boundPort == port) return
            closeServer()
            val s = try {
                ServerSocket().apply { reuseAddress = true; bind(InetSocketAddress(port), 8) }
            } catch (e: Exception) {
                lastError = if (e is java.net.BindException) "port $port is in use" else (e.message ?: e.javaClass.simpleName)
                EventLog.add(app, "WEBHOOK_SERVER", "state" to "error", "port" to port, "error" to lastError)
                return
            }
            server = s; boundPort = port; lastError = null; running = true
            EventLog.add(app, "WEBHOOK_SERVER", "state" to "listening", "port" to port)
            Thread({ acceptLoop(app, s) }, "fastmoor-webhook").apply { isDaemon = true }.start()
        }
    }

    fun stop() {
        synchronized(lock) { closeServer() }
    }

    private fun closeServer() {
        val s = server ?: return
        server = null; running = false
        try { s.close() } catch (_: Exception) {}
    }

    private fun acceptLoop(app: Context, s: ServerSocket) {
        while (!s.isClosed) {
            val c = try { s.accept() } catch (_: Exception) { break }
            val ip = c.inetAddress?.hostAddress ?: "?"
            val via = WebhookScope.classify(c.localAddress?.address, c.inetAddress?.address, ifaceOf(c.localAddress), onWifi(app, c.localAddress))
            val why = when {
                via == null -> "network"
                via == WebhookScope.Via.WIFI && !currentWifiTrusted(app) -> "untrusted_wifi"
                !RateLimit.allow(ip) -> "rate"          // before any byte is read (review P2: slow-header hogging)
                else -> null
            }
            if (why != null) {
                RateLimit.logReject(app, ip, why)
                try { c.close() } catch (_: Exception) {}
                continue
            }
            if (!peerOpen(ip)) { RateLimit.logReject(app, ip, "conn"); try { c.close() } catch (_: Exception) {}; continue }
            if (active.incrementAndGet() > MAX_CONN) {
                active.decrementAndGet(); peerClose(ip)
                Bg.io.execute { try { c.soTimeout = 500; respond(c, 503, """{"ok":false,"error":"busy"}""") } catch (_: Exception) {} finally { try { c.close() } catch (_: Exception) {} } }
                continue
            }
            Bg.io.execute {
                try { handle(app, c) } catch (_: Exception) {} finally { active.decrementAndGet(); peerClose(ip); try { c.close() } catch (_: Exception) {} }
            }
        }
        synchronized(lock) { if (server === s) { server = null; running = false } }
        EventLog.add(app, "WEBHOOK_SERVER", "state" to "stopped")
    }

    private fun handle(app: Context, c: Socket) {
        c.soTimeout = READ_TIMEOUT_MS
        val deadline = System.currentTimeMillis() + 3L * READ_TIMEOUT_MS // whole-request cap (slow senders)
        val ip = c.inetAddress?.hostAddress ?: "?"
        val inp = BufferedInputStream(c.getInputStream())
        val head = readHead(inp, deadline) ?: return respond(c, 431, err("headers over 8 KB"))
        val lines = head.split("\r\n", "\n")
        val req = WebhookText.requestLine(lines.firstOrNull()) ?: return respond(c, 400, err("bad request"))
        val headers = HashMap<String, String>()
        for (l in lines.drop(1)) {
            val i = l.indexOf(':'); if (i <= 0) continue
            headers[l.substring(0, i).trim().lowercase(java.util.Locale.US)] = l.substring(i + 1).trim()
        }
        if (RateLimit.blocked(ip)) return respond(c, 429, err("too many requests"))
        if (req.method != "GET" && req.method != "POST") return respond(c, 405, err("use GET or POST"))
        val token = WebhookText.tokenOf(req.path) ?: run { RateLimit.miss(ip); return respond(c, 404, err("not found")) }
        if (headers["transfer-encoding"]?.contains("chunked", ignoreCase = true) == true) return respond(c, 411, err("send a Content-Length"))
        val len = headers["content-length"]?.let { it.toLongOrNull() ?: -1L } ?: 0L
        if (len < 0) return respond(c, 400, err("bad Content-Length"))
        if (len > WebhookText.MAX_BODY) return respond(c, 413, err("body over 16 KB"))
        if (len > 0 && headers["expect"]?.equals("100-continue", ignoreCase = true) == true) {
            c.getOutputStream().apply { write("HTTP/1.1 100 Continue\r\n\r\n".toByteArray(Charsets.ISO_8859_1)); flush() }
        }
        val body = if (len > 0) readBody(inp, len.toInt(), deadline) ?: return respond(c, 400, err("incomplete body")) else ""
        val m = find(app, token) ?: run { RateLimit.miss(ip); return respond(c, 404, err("not found")) }
        val data = WebhookText.data(req, headers["content-type"], body) + mapOf("macro_id" to m.id, "source" to "webhook")
        EventLog.add(app, "WEBHOOK_HIT", "macro" to m.id, "peer" to ip, "method" to req.method, "fields" to (data.size - 3))
        Engine.fire(app, "webhook", data)
        respond(c, 202, Json.stringify(mapOf("ok" to true, "queued" to true, "macro" to m.name)))
    }

    /** The enabled macro owning [token] (every candidate compared in constant time; no early exit). */
    private fun find(app: Context, token: String): Macro? {
        if (!WebhookText.validToken(token)) return null
        var hit: Macro? = null
        for (m in Engine.macros(app)) {
            if (!m.enabled) continue
            for (t in m.triggers) if (t.type == "webhook" && WebhookText.constEq(t.params["token"]?.trim(), token)) hit = m
        }
        return hit
    }

    /** Request line + headers up to the blank line; null when over 8 KB. Throws on EOF / timeout / deadline. */
    private fun readHead(inp: InputStream, deadline: Long): String? {
        val buf = ByteArrayOutputStream(512)
        var last = 0
        while (true) {
            if (System.currentTimeMillis() > deadline) throw java.net.SocketTimeoutException("deadline")
            val b = inp.read()
            if (b < 0) throw java.io.EOFException()
            buf.write(b)
            last = (last shl 8) or b
            if (last == 0x0d0a0d0a || (last and 0xffff) == 0x0a0a) break
            if (buf.size() > WebhookText.MAX_HEADER_BYTES) return null
        }
        return String(buf.toByteArray(), Charsets.ISO_8859_1)
    }

    private fun readBody(inp: InputStream, n: Int, deadline: Long): String? {
        val b = ByteArray(n); var off = 0
        while (off < n) {
            if (System.currentTimeMillis() > deadline) return null
            val r = try { inp.read(b, off, n - off) } catch (_: Exception) { -1 }
            if (r < 0) return null
            off += r
        }
        return String(b, Charsets.UTF_8)
    }

    private fun respond(c: Socket, code: Int, body: String) {
        val b = body.toByteArray(Charsets.UTF_8)
        val head = "HTTP/1.1 $code ${reason(code)}\r\nContent-Type: application/json; charset=utf-8\r\nContent-Length: ${b.size}\r\n" +
            "Cache-Control: no-store\r\nConnection: close\r\n\r\n"
        val out = c.getOutputStream()
        out.write(head.toByteArray(Charsets.ISO_8859_1)); out.write(b); out.flush()
    }

    private fun reason(code: Int) = when (code) {
        200 -> "OK"; 202 -> "Accepted"; 400 -> "Bad Request"; 404 -> "Not Found"; 405 -> "Method Not Allowed"; 411 -> "Length Required"
        413 -> "Payload Too Large"; 429 -> "Too Many Requests"; 431 -> "Request Header Fields Too Large"; 503 -> "Service Unavailable"
        else -> "Error"
    }

    private fun err(msg: String) = Json.stringify(mapOf("ok" to false, "error" to msg))
}

/** Per-peer (20 / 10 s), global (60 / 10 s) and wrong-token (10 / min, then connections refused at accept) limits; reject logging once a minute per peer. */
private object RateLimit {
    private val global = RateWindow(60, 10_000)
    private val peers = HashMap<String, RateWindow>()
    private val misses = HashMap<String, RateWindow>()
    private val rejectLogged = HashMap<String, Long>()

    @Synchronized fun allow(ip: String): Boolean {
        val now = System.currentTimeMillis()
        if (peers.size > 256) peers.clear()
        if (misses[ip]?.full(now) == true) return false
        return peers.getOrPut(ip) { RateWindow(20, 10_000) }.hit(now) && global.hit(now)
    }

    /** Wrong-token lockout only (the per-peer / global windows were already charged at accept time). */
    @Synchronized fun blocked(ip: String): Boolean = misses[ip]?.full(System.currentTimeMillis()) == true

    @Synchronized fun miss(ip: String) {
        if (misses.size > 256) misses.clear()
        misses.getOrPut(ip) { RateWindow(10, 60_000) }.hit(System.currentTimeMillis())
    }

    fun logReject(ctx: Context, ip: String, why: String) {
        synchronized(this) {
            val now = System.currentTimeMillis()
            if (now - (rejectLogged[ip] ?: 0L) < 60_000L) return
            if (rejectLogged.size > 256) rejectLogged.clear()
            rejectLogged[ip] = now
        }
        EventLog.add(ctx, "WEBHOOK_REJECT", "peer" to ip, "why" to why)
    }
}
