package com.lulabs.fastmoor.ui

import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import com.lulabs.fastmoor.adb.SelfAdb
import com.lulabs.fastmoor.core.Bg
import com.lulabs.fastmoor.core.Prefs
import com.lulabs.fastmoor.engine.Need
import com.lulabs.fastmoor.setAuthTimeoutDisabled
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Status tab: live state rows, copyable adb connect addresses, fixed-port / auth-timeout / USB options. */
class StatusPage(app: AppUi) : Page(app) {
    companion object {
        const val PREF_FIXED_WARNED = "ui_fixed_port_warned"
        const val FIXED_WARNING = "Port 5555 is unencrypted and anyone on the same network can try to connect. " +
            "Fine on your home Wi-Fi or Tailscale; don't use it on public Wi-Fi."
    }

    private lateinit var updated: TextView
    private lateinit var overview: LinearLayout
    private lateinit var connect: LinearLayout
    private lateinit var options: LinearLayout
    private lateinit var extraLabel: View
    private lateinit var extra: LinearLayout
    private var fixedBusy = false
    private var fixedMsg: Pair<String, Tone>? = null
    private var authBusy = false
    /** Requested auth-timeout state, shown until a snapshot taken after the write arrives (avoids a flicker). */
    private var authWant: Boolean? = null
    private var authDoneAt = 0L

    override fun build(): View {
        val (scroll, col) = u.scrollPage()
        val head = u.horizontal().apply { setPadding(0, u.dp(12), 0, 0) }
        head.addView(u.title("Status", Theme.T_DISPLAY), u.lp(0, WRAP, 1f))
        head.addView(u.iconButton(Glyph.Kind.REFRESH, "Refresh status", p.accentText) { StatusModel.refresh(act, slow = true) })
        col.addView(head, u.lp())
        updated = u.text("", Theme.T_SMALL, p.muted)
        col.addView(updated, u.lp(bottom = 12))

        overview = u.card()
        col.addView(overview, u.lp())
        // Phase 2: extra access the enabled macros use (hidden when none).
        extraLabel = u.label("Extra access your macros use")
        col.addView(extraLabel, u.lp(top = 24, bottom = 8))
        extra = u.card()
        col.addView(extra, u.lp())
        col.addView(u.label("Connect from a computer"), u.lp(top = 24, bottom = 8))
        connect = u.card()
        col.addView(connect, u.lp())
        col.addView(u.label("Options"), u.lp(top = 24, bottom = 8))
        options = u.card(padDp = 0)
        col.addView(options, u.lp())
        fill()
        return scroll
    }

    override fun onShow() {
        val s = StatusModel.snap
        if (s == null || System.currentTimeMillis() - s.slowAt > 5000) StatusModel.refresh(act, slow = true)
    }

    override fun onStatus() {
        val s = StatusModel.snap
        if (!authBusy && authWant != null && s != null && s.quickAt > authDoneAt) authWant = null
        if (view != null) fill()
    }

    private fun fill() {
        val s = StatusModel.snap
        val fmt = SimpleDateFormat("HH:mm:ss", Locale.getDefault())
        updated.text = when {
            s == null -> "Checking…"
            s.slowBusy -> "Checking ports… · updated ${fmt.format(Date(maxOf(s.quickAt, s.slowAt)))}"
            else -> "Updated ${fmt.format(Date(maxOf(s.quickAt, s.slowAt)))}"
        }
        fillOverview(s)
        fillExtra(s)
        fillConnect(s)
        fillOptions(s)
    }

    private fun kv(parent: LinearLayout, label: String, value: String, color: Int, sub: String? = null, dot: Tone? = null) {
        if (parent.childCount > 0) parent.addView(u.divider())
        val r = u.horizontal().apply { minimumHeight = u.dp(52); setPadding(0, u.dp(8), 0, u.dp(8)) }
        val l = u.vertical()
        l.addView(u.text(label, Theme.T_BODY, p.text))
        if (sub != null) l.addView(u.text(sub, Theme.T_LABEL, p.muted, mono = true))
        r.addView(l, u.lp(0, WRAP, 1f, end = 12))
        if (dot != null) r.addView(u.glyphView(Glyph.Kind.DOT, u.toneFg(dot), 12), u.lp(u.dp(12), u.dp(12), end = 6))
        r.addView(u.text(value, Theme.T_BODY, color, medium = true).apply { textAlignment = View.TEXT_ALIGNMENT_VIEW_END })
        r.contentDescription = "$label: $value"
        parent.addView(r, u.lp())
    }

