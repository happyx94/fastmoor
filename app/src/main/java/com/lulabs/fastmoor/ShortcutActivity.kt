package com.lulabs.fastmoor

import android.app.Activity
import android.os.Bundle
import android.widget.Toast
import com.lulabs.fastmoor.engine.Engine

/**
 * Launcher-shortcut trampoline (action com.lulabs.fastmoor.action.SHORTCUT, extra "macro_id"): runs the macro with its
 * constraints checked, without opening the UI, then finishes. The activity is exported (launchers need that), so the
 * intent must carry the macro's random shortcut token (Engine.shortcutToken) — other apps can't run macros by id.
 */
class ShortcutActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val id = intent?.getStringExtra(Engine.EXTRA_MACRO_ID)
        if (id != null) {
            Engine.init(applicationContext)
            val m = Engine.get(applicationContext, id)
            when {
                !Engine.shortcutTokenOk(applicationContext, id, intent?.getStringExtra(Engine.EXTRA_TOKEN)) ->
                    com.lulabs.fastmoor.core.EventLog.add(applicationContext, "MACRO_SKIP", "id" to id, "reason" to "bad_shortcut_token")
                m == null -> Toast.makeText(applicationContext, "This shortcut's macro was deleted.", Toast.LENGTH_SHORT).show()
                !m.enabled -> Toast.makeText(applicationContext, "“${m.name}” is turned off in Fastmoor.", Toast.LENGTH_SHORT).show()
                else -> if (intent?.getStringExtra(FastmoorWidgets.EXTRA_SOURCE) == "widget") runFromWidget(m) else Engine.runNow(applicationContext, id, "shortcut", ignoreConstraints = false)
            }
        }
        finish()
    }

    /**
     * Phase 2 (actions lane): a home-screen widget tap. Macros with a `widget` trigger get it fired (targeted at this
     * macro, so TRIGGER type=widget is logged by the runner); others run like a shortcut. Conditions are checked either way.
     */
    private fun runFromWidget(m: com.lulabs.fastmoor.engine.Macro) {
        val ctx = applicationContext
        val wid = intent?.getIntExtra(android.appwidget.AppWidgetManager.EXTRA_APPWIDGET_ID, -1) ?: -1
        com.lulabs.fastmoor.core.EventLog.add(ctx, "WIDGET_TAP", "id" to wid, "macro" to m.id)
        if (m.triggers.any { it.type == "widget" }) Engine.fire(ctx, "widget", mapOf("macro_id" to m.id))
        else Engine.runNow(ctx, m.id, "widget", ignoreConstraints = false)
        FastmoorWidgets.flash(ctx, m.id)
    }
}
