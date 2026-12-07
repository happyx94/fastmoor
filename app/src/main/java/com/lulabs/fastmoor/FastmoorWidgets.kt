package com.lulabs.fastmoor

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.widget.RemoteViews
import com.lulabs.fastmoor.core.EventLog
import com.lulabs.fastmoor.core.de
import com.lulabs.fastmoor.engine.Engine
import com.lulabs.fastmoor.engine.Store

/**
 * Home-screen widgets (phase 2): 1x1 [FastmoorWidgetSmall] and 2x1 [FastmoorWidgetWide]. Each widget is bound to one macro
 * (WidgetConfigActivity, or the pin request from the editor). Tap → ShortcutActivity (action SHORTCUT, extra macro_id,
 * extra source=widget) → fires the `widget` trigger when the macro has one, otherwise runs it like a shortcut;
 * conditions are checked either way. Unbound / deleted macro → tap opens the picker again.
 */
abstract class FastmoorWidgetBase : AppWidgetProvider() {
    override fun onUpdate(context: Context, mgr: AppWidgetManager, ids: IntArray) {
        for (id in ids) FastmoorWidgets.render(context, mgr, id)
    }

    override fun onDeleted(context: Context, ids: IntArray) {
        for (id in ids) { FastmoorWidgets.unbind(context, id); EventLog.add(context, "WIDGET_DELETED", "id" to id) }
    }

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == FastmoorWidgets.ACTION_PINNED) {
            val id = intent.getIntExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, AppWidgetManager.INVALID_APPWIDGET_ID)
            val macro = intent.getStringExtra(Engine.EXTRA_MACRO_ID)
            val req = intent.getIntExtra(FastmoorWidgets.EXTRA_PIN_REQ, -1)
            // Only for a fresh, still-unbound widget of ours (the receiver is exported, as widget providers must be),
            // and only with the one-time nonce we put in our own pin-callback PendingIntent (review P2: no forged binds).
            // One request id per pin, so several pins (same macro or not) can be outstanding at once.
            val nonceOk = macro != null && req > 0 && FastmoorWidgets.takePinNonce(context, req, macro, intent.getStringExtra(FastmoorWidgets.EXTRA_NONCE))
            if (id != AppWidgetManager.INVALID_APPWIDGET_ID && macro != null && nonceOk && FastmoorWidgets.boundMacro(context, id) == null &&
                id in FastmoorWidgets.allIds(context)) FastmoorWidgets.bind(context, id, macro, "pin")
            else EventLog.add(context, "WIDGET_PIN_IGNORED", "id" to id, "nonce_ok" to nonceOk)
            return
        }
        super.onReceive(context, intent)
    }

    override fun onAppWidgetOptionsChanged(context: Context, mgr: AppWidgetManager, id: Int, newOptions: Bundle?) {
        FastmoorWidgets.render(context, mgr, id)
    }
}

class FastmoorWidgetSmall : FastmoorWidgetBase()
class FastmoorWidgetWide : FastmoorWidgetBase()

object FastmoorWidgets {
    const val ACTION_PINNED = "com.lulabs.fastmoor.action.WIDGET_PINNED"
    const val EXTRA_SOURCE = "source"
    const val EXTRA_NONCE = "pin_nonce"
    const val EXTRA_PIN_REQ = "pin_req"
    private const val PIN_TTL_MS = 24 * 60 * 60_000L
    /** A launcher that still opens the configure activity right after a pin gets RESULT_OK within this window. */
    private const val PINNED_RECENT_MS = 2 * 60_000L
    private const val PREFS = "fastmoor_widgets"
    private const val PIN_REQ_MIN = 1_000_000
    private val rnd = java.security.SecureRandom()
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var watching = false
    private val flashing = HashSet<String>()
    private val refresh = Runnable { appCtx?.let { updateAll(it); FastmoorTiles.refresh(it) } }
    @Volatile private var appCtx: Context? = null

    private fun prefs(ctx: Context) = ctx.applicationContext.de().getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun boundMacro(ctx: Context, id: Int): String? = prefs(ctx).getString("w$id", null)

