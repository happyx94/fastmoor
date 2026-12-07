package com.lulabs.fastmoor.ui

import android.content.Intent
import android.os.Build
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.lulabs.fastmoor.FastmoorTiles
import com.lulabs.fastmoor.FastmoorWidgets
import com.lulabs.fastmoor.core.Bg
import com.lulabs.fastmoor.engine.Engine
import com.lulabs.fastmoor.engine.Need
import com.lulabs.fastmoor.engine.NeedInfo
import com.lulabs.fastmoor.engine.Registry
import com.lulabs.fastmoor.engine.Res
import com.lulabs.fastmoor.engine.SelfGrant
import com.lulabs.fastmoor.engine.Kind
import com.lulabs.fastmoor.engine.TriggerHub
import com.lulabs.fastmoor.engine.Webhook

/**
 * Setup › "More permissions (optional)" (phase 2): one card per extra access the phase-2 triggers and actions use.
 * Not counted in Setup's "x of y done". Each card shows granted / not granted (re-checked on resume and after a
 * permission dialog), opens the right Settings screen or asks for the runtime permission, and — when Fastmoor is
 * paired — offers a one-tap grant over self-ADB (SelfGrant, off the main thread).
 */
internal class SetupMore(private val app: AppUi) {
    companion object {
        const val REQ_BT = 61
        const val REQ_SMS_PHONE = 62
        const val REQ_LOCATION = 63
        const val REQ_BG_LOCATION = 64
        val REQ_CODES = setOf(REQ_BT, REQ_SMS_PHONE, REQ_LOCATION, REQ_BG_LOCATION)
        private const val FINE = "android.permission.ACCESS_FINE_LOCATION"
        private const val COARSE = "android.permission.ACCESS_COARSE_LOCATION"
    }

    private class Item(val icon: ImageView, val state: TextView, val body: LinearLayout) { var key: String? = null; var prevDone: Boolean? = null }

    private val act get() = app.act
    private val u get() = app.u
    private val p get() = app.u.p
    private val items = LinkedHashMap<String, Item>()
    private val busy = HashSet<String>()
    private val msgs = HashMap<String, Pair<String, Tone>>()
    private val asked = HashSet<String>()
    /** The "More permissions (optional)" header, so Status › "Open Setup" can scroll to this section. */
    var header: View? = null
        private set
    private val askedPerms = HashMap<String, List<String>>()

    private val titles = linkedMapOf(
        "a11y" to "Accessibility service", "notif_access" to "Notification access", "usage" to "Usage access",
        "bt" to "Bluetooth", "sms_phone" to "Texts and calls", "location" to "Location", "nfc" to "NFC",
        "webhook" to "Local webhook server", "tiles" to "Quick Settings tiles and widgets",
    )

    /** Adds the section header + cards to [col]. */
    fun build(col: LinearLayout) {
        items.clear()
        val h = u.label("More permissions (optional)")
        header = h
        col.addView(h, u.lp(top = 12, bottom = 4))
        col.addView(u.text("Only needed for the triggers and actions that say so. Fastmoor works without them.", Theme.T_SMALL, p.muted), u.lp(bottom = 10))
        for ((id, title) in titles) {
            val card = u.card()
            val head = u.horizontal(center = false)
            val icon = ImageView(act).apply { scaleType = ImageView.ScaleType.CENTER; importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO }
            head.addView(icon, u.lp(u.dp(28), u.dp(28), end = 12))
            val ht = u.vertical()
            ht.addView(u.text(title, Theme.T_HEAD, p.text, medium = true).apply { isAccessibilityHeading = true })
            val state = u.text("", Theme.T_SMALL, p.muted, medium = true)
            ht.addView(state, u.lp(top = 2))
            head.addView(ht, u.lp(0, WRAP, 1f))
            card.addView(head, u.lp())
            val body = u.vertical()
            card.addView(body, u.lp(top = 10))
            col.addView(card, u.lp(bottom = Theme.GAP))
            items[id] = Item(icon, state, body)
        }
    }

