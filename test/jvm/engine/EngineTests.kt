package com.lulabs.fastmoor.enginetest

import com.lulabs.fastmoor.engine.AlarmArm
import com.lulabs.fastmoor.engine.BatteryLogic
import com.lulabs.fastmoor.engine.Compare
import com.lulabs.fastmoor.engine.CondLogic
import com.lulabs.fastmoor.engine.Cond
import com.lulabs.fastmoor.engine.Coverage
import com.lulabs.fastmoor.engine.Debouncer
import com.lulabs.fastmoor.engine.IntentText
import com.lulabs.fastmoor.engine.Kind
import com.lulabs.fastmoor.engine.Macro
import com.lulabs.fastmoor.engine.MacroCodec
import com.lulabs.fastmoor.engine.RateLimiter
import com.lulabs.fastmoor.engine.Registry
import com.lulabs.fastmoor.engine.ShellText
import com.lulabs.fastmoor.engine.Step
import com.lulabs.fastmoor.engine.TimeLogic
import com.lulabs.fastmoor.engine.Trig
import com.lulabs.fastmoor.engine.TriggerMatch
import com.lulabs.fastmoor.engine.Vars
import com.lulabs.fastmoor.util.Json
import java.time.ZoneId
import java.time.ZonedDateTime

private var fails = 0
private var passes = 0
private fun check(name: String, ok: Boolean, detail: String = "") {
    if (ok) passes++ else fails++
    println("${if (ok) "PASS" else "FAIL"} $name${if (detail.isEmpty()) "" else " - $detail"}")
}

private val ZONE: ZoneId = ZoneId.of("America/New_York")
private fun ms(y: Int, mo: Int, d: Int, h: Int, mi: Int, z: ZoneId = ZONE) = ZonedDateTime.of(y, mo, d, h, mi, 0, 0, z).toInstant().toEpochMilli()

private fun coverage() {
    for (k in Kind.values()) {
        val reg = Registry.all.filter { it.kind == k && it.phase <= 1 }.map { it.id }.toSet()
        val cov = when (k) { Kind.TRIGGER -> Coverage.TRIGGERS; Kind.CONSTRAINT -> Coverage.CONSTRAINTS; Kind.ACTION -> Coverage.ACTIONS }
        check("coverage.$k == registry phase-1", reg == cov, "missing=${reg - cov} extra=${cov - reg}")
    }
    check("coverage.runner ⊂ actions", Coverage.ACTIONS.containsAll(Coverage.RUNNER_ACTIONS))
    check("coverage.adb ⊂ actions", Coverage.ACTIONS.containsAll(Coverage.ADB_ACTIONS))
    check("coverage.service ⊂ triggers", Coverage.TRIGGERS.containsAll(Coverage.SERVICE_TRIGGERS))
    val adbNeed = Registry.actions.filter { com.lulabs.fastmoor.engine.Need.ADB in it.needs }.map { it.id }.toSet()
    check("coverage.adb == registry Need.ADB", adbNeed == Coverage.ADB_ACTIONS, "reg=$adbNeed")
}

private fun json() {
    val v = linkedMapOf<String, Any?>("a" to "x \"q\" \\ \n\t é 中", "n" to 3, "b" to true, "z" to null, "l" to listOf(1, "two", listOf<Any?>()), "m" to mapOf("k" to "v"))
    val back = Json.parse(Json.stringify(v)) as Map<*, *>
    check("json.string escapes", back["a"] == v["a"], back["a"].toString())
    check("json.number", (back["n"] as Number).toInt() == 3)
    check("json.bool/null", back["b"] == true && back.containsKey("z") && back["z"] == null)
    check("json.nested list", (back["l"] as List<*>).size == 3 && ((back["l"] as List<*>)[2] as List<*>).isEmpty())
    check("json.indent parse", Json.parse(Json.stringify(v, 2)) == back)
}

