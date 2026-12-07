package com.lulabs.fastmoor.enginetest

import com.lulabs.fastmoor.engine.CallLogic
import com.lulabs.fastmoor.engine.Coverage
import com.lulabs.fastmoor.engine.ForegroundTracker
import com.lulabs.fastmoor.engine.GeoState
import com.lulabs.fastmoor.engine.GeoText
import com.lulabs.fastmoor.engine.HeadphoneLogic
import com.lulabs.fastmoor.engine.Kind
import com.lulabs.fastmoor.engine.Macro
import com.lulabs.fastmoor.engine.Need
import com.lulabs.fastmoor.engine.NeedInfo
import com.lulabs.fastmoor.engine.NetCidr
import com.lulabs.fastmoor.engine.WebhookScope
import com.lulabs.fastmoor.engine.NfcText
import com.lulabs.fastmoor.engine.P2Match
import com.lulabs.fastmoor.engine.Registry
import com.lulabs.fastmoor.engine.Trig
import com.lulabs.fastmoor.engine.TriggerLog
import com.lulabs.fastmoor.engine.TriggerMatch
import com.lulabs.fastmoor.engine.WebhookText

/*
 * Phase-2 TRIGGERS lane tests (pure code in engine/PureTriggers.kt + Registry/Coverage/TriggerMatch wiring).
 * Called from EngineTests.kt main via runP2TriggerTests { n, ok, d -> check(n, ok, d) }.
 */
fun runP2TriggerTests(check: (String, Boolean, String) -> Unit) {
    p2Coverage(check); p2Cidr(check); p2Webhook(check); p2Tokens(check); p2Geo(check); p2Nfc(check); p2Tracker(check)
    p2Calls(check); p2Match(check); p2Needs(check); p2GeoState(check); p2TriggerLog(check)
}

private fun p2GeoState(check: (String, Boolean, String) -> Unit) {
    val G = GeoState
    fun s(st: String, first: Boolean = true, last: String? = null, at: Long = 0L) = GeoState.S(st, first, last, at)
    // Initial report "already inside" (the 0.2 review P1): suppressed however late it comes.
    val d1 = G.decide(s(G.INSIDE), true, 10_000_000L)
    check("geo.state initial inside → quiet", !d1.fire && d1.reason == "initial_inside" && d1.next.state == G.INSIDE && !d1.next.first, d1.reason)
    val d2 = G.decide(s(G.UNKNOWN), true, 5L)
    check("geo.state unknown first enter → quiet", !d2.fire && d2.reason == "initial_unknown" && d2.next.state == G.INSIDE, d2.reason)
    val d3 = G.decide(s(G.OUTSIDE), true, 1_000_000L)
    check("geo.state outside → enter fires", d3.fire && d3.next.lastEvent == "enter" && d3.next.lastAt == 1_000_000L, d3.reason)
    val d4 = G.decide(d3.next, false, 1_000_000L + 60_000L)
    check("geo.state exit 1 min after enter = flap", !d4.fire && d4.reason == "flap" && d4.next.state == G.OUTSIDE, d4.reason)
    val d5 = G.decide(d4.next, true, 1_000_000L + 90_000L)
    check("geo.state flip back inside flap window quiet", !d5.fire && d5.reason == "flap", d5.reason)
    val d6 = G.decide(d5.next, false, 1_000_000L + 10 * 60_000L)
    check("geo.state real exit after window fires", d6.fire && d6.next.lastEvent == "exit", d6.reason)
    val d7 = G.decide(d6.next, false, 1_000_000L + 11 * 60_000L)
    check("geo.state duplicate exit quiet", !d7.fire && d7.reason == "already_outside", d7.reason)
    val d8 = G.decide(s(G.UNKNOWN), false, 5L)
    check("geo.state unknown first exit fires (Android never sends an initial exit)", d8.fire, d8.reason)
    val d9 = G.decide(s(G.INSIDE, first = false), true, 5L)
    check("geo.state already inside (not first) quiet", !d9.fire && d9.reason == "already_inside", d9.reason)
    // initial(): fix inside/outside with accuracy, ambiguous falls back to previous, none → previous or unknown.
    check("geo.initial inside", G.initial(50.0, 20.0, 200, null) == G.INSIDE, "")
    check("geo.initial outside", G.initial(400.0, 20.0, 200, null) == G.OUTSIDE, "")
    check("geo.initial ambiguous keeps previous", G.initial(190.0, 30.0, 200, G.OUTSIDE) == G.OUTSIDE && G.initial(190.0, 30.0, 200, null) == G.INSIDE, "")
    check("geo.initial no fix → previous/unknown", G.initial(null, 0.0, 200, G.INSIDE) == G.INSIDE && G.initial(null, 0.0, 200, null) == G.UNKNOWN &&
        G.initial(null, 0.0, 200, "garbage") == G.UNKNOWN, "")
    val enc = G.encode(GeoState.S(G.OUTSIDE, false, "exit", 123L))
    check("geo.state encode/decode", G.decode(enc) == GeoState.S(G.OUTSIDE, false, "exit", 123L) && G.decode(G.encode(s(G.UNKNOWN))) == s(G.UNKNOWN) &&
        G.decode("x|1||0") == null && G.decode(null) == null, enc)
    val dm = G.distanceM(51.5007, -0.1246, 51.5007, -0.1146) // 0.01° lon at 51.5°N ≈ 692 m
    check("geo.distance haversine", dm in 680.0..705.0, "$dm")
}