    private fun body(s: String): TextView = u.text(s, Theme.T_BODY, p.text)
    private fun note(s: String): TextView = u.text(s, Theme.T_SMALL, p.muted)
    private fun msg(s: String, t: Tone): TextView = u.text(s, Theme.T_SMALL, if (t == Tone.NEUTRAL) p.text else u.toneFg(t), medium = true)

    /** Numbered steps, one line each, readable at large font sizes. TalkBack reads each step as one stop ("Step 2. …"). */
    private fun steps(b: LinearLayout, lines: List<String>) {
        lines.forEachIndexed { i, l ->
            val row = u.horizontal(center = false).apply {
                contentDescription = "Step ${i + 1}. $l"
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
                isScreenReaderFocusable = true
            }
            row.addView(u.text("${i + 1}.", Theme.T_SMALL, p.muted, medium = true).apply { importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO },
                u.lp(u.dp(22), WRAP))
            row.addView(u.text(l, Theme.T_SMALL, p.text).apply { importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO }, u.lp(0, WRAP, 1f))
            b.addView(row, u.lp(top = 6))
        }
    }

    private fun buttons(b: LinearLayout, vararg v: View) {
        if (v.isEmpty()) return
        v.forEachIndexed { i, x -> b.addView(x, u.lp(WRAP, WRAP, top = if (i == 0) 12 else 8)) }
    }

    /** How many of the user's macros use a type that needs [n] (enabled or not). */
    private fun usedBy(vararg n: Need): Int = try {
        fun hit(k: Kind, t: String) = Registry.find(k, t)?.needs?.any { it in n } == true
        Engine.macros(act).count { m ->
            m.triggers.any { hit(Kind.TRIGGER, it.type) } || m.conds.any { hit(Kind.CONSTRAINT, it.type) } || m.steps.any { hit(Kind.ACTION, it.type) }
        }
    } catch (_: Exception) { 0 }

    private fun stateLine(ok: Boolean, okText: String, noText: String, vararg n: Need): String {
        val c = if (n.isEmpty()) 0 else usedBy(*n)
        val use = if (c > 0) " · used by $c macro${if (c == 1) "" else "s"}" else ""
        return (if (ok) okText else noText) + use
    }

    private fun update(id: String, done: Boolean?, stateText: String, key: String, fillBody: (LinearLayout) -> Unit) {
        val it = items[id] ?: return
        // 0.2.1: a grant's "Done." belongs to the state it produced; once the row is no longer done (access revoked
        // later), drop it instead of showing a stale "Done." under "Not allowed".
        if (it.prevDone == true && done != true && msgs[id]?.second == Tone.OK) msgs.remove(id)
        it.prevDone = done
        it.icon.setImageDrawable(when (done) {
            true -> Glyph(Glyph.Kind.CHECK_CIRCLE, p.ok, p.surface, u.dp(26))
            false -> Glyph(Glyph.Kind.CIRCLE, p.outline, 0, u.dp(26))
            null -> Glyph(Glyph.Kind.INFO, p.muted, p.surface, u.dp(26))
        })
        it.state.text = stateText
        it.state.setTextColor(if (done == true) p.ok else p.muted)
        val k = "$done|$stateText|$key|${busy.contains(id)}|${msgs[id]}"
        if (it.key == k) return
        it.key = k
        it.body.removeAllViews()
        fillBody(it.body)
        msgs[id]?.let { (m, t) -> it.body.addView(msg(m, t), u.lp(top = 8)) }
    }