private fun codec() {
    val nested = Step("if", conds = listOf(Cond("charging"), Cond("battery_level", mapOf("op" to "lt", "level" to "30"), negate = true)), condMode = "any",
        then = listOf(Step("toast", mapOf("text" to "hi \${battery}")),
            Step("if", conds = listOf(Cond("screen_on")), then = listOf(Step("vibrate", mapOf("ms" to "50"))), otherwise = listOf(Step("log", mapOf("text" to "deep"))))),
        otherwise = listOf(Step("wait", mapOf("seconds" to "2"), enabled = false)))
    val m = Macro("m1", "Test \"macro\"", enabled = false,
        triggers = listOf(Trig("time_of_day", mapOf("time" to "07:30", "days" to "12345")), Trig("agent", mapOf("name" to "x"))),
        conds = listOf(Cond("time_between", mapOf("from" to "22:00", "to" to "07:00"))), condMode = "any",
        steps = listOf(nested, Step("set_var", mapOf("name" to "n", "op" to "add", "value" to "1"))), createdAt = 1234567890123L)
    val b = MacroCodec.builtinKeepAdbWifi(42L)
    val vars = mapOf("n" to "5", "s" to "a b")
    val d = MacroCodec.decodeAll(MacroCodec.encodeAll(listOf(m, b), vars))
    check("codec.macros round trip", d.macros == listOf(m, b), d.macros.toString().take(200))
    check("codec.vars round trip", d.vars == vars)
    check("codec.nested if/else", d.macros[0].steps[0].then[1].otherwise[0].params["text"] == "deep")
    check("codec.disabled step", !d.macros[0].steps[0].otherwise[0].enabled)
    check("codec.negate", d.macros[0].steps[0].conds[1].negate)
    check("codec.createdAt long", d.macros[0].createdAt == 1234567890123L)
    check("codec.builtin", d.macros[1].builtin == Macro.BUILTIN_KEEP_ADB_WIFI && d.macros[1].enabled)
    val single = MacroCodec.macroFromMap(Json.parse(Json.stringify(MacroCodec.macroToMap(m))) as Map<*, *>)
    check("codec.single macro (IMPORT_MACRO format)", single == m)
    check("codec.builtin triggers", b.triggers.map { it.type } == listOf("boot", "network_changed", "adb_wifi_off", "interval"))
}

private fun vars() {
    val look = mapOf("a" to "1", "name" to "Sam", "money" to "\$5 \\x", "nest" to "\${a}")
    val f: (String) -> String? = { look[it] }
    check("vars.basic", Vars.substitute("hi \${name}!", f) == "hi Sam!")
    check("vars.multi adjacent", Vars.substitute("\${a}\${a}-\${name}", f) == "11-Sam")
    check("vars.unknown untouched", Vars.substitute("echo \${PATH} \${a}", f) == "echo \${PATH} 1")
    check("vars.special chars in value", Vars.substitute("[\${money}]", f) == "[\$5 \\x]")
    check("vars.single pass", Vars.substitute("\${nest}", f) == "\${a}")
    check("vars.no vars fast path", Vars.substitute("plain \$ text {x}", f) == "plain \$ text {x}")
    check("vars.substituteAll", Vars.substituteAll(mapOf("k" to "\${a}", "j" to "x"), f) == mapOf("k" to "1", "j" to "x"))
    // 0.2.1: a failed step's save_to gets a value so a later ${name} never prints literally.
    check("vars.failedSave empty", Vars.failedSaveValue("read_screen") == "" && Vars.failedSaveValue("shell") == "" && Vars.failedSaveValue("http") == "")
    check("vars.failedSave wait_for_text false", Vars.failedSaveValue("wait_for_text") == "false")
    check("vars.failedSave then substitutes", Vars.substitute("got [\${scr}]") { n -> if (n == "scr") Vars.failedSaveValue("read_screen") else null } == "got []")
    check("vars.names", Vars.names("\${a} \${b.c} \${bad name}") == listOf("a", "b.c"))
    check("vars.validName", Vars.validName("my_var-1") && !Vars.validName("a b") && !Vars.validName(""))
    check("vars.apply set", Vars.apply("x", "set", "y") == "y")
    check("vars.apply append", Vars.apply("ab", "append", "c") == "abc" && Vars.apply(null, "append", "c") == "c")
    check("vars.apply add int", Vars.apply("5", "add", "2") == "7")
    check("vars.apply add from empty", Vars.apply(null, "add", "3") == "3" && Vars.apply("", "add", "-1") == "-1")
    check("vars.apply add decimal", Vars.apply("1.5", "add", "1") == "2.5")
    check("vars.apply add non-number", Vars.apply("abc", "add", "1") == null && Vars.apply("1", "add", "x") == null)
}