private fun p2TriggerLog(check: (String, Boolean, String) -> Unit) {
    val joined = { t: String, d: Map<String, String> -> TriggerLog.fields(t, d).joinToString(" ") { "${it.first}=${it.second}" } }
    val sms = joined("sms_received", mapOf("from" to "+12065550123", "text" to "Your code is 482913"))
    check("log.sms no number/text", "2065550123" !in sms && "482913" !in sms && "from=<12 chars>" in sms, sms)
    val n = joined("notification_received", mapOf("app" to "com.whatsapp", "title" to "Alex", "text" to "secret plan"))
    check("log.notification app kept, title/text hidden", "app=com.whatsapp" in n && "Alex" !in n && "secret" !in n, n)
    val c = joined("call_incoming", mapOf("number" to "2065550199"))
    check("log.call number hidden", "2065550199" !in c, c)
    val w = joined("webhook", mapOf("macro_id" to "m1", "token" to "tok", "q" to "hello", "json" to "{\"pin\":1234}"))
    check("log.webhook only id + count", w == "macro_id=m1 fields=4", w)
    val b = joined("bluetooth_connected", mapOf("name" to "Kona", "address" to "AA:BB:CC:DD:EE:FF"))
    check("log.bluetooth MAC hidden", "AA:BB" !in b && "name=Kona" in b, b)
}

private fun p2Coverage(check: (String, Boolean, String) -> Unit) {
    val p2 = Registry.triggers.filter { it.phase == 2 }.map { it.id }.toSet()
    val lane = p2 - Coverage.TRIGGERS_P2_UI
    check("p2.coverage lane == registry phase-2 triggers (minus UI lane)", lane == Coverage.TRIGGERS_P2_LANE,
        "missing=${lane - Coverage.TRIGGERS_P2_LANE} extra=${Coverage.TRIGGERS_P2_LANE - lane}")
    check("p2.coverage P2Match.IDS == lane", P2Match.IDS == Coverage.TRIGGERS_P2_LANE, "${P2Match.IDS - Coverage.TRIGGERS_P2_LANE}")
    check("p2.coverage service/receiver ⊂ lane", Coverage.TRIGGERS_P2_LANE.containsAll(Coverage.P2_SERVICE_TRIGGERS) &&
        Coverage.TRIGGERS_P2_LANE.containsAll(Coverage.P2_RECEIVER_TRIGGERS), "")
    check("p2.coverage no phase-1 overlap", Coverage.TRIGGERS_P2_LANE.none { it in Coverage.TRIGGERS }, "")
    check("p2.coverage 12 trigger ids", Coverage.TRIGGERS_P2_LANE.size == 12, "${Coverage.TRIGGERS_P2_LANE.size}")
    val bad = Coverage.TRIGGERS_P2_LANE.filter { id ->
        val s = Registry.find(Kind.TRIGGER, id)
        s == null || s.title.isBlank() || Registry.summary(Kind.TRIGGER, id, Registry.defaults(s)).isBlank() ||
            Registry.summary(Kind.TRIGGER, id, emptyMap()).isBlank()
    }
    check("p2.registry titles + summaries (defaults and empty)", bad.isEmpty(), "$bad")
    val gm = mapOf("app" to "com.google.android.gm", "label" to "Gmail", "text" to "code")
    check("p2.summary notification", Registry.summary(Kind.TRIGGER, "notification_received", gm) == "When a notification from Gmail arrives containing “code”",
        Registry.summary(Kind.TRIGGER, "notification_received", gm))
    check("p2.summary notification any", Registry.summary(Kind.TRIGGER, "notification_received", emptyMap()) == "When a notification from any app arrives",
        Registry.summary(Kind.TRIGGER, "notification_received", emptyMap()))
    check("p2.summary app_opened", Registry.summary(Kind.TRIGGER, "app_opened", mapOf("app" to "com.x.maps", "label" to "Maps")) == "When Maps opens", "")
    val geo = Registry.summary(Kind.TRIGGER, "geofence", mapOf("latitude" to "51.5007, -0.1246", "radius" to "300", "event" to "exit"))
    check("p2.summary geofence exit", geo == "When you leave 300 m around 51.5007, -0.1246", geo)
    check("p2.summary bluetooth", Registry.summary(Kind.TRIGGER, "bluetooth_connected", mapOf("device" to "Car")) == "When “Car” connects", "")
    check("p2.summary headphones", Registry.summary(Kind.TRIGGER, "headphones", mapOf("state" to "unplugged", "kind" to "bluetooth")) ==
        "When Bluetooth headphones are unplugged", Registry.summary(Kind.TRIGGER, "headphones", mapOf("state" to "unplugged", "kind" to "bluetooth")))
    check("p2.registry needs", Registry.find(Kind.TRIGGER, "geofence")!!.needs == setOf(Need.LOCATION, Need.BACKGROUND_LOCATION) &&
        Need.NOTIF_ACCESS in Registry.find(Kind.TRIGGER, "notification_received")!!.needs &&
        Need.WEBHOOK in Registry.find(Kind.TRIGGER, "webhook")!!.needs, "")
}

