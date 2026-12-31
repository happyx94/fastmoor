package com.lulabs.fastmoor.engine

import java.time.Instant
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.Locale

/*
 * Pure (android-free) engine logic: variable substitution, time windows and day matching, battery crossing,
 * comparisons, trigger matching, shell quoting, rate limiting and debouncing.
 * JVM-tested by test/jvm/engine/EngineTests.kt (tools/engine_test.sh). Keep android.* out of this file.
 */

object Vars {
    private val RX = Regex("""\$\{([A-Za-z0-9_.\-]+)\}""")

    /** Replace `${name}` with lookup(name). Unknown names are left untouched so shell `${VAR}` still works. Single pass. */
    fun substitute(text: String, lookup: (String) -> String?): String {
        if (!text.contains("\${")) return text
        return RX.replace(text) { m -> lookup(m.groupValues[1]) ?: m.value }
    }

    fun substituteAll(params: Map<String, String>, lookup: (String) -> String?): Map<String, String> =
        params.mapValues { substitute(it.value, lookup) }

    fun names(text: String): List<String> = RX.findAll(text).map { it.groupValues[1] }.toList()

    fun validName(n: String): Boolean = n.isNotBlank() && n.all { it.isLetterOrDigit() || it == '_' || it == '.' || it == '-' }

    /** Built-in `${name}`s (resolved before user variables, so a user variable with one of these names can't be read back). */
    val RESERVED = setOf("battery", "ip", "time", "date", "trigger", "ssid", "macro")

    fun reserved(n: String): Boolean = n in RESERVED || n.startsWith("trigger_")

    /** Name a set_var / save_to may write. */
    fun validUserName(n: String): Boolean = validName(n) && !reserved(n)

    /**
     * Value a step's `save_to` variable gets when the step failed without writing it (0.2.1): a never-set variable
     * stays unknown to [substitute] and a later step would print the literal `${name}`. wait_for_text saves
     * true/false, so its failure saves "false"; every other action saves empty text.
     */
    fun failedSaveValue(type: String): String = if (type == "wait_for_text") "false" else ""

    /** set_var semantics. Returns the new value, or null when "add" gets a non-number. */
    fun apply(old: String?, op: String, value: String): String? = when (op) {
        "append" -> (old ?: "") + value
        "add" -> {
            val a = Compare.num(old) ?: if (old.isNullOrBlank()) 0.0 else null
            val b = Compare.num(value)
            if (a == null || b == null) null else NumFmt.fmt(a + b)
        }
        else -> value
    }
}

object NumFmt {
    fun fmt(d: Double): String =
        if (d == Math.floor(d) && !d.isInfinite() && Math.abs(d) < 1e15) d.toLong().toString() else d.toString()
}

object Compare {
    fun num(s: String?): Double? {
        val t = s?.trim() ?: return null
        if (t.isEmpty() || t.any { it.isLetter() && it != 'e' && it != 'E' }) return null
        return t.toDoubleOrNull()?.takeIf { !it.isNaN() && !it.isInfinite() }
    }

    /** eq/ne/contains/gt/lt; numeric when both sides parse as numbers, else string (trimmed; contains ignores case). */
    fun compare(a: String?, op: String, b: String?): Boolean {
        val x = (a ?: "").trim(); val y = (b ?: "").trim()
        val nx = num(x); val ny = num(y)
        val both = nx != null && ny != null
        return when (op) {
            "eq" -> if (both) nx == ny else x == y
            "ne" -> !compare(a, "eq", b)
            "contains" -> x.contains(y, ignoreCase = true)
            "gt" -> if (both) nx!! > ny!! else x > y
            "lt" -> if (both) nx!! < ny!! else x < y
            else -> false
        }
    }
}

object CondLogic {
    /** all → every item true; any → at least one; empty → true. Lazy (stops early). */
    fun <T> eval(items: List<T>, mode: String, f: (T) -> Boolean): Boolean = when {
        items.isEmpty() -> true
        mode == "any" -> items.any(f)
        else -> items.all(f)
    }
}