    fun bind(ctx: Context, id: Int, macroId: String, via: String) {
        val e = prefs(ctx).edit().putString("w$id", macroId)
        if (via == "pin") e.putLong("pt$id", System.currentTimeMillis()) else e.remove("pt$id")
        e.apply()
        EventLog.add(ctx, "WIDGET_BOUND", "id" to id, "macro" to macroId, "via" to via)
        render(ctx, AppWidgetManager.getInstance(ctx), id)
    }

    fun unbind(ctx: Context, id: Int) { prefs(ctx).edit().remove("w$id").remove("pt$id").apply() }

    /** [id] was bound by a pin callback in the last couple of minutes (and still is). */
    fun pinnedRecently(ctx: Context, id: Int): Boolean {
        val at = prefs(ctx).getLong("pt$id", 0L)
        return at > 0L && System.currentTimeMillis() - at in 0..PINNED_RECENT_MS && boundMacro(ctx, id) != null
    }

    /**
     * True once for pin request [req] when it was saved by [requestPin] for [macroId] with this [nonce]; the request is
     * consumed either way. Prefs: `pin_<req>` = "macroId\nnonce\nsavedAtMs".
     */
    @Synchronized fun takePinNonce(ctx: Context, req: Int, macroId: String, nonce: String?): Boolean {
        val saved = prefs(ctx).getString("pin_$req", null) ?: return false
        prefs(ctx).edit().remove("pin_$req").apply()
        val parts = saved.split('\n')
        if (parts.size < 2 || parts[0] != macroId) return false
        return nonce != null && java.security.MessageDigest.isEqual(parts[1].toByteArray(), nonce.toByteArray())
    }

    /** Drop pin requests the user never completed (sheet dismissed) and the old one-per-macro `pin_<macroId>` keys. */
    private fun prunePins(ctx: Context) {
        val sp = prefs(ctx)
        val now = System.currentTimeMillis()
        val stale = sp.all.filter { (k, v) ->
            k.startsWith("pin_") && (k.removePrefix("pin_").toIntOrNull() == null || v !is String ||
                v.split('\n').getOrNull(2)?.toLongOrNull()?.let { now - it !in 0..PIN_TTL_MS } != false)
        }.keys
        if (stale.isNotEmpty()) sp.edit().apply { stale.forEach { remove(it) } }.apply()
    }

    fun providers(ctx: Context) = listOf(ComponentName(ctx, FastmoorWidgetSmall::class.java), ComponentName(ctx, FastmoorWidgetWide::class.java))

    fun allIds(ctx: Context): IntArray {
        val mgr = AppWidgetManager.getInstance(ctx) ?: return IntArray(0)
        return providers(ctx).flatMap { c -> try { mgr.getAppWidgetIds(c).toList() } catch (_: Exception) { emptyList() } }.toIntArray()
    }

    fun updateAll(ctx: Context) {
        val mgr = AppWidgetManager.getInstance(ctx) ?: return
        for (id in allIds(ctx)) try { render(ctx, mgr, id) } catch (_: Exception) {}
    }

    /** Keep widgets (and QS tiles) in step with macro edits. Called once from Engine.init. */
    fun watch(ctx: Context) {
        if (watching) return
        watching = true
        appCtx = ctx.applicationContext
        Store.addListener { main.removeCallbacks(refresh); main.postDelayed(refresh, 400) }
        // Once at process start: QS tiles are ACTIVE_TILE (no rebind on every panel open), so push their state now.
        main.postDelayed(refresh, 1500)
    }

    /** Show "Running…" on widgets bound to [macroId] for a moment after a tap. */
    fun flash(ctx: Context, macroId: String) {
        val app = ctx.applicationContext
        synchronized(flashing) { flashing.add(macroId) }
        updateAll(app)
        main.postDelayed({ synchronized(flashing) { flashing.remove(macroId) }; updateAll(app) }, 2500)
    }