private fun p2Cidr(check: (String, Boolean, String) -> Unit) {
    val ok = listOf("127.0.0.1", "10.1.2.3", "172.16.0.1", "172.31.255.255", "192.168.1.10", "169.254.3.4", "100.64.0.1",
        "100.127.255.254", "::1", "fe80::1%wlan0", "fd7a:115c:a1e0::1", "::ffff:192.168.1.2", "/192.168.0.5", "[::1]")
    val no = listOf("8.8.8.8", "172.32.0.1", "172.15.255.255", "100.128.0.1", "100.63.255.255", "192.169.0.1", "2001:4860::8888",
        "fc00::1", "fd7a:115c:a1e1::1", "::ffff:8.8.8.8", "999.1.1.1", "example.com", "", "1.2.3")
    val okFail = ok.filterNot { NetCidr.allowed(it) }
    val noFail = no.filter { NetCidr.allowed(it) }
    check("cidr.allowed (${ok.size} addresses)", okFail.isEmpty(), "$okFail")
    check("cidr.rejected (${no.size} addresses)", noFail.isEmpty(), "$noFail")
    check("cidr.null", !NetCidr.allowed(null as String?) && !NetCidr.allowed(null as ByteArray?), "")
    check("cidr.parse no DNS for names", NetCidr.parse("localhost") == null && NetCidr.parse("a.b") == null, "")
    check("cidr.parse v4 bytes", NetCidr.parse("192.168.1.2")!!.map { it.toInt() and 0xff } == listOf(192, 168, 1, 2), "")
    // review P1: webhook scope decided on the local side of the socket
    val P = { s: String -> NetCidr.parse(s) }
    check("scope.loopback", WebhookScope.classify(P("127.0.0.1"), P("127.0.0.1"), "lo", false) == WebhookScope.Via.LOOPBACK &&
        WebhookScope.classify(P("::1"), P("::1"), "lo", false) == WebhookScope.Via.LOOPBACK, "")
    check("scope.tailscale only on tun", WebhookScope.classify(P("100.101.102.103"), P("100.64.0.9"), "tun0", false) == WebhookScope.Via.TAILSCALE &&
        WebhookScope.classify(P("100.101.102.103"), P("100.64.0.9"), "rmnet_data0", false) == null &&
        WebhookScope.classify(P("100.101.102.103"), P("100.64.0.9"), "wlan0", true) == null, "")
    check("scope.wifi private peer", WebhookScope.classify(P("192.168.1.20"), P("192.168.1.5"), "wlan0", true) == WebhookScope.Via.WIFI &&
        WebhookScope.classify(P("10.0.0.20"), P("10.0.0.5"), "wlan0", false) == null, "")
    check("scope.cellular / public peers dropped", WebhookScope.classify(P("10.20.30.40"), P("10.20.30.1"), "rmnet_data0", false) == null &&
        WebhookScope.classify(P("192.168.1.20"), P("8.8.8.8"), "wlan0", true) == null &&
        WebhookScope.classify(P("192.168.1.20"), P("100.70.0.1"), "wlan0", true) == null, "")
    check("scope.loopback peer on wifi local is not loopback", WebhookScope.classify(P("192.168.1.20"), P("127.0.0.1"), "wlan0", true) == null, "")
    check("scope.names", WebhookScope.parseNames(" Home \n\nHome\nCabin ") == listOf("Home", "Cabin") &&
        WebhookScope.joinNames(listOf("A", " A ", "B")) == "A\nB" && WebhookScope.parseNames(null).isEmpty(), "")
    check("cidr.prefix 0 / 32", NetCidr.inCidr(byteArrayOf(1, 2, 3, 4), byteArrayOf(9, 9, 9, 9), 0) &&
        NetCidr.inCidr(byteArrayOf(1, 2, 3, 4), byteArrayOf(1, 2, 3, 4), 32) && !NetCidr.inCidr(byteArrayOf(1, 2, 3, 5), byteArrayOf(1, 2, 3, 4), 32), "")
}

