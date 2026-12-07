package com.lulabs.fastmoor.ui

import android.graphics.Color
import android.view.Gravity
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.lulabs.fastmoor.engine.Engine
import com.lulabs.fastmoor.engine.Kind
import com.lulabs.fastmoor.engine.Macro
import com.lulabs.fastmoor.engine.Need
import com.lulabs.fastmoor.engine.Registry
import com.lulabs.fastmoor.engine.TypeSpec

/** 0.2.1: how long after a pin request a missing widget counts as dropped (HyperOS 桌面捷徑 denied). */
private const val PIN_CHECK_MS = 6000L

/**
 * Full-screen macro editor: Name, WHEN (triggers), IF (constraints, NOT per row, all/any), DO (steps with
 * move/enable/delete; `if` steps nest IF/THEN/ELSE recursively). Back with unsaved edits asks before discarding.
 */
class EditorPage(app: AppUi, source: Macro?) : Page(app) {
    private val isNew = source == null
    private var original: Macro = source ?: Macro(id = Engine.newId(), name = "", enabled = true, createdAt = System.currentTimeMillis())
    private val draft = EMacro.of(original)
    private var saved = !isNew
    private lateinit var sections: LinearLayout
    private lateinit var actions: LinearLayout
    private lateinit var nameField: EditText
    private lateinit var nameError: TextView
    private var scroll: ScrollView? = null
    private var seenPaired: Boolean? = null
    private var seenPerm: Boolean? = null

    private fun dirty(): Boolean = draft.toModel() != original.copy(name = original.name.trim())

    override fun build(): View {
        val rootCol = u.vertical()
        val save = u.button("Save", Btn.FILLED) { save(close = true) }.apply { contentDescription = "Save macro" }
        val title = when { isNew -> "New macro"; original.builtin != null -> "Built-in macro"; else -> "Edit macro" }
        rootCol.addView(u.topBar(title, Glyph.Kind.CLOSE, "Close editor", { if (!onBack()) app.pop() }, save), u.lp())

        val (sv, col) = u.scrollPage()
        scroll = sv
        col.addView(u.text("Name", Theme.T_SMALL, p.text, medium = true), u.lp(top = 12, bottom = 6))
        nameField = u.field("e.g. Charger in").apply {
            setText(draft.name)
            contentDescription = "Macro name"
            onText { draft.name = it; if (::nameError.isInitialized) nameError.visibility = View.GONE }
        }
        col.addView(nameField, u.lp())
        nameError = u.text("", Theme.T_SMALL, p.danger).apply { visibility = View.GONE }
        col.addView(nameError, u.lp(top = 4))

        val en = u.horizontal().apply { minimumHeight = u.dp(56) }
        val et = u.vertical()
        et.addView(u.text("Macro is on", Theme.T_BODY, p.text))
        et.addView(u.text("When off, triggers are ignored. Run now still works.", Theme.T_SMALL, p.muted))
        en.addView(et, u.lp(0, WRAP, 1f))
        en.addView(Toggle(act, p).apply {
            contentDescription = "Macro is on"
            setChecked(draft.enabled)
            onChange = { draft.enabled = it }
        })
        col.addView(en, u.lp(top = 8))
        if (original.builtin != null) {
            col.addView(u.text("Built-in macros can be changed and switched off, but not deleted.", Theme.T_SMALL, p.muted), u.lp(top = 4))
        }

        sections = u.vertical()
        col.addView(sections, u.lp())
        actions = u.vertical()
        col.addView(actions, u.lp(top = 28))
        renderSections()

        rootCol.addView(sv, LinearLayout.LayoutParams(MATCH, 0, 1f))
        return rootCol
    }

    override fun onBack(): Boolean {
        if (!dirty()) return false
        app.confirm("Discard changes?", "Your edits to this macro will be lost.", "Discard", "Keep editing") { app.pop() }
        return true
    }

    override fun onStatus() {
        val s = StatusModel.snap ?: return
        if (view != null && (s.paired != seenPaired || s.perm != seenPerm)) renderSections()
    }

