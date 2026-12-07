package com.lulabs.fastmoor.ui

import com.lulabs.fastmoor.engine.Cond
import com.lulabs.fastmoor.engine.Kind
import com.lulabs.fastmoor.engine.Macro
import com.lulabs.fastmoor.engine.Need
import com.lulabs.fastmoor.engine.Registry
import com.lulabs.fastmoor.engine.Step
import com.lulabs.fastmoor.engine.Trig

/* Mutable mirror of the immutable engine model, so nested editing (if/then/else) is plain list surgery. */

class ETrig(var type: String, var params: MutableMap<String, String>) {
    fun toModel() = Trig(type, LinkedHashMap(params))
    companion object { fun of(t: Trig) = ETrig(t.type, LinkedHashMap(t.params)) }
}

class ECond(var type: String, var params: MutableMap<String, String>, var negate: Boolean) {
    fun toModel() = Cond(type, LinkedHashMap(params), negate)
    companion object { fun of(c: Cond) = ECond(c.type, LinkedHashMap(c.params), c.negate) }
}

class EStep(
    var type: String,
    var params: MutableMap<String, String>,
    val conds: MutableList<ECond> = ArrayList(),
    var condMode: String = "all",
    val then: MutableList<EStep> = ArrayList(),
    val otherwise: MutableList<EStep> = ArrayList(),
    var enabled: Boolean = true,
) {
    fun toModel(): Step = Step(
        type, LinkedHashMap(params), conds.map { it.toModel() }, condMode,
        then.map { it.toModel() }, otherwise.map { it.toModel() }, enabled,
    )

    companion object {
        fun of(s: Step): EStep = EStep(
            s.type, LinkedHashMap(s.params), s.conds.mapTo(ArrayList()) { ECond.of(it) }, s.condMode,
            s.then.mapTo(ArrayList()) { of(it) }, s.otherwise.mapTo(ArrayList()) { of(it) }, s.enabled,
        )
    }
}

class EMacro(
    val id: String,
    var name: String,
    var enabled: Boolean,
    val triggers: MutableList<ETrig>,
    val conds: MutableList<ECond>,
    var condMode: String,
    val steps: MutableList<EStep>,
    val builtin: String?,
    val createdAt: Long,
) {
    fun toModel() = Macro(
        id, name.trim(), enabled, triggers.map { it.toModel() }, conds.map { it.toModel() }, condMode,
        steps.map { it.toModel() }, builtin, createdAt,
    )

    companion object {
        fun of(m: Macro) = EMacro(
            m.id, m.name, m.enabled, m.triggers.mapTo(ArrayList()) { ETrig.of(it) }, m.conds.mapTo(ArrayList()) { ECond.of(it) },
            m.condMode, m.steps.mapTo(ArrayList()) { EStep.of(it) }, m.builtin, m.createdAt,
        )
    }
}

object ModelText {
    fun condText(c: Cond): String = (if (c.negate) "not " else "") + Registry.summary(Kind.CONSTRAINT, c.type, c.params)

    /** "If Charging and not On Wi-Fi" for if-steps. */
    fun ifText(conds: List<Cond>, mode: String): String =
        if (conds.isEmpty()) "If (no conditions yet)" else "If " + conds.joinToString(if (mode == "any") " or " else " and ") { condText(it) }

    fun stepText(s: Step): String = if (s.type == "if") ifText(s.conds, s.condMode) else Registry.summary(Kind.ACTION, s.type, s.params)

    fun stepCount(steps: List<Step>): Int = steps.sumOf { 1 + stepCount(it.then) + stepCount(it.otherwise) }

    /** True when any enabled step (recursively) or constraint needs [need]. */
    fun needs(m: Macro, need: Need): Boolean =
        m.triggers.any { Registry.find(Kind.TRIGGER, it.type)?.needs?.contains(need) == true } ||
            condsNeed(m.conds, need) || stepsNeed(m.steps, need)

    private fun condsNeed(c: List<Cond>, need: Need) = c.any { Registry.find(Kind.CONSTRAINT, it.type)?.needs?.contains(need) == true }

    private fun stepsNeed(steps: List<Step>, need: Need): Boolean = steps.any { s ->
        s.enabled && (Registry.find(Kind.ACTION, s.type)?.needs?.contains(need) == true || condsNeed(s.conds, need) ||
            stepsNeed(s.then, need) || stepsNeed(s.otherwise, need))
    }

    fun triggerLine(m: Macro): String {
        if (m.triggers.isEmpty()) return "No trigger · runs from the Run button"
        val first = Registry.summary(Kind.TRIGGER, m.triggers[0].type, m.triggers[0].params)
        return if (m.triggers.size == 1) first else "$first · +${m.triggers.size - 1} more"
    }
}
