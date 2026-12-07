package com.lulabs.fastmoor.engine

/*
 * Pure (android-free) helpers for the phase-2 actions lane: on-screen text matching, screen-text capping, the
 * accessibility-services setting list, speech chunking, and tile slots. JVM-tested by test/jvm/engine/EngineTests.kt.
 * Keep android.* out of this file.
 */

object ScreenMatch {
    private val WS = Regex("[\\s\\u00A0\\u2007\\u202F]+")

    /** Collapse runs of whitespace (incl. no-break spaces) and trim. */
    fun norm(s: String?): String = (s ?: "").replace(WS, " ").trim()

    /**
     * Match quality of on-screen text [candidate] for [want] (case-insensitive, whitespace-normalised; blank never matches):
     * 3 = the whole text equals, 2 = it contains [want] as whole words (not inside a longer word), 1 = it contains it
     * anywhere. [mode] caps what counts: "exact" → only 3, "word" → 3 or 2, anything else ("contains") → 3, 2 or 1.
     * Ranking matters because short button words hide inside their opposites: "Allow" ⊂ "Don't allow", "Install" ⊂
     * "Uninstall" (review P1).
     */
    fun rank(candidate: String?, want: String?, mode: String?): Int {
        val w = norm(want)
        if (w.isEmpty()) return 0
        val c = norm(candidate)
        if (c.isEmpty()) return 0
        if (c.equals(w, ignoreCase = true)) return 3
        if (mode == "exact") return 0
        val word = Regex("(?<![\\p{L}\\p{N}])" + Regex.escape(w) + "(?![\\p{L}\\p{N}])", RegexOption.IGNORE_CASE)
        if (word.containsMatchIn(c)) return 2
        if (mode == "word") return 0
        return if (c.contains(w, ignoreCase = true)) 1 else 0
    }

    fun matches(candidate: String?, want: String?, mode: String?): Boolean = rank(candidate, want, mode) > 0

    /** A candidate node for tap_text: its match rank, whether it (or a near ancestor) can be tapped, its screen order. */
    class Cand(val rank: Int, val tappable: Boolean, val order: Int)

    /** Index of the best candidate: highest rank, then tappable, then first on screen; -1 when none matches. */
    fun best(c: List<Cand>): Int {
        var bi = -1
        for (i in c.indices) {
            val x = c[i]
            if (x.rank <= 0) continue
            if (bi < 0) { bi = i; continue }
            val b = c[bi]
            if (x.rank > b.rank || (x.rank == b.rank && x.tappable && !b.tappable) ||
                (x.rank == b.rank && x.tappable == b.tappable && x.order < b.order)) bi = i
        }
        return bi
    }
}

object ScreenText {
    const val MAX_CHARS = 4096

    /**
     * Join visible text lines for read_screen: each line trimmed/normalised, blanks dropped, a line equal to the one
     * before it dropped (text + content description often repeat), then capped at [max] characters (cut at a line
     * break when one is within the last 200 characters).
     */
    fun join(lines: List<String?>, max: Int = MAX_CHARS): String {
        val out = StringBuilder()
        var last: String? = null
        for (raw in lines) {
            val l = ScreenMatch.norm(raw)
            if (l.isEmpty() || l == last) continue
            last = l
            if (out.isNotEmpty()) out.append('\n')
            out.append(l)
            if (out.length >= max) break
        }
        if (out.length <= max) return out.toString()
        val cut = out.substring(0, max)
        val nl = cut.lastIndexOf('\n')
        return if (nl >= max - 200 && nl > 0) cut.substring(0, nl) else cut
    }
}

/** Settings.Secure `enabled_accessibility_services` is a ':'-separated list of flattened component names. */
object A11ySetting {
    fun items(v: String?): List<String> = (v ?: "").split(':').map { it.trim() }.filter { it.isNotEmpty() && it != "null" }