    /** One-tap grant button, shown only when [allow] (default: Fastmoor is paired). [work] runs on Bg.io. */
    private fun adbButton(id: String, label: String, allow: Boolean = StatusModel.snap?.paired == true, work: () -> Res): View? {
        if (!allow) return null
        val b = u.button(if (busy.contains(id)) "Working…" else label, Btn.TONAL, Glyph.Kind.BOLT) {
            if (busy.contains(id)) return@button
            busy.add(id); msgs.remove(id); fill()
            val c = act.applicationContext
            app.bg(Bg.io, { val r = work(); try { TriggerHub.refresh(c) } catch (_: Exception) {}; r }, failed = { busy.remove(id); fill() }) { r ->
                busy.remove(id)
                msgs[id] = (if (r.ok) "Done." else "Didn't work: ${r.msg}") to (if (r.ok) Tone.OK else Tone.BAD)
                app.log("SETUP_GRANT", "row" to id, "ok" to r.ok)
                fill()
            }
        }
        u.setEnabledLook(b, !busy.contains(id))
        return b
    }

    private fun openSettings(i: Intent, fallback: Intent? = null) { app.startSafely(i, fallback ?: NeedUi.appDetails(act)) }

    /** Ask for runtime permissions; after a permanent "Don't allow", open App info instead. */
    private fun request(id: String, perms: List<String>, code: Int) {
        val missing = perms.filter { act.checkSelfPermission(it) != android.content.pm.PackageManager.PERMISSION_GRANTED }
        if (missing.isEmpty()) { fill(); return }
        val blocked = asked.contains(id) && missing.none { act.shouldShowRequestPermissionRationale(it) }
        if (blocked) { openSettings(NeedUi.appDetails(act)); return }
        asked.add(id); askedPerms[id] = missing
        app.log("PERM_REQUEST", "row" to id, "perms" to missing.joinToString(",") { it.substringAfterLast('.') })
        act.requestPermissions(missing.toTypedArray(), code)
    }

    /**
     * True after a request this session came back still denied with no rationale: Android answers "denied" without a
     * dialog after a permanent "Don't allow" (or two denials), so the button would otherwise look dead.
     */
    private fun deniedForGood(vararg ids: String): Boolean = ids.any { id ->
        val perms = askedPerms[id] ?: return@any false
        val missing = perms.filter { act.checkSelfPermission(it) != android.content.pm.PackageManager.PERMISSION_GRANTED }
        id in asked && missing.isNotEmpty() && missing.none { act.shouldShowRequestPermissionRationale(it) }
    }

    /** Row message + "Open App info" when [deniedForGood]. */
    private fun deniedNote(b: LinearLayout, vararg ids: String) {
        if (!deniedForGood(*ids)) return
        b.addView(msg("Android won't ask again — open App info › Permissions", Tone.WARN), u.lp(top = 10))
        buttons(b, u.button("Open App info", Btn.OUTLINE) { openSettings(NeedUi.appDetails(act)) })
    }

    // ---------- render ----------