private fun time() {
    check("time.parseHm", TimeLogic.parseHm("07:05") == 425 && TimeLogic.parseHm("23:59") == 1439 && TimeLogic.parseHm(" 0:00 ") == 0)
    check("time.parseHm bad", TimeLogic.parseHm("24:00") == null && TimeLogic.parseHm("7") == null && TimeLogic.parseHm("aa:bb") == null && TimeLogic.parseHm(null) == null)
    val n = 22 * 60; val s = 7 * 60
    check("time.window span midnight 23:00", TimeLogic.inWindow(23 * 60, n, s))
    check("time.window span midnight 06:59", TimeLogic.inWindow(6 * 60 + 59, n, s))
    check("time.window span midnight 07:00 excluded", !TimeLogic.inWindow(7 * 60, n, s))
    check("time.window span midnight noon", !TimeLogic.inWindow(12 * 60, n, s))
    check("time.window normal", TimeLogic.inWindow(9 * 60, 8 * 60, 17 * 60) && !TimeLogic.inWindow(17 * 60, 8 * 60, 17 * 60) && TimeLogic.inWindow(8 * 60, 8 * 60, 17 * 60))
    check("time.window equal = all day", TimeLogic.inWindow(3, 600, 600))
    check("days.match", TimeLogic.dayMatches("12345", 1) && TimeLogic.dayMatches("12345", 5) && !TimeLogic.dayMatches("12345", 6))
    check("days.null = every day / empty = never", TimeLogic.dayMatches(null, 7) && !TimeLogic.dayMatches("", 3))
    val sat = ms(2026, 10, 31, 10, 0) // Saturday Oct 31, 2026 10:00 EDT
    check("time.isoDay saturday", TimeLogic.isoDay(sat, ZONE) == 6, "${TimeLogic.isoDay(sat, ZONE)}")
    check("time.minuteOfDay/hhmm/date", TimeLogic.minuteOfDay(sat, ZONE) == 600 && TimeLogic.hhmm(sat, ZONE) == "10:00" && TimeLogic.date(sat, ZONE) == "2026-10-31")
    // ${time} must stay ASCII when the phone language uses other digits (Java and Android format %d with the locale's digits).
    val savedLocale = java.util.Locale.getDefault()
    try {
        for (tag in listOf("fa-IR-u-nu-arabext", "ar-EG-u-nu-arab", "hi-IN-u-nu-deva")) {
            java.util.Locale.setDefault(java.util.Locale.forLanguageTag(tag))
            val got = TimeLogic.hhmm(sat, ZONE)
            check("time.hhmm ascii digits in $tag", got == "10:00", got)
        }
    } finally { java.util.Locale.setDefault(savedLocale) }
    check("next.same day later", TimeLogic.nextOccurrence(sat, ZONE, 11 * 60, null) == ms(2026, 10, 31, 11, 0))
    check("next.now exactly → tomorrow", TimeLogic.nextOccurrence(sat, ZONE, 10 * 60, null) == ms(2026, 11, 1, 10, 0))
    check("next.weekdays from saturday → monday", TimeLogic.nextOccurrence(sat, ZONE, 8 * 60, "12345") == ms(2026, 11, 2, 8, 0))
    check("next.same weekday next week", TimeLogic.nextOccurrence(sat, ZONE, 9 * 60, "6") == ms(2026, 11, 7, 9, 0))
    check("next.no days → null", TimeLogic.nextOccurrence(sat, ZONE, 9 * 60, "") == null)
    val beforeGap = ms(2027, 3, 13, 12, 0)
    val gap = TimeLogic.nextOccurrence(beforeGap, ZONE, 2 * 60 + 30, null)
    check("next.DST gap shifts forward", gap == ZonedDateTime.of(2027, 3, 14, 3, 30, 0, 0, ZONE).toInstant().toEpochMilli(), "$gap")
    check("next.after DST end keeps wall time", TimeLogic.nextOccurrence(sat, ZONE, 12 * 60, "1") == ms(2026, 11, 2, 12, 0))
}

