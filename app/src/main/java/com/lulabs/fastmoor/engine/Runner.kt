package com.lulabs.fastmoor.engine

import android.content.Context
import android.util.Log
import com.lulabs.fastmoor.core.EventLog
import java.time.ZoneId
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Future
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

internal class Res(val ok: Boolean, val msg: String = "")

/** One macro run (or a nested run_macro). [cancel] is shared down the run_macro chain. */
internal class RunCtx(val ctx: Context, val macro: Macro, val trigger: String, val data: Map<String, String>, val depth: Int, val cancel: AtomicBoolean,
                      /** Set by the "stop" action: skip the rest of this macro (not a cancellation). */
                      val halt: AtomicBoolean = AtomicBoolean(false)) {
    val lookup: (String) -> String? = { Runner.lookup(this, it) }
}

/**
 * Runs macros off the main thread on a bounded pool. One run per macro at a time, 30 runs / 10 min / macro,
 * identical trigger events debounced per macro for 1.5 s, constraints checked on the pool thread.
 */
internal object Runner {
    const val MAX_DEPTH = 3
    private const val TAG = "FastmoorEngine"
    private val seq = AtomicInteger()
    private val pool = ThreadPoolExecutor(4, 4, 30, TimeUnit.SECONDS, LinkedBlockingQueue(64)) { r ->
        Thread(r, "fastmoor-macro-${seq.incrementAndGet()}").apply { isDaemon = true }
    }.apply { allowCoreThreadTimeOut(true) }
    private val running = ConcurrentHashMap<String, AtomicBoolean>()
    private val rate = RateLimiter(30, 10 * 60 * 1000L)
    private val debounce = Debouncer(1500L)

    fun isRunning(id: String) = running.containsKey(id)

    fun stop(id: String) { running[id]?.set(true) }

    /** Match an event against enabled macros, log TRIGGER, submit runs. Returns the submitted runs. Call off the main thread. */
    fun dispatch(ctx: Context, type: String, data: Map<String, String>): List<Future<*>> {
        val target = if (type in TriggerMatch.TARGETED) data["macro_id"] else null
        var ssidMissing = false
        val matched = Store.macros().filter { m ->
            m.enabled && (target == null || m.id == target) && m.triggers.any { t ->
                val ok = TriggerMatch.matches(t, type, data)
                if (!ok && t.type == type && TriggerMatch.needsSsid(t) && TriggerMatch.normSsid(data["ssid"]) == null) ssidMissing = true
                ok
            }
        }
        if (ssidMissing) DeviceState.warnSsidOnce(ctx, "trigger_$type")
        if (matched.isEmpty()) return emptyList()
        val key = TriggerMatch.eventKey(type, data)
        val now = System.currentTimeMillis()
        val fresh = matched.filter { m -> !debounce.drop(m.id + "|" + key, now).also { if (it) Log.d(TAG, "debounced ${m.name} $key") } }
        if (fresh.isEmpty()) return emptyList()
        EventLog.add(ctx, "TRIGGER", "type" to type, *logFields(type, data))
        return fresh.mapNotNull { submit(ctx, it, type, data, checkConstraints = true) }
    }

    /** Submit one run. Null when skipped (already running / rate limit / pool full). */
    fun submit(ctx: Context, m: Macro, trigger: String, data: Map<String, String>, checkConstraints: Boolean): Future<*>? {
        val cancel = AtomicBoolean(false)
        if (running.putIfAbsent(m.id, cancel) != null) { skip(ctx, m, "already_running"); return null }
        if (!rate.allow(m.id, System.currentTimeMillis())) { running.remove(m.id, cancel); skip(ctx, m, "rate_limit"); return null }
        return try {
            pool.submit(Runnable {
                try { execute(ctx, m, trigger, data, checkConstraints, cancel) }
                catch (t: Throwable) { EventLog.add(ctx, "MACRO_ERROR", "name" to m.name, "ex" to "${t.javaClass.simpleName}:${t.message}") }
                finally { running.remove(m.id, cancel) }
            })
        } catch (e: RejectedExecutionException) {
            running.remove(m.id, cancel); skip(ctx, m, "busy"); null
        }
    }

