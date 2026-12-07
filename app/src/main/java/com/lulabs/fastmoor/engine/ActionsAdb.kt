package com.lulabs.fastmoor.engine

import android.content.Context
import android.net.wifi.WifiManager
import com.lulabs.fastmoor.adb.SelfAdb
import com.lulabs.fastmoor.core.Bg
import java.util.concurrent.Callable
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/** Serialises self-ADB work on core.Bg.adb (single thread) so ADB operations never overlap. */
internal object AdbExec {
    fun <T> call(timeoutMs: Long = 60_000L, block: () -> T): T =
        if (Thread.currentThread().name == "fastmoor-adb") block()
        else Bg.adb.submit(Callable { block() }).get(timeoutMs, TimeUnit.MILLISECONDS)

    fun shell(ctx: Context, cmd: String, timeoutMs: Long = 20_000L): SelfAdb.Result = try {
        call(timeoutMs + 20_000L) { SelfAdb.shell(ctx, cmd, timeoutMs) }
    } catch (e: TimeoutException) {
        SelfAdb.Result(false, "ADB busy (timed out)")
    } catch (e: Exception) {
        SelfAdb.Result(false, "adb error: ${e.cause?.message ?: e.message ?: e.javaClass.simpleName}")
    }

    /** Shell output that signals failure even though the ADB call itself worked. */
    fun badOutput(out: String): Boolean {
        val o = out.lowercase()
        return listOf("exception", "error", "unknown command", "usage:", "not found", "permission denial", "invalid", "failed")
            .any { o.contains(it) }
    }
}

/** Actions that run as the adb shell user over the self-ADB link (Registry Need.ADB, except fixed_port → Actions and force_stop → MoreActions). */
internal object AdbActions {
    val TYPES = setOf("wifi_set", "mobile_data_set", "airplane_set", "bluetooth_set", "tap", "swipe", "type_text", "key_event",
        "shell")

    fun run(rc: RunCtx, type: String, p: Map<String, String>): Res {
        val ctx = rc.ctx
        if (!SelfAdb.isPaired(ctx)) return Res(false, "ADB link down: pair Fastmoor in Setup first")
        return when (type) {
            "wifi_set" -> toggle(ctx, p["state"], { wifiOn(ctx) }, { "svc wifi ${en(it)}" }, { "cmd wifi set-wifi-enabled ${if (it) "enabled" else "disabled"}" })
            "mobile_data_set" -> toggle(ctx, p["state"], { global(ctx, "mobile_data") }, { "svc data ${en(it)}" }, null)
            "airplane_set" -> toggle(ctx, p["state"], { global(ctx, "airplane_mode_on") }, { "cmd connectivity airplane-mode ${en(it)}" },
                { "settings put global airplane_mode_on ${if (it) 1 else 0} && am broadcast -a android.intent.action.AIRPLANE_MODE --ez state $it" })
            "bluetooth_set" -> toggle(ctx, p["state"], { global(ctx, "bluetooth_on") }, { "cmd bluetooth_manager ${en(it)}" }, { "svc bluetooth ${en(it)}" })
            "tap" -> {
                val x = p["x"]?.trim()?.toIntOrNull(); val y = p["y"]?.trim()?.toIntOrNull()
                if (x == null || y == null || x < 0 || y < 0) Res(false, "bad position") else simple(ctx, "input tap $x $y")
            }
            "swipe" -> {
                val v = listOf("x1", "y1", "x2", "y2").map { p[it]?.trim()?.toIntOrNull() }
                val ms = (p["ms"]?.trim()?.toIntOrNull() ?: 300).coerceIn(1, 10_000)
                if (v.any { it == null || it < 0 }) Res(false, "bad position") else simple(ctx, "input swipe ${v.joinToString(" ")} $ms")
            }
            "type_text" -> {
                val t = p["text"] ?: ""
                if (t.isEmpty()) Res(false, "nothing to type") else simple(ctx, "input text ${ShellText.inputText(t)}")
            }
            "key_event" -> ShellText.keyName(p["key"])?.let { simple(ctx, "input keyevent KEYCODE_$it") } ?: Res(false, "bad key")
            "shell" -> shell(ctx, p)
            else -> Res(false, "unknown adb action $type")
        }
    }

    private fun en(on: Boolean) = if (on) "enable" else "disable"

    private fun wifiOn(ctx: Context): Boolean? = try { ctx.applicationContext.getSystemService(WifiManager::class.java)?.isWifiEnabled } catch (_: Exception) { null }

    private fun global(ctx: Context, key: String): Boolean? = DeviceState.globalInt(ctx, key, -1).let { if (it < 0) null else it == 1 }

    private fun simple(ctx: Context, cmd: String): Res {
        val r = AdbExec.shell(ctx, cmd)
        if (!r.ok) return Res(false, r.message)
        val out = r.output.trim()
        return if (AdbExec.badOutput(out)) Res(false, out.take(100)) else Res(true, out.take(60))
    }

    private fun shell(ctx: Context, p: Map<String, String>): Res {
        val cmd = p["command"]?.trim() ?: ""
        if (cmd.isEmpty()) return Res(false, "no command")
        val r = AdbExec.shell(ctx, cmd, 30_000L)
        if (!r.ok) return Res(false, r.message)
        val out = r.output.trimEnd('\n', '\r')
        p["save_to"]?.trim()?.takeIf { Vars.validUserName(it) }?.let { Store.setVar(ctx, it, out) }
        return Res(true, out.lineSequence().firstOrNull()?.take(80) ?: "")
    }

    /**
     * On/off/toggle: read the current state, send [primary], verify (≤5 s), then try [fallback] if the state didn't change.
     * When the state can't be read, success = ADB call ok and no error text in the output.
     */
    private fun toggle(ctx: Context, state: String?, read: () -> Boolean?, primary: (Boolean) -> String, fallback: ((Boolean) -> String)?): Res {
        val cur = read()
        val target = ShellText.target(state, cur ?: false)
        if (cur == target && state != "toggle") return Res(true, "already ${if (target) "on" else "off"}")
        val r = AdbExec.shell(ctx, primary(target))
        if (!r.ok) return Res(false, r.message)
        if (verify(read, target)) return Res(true, if (target) "on" else "off")
        if (fallback != null) {
            val f = AdbExec.shell(ctx, fallback(target))
            if (f.ok && verify(read, target)) return Res(true, "${if (target) "on" else "off"} (fallback)")
            if (read() == null) return Res(f.ok && !AdbExec.badOutput(f.output), f.output.trim().take(80).ifEmpty { f.message })
        }
        if (read() == null) return Res(!AdbExec.badOutput(r.output), r.output.trim().take(80))
        return Res(false, "state didn't change: ${r.output.trim().take(80)}")
    }

    private fun verify(read: () -> Boolean?, target: Boolean): Boolean {
        val end = System.currentTimeMillis() + 5000
        while (System.currentTimeMillis() < end) {
            val v = read() ?: return false
            if (v == target) return true
            Thread.sleep(300)
        }
        return false
    }
}