private fun p2Webhook(check: (String, Boolean, String) -> Unit) {
    val r = WebhookText.requestLine("GET /run/abc?x=1&y=two%20words HTTP/1.1")
    check("hook.requestLine", r != null && r.method == "GET" && r.path == "/run/abc" && r.query == "x=1&y=two%20words", "${r?.method} ${r?.path} ${r?.query}")
    check("hook.requestLine malformed", WebhookText.requestLine("GET /run/abc") == null && WebhookText.requestLine("GET run HTTP/1.1") == null &&
        WebhookText.requestLine(null) == null && WebhookText.requestLine("") == null, "")
    check("hook.requestLine lowercase method", WebhookText.requestLine("post /run/t HTTP/1.0")?.method == "POST", "")
    check("hook.tokenOf", WebhookText.tokenOf("/run/tok/") == "tok" && WebhookText.tokenOf("/run/tok") == "tok" &&
        WebhookText.tokenOf("/run/a/b") == null && WebhookText.tokenOf("/runx/a") == null && WebhookText.tokenOf("/run/") == null, "")
    val f = WebhookText.form("a=1&b=two%20words&macro_id=evil&bad key!=v&&c&source=x")
    check("hook.form", f == mapOf("a" to "1", "b" to "two words", "badkey" to "v", "c" to ""), "$f")
    check("hook.form bad escape kept", WebhookText.form("p=100%") == mapOf("p" to "100%"), "${WebhookText.form("p=100%")}")
    val many = WebhookText.form((1..40).joinToString("&") { "k$it=$it" })
    check("hook.form ≤32 fields", many.size == 32 && many["k32"] == "32" && many["k33"] == null, "${many.size}")
    check("hook.form value ≤1000", WebhookText.form("v=" + "x".repeat(1500))["v"]!!.length == 1000, "")
    val j = WebhookText.bodyData("application/json", """{"temp": 21.5, "on": true, "name": "x", "n": 3, "z": null, "nested": {"a": [1,2]}, "macro_id": "z"}""")
    check("hook.json fields", j["temp"] == "21.5" && j["on"] == "true" && j["name"] == "x" && j["n"] == "3" && j["z"] == "" && !j.containsKey("macro_id"), "$j")
    check("hook.json nested as JSON", j["nested"]?.startsWith("{") == true && j["nested"]!!.contains("\"a\""), "${j["nested"]}")
    check("hook.json without content type", WebhookText.bodyData(null, " {\"a\":\"b\"} ") == mapOf("a" to "b"), "")
    check("hook.json array → body", WebhookText.bodyData("application/json", "[1,2]") == mapOf("body" to "[1,2]"), "")
    check("hook.form body", WebhookText.bodyData("application/x-www-form-urlencoded; charset=utf-8", "a=b+c") == mapOf("a" to "b c"), "")
    check("hook.text body", WebhookText.bodyData("text/plain", "hello") == mapOf("body" to "hello") && WebhookText.bodyData("text/plain", "").isEmpty(), "")
    val d = WebhookText.data(WebhookText.requestLine("POST /run/t?a=q&b=q&method=DELETE HTTP/1.1")!!, "application/json", """{"b":"body"}""")
    check("hook.data body wins, method fixed", d == mapOf("a" to "q", "b" to "body", "method" to "POST"), "$d")
    val rw = com.lulabs.fastmoor.engine.RateWindow(3, 1000)
    val hits = listOf(0L, 100L, 200L, 300L, 999L, 1000L, 1100L, 1101L).map { rw.hit(it) }
    check("rate.window 3/1s", hits == listOf(true, true, true, false, false, true, true, false) && rw.full(1150L) && !rw.full(2200L), "$hits")
}

