package com.lulabs.fastmoor

import android.app.Activity
import android.app.PendingIntent
import android.app.StatusBarManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.drawable.Icon
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import com.lulabs.fastmoor.core.Bg
import com.lulabs.fastmoor.core.EventLog
import com.lulabs.fastmoor.engine.Engine
import com.lulabs.fastmoor.engine.Macro
import com.lulabs.fastmoor.engine.Runner
import com.lulabs.fastmoor.engine.TileSlots
import java.util.concurrent.ConcurrentHashMap

/**
 * Quick Settings tiles "Fastmoor 1/2/3" (phase 2). A macro binds to a slot with the `qs_tile` trigger (param slot).
 * Tap = fire `qs_tile` with data slot=N → every enabled macro bound to that slot runs if its conditions hold
 * (constraints ARE checked, like every other trigger). On the lock screen the macros with run_locked=true run at once;
 * if some bound macros don't allow it, Android then asks to unlock and those run (each macro runs once). If none
 * allows it, Android asks to unlock first and then the tile fires normally.
 * State: INACTIVE when idle, ACTIVE only while one of its macros runs, UNAVAILABLE when no macro is bound ("Not set up";
 * Android ignores taps on an unavailable tile — long-press opens Fastmoor via QS_TILE_PREFERENCES). All bound macros
 * off → tap opens Fastmoor.
 * The services are declared ACTIVE_TILE (manifest), so Android doesn't bind them on every panel open; Fastmoor pushes
 * updates with [FastmoorTiles.refresh] (macro edits, process start) and re-checks while a run is in progress.
 */
abstract class FastmoorTileBase(private val slot: Int) : TileService() {
    private val main = Handler(Looper.getMainLooper())
    private var listening = false
    private var runningUntil = 0L

    override fun onStartListening() {
        super.onStartListening()
        listening = true
        render()
    }

    override fun onStopListening() {
        listening = false
        main.removeCallbacksAndMessages(null)
        super.onStopListening()
    }

    override fun onTileAdded() {
        super.onTileAdded()
        EventLog.add(applicationContext, "TILE_ADDED", "slot" to slot)
        render()
    }

    override fun onTileRemoved() {
        EventLog.add(applicationContext, "TILE_REMOVED", "slot" to slot)
        super.onTileRemoved()
    }

    override fun onClick() {
        super.onClick()
        val ctx = applicationContext
        val bound = FastmoorTiles.bound(ctx, slot)
        val enabled = bound.filter { it.enabled }
        val locked = isLocked
        EventLog.add(ctx, "TILE_CLICK", "slot" to slot, "bound" to bound.size, "enabled" to enabled.size, "locked" to locked)
        if (enabled.isEmpty()) { openFastmoor(); return }
        if (locked) {
            val rest = enabled.filterNot { FastmoorTiles.runsLocked(it, slot) }
            when {
                rest.size == enabled.size -> unlockAndRun { fire(locked = false) } // none may run locked
                rest.isEmpty() -> fire(locked = true)
                else -> {
                    fire(locked = true) // the run_locked macros now…
                    val ids = rest.map { it.id }
                    unlockAndRun { runUnlocked(ids) } // …the others after unlock, without re-running the first ones
                }
            }
            return
        }
        fire(locked = false)
    }

    private fun fire(locked: Boolean) {
        val data = mutableMapOf("slot" to slot.toString())
        if (locked) data["locked"] = "true"
        Engine.fire(applicationContext, "qs_tile", data)
        markRunning()
    }

    /**
     * After unlock on a mixed tile: submit only the macros that didn't run on the lock screen, by id. Same checks as a
     * trigger run (enabled, still bound to this slot, constraints, already-running / rate limit) but no second
     * dispatch of `qs_tile`, which would match the run_locked macros again.
     */
    private fun runUnlocked(ids: List<String>) {
        val ctx = applicationContext
        val data = mapOf("slot" to slot.toString())
        EventLog.add(ctx, "TILE_UNLOCKED_RUN", "slot" to slot, "macros" to ids.size)
        Bg.io.execute {
            for (id in ids) {
                val m = Engine.get(ctx, id) ?: continue
                if (!m.enabled || FastmoorTiles.runsLocked(m, slot) ||
                    m.triggers.none { it.type == "qs_tile" && TileSlots.parse(it.params["slot"]) == slot }) continue
                try { Runner.submit(ctx, m, "qs_tile", data, checkConstraints = true) } catch (_: Exception) {}
            }
        }
        markRunning()
    }

    private fun markRunning() {
        runningUntil = System.currentTimeMillis() + 1500
        render()
        main.postDelayed({ if (listening) render() }, 1600)
        main.postDelayed({ if (listening) render() }, 5000)
        // Active tile: the system may unbind us before those run, so also ask it to rebind and re-render.
        FastmoorTiles.refreshLater(applicationContext, slot, 1600)
    }