    /** Re-check every row (cheap, main thread). Called from SetupPage.fill(). */
    fun fill() {
        if (items.isEmpty()) return
        val s = StatusModel.snap
        val paired = s?.paired == true
        val perm = s?.perm == true
        val c = act.applicationContext
        val sdk = Build.VERSION.SDK_INT

        val a11y = NeedUi.a11yOn(act)
        val a11yRun = com.lulabs.fastmoor.FastmoorAccessibilityService.running
        update("a11y", a11y, stateLine(a11y, if (a11yRun) "On" else "On in Settings · Android hasn't started it yet", "Off", Need.ACCESSIBILITY),
            "$paired|$perm|$a11yRun") { b ->
            b.addView(body("Lets macros tap buttons by their text, wait for text and read what's on the screen. Fastmoor uses this only for those screen actions. " +
                "Android sends it a signal when the app on screen changes; Fastmoor doesn't record it."))
            if (a11y) {
                // 0.2.1: on but unbound (real phone with an external ADB client connected): say why instead of looking broken.
                if (!a11yRun) b.addView(note("If this stays “hasn't started it yet”, a computer's adb UI automation may be connected " +
                    "(Android holds accessibility services while it is), or restart the phone."), u.lp(top = 8))
                return@update
            }
            val oneTap = paired || perm
            // Easy path first when Fastmoor can do it itself; the manual restricted-settings steps follow.
            if (oneTap) {
                buttons(b, *listOfNotNull(adbButton("a11y", "Turn on for me", allow = true) { SelfGrant.enableAccessibility(c) }).toTypedArray())
                b.addView(note("“Turn on for me” switches Fastmoor on through its own ADB access and keeps the accessibility apps you already use."), u.lp(top = 8))
                b.addView(u.text("Or do it by hand", Theme.T_SMALL, p.text, medium = true).apply { isAccessibilityHeading = true }, u.lp(top = 16))
            }
            if (sdk >= 33) {
                b.addView(u.text("Android 13 and newer block this for apps installed from a file until you allow it:", Theme.T_SMALL, p.text, medium = true),
                    u.lp(top = if (oneTap) 6 else 10))
                steps(b, listOf(
                    "Open Settings › Accessibility › Installed apps › Fastmoor and tap it once. Android says “Restricted setting”. Tap OK.",
                    "Open Settings › Apps › Fastmoor, tap ⋮ (top-right) › Allow restricted settings, and confirm (this item only appears after step 1; Android asks for your PIN or fingerprint).",
                    "Go back to Settings › Accessibility › Installed apps › Fastmoor and turn it On.",
                ))
                b.addView(note("Samsung: the list is Settings › Accessibility › Installed apps."), u.lp(top = 8))
            } else {
                steps(b, listOf("Open Settings › Accessibility › Installed apps (or Downloaded apps) › Fastmoor and turn it On."))
            }
            buttons(b, *listOfNotNull(
                u.button("Open Accessibility settings", if (oneTap) Btn.OUTLINE else Btn.FILLED) { openSettings(NeedUi.accessibilitySettings()) },
                if (sdk >= 33) u.button("Open App info", Btn.OUTLINE) { openSettings(NeedUi.appDetails(act)) } else null,
            ).toTypedArray())
        }

        val na = NeedUi.notifAccessGranted(act)
        update("notif_access", na, stateLine(na, "Allowed", "Not allowed", Need.NOTIF_ACCESS), "$paired") { b ->
            b.addView(body(NeedInfo.why(Need.NOTIF_ACCESS)))
            if (na) return@update
            if (sdk >= 33) b.addView(note("If Android says “Restricted setting”, allow restricted settings first (step 2 under Accessibility service)."), u.lp(top = 8))
            buttons(b, *listOfNotNull(
                adbButton("notif_access", "Allow for me") { SelfGrant.notificationListener(c, NeedUi.notifListener(c).flattenToString()) },
                u.button("Open Notification access", if (paired) Btn.OUTLINE else Btn.FILLED) { openSettings(NeedUi.notifAccessIntent(act), NeedUi.notifAccessList()) },
            ).toTypedArray())
        }

        val ua = NeedUi.usageGranted(act)
        update("usage", ua, stateLine(ua, "Allowed", "Not allowed", Need.USAGE_ACCESS), "$paired") { b ->
            b.addView(body(NeedInfo.why(Need.USAGE_ACCESS)))
            if (ua) return@update
            buttons(b, *listOfNotNull(
                adbButton("usage", "Allow for me") { SelfGrant.usageAccess(c) },
                u.button("Open Usage access", if (paired) Btn.OUTLINE else Btn.FILLED) { openSettings(NeedUi.usageIntent(act), NeedUi.usageList()) },
            ).toTypedArray())
        }

        val btPerms = NeedUi.runtime(Need.BLUETOOTH)
        val bt = NeedUi.granted(act, Need.BLUETOOTH, s) == true
        val btDenied = deniedForGood("bt")
        update("bt", bt, stateLine(bt, if (btPerms.isEmpty()) "No permission needed on this phone" else "Allowed", "Not allowed", Need.BLUETOOTH), "$paired|$btDenied") { b ->
            b.addView(body(NeedInfo.why(Need.BLUETOOTH)))
            if (bt) return@update
            buttons(b, *listOfNotNull(
                u.button("Allow Bluetooth access", Btn.FILLED) { request("bt", btPerms, REQ_BT) },
                adbButton("bt", "Grant Bluetooth with pairing") { SelfGrant.runtime(c, btPerms) },
            ).toTypedArray())
            deniedNote(b, "bt")
        }

        val smsPerms = NeedUi.runtime(Need.SMS)
        val phonePerms = NeedUi.runtime(Need.PHONE)
        val smsOk = NeedUi.granted(act, Need.SMS, s) == true
        val phoneOk = NeedUi.granted(act, Need.PHONE, s) == true
        val callLog = phonePerms.drop(1).all { act.checkSelfPermission(it) == android.content.pm.PackageManager.PERMISSION_GRANTED }
        val tcText = when {
            smsOk && phoneOk && callLog -> "Texts, calls and caller numbers allowed"
            smsOk && phoneOk -> "Allowed · caller numbers off"
            smsOk -> "Texts allowed · calls not allowed"
            phoneOk -> "Calls allowed · texts not allowed"
            else -> "Not allowed"
        }
        val tcDenied = deniedForGood("sms_phone")
        update("sms_phone", smsOk && phoneOk, stateLine(smsOk && phoneOk, tcText, tcText, Need.SMS, Need.PHONE), "$paired|$callLog|$tcDenied") { b ->
            b.addView(body(NeedInfo.why(Need.SMS) + " " + NeedInfo.why(Need.PHONE)))
            if (smsOk && phoneOk && callLog) return@update
            if (sdk >= 33) b.addView(note("If Android greys these out, allow restricted settings first (step 2 under Accessibility service)."), u.lp(top = 8))
            buttons(b, *listOfNotNull(
                u.button(if (smsOk && phoneOk) "Allow caller numbers" else "Allow texts and calls", Btn.FILLED) { request("sms_phone", smsPerms + phonePerms, REQ_SMS_PHONE) },
                adbButton("sms_phone", "Grant texts & calls with pairing") { SelfGrant.runtime(c, smsPerms + phonePerms) },
            ).toTypedArray())
            deniedNote(b, "sms_phone")
        }

        val fine = act.checkSelfPermission(FINE) == android.content.pm.PackageManager.PERMISSION_GRANTED
        val coarse = act.checkSelfPermission(COARSE) == android.content.pm.PackageManager.PERMISSION_GRANTED
        // Branch on the real permissions: NeedUi's background check already requires Precise, so read the raw grant here.
        val bgPerm = NeedUi.runtime(Need.BACKGROUND_LOCATION).let { l ->
            l.isNotEmpty() && l.all { act.checkSelfPermission(it) == android.content.pm.PackageManager.PERMISSION_GRANTED }
        }
        val bgLoc = fine && bgPerm // = NeedAccess.backgroundLocation
        val locText = when {
            fine && bgLoc -> "Allowed all the time"
            coarse && !fine && bgPerm -> "Approximate only · area triggers need Precise"
            fine -> "Only while Fastmoor is open"
            coarse -> "Approximate only · while Fastmoor is open"
            else -> "Not allowed"
        }
        val locDenied = deniedForGood("location", "bg_location")
        update("location", bgLoc, stateLine(bgLoc, locText, locText, Need.LOCATION, Need.BACKGROUND_LOCATION),
            "$paired|$fine|$coarse|$bgPerm|$locDenied") { b ->
            b.addView(body("Area (geofence) triggers need location all the time so they can fire while Fastmoor is closed. Wi-Fi triggers with a network name need location because Android hides Wi-Fi names without it."))
            if (bgLoc) return@update
            if (!fine) {
                buttons(b, *listOfNotNull(
                    u.button(if (coarse) "Switch to Precise" else "Allow location", Btn.FILLED) { request("location", listOf(FINE, COARSE), REQ_LOCATION) },
                    adbButton("location", "Grant location with pairing") { SelfGrant.runtime(c, listOf(FINE, COARSE) + NeedUi.runtime(Need.BACKGROUND_LOCATION)) },
                ).toTypedArray())
                b.addView(note(if (coarse) "Area triggers need Precise location: tap above and choose Precise." +
                    (if (bgPerm) "" else " Then come back for “all the time”.")
                    else "Pick Precise, then come back for “all the time”."), u.lp(top = 8))
            } else {
                buttons(b, *listOfNotNull(
                    u.button("Allow all the time", Btn.FILLED) { request("bg_location", NeedUi.runtime(Need.BACKGROUND_LOCATION), REQ_BG_LOCATION) },
                    adbButton("location", "Grant location with pairing") { SelfGrant.runtime(c, NeedUi.runtime(Need.BACKGROUND_LOCATION)) },
                ).toTypedArray())
                b.addView(note("Android opens Fastmoor's location page: choose “Allow all the time”."), u.lp(top = 8))
            }
            deniedNote(b, "location", "bg_location")
        }

        val nfc = NeedUi.nfcOn(act)
        update("nfc", nfc, stateLine(nfc == true, "On", if (nfc == null) "This phone has no NFC" else "Off", Need.NFC), "") { b ->
            b.addView(body(NeedInfo.why(Need.NFC) + " Holding a tag to the phone runs your NFC tag macros."))
            if (nfc == false) buttons(b, u.button("Open NFC settings", Btn.FILLED) { openSettings(NeedUi.nfcIntent()) })
        }

        fillWebhook()
        fillTiles()
    }

