package com.lulabs.fastmoor.engine

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ShortcutInfo
import android.content.pm.ShortcutManager
import android.graphics.drawable.Icon
import android.os.Looper
import com.lulabs.fastmoor.R
import com.lulabs.fastmoor.ShortcutActivity
import com.lulabs.fastmoor.core.Bg
import com.lulabs.fastmoor.core.EventLog

/**
 * PUBLIC ENGINE API (contract used by UI + receivers). All methods are safe to call from the main thread: runs happen on
 * the runner pool, dispatch on core.Bg.io; store writes are small synchronous file writes.
 */
object Engine {
    const val SHORTCUT_ACTION = "com.lulabs.fastmoor.action.SHORTCUT"
    const val EXTRA_MACRO_ID = "macro_id"
    private val initLock = Any()
    @Volatile private var inited = false

    /** Load the store; on first run create the built-in "Keep Wireless debugging on" macro (enabled). Idempotent. */
    fun init(ctx: Context) {
        if (inited) return
        val app = ctx.applicationContext
        synchronized(initLock) {
            if (inited) return
            CrashHandler.install(app)
            val first = Store.load(app)
            if (first || Store.macros().none { it.builtin == Macro.BUILTIN_KEEP_ADB_WIFI })
                Store.put(app, MacroCodec.builtinKeepAdbWifi(System.currentTimeMillis()))
            try { Actions.ensureChannel(app) } catch (_: Exception) {}
            // Phase 2 (actions lane): keep home-screen widgets in step with macro edits.
            try { com.lulabs.fastmoor.FastmoorWidgets.watch(app) } catch (_: Throwable) {}
            inited = true
        }
        EventLog.add(app, "APP_START", "sdk" to android.os.Build.VERSION.SDK_INT, "macros" to Store.macros().size,
            "enabled" to Store.macros().count { it.enabled })
        TriggerHub.refresh(app)
    }

    fun macros(ctx: Context): List<Macro> { init(ctx); return Store.macros() }
    fun get(ctx: Context, id: String): Macro? = macros(ctx).firstOrNull { it.id == id }

    /** Insert or replace by id, persist, re-arm triggers. A run of a macro being disabled is cancelled. */
    fun save(ctx: Context, m: Macro) {
        init(ctx)
        val stored = Store.put(ctx, Webhook.withTokens(m)) // phase 2: webhook triggers get their secret token here
        if (!stored.enabled) Runner.stop(stored.id)
        TriggerHub.refresh(ctx)
    }

    /** Built-ins cannot be deleted (no-op). Cancels a running instance and disables its pinned shortcut. */
    fun delete(ctx: Context, id: String) {
        init(ctx)
        if (!Store.remove(ctx, id)) return
        Runner.stop(id)
        try {
            ctx.getSystemService(ShortcutManager::class.java)?.disableShortcuts(listOf(shortcutId(id)), "This macro was deleted")
        } catch (_: Exception) {}
        TriggerHub.refresh(ctx)
    }

    fun setEnabled(ctx: Context, id: String, enabled: Boolean) {
        init(ctx)
        val m = Store.get(id) ?: return
        if (m.enabled != enabled) Store.put(ctx, m.copy(enabled = enabled))
        if (!enabled) Runner.stop(id)
        TriggerHub.refresh(ctx)
    }

    fun newId(): String = "m" + java.lang.Long.toString(System.currentTimeMillis(), 36) + (100..999).random()

    fun vars(ctx: Context): Map<String, String> { init(ctx); return Store.vars() }
    fun setVar(ctx: Context, name: String, value: String) { init(ctx); Store.setVar(ctx, name, value) }
    /** Addition: delete a user variable. */
    fun removeVar(ctx: Context, name: String) { init(ctx); Store.removeVar(ctx, name) }

    /** A trigger event happened (type = Registry trigger id). Matching enabled macros run if constraints hold. Non-blocking. */
    fun fire(ctx: Context, trigger: String, data: Map<String, String> = emptyMap()) {
        init(ctx)
        val app = ctx.applicationContext
        Bg.io.execute { try { Runner.dispatch(app, trigger, data) } catch (t: Throwable) { android.util.Log.e("FastmoorEngine", "dispatch failed", t) } }
    }

    /**
     * Addition for receivers/jobs: dispatch on the calling (background) thread and wait up to [timeoutMs] for the runs
     * to finish so goAsync()/the job stays alive. Returns the number of runs started (-1 on the main thread = like [fire]).
     */
    fun fireAndWait(ctx: Context, trigger: String, data: Map<String, String> = emptyMap(), timeoutMs: Long = 25_000L): Int {
        init(ctx)
        if (Looper.myLooper() == Looper.getMainLooper()) { fire(ctx, trigger, data); return -1 }
        val f = Runner.dispatch(ctx.applicationContext, trigger, data)
        Runner.await(f, timeoutMs)
        return f.size
    }

    /** Run a macro's actions now (manual "Run" button / shortcut). Constraints are checked unless [ignoreConstraints]. */
    fun runNow(ctx: Context, id: String, reason: String = "manual", ignoreConstraints: Boolean = true) {
        init(ctx)
        val app = ctx.applicationContext
        Bg.io.execute {
            val m = Store.get(id)
            if (m == null) { EventLog.add(app, "MACRO_SKIP", "id" to id, "reason" to "not_found"); return@execute }
            if (reason == "shortcut") EventLog.add(app, "TRIGGER", "type" to "shortcut", "macro_id" to id)
            Runner.submit(app, m, reason, mapOf("macro_id" to id), checkConstraints = !ignoreConstraints)
        }
    }

