package com.lulabs.fastmoor.ui

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.res.Configuration
import android.database.ContentObserver
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.inputmethod.InputMethodManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import com.lulabs.fastmoor.core.EventLog
import com.lulabs.fastmoor.core.Prefs
import com.lulabs.fastmoor.engine.Engine

/** One screen. Pages keep their own state and can rebuild their view from it at any time (theme change). */
abstract class Page(val app: AppUi) {
    var view: View? = null
    val u: Ui get() = app.u
    val p: Pal get() = app.u.p
    val act: Activity get() = app.act

    abstract fun build(): View
    /** Back pressed while this page is on top. Return true when handled (e.g. a discard dialog is showing). */
    open fun onBack(): Boolean = false
    open fun onShow() {}
    open fun onHide() {}
    open fun onStatus() {}
    open fun onMacros() {}
    open fun onEvents() {}
    open fun onResumeCheck() {}

    fun viewOrBuild(): View = view ?: build().also { view = it }
    val isVisible: Boolean get() = app.current() === this
}

/**
 * Root of the UI: tab pages (Macros, Status, Log, Setup) + a push stack for full-screen pages (editor, pickers, forms).
 * MainActivity forwards lifecycle calls here.
 */
class AppUi(val act: Activity) {
    companion object {
        const val TAB_MACROS = 0
        const val TAB_STATUS = 1
        const val TAB_LOG = 2
        const val TAB_SETUP = 3
        const val REQ_NOTIF = 41
        const val REQ_LOC = 42
        const val EXTRA_TAB = "tab"
    }

    var u = Ui(act, Pal(Theme.isDark(act)))
        private set
    val main = Handler(Looper.getMainLooper())
    val root = FrameLayout(act)
    private val column = LinearLayout(act).apply { orientation = LinearLayout.VERTICAL }
    private val content = FrameLayout(act)
    private val navDivider = View(act)
    private val nav = LinearLayout(act)
    private val navItems = ArrayList<NavItem>()
    private var imeVisible = false
    private var lastNight = act.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
    private var lastDensity = act.resources.configuration.densityDpi

    /** Captured once per launch: show the Setup intro card for the whole first session. */
    val firstRun = !Prefs.get(act).getBoolean(Prefs.ONBOARDED, false)

    val macrosPage = MacrosPage(this)
    val statusPage = StatusPage(this)
    val logPage = LogPage(this)
    val setupPage = SetupPage(this)
    private val tabs: Array<Page> = arrayOf(macrosPage, statusPage, logPage, setupPage)
    var tab = if (firstRun) TAB_SETUP else TAB_MACROS
        private set
    private val stack = ArrayList<Page>()

    private val statusL: () -> Unit = { allPages().forEach { it.onStatus() } }
    private val engineL: () -> Unit = { main.post { allPages().forEach { it.onMacros() } } }
    private val eventL: () -> Unit = {
        allPages().forEach { it.onEvents() }
        StatusModel.refreshSoon(act, slow = false, delayMs = 800)
    }
    private val settingsObserver = object : ContentObserver(main) {
        override fun onChange(selfChange: Boolean) { StatusModel.refreshSoon(act, slow = true) }
    }

    private class NavItem(val root: LinearLayout, val pill: FrameLayout, val icon: Glyph, val label: TextView)

    init {
        column.addView(content, LinearLayout.LayoutParams(MATCH, 0, 1f))
        column.addView(navDivider, LinearLayout.LayoutParams(MATCH, maxOf(1, u.dp(1))))
        column.addView(nav, LinearLayout.LayoutParams(MATCH, WRAP))
        root.addView(column, FrameLayout.LayoutParams(MATCH, MATCH))
        root.setOnApplyWindowInsetsListener { v, insets ->
            val ime = insets.isVisible(WindowInsets.Type.ime())
            if (ime != imeVisible) { imeVisible = ime; updateChrome() }
            v.onApplyWindowInsets(insets)
        }
        // Backup IME detection: rootWindowInsets is the unconsumed copy, so this works even when a parent consumed insets.
        root.viewTreeObserver.addOnGlobalLayoutListener {
            val ime = root.rootWindowInsets?.isVisible(WindowInsets.Type.ime()) ?: false
            if (ime != imeVisible) { imeVisible = ime; updateChrome() }
        }
        buildNav()
        applyColors()
    }

    fun current(): Page = stack.lastOrNull() ?: tabs[tab]
    private fun allPages(): List<Page> = tabs.toList() + stack

    // ---------- lifecycle (from MainActivity) ----------

    fun start(intent: Intent?) {
        StatusModel.addListener(statusL)
        Engine.addListener(engineL)
        EventLog.addListener(eventL)
        handleIntent(intent, initial = true)
        show()
        current().onShow()
    }

    fun handleIntent(intent: Intent?, initial: Boolean = false) {
        val t = when (intent?.getStringExtra(EXTRA_TAB)) {
            "macros" -> TAB_MACROS; "status" -> TAB_STATUS; "log" -> TAB_LOG; "setup" -> TAB_SETUP; else -> -1
        }
        if (t >= 0 && stack.isEmpty()) { if (initial) tab = t else selectTab(t) }
    }