private fun battery() {
    check("batt.below crossing", BatteryLogic.crossed(21, 19, "below", 20) && BatteryLogic.crossed(20, 19, "below", 20))
    check("batt.below no crossing", !BatteryLogic.crossed(19, 18, "below", 20) && !BatteryLogic.crossed(25, 21, "below", 20))
    check("batt.above crossing", BatteryLogic.crossed(80, 81, "above", 80) && BatteryLogic.crossed(79, 85, "above", 80))
    check("batt.above no crossing", !BatteryLogic.crossed(81, 82, "above", 80) && !BatteryLogic.crossed(85, 79, "above", 80))
    check("batt.no prev / unchanged", !BatteryLogic.crossed(null, 10, "below", 20) && !BatteryLogic.crossed(10, 10, "below", 20))
}

private fun compare() {
    check("cmp.eq numeric", Compare.compare("5", "eq", "5.0") && Compare.compare(" 7 ", "eq", "7"))
    check("cmp.eq string", Compare.compare("on", "eq", "on") && !Compare.compare("on", "eq", "On"))
    check("cmp.ne", Compare.compare("a", "ne", "b") && !Compare.compare("1", "ne", "1.00"))
    check("cmp.contains ignores case", Compare.compare("Hello World", "contains", "world") && !Compare.compare("abc", "contains", "x"))
    check("cmp.gt/lt numeric", Compare.compare("10", "gt", "9") && Compare.compare("-1", "lt", "0") && !Compare.compare("9", "gt", "10"))
    check("cmp.gt/lt string fallback", Compare.compare("b", "gt", "a") && Compare.compare("10x", "lt", "9x"))
    check("cmp.empty", Compare.compare(null, "eq", "") && !Compare.compare("", "gt", "0"))
    check("cmp.unknown op false", !Compare.compare("a", "zz", "a"))
    check("cmp.num rejects words", Compare.num("Infinity") == null && Compare.num("NaN") == null && Compare.num("1e3") == 1000.0)
    check("cond.all/any/empty", CondLogic.eval(listOf(true, false), "any") { it } && !CondLogic.eval(listOf(true, false), "all") { it } &&
        CondLogic.eval(emptyList<Boolean>(), "all") { it } && CondLogic.eval(emptyList<Boolean>(), "any") { it })
}