    fun render(ctx: Context, mgr: AppWidgetManager, id: Int) {
        val info = try { mgr.getAppWidgetInfo(id) } catch (_: Exception) { null }
        val wide = info?.provider?.className == FastmoorWidgetWide::class.java.name
        val rv = RemoteViews(ctx.packageName, if (wide) R.layout.widget_wide else R.layout.widget_small)
        val macroId = boundMacro(ctx, id)
        val m = macroId?.let { Engine.get(ctx, it) }
        val running = macroId != null && (synchronized(flashing) { macroId in flashing } || Engine.isRunning(macroId))
        val name = m?.name?.trim()?.ifEmpty { "Macro" }
        val label = when {
            m != null -> name!!
            macroId != null -> if (wide) "Macro deleted" else "Deleted"
            else -> if (wide) "Tap to choose a macro" else "Choose"
        }
        val sub = when {
            m == null -> if (macroId != null) "Tap to choose another" else "Fastmoor"
            !m.enabled -> "Off in Fastmoor"
            running -> "Running…"
            else -> "Tap to run"
        }
        rv.setTextViewText(R.id.widget_label, label)
        if (wide) rv.setTextViewText(R.id.widget_sub, sub)
        rv.setContentDescription(android.R.id.background, if (m != null) "Run $label. $sub" else "Fastmoor widget. $sub")
        rv.setOnClickPendingIntent(android.R.id.background, if (m != null) runIntent(ctx, id, m.id) else configIntent(ctx, id))
        try { mgr.updateAppWidget(id, rv) } catch (_: Exception) {}
    }

    private fun runIntent(ctx: Context, id: Int, macroId: String): PendingIntent {
        val i = Intent(Engine.SHORTCUT_ACTION).setComponent(ComponentName(ctx, ShortcutActivity::class.java))
            .setData(Uri.parse("fastmoor://widget/$id")).putExtra(Engine.EXTRA_MACRO_ID, macroId).putExtra(Engine.EXTRA_TOKEN, Engine.shortcutToken(ctx, macroId)).putExtra(EXTRA_SOURCE, "widget")
            .putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, id).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return PendingIntent.getActivity(ctx, 5000 + id, i, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    }

    private fun configIntent(ctx: Context, id: Int): PendingIntent {
        val i = Intent(AppWidgetManager.ACTION_APPWIDGET_CONFIGURE).setComponent(ComponentName(ctx, WidgetConfigActivity::class.java))
            .setData(Uri.parse("fastmoor://widget-config/$id")).putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, id).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return PendingIntent.getActivity(ctx, 6000 + id, i, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    }

    /** Ask the launcher to place a widget already bound to [macroId]. False when the launcher can't pin widgets. */
    fun requestPin(ctx: Context, macroId: String, wide: Boolean): Boolean {
        val mgr = AppWidgetManager.getInstance(ctx) ?: return false
        if (!mgr.isRequestPinAppWidgetSupported) return false
        val provider = ComponentName(ctx, if (wide) FastmoorWidgetWide::class.java else FastmoorWidgetSmall::class.java)
        val nonce = java.util.UUID.randomUUID().toString()
        val req = synchronized(this) {
            prunePins(ctx)
            val sp = prefs(ctx)
            var r: Int
            do { r = PIN_REQ_MIN + rnd.nextInt(Int.MAX_VALUE - PIN_REQ_MIN) } while (sp.contains("pin_$r"))
            sp.edit().putString("pin_$r", macroId + "\n" + nonce + "\n" + System.currentTimeMillis()).apply()
            r
        }
        val cb = Intent(ACTION_PINNED).setComponent(provider).putExtra(Engine.EXTRA_MACRO_ID, macroId)
            .putExtra(EXTRA_PIN_REQ, req).putExtra(EXTRA_NONCE, nonce)
        // requestCode = the request id: each pin gets its own PendingIntent instead of replacing the previous one.
        val pi = PendingIntent.getBroadcast(ctx, req, cb, PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val ok = try { mgr.requestPinAppWidget(provider, null, pi) } catch (_: Exception) { false }
        if (!ok) prefs(ctx).edit().remove("pin_$req").apply()
        return ok
    }
}