/**
 * Whether Alarms.schedule must (re)arm AlarmManager (CI APP BUG 5). Re-arming an unchanged alarm on every save made
 * AlarmManager clamp a due or near time to now + its minimum futurity (~5 s), so saves a few seconds apart kept sliding
 * a due interval / time_of_day fire (api36 t_interval 62.7 s / 91.1 s spacing). Skip only when this process already armed
 * the same key at the same time with the same signature; always arm after a fire, after a change, and when the process
 * hasn't armed it yet (process start, boot, update), so a lost alarm is re-created on the next sync.
 */
object AlarmArm {
    fun needed(fired: Boolean, armedNext: Long?, armedSig: String?, next: Long, sig: String): Boolean =
        fired || armedNext == null || armedNext != next || armedSig != sig
}

object TimeLogic {
    /** "HH:MM" → minutes since midnight, or null. */
    fun parseHm(s: String?): Int? {
        val p = (s ?: return null).trim().split(":")
        if (p.size != 2) return null
        val h = p[0].trim().toIntOrNull() ?: return null
        val m = p[1].trim().toIntOrNull() ?: return null
        return if (h in 0..23 && m in 0..59) h * 60 + m else null
    }

    /** [from, to) window in minutes; spans midnight when from > to; from == to means all day. */
    fun inWindow(nowMin: Int, fromMin: Int, toMin: Int): Boolean = when {
        fromMin == toMin -> true
        fromMin < toMin -> nowMin in fromMin until toMin
        else -> nowMin >= fromMin || nowMin < toMin
    }

    /** days = digits 1..7 (1 = Monday); null = every day, "" = never. isoDay 1..7. */
    fun dayMatches(days: String?, isoDay: Int): Boolean = days == null || days.contains(('0' + isoDay))

    fun zdt(nowMs: Long, zone: ZoneId): ZonedDateTime = ZonedDateTime.ofInstant(Instant.ofEpochMilli(nowMs), zone)
    fun isoDay(nowMs: Long, zone: ZoneId): Int = zdt(nowMs, zone).dayOfWeek.value
    fun minuteOfDay(nowMs: Long, zone: ZoneId): Int = zdt(nowMs, zone).let { it.hour * 60 + it.minute }
    /** "HH:MM" with ASCII digits in every phone language (`${time}` goes into shell commands, webhooks and compares). */
    fun hhmm(nowMs: Long, zone: ZoneId): String = zdt(nowMs, zone).let { "%02d:%02d".format(Locale.ROOT, it.hour, it.minute) }
    fun date(nowMs: Long, zone: ZoneId): String = zdt(nowMs, zone).toLocalDate().toString()

    /** Next time strictly after [nowMs] at [minuteOfDay] on an allowed day (DST gaps shift forward), or null if no day allowed. */
    fun nextOccurrence(nowMs: Long, zone: ZoneId, minuteOfDay: Int, days: String?): Long? {
        val now = zdt(nowMs, zone)
        for (d in 0..7) {
            val c = now.toLocalDate().plusDays(d.toLong()).atTime(minuteOfDay / 60, minuteOfDay % 60).atZone(zone)
            val ms = c.toInstant().toEpochMilli()
            if (ms > nowMs && dayMatches(days, c.dayOfWeek.value)) return ms
        }
        return null
    }
}

object BatteryLogic {
    /** "below": prev ≥ level > now. "above": prev ≤ level < now. Fires once per crossing (needs a remembered prev). */
    fun crossed(prev: Int?, now: Int, op: String, level: Int): Boolean {
        if (prev == null || prev == now) return false
        return if (op == "above") prev <= level && now > level else prev >= level && now < level
    }
}

object TriggerMatch {
    /** Normalised SSID (quotes stripped; "<unknown ssid>"/blank → null). */
    fun normSsid(s: String?): String? = s?.trim()?.removeSurrounding("\"")?.trim()?.takeIf { it.isNotEmpty() && it != "<unknown ssid>" }