private fun p2Tokens(check: (String, Boolean, String) -> Unit) {
    val t = WebhookText.newToken(ByteArray(24) { it.toByte() })
    check("token.new 24 bytes → 32 url-safe chars", t.length == 32 && WebhookText.validToken(t) && !t.contains('=') && !t.contains('+') && !t.contains('/'), t)
    check("token.valid rules", !WebhookText.validToken("short") && !WebhookText.validToken("a".repeat(21)) && WebhookText.validToken("a".repeat(22)) &&
        !WebhookText.validToken("a".repeat(21) + "/") && !WebhookText.validToken(null) && !WebhookText.validToken("a".repeat(65)), "")
    check("token.constEq", WebhookText.constEq(t, String(t.toCharArray())) && !WebhookText.constEq(t, t + "x") && !WebhookText.constEq(t, t.dropLast(1) + "A".takeIf { !t.endsWith("A") }.orEmpty().ifEmpty { "B" }) &&
        !WebhookText.constEq(null, t) && !WebhookText.constEq(t, null), "")
    var n = 0
    val gen = { "gen" + "0".repeat(20) + (++n) }
    val a = "A".repeat(32); val b = "B".repeat(32)
    val fresh = Macro("m1", "x", triggers = listOf(Trig("boot"), Trig("webhook")))
    val g1 = WebhookText.assignTokens(fresh, null, emptySet(), gen)
    check("token.assign new → generated", g1.triggers[1].params["token"] == "gen" + "0".repeat(20) + "1" && g1.triggers[0] == Trig("boot"), "${g1.triggers}")
    val stored = Macro("m1", "x", triggers = listOf(Trig("webhook", mapOf("token" to a))))
    val keep = WebhookText.assignTokens(Macro("m1", "x", triggers = listOf(Trig("webhook", mapOf("token" to "")))), stored, emptySet(), gen)
    check("token.assign blank reuses stored slot", keep.triggers[0].params["token"] == a, "${keep.triggers}")
    val renew = WebhookText.assignTokens(Macro("m1", "x", triggers = listOf(Trig("webhook", mapOf("token" to "new")))), stored, emptySet(), gen)
    check("token.assign 'new' regenerates", renew.triggers[0].params["token"].let { it != a && WebhookText.validToken(it) }, "${renew.triggers}")
    val clash = WebhookText.assignTokens(Macro("m2", "y", triggers = listOf(Trig("webhook", mapOf("token" to a)))), null, setOf(a), gen)
    check("token.assign taken by another macro regenerates", clash.triggers[0].params["token"] != a, "")
    val dup = WebhookText.assignTokens(Macro("m3", "z", triggers = listOf(Trig("webhook", mapOf("token" to b)), Trig("webhook", mapOf("token" to b)))), null, emptySet(), gen)
    check("token.assign duplicate within macro", dup.triggers[0].params["token"] == b && dup.triggers[1].params["token"] != b, "${dup.triggers}")
    val same = WebhookText.assignTokens(stored, stored, emptySet(), gen)
    check("token.assign valid kept (same instance)", same === stored, "")
    val none = Macro("m4", "n", triggers = listOf(Trig("boot")))
    check("token.assign no webhook untouched", WebhookText.assignTokens(none, null, emptySet(), gen) === none, "")
}

