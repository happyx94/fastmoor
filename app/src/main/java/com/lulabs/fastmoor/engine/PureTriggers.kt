package com.lulabs.fastmoor.engine

import com.lulabs.fastmoor.util.Json
import java.net.InetAddress
import java.security.MessageDigest
import java.util.Locale

/*
 * Phase-2 TRIGGERS lane helpers that need no android.* (JVM-tested by test/jvm/engine/P2TriggerTests.kt via
 * tools/engine_test.sh): per-trigger matching, the webhook peer allow-list / request parsing / tokens, geofence
 * validation, NFC text, foreground-app tracking, headphone and phone-call transitions, and text for the phase-2 needs.
 * (The actions lane's pure helpers live in PureP2Actions.kt.)
 */

/** Labels, Settings screens and runtime permissions per [Need] (for the Setup UI and editor badges). */
object NeedInfo {
    /** Short badge text, e.g. "Needs notification access". */
    fun label(n: Need): String = when (n.name) {
        "ADB" -> "Needs pairing"
        "WRITE_SECURE_SETTINGS" -> "Needs permission"
        "NOTIFICATIONS" -> "Uses notifications"
        "EXACT_ALARM" -> "Uses exact alarms"
        "LOCATION" -> "Needs location"
        "NOTIF_POLICY" -> "Needs Do Not Disturb access"
        "CAMERA_TORCH" -> "Uses the flashlight"
        "NOTIF_ACCESS" -> "Needs notification access"
        "USAGE_ACCESS" -> "Needs usage access"
        "BLUETOOTH" -> "Needs Bluetooth access"
        "SMS" -> "Needs SMS access"
        "PHONE" -> "Needs phone access"
        "BACKGROUND_LOCATION" -> "Needs location all the time"
        "NFC" -> "Needs NFC"
        "WEBHOOK" -> "Needs the webhook server on"
        else -> "Needs " + n.name.lowercase(Locale.US).replace('_', ' ')
    }

    /** One plain sentence for a Setup row explaining why. */
    fun why(n: Need): String = when (n.name) {
        "NOTIF_ACCESS" -> "Lets “Notification received” macros see notifications. Fastmoor only reads them while such a macro is on."
        "USAGE_ACCESS" -> "Lets “App opened/closed” macros see which app is in front. Checked every 2 s, only while the screen is on and such a macro is on."
        "BLUETOOTH" -> "Lets Bluetooth macros see when a device connects or disconnects."
        "SMS" -> "Lets “Text message received” macros read incoming texts."
        "PHONE" -> "Lets call macros see incoming and ended calls. Call log access adds the caller's number."
        "BACKGROUND_LOCATION" -> "Lets area (geofence) macros run while Fastmoor is in the background. Choose “Allow all the time”."
        "NFC" -> "NFC must be on to scan tags."
        "WEBHOOK" -> "Turns on Fastmoor's local web server so apps on this phone, your Tailscale devices and Wi-Fi networks you trust can run webhook macros."
        else -> label(n)
    }

    /**
     * android.provider.Settings action that grants [n], or null when it's a runtime permission (request it from an
     * Activity with [runtimePermissions], fall back to [APP_SETTINGS] + package URI) or an in-app switch (WEBHOOK).
     */
    fun settingsAction(n: Need): String? = when (n.name) {
        "NOTIF_ACCESS" -> "android.settings.ACTION_NOTIFICATION_LISTENER_SETTINGS"
        "USAGE_ACCESS" -> "android.settings.USAGE_ACCESS_SETTINGS"
        "NFC" -> "android.settings.NFC_SETTINGS"
        "NOTIF_POLICY" -> "android.settings.NOTIFICATION_POLICY_ACCESS_SETTINGS"
        "EXACT_ALARM" -> "android.settings.REQUEST_SCHEDULE_EXACT_ALARM"
        else -> null
    }

    const val APP_SETTINGS = "android.settings.APPLICATION_DETAILS_SETTINGS"