    private var portText: String? = null

    /** Webhook server (triggers lane's engine/Webhook.kt): switch, port, LAN/Tailscale warning, copyable URL per macro. */
    private fun fillWebhook() {
        val on = Webhook.enabled(act)
        val status = Webhook.status(act)
        val hooks = Engine.macros(act).filter { m -> m.triggers.any { it.type == "webhook" } }
        val tokens = hooks.map { m -> m.id to m.triggers.filter { it.type == "webhook" }.mapNotNull { it.params["token"]?.trim()?.takeIf { t -> t.isNotEmpty() && t != "new" } } }
        val urlsKey = if (on) tokens.joinToString(";") { (id, t) -> id + "=" + t.joinToString(",") { Webhook.urls(act, it).joinToString(",") } } else ""
        val state = stateLine(on, status, "Off", Need.WEBHOOK)
        val trusted = Webhook.trustedWifi(act)
        val curSsid = com.lulabs.fastmoor.engine.DeviceState.ssid(act)
        val onWifiNow = com.lulabs.fastmoor.adb.SelfAdb.wifiIpv4(act) != null
        update("webhook", on, state, "${Webhook.port(act)}|$urlsKey|${hooks.map { it.name to it.enabled }}|$trusted|$curSsid|$onWifiNow") { b ->
            b.addView(body(NeedInfo.why(Need.WEBHOOK)))
            val sw = u.horizontal().apply { minimumHeight = u.dp(Theme.TOUCH) }
            sw.addView(u.text("Webhook server", Theme.T_BODY, p.text, medium = true), u.lp(0, WRAP, 1f))
            val tg = Toggle(act, p).apply {
                setChecked(on)
                contentDescription = "Webhook server"
                onChange = { want -> setWebhook(want) }
            }
            u.setEnabledLook(tg, !busy.contains("webhook"))
            sw.addView(tg, u.lp(WRAP, WRAP))
            b.addView(sw, u.lp(top = 8))
            val warn = u.card(u.toneBg(Tone.WARN), padDp = 12)
            warn.addView(u.text("Fastmoor answers apps on this phone and your Tailscale devices, plus Wi-Fi networks you trust below. " +
                "It ignores calls over mobile data and on any other Wi-Fi. Anyone on a trusted network who knows a macro's link can run that macro, " +
                "and links are plain http, so only trust your own home network, keep the links private and never forward the port to the internet.",
                Theme.T_SMALL, u.toneFg(Tone.WARN)))
            b.addView(warn, u.lp(top = 10))
            b.addView(u.text("Trusted Wi-Fi", Theme.T_SMALL, p.text, medium = true), u.lp(top = 14))
            if (trusted.isEmpty()) b.addView(note("None — Wi-Fi devices can't call the links yet."), u.lp(top = 4))
            for (name in trusted) {
                val row = u.horizontal().apply { minimumHeight = u.dp(Theme.TOUCH) }
                row.addView(u.text(name + if (name == curSsid) " (connected)" else "", Theme.T_BODY, p.text), u.lp(0, WRAP, 1f))
                row.addView(u.button("Remove", Btn.OUTLINE) { setWifiTrust(name, false) }.apply { contentDescription = "Stop trusting $name" }, u.lp(WRAP, WRAP))
                b.addView(row, u.lp(top = 4))
            }
            when {
                curSsid != null && curSsid !in trusted ->
                    b.addView(u.button("Trust “$curSsid”", Btn.OUTLINE) { setWifiTrust(curSsid, true) }, u.lp(WRAP, WRAP, top = 6))
                curSsid == null && onWifiNow -> {
                    b.addView(note("To trust this Wi-Fi, Fastmoor needs to read its name, which Android only allows with the Location permission."), u.lp(top = 6))
                    b.addView(u.button("Allow Location", Btn.OUTLINE) { askLocationForWifiName() }, u.lp(WRAP, WRAP, top = 6))
                }
            }
            val portRow = u.horizontal()
            val f = u.field("8765", mono = true, type = android.text.InputType.TYPE_CLASS_NUMBER).apply {
                setText(portText ?: Webhook.port(act).toString())
                filters = arrayOf(android.text.InputFilter.LengthFilter(5))
                contentDescription = "Port, 1024 to 65535"
                addTextChangedListener(object : android.text.TextWatcher {
                    override fun beforeTextChanged(s: CharSequence?, a: Int, c: Int, d: Int) {}
                    override fun onTextChanged(s: CharSequence?, a: Int, c: Int, d: Int) {}
                    override fun afterTextChanged(e: android.text.Editable?) { portText = e?.toString() }
                })
            }
            portRow.addView(u.text("Port", Theme.T_BODY, p.text), u.lp(WRAP, WRAP, end = 12))
            portRow.addView(f, u.lp(u.dp(110), WRAP, end = 8))
            portRow.addView(u.button("Save port", Btn.OUTLINE) { savePort() }, u.lp(WRAP, WRAP))
            b.addView(portRow, u.lp(top = 12))
            if (hooks.isEmpty()) {
                b.addView(note("Add the trigger “Webhook” to a macro and save it to get its link."), u.lp(top = 10))
                return@update
            }
            b.addView(u.text("Links", Theme.T_SMALL, p.text, medium = true), u.lp(top = 14))
            for ((m, t) in hooks.zip(tokens.map { it.second })) {
                b.addView(u.text(m.name.ifBlank { "Untitled macro" } + if (!m.enabled) " (off)" else "", Theme.T_SMALL, p.text), u.lp(top = 8))
                val tok = t.firstOrNull()
                if (tok == null) { b.addView(note("Save the macro to create its link."), u.lp(top = 2)); continue }
                val urls = Webhook.urls(act, tok)
                for (url in urls.filter { !it.contains("//127.0.0.1:") }.ifEmpty { urls }) {
                    b.addView(u.codeBlock(url) { app.copy(url, "Link copied") }.apply { contentDescription = "Copy link for ${m.name}" }, u.lp(top = 4))
                }
            }
            b.addView(note("Links use the phone's current Tailscale address (and Wi-Fi address on a trusted network). Apps on this phone can use http://127.0.0.1:${Webhook.port(act)}/run/… too."), u.lp(top = 8))
        }
    }

