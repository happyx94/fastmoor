package com.lulabs.fastmoor.ui

import android.app.AlertDialog
import android.content.Intent
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.lulabs.fastmoor.R
import com.lulabs.fastmoor.engine.Engine
import com.lulabs.fastmoor.engine.Macro
import com.lulabs.fastmoor.engine.MacroCodec
import com.lulabs.fastmoor.util.Json
import com.lulabs.fastmoor.core.EventLog
import com.lulabs.fastmoor.engine.Need

/** Macros tab: brand header + status chip, the built-in keeper card, user macros (or templates when empty). */
class MacrosPage(app: AppUi) : Page(app) {
    private lateinit var chipHolder: FrameLayout
    private lateinit var keeperToggle: Toggle
    private lateinit var keeperLine: TextView
    private lateinit var list: LinearLayout
    private lateinit var countLabel: TextView

    override fun build(): View {
        val (scroll, col) = u.scrollPage()

        // Header: mark tile, name, live chip.
        val header = u.horizontal().apply { setPadding(0, u.dp(12), 0, u.dp(4)) }
        val tile = FrameLayout(act).apply {
            background = u.rounded(p.markTile, 14f)
            addView(ImageView(act).apply {
                setImageResource(R.drawable.ic_fastmoor_mark)
                scaleType = ImageView.ScaleType.FIT_CENTER
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }, FrameLayout.LayoutParams(u.dp(38), u.dp(38), Gravity.CENTER))
        }
        header.addView(tile, u.lp(u.dp(52), u.dp(52), end = 12))
        val titles = u.vertical()
        titles.addView(u.title("Fastmoor", Theme.T_DISPLAY))
        chipHolder = FrameLayout(act)
        titles.addView(chipHolder, u.lp(WRAP, WRAP))
        header.addView(titles, u.lp(0, WRAP, 1f))
        col.addView(header, u.lp(bottom = 8))

        // Built-in keeper card.
        val keeper = u.card(p.accentContainer) { openKeeper() }
        val krow = u.horizontal()
        val kt = u.vertical()
        kt.addView(u.label("Built-in macro", p.accentText))
        kt.addView(u.text("Keep Wireless debugging on", Theme.T_HEAD, p.text, medium = true), u.lp(top = 2))
        krow.addView(kt, u.lp(0, WRAP, 1f))
        keeperToggle = Toggle(act, p).apply {
            contentDescription = "Keep Wireless debugging on"
            setChecked(Engine.keeperEnabled(act))
            onChange = { on -> setKeeper(on) }
        }
        krow.addView(keeperToggle, u.lp(WRAP, WRAP, start = 8))
        keeper.addView(krow, u.lp())
        keeperLine = u.text("", Theme.T_SMALL, p.text)
        keeper.addView(keeperLine, u.lp(top = 6))
        keeper.addView(u.text("Turns it back on after restarts, network changes and every 15 minutes.", Theme.T_SMALL, p.text), u.lp(top = 4))
        val kActions = u.horizontal()
        kActions.addView(u.flex())
        kActions.addView(u.button("Check now", Btn.TEXT, Glyph.Kind.REFRESH) { runKeeperNow() }.apply {
            contentDescription = "Check Wireless debugging now"
        })
        keeper.addView(kActions, u.lp(top = 4))
        col.addView(keeper, u.lp(top = 8, bottom = 20))

        // User macros.
        val sec = u.horizontal()
        val st = u.vertical()
        st.addView(u.title("Your macros", Theme.T_HEAD))
        countLabel = u.text("", Theme.T_SMALL, p.muted)
        st.addView(countLabel)
        sec.addView(st, u.lp(0, WRAP, 1f))
        sec.addView(u.button("New macro", Btn.FILLED, Glyph.Kind.PLUS) { app.push(EditorPage(app, null)) })
        col.addView(sec, u.lp(bottom = 4))
        val io = u.horizontal()
        io.addView(u.flex())
        io.addView(u.button("Import", Btn.TEXT, Glyph.Kind.DOWN) { importDialog() }.apply { contentDescription = "Import macros" })
        io.addView(u.button("Export", Btn.TEXT, Glyph.Kind.UP) { exportAll() }.apply { contentDescription = "Export macros" }, u.lp(WRAP, WRAP, start = 4))
        col.addView(io, u.lp(bottom = 8))

        list = u.vertical()
        col.addView(list, u.lp())

        fillList()
        updateStatus()
        return scroll
    }

    override fun onShow() { if (view != null) { keeperToggle.setChecked(Engine.keeperEnabled(act)); fillList() } }
    override fun onMacros() { if (view != null) { keeperToggle.setChecked(Engine.keeperEnabled(act)); updateStatus(); fillList() } }
    private var listPaired: Boolean? = null
    override fun onStatus() {
        if (view == null) return
        updateStatus()
        if (StatusModel.snap?.paired != listPaired) fillList()
    }

    private fun keeperMacro(): Macro? = Engine.macros(act).firstOrNull { it.builtin == Macro.BUILTIN_KEEP_ADB_WIFI }