    /** Runtime permissions to request for [n] on [sdk] (first = required; PHONE's READ_CALL_LOG is optional, for the number). */
    fun runtimePermissions(n: Need, sdk: Int): List<String> = when (n.name) {
        "BLUETOOTH" -> if (sdk >= 31) listOf("android.permission.BLUETOOTH_CONNECT") else emptyList()
        "SMS" -> listOf("android.permission.RECEIVE_SMS")
        "PHONE" -> listOf("android.permission.READ_PHONE_STATE", "android.permission.READ_CALL_LOG")
        "LOCATION" -> listOf("android.permission.ACCESS_FINE_LOCATION", "android.permission.ACCESS_COARSE_LOCATION")
        // Request on its own AFTER fine location is granted (Android then opens the "Allow all the time" page).
        "BACKGROUND_LOCATION" -> listOf("android.permission.ACCESS_BACKGROUND_LOCATION")
        "NOTIFICATIONS" -> if (sdk >= 33) listOf("android.permission.POST_NOTIFICATIONS") else emptyList()
        else -> emptyList()
    }
}

/** Private-address test (loopback, RFC1918, link-local, 100.64.0.0/10, fd7a:115c:a1e0::/48); used by [WebhookScope] for Wi-Fi peers. */
object NetCidr {
    private val V4 = Regex("""(\d{1,3})\.(\d{1,3})\.(\d{1,3})\.(\d{1,3})""")

    /** Numeric IPv4/IPv6 literal → bytes, never a DNS lookup. Accepts "/1.2.3.4", "[::1]", "fe80::1%wlan0". */
    fun parse(s: String?): ByteArray? {
        val t = (s ?: return null).trim().removePrefix("/").removeSurrounding("[", "]").substringBefore('%')
        if (t.isEmpty()) return null
        V4.matchEntire(t)?.let { m ->
            val b = m.groupValues.drop(1).map { it.toInt() }
            if (b.any { it > 255 }) return null
            return ByteArray(4) { b[it].toByte() }
        }
        if (!t.contains(':') || !t.all { it.isDigit() || it in 'a'..'f' || it in 'A'..'F' || it == ':' || it == '.' }) return null
        return try { InetAddress.getByName(t).address } catch (_: Exception) { null }
    }

    fun inCidr(ip: ByteArray, net: ByteArray, prefix: Int): Boolean {
        if (ip.size != net.size || prefix < 0 || prefix > ip.size * 8) return false
        var bits = prefix; var i = 0
        while (bits > 0) {
            val mask = if (bits >= 8) 0xff else (0xff shl (8 - bits)) and 0xff
            if ((ip[i].toInt() and mask) != (net[i].toInt() and mask)) return false
            bits -= 8; i++
        }
        return true
    }

    private fun v4(a: Int, b: Int, c: Int, d: Int) = byteArrayOf(a.toByte(), b.toByte(), c.toByte(), d.toByte())
    private val NETS4 = listOf(v4(127, 0, 0, 0) to 8, v4(10, 0, 0, 0) to 8, v4(172, 16, 0, 0) to 12, v4(192, 168, 0, 0) to 16,
        v4(169, 254, 0, 0) to 16, v4(100, 64, 0, 0) to 10)
    private val LOOP6 = ByteArray(16).also { it[15] = 1 }
    private val LINK6 = ByteArray(16).also { it[0] = 0xfe.toByte(); it[1] = 0x80.toByte() }
    private val TS6 = ByteArray(16).also { b -> intArrayOf(0xfd, 0x7a, 0x11, 0x5c, 0xa1, 0xe0).forEachIndexed { i, v -> b[i] = v.toByte() } }

    fun allowed(ip: ByteArray?): Boolean {
        if (ip == null) return false
        if (ip.size == 4) return NETS4.any { (n, p) -> inCidr(ip, n, p) }
        if (ip.size != 16) return false
        // IPv4-mapped ::ffff:a.b.c.d
        if ((0 until 10).all { ip[it].toInt() == 0 } && ip[10].toInt() and 0xff == 0xff && ip[11].toInt() and 0xff == 0xff)
            return allowed(ip.copyOfRange(12, 16))
        return ip.contentEquals(LOOP6) || inCidr(ip, LINK6, 10) || inCidr(ip, TS6, 48)
    }

