package com.lulabs.fastmoor.ui

import android.app.AlarmManager
import android.app.NotificationManager
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import android.text.InputFilter
import android.text.InputType
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.lulabs.fastmoor.PairingService
import com.lulabs.fastmoor.adb.SelfAdb
import com.lulabs.fastmoor.core.Bg
import com.lulabs.fastmoor.core.Prefs
import com.lulabs.fastmoor.keeper.Keeper
import com.lulabs.fastmoor.setAuthTimeoutDisabled

/**
 * Setup checklist: notifications, WRITE_SECURE_SETTINGS (no computer / computer / root), pairing, battery, exact alarms,
 * adb authorization timeout, phone tips, appearance, about. Each item rebuilds its body only when its inputs change,
 * so typing in the pairing form isn't interrupted by live status updates.
 */
class SetupPage(app: AppUi) : Page(app) {
    companion object {
        const val PREF_NOTIF_ASKED = "ui_notif_asked"
        const val LICENSES = "Fastmoor © 2026 Lu Labs contributors, Apache License 2.0. SPAKE2 pairing code ported from BoringSSL (Apache License 2.0, Copyright 2016 The BoringSSL Authors). " +
            "ADB protocol constants from the Android Open Source Project (Apache License 2.0). Design informed by Shizuku and Kadb (Apache License 2.0); " +
            "no code from spake2-java (LGPL) or libadb-android is included."
        private const val POST_NOTIF = "android.permission.POST_NOTIFICATIONS"
    }

    private class Item(val card: LinearLayout, val icon: ImageView, val state: TextView, val body: LinearLayout) { var key: String? = null }

    private lateinit var progress: TextView
    private val items = LinkedHashMap<String, Item>()
    private var route: String? = null
    /** The user tapped a route; until then the preferred route (No computer when pairing works) wins. */
    private var routePicked = false
    private var showManual = false
    private var tipsOpen = Build.MANUFACTURER.equals("samsung", ignoreCase = true) || com.lulabs.fastmoor.util.Oem.isXiaomi
    private var codeText = ""
    private var portText = ""
    private var pairBusy = false
    private var pairMsg: Pair<String, Tone>? = null
    private var grantBusy = false
    private var grantMsg: Pair<String, Tone>? = null
    private var authBusy = false
    private val more = SetupMore(app)
    private var scrollView: android.widget.ScrollView? = null
    private var pendingMore = false

    override fun build(): View {
        items.clear()
        val (scroll, col) = u.scrollPage()
        scrollView = scroll
        col.addView(u.title("Setup", Theme.T_DISPLAY), u.lp(top = 12))
        progress = u.text("", Theme.T_SMALL, p.muted)
        col.addView(progress, u.lp(bottom = 12))

        if (app.firstRun) {
            val intro = u.card(p.accentContainer)
            intro.addView(u.text("Welcome to Fastmoor", Theme.T_HEAD, p.text, medium = true))
            intro.addView(u.text("Fastmoor runs your macros: when something happens, it checks your conditions, then does the actions. " +
                "One macro is already on: Keep Wireless debugging on. Finish the steps below so it can do its job. You can come back here any time.",
                Theme.T_SMALL, p.text), u.lp(top = 6))
            col.addView(intro, u.lp(bottom = Theme.GAP))
        }

        val ids = mutableListOf("notif", "perm", "paired", "battery")
        if (Build.VERSION.SDK_INT >= 31) ids.add("alarm")
        ids.add("auth")
        val titles = mapOf(
            "notif" to "Notifications", "perm" to "Permission to change system settings", "paired" to "Paired for system actions",
            "battery" to "Run in the background", "alarm" to "Exact alarms", "auth" to "Disable adb authorization timeout",
        )
        ids.forEachIndexed { i, id ->
            val card = u.card()
            val head = u.horizontal(center = false)
            val icon = ImageView(act).apply { scaleType = ImageView.ScaleType.CENTER; importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO }
            head.addView(icon, u.lp(u.dp(28), u.dp(28), end = 12))
            val ht = u.vertical()
            ht.addView(u.text("${i + 1}. ${titles[id]}", Theme.T_HEAD, p.text, medium = true).apply { isAccessibilityHeading = true })
            val state = u.text("", Theme.T_SMALL, p.muted, medium = true)
            ht.addView(state, u.lp(top = 2))
            head.addView(ht, u.lp(0, WRAP, 1f))
            card.addView(head, u.lp())
            val body = u.vertical()
            card.addView(body, u.lp(top = 10))
            col.addView(card, u.lp(bottom = Theme.GAP))
            items[id] = Item(card, icon, state, body)
        }

        // Phase 2: More permissions (optional) — not counted in progress.
        more.build(col)

        // Phone tips (not counted).
        col.addView(tipsCard(), u.lp(bottom = Theme.GAP))
        col.addView(u.label("Appearance"), u.lp(top = 12, bottom = 8))
        col.addView(appearanceCard(), u.lp(bottom = Theme.GAP))
        col.addView(u.label("About"), u.lp(top = 12, bottom = 8))
        col.addView(aboutCard(), u.lp())
        fill()
        return scroll
    }