    private fun openKeeper() {
        val m = keeperMacro()
        if (m != null) app.push(EditorPage(app, m)) else app.toast("The built-in macro isn't loaded yet.")
    }

    private fun setKeeper(on: Boolean) {
        Engine.setKeeperEnabled(act, on)
        app.log(if (on) "KEEPER_ON" else "KEEPER_OFF", "via" to "ui")
        if (on) Engine.fire(act, "adb_wifi_off", mapOf("source" to "keeper_on"))
        updateStatus()
        StatusModel.refreshSoon(act, slow = true, delayMs = 1500)
    }

    private fun runKeeperNow() {
        val m = keeperMacro()
        if (m == null) { app.toast("The built-in macro isn't loaded yet."); return }
        Engine.runNow(act, m.id, "manual")
        app.toast("Checking Wireless debugging…")
        StatusModel.refreshSoon(act, slow = true, delayMs = 2500)
    }

    private fun updateStatus() {
        val s = StatusModel.snap
        val (chipText, tone) = StatusModel.chip(s)
        chipHolder.removeAllViews()
        chipHolder.addView(u.statusChip(chipText, tone) { app.selectTab(AppUi.TAB_STATUS) }.apply {
            contentDescription = "Status: $chipText. Open Status."
        }, FrameLayout.LayoutParams(WRAP, WRAP))
        val (line, lt) = StatusModel.keeperLine(s, Engine.keeperEnabled(act))
        keeperLine.text = line
        keeperLine.setTextColor(when (lt) { Tone.BAD -> p.danger; Tone.WARN -> p.warn; else -> p.text })
        keeperLine.typeface = if (lt == Tone.BAD || lt == Tone.WARN) u.medium else u.regular
        // warn/danger text on the accent container is not a checked pair; show those lines in a badge instead.
        if (lt == Tone.BAD || lt == Tone.WARN) {
            keeperLine.setTextColor(u.toneOnBg(lt))
            keeperLine.background = u.rounded(u.toneBg(lt), 8f)
            keeperLine.setPadding(u.dp(8), u.dp(4), u.dp(8), u.dp(4))
        } else {
            keeperLine.background = null
            keeperLine.setPadding(0, 0, 0, 0)
        }
    }

    private fun fillList() {
        list.removeAllViews()
        val macros = Engine.macros(act).filter { it.builtin != Macro.BUILTIN_KEEP_ADB_WIFI }
        countLabel.text = when (macros.size) {
            0 -> "When something happens → check conditions → do actions."
            1 -> "1 macro · ${macros.count { it.enabled }} on"
            else -> "${macros.size} macros · ${macros.count { it.enabled }} on"
        }
        if (macros.isEmpty()) { listPaired = StatusModel.snap?.paired; list.addView(emptyState(), u.lp()); return }
        val paired = StatusModel.snap?.paired
        listPaired = paired
        for (m in macros) list.addView(macroCard(m, paired), u.lp(bottom = Theme.GAP))
    }

    private fun macroCard(m: Macro, paired: Boolean?): View {
        val c = u.card { app.push(EditorPage(app, m)) }
        c.contentDescription = null
        val top = u.horizontal(center = false)
        val texts = u.vertical()
        texts.addView(u.text(m.name.ifBlank { "Untitled macro" }, Theme.T_HEAD, p.text, medium = true).apply {
            maxLines = 2; ellipsize = TextUtils.TruncateAt.END
        })
        texts.addView(u.text(ModelText.triggerLine(m), Theme.T_SMALL, p.muted).apply { maxLines = 2; ellipsize = TextUtils.TruncateAt.END }, u.lp(top = 2))
        top.addView(texts, u.lp(0, WRAP, 1f))
        top.addView(Toggle(act, p).apply {
            contentDescription = "Enable ${m.name}"
            setChecked(m.enabled)
            onChange = { on -> Engine.setEnabled(act, m.id, on); app.main.postDelayed({ fillList() }, 200) }
        }, u.lp(WRAP, WRAP, start = 8))
        c.addView(top, u.lp())

        val bottom = u.horizontal()
        val n = ModelText.stepCount(m.steps)
        bottom.addView(u.text(if (n == 1) "1 action" else "$n actions", Theme.T_SMALL, p.muted), u.lp(WRAP, WRAP, end = 8))
        if (!m.enabled) bottom.addView(u.badge("Off", Tone.NEUTRAL), u.lp(WRAP, WRAP, end = 6))
        if (paired == false && ModelText.needs(m, Need.ADB)) bottom.addView(u.badge("Needs pairing", Tone.WARN), u.lp(WRAP, WRAP, end = 6))
        bottom.addView(u.flex())
        bottom.addView(u.button("Run", Btn.TONAL, Glyph.Kind.PLAY) {
            Engine.runNow(act, m.id, "manual")
            app.toast("Running “${m.name}”")
        }.apply { contentDescription = "Run ${m.name}" })
        c.addView(bottom, u.lp(top = 10))
        return c
    }