    fun allowed(s: String?): Boolean = allowed(parse(s))
}

/**
 * Which accepted webhook connections are answered, decided on the LOCAL side of the socket (review P1: a private-looking
 * peer address alone proves nothing on café / hotel / carrier networks, and 100.64/10 is all of carrier-grade NAT).
 *  - LOOPBACK: local + peer loopback (apps on this phone, `adb forward`) — always answered.
 *  - TAILSCALE: local address is on a `tun*` interface AND inside 100.64/10 or fd7a:115c:a1e0::/48, peer in the same — answered.
 *  - WIFI: local address belongs to the current Wi-Fi network and the peer is RFC1918 / link-local — answered only when the
 *    user has trusted the current Wi-Fi network by name (checked by the caller).
 *  - null: everything else (mobile data, other VPNs, unknown interfaces) — dropped without a response.
 */
object WebhookScope {
    enum class Via { LOOPBACK, TAILSCALE, WIFI }

    private val CGNAT = byteArrayOf(100, 64, 0, 0)
    private val TS6 = ByteArray(16).also { b -> intArrayOf(0xfd, 0x7a, 0x11, 0x5c, 0xa1, 0xe0).forEachIndexed { i, v -> b[i] = v.toByte() } }

    fun loopback(ip: ByteArray?): Boolean = ip != null && (
        (ip.size == 4 && ip[0].toInt() == 127) || (ip.size == 16 && ip.copyOfRange(0, 15).all { it.toInt() == 0 } && ip[15].toInt() == 1) ||
            (ip.size == 16 && v4mapped(ip) && ip[12].toInt() == 127))

    fun tailnet(ip: ByteArray?): Boolean = ip != null && when {
        ip.size == 4 -> NetCidr.inCidr(ip, CGNAT, 10)
        ip.size == 16 && v4mapped(ip) -> NetCidr.inCidr(ip.copyOfRange(12, 16), CGNAT, 10)
        ip.size == 16 -> NetCidr.inCidr(ip, TS6, 48)
        else -> false
    }

    private fun v4mapped(ip: ByteArray) = (0 until 10).all { ip[it].toInt() == 0 } && (ip[10].toInt() and 0xff) == 0xff && (ip[11].toInt() and 0xff) == 0xff

    /** [localIface] = name of the interface owning the local address (null if unknown); [localIsWifi] = the local address is on the Wi-Fi network. */
    fun classify(local: ByteArray?, peer: ByteArray?, localIface: String?, localIsWifi: Boolean): Via? = when {
        loopback(local) && loopback(peer) -> Via.LOOPBACK
        localIface?.startsWith("tun") == true && tailnet(local) && tailnet(peer) -> Via.TAILSCALE
        localIsWifi && !tailnet(peer) && !loopback(peer) && NetCidr.allowed(peer) -> Via.WIFI
        else -> null
    }

    /** Trusted Wi-Fi names are stored as one name per line. */
    fun parseNames(s: String?): List<String> = s.orEmpty().split('\n').map { it.trim() }.filter { it.isNotEmpty() }.distinct()
    fun joinNames(names: Collection<String>): String = names.map { it.trim() }.filter { it.isNotEmpty() }.distinct().joinToString("\n")
}

/** Geofence parameter validation (latitude / longitude / radius ≥ 100 m / event). */
/** TRIGGER log line fields (review P0 + regression test): webhook payloads only by size; private keys as "<n chars>". */
object TriggerLog {
    val PRIVATE_KEYS = setOf("title", "text", "body", "number", "from", "query", "payload", "json", "address")

    fun fields(type: String, data: Map<String, String>): List<Pair<String, String>> =
        if (type == "webhook") listOf("macro_id" to (data["macro_id"] ?: ""), "fields" to data.size.toString())
        else data.entries.map { (k, v) -> k to (if (k in PRIVATE_KEYS && v.isNotEmpty()) "<${v.length} chars>" else v) }
}

