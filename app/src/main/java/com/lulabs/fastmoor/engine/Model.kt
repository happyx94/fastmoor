package com.lulabs.fastmoor.engine

import com.lulabs.fastmoor.util.Json

/*
 * Macro model: WHEN any trigger fires, IF the constraints hold (all/any), DO the steps in order.
 * Params are always String→String (parsed by the engine at run time) so the UI can edit them generically
 * from Registry ParamSpecs and "${var}" substitution works everywhere.
 * Pure Kotlin (no android.*) — unit-tested on the JVM.
 */

data class Trig(val type: String, val params: Map<String, String> = emptyMap())

data class Cond(val type: String, val params: Map<String, String> = emptyMap(), val negate: Boolean = false)

/** An action. Control flow: type "if" uses [conds]/[condMode] with [then]/[otherwise]. */
data class Step(
    val type: String,
    val params: Map<String, String> = emptyMap(),
    val conds: List<Cond> = emptyList(),
    val condMode: String = "all",
    val then: List<Step> = emptyList(),
    val otherwise: List<Step> = emptyList(),
    val enabled: Boolean = true,
)

data class Macro(
    val id: String,
    val name: String,
    val enabled: Boolean = true,
    val triggers: List<Trig> = emptyList(),
    val conds: List<Cond> = emptyList(),
    val condMode: String = "all", // "all" | "any"
    val steps: List<Step> = emptyList(),
    /** Non-null for built-in macros (e.g. [BUILTIN_KEEP_ADB_WIFI]); built-ins can be toggled/edited but not deleted. */
    val builtin: String? = null,
    val createdAt: Long = 0L,
) {
    companion object {
        const val BUILTIN_KEEP_ADB_WIFI = "keep_adb_wifi"
    }
}

object MacroCodec {
    const val VERSION = 1

    fun encodeAll(macros: List<Macro>, vars: Map<String, String> = emptyMap()): String =
        Json.stringify(linkedMapOf("version" to VERSION, "macros" to macros.map { macroToMap(it) }, "vars" to vars), 1)

    class Decoded(val macros: List<Macro>, val vars: Map<String, String>)

    fun decodeAll(text: String): Decoded {
        val root = Json.parse(text) as? Map<*, *> ?: throw IllegalArgumentException("not an object")
        val ms = (root["macros"] as? List<*>)?.mapNotNull { (it as? Map<*, *>)?.let(::macroFromMap) } ?: emptyList()
        val vars = (root["vars"] as? Map<*, *>)?.entries?.associate { it.key.toString() to (it.value?.toString() ?: "") } ?: emptyMap()
        return Decoded(ms, vars)
    }

    fun macroToMap(m: Macro): Map<String, Any?> = linkedMapOf(
        "id" to m.id, "name" to m.name, "enabled" to m.enabled,
        "triggers" to m.triggers.map { linkedMapOf("type" to it.type, "params" to it.params) },
        "conds" to m.conds.map(::condToMap), "condMode" to m.condMode,
        "steps" to m.steps.map(::stepToMap), "builtin" to m.builtin, "createdAt" to m.createdAt,
    )

    fun condToMap(c: Cond): Map<String, Any?> = linkedMapOf("type" to c.type, "params" to c.params, "negate" to c.negate)

    fun stepToMap(s: Step): Map<String, Any?> {
        val m = linkedMapOf<String, Any?>("type" to s.type, "params" to s.params)
        if (s.conds.isNotEmpty()) m["conds"] = s.conds.map(::condToMap)
        if (s.condMode != "all") m["condMode"] = s.condMode
        if (s.then.isNotEmpty()) m["then"] = s.then.map(::stepToMap)
        if (s.otherwise.isNotEmpty()) m["otherwise"] = s.otherwise.map(::stepToMap)
        if (!s.enabled) m["enabled"] = false
        return m
    }

    private fun params(o: Any?): Map<String, String> =
        (o as? Map<*, *>)?.entries?.associate { it.key.toString() to (it.value?.toString() ?: "") } ?: emptyMap()

    fun condFromMap(m: Map<*, *>) = Cond(m["type"].toString(), params(m["params"]), m["negate"] == true)

    fun stepFromMap(m: Map<*, *>): Step = Step(
        type = m["type"].toString(), params = params(m["params"]),
        conds = (m["conds"] as? List<*>)?.mapNotNull { (it as? Map<*, *>)?.let(::condFromMap) } ?: emptyList(),
        condMode = m["condMode"]?.toString() ?: "all",
        then = (m["then"] as? List<*>)?.mapNotNull { (it as? Map<*, *>)?.let(::stepFromMap) } ?: emptyList(),
        otherwise = (m["otherwise"] as? List<*>)?.mapNotNull { (it as? Map<*, *>)?.let(::stepFromMap) } ?: emptyList(),
        enabled = m["enabled"] != false,
    )

    fun macroFromMap(m: Map<*, *>): Macro = Macro(
        id = m["id"]?.toString()?.trim()?.takeIf { it.isNotEmpty() && it != "null" } ?: "", name = m["name"]?.toString() ?: "Macro", enabled = m["enabled"] != false,
        triggers = (m["triggers"] as? List<*>)?.mapNotNull { t -> (t as? Map<*, *>)?.let { Trig(it["type"].toString(), params(it["params"])) } } ?: emptyList(),
        conds = (m["conds"] as? List<*>)?.mapNotNull { (it as? Map<*, *>)?.let(::condFromMap) } ?: emptyList(),
        condMode = m["condMode"]?.toString() ?: "all",
        steps = (m["steps"] as? List<*>)?.mapNotNull { (it as? Map<*, *>)?.let(::stepFromMap) } ?: emptyList(),
        builtin = m["builtin"]?.toString(),
        createdAt = (m["createdAt"] as? Number)?.toLong() ?: 0L,
    )

    /** The built-in "Keep Wireless debugging on" macro (first-run default, enabled). */
    fun builtinKeepAdbWifi(now: Long) = Macro(
        id = "builtin-keep-adb-wifi", name = "Keep Wireless debugging on", enabled = true,
        triggers = listOf(
            Trig("boot"), Trig("network_changed", mapOf("transport" to "wifi")), Trig("adb_wifi_off"),
            Trig("interval", mapOf("minutes" to "15")),
        ),
        steps = listOf(Step("adb_wifi_ensure"), Step("fixed_port", mapOf("only_if_enabled" to "true"))),
        builtin = Macro.BUILTIN_KEEP_ADB_WIFI, createdAt = now,
    )
}