    private fun fillOverview(s: StatusModel.Snap?) {
        overview.removeAllViews()
        if (s == null) { overview.addView(u.text("Checking…", Theme.T_BODY, p.muted)); return }
        kv(overview, "Keep Wireless debugging on", if (s.keeper) "On" else "Off", if (s.keeper) p.ok else p.muted, dot = if (s.keeper) Tone.OK else Tone.NEUTRAL)
        kv(overview, "Permission", if (s.perm) "Granted" else "Missing", if (s.perm) p.ok else p.danger, "WRITE_SECURE_SETTINGS", if (s.perm) Tone.OK else Tone.BAD)
        kv(overview, "Paired for system actions", if (s.paired) "Paired" else "Not paired", if (s.paired) p.ok else p.warn, dot = if (s.paired) Tone.OK else Tone.WARN)
        kv(overview, "Wireless debugging", if (s.adbWifi) "On" else "Off", if (s.adbWifi) p.ok else p.warn, dot = if (s.adbWifi) Tone.OK else Tone.WARN)
        kv(overview, "Phone Wi-Fi IP", s.ip ?: if (s.onWifi) "Unknown" else "Not on Wi-Fi", if (s.ip != null) p.text else p.muted)
        val tls = when {
            !s.adbWifi -> "—"
            s.tlsPort != null -> s.tlsPort.toString()
            s.slowAt == 0L || s.slowBusy -> "Checking…"
            else -> "Not found"
        }
        kv(overview, "TLS port", tls, if (s.tlsPort != null && s.adbWifi) p.text else p.muted)
        val (pt, ptone) = StatusModel.probeText(s.probe)
        kv(overview, "Fixed port 5555", pt, if (ptone == Tone.OK) p.ok else p.muted, dot = ptone)
        s.tailscale?.let { kv(overview, "Tailscale", it, p.text) }
        kv(overview, "Adb authorization timeout", if (s.authOff) "Disabled" else "Default (7 days)", if (s.authOff) p.ok else p.muted)
    }

    private fun fillExtra(s: StatusModel.Snap?) {
        extra.removeAllViews()
        val used = NeedUi.usedByEnabled(act)
        val rows = NeedUi.EXTRA.filter { it in used }
        val show = rows.isNotEmpty()
        extraLabel.visibility = if (show) View.VISIBLE else View.GONE
        extra.visibility = if (show) View.VISIBLE else View.GONE
        if (!show) return
        var missing = 0
        for (n in rows) {
            val g = NeedUi.granted(act, n, s) == true
            if (!g) missing++
            val tone = if (g) Tone.OK else NeedUi.tone(n)
            kv(extra, NeedUi.title(n), if (g) (if (n == Need.WEBHOOK || n == Need.NFC || n == Need.ACCESSIBILITY) "On" else "Allowed") else
                (if (n == Need.WEBHOOK || n == Need.NFC || n == Need.ACCESSIBILITY) "Off" else "Not allowed"), if (g) p.ok else u.toneFg(tone), dot = tone)
        }
        if (missing > 0) {
            extra.addView(u.text("Macros that need these won't fire or will fail until you allow them.", Theme.T_SMALL, p.muted), u.lp(top = 8))
            extra.addView(u.button("Open Setup", Btn.TEXT, Glyph.Kind.CHEVRON_RIGHT) { app.selectTab(AppUi.TAB_SETUP); app.setupPage.scrollToMore() }.apply {
                contentDescription = "Open Setup, More permissions"
            }, u.lp(WRAP, WRAP, top = 4))
        }
    }

    private fun fillConnect(s: StatusModel.Snap?) {
        connect.removeAllViews()
        val cmds = ArrayList<String>()
        if (s != null) {
            if (s.adbWifi && s.ip != null && s.tlsPort != null) cmds.add("adb connect ${s.ip}:${s.tlsPort}")
            if (s.fixedOpen) {
                s.ip?.let { cmds.add("adb connect $it:${SelfAdb.FIXED_PORT}") }
                s.tailscale?.let { cmds.add("adb connect $it:${SelfAdb.FIXED_PORT}") }
            }
        }
        if (cmds.isEmpty()) {
            connect.addView(u.text(
                if (s?.adbWifi == true) "Looking for the Wireless debugging port… Tap refresh if this doesn't change."
                else "Turn on Wireless debugging and join Wi-Fi to get an address here.", Theme.T_SMALL, p.muted))
            return
        }
        cmds.forEachIndexed { i, c -> connect.addView(u.codeBlock(c) { app.copy(c, "Copied") }, u.lp(top = if (i == 0) 0 else 8)) }
        connect.addView(u.text("The TLS port changes whenever Wireless debugging restarts; a new computer must pair once (adb pair). Port 5555 stays the same.",
            Theme.T_SMALL, p.muted), u.lp(top = 10))
    }