/**
 * Geofence state machine (review P1): Android's proximity alert reports the INITIAL state ("already inside" → ENTER) on
 * its first fix after arming, which can come minutes later (reboot, Location off, indoors, Doze). Instead of a timer,
 * Fastmoor decides the initial state when it arms (last known location ≤10 min old, else the state from before the re-arm,
 * else unknown) and judges every report against it.
 */
object GeoState {
    const val FLAP_MS = 180_000L          // a transition this soon after a fired one is GPS flapping at the edge
    const val LAST_KNOWN_MAX_AGE_MS = 600_000L
    const val INSIDE = "inside"; const val OUTSIDE = "outside"; const val UNKNOWN = "unknown"

    /** [first] = no report seen since the (re)arm; [lastEvent]/[lastAt] = the last transition that fired. */
    data class S(val state: String, val first: Boolean, val lastEvent: String?, val lastAt: Long)
    data class D(val fire: Boolean, val next: S, val reason: String)

    /** Great-circle distance in metres (haversine, mean Earth radius). */
    fun distanceM(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val r = 6_371_008.8
        val dLat = Math.toRadians(lat2 - lat1); val dLon = Math.toRadians(lon2 - lon1)
        val a = Math.sin(dLat / 2).let { it * it } + Math.cos(Math.toRadians(lat1)) * Math.cos(Math.toRadians(lat2)) * Math.sin(dLon / 2).let { it * it }
        return 2 * r * Math.asin(Math.min(1.0, Math.sqrt(a)))
    }

    /** Initial state at arm time. [distM] = distance from a fresh-enough fix to the centre (null = none); [prev] = stored state. */
    fun initial(distM: Double?, accuracyM: Double, radius: Int, prev: String?): String = when {
        distM != null && distM + accuracyM <= radius -> INSIDE
        distM != null && distM - accuracyM > radius -> OUTSIDE
        distM != null -> prev?.takeIf { it == INSIDE || it == OUTSIDE } ?: (if (distM <= radius) INSIDE else OUTSIDE)
        else -> prev?.takeIf { it == INSIDE || it == OUTSIDE } ?: UNKNOWN
    }

    fun decide(s: S, entering: Boolean, now: Long): D {
        val event = if (entering) "enter" else "exit"
        val nextState = if (entering) INSIDE else OUTSIDE
        val quiet = { why: String -> D(false, S(nextState, false, s.lastEvent, s.lastAt), why) }
        if (entering && s.state == INSIDE) return quiet(if (s.first) "initial_inside" else "already_inside")
        if (!entering && s.state == OUTSIDE) return quiet("already_outside")
        if (entering && s.state == UNKNOWN && s.first) return quiet("initial_unknown")
        // Any transition within FLAP_MS of the last fired one is edge flapping (and so is the flip back after it).
        if (s.lastEvent != null && now - s.lastAt in 0 until FLAP_MS) return quiet("flap")
        return D(true, S(nextState, false, event, now), "transition")
    }

    fun encode(s: S): String = listOf(s.state, if (s.first) "1" else "0", s.lastEvent ?: "", s.lastAt.toString()).joinToString("|")
    fun decode(v: String?): S? {
        val p = v?.split('|') ?: return null
        if (p.size != 4 || p[0] !in setOf(INSIDE, OUTSIDE, UNKNOWN)) return null
        return S(p[0], p[1] == "1", p[2].ifEmpty { null }, p[3].toLongOrNull() ?: 0L)
    }
}

object GeoText {
    const val MIN_RADIUS = 100
    const val MAX_RADIUS = 100_000

    fun lat(s: String?): Double? = s?.trim()?.toDoubleOrNull()?.takeIf { !it.isNaN() && it >= -90.0 && it <= 90.0 }
    fun lon(s: String?): Double? = s?.trim()?.toDoubleOrNull()?.takeIf { !it.isNaN() && it >= -180.0 && it <= 180.0 }
    fun radius(s: String?): Int? = s?.trim()?.toDoubleOrNull()?.takeIf { !it.isNaN() && !it.isInfinite() }?.let { Math.round(it).toInt() }
        ?.takeIf { it in MIN_RADIUS..MAX_RADIUS }