private fun p2Geo(check: (String, Boolean, String) -> Unit) {
    check("geo.lat/lon ranges", GeoText.lat("51.5") == 51.5 && GeoText.lat("-90") == -90.0 && GeoText.lat("91") == null && GeoText.lat("x") == null &&
        GeoText.lon("-180") == -180.0 && GeoText.lon("180.1") == null && GeoText.lon("NaN") == null, "")
    check("geo.radius", GeoText.radius("99") == null && GeoText.radius("100") == 100 && GeoText.radius("100000") == 100000 &&
        GeoText.radius("100001") == null && GeoText.radius("150.4") == 150 && GeoText.radius("") == null && GeoText.radius("Infinity") == null, "")
    val paste = GeoText.point(mapOf("latitude" to "51.5007, -0.1246"))
    check("geo.point paste", paste == (51.5007 to -0.1246), "$paste")
    check("geo.point fields", GeoText.point(mapOf("latitude" to "51.5", "longitude" to "-0.1")) == (51.5 to -0.1), "")
    check("geo.point bad", GeoText.point(mapOf("latitude" to "51.5")) == null && GeoText.point(mapOf("latitude" to "95, 10")) == null, "")
    val k = GeoText.key(mapOf("latitude" to "51.5007", "longitude" to "-0.1246"))
    check("geo.key default radius 200", k == "51.50070,-0.12460,200", "$k")
    val fe = GeoText.fence(mapOf("latitude" to "1", "longitude" to "2", "radius" to "500", "event" to "exit"))
    check("geo.fence", fe != null && fe.radius == 500 && fe.event == "exit" && GeoText.fence(mapOf("latitude" to "1", "longitude" to "2"))!!.event == "enter", "")
    check("geo.error messages", GeoText.error(emptyMap()) == "Enter a latitude (or paste “lat, lon”)." &&
        GeoText.error(mapOf("latitude" to "51")) == "Enter a longitude." &&
        GeoText.error(mapOf("latitude" to "147", "longitude" to "1")) == "Latitude must be a number from -90 to 90." &&
        GeoText.error(mapOf("latitude" to "51", "longitude" to "200")) == "Longitude must be a number from -180 to 180." &&
        GeoText.error(mapOf("latitude" to "51", "longitude" to "1", "radius" to "50")) == "Radius must be 100–100000 m." &&
        GeoText.error(mapOf("latitude" to "51", "longitude" to "1")) == null, "${GeoText.error(mapOf("latitude" to "51"))}")
}

private fun p2Nfc(check: (String, Boolean, String) -> Unit) {
    check("nfc.hex", NfcText.hex(byteArrayOf(4, 0xA2.toByte(), 0x3B)) == "04A23B" && NfcText.hex(null) == "", NfcText.hex(byteArrayOf(4, 0xA2.toByte(), 0x3B)))
    check("nfc.norm", NfcText.norm("04:aa:bb cc") == "04AABBCC" && NfcText.norm(null) == "", "")
    check("nfc.text utf8", NfcText.text(byteArrayOf(2, 'e'.code.toByte(), 'n'.code.toByte(), 'H'.code.toByte(), 'i'.code.toByte())) == "Hi", "")
    val u16 = byteArrayOf(0x82.toByte(), 'e'.code.toByte(), 'n'.code.toByte()) + "Hé".toByteArray(Charsets.UTF_16)
    check("nfc.text utf16", NfcText.text(u16) == "Hé", "${NfcText.text(u16)}")
    check("nfc.text malformed", NfcText.text(byteArrayOf(9, 1)) == null && NfcText.text(ByteArray(0)) == null, "")
    check("nfc.isCard", NfcText.isCard("IsoDep,NfcA") && !NfcText.isCard("NfcA,MifareUltralight,Ndef") && !NfcText.isCard("IsoDep,NfcA,Ndef") &&
        !NfcText.isCard(null), "")
}

private fun p2Tracker(check: (String, Boolean, String) -> Unit) {
    val tr = ForegroundTracker()
    tr.prime("com.launcher")
    check("fg.switch", tr.onEvent(1, "com.gm") == listOf("app_closed" to "com.launcher", "app_opened" to "com.gm"), "")
    check("fg.same app / pause ignored", tr.onEvent(1, "com.gm").isEmpty() && tr.onEvent(2, "com.gm").isEmpty(), "")
    check("fg.systemui ignored", tr.onEvent(1, "com.android.systemui").isEmpty() && tr.current == "com.gm", "")
    check("fg.next", tr.onEvent(1, "com.maps") == listOf("app_closed" to "com.gm", "app_opened" to "com.maps"), "")
    check("fg.unprimed", ForegroundTracker().onEvent(1, "x.y") == listOf("app_opened" to "x.y"), "")
    check("hp.baseline silent", HeadphoneLogic.changes(null, mapOf("wired" to true)).isEmpty(), "")
    check("hp.bt plugged", HeadphoneLogic.changes(emptyMap(), mapOf("bluetooth" to true)) == listOf("bluetooth" to "plugged"), "")
    check("hp.wired unplugged only", HeadphoneLogic.changes(mapOf("wired" to true, "bluetooth" to true), mapOf("wired" to false, "bluetooth" to true)) ==
        listOf("wired" to "unplugged"), "")
}