    private fun openFastmoor() {
        val i = Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK).putExtra("tab", "macros")
        try {
            if (Build.VERSION.SDK_INT >= 34) {
                startActivityAndCollapse(PendingIntent.getActivity(this, 900 + slot, i, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
            } else {
                @Suppress("DEPRECATION")
                startActivityAndCollapse(i)
            }
        } catch (e: Exception) {
            EventLog.add(applicationContext, "TILE_OPEN_FAIL", "slot" to slot, "ex" to (e.message ?: e.javaClass.simpleName))
        }
    }

    private fun render() {
        val t = qsTile ?: return
        val ctx = applicationContext
        val bound = try { FastmoorTiles.bound(ctx, slot) } catch (_: Exception) { emptyList() }
        val enabled = bound.filter { it.enabled }
        val running = System.currentTimeMillis() < runningUntil || enabled.any { Engine.isRunning(it.id) }
        val name = TileSlots.label(slot, (enabled.ifEmpty { bound }).map { it.name })
        val sub = when {
            bound.isEmpty() -> "Not set up"
            enabled.isEmpty() -> "Off in Fastmoor"
            running -> "Running…"
            else -> "Tap to run"
        }
        t.label = name
        t.icon = Icon.createWithResource(this, R.drawable.ic_stat_fastmoor)
        t.state = when {
            bound.isEmpty() -> Tile.STATE_UNAVAILABLE
            running && enabled.isNotEmpty() -> Tile.STATE_ACTIVE
            else -> Tile.STATE_INACTIVE
        }
        if (Build.VERSION.SDK_INT >= 29) t.subtitle = sub
        if (Build.VERSION.SDK_INT >= 30) t.stateDescription = sub
        t.contentDescription = "Fastmoor tile $slot: $name. $sub"
        t.updateTile()
        FastmoorTiles.recheckWhileRunning(ctx, slot, running && enabled.isNotEmpty())
    }
}

class FastmoorTile1 : FastmoorTileBase(1)
class FastmoorTile2 : FastmoorTileBase(2)
class FastmoorTile3 : FastmoorTileBase(3)

object FastmoorTiles {
    fun cls(slot: Int): Class<out TileService> = when (slot) { 2 -> FastmoorTile2::class.java; 3 -> FastmoorTile3::class.java; else -> FastmoorTile1::class.java }

    fun component(ctx: Context, slot: Int) = ComponentName(ctx, cls(slot))

    /** Macros (enabled or not) with a qs_tile trigger on [slot]. */
    fun bound(ctx: Context, slot: Int): List<Macro> =
        Engine.macros(ctx).filter { m -> m.triggers.any { it.type == "qs_tile" && TileSlots.parse(it.params["slot"]) == slot } }

    fun runsLocked(m: Macro, slot: Int): Boolean =
        m.triggers.any { it.type == "qs_tile" && TileSlots.parse(it.params["slot"]) == slot && it.params["run_locked"] == "true" }

    private val main = Handler(Looper.getMainLooper())
    private val tokens: Map<Int, Any> = TileSlots.SLOTS.associateWith { Any() }
    private val runningSince = ConcurrentHashMap<Int, Long>()

    /** Ask Android to bind each tile and re-render it now (ACTIVE_TILE; no-op for a tile that isn't added). */
    fun refresh(ctx: Context) {
        for (s in TileSlots.SLOTS) try { TileService.requestListeningState(ctx, component(ctx, s)) } catch (_: Exception) {}
    }

    /** [refresh] one slot after [delayMs]; a newer request for the same slot replaces a pending one. */
    fun refreshLater(ctx: Context, slot: Int, delayMs: Long) {
        val app = ctx.applicationContext
        val token = tokens[slot] ?: return
        main.removeCallbacksAndMessages(token)
        main.postAtTime({ try { TileService.requestListeningState(app, component(app, slot)) } catch (_: Exception) {} },
            token, SystemClock.uptimeMillis() + delayMs)
    }

    /** While a slot's macro runs, re-check every 3 s for the first minute, then every 15 s, so ACTIVE never sticks. */
    fun recheckWhileRunning(ctx: Context, slot: Int, running: Boolean) {
        if (!running) { runningSince.remove(slot); return }
        val now = SystemClock.elapsedRealtime()
        val since = runningSince.getOrPut(slot) { now }
        refreshLater(ctx, slot, if (now - since < 60_000L) 3_000L else 15_000L)
    }

    /** Android 13+: system dialog "Add tile to Quick Settings?". [done] gets a short message on the main thread. */
    fun requestAdd(act: Activity, slot: Int, done: (String) -> Unit): Boolean {
        if (Build.VERSION.SDK_INT < 33) return false
        val sbm = act.getSystemService(StatusBarManager::class.java) ?: return false
        return try {
            sbm.requestAddTileService(component(act, slot), "Fastmoor $slot", Icon.createWithResource(act, R.drawable.ic_stat_fastmoor),
                act.mainExecutor) { code ->
                done(when (code) {
                    StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ADDED -> "Tile Fastmoor $slot added to Quick Settings."
                    StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ALREADY_ADDED -> "Tile Fastmoor $slot is already in Quick Settings."
                    StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_NOT_ADDED -> "Tile not added."
                    else -> "Your phone couldn't add the tile. Add it from the Quick Settings edit screen."
                })
            }
            true
        } catch (_: Exception) { false }
    }
}