    /** Latitude/longitude; also accepts "51.5007, -0.1246" pasted into the latitude field with longitude blank. */
    fun point(p: Map<String, String>): Pair<Double, Double>? {
        val la = p["latitude"]?.trim().orEmpty(); val lo = p["longitude"]?.trim().orEmpty()
        if (lo.isEmpty() && la.contains(',')) {
            val a = lat(la.substringBefore(',')); val b = lon(la.substringAfter(','))
            return if (a != null && b != null) a to b else null
        }
        val a = lat(la) ?: return null
        val b = lon(lo) ?: return null
        return a to b
    }

    class Fence(val lat: Double, val lon: Double, val radius: Int, val event: String)

    fun fence(p: Map<String, String>): Fence? {
        val (a, b) = point(p) ?: return null
        val r = radius(p["radius"]?.takeIf { it.isNotBlank() } ?: "200") ?: return null
        return Fence(a, b, r, if (p["event"] == "exit") "exit" else "enter")
    }

    /** Stable identity of the area (not the event), carried in the trigger data as "fence". */
    fun key(p: Map<String, String>): String? = fence(p)?.let { String.format(Locale.US, "%.5f,%.5f,%d", it.lat, it.lon, it.radius) }

    /** Editor-style error text, or null when valid. */
    fun error(p: Map<String, String>): String? {
        val la = p["latitude"]?.trim().orEmpty(); val lo = p["longitude"]?.trim().orEmpty()
        if (point(p) == null) return when {
            la.isEmpty() -> "Enter a latitude (or paste “lat, lon”)."
            lo.isEmpty() && !la.contains(',') -> "Enter a longitude."
            lat(la.substringBefore(',')) == null -> "Latitude must be a number from -90 to 90."
            else -> "Longitude must be a number from -180 to 180."
        }
        if (radius(p["radius"]?.takeIf { it.isNotBlank() } ?: "200") == null) return "Radius must be $MIN_RADIUS–$MAX_RADIUS m."
        return null
    }
}

/** Webhook HTTP parsing, data extraction and per-macro tokens. */
object WebhookText {
    const val MAX_BODY = 16 * 1024
    const val MAX_HEADER_BYTES = 8 * 1024
    const val MAX_FIELDS = 32
    const val MAX_VALUE = 1000
    private val TOKEN_RX = Regex("[A-Za-z0-9_-]{22,64}")
    /** Keys a caller can't set (the engine owns them). */
    private val RESERVED = setOf("macro_id", "source", "method")

    class Req(val method: String, val path: String, val query: String)

    /** "GET /run/abc?x=1 HTTP/1.1" → Req, or null when malformed. */
    fun requestLine(line: String?): Req? {
        val parts = (line ?: return null).trim().split(' ')
        if (parts.size != 3 || !parts[2].startsWith("HTTP/") || !parts[1].startsWith("/")) return null
        val target = parts[1]
        return Req(parts[0].uppercase(Locale.US), target.substringBefore('?'), if (target.contains('?')) target.substringAfter('?') else "")
    }

    /** "/run/<token>" (one optional trailing slash) → token; null for any other path. */
    fun tokenOf(path: String): String? {
        if (!path.startsWith("/run/")) return null
        val t = path.removePrefix("/run/").removeSuffix("/")
        return if (t.isNotEmpty() && !t.contains('/')) t else null
    }

    fun urlDecode(s: String): String = try { java.net.URLDecoder.decode(s, "UTF-8") } catch (_: Exception) { s }

    /** Field name usable as `${trigger_<key>}`: [A-Za-z0-9_.-], ≤40 chars; null when nothing is left or it's reserved. */
    fun key(k: String): String? {
        val c = k.trim().filter { (it.isLetterOrDigit() && it.code < 128) || it == '_' || it == '-' || it == '.' }.take(40)
        return if (c.isEmpty() || c in RESERVED) null else c
    }