    private fun setWebhook(on: Boolean) {
        if (busy.contains("webhook")) return
        busy.add("webhook"); msgs.remove("webhook")
        val c = act.applicationContext
        app.bg(Bg.io, { Webhook.setEnabled(c, on) }, failed = { busy.remove("webhook"); fill() }) {
            busy.remove("webhook")
            app.log("SETUP_WEBHOOK", "on" to on)
            fill()
        }
    }

    private fun setWifiTrust(name: String, on: Boolean) {
        val c = act.applicationContext
        app.bg(Bg.io, { Webhook.setWifiTrusted(c, name, on) }) {
            msgs["webhook"] = (if (on) "Trusted “$name”." else "Removed “$name”.") to Tone.OK
            fill()
        }
    }

    /** Wi-Fi names need Location (and "all the time" for calls with the screen off) — same flow as the Location row. */
    private fun askLocationForWifiName() {
        val fine = act.checkSelfPermission(FINE) == android.content.pm.PackageManager.PERMISSION_GRANTED
        if (!fine) request("location", listOf(FINE, COARSE), REQ_LOCATION)
        else request("bg_location", NeedUi.runtime(Need.BACKGROUND_LOCATION), REQ_BG_LOCATION)
    }

    private fun savePort() {
        val v = portText?.trim()?.toIntOrNull()
        if (v == null || v !in 1024..65535) { msgs["webhook"] = "Use a port from 1024 to 65535." to Tone.BAD; fill(); return }
        app.hideKeyboard()
        val c = act.applicationContext
        app.bg(Bg.io, { Webhook.setPort(c, v) }) { ok ->
            msgs["webhook"] = (if (ok) "Port saved: $v." else "Use a port from 1024 to 65535.") to (if (ok) Tone.OK else Tone.BAD)
            portText = null
            fill()
        }
    }

