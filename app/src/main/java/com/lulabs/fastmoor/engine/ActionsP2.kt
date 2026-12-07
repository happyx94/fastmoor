package com.lulabs.fastmoor.engine

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import com.lulabs.fastmoor.FastmoorAccessibilityService
import java.util.ArrayDeque
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** Phase-2 actions (speak + screen actions). Runs on the runner pool. Dispatched from Actions.run. */
internal object P2Actions {
    val TYPES: Set<String> = Coverage.ACTIONS_P2

    fun run(rc: RunCtx, type: String, p: Map<String, String>): Res = when (type) {
        "speak" -> Speaker.speak(rc, p)
        "tap_text" -> Screen.tapText(rc, p)
        "read_screen" -> Screen.read(rc, p)
        "wait_for_text" -> Screen.waitFor(rc, p)
        else -> Res(false, "unknown action $type")
    }
}

/**
 * Screen actions through Fastmoor's accessibility service: find nodes by text / content description, click them (or tap
 * their bounds with a gesture), read the visible text. AccessibilityNodeInfo calls are binder calls, fine off the main thread.
 */
internal object Screen {
    private const val MAX_NODES = 4000
    const val OFF_MSG = A11ySetting.OFF_MSG

    /** Why a screen action can't run now: off in Settings, or on but not bound (adb UI automation connected). */
    private fun unavailable(rc: RunCtx): String = A11ySetting.unavailableMsg(FastmoorAccessibilityService.enabledInSettings(rc.ctx))

    private fun pkgOf(p: Map<String, String>): String? = p["package"]?.trim()?.takeIf { ShellText.validPackage(it) }

    /** Window roots to search: the active window first, then other app/system windows by layer (top first). */
    private fun roots(svc: AccessibilityService, pkg: String?, activeOnly: Boolean): List<AccessibilityNodeInfo> {
        val out = ArrayList<AccessibilityNodeInfo>()
        // The service subscribes only to window-state events, so its client-side node/window cache misses in-window
        // changes (a Settings sub-page opening in the same window kept returning the old tree on API 34-36 in CI).
        // Drop the cache before every scan so each read fetches the live tree (API 33+); older releases refresh the root.
        if (android.os.Build.VERSION.SDK_INT >= 33) try { svc.clearCache() } catch (_: Exception) {}
        val active = try { svc.rootInActiveWindow?.also { if (android.os.Build.VERSION.SDK_INT < 33) it.refresh() } } catch (_: Exception) { null }
        if (active != null && (pkg == null || active.packageName?.toString() == pkg)) out.add(active)
        if (activeOnly && pkg == null && out.isNotEmpty()) return out
        val wins = try { svc.windows } catch (_: Exception) { emptyList<AccessibilityWindowInfo>() }
        for (w in wins.sortedByDescending { it.layer }) {
            if (w.type != AccessibilityWindowInfo.TYPE_APPLICATION && w.type != AccessibilityWindowInfo.TYPE_SYSTEM) continue
            val r = try { w.root } catch (_: Exception) { null } ?: continue
            if (active != null && r == active) continue
            if (pkg != null && r.packageName?.toString() != pkg) continue
            out.add(r)
            if (activeOnly) break
        }
        return out
    }

    /** Breadth-first walk (screen order, top-down) over visible nodes; stops when [f] returns true. */
    private fun walk(root: AccessibilityNodeInfo, f: (AccessibilityNodeInfo) -> Boolean): Boolean {
        val q = ArrayDeque<AccessibilityNodeInfo>()
        q.add(root)
        var n = 0
        while (q.isNotEmpty() && n++ < MAX_NODES) {
            val node = q.removeFirst()
            if (node.isVisibleToUser && f(node)) return true
            for (i in 0 until node.childCount) {
                val c = try { node.getChild(i) } catch (_: Exception) { null } ?: continue
                q.add(c)
            }
        }
        return false
    }

    private fun rank(n: AccessibilityNodeInfo, want: String, mode: String): Int =
        maxOf(ScreenMatch.rank(n.text?.toString(), want, mode), ScreenMatch.rank(n.contentDescription?.toString(), want, mode))

    private fun label(n: AccessibilityNodeInfo): String =
        ScreenMatch.norm(n.text?.toString()).ifEmpty { ScreenMatch.norm(n.contentDescription?.toString()) }

    /** The node itself or the nearest ancestor (≤8 up) that is clickable and enabled, or null. */
    private fun tapTarget(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        var cur: AccessibilityNodeInfo? = node
        var depth = 0
        while (cur != null && depth++ < 8) {
            if (cur.isClickable && cur.isEnabled) return cur
            cur = try { cur.parent } catch (_: Exception) { null }
        }
        return null
    }

    /** First match only (wait_for_text: any match proves the text is there). */
    private fun find(svc: AccessibilityService, want: String, mode: String, pkg: String?, activeOnly: Boolean = false): AccessibilityNodeInfo? {
        for (r in roots(svc, pkg, activeOnly)) {
            var hit: AccessibilityNodeInfo? = null
            walk(r) { if (rank(it, want, mode) > 0) { hit = it; true } else false }
            if (hit != null) return hit
        }
        return null
    }