private fun triggers() {
    val any = Trig("wifi_connected")
    val home = Trig("wifi_connected", mapOf("ssid" to "Home Net"))
    check("trig.wifi any", TriggerMatch.matches(any, "wifi_connected", emptyMap()))
    check("trig.wifi named match (quotes, case)", TriggerMatch.matches(home, "wifi_connected", mapOf("ssid" to "\"home net\"")))
    check("trig.wifi named, ssid unreadable", !TriggerMatch.matches(home, "wifi_connected", mapOf("ssid" to "<unknown ssid>")) && !TriggerMatch.matches(home, "wifi_connected", emptyMap()))
    check("trig.wifi named other", !TriggerMatch.matches(home, "wifi_connected", mapOf("ssid" to "Cafe")))
    check("trig.wifi type mismatch", !TriggerMatch.matches(home, "wifi_disconnected", mapOf("ssid" to "Home Net")))
    check("trig.needsSsid", TriggerMatch.needsSsid(home) && !TriggerMatch.needsSsid(any) && !TriggerMatch.needsSsid(Trig("wifi_disconnected", mapOf("ssid" to " "))))
    val wifiNet = Trig("network_changed", mapOf("transport" to "wifi"))
    check("trig.net wifi", TriggerMatch.matches(wifiNet, "network_changed", mapOf("transport" to "wifi", "vpn" to "true")))
    check("trig.net wifi vs cellular", !TriggerMatch.matches(wifiNet, "network_changed", mapOf("transport" to "cellular")))
    check("trig.net any/none/vpn", TriggerMatch.matches(Trig("network_changed"), "network_changed", mapOf("transport" to "none")) &&
        TriggerMatch.matches(Trig("network_changed", mapOf("transport" to "none")), "network_changed", mapOf("transport" to "none")) &&
        TriggerMatch.matches(Trig("network_changed", mapOf("transport" to "vpn")), "network_changed", mapOf("transport" to "wifi", "vpn" to "true")) &&
        !TriggerMatch.matches(Trig("network_changed", mapOf("transport" to "vpn")), "network_changed", mapOf("transport" to "wifi", "vpn" to "false")))
    val set = Trig("setting_changed", mapOf("ns" to "global", "key" to "adb_wifi_enabled", "value" to "0"))
    check("trig.setting value match", TriggerMatch.matches(set, "setting_changed", mapOf("ns" to "global", "key" to "adb_wifi_enabled", "value" to "0")))
    check("trig.setting value mismatch", !TriggerMatch.matches(set, "setting_changed", mapOf("ns" to "global", "key" to "adb_wifi_enabled", "value" to "1")))
    check("trig.setting ns mismatch", !TriggerMatch.matches(set, "setting_changed", mapOf("ns" to "secure", "key" to "adb_wifi_enabled", "value" to "0")))
    check("trig.setting any value", TriggerMatch.matches(Trig("setting_changed", mapOf("key" to "k")), "setting_changed", mapOf("ns" to "global", "key" to "k", "value" to "z")))
    val bl = Trig("battery_level", mapOf("op" to "below", "level" to "20"))
    check("trig.battery crossing", TriggerMatch.matches(bl, "battery_level", mapOf("prev" to "20", "level" to "19")) && !TriggerMatch.matches(bl, "battery_level", mapOf("prev" to "19", "level" to "18")))
    check("trig.agent", TriggerMatch.matches(Trig("agent", mapOf("name" to "Lights-On")), "agent", mapOf("name" to " lights-on ")) &&
        !TriggerMatch.matches(Trig("agent", mapOf("name" to "")), "agent", mapOf("name" to "")))
    check("trig.targeted", TriggerMatch.matches(Trig("interval"), "interval", mapOf("macro_id" to "m1")) && !TriggerMatch.matches(Trig("interval"), "interval", emptyMap()))
    check("trig.simple", TriggerMatch.matches(Trig("boot"), "boot", emptyMap()) && !TriggerMatch.matches(Trig("boot"), "screen_on", emptyMap()))
    check("trig.eventKey ignores source", TriggerMatch.eventKey("adb_wifi_off", mapOf("source" to "job")) == TriggerMatch.eventKey("adb_wifi_off", mapOf("source" to "observer")))
    check("trig.eventKey order-free", TriggerMatch.eventKey("t", mapOf("a" to "1", "b" to "2")) == TriggerMatch.eventKey("t", linkedMapOf("b" to "2", "a" to "1")))
}

private fun shell() {
    check("shell.quote", ShellText.quote("it's") == "'it'\\''s'")
    check("shell.inputText", ShellText.inputText("hi there; rm") == "'hi%sthere;%srm'")
    check("shell.keyName", ShellText.keyName("home") == "HOME" && ShellText.keyName("KEYCODE_VOLUME_UP") == "VOLUME_UP" && ShellText.keyName("a b") == null)
    check("shell.validPackage", ShellText.validPackage("com.android.chrome") && !ShellText.validPackage("chrome") && !ShellText.validPackage("a.b;rm"))
    check("shell.target", ShellText.target("on", true) && !ShellText.target("off", true) && !ShellText.target("toggle", true) && ShellText.target("toggle", false) && ShellText.target(null, false))
    check("shell.scale", ShellText.scale(50, 255) == 128 && ShellText.scale(0, 15) == 0 && ShellText.scale(100, 15) == 15 && ShellText.scale(150, 10) == 10 && ShellText.scale(0, 7, 1) == 1)
}