private fun p2Calls(check: (String, Boolean, String) -> Unit) {
    check("call.ring", CallLogic.event(null, "RINGING") == "call_incoming" && CallLogic.event("IDLE", "RINGING") == "call_incoming", "")
    check("call.ring dup", CallLogic.event("RINGING", "RINGING") == null && CallLogic.event("RINGING", "OFFHOOK") == null, "")
    check("call.end", CallLogic.event("OFFHOOK", "IDLE") == "call_ended" && CallLogic.event("RINGING", "IDLE") == "call_ended", "")
    check("call.no-ops", CallLogic.event("IDLE", "IDLE") == null && CallLogic.event("IDLE", "OFFHOOK") == null && CallLogic.event(null, "IDLE") == null, "")
    check("call.missed", CallLogic.missed("RINGING", "IDLE") && !CallLogic.missed("OFFHOOK", "IDLE"), "")
    check("num.blank any", CallLogic.numberMatches("", "x") && CallLogic.numberMatches(null, null), "")
    check("num.digits", CallLogic.numberMatches("+1 (555) 123-4567", "5551234567") && CallLogic.numberMatches("555", "+15551234567") &&
        CallLogic.numberMatches("5551234567", "+1 555-123-4567"), "")
    check("num.digits mismatch", !CallLogic.numberMatches("1234", "5556789") && !CallLogic.numberMatches("555", "") && !CallLogic.numberMatches("555", "Google"), "")
    check("num.alpha sender", CallLogic.numberMatches("Google", "GOOGLE") && !CallLogic.numberMatches("Bank", "Google"), "")
}

private fun p2Match(check: (String, Boolean, String) -> Unit) {
    fun m(type: String, p: Map<String, String>, d: Map<String, String>, evType: String = type) = TriggerMatch.matches(Trig(type, p), evType, d)
    val gm = mapOf("app" to "com.google.android.gm", "title" to "Your code", "text" to "123456 is your code", "ongoing" to "false")
    check("match.notif app+text", m("notification_received", mapOf("app" to "com.google.android.gm", "text" to "CODE"), gm), "")
    check("match.notif text in body", m("notification_received", mapOf("text" to "123456"), gm), "")
    check("match.notif other app", !m("notification_received", mapOf("app" to "com.whatsapp"), gm), "")
    check("match.notif any", m("notification_received", emptyMap(), gm), "")
    check("match.notif text miss", !m("notification_received", mapOf("text" to "invoice"), gm), "")
    val ongoing = gm + ("ongoing" to "true")
    check("match.notif ongoing ignored by default", !m("notification_received", emptyMap(), ongoing) &&
        !m("notification_received", mapOf("ignore_ongoing" to "true"), ongoing), "")
    check("match.notif ongoing allowed", m("notification_received", mapOf("ignore_ongoing" to "false"), ongoing), "")
    check("match.app_opened", m("app_opened", mapOf("app" to "com.x"), mapOf("app" to "com.x")) && !m("app_opened", mapOf("app" to "com.x"), mapOf("app" to "com.y")), "")
    check("match.app blank never", !m("app_opened", emptyMap(), mapOf("app" to "com.x")) && !m("app_closed", mapOf("app" to " "), mapOf("app" to "com.x")), "")
    check("match.app type mismatch", !m("app_opened", mapOf("app" to "com.x"), mapOf("app" to "com.x"), "app_closed"), "")
    check("match.nfc", m("nfc_tag", emptyMap(), mapOf("tag_id" to "04AABB")) && m("nfc_tag", mapOf("tag_id" to "04:aa:bb"), mapOf("tag_id" to "04AABB")) &&
        !m("nfc_tag", mapOf("tag_id" to "04AABC"), mapOf("tag_id" to "04AABB")), "")
    check("match.nfc any tag ignores bank/transit cards", !m("nfc_tag", emptyMap(), mapOf("tag_id" to "08AB", "tech" to "IsoDep,NfcA")) &&
        m("nfc_tag", emptyMap(), mapOf("tag_id" to "04AB", "tech" to "NfcA,MifareUltralight,Ndef")) &&
        m("nfc_tag", mapOf("tag_id" to "08AB"), mapOf("tag_id" to "08AB", "tech" to "IsoDep,NfcA")), "")
    val car = mapOf("name" to "My Car Kit", "address" to "AA:BB:CC:DD:EE:FF")
    check("match.bt name/address/any", m("bluetooth_connected", mapOf("device" to "car"), car) &&
        m("bluetooth_disconnected", mapOf("device" to "aa:bb:cc:dd:ee:ff"), car) && m("bluetooth_connected", emptyMap(), car) &&
        !m("bluetooth_connected", mapOf("device" to "Pixel Buds"), car), "")
    val plug = mapOf("state" to "plugged", "kind" to "wired")
    check("match.headphones default plugged", m("headphones", emptyMap(), plug) && !m("headphones", emptyMap(), plug + ("state" to "unplugged")), "")
    check("match.headphones kind/any", !m("headphones", mapOf("kind" to "bluetooth"), plug) && m("headphones", mapOf("state" to "any", "kind" to "wired"), plug + ("state" to "unplugged")), "")
    val sms = mapOf("from" to "+15551234567", "text" to "Your OTP is 42")
    check("match.sms", m("sms_received", mapOf("from" to "555", "text" to "otp"), sms) && !m("sms_received", mapOf("text" to "invoice"), sms) &&
        !m("sms_received", mapOf("from" to "777"), sms), "")
    check("match.call", m("call_incoming", emptyMap(), mapOf("number" to "")) && !m("call_incoming", mapOf("number" to "555"), mapOf("number" to "")) &&
        m("call_ended", mapOf("number" to "5551234567"), mapOf("number" to "+1 555 123 4567", "missed" to "true")), "")
    check("match.targeted set", TriggerMatch.TARGETED.containsAll(listOf("webhook", "geofence", "widget", "interval", "time_of_day", "shortcut")), "${TriggerMatch.TARGETED}")
    check("match.webhook needs macro_id", m("webhook", mapOf("token" to "x"), mapOf("macro_id" to "m1", "a" to "1")) && !m("webhook", emptyMap(), mapOf("a" to "1")), "")
    val fp = mapOf("latitude" to "51.5007", "longitude" to "-0.1246", "radius" to "300", "event" to "enter")
    val key = GeoText.key(fp)!!
    check("match.geofence enter", m("geofence", fp, mapOf("macro_id" to "m", "event" to "enter", "fence" to key)), key)
    check("match.geofence wrong event/fence/macro", !m("geofence", fp, mapOf("macro_id" to "m", "event" to "exit", "fence" to key)) &&
        !m("geofence", fp, mapOf("macro_id" to "m", "event" to "enter", "fence" to "1.00000,2.00000,300")) &&
        !m("geofence", fp, mapOf("event" to "enter", "fence" to key)), "")
    check("match.geofence exit", m("geofence", fp + ("event" to "exit"), mapOf("macro_id" to "m", "event" to "exit", "fence" to key)), "")
    check("match.geofence invalid params never", !m("geofence", mapOf("latitude" to "x"), mapOf("macro_id" to "m", "event" to "enter", "fence" to "")), "")
}

