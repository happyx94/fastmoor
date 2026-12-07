package com.lulabs.fastmoor.ui

import android.content.Intent
import android.graphics.drawable.Drawable
import android.text.InputType
import android.text.TextUtils
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import com.lulabs.fastmoor.core.Bg
import com.lulabs.fastmoor.engine.Kind
import com.lulabs.fastmoor.engine.Need
import com.lulabs.fastmoor.engine.Registry
import com.lulabs.fastmoor.engine.TypeSpec

/** Search box row used by both pickers. */
private fun searchBox(u: Ui, hint: String, initial: String, onChange: (String) -> Unit): Pair<View, EditText> {
    val clamp = Clamp(u.ctx, u.dp(Theme.MAX_W), u.dp(Theme.PAD)).apply { setPadding(0, u.dp(12), 0, u.dp(4)) }
    val f = u.field(hint, type = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS).apply {
        setText(initial)
        imeOptions = EditorInfo.IME_ACTION_SEARCH
        val g = Glyph(Glyph.Kind.SEARCH, u.p.muted, sizePx = u.dp(20)).apply { setBounds(0, 0, u.dp(20), u.dp(20)) }
        setCompoundDrawablesRelative(g, null, null, null)
        compoundDrawablePadding = u.dp(10)
        contentDescription = hint
        onText(onChange)
    }
    clamp.addView(f, FrameLayout.LayoutParams(MATCH, WRAP))
    return clamp to f
}

/** Pick a trigger / condition / action type: grouped by category, searchable. */
class TypePickerPage(app: AppUi, private val kind: Kind, private val onPick: (TypeSpec) -> Unit) : Page(app) {
    /** Guards against a double tap running onPick twice (which would stack two forms). */
    private var picked = false
    private var query = ""
    private lateinit var list: LinearLayout

    private val title get() = when (kind) { Kind.TRIGGER -> "Add trigger"; Kind.CONSTRAINT -> "Add condition"; Kind.ACTION -> "Add action" }

    override fun build(): View {
        val rootCol = u.vertical()
        rootCol.addView(u.topBar(title, Glyph.Kind.BACK, "Back", { app.pop() }), u.lp())
        val (box, _) = searchBox(u, "Search", query) { query = it; render() }
        rootCol.addView(box, u.lp())
        val (sv, col) = u.scrollPage()
        list = col
        rootCol.addView(sv, LinearLayout.LayoutParams(MATCH, 0, 1f))
        render()
        return rootCol
    }

    override fun onStatus() { if (view != null) render() }

    private fun types(): List<TypeSpec> = when (kind) {
        Kind.TRIGGER -> Registry.triggers; Kind.CONSTRAINT -> Registry.constraints; Kind.ACTION -> Registry.actions
    }.filter { it.phase <= UI_PHASE && !it.hidden }

    private fun render() {
        list.removeAllViews()
        val q = query.trim().lowercase()
        val shown = types().filter { q.isEmpty() || it.title.lowercase().contains(q) || it.description.lowercase().contains(q) || it.category.lowercase().contains(q) }
        if (shown.isEmpty()) {
            list.addView(u.text("Nothing matches “${query.trim()}”.", Theme.T_BODY, p.muted), u.lp(top = 16))
            return
        }
        val groups = LinkedHashMap<String, MutableList<TypeSpec>>()
        for (t in shown) groups.getOrPut(t.category) { ArrayList() }.add(t)
        val snap = StatusModel.snap
        for ((cat, items) in groups) {
            list.addView(u.label(cat), u.lp(top = 16, bottom = 8))
            val card = u.card(padDp = 0).apply { clipToOutline = true }
            items.forEachIndexed { i, t ->
                if (i > 0) card.addView(u.divider())
                card.addView(row(t, snap), u.lp())
            }
            list.addView(card, u.lp())
        }
    }

    private fun row(t: TypeSpec, snap: StatusModel.Snap?): View {
        val r = u.horizontal().apply {
            minimumHeight = u.dp(64)
            setPadding(u.dp(14), u.dp(12), u.dp(8), u.dp(12))
            background = u.ripple(null, 0f)
            isClickable = true; isFocusable = true
            contentDescription = "${t.title}. ${t.description}"
            setOnClickListener { if (!picked) { picked = true; onPick(t) } }
        }
        val tx = u.vertical()
        tx.addView(u.text(t.title, Theme.T_BODY, p.text, medium = true))
        tx.addView(u.text(t.description, Theme.T_SMALL, p.muted).apply { maxLines = 3; ellipsize = TextUtils.TruncateAt.END }, u.lp(top = 2))
        if (snap != null) {
            val badges = u.horizontal()
            for (n in t.needs) NeedUi.rowBadge(u, act, n, snap)?.let { badges.addView(it, u.lp(WRAP, WRAP, end = 6)) }
            if (badges.childCount > 0) tx.addView(badges, u.lp(top = 6))
        }
        r.addView(tx, u.lp(0, WRAP, 1f))
        r.addView(u.glyphView(Glyph.Kind.CHEVRON_RIGHT, p.muted, 20), u.lp(u.dp(20), u.dp(20), start = 8))
        return r
    }
}

/**
 * Launcher apps with icons, cached for the process and reloaded off the main thread every time the page shows (so an
 * app installed since the last visit appears; the cached list renders meanwhile). Search is debounced and only toggles
 * row visibility — the rows are built once per loaded list.
 */