    /** Activity state for checks that must not pop up over another app (0.2.1 widget-pin check). */
    var resumed = false
        private set
    var pauses = 0
        private set

    fun onResume() {
        resumed = true
        try {
            act.contentResolver.registerContentObserver(Settings.Global.getUriFor("adb_wifi_enabled"), false, settingsObserver)
            act.contentResolver.registerContentObserver(Settings.Global.getUriFor("adb_enabled"), false, settingsObserver)
        } catch (_: Exception) {}
        StatusModel.refresh(act, slow = true)
        allPages().forEach { it.onResumeCheck() }
    }

    fun onPause() {
        resumed = false
        pauses++
        try { act.contentResolver.unregisterContentObserver(settingsObserver) } catch (_: Exception) {}
    }

    fun destroy() {
        StatusModel.removeListener(statusL)
        Engine.removeListener(engineL)
        EventLog.removeListener(eventL)
        allPages().forEach { it.onHide() }
    }

    fun onConfig(cfg: Configuration) {
        val night = cfg.uiMode and Configuration.UI_MODE_NIGHT_MASK
        if (night != lastNight || cfg.densityDpi != lastDensity) {
            lastNight = night; lastDensity = cfg.densityDpi
            retheme()
        }
    }

    /** Rebuild every page from its state with the current palette (dark-mode switch, theme setting, density). */
    fun retheme() {
        val dark = Theme.isDark(act)
        u = Ui(act, Pal(dark))
        allPages().forEach { it.view = null }
        navItems.clear(); nav.removeAllViews(); buildNav()
        applyColors()
        show()
    }

    // ---------- navigation ----------

    fun selectTab(i: Int) {
        if (i == tab && stack.isEmpty()) return
        hideKeyboard()
        val leaving = current()
        if (tab == TAB_SETUP && i != TAB_SETUP) markOnboarded()
        while (stack.isNotEmpty()) stack.removeAt(stack.size - 1).onHide()
        leaving.onHide()
        tab = i
        show()
        current().onShow()
    }

    fun push(page: Page) {
        hideKeyboard()
        current().onHide()
        stack.add(page)
        show()
        page.onShow()
    }

    fun pop() {
        if (stack.isEmpty()) return
        hideKeyboard()
        stack.removeAt(stack.size - 1).onHide()
        show()
        current().onShow()
    }

    /** Replace the top pushed page (type picker → param form) without flashing the page below. */
    fun replaceTop(page: Page) {
        hideKeyboard()
        if (stack.isNotEmpty()) stack.removeAt(stack.size - 1).onHide()
        stack.add(page)
        show()
        page.onShow()
    }

    /** Back: page handler, then pop, then return to Macros; false lets the activity finish. */
    fun back(): Boolean {
        val c = current()
        if (c.onBack()) return true
        if (stack.isNotEmpty()) { pop(); return true }
        if (tab != TAB_MACROS) { selectTab(TAB_MACROS); return true }
        return false
    }

    private fun markOnboarded() {
        if (!Prefs.get(act).getBoolean(Prefs.ONBOARDED, false)) Prefs.get(act).edit().putBoolean(Prefs.ONBOARDED, true).apply()
    }

    private fun show() {
        val v = current().viewOrBuild()
        if (content.childCount != 1 || content.getChildAt(0) !== v) {
            content.removeAllViews()
            (v.parent as? ViewGroup)?.removeView(v)
            content.addView(v, FrameLayout.LayoutParams(MATCH, MATCH))
        }
        updateChrome()
    }

    private fun updateChrome() {
        val showNav = stack.isEmpty() && !imeVisible
        nav.visibility = if (showNav) View.VISIBLE else View.GONE
        navDivider.visibility = nav.visibility
        navItems.forEachIndexed { i, it -> styleNavItem(it, i == tab) }
        act.window.navigationBarColor = if (showNav) u.p.surface else u.p.bg
    }

    // ---------- chrome ----------

    private fun applyColors() {
        val p = u.p
        root.setBackgroundColor(p.bg)
        content.setBackgroundColor(p.bg)
        navDivider.setBackgroundColor(p.divider)
        nav.setBackgroundColor(p.surface)
        val w = act.window
        w.statusBarColor = p.bg
        w.navigationBarColor = p.surface
        if (Build.VERSION.SDK_INT >= 29) { w.isNavigationBarContrastEnforced = false; w.isStatusBarContrastEnforced = false }
        val light = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
        try { w.insetsController?.setSystemBarsAppearance(if (p.dark) 0 else light, light) } catch (_: Exception) {}
        updateChrome()
    }