    /** a=1&b=two%20words → map (URL-decoded, ≤32 fields, values ≤1000 chars). */
    fun form(q: String): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        for (pair in q.split('&')) {
            if (pair.isEmpty()) continue
            val k = key(urlDecode(pair.substringBefore('='))) ?: continue
            if (out.size >= MAX_FIELDS && k !in out) continue
            out[k] = urlDecode(if (pair.contains('=')) pair.substringAfter('=') else "").take(MAX_VALUE)
        }
        return out
    }

    private fun value(v: Any?): String = when (v) {
        null -> ""
        is String -> v
        else -> Json.stringify(v)
    }

    /** JSON object → its top-level fields (nested values as JSON text); form body → fields; anything else → "body". */
    fun bodyData(contentType: String?, body: String): Map<String, String> {
        if (body.isEmpty()) return emptyMap()
        val ct = contentType?.lowercase(Locale.US)?.substringBefore(';')?.trim().orEmpty()
        if (ct == "application/x-www-form-urlencoded") return form(body)
        val t = body.trim()
        if (ct.endsWith("json") || t.startsWith("{")) {
            val obj = try { Json.parse(t) as? Map<*, *> } catch (_: Exception) { null }
            if (obj != null) {
                val out = LinkedHashMap<String, String>()
                for ((k0, v) in obj) {
                    val k = key(k0.toString()) ?: continue
                    if (out.size >= MAX_FIELDS) break
                    out[k] = value(v).take(MAX_VALUE)
                }
                return out
            }
        }
        return mapOf("body" to body.take(MAX_VALUE))
    }

    /** Trigger data for one request: query fields, then body fields (body wins), plus "method". */
    fun data(req: Req, contentType: String?, body: String): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        out.putAll(form(req.query))
        for ((k, v) in bodyData(contentType, body)) if (out.size < MAX_FIELDS || k in out) out[k] = v
        out["method"] = req.method
        return out
    }

    /** URL-safe token from random bytes (24 bytes → 32 chars = 192 bits). */
    fun newToken(random: ByteArray): String = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(random)

    /** At least 22 URL-safe characters (≥128 bits when random). */
    fun validToken(t: String?): Boolean = t != null && TOKEN_RX.matches(t)

    /** Constant-time comparison that also hides the length (compares SHA-256 digests). */
    fun constEq(a: String?, b: String?): Boolean {
        if (a == null || b == null) return false
        val x = MessageDigest.getInstance("SHA-256").digest(a.toByteArray(Charsets.UTF_8))
        val y = MessageDigest.getInstance("SHA-256").digest(b.toByteArray(Charsets.UTF_8))
        return MessageDigest.isEqual(x, y)
    }

    /**
     * Give every webhook trigger of [m] a valid token that no other macro uses ([taken]). A valid, unused token is kept;
     * a blank one reuses the token the stored version had in that webhook slot (so saving again from an open editor keeps
     * the URL); anything else (e.g. the word "new", or a short hand-typed value) gets a fresh random token from [gen].
     */
    fun assignTokens(m: Macro, stored: Macro?, taken: Set<String>, gen: () -> String): Macro {
        if (m.triggers.none { it.type == "webhook" }) return m
        val old = stored?.triggers?.filter { it.type == "webhook" }?.map { it.params["token"]?.trim().orEmpty() } ?: emptyList()
        val used = HashSet<String>(taken)
        var slot = 0
        val out = m.triggers.map { t ->
            if (t.type != "webhook") return@map t
            val i = slot++
            val cur = t.params["token"]?.trim().orEmpty()
            val prev = old.getOrNull(i)
            val tok = when {
                validToken(cur) && cur !in used -> cur
                cur.isEmpty() && prev != null && validToken(prev) && prev !in used -> prev
                else -> {
                    var g = gen(); var n = 0
                    while ((g in used || !validToken(g)) && n++ < 8) g = gen()
                    require(validToken(g) && g !in used) { "token generator failed" }
                    g
                }
            }
            used.add(tok)
            if (tok == t.params["token"]) t else t.copy(params = t.params + ("token" to tok))
        }
        return if (out == m.triggers) m else m.copy(triggers = out)
    }
}