    private fun toggleRow(title: String, sub: String, checked: Boolean, enabled: Boolean, onChange: (Toggle, Boolean) -> Unit): Pair<LinearLayout, Toggle> {
        val r = u.horizontal(center = false).apply { setPadding(u.dp(Theme.CARD_PAD), u.dp(12), u.dp(6), u.dp(12)) }
        val t = u.vertical()
        t.addView(u.text(title, Theme.T_BODY, p.text, medium = true))
        t.addView(u.text(sub, Theme.T_SMALL, p.muted), u.lp(top = 2))
        r.addView(t, u.lp(0, WRAP, 1f, end = 8))
        val tg = Toggle(act, p)
        tg.contentDescription = title
        tg.setChecked(checked)
        tg.isEnabled = enabled
        tg.onChange = { onChange(tg, it) }
        r.addView(tg)
        return r to tg
    }

    private fun fillOptions(s: StatusModel.Snap?) {
        options.removeAllViews()
        val perm = s?.perm == true
        val (fixedRow, _) = toggleRow("Fixed port 5555",
            "Lets computers on your home network or Tailscale use plain adb connect at a port that doesn't change. Needs pairing.",
            Prefs.get(act).getBoolean(Prefs.FIXED_PORT, false), !fixedBusy) { tg, on -> onFixed(tg, on) }
        fixedMsg?.let { (m, tone) ->
            (fixedRow.getChildAt(0) as LinearLayout).addView(u.text(m, Theme.T_SMALL, if (tone == Tone.NEUTRAL) p.text else u.toneFg(tone), medium = true), u.lp(top = 6))
        }
        options.addView(fixedRow, u.lp())
        options.addView(u.divider())
        val (authRow, _) = toggleRow("Disable adb authorization timeout",
            if (perm) "Stops Android from forgetting paired computers (and Fastmoor) after 7 days without a connection."
            else "Stops Android from forgetting paired computers after 7 days. Needs the permission from Setup.",
            authWant ?: (s?.authOff == true), perm && !authBusy) { _, on -> onAuth(on) }
        options.addView(authRow, u.lp())
        options.addView(u.divider())
        val (usbRow, _) = toggleRow("Keep USB debugging on too",
            "When Fastmoor turns Wireless debugging back on, it also keeps USB debugging switched on.",
            Prefs.get(act).getBoolean(Prefs.KEEP_USB_DEBUG, true), true) { _, on ->
            Prefs.get(act).edit().putBoolean(Prefs.KEEP_USB_DEBUG, on).apply()
            app.log("KEEP_USB_SETTING", "on" to on, "via" to "ui")
            StatusModel.refresh(act, slow = false)
        }
        options.addView(usbRow, u.lp())
    }

    private fun onFixed(tg: Toggle, on: Boolean) {
        if (!on) {
            Prefs.get(act).edit().putBoolean(Prefs.FIXED_PORT, false).apply()
            app.log("FIXED_PORT_SETTING", "on" to false, "via" to "ui")
            fixedMsg = "Fastmoor won't reopen port 5555. It can stay open until the phone restarts." to Tone.NEUTRAL
            StatusModel.refresh(act, slow = true)
            return
        }
        val prefs = Prefs.get(act)
        if (!prefs.getBoolean(PREF_FIXED_WARNED, false)) {
            app.confirm("Open port 5555?", FIXED_WARNING, "Turn on", "Cancel", onNo = { tg.setChecked(false) }) {
                prefs.edit().putBoolean(PREF_FIXED_WARNED, true).apply()
                enableFixed()
            }
        } else enableFixed()
    }

    private fun enableFixed() {
        Prefs.get(act).edit().putBoolean(Prefs.FIXED_PORT, true).apply()
        app.log("FIXED_PORT_SETTING", "on" to true, "via" to "ui")
        fixedBusy = true
        fixedMsg = "Opening port 5555…" to Tone.NEUTRAL
        StatusModel.refresh(act, slow = false)
        fill()
        val ctx = act.applicationContext
        app.bg(Bg.adb, { SelfAdb.openFixedPort(ctx) }, { fixedBusy = false; fixedMsg = null; fill() }) { r ->
            fixedBusy = false
            fixedMsg = r.message to (if (r.ok) Tone.OK else Tone.BAD)
            StatusModel.refresh(act, slow = true)
            if (view != null) fill()
        }
    }

    private fun onAuth(on: Boolean) {
        authBusy = true
        authWant = on
        val ctx = act.applicationContext
        app.bg(Bg.io, { setAuthTimeoutDisabled(ctx, on) }, { authBusy = false; authWant = null; fill() }) { ok ->
            authBusy = false
            authDoneAt = System.currentTimeMillis()
            if (!ok) authWant = null
            app.log("AUTH_TIMEOUT", "disable" to on, "ok" to ok, "via" to "ui")
            if (!ok) app.toast("Couldn't change it. Fastmoor needs the permission from Setup.", long = true)
            StatusModel.refresh(act, slow = false)
            if (view != null) fill()
        }
    }
}
