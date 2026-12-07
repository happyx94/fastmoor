package com.lulabs.fastmoor.ui

import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import com.lulabs.fastmoor.core.Bg
import com.lulabs.fastmoor.core.EventLog

/** Log tab: last 50 events (newest first), live updates, Copy all, Clear. */
class LogPage(app: AppUi) : Page(app) {
    private lateinit var list: LinearLayout
    private lateinit var caption: TextView
    private var entries: List<EventLog.Entry> = emptyList()
    private var loaded = false
    private val reload = Runnable { load() }

    override fun build(): View {
        val (scroll, col) = u.scrollPage()
        val head = u.horizontal().apply { setPadding(0, u.dp(12), 0, 0) }
        head.addView(u.title("Log", Theme.T_DISPLAY), u.lp(0, WRAP, 1f))
        head.addView(u.iconButton(Glyph.Kind.COPY, "Copy all events", p.accentText) { copyAll() })
        head.addView(u.iconButton(Glyph.Kind.DELETE, "Clear the log", p.muted) { clear() })
        col.addView(head, u.lp())
        caption = u.text("Last 50 events, newest first.", Theme.T_SMALL, p.muted)
        col.addView(caption, u.lp(bottom = 12))
        list = u.vertical()
        col.addView(list, u.lp())
        render()
        if (!loaded) load()
        return scroll
    }

    override fun onShow() { load() }

    override fun onEvents() {
        // Coalesce bursts; only the visible page needs to re-read right away.
        app.main.removeCallbacks(reload)
        app.main.postDelayed(reload, if (isVisible) 250 else 2000)
    }

    override fun onHide() { app.main.removeCallbacks(reload) }

    private fun load() {
        val ctx = act.applicationContext
        app.bg(Bg.io, { EventLog.recent(ctx, 50) }) { l ->
            entries = l
            loaded = true
            if (view != null) render()
        }
    }

    private fun tone(e: EventLog.Entry): Int {
        val n = e.name
        return when {
            n.endsWith("_FAIL") || n == "CRASH" || n == "EKM_UNAVAILABLE" || e.detail.contains("ok=false") -> p.danger
            n == "NOT_STUCK" || n == "NEEDS_APPROVAL_NOTIFIED" || n == "MACRO_SKIP" -> p.warn
            n.endsWith("_OK") -> p.ok
            else -> p.text
        }
    }

    private fun render() {
        list.removeAllViews()
        if (!loaded) { list.addView(u.text("Loading…", Theme.T_BODY, p.muted)); return }
        if (entries.isEmpty()) {
            val c = u.card()
            c.addView(u.text("No events yet", Theme.T_HEAD, p.text, medium = true))
            c.addView(u.text("Triggers, actions, pairing and Wireless debugging changes show up here.", Theme.T_SMALL, p.muted), u.lp(top = 4))
            list.addView(c, u.lp())
            return
        }
        val card = u.card(padDp = 0)
        entries.forEachIndexed { i, e ->
            if (i > 0) card.addView(u.divider())
            val r = u.vertical().apply { setPadding(u.dp(Theme.CARD_PAD), u.dp(10), u.dp(Theme.CARD_PAD), u.dp(10)) }
            val top = u.horizontal()
            top.addView(u.text(e.name, Theme.T_SMALL, tone(e), medium = true, mono = true), u.lp(0, WRAP, 1f, end = 8))
            top.addView(u.text(e.timeText(), Theme.T_LABEL, p.muted))
            r.addView(top, u.lp())
            if (e.detail.isNotEmpty()) r.addView(u.text(e.detail, Theme.T_SMALL, p.muted, mono = true).apply { setTextIsSelectable(true) }, u.lp(top = 2))
            card.addView(r, u.lp())
        }
        list.addView(card, u.lp())
        caption.text = "Last ${entries.size} events, newest first. Updates live."
    }

    private fun line(e: EventLog.Entry) = "${e.timeText()}  ${e.name}" + (if (e.detail.isEmpty()) "" else "  ${e.detail}")

    private fun copyAll() {
        if (entries.isEmpty()) { app.toast("The log is empty."); return }
        app.copy(entries.joinToString("\n") { line(it) }, "Copied ${entries.size} events")
    }

    private fun clear() {
        app.confirm("Clear the log?", "This removes all saved events on this phone.", "Clear") {
            val ctx = act.applicationContext
            app.bg(Bg.io, { EventLog.clear(ctx); Unit }) { load() }
        }
    }
}