    // ---------- sections ----------

    private fun renderSections() {
        if (view == null && !::sections.isInitialized) return
        val snap = StatusModel.snap
        seenPaired = snap?.paired; seenPerm = snap?.perm
        val y = scroll?.scrollY ?: 0
        sections.removeAllViews()

        sections.addView(sectionHead("When", "Any one of these starts the macro."), u.lp(top = 28, bottom = 10))
        for (t in draft.triggers) sections.addView(trigRow(t), u.lp(bottom = 8))
        if (draft.triggers.isEmpty()) sections.addView(note("No trigger yet. Without one, the macro only runs from Run now or another macro."), u.lp(bottom = 8))
        sections.addView(addButton("Add trigger", 0) {
            addItem(Kind.TRIGGER) { spec, params -> draft.triggers.add(ETrig(spec.id, params)) }
        }, u.lp())

        sections.addView(sectionHead("If", "Optional. Checked each time a trigger fires."), u.lp(top = 28, bottom = 10))
        condBlock(sections, draft.conds, { draft.condMode }, { draft.condMode = it }, 0, "Add condition")

        sections.addView(sectionHead("Do", "Runs in order, top to bottom."), u.lp(top = 28, bottom = 10))
        stepList(sections, draft.steps, 0)
        sections.addView(addButton("Add action", 0) {
            addItem(Kind.ACTION) { spec, params -> draft.steps.add(EStep(spec.id, params)) }
        }, u.lp())

        renderActions()
        scroll?.post { scroll?.scrollTo(0, y) }
    }

    private fun renderActions() {
        actions.removeAllViews()
        actions.addView(u.button("Run now", Btn.TONAL, Glyph.Kind.PLAY) { withSaved { run() } }.apply {
            contentDescription = "Run this macro now"
        }, u.lp(bottom = 8))
        if (draft.triggers.any { it.type == "shortcut" }) {
            actions.addView(u.button("Add to home screen", Btn.TONAL, Glyph.Kind.HOME) { withSaved { pin() } }, u.lp(bottom = 8))
        }
        // Phase 2 (actions lane): home-screen widget + Quick Settings tile helpers.
        if (draft.triggers.any { it.type == "widget" }) {
            actions.addView(u.button("Add widget", Btn.TONAL, Glyph.Kind.HOME) { withSaved { pinWidget() } }.apply {
                contentDescription = "Add a home-screen widget that runs this macro"
            }, u.lp(bottom = 8))
        }
        val tileTrig = draft.triggers.firstOrNull { it.type == "qs_tile" }
        if (tileTrig != null && android.os.Build.VERSION.SDK_INT >= 33) {
            val slot = com.lulabs.fastmoor.engine.TileSlots.parse(tileTrig.params["slot"])
            actions.addView(u.button("Add tile $slot to Quick Settings", Btn.TONAL, Glyph.Kind.BOLT) { withSaved { addTile(slot) } }, u.lp(bottom = 8))
        }
        if (original.builtin == null && saved) {
            actions.addView(u.button("Delete macro", Btn.DANGER, Glyph.Kind.DELETE) { deleteMacro() }.apply {
                gravity = Gravity.CENTER
            }, u.lp())
        }
    }

    private fun sectionHead(title: String, caption: String): View = u.vertical().apply {
        addView(u.label(title, p.accentText))
        addView(u.text(caption, Theme.T_SMALL, p.muted), u.lp(top = 2))
    }

    private fun note(s: String): View = u.text(s, Theme.T_SMALL, p.muted).apply { setPadding(u.dp(2), 0, u.dp(2), 0) }

    private fun addButton(label: String, depth: Int, onClick: () -> Unit): View =
        if (depth == 0) u.button(label, Btn.OUTLINE, Glyph.Kind.PLUS, onClick)
        else u.button(label, Btn.TEXT, Glyph.Kind.PLUS, onClick).apply { gravity = Gravity.CENTER_VERTICAL or Gravity.START }