    /** Wi-Fi triggers with a network name can only match when the SSID is readable (location permission). */
    fun needsSsid(t: Trig): Boolean = (t.type == "wifi_connected" || t.type == "wifi_disconnected") && normSsid(t.params["ssid"]) != null

    /** Targeted trigger types: the event carries "macro_id" and only that macro is considered. */
    val TARGETED = setOf("time_of_day", "interval", "shortcut", "widget") + P2Match.TARGETED /* p2 triggers lane: webhook, geofence */

    /** Does trigger [t] match an event of [type] with [data]? */
    fun matches(t: Trig, type: String, data: Map<String, String>): Boolean {
        if (t.type != type) return false
        val p = t.params
        return when (type) {
            "wifi_connected", "wifi_disconnected" -> {
                val want = normSsid(p["ssid"]) ?: return true
                val have = normSsid(data["ssid"]) ?: return false
                want.equals(have, ignoreCase = true)
            }
            "network_changed" -> when (p["transport"]?.trim()?.takeIf { it.isNotEmpty() } ?: "any") {
                "any" -> true
                "vpn" -> data["vpn"] == "true"
                else -> data["transport"] == (p["transport"] ?: "").trim()
            }
            "setting_changed" -> {
                val key = p["key"]?.trim()
                !key.isNullOrEmpty() && key == data["key"] && (p["ns"]?.takeIf { it.isNotBlank() } ?: "global") == (data["ns"] ?: "global") &&
                    (p["value"].isNullOrBlank() || p["value"]!!.trim() == (data["value"] ?: "").trim())
            }
            "battery_level" -> {
                val now = data["level"]?.toIntOrNull() ?: return false
                BatteryLogic.crossed(data["prev"]?.toIntOrNull(), now, p["op"] ?: "below", p["level"]?.trim()?.toIntOrNull() ?: 20)
            }
            "agent" -> {
                val want = p["name"]?.trim() ?: ""
                want.isNotEmpty() && want.equals(data["name"]?.trim() ?: "", ignoreCase = true)
            }
            in P2Match.IDS -> P2Match.matches(t, type, data) // phase 2 (triggers lane): engine/PureTriggers.kt
            in TARGETED -> data["macro_id"] != null
            // phase 2 (actions lane): Quick Settings tile slot 1–3 (blank = 1).
            "qs_tile" -> (p["slot"]?.trim()?.takeIf { it.isNotEmpty() } ?: "1") == data["slot"]?.trim() &&
                (data["locked"] != "true" || p["run_locked"] == "true")
            else -> true
        }
    }

    /** Key used to debounce identical events (volatile keys like "source" are ignored so two delivery paths coalesce). */
    fun eventKey(type: String, data: Map<String, String>): String =
        type + "|" + data.entries.filter { it.key != "source" }.sortedBy { it.key }.joinToString(",") { it.key + "=" + it.value }
}

object ShellText {
    /** POSIX single-quote a shell word. */
    fun quote(s: String): String = "'" + s.replace("'", "'\\''") + "'"

    /** Argument for `input text`: spaces become %s, then the whole thing is shell-quoted. */
    fun inputText(s: String): String = quote(s.replace(" ", "%s"))

    /** "home" / "KEYCODE_HOME" → "HOME"; null if not a plain key name. */
    fun keyName(k: String?): String? = k?.trim()?.uppercase()?.removePrefix("KEYCODE_")?.takeIf { it.matches(Regex("[A-Z0-9_]+")) }

    fun validPackage(p: String?): Boolean = p != null && p.matches(Regex("[A-Za-z0-9_]+(\\.[A-Za-z0-9_]+)+"))

    /** Desired boolean for an on/off/toggle state param given the current state. */
    fun target(state: String?, current: Boolean): Boolean = when (state) { "off" -> false; "toggle" -> !current; else -> true }

    /** 0–100 % → 0–max (rounded). */
    fun scale(percent: Int, max: Int, min: Int = 0): Int = (min + Math.round((max - min) * percent.coerceIn(0, 100) / 100.0)).toInt()
}

/** At most [max] events per key per [windowMs]. Thread-safe. */
class RateLimiter(private val max: Int, private val windowMs: Long) {
    private val hits = HashMap<String, ArrayDeque<Long>>()