    private fun emptyState(): View {
        val c = u.card()
        c.addView(u.text("No macros yet", Theme.T_HEAD, p.text, medium = true))
        c.addView(u.text("Start from a template, or tap New macro to build your own: WHEN a trigger fires, IF the conditions hold, DO the actions.",
            Theme.T_SMALL, p.muted), u.lp(top = 4, bottom = 12))
        c.addView(u.label("Templates"), u.lp(bottom = 8))
        Templates.all.forEachIndexed { i, t ->
            val row = u.horizontal().apply {
                background = u.ripple(u.rounded(p.surface2, 12f), 12f)
                setPadding(u.dp(14), u.dp(12), u.dp(6), u.dp(12))
                minimumHeight = u.dp(64)
                isClickable = true; isFocusable = true
                contentDescription = "Add template: ${t.title}"
                setOnClickListener { addTemplate(t) }
            }
            val tx = u.vertical()
            tx.addView(u.text(t.title, Theme.T_BODY, p.text, medium = true))
            tx.addView(u.text(t.detail, Theme.T_SMALL, p.muted), u.lp(top = 2))
            row.addView(tx, u.lp(0, WRAP, 1f))
            row.addView(u.text("Add", 15f, p.accentText, medium = true).apply {
                setCompoundDrawablesRelative(Glyph(Glyph.Kind.PLUS, p.accentText, sizePx = u.dp(18)).apply { setBounds(0, 0, u.dp(18), u.dp(18)) }, null, null, null)
                compoundDrawablePadding = u.dp(4)
                setPadding(u.dp(8), 0, u.dp(8), 0)
            })
            c.addView(row, u.lp(bottom = if (i < Templates.all.size - 1) 8 else 0))
        }
        return c
    }

    private fun addTemplate(t: Templates.T) {
        val m = t.make()
        Engine.save(act, m)
        app.toast("Added “${m.name}”")
        fillList()
    }

    /** Export every macro (built-in keeper included, so its settings travel too) + variables as JSON: clipboard + share sheet. */
    private fun exportAll() {
        val json = MacroCodec.encodeAll(Engine.macros(act), Engine.vars(act))
        app.copy(json, "Macros copied as JSON", sensitive = true)
        try {
            act.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("application/json")
                .putExtra(Intent.EXTRA_SUBJECT, "Fastmoor macros").putExtra(Intent.EXTRA_TEXT, json), "Export Fastmoor macros"))
        } catch (_: Exception) {}
    }

    /** Paste JSON from Export (or one macro object); macros with the same id are replaced, built-ins keep their id. */
    private fun importDialog() {
        val field = u.field("Paste exported JSON here", mono = true, multiline = true).apply { minLines = 4; maxLines = 10 }
        val clip = act.getSystemService(android.content.ClipboardManager::class.java)?.primaryClip
        clip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(act)?.toString()?.trim()?.takeIf { it.startsWith("{") }?.let { field.setText(it) }
        val box = FrameLayout(act).apply { setPadding(u.dp(20), u.dp(8), u.dp(20), 0); addView(field) }
        AlertDialog.Builder(act, p.dialogTheme).setTitle("Import macros").setView(box)
            .setPositiveButton("Import") { _, _ -> doImport(field.text.toString()) }
            .setNegativeButton("Cancel", null).show()
    }

    private fun doImport(text: String) {
        val t = text.trim()
        val decoded = try {
            val root = Json.parse(t) as? Map<*, *> ?: throw IllegalArgumentException("not a JSON object")
            if (root.containsKey("macros")) MacroCodec.decodeAll(t) else MacroCodec.Decoded(listOf(MacroCodec.macroFromMap(root)), emptyMap())
        } catch (e: Exception) { app.toast("That isn't Fastmoor macro JSON (${e.message ?: "parse error"})", long = true); return }
        val existing = Engine.macros(act)
        var n = 0
        for (m0 in decoded.macros) {
            // Only known built-ins keep their flag (an unknown one would make the macro undeletable).
            val known = m0.builtin == Macro.BUILTIN_KEEP_ADB_WIFI
            val m1 = if (m0.builtin != null && !known) m0.copy(builtin = null) else m0
            val m = if (known) existing.firstOrNull { it.builtin == m1.builtin }?.let { m1.copy(id = it.id) } ?: m1.let { if (it.id.isBlank()) it.copy(id = Engine.newId()) else it }
                else if (m1.id.isBlank()) m1.copy(id = Engine.newId()) else m1
            Engine.save(act, m); n++
        }
        for ((k, v) in decoded.vars) Engine.setVar(act, k, v)
        EventLog.add(act, "MACROS_IMPORTED", "count" to n, "vars" to decoded.vars.size)
        app.toast("Imported $n macro${if (n == 1) "" else "s"}" + if (decoded.vars.isNotEmpty()) " and ${decoded.vars.size} variables" else "")
        fillList()
    }
}
