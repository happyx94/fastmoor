package com.lulabs.fastmoor.ui

import android.app.TimePickerDialog
import android.content.res.ColorStateList
import android.text.InputType
import android.text.TextUtils
import android.text.format.DateFormat
import android.view.Gravity
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.TextView
import com.lulabs.fastmoor.core.Bg
import com.lulabs.fastmoor.engine.Engine
import com.lulabs.fastmoor.engine.Kind
import com.lulabs.fastmoor.engine.Need
import com.lulabs.fastmoor.engine.PType
import com.lulabs.fastmoor.engine.ParamSpec
import com.lulabs.fastmoor.engine.TypeSpec
import java.util.Locale

/**
 * Generic parameter form built from a type's ParamSpecs (TEXT, MULTILINE, INT, BOOL, CHOICE, TIME, DAYS, APP, VAR).
 * Values stay String→String; APP also stores the app name under "label".
 */
/** Plain-English note shown on every action that runs over the self-ADB link. */
const val ADB_LINK_NOTE = "Runs as the adb shell user over Fastmoor's own ADB link, so it only works while that link is up: " +
    "Fastmoor paired in Setup and Wireless debugging on (Android needs Wi-Fi for that). If the link is down, the step is " +
    "skipped, logged, and the macro carries on."

class ParamFormPage(
    app: AppUi,
    private val kind: Kind,
    private val spec: TypeSpec,
    initial: Map<String, String>,
    private val isNew: Boolean,
    private val knownVars: Set<String> = emptySet(),
    private val onDone: (Map<String, String>) -> Unit,
) : Page(app) {
    private val start: Map<String, String> = normalize(initial)
    private val values = LinkedHashMap(start)
    private val errors = HashMap<String, TextView>()
    private val blocks = HashMap<String, View>()
    private var scroll: ScrollView? = null
    private var agentCmd: TextView? = null
    private var submitted = false

    companion object {
        private val MONO_KEYS = setOf("command", "url", "headers", "body", "key", "content_type", "save_to")
        private val NO_SUGGEST_KEYS = MONO_KEYS + setOf("ssid", "name", "value", "macro", "x", "y")
        private val VAR_NAME = Regex("[A-Za-z_][A-Za-z0-9_]*")
        private val TIME_RE = Regex("([01][0-9]|2[0-3]):[0-5][0-9]")
        private val DAY_SHORT = arrayOf("Mo", "Tu", "We", "Th", "Fr", "Sa", "Su")
        private val DAY_LONG = arrayOf("Monday", "Tuesday", "Wednesday", "Thursday", "Friday", "Saturday", "Sunday")
    }

    private fun normalize(m: Map<String, String>): Map<String, String> {
        val out = LinkedHashMap(m)
        for (ps in spec.params) {
            when (ps.type) {
                PType.CHOICE -> if (ps.options.none { it.first == out[ps.key] }) out[ps.key] = ps.default.ifEmpty { ps.options.firstOrNull()?.first ?: "" }
                PType.BOOL -> if (out[ps.key] != "true" && out[ps.key] != "false") out[ps.key] = if (ps.default == "true") "true" else "false"
                PType.TIME -> if (out[ps.key].isNullOrBlank()) out[ps.key] = ps.default.ifEmpty { "08:00" }
                PType.DAYS -> if (out[ps.key] == null) out[ps.key] = ps.default
                else -> {}
            }
        }
        return out
    }

    private val kindName get() = when (kind) { Kind.TRIGGER -> "Trigger"; Kind.CONSTRAINT -> "Condition"; Kind.ACTION -> "Action" }

    override fun build(): View {
        errors.clear(); blocks.clear()
        val rootCol = u.vertical()
        val doneLabel = if (isNew) "Add" else "Done"
        val top = u.button(doneLabel, Btn.FILLED) { submit() }.apply { contentDescription = "$doneLabel ${spec.title}" }
        rootCol.addView(u.topBar(spec.title, Glyph.Kind.BACK, "Back", { if (!onBack()) app.pop() }, top), u.lp())
        val (sv, col) = u.scrollPage()
        scroll = sv

        col.addView(u.label("$kindName · ${spec.category}"), u.lp(top = 12))
        col.addView(u.text(spec.description, Theme.T_BODY, p.text).apply { setTextIsSelectable(true) }, u.lp(top = 6))
        val snap = StatusModel.snap
        val badges = u.horizontal()
        for (n in spec.needs) {
            val b = NeedUi.formBadge(u, act, n, snap) // all Need values, incl. phase 2 (ui/NeedUi.kt)
            if (b != null) badges.addView(b, u.lp(WRAP, WRAP, end = 6))
        }
        if (badges.childCount > 0) col.addView(HorizontalScrollView(act).apply { isHorizontalScrollBarEnabled = false; addView(badges) }, u.lp(top = 10))
        if (Need.ADB in spec.needs) col.addView(u.text(ADB_LINK_NOTE, Theme.T_SMALL, p.muted), u.lp(top = 8))

        if (kind == Kind.TRIGGER && spec.id == "agent") {
            val (block, tv) = commandBlock()
            agentCmd = tv
            col.addView(u.text("Command for an agent or computer", Theme.T_SMALL, p.text, medium = true), u.lp(top = 16, bottom = 6))
            col.addView(block, u.lp())
        }

        if (spec.params.isEmpty()) {
            col.addView(u.text("Nothing to set up for this one.", Theme.T_BODY, p.muted), u.lp(top = 20))
        }
        for (ps in spec.params) {
            val b = fieldBlock(ps)
            blocks[ps.key] = b
            col.addView(b, u.lp(top = 22))
        }
        if (spec.params.any { (it.type == PType.TEXT || it.type == PType.MULTILINE) && it.key !in setOf("ssid") }) {
            col.addView(u.text("Tip: type \${name} in any text field to insert a variable.", Theme.T_SMALL, p.muted), u.lp(top = 20))
        }
        col.addView(u.button(doneLabel, Btn.FILLED) { submit() }.apply { contentDescription = "$doneLabel ${spec.title} (bottom)" }, u.lp(top = 28))

        rootCol.addView(sv, LinearLayout.LayoutParams(MATCH, 0, 1f))
        return rootCol
    }

    override fun onBack(): Boolean {
        if (values == start) return false
        app.confirm("Discard changes?", null, "Discard", "Keep editing") { app.pop() }
        return true
    }

    // ---------- fields ----------

    private fun labelRow(ps: ParamSpec): View = u.horizontal().apply {
        addView(u.text(ps.label, Theme.T_SMALL, p.text, medium = true))
        if (ps.optional) addView(u.text("  optional", Theme.T_SMALL, p.muted))
    }

    private fun fieldBlock(ps: ParamSpec): View {
        val b = u.vertical()
        if (ps.type != PType.BOOL) b.addView(labelRow(ps), u.lp(bottom = 6))
        when (ps.type) {
            PType.TEXT, PType.MULTILINE -> b.addView(textField(ps, ps.type == PType.MULTILINE), u.lp())
            PType.INT -> b.addView(intField(ps), u.lp())
            PType.BOOL -> b.addView(boolRow(ps), u.lp())
            PType.CHOICE -> b.addView(choice(ps), u.lp())
            PType.TIME -> b.addView(timeField(ps), u.lp())
            PType.DAYS -> b.addView(daysField(ps), u.lp())
            PType.APP -> b.addView(appField(ps), u.lp())
            PType.VAR -> varField(ps, b)
        }
        val hint = buildString {
            append(ps.hint)
            if (ps.type == PType.INT && (ps.min != null || ps.max != null)) {
                if (isNotEmpty()) append(" ")
                append(when {
                    ps.min != null && ps.max != null -> "Range ${ps.min}–${ps.max}."
                    ps.min != null -> "At least ${ps.min}."
                    else -> "At most ${ps.max}."
                })
            }
        }
        if (hint.isNotBlank()) b.addView(u.text(hint, Theme.T_SMALL, p.muted), u.lp(top = 6))
        val err = u.text("", Theme.T_SMALL, p.danger, medium = true).apply { visibility = View.GONE }
        errors[ps.key] = err
        b.addView(err, u.lp(top = 4))
        return b
    }

    private fun clearError(key: String) { errors[key]?.visibility = View.GONE }

    private fun textField(ps: ParamSpec, multi: Boolean): EditText {
        val mono = ps.key in MONO_KEYS || spec.id == "shell"
        var type = InputType.TYPE_CLASS_TEXT
        if (multi) type = type or InputType.TYPE_TEXT_FLAG_MULTI_LINE
        type = when {
            ps.key == "url" -> type or InputType.TYPE_TEXT_VARIATION_URI
            ps.key in NO_SUGGEST_KEYS || mono -> type or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            else -> type or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
        }
        return u.field(ps.hint.takeIf { it.length in 1..40 } ?: "", mono = mono, multiline = multi, type = type).apply {
            setText(values[ps.key] ?: "")
            contentDescription = ps.label
            onText {
                values[ps.key] = it
                clearError(ps.key)
                if (ps.key == "name" && spec.id == "agent") updateAgentCmd()
            }
        }
    }

    private fun intField(ps: ParamSpec): EditText {
        val signed = ps.min == null || ps.min < 0
        val type = InputType.TYPE_CLASS_NUMBER or (if (signed) InputType.TYPE_NUMBER_FLAG_SIGNED else 0)
        return u.field(ps.default, type = type).apply {
            setText(values[ps.key] ?: "")
            contentDescription = ps.label
            onText { values[ps.key] = it.trim(); clearError(ps.key) }
        }
    }

    private fun boolRow(ps: ParamSpec): View = u.horizontal().apply {
        minimumHeight = u.dp(56)
        val t = u.vertical()
        t.addView(u.text(ps.label, Theme.T_BODY, p.text))
        addView(t, u.lp(0, WRAP, 1f))
        val tg = Toggle(act, p).apply {
            contentDescription = ps.label
            setChecked(values[ps.key] == "true")
            onChange = { values[ps.key] = if (it) "true" else "false" }
        }
        addView(tg)
        isClickable = true
        setOnClickListener { tg.performClick() }
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    private fun choice(ps: ParamSpec): View {
        val rg = RadioGroup(act).apply { orientation = RadioGroup.VERTICAL }
        val tint = ColorStateList(arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()), intArrayOf(p.accent, p.outline))
        var checkedId = -1
        for ((v, label) in ps.options) {
            val rb = RadioButton(act).apply {
                id = View.generateViewId()
                text = label
                textSize = Theme.T_BODY
                setTextColor(p.text)
                buttonTintList = tint
                minHeight = u.dp(Theme.TOUCH)
                setPadding(u.dp(8), 0, 0, 0)
                background = u.ripple(null, 12f)
                setOnCheckedChangeListener { _, isChecked -> if (isChecked) { values[ps.key] = v; clearError(ps.key) } }
            }
            rg.addView(rb, RadioGroup.LayoutParams(MATCH, WRAP))
            if (values[ps.key] == v) checkedId = rb.id
        }
        if (checkedId != -1) rg.check(checkedId)
        return rg
    }

    /** A read-only field that opens something (time picker, app picker). */
    private fun pickerField(text: String, desc: String, onClick: () -> Unit): TextView = u.text(text, Theme.T_BODY, p.text).apply {
        background = u.ripple(u.fieldBg(), Theme.R_BTN)
        minHeight = u.dp(Theme.TOUCH)
        gravity = Gravity.CENTER_VERTICAL
        setPadding(u.dp(14), u.dp(10), u.dp(14), u.dp(10))
        isClickable = true; isFocusable = true
        contentDescription = desc
        setOnClickListener { onClick() }
    }

    private fun timeField(ps: ParamSpec): View {
        lateinit var tv: TextView
        tv = pickerField(values[ps.key] ?: "08:00", "${ps.label}: ${values[ps.key]}. Change.") {
            val cur = values[ps.key] ?: "08:00"
            val h = cur.substringBefore(':').toIntOrNull()?.coerceIn(0, 23) ?: 8
            val m = cur.substringAfter(':', "0").toIntOrNull()?.coerceIn(0, 59) ?: 0
            TimePickerDialog(act, p.dialogTheme, { _, hh, mm ->
                val s = String.format(Locale.US, "%02d:%02d", hh, mm)
                values[ps.key] = s
                tv.text = s
                tv.contentDescription = "${ps.label}: $s. Change."
                clearError(ps.key)
            }, h, m, DateFormat.is24HourFormat(act)).show()
        }
        tv.typeface = u.medium
        tv.setCompoundDrawablesRelative(null, null, Glyph(Glyph.Kind.DOWN, p.muted, sizePx = u.dp(20)).apply { setBounds(0, 0, u.dp(20), u.dp(20)) }, null)
        return tv
    }

    private fun daysField(ps: ParamSpec): View {
        val wrap = u.vertical()
        val row = u.horizontal()
        val chips = ArrayList<TextView>()
        fun cur() = values[ps.key] ?: ""
        fun style() {
            chips.forEachIndexed { i, c ->
                val on = cur().contains(('1' + i))
                c.setTextColor(if (on) p.onAccent else p.text)
                c.background = u.ripple(if (on) u.rounded(p.accent, 12f) else u.rounded(p.field, 12f, p.outline, 1), 12f, if (on) p.rippleOnAccent else p.ripple)
                c.isSelected = on
            }
        }
        for (i in 0 until 7) {
            val c = object : TextView(act) {
                override fun getAccessibilityClassName(): CharSequence = "android.widget.ToggleButton"
                override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
                    super.onInitializeAccessibilityNodeInfo(info)
                    info.isCheckable = true
                    info.isChecked = cur().contains(('1' + i))
                }
            }
            c.text = DAY_SHORT[i]
            c.textSize = Theme.T_SMALL
            c.typeface = u.medium
            c.gravity = Gravity.CENTER
            c.minHeight = u.dp(Theme.TOUCH)
            c.contentDescription = DAY_LONG[i]
            c.isClickable = true; c.isFocusable = true
            c.setOnClickListener {
                val d = ('1' + i)
                val s = cur()
                values[ps.key] = (if (s.contains(d)) s.replace(d.toString(), "") else s + d).toCharArray().sorted().joinToString("")
                clearError(ps.key)
                style()
            }
            chips.add(c)
            row.addView(c, LinearLayout.LayoutParams(0, u.dp(Theme.TOUCH), 1f).apply { if (i > 0) marginStart = u.dp(4) })
        }
        style()
        wrap.addView(row, u.lp())
        val presets = u.horizontal()
        for ((label, v) in listOf("Every day" to "1234567", "Weekdays" to "12345", "Weekends" to "67")) {
            presets.addView(u.button(label, Btn.TEXT) { values[ps.key] = v; clearError(ps.key); style() }.apply {
                contentDescription = "Days: $label"
            }, u.lp(WRAP, WRAP, end = 4))
        }
        wrap.addView(presets, u.lp(top = 4))
        return wrap
    }

    private fun appField(ps: ParamSpec): View {
        val row = u.horizontal().apply {
            background = u.ripple(u.fieldBg(), Theme.R_BTN)
            minimumHeight = u.dp(60)
            setPadding(u.dp(12), u.dp(8), u.dp(10), u.dp(8))
            isClickable = true; isFocusable = true
        }
        val icon = ImageView(act).apply { scaleType = ImageView.ScaleType.FIT_CENTER; importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO }
        row.addView(icon, u.lp(u.dp(36), u.dp(36), end = 12))
        val tx = u.vertical()
        val name = u.text("", Theme.T_BODY, p.text).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.END }
        val pkg = u.text("", Theme.T_LABEL, p.muted).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.MIDDLE }
        tx.addView(name); tx.addView(pkg)
        row.addView(tx, u.lp(0, WRAP, 1f))
        row.addView(u.glyphView(Glyph.Kind.CHEVRON_RIGHT, p.muted, 20), u.lp(u.dp(20), u.dp(20), start = 8))

        fun refresh() {
            val pk = values[ps.key].orEmpty()
            if (pk.isEmpty()) {
                name.text = "Choose an app"; pkg.visibility = View.GONE; icon.setImageDrawable(Glyph(Glyph.Kind.PLUS, p.muted))
                row.contentDescription = "${ps.label}: none chosen. Choose an app."
                return
            }
            val label = values["label"]?.takeIf { it.isNotBlank() } ?: pk
            name.text = label; pkg.text = pk; pkg.visibility = View.VISIBLE
            row.contentDescription = "${ps.label}: $label. Change."
            val ctx = act.applicationContext
            app.bg(Bg.io, { try { ctx.packageManager.getApplicationIcon(pk) } catch (_: Exception) { null } }) { d ->
                if (values[ps.key] == pk) icon.setImageDrawable(d ?: Glyph(Glyph.Kind.WARN, p.muted))
            }
        }
        row.setOnClickListener {
            app.push(AppPickerPage(app) { pk, label ->
                values[ps.key] = pk
                values["label"] = label
                clearError(ps.key)
                refresh()
            })
        }
        refresh()
        return row
    }

    private fun varField(ps: ParamSpec, b: LinearLayout) {
        val f = u.field("e.g. door_count", mono = true, type = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS).apply {
            setText(values[ps.key] ?: "")
            contentDescription = ps.label
        }
        b.addView(f, u.lp())
        val names = (Engine.vars(act).keys + knownVars).filter { it.isNotBlank() }.distinct().sorted()
        // The value listener must be attached even when there are no suggestion chips: on a fresh install (no variables
        // yet) the early return used to skip it, so the first variable name typed here was silently dropped (real-phone
        // 0.1.1, APP BUG 6).
        if (names.isEmpty()) {
            f.onText { values[ps.key] = it.trim(); clearError(ps.key) }
            return
        }
        val chips = u.horizontal()
        val hs = HorizontalScrollView(act).apply { isHorizontalScrollBarEnabled = false; addView(chips) }
        fun fill(filter: String) {
            chips.removeAllViews()
            val q = filter.trim().lowercase()
            names.filter { q.isEmpty() || (it.lowercase().contains(q) && it != filter) }.take(12).forEach { n ->
                chips.addView(u.text(n, Theme.T_SMALL, p.text, mono = true).apply {
                    gravity = Gravity.CENTER
                    minHeight = u.dp(Theme.TOUCH)
                    background = android.graphics.drawable.InsetDrawable(u.ripple(u.rounded(p.field, 16f, p.outline, 1), 16f), 0, u.dp(7), 0, u.dp(7))
                    setPadding(u.dp(12), 0, u.dp(12), 0)
                    isClickable = true; isFocusable = true
                    contentDescription = "Use variable $n"
                    setOnClickListener { f.setText(n); f.setSelection(n.length) }
                }, u.lp(WRAP, WRAP, end = 6))
            }
            hs.visibility = if (chips.childCount == 0) View.GONE else View.VISIBLE
        }
        f.onText { values[ps.key] = it.trim(); clearError(ps.key); fill(it) }
        fill(values[ps.key] ?: "")
        b.addView(hs, u.lp(top = 4))
    }

    private fun commandBlock(): Pair<View, TextView> {
        val block = u.codeBlock(agentCommand()) { app.copy(agentCommand(), "Command copied") }
        val tv = block.getChildAt(0) as TextView
        return block to tv
    }

    private fun agentCommand(): String {
        val n = values["name"]?.trim().orEmpty().ifEmpty { "<name>" }
        // adb shell re-splits on the phone, so a name that needs quoting is quoted twice (computer shell + phone shell).
        val q = if (n.any { it.isWhitespace() || it in "'\"&;|<>()$`\\" } && n != "<name>")
            com.lulabs.fastmoor.engine.ShellText.quote(com.lulabs.fastmoor.engine.ShellText.quote(n)) else n
        return "adb shell am broadcast -f 32 -a com.lulabs.fastmoor.action.RUN --es name $q -n com.lulabs.fastmoor/.AutomationReceiver"
    }

    private fun updateAgentCmd() {
        val tv = agentCmd ?: return
        val cmd = agentCommand()
        tv.text = cmd
        ((tv.parent as? LinearLayout)?.getChildAt(1))?.contentDescription = "Copy: $cmd"
    }

    // ---------- submit ----------

    private fun validate(ps: ParamSpec): String? {
        val raw = values[ps.key].orEmpty()
        val v = raw.trim()
        return when (ps.type) {
            PType.INT -> when {
                v.isEmpty() -> if (ps.optional) null else "Enter a number."
                v.toIntOrNull() == null -> "Whole numbers only."
                ps.min != null && v.toInt() < ps.min -> "Use ${ps.min} or more."
                ps.max != null && v.toInt() > ps.max -> "Use ${ps.max} or less."
                else -> null
            }
            PType.TEXT, PType.MULTILINE -> if (!ps.optional && v.isEmpty()) "Required." else null
            PType.VAR -> when {
                v.isEmpty() -> if (ps.optional) null else "Enter a variable name."
                !VAR_NAME.matches(v) -> "Letters, digits and _ only, not starting with a digit."
                com.lulabs.fastmoor.engine.Vars.reserved(v) -> "“$v” is a built-in value (battery, ip, time, date, ssid, macro, trigger). Pick another name."
                else -> null
            }
            PType.APP -> if (!ps.optional && v.isEmpty()) "Choose an app." else null
            PType.TIME -> if (!TIME_RE.matches(v)) "Pick a time." else null
            PType.DAYS -> if (!ps.optional && v.isEmpty()) "Pick at least one day." else null
            PType.CHOICE -> if (ps.options.none { it.first == v }) "Pick one." else null
            PType.BOOL -> null
        }
    }

    private fun submit() {
        var first: View? = null
        for (ps in spec.params) {
            val e = validate(ps)
            val tv = errors[ps.key]
            if (e != null) {
                tv?.text = e; tv?.visibility = View.VISIBLE
                if (first == null) first = blocks[ps.key]
            } else tv?.visibility = View.GONE
        }
        val f = first
        if (f != null) {
            scroll?.smoothScrollTo(0, maxOf(0, f.top - u.dp(24)))
            app.toast("Check the highlighted field.")
            return
        }
        // INT values are stored trimmed; strip a leading '+'.
        for (ps in spec.params) if (ps.type == PType.INT) values[ps.key]?.let { values[ps.key] = it.trim().removePrefix("+") }
        if (submitted) return
        submitted = true
        onDone(LinkedHashMap(values))
        app.pop()
        if (!values["ssid"].isNullOrBlank()) askLocationForSsid()
    }

    /**
     * Matching a Wi-Fi name needs Location, and in the background (screen off, app closed) "Allow all the time"
     * (review P1). Ask once at the moment a name is saved; matching falls back to "unknown" without it.
     */
    private fun askLocationForSsid() {
        val fine = act.checkSelfPermission(android.Manifest.permission.ACCESS_FINE_LOCATION) == android.content.pm.PackageManager.PERMISSION_GRANTED
        val bg = act.checkSelfPermission(android.Manifest.permission.ACCESS_BACKGROUND_LOCATION) == android.content.pm.PackageManager.PERMISSION_GRANTED
        if (fine && bg) return
        app.confirm("Allow Location for Wi-Fi names?",
            "Android only tells apps the Wi-Fi name when Location is allowed. For macros that run with the screen off, " +
                "choose “Allow all the time” under Fastmoor › Permissions › Location. Fastmoor never records where you are.",
            if (fine) "Open settings" else "Allow", "Not now") {
            if (!fine) {
                // No toast here: it would race (and sit under) the permission dialog; the confirm text already says it.
                act.requestPermissions(arrayOf(android.Manifest.permission.ACCESS_FINE_LOCATION, android.Manifest.permission.ACCESS_COARSE_LOCATION), AppUi.REQ_LOC)
            } else try {
                act.startActivity(android.content.Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    android.net.Uri.parse("package:" + act.packageName)))
                app.toast("Permissions › Location › Allow all the time", long = true)
            } catch (_: Exception) {}
        }
    }
}