class AppPickerPage(app: AppUi, private val onPick: (pkg: String, label: String) -> Unit) : Page(app) {
    /** Guards against a double tap popping the page below. */
    private var picked = false
    class Entry(val pkg: String, val label: String, val icon: Drawable?)

    companion object {
        @Volatile var cache: List<Entry>? = null
        private const val SEARCH_DEBOUNCE_MS = 150L

        fun load(ctx: android.content.Context): List<Entry> {
            val pm = ctx.packageManager
            val i = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            @Suppress("DEPRECATION")
            return pm.queryIntentActivities(i, 0).map { ri ->
                Entry(ri.activityInfo.packageName, ri.loadLabel(pm).toString(), try { ri.loadIcon(pm) } catch (_: Exception) { null })
            }.distinctBy { it.pkg }.sortedBy { it.label.lowercase() }
        }

        private fun sameApps(a: List<Entry>?, b: List<Entry>): Boolean =
            a != null && a.size == b.size && a.indices.all { a[it].pkg == b[it].pkg && a[it].label == b[it].label }
    }

    /** One built row: [holder] = divider + row, toggled as a unit by the filter. */
    private class Row(val e: Entry, val holder: View, val divider: View) {
        val label = e.label.lowercase()
        val pkg = e.pkg.lowercase()
    }

    private var query = ""
    private lateinit var list: LinearLayout
    private var loading = false
    private var builtFor: List<Entry>? = null
    private val rows = ArrayList<Row>()
    private var emptyText: android.widget.TextView? = null
    private var cardView: View? = null
    private val applyFilterLater = Runnable { if (view != null) applyFilter() }

    override fun build(): View {
        val rootCol = u.vertical()
        rootCol.addView(u.topBar("Choose an app", Glyph.Kind.BACK, "Back", { app.pop() }), u.lp())
        val (box, _) = searchBox(u, "Search apps", query) { q ->
            query = q
            app.main.removeCallbacks(applyFilterLater)
            app.main.postDelayed(applyFilterLater, SEARCH_DEBOUNCE_MS)
        }
        rootCol.addView(box, u.lp())
        val (sv, col) = u.scrollPage()
        list = col
        builtFor = null
        rows.clear()
        emptyText = null
        cardView = null
        rootCol.addView(sv, LinearLayout.LayoutParams(MATCH, 0, 1f))
        render()
        return rootCol
    }

    override fun onShow() {
        if (loading) return
        loading = true
        val ctx = act.applicationContext
        app.bg(Bg.io, { load(ctx) }, { loading = false }) { l ->
            loading = false
            if (!sameApps(cache, l)) cache = l
            if (view != null) render()
        }
    }

    override fun onHide() { app.main.removeCallbacks(applyFilterLater) }

    /** Builds the rows when the cached list changed, then filters. */
    private fun render() {
        val all = cache
        if (all == null) {
            if (builtFor == null && list.childCount == 0) list.addView(u.text("Loading apps…", Theme.T_BODY, p.muted), u.lp(top = 16))
            return
        }
        if (all !== builtFor) buildRows(all)
        applyFilter()
    }

    private fun buildRows(all: List<Entry>) {
        list.removeAllViews()
        rows.clear()
        builtFor = all
        val card = u.card(padDp = 0).apply { clipToOutline = true }
        for (e in all) {
            val holder = u.vertical()
            val div = u.divider()
            holder.addView(div)
            val r = u.horizontal().apply {
                minimumHeight = u.dp(64)
                setPadding(u.dp(14), u.dp(10), u.dp(14), u.dp(10))
                background = u.ripple(null, 0f)
                isClickable = true; isFocusable = true
                contentDescription = e.label
                setOnClickListener { if (!picked) { picked = true; onPick(e.pkg, e.label); app.pop() } }
            }
            r.addView(ImageView(act).apply {
                setImageDrawable(e.icon?.constantState?.newDrawable(act.resources) ?: e.icon)
                scaleType = ImageView.ScaleType.FIT_CENTER
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }, u.lp(u.dp(40), u.dp(40), end = 14))
            val tx = u.vertical()
            tx.addView(u.text(e.label, Theme.T_BODY, p.text).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.END })
            tx.addView(u.text(e.pkg, Theme.T_LABEL, p.muted).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.MIDDLE })
            r.addView(tx, u.lp(0, WRAP, 1f))
            holder.addView(r, u.lp())
            card.addView(holder, u.lp())
            rows.add(Row(e, holder, div))
        }
        val empty = u.text("", Theme.T_BODY, p.muted).apply { visibility = View.GONE }
        emptyText = empty
        list.addView(empty, u.lp(top = 16))
        list.addView(card, u.lp(top = 8))
        cardView = card
    }

    /** Show/hide the built rows for the current query; the first visible row drops its divider. */
    private fun applyFilter() {
        if (builtFor == null) return
        val q = query.trim().lowercase()
        var first = true
        for (r in rows) {
            val show = q.isEmpty() || r.label.contains(q) || r.pkg.contains(q)
            r.holder.visibility = if (show) View.VISIBLE else View.GONE
            if (show) { r.divider.visibility = if (first) View.GONE else View.VISIBLE; first = false }
        }
        val none = first
        emptyText?.apply {
            text = if (none) "No app matches “${query.trim()}”." else ""
            visibility = if (none) View.VISIBLE else View.GONE
        }
        cardView?.visibility = if (none) View.GONE else View.VISIBLE
    }
}