    private fun buildNav() {
        nav.orientation = LinearLayout.HORIZONTAL
        val specs = listOf("Macros" to Glyph.Kind.BOLT, "Status" to Glyph.Kind.PULSE, "Log" to Glyph.Kind.LIST, "Setup" to Glyph.Kind.SLIDERS)
        specs.forEachIndexed { i, (name, kind) ->
            val icon = Glyph(kind, u.p.muted, sizePx = u.dp(24))
            val pill = FrameLayout(act).apply {
                addView(android.widget.ImageView(act).apply {
                    setImageDrawable(icon); scaleType = android.widget.ImageView.ScaleType.CENTER
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                }, FrameLayout.LayoutParams(MATCH, MATCH))
            }
            val label = u.text(name, Theme.T_NAV, u.p.muted, medium = true).apply {
                gravity = Gravity.CENTER; isSingleLine = true; ellipsize = TextUtils.TruncateAt.END
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }
            val item = u.vertical().apply {
                gravity = Gravity.CENTER
                minimumHeight = u.dp(64)
                setPadding(0, u.dp(8), 0, u.dp(10))
                isClickable = true; isFocusable = true
                background = u.ripple(null, 20f)
                contentDescription = "$name tab"
                setOnClickListener { selectTab(i) }
                addView(pill, LinearLayout.LayoutParams(u.dp(56), u.dp(30)).apply { gravity = Gravity.CENTER_HORIZONTAL })
                addView(label, u.lp(WRAP, WRAP, top = 4).apply { gravity = Gravity.CENTER_HORIZONTAL })
            }
            nav.addView(item, LinearLayout.LayoutParams(0, WRAP, 1f))
            navItems.add(NavItem(item, pill, icon, label))
        }
    }

    private fun styleNavItem(it: NavItem, selected: Boolean) {
        val p = u.p
        it.root.isSelected = selected
        it.pill.background = if (selected) u.rounded(p.accentContainer, 15f) else null
        it.icon.color = if (selected) p.accentText else p.muted
        it.icon.invalidateSelf()
        it.label.setTextColor(if (selected) p.text else p.muted)
    }

    // ---------- helpers ----------

    fun toast(s: String, long: Boolean = false) = Toast.makeText(act, s, if (long) Toast.LENGTH_LONG else Toast.LENGTH_SHORT).show()

    fun copy(text: String, what: String = "Copied", sensitive: Boolean = false) {
        val cm = act.getSystemService(ClipboardManager::class.java) ?: return
        val clip = ClipData.newPlainText("Fastmoor", text)
        if (sensitive) clip.description.extras = android.os.PersistableBundle().apply {
            putBoolean(if (Build.VERSION.SDK_INT >= 33) android.content.ClipDescription.EXTRA_IS_SENSITIVE else "android.content.extra.IS_SENSITIVE", true)
        }
        cm.setPrimaryClip(clip)
        if (Build.VERSION.SDK_INT < 33) toast(what)
    }

    fun confirm(title: String, msg: String?, yes: String, no: String = "Cancel", onNo: (() -> Unit)? = null, onYes: () -> Unit) {
        val b = AlertDialog.Builder(act, u.p.dialogTheme).setTitle(title)
        if (msg != null) b.setMessage(msg)
        b.setPositiveButton(yes) { _, _ -> onYes() }
        b.setNegativeButton(no) { _, _ -> onNo?.invoke() }
        b.setOnCancelListener { onNo?.invoke() }
        b.show()
    }

    fun hideKeyboard() {
        val f = act.currentFocus ?: return
        act.getSystemService(InputMethodManager::class.java)?.hideSoftInputFromWindow(f.windowToken, 0)
        f.clearFocus()
    }

    fun startSafely(i: Intent, fallback: Intent? = null): Boolean {
        return try { act.startActivity(i); true } catch (_: Exception) {
            if (fallback != null) try { act.startActivity(fallback); true } catch (_: Exception) { toast("Couldn't open Settings on this phone."); false }
            else { toast("Couldn't open Settings on this phone."); false }
        }
    }

    fun onPermissionResult(requestCode: Int) {
        if (requestCode == REQ_NOTIF || requestCode in SetupMore.REQ_CODES) setupPage.onResumeCheck()
        StatusModel.refresh(act, slow = false)
    }

    /**
     * Run [work] on an executor and deliver its result on the main thread (dropped if the activity is gone).
     * An exception shows a short error toast and calls [failed] instead of [done].
     */
    fun <T> bg(exec: java.util.concurrent.ExecutorService, work: () -> T, failed: (() -> Unit)? = null, done: (T) -> Unit) {
        exec.execute {
            var r: Any? = null
            var err: Throwable? = null
            try { r = work() } catch (e: Throwable) { err = e }
            main.post {
                if (act.isDestroyed) return@post
                val e = err
                if (e != null) {
                    toast("Something went wrong: ${e.message ?: e.javaClass.simpleName}")
                    failed?.invoke()
                } else {
                    @Suppress("UNCHECKED_CAST")
                    done(r as T)
                }
            }
        }
    }

    /** Log a UI event without touching the disk on the main thread. */
    fun log(name: String, vararg kv: Pair<String, Any?>) {
        val c = act.applicationContext
        com.lulabs.fastmoor.core.Bg.io.execute { EventLog.add(c, name, *kv) }
    }
}