    /** Expand "pkg/.Cls" to "pkg/pkg.Cls" so short and long forms compare equal. */
    fun expand(c: String): String {
        val pkg = c.substringBefore('/', "")
        val cls = c.substringAfter('/', "")
        if (pkg.isEmpty() || cls.isEmpty()) return c
        return "$pkg/" + if (cls.startsWith(".")) pkg + cls else cls
    }

    fun contains(v: String?, component: String): Boolean = items(v).any { expand(it).equals(expand(component), ignoreCase = true) }

    /** The list with [component] appended (existing services kept, in order). Unchanged when already present. */
    fun withService(v: String?, component: String): String {
        val l = items(v)
        return if (l.any { expand(it).equals(expand(component), ignoreCase = true) }) l.joinToString(":") else (l + component).joinToString(":")
    }

    /** The list without [component]. */
    fun without(v: String?, component: String): String = items(v).filterNot { expand(it).equals(expand(component), ignoreCase = true) }.joinToString(":")

    const val OFF_MSG = "Fastmoor's accessibility service is off: turn it on in Setup › More permissions"

    /** On in Settings but never bound (0.2.1, seen in device testing): seen while adb UI automation is connected. ≤120 chars (Log cap). */
    const val NOT_RUNNING_MSG = "Fastmoor's accessibility service is on but not running: adb UI automation may be connected, or restart the phone"

    /** Error for a screen action when the service isn't bound: [enabledInSettings] picks off vs enabled-but-not-running. */
    fun unavailableMsg(enabledInSettings: Boolean): String = if (enabledInSettings) NOT_RUNNING_MSG else OFF_MSG
}

object SpeechText {
    /**
     * Split [text] into pieces no longer than [max] characters, preferring sentence ends, then line breaks, then
     * spaces. Blank input → empty list.
     */
    fun chunks(text: String?, max: Int): List<String> {
        val t = (text ?: "").trim()
        if (t.isEmpty()) return emptyList()
        val m = max.coerceAtLeast(20)
        val out = ArrayList<String>()
        var rest = t
        while (rest.length > m) {
            val window = rest.substring(0, m)
            var cut = maxOf(window.lastIndexOf(". "), window.lastIndexOf("! "), window.lastIndexOf("? "), window.lastIndexOf("。"))
            if (cut < m / 2) cut = window.lastIndexOf('\n')
            if (cut < m / 2) cut = window.lastIndexOf(' ')
            val end = if (cut < m / 4) m else cut + 1
            out.add(rest.substring(0, end).trim())
            rest = rest.substring(end).trim()
        }
        if (rest.isNotEmpty()) out.add(rest)
        return out.filter { it.isNotEmpty() }
    }

    /** How long "wait until finished" waits: ~120 ms per character, at least 15 s, at most 10 min. */
    fun waitMs(chars: Int): Long = (chars * 120L).coerceIn(15_000L, 600_000L)

    /** BCP-47-ish tag check for the language param ("en", "en-US", "zh-Hant-TW"). Blank = default. */
    fun validTag(tag: String?): Boolean = tag.isNullOrBlank() || tag.trim().matches(Regex("[A-Za-z]{2,3}([-_][A-Za-z0-9]{2,8}){0,3}"))
}

object TileSlots {
    val SLOTS = listOf(1, 2, 3)

    /** Param value → slot 1..3 (blank/invalid → 1). */
    fun parse(s: String?): Int = s?.trim()?.toIntOrNull()?.takeIf { it in SLOTS } ?: 1

    /** Tile label: the bound macro's name, or "Fastmoor N" when nothing is bound. Kept short for the QS grid. */
    fun label(slot: Int, macroNames: List<String>): String = when {
        macroNames.isEmpty() -> "Fastmoor $slot"
        macroNames.size == 1 -> macroNames[0].trim().ifEmpty { "Fastmoor $slot" }.take(40)
        else -> "${macroNames[0].trim().take(30)} +${macroNames.size - 1}"
    }
}