    /** Best match across every window (review P1): exact beats whole-word beats contains, then tappable, then screen order. */
    private fun findBest(svc: AccessibilityService, want: String, mode: String, pkg: String?): AccessibilityNodeInfo? {
        val nodes = ArrayList<AccessibilityNodeInfo>()
        val cands = ArrayList<ScreenMatch.Cand>()
        for (r in roots(svc, pkg, activeOnly = false)) {
            walk(r) {
                val k = rank(it, want, mode)
                if (k > 0) { cands.add(ScreenMatch.Cand(k, tapTarget(it) != null, nodes.size)); nodes.add(it) }
                nodes.size >= 64 // enough candidates
            }
            if (cands.any { it.rank == 3 && it.tappable }) break // active window first; an exact tappable hit settles it
        }
        val i = ScreenMatch.best(cands)
        return if (i >= 0) nodes[i] else null
    }

    fun tapText(rc: RunCtx, p: Map<String, String>): Res {
        val svc = FastmoorAccessibilityService.instance ?: return Res(false, unavailable(rc))
        val want = p["text"]?.trim() ?: ""
        if (want.isEmpty()) return Res(false, "no text to find")
        val mode = p["match"] ?: "exact"
        val node = findBest(svc, want, mode, pkgOf(p)) ?: return Res(false, "“${want.take(40)}” isn't on the screen")
        val got = label(node).take(40)
        val what = if (got.equals(ScreenMatch.norm(want), ignoreCase = true)) "“$got”" else "“$got” (wanted “${want.take(40)}”)"
        val target = tapTarget(node)
        if (target != null && try { target.performAction(AccessibilityNodeInfo.ACTION_CLICK) } catch (_: Exception) { false })
            return Res(true, "tapped $what")
        if (p["fallback"] == "false") return Res(false, "$what isn't tappable")
        val b = Rect()
        node.getBoundsInScreen(b)
        if (b.isEmpty) return Res(false, "$what has no position on screen")
        val x = b.exactCenterX(); val y = b.exactCenterY()
        return if (gestureTap(svc, x, y)) Res(true, "tapped $what at ${x.toInt()},${y.toInt()}") else Res(false, "the tap gesture was cancelled")
    }

    private fun gestureTap(svc: AccessibilityService, x: Float, y: Float): Boolean {
        val path = Path().apply { moveTo(x, y) }
        val g = GestureDescription.Builder().addStroke(GestureDescription.StrokeDescription(path, 0L, 60L)).build()
        val done = CountDownLatch(1)
        val ok = AtomicBoolean(false)
        val sent = try {
            svc.dispatchGesture(g, object : AccessibilityService.GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription?) { ok.set(true); done.countDown() }
                override fun onCancelled(gestureDescription: GestureDescription?) { done.countDown() }
            }, null)
        } catch (_: Exception) { false }
        if (!sent) return false
        done.await(3, TimeUnit.SECONDS)
        return ok.get()
    }

    fun read(rc: RunCtx, p: Map<String, String>): Res {
        val svc = FastmoorAccessibilityService.instance ?: return Res(false, unavailable(rc))
        val name = p["save_to"]?.trim() ?: ""
        if (!Vars.validUserName(name)) return Res(false, if (Vars.reserved(name)) "“$name” is a built-in name" else "choose a variable to save the text to")
        val pkg = pkgOf(p)
        val root = roots(svc, pkg, activeOnly = true).firstOrNull()
            ?: return Res(false, if (pkg != null) "$pkg isn't on the screen" else "no window to read")
        val lines = ArrayList<String?>()
        walk(root) { n ->
            val t = n.text?.toString()
            val d = n.contentDescription?.toString()
            if (!t.isNullOrBlank()) lines.add(t)
            if (!d.isNullOrBlank() && ScreenMatch.norm(d) != ScreenMatch.norm(t)) lines.add(d)
            false
        }
        val text = ScreenText.join(lines)
        Store.setVar(rc.ctx, name, text)
        return Res(true, "${text.length} chars from ${root.packageName ?: "screen"}")
    }

    fun waitFor(rc: RunCtx, p: Map<String, String>): Res {
        if (FastmoorAccessibilityService.instance == null) return Res(false, unavailable(rc))
        val want = p["text"]?.trim() ?: ""
        if (want.isEmpty()) return Res(false, "no text to wait for")
        val mode = p["match"] ?: "contains"
        val secs = (p["seconds"]?.trim()?.toIntOrNull() ?: 10).coerceIn(1, 300)
        val pkg = pkgOf(p)
        val t0 = System.currentTimeMillis()
        val end = t0 + secs * 1000L
        var found = false
        while (true) {
            val svc = FastmoorAccessibilityService.instance ?: break
            if (find(svc, want, mode, pkg) != null) { found = true; break }
            if (rc.cancel.get()) return Res(false, "cancelled")
            if (System.currentTimeMillis() >= end) break
            // Each pass walks every window's tree: poll quickly at first, then back off (battery, foreground-app jank).
            Thread.sleep(if (System.currentTimeMillis() - t0 < 5_000L) 400L else 1_000L)
        }
        p["save_to"]?.trim()?.takeIf { Vars.validUserName(it) }?.let { Store.setVar(rc.ctx, it, found.toString()) }
        val took = NumFmt.fmt(Math.round((System.currentTimeMillis() - t0) / 100.0) / 10.0)
        return if (found) Res(true, "found after ${took}s") else Res(false, "not found after ${secs}s")
    }
}