private fun limits() {
    val r = RateLimiter(30, 600_000L)
    var allowed = 0
    for (i in 0 until 35) if (r.allow("m", 1000L + i)) { r.record("m", 1000L + i); allowed++ }
    check("rate.30 per window", allowed == 30, "$allowed")
    check("rate.other key free", r.allow("other", 2000L))
    check("rate.after window", r.allow("m", 1000L + 600_000L + 1))
    val d = Debouncer(1500L)
    check("debounce.first passes", !d.drop("k", 10_000L))
    check("debounce.within 1.5s dropped", d.drop("k", 11_000L))
    check("debounce.after window passes", !d.drop("k", 12_600L))
    check("debounce.keys independent", !d.drop("k2", 12_600L))
}

fun intents() {
    val ex = IntentText.parseExtras("name=Sam Rivera\ncount:int=5\n# comment\nflag:bool=TRUE\nbad:int=x\nnokey\nbig:long=9000000000\nf:float=1.5")
    check("intent.extras count (bad/blank skipped)", ex.size == 5, ex.joinToString { it.key })
    check("intent.extras string keeps spaces", ex[0].value == "Sam Rivera")
    check("intent.extras typed", ex[1].type == "int" && ex[2].type == "bool" && ex[2].value == "true" && ex[3].type == "long")
    val a = IntentText.amArgs("com.x.ACTION", "https://a.b/c?d=1", "com.x", ".Recv", ex.take(2))
    check("intent.amArgs", a == "-a 'com.x.ACTION' -d 'https://a.b/c?d=1' -n 'com.x/com.x.Recv' --es 'name' 'Sam Rivera' --ei 'count' '5'", a)
    check("intent.amArgs pkg only", IntentText.amArgs(null, null, "com.y", "", emptyList()) == "-p 'com.y'")
    check("intent.amArgs quotes", IntentText.amArgs("it's", null, null, null, emptyList()) == "-a 'it'\\''s'")
    check("url.valid https", IntentText.validUrl("https://example.com/x"))
    check("url.valid custom scheme", IntentText.validUrl("geo:51.5,-0.1"))
    check("url.invalid spaces/none", !IntentText.validUrl("not a url") && !IntentText.validUrl("") && !IntentText.validUrl(null))
    check("setting.key valid", IntentText.validSettingKey("adb_wifi_enabled") && !IntentText.validSettingKey("a b") && !IntentText.validSettingKey("x;rm"))
    // APP BUG 5: an unchanged alarm already armed by this process is not re-armed on save (no sliding of a due fire).
    check("alarm.arm unchanged save skips", !AlarmArm.needed(false, 1000L, "interval|minutes=1|exact=true", 1000L, "interval|minutes=1|exact=true"))
    check("alarm.arm first sync in process arms", AlarmArm.needed(false, null, null, 1000L, "s"))
    check("alarm.arm after fire always arms", AlarmArm.needed(true, 1000L, "s", 1000L, "s"))
    check("alarm.arm new time arms", AlarmArm.needed(false, 1000L, "s", 61_000L, "s"))
    check("alarm.arm changed trigger or exact grant arms", AlarmArm.needed(false, 1000L, "s|exact=false", 1000L, "s|exact=true"))
}

fun main(args: Array<String>) {
    coverage(); json(); codec(); vars(); time(); battery(); compare(); triggers(); shell(); limits(); intents()
    runP2TriggerTests { n, ok, d -> check(n, ok, d) } // phase 2 triggers lane (P2TriggerTests.kt)
    runP2ActionTests { n, ok, d -> check(n, ok, d) } // phase 2 actions lane (P2ActionTests.kt)
    println("ENGINE TESTS: $passes passed, $fails failed")
    if (fails > 0) System.exit(1)
}