    private fun rowBg(depth: Int) = if (depth % 2 == 0) p.surface else p.surface2

    private fun rowCard(depth: Int, onClick: (() -> Unit)?): LinearLayout = u.card(rowBg(depth), 12, onClick)

    /** Summary + secondary line + requirement badges. */
    private fun rowTexts(summary: String, spec: TypeSpec?, on: Boolean = true): LinearLayout {
        val v = u.vertical()
        v.addView(u.text(summary, Theme.T_BODY, if (on) p.text else p.muted))
        val sub = when {
            spec == null -> "Unknown type"
            spec.title == summary -> spec.category
            else -> "${spec.category} · ${spec.title}"
        }
        v.addView(u.text(sub, Theme.T_SMALL, p.muted), u.lp(top = 2))
        val snap = StatusModel.snap
        val badges = u.horizontal()
        if (!on) badges.addView(u.badge("Off", Tone.NEUTRAL), u.lp(WRAP, WRAP, end = 6))
        if (spec != null && snap != null) {
            for (n in spec.needs) NeedUi.rowBadge(u, act, n, snap)?.let { badges.addView(it, u.lp(WRAP, WRAP, end = 6)) }
        }
        if (badges.childCount > 0) v.addView(badges, u.lp(top = 6))
        return v
    }

    private fun trigRow(t: ETrig): View {
        val spec = Registry.find(Kind.TRIGGER, t.type)
        val summary = Registry.summary(Kind.TRIGGER, t.type, t.params)
        val c = rowCard(0) { editItem(Kind.TRIGGER, spec, t.params) { t.params = it } }
        c.contentDescription = "Trigger: $summary. Edit."
        val r = u.horizontal(center = false)
        r.addView(rowTexts(summary, spec), u.lp(0, WRAP, 1f, top = 2))
        r.addView(u.iconButton(Glyph.Kind.DELETE, "Remove trigger: $summary") { draft.triggers.remove(t); renderSections() })
        c.addView(r, u.lp())
        return c
    }

    private fun condBlock(container: LinearLayout, list: MutableList<ECond>, getMode: () -> String, setMode: (String) -> Unit, depth: Int, addLabel: String) {
        if (list.size >= 2) {
            container.addView(Segmented(act, u, listOf("all" to "All must be true", "any" to "Any can be true"), getMode()) {
                setMode(it); renderSections()
            }, u.lp(bottom = 8))
        }
        for (c in list) container.addView(condRow(c, list, depth), u.lp(bottom = 8))
        if (list.isEmpty() && depth == 0) container.addView(note("No conditions: the actions run every time a trigger fires."), u.lp(bottom = 8))
        container.addView(addButton(addLabel, depth) {
            addItem(Kind.CONSTRAINT) { spec, params -> list.add(ECond(spec.id, params, false)) }
        }, u.lp(if (depth == 0) MATCH else WRAP, WRAP))
    }

    private fun condRow(c: ECond, list: MutableList<ECond>, depth: Int): View {
        val spec = Registry.find(Kind.CONSTRAINT, c.type)
        val summary = Registry.summary(Kind.CONSTRAINT, c.type, c.params)
        val card = rowCard(depth) { editItem(Kind.CONSTRAINT, spec, c.params) { c.params = it } }
        card.contentDescription = "Condition: ${if (c.negate) "not " else ""}$summary. Edit."
        val r = u.horizontal(center = false)
        r.addView(notPill(c), u.lp(WRAP, WRAP, end = 10))
        r.addView(rowTexts(summary, spec), u.lp(0, WRAP, 1f, top = 2))
        r.addView(u.iconButton(Glyph.Kind.DELETE, "Remove condition: $summary") { list.remove(c); renderSections() })
        card.addView(r, u.lp())
        return card
    }