private fun p2Needs(check: (String, Boolean, String) -> Unit) {
    check("need.labels", Need.values().all { NeedInfo.label(it).isNotBlank() && NeedInfo.why(it).isNotBlank() } &&
        NeedInfo.label(Need.NOTIF_ACCESS) == "Needs notification access", "")
    check("need.settings actions", NeedInfo.settingsAction(Need.USAGE_ACCESS) == "android.settings.USAGE_ACCESS_SETTINGS" &&
        NeedInfo.settingsAction(Need.NOTIF_ACCESS) == "android.settings.ACTION_NOTIFICATION_LISTENER_SETTINGS" &&
        NeedInfo.settingsAction(Need.NFC) == "android.settings.NFC_SETTINGS" && NeedInfo.settingsAction(Need.SMS) == null, "")
    check("need.runtime perms", NeedInfo.runtimePermissions(Need.BLUETOOTH, 30).isEmpty() &&
        NeedInfo.runtimePermissions(Need.BLUETOOTH, 31) == listOf("android.permission.BLUETOOTH_CONNECT") &&
        NeedInfo.runtimePermissions(Need.PHONE, 34).first() == "android.permission.READ_PHONE_STATE" &&
        NeedInfo.runtimePermissions(Need.BACKGROUND_LOCATION, 34) == listOf("android.permission.ACCESS_BACKGROUND_LOCATION"), "")
    check("need.new values present", listOf("NOTIF_ACCESS", "USAGE_ACCESS", "BLUETOOTH", "SMS", "PHONE", "BACKGROUND_LOCATION", "NFC", "WEBHOOK")
        .all { n -> Need.values().any { it.name == n } }, "")
}