    override fun onStatus() { if (view != null) fill() }
    override fun onResumeCheck() { if (view != null) fill() }
    override fun onShow() { if (view != null) { fill(); if (pendingMore) scrollToMore() } }

    /**
     * Status › "Open Setup": scroll to the "More permissions (optional)" section once the page is laid out, and move
     * TalkBack focus there. Call after selectTab(TAB_SETUP); kept pending if the page isn't built yet.
     */
    fun scrollToMore() {
        pendingMore = true
        val sv = scrollView ?: return
        val h = more.header ?: return
        if (view == null) return
        pendingMore = false
        val go = Runnable {
            var y = 0
            var v: View? = h
            while (v != null && v !== sv) { y += v.top; v = v.parent as? View }
            sv.smoothScrollTo(0, maxOf(0, y - u.dp(8)))
            h.performAccessibilityAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS, null)
        }
        if (h.isLaidOut && !sv.isLayoutRequested) sv.post(go)
        else sv.viewTreeObserver.addOnGlobalLayoutListener(object : android.view.ViewTreeObserver.OnGlobalLayoutListener {
            override fun onGlobalLayout() {
                if (sv.viewTreeObserver.isAlive) sv.viewTreeObserver.removeOnGlobalLayoutListener(this)
                sv.post(go)
            }
        })
    }

    // ---------- checks (cheap, main-thread safe) ----------

    private fun notifOk(): Boolean {
        val enabled = act.getSystemService(NotificationManager::class.java)?.areNotificationsEnabled() ?: true
        return if (Build.VERSION.SDK_INT >= 33) enabled && act.checkSelfPermission(POST_NOTIF) == PackageManager.PERMISSION_GRANTED else enabled
    }

    private fun batteryOk(): Boolean = act.getSystemService(PowerManager::class.java)?.isIgnoringBatteryOptimizations(act.packageName) ?: false

    private fun alarmOk(): Boolean = if (Build.VERSION.SDK_INT >= 31) act.getSystemService(AlarmManager::class.java)?.canScheduleExactAlarms() ?: false else true

    private fun devOptionsOn(): Boolean = try {
        Settings.Global.getInt(act.contentResolver, Settings.Global.DEVELOPMENT_SETTINGS_ENABLED, 0) == 1
    } catch (_: Exception) { false }

    // ---------- render ----------

    private fun fill() {
        val s = StatusModel.snap
        val n = notifOk()
        val perm = s?.perm == true
        val paired = s?.paired == true
        val batt = batteryOk()
        val alarm = alarmOk()
        val auth = s?.authOff == true
        val done = mapOf("notif" to n, "perm" to perm, "paired" to paired, "battery" to batt, "alarm" to alarm, "auth" to auth)
        val count = items.keys.count { done[it] == true }
        progress.text = if (s == null) "Checking…" else if (count == items.size) "All set. Fastmoor has everything it needs." else "$count of ${items.size} done"

        update("notif", n, if (n) "Allowed" else "Not allowed", "$n") { b ->
            b.addView(body("Fastmoor uses notifications to ask for the pairing code and to tell you when Android wants approval on a new Wi-Fi network."))
            if (!n) b.addView(u.button("Allow notifications", Btn.FILLED) { requestNotif() }, u.lp(WRAP, WRAP, top = 10))
        }

        val routes = buildList {
            if (s?.pairingSupported == true) add("nocomp" to "No computer")
            add("computer" to "Computer")
            if (s?.root == true) add("root" to "Root")
        }
        // 0.2.1: don't settle the route before the status loads (the first fill only knows "computer", which then stuck
        // on the real phone); keep following the preferred route until the user picks one.
        if (s != null && (route == null || routes.none { it.first == route } || (!routePicked && route != routes.first().first)))
            route = routes.first().first
        update("perm", perm, if (perm) "Granted" else "Not granted · needed for the built-in macro",
            "$perm|$route|${routes.size}|$showManual|$pairBusy|$pairMsg|$grantBusy|$grantMsg|${s?.pairingRunning}|${devOptionsOn()}|${s == null}") { b ->
            if (perm) {
                b.addView(body("Fastmoor can switch Wireless debugging back on and change the settings your macros use."))
                return@update
            }
            if (s == null) { b.addView(body("Checking…")); return@update }
            b.addView(body("WRITE_SECURE_SETTINGS lets Fastmoor switch Wireless debugging back on. Android only grants it through ADB, once. Pick a way:"))
            b.addView(Segmented(act, u, routes, route!!) { route = it; routePicked = true; fill() }, u.lp(top = 12, bottom = 12))
            when (route) {
                "nocomp" -> pairingBlock(b, s, grantsToo = true)
                "computer" -> {
                    b.addView(body("On a computer with adb (USB or Wireless debugging), run:"))
                    val cmd = "adb shell " + SelfAdb.GRANT_CMD
                    b.addView(u.codeBlock(cmd) { app.copy(cmd, "Command copied") }, u.lp(top = 8))
                    b.addView(note("This step turns green by itself when you come back."), u.lp(top = 8))
                }
                "root" -> {
                    b.addView(body("This phone has su. Fastmoor asks root to grant the permission; approve the root prompt."))
                    val btn = u.button(if (grantBusy) "Asking root…" else "Grant with root", Btn.FILLED) { grantRoot() }
                    u.setEnabledLook(btn, !grantBusy)
                    b.addView(btn, u.lp(WRAP, WRAP, top = 10))
                    grantMsg?.let { (m, t) -> b.addView(msg(m, t), u.lp(top = 8)) }
                }
            }
        }

        update("paired", paired, if (paired) "Paired" else "Not paired",
            "$paired|$perm|${s?.pairingSupported}|$showManual|$pairBusy|$pairMsg|${s?.pairingRunning}|${s == null}") { b ->
            b.addView(body("Pairing unlocks the system actions: Wi-Fi, mobile data, airplane mode and Bluetooth switches, tap and type, shell commands, Do Not Disturb, brightness, and the fixed port 5555."))
            if (paired || s == null) return@update
            when {
                !s.pairingSupported -> b.addView(note("In-app pairing needs Android 12 or newer. Everything else works without it."), u.lp(top = 8))
                !perm && route == "nocomp" -> b.addView(note("Step 2 (No computer) pairs and grants in one go."), u.lp(top = 8))
                else -> { b.addView(u.space(10)); pairingBlock(b, s, grantsToo = false) }
            }
        }

        update("battery", batt, if (batt) "Unrestricted" else "Restricted by battery saving", "$batt") { b ->
            b.addView(body("Lets Fastmoor's timers and listeners keep running while the phone is idle."))
            if (!batt) b.addView(u.button("Allow background use", Btn.FILLED) {
                app.startSafely(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:${act.packageName}")),
                    Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            }, u.lp(WRAP, WRAP, top = 10))
        }

        if (items.containsKey("alarm")) update("alarm", alarm, if (alarm) "Allowed" else "Not allowed", "$alarm") { b ->
            b.addView(body("Lets Time of day triggers fire on the minute instead of whenever Android gets round to it."))
            if (!alarm && Build.VERSION.SDK_INT >= 31) b.addView(u.button("Allow exact alarms", Btn.FILLED) {
                app.startSafely(Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, Uri.parse("package:${act.packageName}")))
            }, u.lp(WRAP, WRAP, top = 10))
        }

        update("auth", auth, if (auth) "Timeout disabled" else "Android's default: 7 days", "$auth|$perm|$authBusy") { b ->
            b.addView(body("Android forgets paired computers, and Fastmoor's own pairing, after 7 days without a connection. Turning the timeout off keeps them trusted."))
            if (!auth) {
                val btn = u.button(if (authBusy) "Turning off…" else "Turn off the timeout", Btn.FILLED) { disableAuthTimeout() }
                u.setEnabledLook(btn, perm && !authBusy)
                b.addView(btn, u.lp(WRAP, WRAP, top = 10))
                if (!perm) b.addView(note("Needs the permission from step 2 first."), u.lp(top = 6))
            }
        }
        more.fill()
    }

    private fun update(id: String, done: Boolean, stateText: String, key: String, fillBody: (LinearLayout) -> Unit) {
        val it = items[id] ?: return
        it.icon.setImageDrawable(if (done) Glyph(Glyph.Kind.CHECK_CIRCLE, p.ok, p.surface, u.dp(26)) else Glyph(Glyph.Kind.CIRCLE, p.outline, 0, u.dp(26)))
        it.state.text = stateText
        it.state.setTextColor(if (done) p.ok else p.muted)
        it.card.contentDescription = null
        val k = "$done|$key"
        if (it.key == k) return
        it.key = k
        it.body.removeAllViews()
        fillBody(it.body)
    }

    private fun body(s: String): TextView = u.text(s, Theme.T_BODY, p.text)
    private fun note(s: String): TextView = u.text(s, Theme.T_SMALL, p.muted)
    private fun msg(s: String, t: Tone): TextView = u.text(s, Theme.T_SMALL, if (t == Tone.NEUTRAL) p.text else u.toneFg(t), medium = true)

    /** No-computer pairing: notification route + manual code/port fallback. */
    private fun pairingBlock(b: LinearLayout, s: StatusModel.Snap, grantsToo: Boolean) {
        val dev = devOptionsOn()
        val steps = listOf(
            if (dev) "Developer options are on." else "Turn on Developer options: Settings › About phone › tap Build number 7 times.",
            "Tap Start pairing. Fastmoor posts a notification that waits for the code.",
            "Open Developer options › Wireless debugging, turn it on, then tap “Pair device with pairing code”.",
            "Pull down the notification and type the 6-digit code." + if (grantsToo) " Fastmoor pairs and grants itself the permission." else "",
        )
        steps.forEachIndexed { i, t ->
            val r = u.horizontal(center = false)
            r.addView(u.text("${i + 1}", Theme.T_SMALL, p.accentText, medium = true).apply { minWidth = u.dp(20) }, u.lp(WRAP, WRAP, top = 1))
            r.addView(u.text(t, Theme.T_SMALL, p.text), u.lp(0, WRAP, 1f))
            b.addView(r, u.lp(bottom = 6))
        }
        // Stacked full-width buttons: two side-by-side labels don't fit a 360dp phone.
        if (s.pairingRunning) {
            b.addView(u.button("Stop waiting", Btn.OUTLINE) { PairingService.stop(act); StatusModel.refreshSoon(act, slow = false, delayMs = 400) }, u.lp(top = 6))
        } else {
            b.addView(u.button("Start pairing", Btn.FILLED) { startPairing() }, u.lp(top = 6))
        }
        b.addView(u.button("Open Developer options", Btn.TONAL) {
            app.startSafely(Keeper.devSettingsIntent(), Intent(Settings.ACTION_DEVICE_INFO_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }, u.lp(top = 8))
        if (s.pairingRunning) b.addView(msg("Waiting for the pairing dialog… Fastmoor's notification asks for the code when it appears.", Tone.NEUTRAL), u.lp(top = 8))

        b.addView(u.button(if (showManual) "Hide the code form" else "Enter the code here instead", Btn.TEXT,
            if (showManual) Glyph.Kind.UP else Glyph.Kind.DOWN) { showManual = !showManual; fill() }, u.lp(WRAP, WRAP, top = 4))
        if (!showManual) { pairMsg?.let { (m, t) -> b.addView(msg(m, t), u.lp(top = 4)) }; return }

        b.addView(note("Handy in split screen: keep Wireless debugging › Pair device with pairing code open next to Fastmoor."), u.lp(top = 2, bottom = 8))
        val row = u.horizontal(center = false)
        val code = u.field("6-digit code", type = InputType.TYPE_CLASS_NUMBER).apply {
            filters = arrayOf(InputFilter.LengthFilter(6))
            setText(codeText)
            contentDescription = "Pairing code"
            onText { codeText = it }
        }
        val port = u.field("Port", type = InputType.TYPE_CLASS_NUMBER).apply {
            filters = arrayOf(InputFilter.LengthFilter(5))
            setText(portText)
            contentDescription = "Pairing port (optional)"
            onText { portText = it }
        }
        row.addView(code, u.lp(0, WRAP, 1.4f, end = 8))
        row.addView(port, u.lp(0, WRAP, 1f))
        b.addView(row, u.lp())
        b.addView(note("The port is the number after the colon under “IP address & Port” in the pairing dialog. Leave it blank to search for it."), u.lp(top = 6))
        val go = u.button(if (pairBusy) "Pairing…" else "Pair", Btn.FILLED) { manualPair() }
        u.setEnabledLook(go, !pairBusy)
        b.addView(go, u.lp(WRAP, WRAP, top = 10))
        pairMsg?.let { (m, t) -> b.addView(msg(m, t), u.lp(top = 8)) }
    }

    // ---------- actions ----------

    private fun requestNotif() {
        val prefs = Prefs.get(act)
        val asked = prefs.getBoolean(PREF_NOTIF_ASKED, false)
        val granted = Build.VERSION.SDK_INT < 33 || act.checkSelfPermission(POST_NOTIF) == PackageManager.PERMISSION_GRANTED
        if (Build.VERSION.SDK_INT >= 33 && !granted && (!asked || act.shouldShowRequestPermissionRationale(POST_NOTIF))) {
            prefs.edit().putBoolean(PREF_NOTIF_ASKED, true).apply()
            act.requestPermissions(arrayOf(POST_NOTIF), AppUi.REQ_NOTIF)
        } else {
            app.startSafely(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, act.packageName))
        }
    }

    private fun startPairing() {
        if (!notifOk()) {
            app.toast("Allow notifications first so Fastmoor can ask for the code.", long = true)
            requestNotif()
            return
        }
        try { PairingService.start(act) } catch (e: Exception) {
            app.toast("Couldn't start pairing: ${e.message ?: e.javaClass.simpleName}", long = true); return
        }
        app.toast("Now open Wireless debugging and tap “Pair device with pairing code”.", long = true)
        StatusModel.refreshSoon(act, slow = false, delayMs = 500)
    }

    private fun manualPair() {
        val code = codeText.filter { it.isDigit() }
        if (code.length != 6) { pairMsg = "The pairing code has 6 digits." to Tone.BAD; fill(); return }
        val port = portText.trim().toIntOrNull()?.takeIf { it in 1..65535 }
        pairBusy = true
        pairMsg = "Pairing… keep the pairing dialog open." to Tone.NEUTRAL
        fill()
        val ctx = act.applicationContext
        app.bg(Bg.adb, {
            val r = SelfAdb.pair(ctx, code, port)
            val g = if (r.ok && !SelfAdb.hasWriteSecureSettings(ctx)) SelfAdb.grantSelf(ctx) else null
            r to g
        }, { pairBusy = false; pairMsg = null; fill() }) { (r, g) ->
            pairBusy = false
            pairMsg = when {
                !r.ok -> r.message to Tone.BAD
                g == null -> r.message to Tone.OK
                g.ok -> "Paired, and the permission is granted." to Tone.OK
                else -> "Paired, but granting the permission failed: ${g.message}" to Tone.WARN
            }
            if (r.ok) { codeText = ""; portText = "" }
            StatusModel.refresh(act, slow = true)
            if (view != null) fill()
        }
    }

    private fun grantRoot() {
        grantBusy = true
        grantMsg = null
        fill()
        val ctx = act.applicationContext
        app.bg(Bg.adb, { SelfAdb.grantWithRoot(ctx) }, { grantBusy = false; fill() }) { r ->
            grantBusy = false
            grantMsg = r.message to (if (r.ok) Tone.OK else Tone.BAD)
            StatusModel.refresh(act, slow = false)
            if (view != null) fill()
        }
    }

    private fun disableAuthTimeout() {
        authBusy = true
        fill()
        val ctx = act.applicationContext
        app.bg(Bg.io, { setAuthTimeoutDisabled(ctx, true) }, { authBusy = false; fill() }) { ok ->
            authBusy = false
            app.log("AUTH_TIMEOUT", "disable" to true, "ok" to ok, "via" to "ui")
            if (!ok) app.toast("Couldn't change it. Fastmoor needs the permission first.", long = true)
            StatusModel.refresh(act, slow = false)
            if (view != null) fill()
        }
    }

    // ---------- static cards ----------

    private fun tipsCard(): View {
        val c = u.card()
        val maker = Build.MANUFACTURER.lowercase()
        val head = u.horizontal().apply {
            minimumHeight = u.dp(Theme.TOUCH)
            isClickable = true; isFocusable = true
            background = u.ripple(null, 12f)
        }
        head.addView(u.glyphView(Glyph.Kind.INFO, p.accentText, 24), u.lp(u.dp(28), u.dp(24), end = 12))
        head.addView(u.text("Phone-specific tips", Theme.T_HEAD, p.text, medium = true).apply { isAccessibilityHeading = true }, u.lp(0, WRAP, 1f))
        val chev = u.glyphView(if (tipsOpen) Glyph.Kind.UP else Glyph.Kind.DOWN, p.muted, 24)
        head.addView(chev)
        head.contentDescription = "Phone-specific tips, ${if (tipsOpen) "expanded" else "collapsed"}"
        c.addView(head, u.lp())
        val body = u.vertical()
        fun section(title: String, lines: List<String>) {
            body.addView(u.text(title, Theme.T_BODY, p.text, medium = true), u.lp(top = 12, bottom = 4))
            for (l in lines) {
                val r = u.horizontal(center = false)
                r.addView(u.text("•", Theme.T_BODY, p.accentText, medium = true).apply { minWidth = u.dp(16) })
                r.addView(u.text(l, Theme.T_SMALL, p.text), u.lp(0, WRAP, 1f))
                body.addView(r, u.lp(bottom = 4))
            }
        }
        val samsung = listOf(
            "Turn off Auto Blocker: Settings › Security and privacy › Auto Blocker.",
            "Add Fastmoor to Never sleeping apps: Settings › Battery › Background usage limits › Never sleeping apps.",
        )
        val oneplus = listOf("Enable “Disable permission monitoring” in Developer options.")
        // 0.2.1: from testing on a HyperOS phone (zh-TW labels as HyperOS shows them).
        val xiaomi = listOf(
            "Battery: Settings › Apps › Fastmoor › 省電策略 (Battery saver) → 無限制 (No restrictions).",
            "Autostart: Settings › 應用程式設定 (App settings) › 自啟動 (Autostart) → allow Fastmoor, so the keeper and your macros come back after a restart.",
            "Widgets and home screen shortcuts: Fastmoor's app page › 權限管理 › 其他權限 › 桌面捷徑 (Home screen shortcuts) → 始終允許 (Always allow). Without it HyperOS drops them silently.",
            "Accessibility: HyperOS shows a full-screen 危險 warning. Tick the 我已知曉… circle, wait 10 seconds, then tap 確定.",
            "Developer options › USB調試（安全設定）(USB debugging (Security settings)) must be on for the pairing grant (WRITE_SECURE_SETTINGS).",
            "Exact alarms are optional: without them Time of day triggers may fire a little late.",
        )
        val isOne = maker.contains("oneplus") || maker.contains("oppo") || maker.contains("realme")
        val order = when {
            com.lulabs.fastmoor.util.Oem.isXiaomi -> listOf("x", "s", "o")
            isOne -> listOf("o", "s", "x")
            else -> listOf("s", "o", "x")
        }
        for (k in order) when (k) {
            "s" -> section("Samsung", samsung)
            "o" -> section("OnePlus / OPPO", oneplus)
            "x" -> section("Xiaomi / Redmi / POCO (HyperOS)", xiaomi)
        }
        body.visibility = if (tipsOpen) View.VISIBLE else View.GONE
        c.addView(body, u.lp())
        head.setOnClickListener {
            tipsOpen = !tipsOpen
            body.visibility = if (tipsOpen) View.VISIBLE else View.GONE
            chev.setImageDrawable(Glyph(if (tipsOpen) Glyph.Kind.UP else Glyph.Kind.DOWN, p.muted, sizePx = u.dp(24)))
            head.contentDescription = "Phone-specific tips, ${if (tipsOpen) "expanded" else "collapsed"}"
        }
        return c
    }

    private fun appearanceCard(): View {
        val c = u.card()
        c.addView(u.text("Theme", Theme.T_BODY, p.text, medium = true), u.lp(bottom = 8))
        val cur = Prefs.get(act).getString(Prefs.THEME, "system") ?: "system"
        c.addView(Segmented(act, u, listOf("system" to "System", "light" to "Light", "dark" to "Dark"), cur) { v ->
            Prefs.get(act).edit().putString(Prefs.THEME, v).apply()
            app.main.post { app.retheme() }
        }, u.lp())
        return c
    }

    private fun aboutCard(): View {
        val c = u.card()
        val (vn, vc) = try {
            val pi = act.packageManager.getPackageInfo(act.packageName, 0)
            (pi.versionName ?: "?") to pi.longVersionCode
        } catch (_: Exception) { "?" to 0L }
        c.addView(u.text("Fastmoor", Theme.T_HEAD, p.text, medium = true))
        c.addView(u.text("Version $vn ($vc)", Theme.T_SMALL, p.muted), u.lp(top = 2))
        c.addView(u.text(LICENSES, Theme.T_SMALL, p.text).apply { setTextIsSelectable(true) }, u.lp(top = 10))
        return c
    }
}
