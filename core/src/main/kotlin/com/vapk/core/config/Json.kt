package com.vapk.core.config

import java.util.Locale

/** Tiny dependency-free JSON writer used by the core config generator. */
class JsonObj {
    private val entries = LinkedHashMap<String, String>()

    fun str(key: String, value: String?) {
        if (value != null) entries[key] = quote(value)
    }

    fun num(key: String, value: Int) { entries[key] = value.toString() }
    fun num(key: String, value: Long) { entries[key] = value.toString() }
    fun num(key: String, value: Double) { entries[key] = String.format(Locale.US, "%.2f", value) }
    fun bool(key: String, value: Boolean) { entries[key] = value.toString() }

    fun raw(key: String, json: String) { entries[key] = json }

    fun strArray(key: String, values: List<String>) {
        entries[key] = values.joinToString(",", "[", "]") { quote(it) }
    }

    fun obj(key: String, block: JsonObj.() -> Unit) {
        entries[key] = buildObj(block)
    }

    fun objArray(key: String, items: List<JsonObj.() -> Unit>) {
        entries[key] = items.joinToString(",", "[", "]") { buildObj(it) }
    }

    fun build(): String = entries.entries.joinToString(",", "{", "}") { (k, v) -> "${quote(k)}:$v" }
}

fun buildObj(block: JsonObj.() -> Unit): String = JsonObj().apply(block).build()

fun jsonQuote(value: String): String = quote(value)

private fun quote(value: String): String {
    val sb = StringBuilder(value.length + 2)
    sb.append('"')
    for (ch in value) {
        when (ch) {
            '"' -> sb.append("\\\"")
            '\\' -> sb.append("\\\\")
            '\b' -> sb.append("\\b")
            '\u000C' -> sb.append("\\f")
            '\n' -> sb.append("\\n")
            '\r' -> sb.append("\\r")
            '\t' -> sb.append("\\t")
            else -> if (ch.code < 0x20) sb.append(String.format(Locale.US, "\\u%04x", ch.code)) else sb.append(ch)
        }
    }
    sb.append('"')
    return sb.toString()
}