    /** Agent trigger by name (trigger type "agent", param name). Returns true if any enabled macro matched. Off the main thread it waits (≤20 s) for the runs. */
    fun runByName(ctx: Context, name: String): Boolean {
        init(ctx)
        val data = mapOf("name" to name.trim())
        val matched = Store.macros().any { m -> m.enabled && m.triggers.any { TriggerMatch.matches(it, "agent", data) } }
        if (matched) fireAndWait(ctx, "agent", data, 20_000L)
        return matched
    }

    /** The built-in keep-wireless-debugging macro (the "keeper"). */
    fun keeperEnabled(ctx: Context): Boolean = macros(ctx).firstOrNull { it.builtin == Macro.BUILTIN_KEEP_ADB_WIFI }?.enabled ?: false

    /**
     * Enable/disable the keeper macro. Logs `KEEPER_ON|KEEPER_OFF via=<via>` only when [via] is given: the existing callers
     * (MacrosPage via=ui, AutomationReceiver via=broadcast) log it themselves, so the default avoids duplicate lines.
     */
    fun setKeeperEnabled(ctx: Context, on: Boolean, via: String? = null) {
        init(ctx)
        val m = Store.macros().firstOrNull { it.builtin == Macro.BUILTIN_KEEP_ADB_WIFI } ?: return
        setEnabled(ctx, m.id, on)
        if (via != null) EventLog.add(ctx, if (on) "KEEPER_ON" else "KEEPER_OFF", "via" to via)
    }

    fun addListener(l: () -> Unit) = Store.addListener(l)
    fun removeListener(l: () -> Unit) = Store.removeListener(l)

    /** Addition: cancel a running macro (interrupts waits; remaining steps are skipped). */
    fun stop(ctx: Context, id: String) = Runner.stop(id)
    fun isRunning(id: String): Boolean = Runner.isRunning(id)

    fun shortcutId(macroId: String) = "macro-$macroId"
    const val EXTRA_TOKEN = "token"

    /** Per-macro random secret carried only inside the pinned shortcut's intent (ShortcutActivity is exported). */
    fun shortcutToken(ctx: Context, macroId: String): String {
        val p = com.lulabs.fastmoor.core.Prefs.get(ctx)
        val k = "sc_tok_$macroId"
        p.getString(k, null)?.let { return it }
        val b = ByteArray(16).also { java.security.SecureRandom().nextBytes(it) }
        val t = b.joinToString("") { "%02x".format(it) }
        p.edit().putString(k, t).apply()
        return t
    }

    fun shortcutTokenOk(ctx: Context, macroId: String, token: String?): Boolean {
        val want = com.lulabs.fastmoor.core.Prefs.get(ctx).getString("sc_tok_$macroId", null) ?: return false
        if (token == null) return false
        return java.security.MessageDigest.isEqual(want.toByteArray(), token.toByteArray())
    }

    /** Addition: pin a home-screen shortcut that runs the macro. Label = shortcut trigger's label or the macro name. */
    fun pinShortcut(ctx: Context, id: String): Boolean {
        val m = get(ctx, id) ?: return false
        val sm = ctx.getSystemService(ShortcutManager::class.java) ?: return false
        if (!sm.isRequestPinShortcutSupported) return false
        val label = m.triggers.firstOrNull { it.type == "shortcut" }?.params?.get("label")?.takeIf { it.isNotBlank() } ?: m.name.ifBlank { "Macro" }
        val intent = Intent(SHORTCUT_ACTION).setComponent(ComponentName(ctx, ShortcutActivity::class.java))
            .putExtra(EXTRA_MACRO_ID, m.id).putExtra(EXTRA_TOKEN, shortcutToken(ctx, m.id)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val info = ShortcutInfo.Builder(ctx, shortcutId(m.id)).setShortLabel(label.take(24)).setLongLabel(label.take(60))
            .setIcon(Icon.createWithResource(ctx, R.mipmap.ic_launcher)).setIntent(intent).build()
        return try {
            try { sm.enableShortcuts(listOf(info.id)) } catch (_: Exception) {}
            sm.requestPinShortcut(info, null)
        } catch (e: Exception) { false }
    }
}

/** Logs `EVT CRASH thread= ex=<class:message>` then delegates to the previous handler. Installed once per process. */
internal class CrashHandler private constructor(private val app: Context, private val prev: Thread.UncaughtExceptionHandler?) :
    Thread.UncaughtExceptionHandler {
    override fun uncaughtException(t: Thread, e: Throwable) {
        try { EventLog.add(app, "CRASH", "thread" to t.name, "ex" to "${e.javaClass.name}:${e.message}") } catch (_: Throwable) {}
        if (prev != null) prev.uncaughtException(t, e) else { android.os.Process.killProcess(android.os.Process.myPid()); System.exit(10) }
    }

    companion object {
        fun install(app: Context) {
            val cur = Thread.getDefaultUncaughtExceptionHandler()
            if (cur is CrashHandler) return
            Thread.setDefaultUncaughtExceptionHandler(CrashHandler(app, cur))
        }
    }
}