    @Synchronized fun allow(key: String, now: Long): Boolean {
        val q = hits[key] ?: return true
        while (q.isNotEmpty() && now - q.first() >= windowMs) q.removeFirst()
        return q.size < max
    }

    @Synchronized fun record(key: String, now: Long) { hits.getOrPut(key) { ArrayDeque() }.addLast(now) }

    @Synchronized fun count(key: String): Int = hits[key]?.size ?: 0
}

/** Drops an event whose key was seen less than [windowMs] ago. Thread-safe. */
class Debouncer(private val windowMs: Long) {
    private val last = HashMap<String, Long>()

    @Synchronized fun drop(key: String, now: Long): Boolean {
        val l = last[key]
        if (l != null && now - l in 0 until windowMs) return true
        last[key] = now
        if (last.size > 512) last.entries.removeAll { now - it.value >= windowMs }
        return false
    }
}

/** Intent / settings text helpers for send_intent, open_url and settings_put (pure; JVM-tested). */
object IntentText {
    class Extra(val key: String, val type: String, val value: String)

    private val TYPES = setOf("string", "int", "long", "bool", "float")

    /** "name=value" per line; "name:int=5", ":long", ":bool", ":float" pick the type (default string). Blank / # lines skipped. */
    fun parseExtras(text: String?): List<Extra> = (text ?: "").lineSequence().map { it.trim() }
        .filter { it.isNotEmpty() && !it.startsWith("#") && it.contains('=') }
        .mapNotNull { line ->
            val lhs = line.substringBefore('=').trim(); val v = line.substringAfter('=')
            val key = lhs.substringBefore(':').trim()
            val type = if (lhs.contains(':')) lhs.substringAfter(':').trim().lowercase() else "string"
            if (key.isEmpty() || type !in TYPES) null
            else if (type == "int" && v.trim().toIntOrNull() == null) null
            else if (type == "long" && v.trim().toLongOrNull() == null) null
            else if (type == "float" && v.trim().toFloatOrNull() == null) null
            else if (type == "bool" && v.trim().lowercase() !in setOf("true", "false")) null
            else Extra(key, type, if (type == "string") v else v.trim().lowercase())
        }.toList()

    /** Arguments for `am start|broadcast|startservice` built from the same fields (each word shell-quoted). */
    fun amArgs(action: String?, data: String?, pkg: String?, cls: String?, extras: List<Extra>): String {
        val q = ShellText::quote
        val sb = StringBuilder()
        action?.trim()?.takeIf { it.isNotEmpty() }?.let { sb.append(" -a ").append(q(it)) }
        data?.trim()?.takeIf { it.isNotEmpty() }?.let { sb.append(" -d ").append(q(it)) }
        val p = pkg?.trim().orEmpty(); val c = cls?.trim().orEmpty()
        if (p.isNotEmpty() && c.isNotEmpty()) sb.append(" -n ").append(q("$p/" + (if (c.startsWith(".")) p + c else c)))
        else if (p.isNotEmpty()) sb.append(" -p ").append(q(p))
        for (e in extras) {
            val flag = when (e.type) { "int" -> "--ei"; "long" -> "--el"; "bool" -> "--ez"; "float" -> "--ef"; else -> "--es" }
            sb.append(' ').append(flag).append(' ').append(q(e.key)).append(' ').append(q(e.value))
        }
        return sb.toString().trim()
    }

    /** A URL we are willing to open: has a scheme, no whitespace/control chars. */
    private val BAD_SCHEMES = setOf("javascript", "intent", "file", "content", "data")

    fun validUrl(u: String?): Boolean = u != null && u.matches(Regex("[A-Za-z][A-Za-z0-9+.-]*:[^\\s]+")) &&
        u.substringBefore(':').lowercase() !in BAD_SCHEMES

    /** Settings key as `settings put` accepts it. */
    fun validSettingKey(k: String?): Boolean = k != null && k.matches(Regex("[A-Za-z0-9_.:-]{1,128}"))
}