/** NFC tag id + NDEF text helpers. */
object NfcText {
    fun hex(b: ByteArray?): String = b?.joinToString("") { String.format(Locale.US, "%02X", it.toInt() and 0xff) } ?: ""

    /** "04:aa:bb cc" → "04AABBCC" (only hex digits kept, upper case). */
    fun norm(s: String?): String = (s ?: "").filter { it.isDigit() || it in 'a'..'f' || it in 'A'..'F' }.uppercase(Locale.US)

    /** A contactless card (bank, transit, ID: ISO-DEP without NDEF), not a sticker tag. "Any tag" macros ignore these. */
    fun isCard(tech: String?): Boolean {
        val t = (tech ?: "").split(',').map { it.trim() }
        return "IsoDep" in t && "Ndef" !in t
    }

    /** NFC Forum well-known text record ("T") payload → text, or null when malformed. */
    fun text(payload: ByteArray?): String? {
        if (payload == null || payload.isEmpty()) return null
        val status = payload[0].toInt() and 0xff
        val langLen = status and 0x3f
        if (1 + langLen > payload.size) return null
        val cs = if ((status and 0x80) != 0) Charsets.UTF_16 else Charsets.UTF_8
        return String(payload, 1 + langLen, payload.size - 1 - langLen, cs)
    }
}

/** Turns UsageEvents (1 = ACTIVITY_RESUMED) into app_opened / app_closed per package. Not thread-safe. */
class ForegroundTracker(private val ignore: Set<String> = DEFAULT_IGNORE) {
    var current: String? = null
        private set

    /** Set the starting foreground app without firing anything. */
    fun prime(pkg: String?) { if (!pkg.isNullOrEmpty() && pkg !in ignore) current = pkg }

    fun onEvent(type: Int, pkg: String?): List<Pair<String, String>> {
        if (type != RESUMED || pkg.isNullOrEmpty() || pkg in ignore || pkg == current) return emptyList()
        val out = ArrayList<Pair<String, String>>(2)
        current?.let { out.add("app_closed" to it) }
        out.add("app_opened" to pkg)
        current = pkg
        return out
    }

    companion object {
        const val RESUMED = 1
        const val PAUSED = 2
        /** Transient overlays that shouldn't count as switching apps. */
        val DEFAULT_IGNORE = setOf("com.android.systemui", "com.android.permissioncontroller", "com.google.android.permissioncontroller", "android")
    }
}

/** Headphone presence per kind ("wired", "bluetooth", "usb") → plugged / unplugged events. */
object HeadphoneLogic {
    val KINDS = listOf("wired", "bluetooth", "usb")

    /** Changes between two presence snapshots; the first snapshot (prev == null) is a silent baseline. */
    fun changes(prev: Map<String, Boolean>?, now: Map<String, Boolean>): List<Pair<String, String>> {
        if (prev == null) return emptyList()
        return KINDS.mapNotNull { k ->
            val a = prev[k] ?: false; val b = now[k] ?: false
            if (a == b) null else k to (if (b) "plugged" else "unplugged")
        }
    }
}

/** Phone-call state transitions (TelephonyManager EXTRA_STATE values "IDLE" / "RINGING" / "OFFHOOK") and number matching. */
object CallLogic {
    fun event(prev: String?, now: String?): String? = when {
        now == "RINGING" && prev != "RINGING" -> "call_incoming"
        now == "IDLE" && (prev == "RINGING" || prev == "OFFHOOK") -> "call_ended"
        else -> null
    }

    /** Rang and went back to idle without being answered. */
    fun missed(prev: String?, now: String?): Boolean = prev == "RINGING" && now == "IDLE"

    private val PHONEISH = Regex("""[0-9+()\-. ]+""")