    private fun skip(ctx: Context, m: Macro, reason: String) = EventLog.add(ctx, "MACRO_SKIP", "name" to m.name, "reason" to reason)

    private fun execute(ctx: Context, m0: Macro, trigger: String, data: Map<String, String>, checkConstraints: Boolean, cancel: AtomicBoolean) {
        val m = Store.get(m0.id) ?: m0
        val rc = RunCtx(ctx, m, trigger, data, 0, cancel)
        if (checkConstraints && !Conditions.all(ctx, m.conds, m.condMode, rc.lookup)) { skip(ctx, m, "constraints"); return }
        rate.record(m.id, System.currentTimeMillis())
        EventLog.add(ctx, "MACRO_RUN", "name" to m.name, "trigger" to trigger)
        val t0 = System.currentTimeMillis()
        val done = runSteps(rc, m.steps)
        if (!done) EventLog.add(ctx, "MACRO_CANCELLED", "name" to m.name, "ms" to (System.currentTimeMillis() - t0))
    }

    /** Returns false when the run was cancelled. */
    fun runSteps(rc: RunCtx, steps: List<Step>): Boolean {
        for (s in steps) {
            if (rc.cancel.get() || Thread.currentThread().isInterrupted) return false
            if (rc.halt.get()) return true
            if (!s.enabled) continue
            runStep(rc, s)
        }
        return !rc.cancel.get()
    }

    private fun runStep(rc: RunCtx, s: Step) {
        val ctx = rc.ctx
        if (s.type == "if") {
            val ok = try { Conditions.all(ctx, s.conds, s.condMode, rc.lookup) } catch (e: Exception) { false }
            act(ctx, "if", Res(true, if (ok) "then" else "else"))
            runSteps(rc, if (ok) s.then else s.otherwise)
            return
        }
        val saveTo = s.params["save_to"]?.trim()?.takeIf { Vars.validUserName(it) }
        val w0 = if (saveTo != null) Store.varWriteCount(saveTo) else 0L
        val res = try {
            val defaults = Conditions.withDefaults(Kind.ACTION, s.type, s.params)
            // Shell commands get each variable value as ONE quoted word, so outside text (SSID, HTTP replies,
            // earlier output) can't inject extra commands (review P1).
            val p = if (s.type == "shell") defaults.mapValues { (k, v) ->
                if (k == "command") Vars.substitute(v) { n -> rc.lookup(n)?.let { ShellText.quote(it) } } else Vars.substitute(v, rc.lookup)
            } else Vars.substituteAll(defaults, rc.lookup)
            when (s.type) {
                "wait" -> waitStep(rc, p["seconds"]?.trim()?.toDoubleOrNull() ?: 5.0)
                "set_var" -> setVar(rc, p)
                "log" -> { EventLog.add(ctx, "LOG", "text" to (p["text"] ?: "")); Res(true) }
                "run_macro" -> runMacro(rc, p["macro"]?.trim() ?: "")
                "stop" -> stopStep(rc, p["macro"]?.trim() ?: "")
                else -> Actions.run(rc, s.type, p)
            }
        } catch (e: InterruptedException) {
            rc.cancel.set(true); Res(false, "cancelled")
        } catch (e: Exception) {
            Res(false, "${e.javaClass.simpleName}: ${e.message ?: ""}")
        }
        act(ctx, s.type, res)
        // 0.2.1: a failed step that never wrote its save_to variable leaves it empty instead of unset, so a later
        // ${name} doesn't print literally; the Log says why (value itself never logged).
        if (saveTo != null && !res.ok && Store.varWriteCount(saveTo) == w0) {
            Store.setVar(ctx, saveTo, Vars.failedSaveValue(s.type))
            EventLog.add(ctx, "VAR_EMPTY", "name" to saveTo, "type" to s.type, "why" to "action_failed")
        }
    }

    private fun act(ctx: Context, type: String, r: Res) {
        val msg = r.msg.replace('\n', ';').trim().take(120)
        if (msg.isEmpty()) EventLog.add(ctx, "ACTION", "type" to type, "ok" to r.ok)
        else EventLog.add(ctx, "ACTION", "type" to type, "ok" to r.ok, "msg" to msg)
    }

