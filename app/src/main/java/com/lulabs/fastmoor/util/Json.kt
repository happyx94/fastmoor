package com.lulabs.fastmoor.util

/**
 * Minimal JSON (RFC 8259 subset) so the macro model is testable on a plain JVM (org.json is Android-only).
 * Values: null, Boolean, Long/Double (as Number), String, List<Any?>, Map<String, Any?> (insertion ordered).
 */
object Json {
    fun parse(s: String): Any? = Parser(s).run { val v = value(); ws(); if (i != s.length) err("trailing data"); v }

    fun stringify(v: Any?, indent: Int = 0): String = StringBuilder().also { write(it, v, indent, 0) }.toString()

    private fun write(sb: StringBuilder, v: Any?, indent: Int, level: Int) {
        when (v) {
            null -> sb.append("null")
            is Boolean -> sb.append(v)
            is Int, is Long, is Short, is Byte -> sb.append(v.toString())
            is Number -> { val d = v.toDouble(); if (d == Math.floor(d) && !d.isInfinite() && Math.abs(d) < 1e15) sb.append(d.toLong()) else sb.append(d) }
            is String -> quote(sb, v)
            is Map<*, *> -> {
                sb.append('{')
                var first = true
                for ((k, x) in v) {
                    if (!first) sb.append(',')
                    first = false
                    nl(sb, indent, level + 1)
                    quote(sb, k.toString()); sb.append(if (indent > 0) ": " else ":")
                    write(sb, x, indent, level + 1)
                }
                if (!first) nl(sb, indent, level)
                sb.append('}')
            }
            is List<*> -> {
                sb.append('[')
                var first = true
                for (x in v) {
                    if (!first) sb.append(',')
                    first = false
                    nl(sb, indent, level + 1)
                    write(sb, x, indent, level + 1)
                }
                if (!first) nl(sb, indent, level)
                sb.append(']')
            }
            else -> quote(sb, v.toString())
        }
    }

    private fun nl(sb: StringBuilder, indent: Int, level: Int) {
        if (indent <= 0) return
        sb.append('\n'); repeat(indent * level) { sb.append(' ') }
    }

    private fun quote(sb: StringBuilder, s: String) {
        sb.append('"')
        for (c in s) {
            when (c) {
                '"' -> sb.append("\\\""); '\\' -> sb.append("\\\\")
                '\n' -> sb.append("\\n"); '\r' -> sb.append("\\r"); '\t' -> sb.append("\\t")
                '\b' -> sb.append("\\b"); '\u000c' -> sb.append("\\f")
                else -> if (c < ' ') sb.append(String.format("\\u%04x", c.code)) else sb.append(c)
            }
        }
        sb.append('"')
    }

    class JsonException(msg: String) : Exception(msg)

    private class Parser(val s: String) {
        var i = 0
        var depth = 0
        fun err(m: String): Nothing = throw JsonException("$m at $i")
        fun ws() { while (i < s.length && s[i].isWhitespace()) i++ }
        /** Nesting cap so a hostile paste can't overflow the stack (StackOverflowError isn't an Exception). */
        fun <T> nest(f: () -> T): T { if (++depth > 64) err("nested too deep"); try { return f() } finally { depth-- } }
        fun value(): Any? {
            ws()
            if (i >= s.length) err("unexpected end")
            return when (val c = s[i]) {
                '{' -> nest { obj() }; '[' -> nest { arr() }; '"' -> str()
                't' -> lit("true", true); 'f' -> lit("false", false); 'n' -> lit("null", null)
                else -> if (c == '-' || c.isDigit()) num() else err("unexpected '$c'")
            }
        }
        fun lit(w: String, v: Any?): Any? { if (!s.startsWith(w, i)) err("bad literal"); i += w.length; return v }
        fun num(): Number {
            val st = i
            if (s[i] == '-') i++
            while (i < s.length && (s[i].isDigit() || s[i] in ".eE+-")) i++
            val t = s.substring(st, i)
            return if (t.any { it in ".eE" }) t.toDouble() else t.toLongOrNull() ?: t.toDouble()
        }
        fun str(): String {
            i++
            val sb = StringBuilder()
            while (true) {
                if (i >= s.length) err("unterminated string")
                val c = s[i++]
                when (c) {
                    '"' -> return sb.toString()
                    '\\' -> {
                        if (i >= s.length) err("bad escape")
                        when (val e = s[i++]) {
                            '"' -> sb.append('"'); '\\' -> sb.append('\\'); '/' -> sb.append('/')
                            'b' -> sb.append('\b'); 'f' -> sb.append('\u000c'); 'n' -> sb.append('\n')
                            'r' -> sb.append('\r'); 't' -> sb.append('\t')
                            'u' -> { if (i + 4 > s.length) err("bad \\u"); sb.append(s.substring(i, i + 4).toInt(16).toChar()); i += 4 }
                            else -> err("bad escape '$e'")
                        }
                    }
                    else -> sb.append(c)
                }
            }
        }
        fun obj(): Map<String, Any?> {
            i++
            val m = LinkedHashMap<String, Any?>()
            ws()
            if (i < s.length && s[i] == '}') { i++; return m }
            while (true) {
                ws(); if (i >= s.length || s[i] != '"') err("expected key")
                val k = str(); ws()
                if (i >= s.length || s[i] != ':') err("expected ':'")
                i++
                m[k] = value(); ws()
                if (i >= s.length) err("unterminated object")
                if (s[i] == ',') { i++; continue }
                if (s[i] == '}') { i++; return m }
                err("expected ',' or '}'")
            }
        }
        fun arr(): List<Any?> {
            i++
            val l = ArrayList<Any?>()
            ws()
            if (i < s.length && s[i] == ']') { i++; return l }
            while (true) {
                l.add(value()); ws()
                if (i >= s.length) err("unterminated array")
                if (s[i] == ',') { i++; continue }
                if (s[i] == ']') { i++; return l }
                err("expected ',' or ']'")
            }
        }
    }
}
