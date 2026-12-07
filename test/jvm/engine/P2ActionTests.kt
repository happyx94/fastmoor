package com.lulabs.fastmoor.enginetest

import com.lulabs.fastmoor.engine.A11ySetting
import com.lulabs.fastmoor.engine.Coverage
import com.lulabs.fastmoor.engine.Kind
import com.lulabs.fastmoor.engine.Need
import com.lulabs.fastmoor.engine.Registry
import com.lulabs.fastmoor.engine.ScreenMatch
import com.lulabs.fastmoor.engine.ScreenText
import com.lulabs.fastmoor.engine.SpeechText
import com.lulabs.fastmoor.engine.TileSlots
import com.lulabs.fastmoor.engine.Trig
import com.lulabs.fastmoor.engine.TriggerMatch

/*
 * Phase-2 ACTIONS lane tests (speak, Quick Settings tiles, widgets, accessibility screen actions).
 * Called from EngineTests.kt main via runP2ActionTests { n, ok, d -> check(n, ok, d) }.
 */
fun runP2ActionTests(check: (String, Boolean, String) -> Unit) {
    // ---- coverage / registry ----
    val p2Actions = Registry.actions.filter { it.phase == 2 }.map { it.id }.toSet()
    check("p2a.coverage actions == registry phase-2 actions", p2Actions == Coverage.ACTIONS_P2, "missing=${p2Actions - Coverage.ACTIONS_P2} extra=${Coverage.ACTIONS_P2 - p2Actions}")
    val p2Trig = Registry.triggers.filter { it.phase == 2 }.map { it.id }.toSet()
    check("p2a.coverage triggers == registry phase-2 triggers", p2Trig == Coverage.TRIGGERS_P2, "missing=${p2Trig - Coverage.TRIGGERS_P2} extra=${Coverage.TRIGGERS_P2 - p2Trig}")
    val p2Cons = Registry.constraints.filter { it.phase == 2 }.map { it.id }.toSet()
    check("p2a.coverage constraints == registry phase-2", p2Cons == Coverage.CONSTRAINTS_P2, "$p2Cons")
    check("p2a.coverage UI triggers", Coverage.TRIGGERS_P2_UI == setOf("qs_tile", "widget"), "${Coverage.TRIGGERS_P2_UI}")
    check("p2a.coverage no phase-1 overlap", Coverage.ACTIONS_P2.none { it in Coverage.ACTIONS } && Coverage.TRIGGERS_P2_UI.none { it in Coverage.TRIGGERS }, "")
    val a11yNeed = Registry.actions.filter { Need.ACCESSIBILITY in it.needs }.map { it.id }.toSet()
    check("p2a.coverage Need.ACCESSIBILITY == accessibility actions", a11yNeed == Coverage.ACCESSIBILITY_ACTIONS, "$a11yNeed")
    check("p2a.registry ids unique", Registry.all.groupBy { it.kind to it.id }.none { it.value.size > 1 },
        "${Registry.all.groupBy { it.kind to it.id }.filter { it.value.size > 1 }.keys}")
    val mine = Registry.all.filter { it.id in Coverage.ACTIONS_P2 || it.id in Coverage.TRIGGERS_P2_UI }
    val bad = mine.filter { s ->
        val d = Registry.summary(s.kind, s.id, Registry.defaults(s))
        val e = Registry.summary(s.kind, s.id, emptyMap())
        s.title.isBlank() || s.description.isBlank() || s.category.isBlank() || d.isBlank() || e.isBlank() || d.contains("null")
    }.map { it.id }
    check("p2a.registry titles + summaries", bad.isEmpty(), "$bad")
    check("p2a.registry speak summary", Registry.summary(Kind.ACTION, "speak", mapOf("text" to "Hello there\nsecond")) == "Say “Hello there”",
        Registry.summary(Kind.ACTION, "speak", mapOf("text" to "Hello there\nsecond")))
    check("p2a.registry qs_tile summary", Registry.summary(Kind.TRIGGER, "qs_tile", mapOf("slot" to "2")).contains("Fastmoor 2") &&
        Registry.summary(Kind.TRIGGER, "qs_tile", mapOf("slot" to "9")).contains("Fastmoor 1"), "")
    check("p2a.registry wait_for_text seconds bounds", Registry.find(Kind.ACTION, "wait_for_text")?.params?.firstOrNull { it.key == "seconds" }?.let { it.min == 1 && it.max == 300 } == true, "")

    // ---- triggers: qs_tile + widget ----
    val t1 = Trig("qs_tile", mapOf("slot" to "1"))
    val t2 = Trig("qs_tile", mapOf("slot" to "2", "run_locked" to "true"))
    val tBlank = Trig("qs_tile", emptyMap())
    check("p2a.qs_tile slot match", TriggerMatch.matches(t1, "qs_tile", mapOf("slot" to "1")) && !TriggerMatch.matches(t1, "qs_tile", mapOf("slot" to "2")), "")
    check("p2a.qs_tile blank slot = 1", TriggerMatch.matches(tBlank, "qs_tile", mapOf("slot" to "1")) && !TriggerMatch.matches(tBlank, "qs_tile", mapOf("slot" to "3")), "")
    check("p2a.qs_tile locked needs run_locked", !TriggerMatch.matches(t1, "qs_tile", mapOf("slot" to "1", "locked" to "true")) &&
        TriggerMatch.matches(t2, "qs_tile", mapOf("slot" to "2", "locked" to "true")), "")
    check("p2a.qs_tile no slot in event", !TriggerMatch.matches(t1, "qs_tile", emptyMap()), "")
    check("p2a.widget targeted", "widget" in TriggerMatch.TARGETED && TriggerMatch.matches(Trig("widget"), "widget", mapOf("macro_id" to "m1")) &&
        !TriggerMatch.matches(Trig("widget"), "widget", emptyMap()), "")
    check("p2a.tileslots parse", TileSlots.parse("2") == 2 && TileSlots.parse(" 3 ") == 3 && TileSlots.parse("4") == 1 && TileSlots.parse(null) == 1 && TileSlots.parse("x") == 1, "")
    check("p2a.tileslots label", TileSlots.label(2, emptyList()) == "Fastmoor 2" && TileSlots.label(1, listOf(" Lights ")) == "Lights" &&
        TileSlots.label(1, listOf("A", "B", "C")) == "A +2" && TileSlots.label(3, listOf("  ")) == "Fastmoor 3", TileSlots.label(1, listOf("A", "B", "C")))

    // ---- screen matching ----
    check("p2a.screen contains ci", ScreenMatch.matches("Turn ON Wi-Fi", "on wi-fi", "contains"), "")
    check("p2a.screen exact", ScreenMatch.matches("  OK ", "ok", "exact") && !ScreenMatch.matches("OK, got it", "ok", "exact"), "")
    check("p2a.screen nbsp/whitespace", ScreenMatch.matches("Save\u00A0 \n changes", "save changes", "exact"), "")
    check("p2a.screen blank never matches", !ScreenMatch.matches("anything", "  ", "contains") && !ScreenMatch.matches(null, "x", "contains") && !ScreenMatch.matches("", "x", "exact"), "")
    check("p2a.screen default mode contains", ScreenMatch.matches("Allow all the time", "all the", null), "")
    // tap_text ranking (0.2 review P1): exact > whole word > contains; "Allow" must not pick "Don't allow".
    check("p2a.rank levels", ScreenMatch.rank("Allow", "allow", "contains") == 3 && ScreenMatch.rank("Don't allow", "Allow", "contains") == 2 &&
        ScreenMatch.rank("Uninstall", "Install", "contains") == 1 && ScreenMatch.rank("Uninstall", "Install", "word") == 0 &&
        ScreenMatch.rank("Don't allow", "Allow", "exact") == 0 && ScreenMatch.rank("Book", "OK", "word") == 0, "")
    val cands = listOf(ScreenMatch.Cand(ScreenMatch.rank("Don't allow", "Allow", "contains"), true, 0),
        ScreenMatch.Cand(ScreenMatch.rank("Allow", "Allow", "contains"), true, 1))
    check("p2a.best exact beats earlier partial", ScreenMatch.best(cands) == 1, "${ScreenMatch.best(cands)}")
    check("p2a.best tappable beats untappable same rank", ScreenMatch.best(listOf(ScreenMatch.Cand(3, false, 0), ScreenMatch.Cand(3, true, 1))) == 1, "")
    check("p2a.best first on screen breaks ties; none = -1", ScreenMatch.best(listOf(ScreenMatch.Cand(2, true, 0), ScreenMatch.Cand(2, true, 1))) == 0 &&
        ScreenMatch.best(listOf(ScreenMatch.Cand(0, true, 0))) == -1 && ScreenMatch.best(emptyList()) == -1, "")
    check("p2a.word mode cjk not inside longer word", ScreenMatch.rank("不確定", "確定", "word") == 0 && ScreenMatch.rank("確定", "確定", "word") == 3, "")

    // ---- screen text cap ----
    val joined = ScreenText.join(listOf("Title", "Title", " ", null, "Body  text", "Title"))
    check("p2a.screentext dedupe consecutive + skip blanks", joined == "Title\nBody text\nTitle", joined)
    val big = ScreenText.join((1..2000).map { "line number $it" })
    check("p2a.screentext cap 4 KB", big.length <= ScreenText.MAX_CHARS && big.length > ScreenText.MAX_CHARS - 200 && !big.endsWith("\n"), "${big.length}")
    val one = ScreenText.join(listOf("x".repeat(5000)))
    check("p2a.screentext cap single long line", one.length == ScreenText.MAX_CHARS, "${one.length}")
    // 0.2.1: enabled-but-unbound accessibility gets its own message (not "off"), short enough for the Log's 120-char cap.
    check("p2a.a11y msg off", A11ySetting.unavailableMsg(false) == A11ySetting.OFF_MSG, A11ySetting.unavailableMsg(false))
    val nr = A11ySetting.unavailableMsg(true)
    check("p2a.a11y msg enabled-not-running", nr != A11ySetting.OFF_MSG && nr.contains("not running") && !nr.contains("is off") && nr.length <= 120, "${nr.length}: $nr")

    // ---- accessibility setting list ----
    val me = "com.lulabs.fastmoor/com.lulabs.fastmoor.FastmoorAccessibilityService"
    check("p2a.a11y add to empty", A11ySetting.withService(null, me) == me && A11ySetting.withService("", me) == me && A11ySetting.withService("null", me) == me, "")
    check("p2a.a11y keep existing", A11ySetting.withService("com.x/.Svc:com.y/com.y.S", me) == "com.x/.Svc:com.y/com.y.S:$me", A11ySetting.withService("com.x/.Svc:com.y/com.y.S", me))
    check("p2a.a11y no duplicate (short form)", A11ySetting.withService("com.lulabs.fastmoor/.FastmoorAccessibilityService", me) == "com.lulabs.fastmoor/.FastmoorAccessibilityService", "")
    check("p2a.a11y contains", A11ySetting.contains("com.x/.S:com.lulabs.fastmoor/.FastmoorAccessibilityService", me) && !A11ySetting.contains("com.x/.S", me), "")
    check("p2a.a11y without", A11ySetting.without("com.x/.S:$me", me) == "com.x/.S" && A11ySetting.without(me, me) == "", "")

    // ---- speech ----
    check("p2a.speech blank", SpeechText.chunks("  ", 100).isEmpty() && SpeechText.chunks(null, 100).isEmpty(), "")
    check("p2a.speech short single", SpeechText.chunks("Hello.", 100) == listOf("Hello."), "")
    val long = (1..60).joinToString(" ") { "Sentence $it is here." }
    val ch = SpeechText.chunks(long, 200)
    check("p2a.speech chunks ≤ max, nothing lost", ch.all { it.length <= 200 } && ch.joinToString(" ").replace(Regex("\\s+"), " ") == long, "${ch.size} ${ch.map { it.length }}")
    check("p2a.speech chunks end at sentences", ch.dropLast(1).all { it.endsWith(".") }, ch.firstOrNull() ?: "")
    val noSpace = SpeechText.chunks("x".repeat(450), 200)
    check("p2a.speech hard cut", noSpace.map { it.length } == listOf(200, 200, 50), "${noSpace.map { it.length }}")
    check("p2a.speech waitMs bounds", SpeechText.waitMs(1) == 15_000L && SpeechText.waitMs(1_000_000) == 600_000L && SpeechText.waitMs(500) == 60_000L, "")
    check("p2a.speech language tags", SpeechText.validTag("en") && SpeechText.validTag("en-US") && SpeechText.validTag("zh-Hant-TW") && SpeechText.validTag("") &&
        SpeechText.validTag(null) && !SpeechText.validTag("english please") && !SpeechText.validTag("e"), "")
}