    /** "NOT" toggle pill: 48dp touch height around a 30dp visible pill. */
    private fun notPill(c: ECond): View {
        val t = object : TextView(act) {
            override fun getAccessibilityClassName(): CharSequence = "android.widget.ToggleButton"
            override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
                super.onInitializeAccessibilityNodeInfo(info)
                info.isCheckable = true
                info.isChecked = c.negate
            }
        }
        t.text = "NOT"
        t.textSize = Theme.T_LABEL
        t.typeface = u.medium
        t.letterSpacing = 0.06f
        t.gravity = Gravity.CENTER
        t.minWidth = u.dp(56)
        t.minHeight = u.dp(Theme.TOUCH)
        t.setPadding(u.dp(10), 0, u.dp(10), 0)
        t.contentDescription = "Invert condition (NOT)"
        val pill = if (c.negate) u.rounded(p.accent, 15f) else u.rounded(Color.TRANSPARENT, 15f, p.outline, 1)
        t.background = android.graphics.drawable.InsetDrawable(u.ripple(pill, 15f, if (c.negate) p.rippleOnAccent else p.ripple), 0, u.dp(9), 0, u.dp(9))
        t.setTextColor(if (c.negate) p.onAccent else p.muted)
        t.isClickable = true
        t.isFocusable = true
        t.setOnClickListener { c.negate = !c.negate; renderSections() }
        return t
    }

    private fun stepList(container: LinearLayout, list: MutableList<EStep>, depth: Int) {
        if (list.isEmpty()) container.addView(note(if (depth == 0) "No actions yet." else "Nothing here yet."), u.lp(bottom = 8))
        list.forEachIndexed { i, s -> container.addView(stepRow(s, list, i, depth), u.lp(bottom = 8)) }
    }

    private fun stepRow(s: EStep, list: MutableList<EStep>, i: Int, depth: Int): View {
        val spec = Registry.find(Kind.ACTION, s.type)
        val isIf = s.type == "if"
        val summary = ModelText.stepText(s.toModel())
        val c = rowCard(depth, if (isIf) null else ({ editItem(Kind.ACTION, spec, s.params) { s.params = it } }))
        c.contentDescription = if (isIf) null else "Action ${i + 1}: $summary. Edit."
        val top = u.horizontal(center = false)
        top.addView(u.text("${i + 1}", Theme.T_LABEL, p.muted, medium = true).apply {
            minWidth = u.dp(18); setPadding(0, u.dp(3), 0, 0)
        }, u.lp(WRAP, WRAP, end = 6))
        val texts = rowTexts(summary, spec, s.enabled)
        top.addView(texts, u.lp(0, WRAP, 1f))
        top.addView(Toggle(act, p).apply {
            contentDescription = "Action ${i + 1} is on"
            setChecked(s.enabled)
            onChange = { on ->
                s.enabled = on
                (texts.getChildAt(0) as? TextView)?.setTextColor(if (on) p.text else p.muted)
            }
        }, u.lp(WRAP, WRAP, start = 4))
        c.addView(top, u.lp())

        val tools = u.horizontal()
        tools.addView(u.flex())
        val up = u.iconButton(Glyph.Kind.UP, "Move action ${i + 1} up") { move(list, i, i - 1) }
        val down = u.iconButton(Glyph.Kind.DOWN, "Move action ${i + 1} down") { move(list, i, i + 1) }
        u.setEnabledLook(up, i > 0)
        u.setEnabledLook(down, i < list.size - 1)
        tools.addView(up)
        tools.addView(down)
        tools.addView(u.iconButton(Glyph.Kind.DELETE, "Delete action ${i + 1}: $summary") {
            if (isIf && (s.conds.isNotEmpty() || s.then.isNotEmpty() || s.otherwise.isNotEmpty())) {
                app.confirm("Delete this If block?", "Its conditions and the actions inside it are deleted too.", "Delete") { list.remove(s); renderSections() }
            } else { list.remove(s); renderSections() }
        })
        c.addView(tools, u.lp())
        if (isIf) c.addView(ifBlock(s, depth + 1), u.lp(top = 2))
        return c
    }

    private fun ifBlock(s: EStep, depth: Int): View {
        val outer = u.horizontal(center = false)
        outer.addView(View(act).apply { background = u.rounded(p.accent, 1f) }, LinearLayout.LayoutParams(u.dp(3), MATCH))
        val b = u.vertical().apply { setPadding(u.dp(10), 0, 0, 0) }
        b.addView(u.label("If", p.accentText), u.lp(top = 2, bottom = 6))
        condBlock(b, s.conds, { s.condMode }, { s.condMode = it }, depth, "Add condition to If")
        b.addView(u.label("Then", p.accentText), u.lp(top = 12, bottom = 6))
        stepList(b, s.then, depth)
        b.addView(addButton("Add action to Then", depth) {
            addItem(Kind.ACTION) { spec, params -> s.then.add(EStep(spec.id, params)) }
        }, u.lp(WRAP, WRAP))
        b.addView(u.label("Else", p.accentText), u.lp(top = 12, bottom = 6))
        stepList(b, s.otherwise, depth)
        b.addView(addButton("Add action to Else", depth) {
            addItem(Kind.ACTION) { spec, params -> s.otherwise.add(EStep(spec.id, params)) }
        }, u.lp(WRAP, WRAP))
        outer.addView(b, u.lp(0, WRAP, 1f))
        return outer
    }

    private fun move(list: MutableList<EStep>, from: Int, to: Int) {
        if (to < 0 || to >= list.size) return
        val s = list.removeAt(from)
        list.add(to, s)
        renderSections()
    }

    // ---------- add / edit ----------

    private fun knownVars(): Set<String> {
        val out = LinkedHashSet<String>()
        fun walk(steps: List<EStep>) {
            for (s in steps) {
                if (s.type == "set_var") s.params["name"]?.takeIf { it.isNotBlank() }?.let { out.add(it) }
                s.params["save_to"]?.takeIf { it.isNotBlank() }?.let { out.add(it) }
                walk(s.then); walk(s.otherwise)
            }
        }
        walk(draft.steps)
        return out
    }

    private fun addItem(kind: Kind, onAdd: (TypeSpec, MutableMap<String, String>) -> Unit) {
        app.push(TypePickerPage(app, kind) { spec ->
            if (spec.params.isEmpty()) {
                onAdd(spec, LinkedHashMap())
                renderSections()
                app.pop()
            } else {
                app.replaceTop(ParamFormPage(app, kind, spec, Registry.defaults(spec), true, knownVars()) { params ->
                    onAdd(spec, LinkedHashMap(params))
                    renderSections()
                })
            }
        })
    }

    private fun editItem(kind: Kind, spec: TypeSpec?, params: Map<String, String>, apply: (MutableMap<String, String>) -> Unit) {
        if (spec == null) { app.toast("This item's type isn't known to this version of Fastmoor."); return }
        app.push(ParamFormPage(app, kind, spec, params, false, knownVars()) { np ->
            apply(LinkedHashMap(np))
            renderSections()
        })
    }

    // ---------- save / run / pin / delete ----------

    private fun save(close: Boolean): Boolean {
        val name = draft.name.trim()
        if (name.isEmpty()) {
            nameError.text = "Give the macro a name."
            nameError.visibility = View.VISIBLE
            nameField.requestFocus()
            scroll?.smoothScrollTo(0, 0)
            return false
        }
        val m = draft.toModel()
        Engine.save(act, m)
        original = m
        saved = true
        if (close) {
            app.toast("Saved “${m.name}”")
            app.pop()
        } else renderActions()
        return true
    }

    /** Run now / pin act on the stored macro, so save first when there are unsaved edits. */
    private fun withSaved(then: () -> Unit) {
        if (saved && !dirty()) { then(); return }
        app.confirm("Save changes first?", "This uses the saved version of the macro.", "Save") { if (save(close = false)) then() }
    }

    private fun run() {
        Engine.runNow(act, original.id, "manual")
        app.toast("Running “${original.name}”")
    }

    private fun pin() {
        // 0.2.1: on Xiaomi / HyperOS a denied 桌面捷徑 drops the shortcut silently, so say how to allow it instead.
        if (com.lulabs.fastmoor.util.Oem.shortcutAllowed(act) == false) {
            app.log("SHORTCUT_PIN_BLOCKED", "why" to "oem_permission")
            shortcutPermissionDialog(widget = false)
            return
        }
        val ok = try { Engine.pinShortcut(act, original.id) } catch (_: Exception) { false }
        if (ok) app.toast("Check your home screen to place the shortcut.")
        else app.toast("Your home screen app couldn't add the shortcut.", long = true)
    }

    private fun pinWidget() {
        val c = act.applicationContext
        val before = try { com.lulabs.fastmoor.FastmoorWidgets.allIds(c).toSet() } catch (_: Exception) { emptySet() }
        val allowed = com.lulabs.fastmoor.util.Oem.shortcutAllowed(c)
        val ok = try { com.lulabs.fastmoor.FastmoorWidgets.requestPin(act, original.id, wide = true) } catch (_: Exception) { false }
        app.log("WIDGET_PIN_REQUEST", "ok" to ok, "oem_shortcut" to (allowed?.toString() ?: "unknown"))
        if (!ok) {
            app.toast("Your home screen app can't add widgets from here. Long-press the home screen › Widgets › Fastmoor.", long = true)
            return
        }
        // 0.2.1: HyperOS answers "ok" and then drops the widget when 桌面捷徑 is denied (seen in device testing).
        if (allowed == false) {
            app.log("WIDGET_PIN_BLOCKED", "why" to "oem_permission")
            shortcutPermissionDialog(widget = true)
            return
        }
        app.toast("Android will ask you to add it to your home screen.")
        val pauses0 = app.pauses
        app.main.postDelayed({
            if (act.isDestroyed || !app.resumed) return@postDelayed // the add sheet is still up, or the user left
            val added = try { com.lulabs.fastmoor.FastmoorWidgets.allIds(c).any { it !in before } } catch (_: Exception) { true }
            if (added) return@postDelayed
            if (com.lulabs.fastmoor.util.Oem.isXiaomi) {
                app.log("WIDGET_PIN_BLOCKED", "why" to "no_widget_after_${PIN_CHECK_MS / 1000}s")
                shortcutPermissionDialog(widget = true)
            } else if (app.pauses == pauses0) {
                // No add sheet ever covered Fastmoor and no widget appeared: the launcher ignored the request.
                app.log("WIDGET_PIN_BLOCKED", "why" to "no_sheet")
                app.toast("Your home screen app didn't add the widget. Long-press the home screen › Widgets › Fastmoor.", long = true)
            }
        }, PIN_CHECK_MS)
    }

    /** Xiaomi / HyperOS: explain 桌面捷徑 and open Fastmoor's permission page (App info as the fallback). */
    private fun shortcutPermissionDialog(widget: Boolean) {
        val what = if (widget) "widget" else "shortcut"
        val again = if (widget) "Add widget" else "Add to home screen"
        app.confirm("Allow home screen ${what}s",
            "This phone blocks home screen widgets and shortcuts from apps installed from a file, so the $what wasn't added.\n\n" +
                "Allow it in Fastmoor's settings:\n${com.lulabs.fastmoor.util.Oem.SHORTCUT_PATH}\n\nThen tap $again again.",
            "Open permissions", no = "Not now") {
            app.log("OEM_PERM_OPEN", "what" to what)
            val details = com.lulabs.fastmoor.util.Oem.appDetails(act)
            app.startSafely(com.lulabs.fastmoor.util.Oem.permEditor(act) ?: details, details)
        }
    }

    private fun addTile(slot: Int) {
        val ok = com.lulabs.fastmoor.FastmoorTiles.requestAdd(act, slot) { m -> app.toast(m) }
        if (!ok) app.toast("Add it from the Quick Settings edit screen.")
    }

    private fun deleteMacro() {
        app.confirm("Delete “${original.name}”?", "This can't be undone.", "Delete") {
            Engine.delete(act, original.id)
            app.toast("Deleted “${original.name}”")
            app.pop()
        }
    }
}
