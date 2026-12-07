package com.lulabs.fastmoor

import android.app.Activity
import android.appwidget.AppWidgetManager
import com.lulabs.fastmoor.core.EventLog
import android.content.Intent
import android.os.Bundle
import android.text.TextUtils
import android.view.View
import android.view.WindowInsetsController
import android.widget.FrameLayout
import android.widget.LinearLayout
import com.lulabs.fastmoor.engine.Engine
import com.lulabs.fastmoor.engine.Kind
import com.lulabs.fastmoor.engine.Macro
import com.lulabs.fastmoor.engine.Registry
import com.lulabs.fastmoor.ui.Btn
import com.lulabs.fastmoor.ui.Glyph
import com.lulabs.fastmoor.ui.MATCH
import com.lulabs.fastmoor.ui.Pal
import com.lulabs.fastmoor.ui.Theme
import com.lulabs.fastmoor.ui.Tone
import com.lulabs.fastmoor.ui.Ui
import com.lulabs.fastmoor.ui.WRAP

/**
 * Widget configure activity (programmatic UI, same palette as the app): pick the macro a home-screen widget runs.
 * Launched by the launcher when the widget is placed or reconfigured, and by tapping an unbound widget.
 * A widget the pin callback has just bound (some launchers still open the configure activity for a pinned widget)
 * gets RESULT_OK at once, without a second prompt; leaving the picker while the widget is bound to a macro that exists
 * (reconfigure, or a pin that landed while the picker was open) also returns RESULT_OK, so Cancel never removes it.
 */
class WidgetConfigActivity : Activity() {
    private var widgetId = AppWidgetManager.INVALID_APPWIDGET_ID
    private var picked = false
    private var ours = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        widgetId = intent?.getIntExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, AppWidgetManager.INVALID_APPWIDGET_ID) ?: AppWidgetManager.INVALID_APPWIDGET_ID
        setResult(RESULT_CANCELED, Intent().putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, widgetId))
        if (widgetId == AppWidgetManager.INVALID_APPWIDGET_ID) { finish(); return }
        // Exported (launchers start it): only bind ids that really are Fastmoor widgets (review P2).
        if (widgetId !in FastmoorWidgets.allIds(this)) { EventLog.add(this, "WIDGET_CONFIG_IGNORED", "id" to widgetId); finish(); return }
        ours = true
        Engine.init(applicationContext)
        // Pin callback won the race: the widget is already bound, so accept the placement instead of asking again.
        if (FastmoorWidgets.pinnedRecently(this, widgetId) && boundToExisting()) {
            EventLog.add(this, "WIDGET_CONFIG_SKIPPED", "id" to widgetId, "reason" to "pinned")
            setResult(RESULT_OK, Intent().putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, widgetId))
            finish(); return
        }
        setContentView(build())
    }

    private fun boundToExisting(): Boolean = FastmoorWidgets.boundMacro(this, widgetId)?.let { Engine.get(this, it) } != null

    override fun finish() {
        // Cancel / Back on a widget that is bound to a real macro keeps it (RESULT_CANCELED would make the launcher drop it).
        if (ours && !picked && boundToExisting()) setResult(RESULT_OK, Intent().putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, widgetId))
        super.finish()
    }

    private fun build(): View {
        val p = Pal(Theme.isDark(this))
        val u = Ui(this, p)
        window.statusBarColor = p.bg
        window.navigationBarColor = p.bg
        val light = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
        try { window.insetsController?.setSystemBarsAppearance(if (p.dark) 0 else light, light) } catch (_: Exception) {}

        val root = u.vertical().apply { setBackgroundColor(p.bg) }
        root.addView(u.topBar("Choose a macro", Glyph.Kind.CLOSE, "Cancel", { finish() }), u.lp())
        val (sv, col) = u.scrollPage()
        col.addView(u.text("Tapping this widget runs the macro you pick. Its conditions are still checked.", Theme.T_BODY, p.text), u.lp(top = 12, bottom = 12))
        val current = FastmoorWidgets.boundMacro(this, widgetId)
        val macros = Engine.macros(this).sortedWith(compareBy<Macro>({ it.builtin != null }, { !it.triggers.any { t -> t.type == "widget" } }, { it.name.lowercase() }))
        if (macros.isEmpty()) {
            col.addView(u.text("No macros yet. Make one in Fastmoor, then add the widget again.", Theme.T_BODY, p.muted), u.lp(top = 8))
            col.addView(u.button("Open Fastmoor", Btn.FILLED) {
                startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK).putExtra("tab", "macros"))
                finish()
            }, u.lp(WRAP, WRAP, top = 12))
        }
        val card = u.card(padDp = 0).apply { clipToOutline = true }
        macros.forEachIndexed { i, m ->
            if (i > 0) card.addView(u.divider())
            card.addView(row(u, p, m, m.id == current), u.lp())
        }
        if (macros.isNotEmpty()) col.addView(card, u.lp())
        root.addView(sv, LinearLayout.LayoutParams(MATCH, 0, 1f))
        return FrameLayout(this).apply { setBackgroundColor(p.bg); addView(root, FrameLayout.LayoutParams(MATCH, MATCH)) }
    }

    private fun row(u: Ui, p: Pal, m: Macro, isCurrent: Boolean): View {
        val first = m.triggers.firstOrNull()?.let { Registry.summary(Kind.TRIGGER, it.type, it.params) }
        val sub = when {
            m.triggers.any { it.type == "widget" } -> "Has a widget trigger"
            first != null -> "Also runs: $first"
            else -> "${m.steps.size} action${if (m.steps.size == 1) "" else "s"}"
        }
        val r = u.horizontal().apply {
            minimumHeight = u.dp(64)
            setPadding(u.dp(14), u.dp(12), u.dp(8), u.dp(12))
            background = u.ripple(null, 0f)
            isClickable = true; isFocusable = true
            contentDescription = "${m.name}. $sub${if (!m.enabled) ". Turned off" else ""}${if (isCurrent) ". Current choice" else ""}"
            setOnClickListener { pick(m) }
        }
        val tx = u.vertical()
        tx.addView(u.text(m.name.ifBlank { "Untitled macro" }, Theme.T_BODY, p.text, medium = true).apply { maxLines = 2; ellipsize = TextUtils.TruncateAt.END })
        tx.addView(u.text(sub, Theme.T_SMALL, p.muted).apply { maxLines = 2; ellipsize = TextUtils.TruncateAt.END }, u.lp(top = 2))
        val badges = u.horizontal()
        if (isCurrent) badges.addView(u.badge("Current", Tone.OK), u.lp(WRAP, WRAP, end = 6))
        if (!m.enabled) badges.addView(u.badge("Off", Tone.NEUTRAL), u.lp(WRAP, WRAP, end = 6))
        if (badges.childCount > 0) tx.addView(badges, u.lp(top = 6))
        r.addView(tx, u.lp(0, WRAP, 1f))
        r.addView(u.glyphView(Glyph.Kind.CHEVRON_RIGHT, p.muted, 20), u.lp(u.dp(20), u.dp(20), start = 8))
        return r
    }

    private fun pick(m: Macro) {
        if (picked) return
        picked = true
        FastmoorWidgets.bind(applicationContext, widgetId, m.id, "config")
        setResult(RESULT_OK, Intent().putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, widgetId))
        finish()
    }
}