    /**
     * Blank [want] matches anything. A phone-number-like [want] (≥3 digits) compares digits only, either way round when
     * the shorter side has ≥7 digits (so +1 555 123 4567 matches 5551234567). Otherwise case-insensitive "contains"
     * (alphanumeric senders like "Google").
     */
    fun numberMatches(want: String?, have: String?): Boolean {
        val w = want?.trim().orEmpty()
        if (w.isEmpty()) return true
        val h = have?.trim().orEmpty()
        if (h.isEmpty()) return false
        val wd = w.filter { it.isDigit() }
        if (PHONEISH.matches(w) && wd.length >= 3) {
            val hd = h.filter { it.isDigit() }
            if (hd.isEmpty()) return false
            return hd.contains(wd) || (hd.length >= 7 && wd.contains(hd))
        }
        return h.contains(w, ignoreCase = true)
    }
}

/** Matching for the phase-2 trigger ids (called from TriggerMatch.matches). */
object P2Match {
    val IDS: Set<String> = setOf("notification_received", "app_opened", "app_closed", "nfc_tag", "bluetooth_connected",
        "bluetooth_disconnected", "headphones", "sms_received", "call_incoming", "call_ended", "webhook", "geofence")

    /** Phase-2 ids whose events carry "macro_id" (only that macro is considered). */
    val TARGETED: Set<String> = setOf("webhook", "geofence")

    /** Blank [want] = any; otherwise case-insensitive "contains" in any of [hay]. */
    fun contains(want: String?, vararg hay: String?): Boolean {
        val w = want?.trim().orEmpty()
        return w.isEmpty() || hay.any { (it ?: "").contains(w, ignoreCase = true) }
    }

    /** Package match (case-insensitive). Blank [want] = [blankIsAny]. */
    fun app(want: String?, have: String?, blankIsAny: Boolean): Boolean {
        val w = want?.trim().orEmpty()
        return if (w.isEmpty()) blankIsAny else w.equals(have?.trim(), ignoreCase = true)
    }

    fun matches(t: Trig, type: String, data: Map<String, String>): Boolean {
        if (t.type != type) return false
        val p = t.params
        return when (type) {
            "notification_received" -> app(p["app"], data["app"], true) && contains(p["text"], data["title"], data["text"]) &&
                !(p["ignore_ongoing"] != "false" && data["ongoing"] == "true")
            "app_opened", "app_closed" -> app(p["app"], data["app"], false)
            "nfc_tag" -> NfcText.norm(p["tag_id"]).let { if (it.isEmpty()) !NfcText.isCard(data["tech"]) else it == NfcText.norm(data["tag_id"]) }
            "bluetooth_connected", "bluetooth_disconnected" -> {
                val w = p["device"]?.trim().orEmpty()
                w.isEmpty() || (data["name"] ?: "").contains(w, ignoreCase = true) || w.equals(data["address"]?.trim(), ignoreCase = true)
            }
            "headphones" -> {
                val st = p["state"]?.trim()?.takeIf { it.isNotEmpty() } ?: "plugged"
                val kind = p["kind"]?.trim()?.takeIf { it.isNotEmpty() } ?: "any"
                (st == "any" || st == data["state"]) && (kind == "any" || kind == data["kind"])
            }
            "sms_received" -> CallLogic.numberMatches(p["from"], data["from"]) && contains(p["text"], data["text"])
            "call_incoming", "call_ended" -> CallLogic.numberMatches(p["number"], data["number"])
            "webhook" -> data["macro_id"] != null
            "geofence" -> data["macro_id"] != null && (if (p["event"] == "exit") "exit" else "enter") == data["event"] &&
                GeoText.key(p).let { it != null && it == data["fence"] }
            else -> true
        }
    }
}

/** Sliding-window rate limiter: at most [max] hits per [windowMs]. Not thread-safe (callers synchronise). */
class RateWindow(private val max: Int, private val windowMs: Long) {
    private val times = ArrayDeque<Long>()

    private fun prune(now: Long) { while (times.isNotEmpty() && now - times.first() >= windowMs) times.removeFirst() }

    /** Record a hit at [now]; false (and not recorded) when the window is already full. */
    fun hit(now: Long): Boolean {
        prune(now)
        if (times.size >= max) return false
        times.addLast(now)
        return true
    }

    fun full(now: Long): Boolean { prune(now); return times.size >= max }
}