    /** Interruptible sleep: stops early when the run is cancelled (macro disabled/deleted/stopped). */
    private fun waitStep(rc: RunCtx, seconds: Double): Res {
        val total = (seconds.coerceIn(0.0, 3600.0) * 1000).toLong()
        val end = System.currentTimeMillis() + total
        while (true) {
            if (rc.cancel.get()) return Res(false, "cancelled")
            val left = end - System.currentTimeMillis()
            if (left <= 0) return Res(true, "${NumFmt.fmt(seconds)}s")
            Thread.sleep(minOf(left, 250L))
        }
    }

    private fun setVar(rc: RunCtx, p: Map<String, String>): Res {
        val name = p["name"]?.trim() ?: ""
        if (!Vars.validUserName(name)) return Res(false, if (Vars.reserved(name)) "“$name” is a built-in name" else "bad variable name")
        val v = Vars.apply(Store.getVar(name), p["op"] ?: "set", p["value"] ?: "") ?: return Res(false, "not a number")
        Store.setVar(rc.ctx, name, v)
        return Res(true, "$name set (${v.length} chars)") // value not logged (it is often a text/OTP); see Variables
    }

    private fun runMacro(rc: RunCtx, ref: String): Res {
        if (ref.isEmpty()) return Res(false, "no macro chosen")
        if (rc.depth + 1 > MAX_DEPTH) return Res(false, "depth_limit")
        val target = Store.macros().let { all -> all.firstOrNull { it.name.trim().equals(ref, ignoreCase = true) } ?: all.firstOrNull { it.id == ref } }
            ?: return Res(false, "no macro named $ref")
        val child = RunCtx(rc.ctx, target, rc.trigger, rc.data, rc.depth + 1, rc.cancel)
        val ok = runSteps(child, target.steps)
        return Res(ok, if (ok) target.name else "cancelled")
    }

    /** Blank = halt this macro after this step; otherwise cancel another running macro by name (or id). */
    private fun stopStep(rc: RunCtx, ref: String): Res {
        if (ref.isEmpty() || ref.equals(rc.macro.name.trim(), ignoreCase = true) || ref == rc.macro.id) { rc.halt.set(true); return Res(true, "stopped") }
        val target = Store.macros().let { all -> all.firstOrNull { it.name.trim().equals(ref, ignoreCase = true) } ?: all.firstOrNull { it.id == ref } }
            ?: return Res(false, "no macro named $ref")
        val was = running[target.id] != null
        stop(target.id)
        return Res(true, if (was) "stopped ${target.name}" else "${target.name} wasn't running")
    }

    /** Trigger data keys that carry message/notification/caller content: logged as a length only (privacy, P2 lanes). */
    internal fun logFields(type: String, data: Map<String, String>): Array<Pair<String, Any?>> =
        TriggerLog.fields(type, data).map { it.first to (it.second as Any?) }.toTypedArray()

    /** `${name}` lookup: built-ins first, then trigger data (`${trigger_<key>}`), then user variables. */
    fun lookup(rc: RunCtx, name: String): String? {
        val now = System.currentTimeMillis()
        return when (name) {
            "battery" -> DeviceState.batteryLevel(rc.ctx).toString()
            "ip" -> DeviceState.ip(rc.ctx)
            "time" -> TimeLogic.hhmm(now, ZoneId.systemDefault())
            "date" -> TimeLogic.date(now, ZoneId.systemDefault())
            "trigger" -> rc.trigger
            "ssid" -> DeviceState.ssid(rc.ctx) ?: ""
            "macro" -> rc.macro.name
            else -> if (name.startsWith("trigger_")) rc.data[name.removePrefix("trigger_")] ?: Store.getVar(name) else Store.getVar(name)
        }
    }

    /** Wait for submitted runs (receivers keep their goAsync alive until macros finish). */
    fun await(futures: List<Future<*>>, timeoutMs: Long) {
        val end = System.currentTimeMillis() + timeoutMs
        for (f in futures) {
            val left = end - System.currentTimeMillis()
            if (left <= 0) return
            try { f.get(left, TimeUnit.MILLISECONDS) } catch (_: Exception) {}
        }
    }
}