    private fun fillTiles() {
        val sdk = Build.VERSION.SDK_INT
        val tileMacros = (1..3).map { FastmoorTiles.bound(act, it).size }
        val widgets = try { FastmoorWidgets.allIds(act).size } catch (_: Exception) { 0 }
        val st = buildList {
            val t = tileMacros.count { it > 0 }
            add(if (t == 0) "No tiles set up" else "$t tile${if (t == 1) "" else "s"} set up")
            add(if (widgets == 0) "no widgets" else "$widgets widget${if (widgets == 1) "" else "s"}")
        }.joinToString(" · ")
        update("tiles", null, st, "$sdk|$tileMacros|$widgets") { b ->
            b.addView(body("Run a macro from Quick Settings or from your home screen. No permission needed."))
            b.addView(u.text("Quick Settings tiles", Theme.T_SMALL, p.text, medium = true), u.lp(top = 12))
            steps(b, listOf(
                "In a macro, add the trigger “Quick Settings tile” and pick tile 1, 2 or 3.",
                "Put the tile in Quick Settings: swipe down twice, tap the pencil (Edit) at the top (older Samsung: ⋮ › Edit buttons) and drag “Fastmoor 1” in" +
                    if (sdk >= 33) ", or use a button below." else ".",
                "Tap the tile to run the macro. Its conditions are still checked. On the lock screen it asks you to unlock first, unless the trigger allows running while locked.",
            ))
            if (sdk >= 33) {
                b.addView(note("Add to Quick Settings:"), u.lp(top = 12))
                val row = u.horizontal()
                for (slot in 1..3) {
                    val bt = u.button("Tile $slot", Btn.OUTLINE) { addTile(slot) }.apply { contentDescription = "Add tile Fastmoor $slot to Quick Settings" }
                    row.addView(bt, u.lp(0, WRAP, 1f, end = if (slot < 3) 8 else 0))
                }
                b.addView(row, u.lp(top = 6))
            }
            b.addView(u.text("Home-screen widgets", Theme.T_SMALL, p.text, medium = true), u.lp(top = 16))
            steps(b, listOf(
                "Long-press an empty spot on the home screen › Widgets › Fastmoor. Pick the small (1×1) or wide (2×1) one.",
                "Choose the macro it runs. To change it later, long-press the widget › Settings (or Reconfigure).",
                "Or open a macro and tap “Add widget”. Its conditions are still checked when you tap the widget.",
            ))
        }
    }

    private fun addTile(slot: Int) {
        val ok = FastmoorTiles.requestAdd(act, slot) { m -> app.toast(m) }
        if (!ok) app.toast("Add it from the Quick Settings edit screen.")
    }
}
