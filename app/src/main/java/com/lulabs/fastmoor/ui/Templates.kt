package com.lulabs.fastmoor.ui

import com.lulabs.fastmoor.engine.Cond
import com.lulabs.fastmoor.engine.Engine
import com.lulabs.fastmoor.engine.Macro
import com.lulabs.fastmoor.engine.Step
import com.lulabs.fastmoor.engine.Trig

/** One-tap starter macros for the empty Macros screen. */
object Templates {
    class T(val title: String, val detail: String, val make: () -> Macro)

    val all: List<T> = listOf(
        T("Charger in → Wi-Fi on + volume 30%", "When you plug in the charger, turn Wi-Fi on and set media volume to 30%.") {
            Macro(
                id = Engine.newId(), name = "Charger in: Wi-Fi + volume", enabled = true,
                triggers = listOf(Trig("power_connected")),
                steps = listOf(Step("wifi_set", mapOf("state" to "on")), Step("volume", mapOf("stream" to "media", "level" to "30"))),
                createdAt = System.currentTimeMillis(),
            )
        },
        T("Screen off at night → Do Not Disturb", "Between 22:00 and 07:00, turning the screen off switches Do Not Disturb to priority only.") {
            Macro(
                id = Engine.newId(), name = "Night: Do Not Disturb", enabled = true,
                triggers = listOf(Trig("screen_off")),
                conds = listOf(Cond("time_between", mapOf("from" to "22:00", "to" to "07:00"))),
                steps = listOf(Step("dnd", mapOf("mode" to "priority"))),
                createdAt = System.currentTimeMillis(),
            )
        },
        T("Agent command → run shell", "An AI agent or computer sends “battery”; Fastmoor runs a shell command and logs the result.") {
            Macro(
                id = Engine.newId(), name = "Agent: battery level", enabled = true,
                triggers = listOf(Trig("agent", mapOf("name" to "battery"))),
                steps = listOf(
                    Step("shell", mapOf("command" to "dumpsys battery | grep level", "save_to" to "battery_report")),
                    Step("log", mapOf("text" to "Battery: \${battery_report}")),
                ),
                createdAt = System.currentTimeMillis(),
            )
        },
    )
}
