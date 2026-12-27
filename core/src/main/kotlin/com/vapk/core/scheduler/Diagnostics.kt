package com.vapk.core.scheduler

import com.vapk.core.config.jsonQuote
import java.util.Locale

/** Structured local diagnostics boundary; platform layer decides how/where lines are persisted. */
fun interface DiagnosticsSink {
    fun emit(schema: String, event: String, fields: Map<String, Any?>)
}

object DiagnosticsPrivacy {
    /** Never persist these keys, even if a caller accidentally includes them. */
    private val forbiddenKeys = setOf(
        "url", "subscriptionurl", "token", "uuid", "password", "cipher", "privatekey", "private_key",
        "shortid", "short_id", "headers", "authorization", "cookie", "useragent", "user_agent",
        "ssid", "bssid", "serial", "imei", "phone", "latencyurl", "speedurl",
    )
    private val urlRegex = Regex("""(?:https?|socks5h?)://\S+""", RegexOption.IGNORE_CASE)
    private val tokenQueryRegex = Regex("""(?i)(token|key|secret|password|auth|uuid)=[^&\s]+""")
    private const val MAX_TEXT_LENGTH = 256
    const val MAX_EVENT_BYTES = 8192

    fun sanitize(value: Any?, redactEndpoints: Boolean = false): Any? = when (value) {
        null -> null
        is Map<*, *> -> {
            val out = LinkedHashMap<String, Any?>()
            for ((rawKey, rawValue) in value) {
                val key = rawKey?.toString() ?: continue
                if (key.lowercase(Locale.ROOT) in forbiddenKeys) continue
                if (redactEndpoints && key.lowercase(Locale.ROOT) in setOf("endpoint", "nodename", "subscriptionname")) {
                    out[key] = rawValue?.toString()?.let { "redacted:${stableShortHash(it)}" }
                } else {
                    out[key] = sanitize(rawValue, redactEndpoints)
                }
            }
            out
        }
        is Iterable<*> -> value.map { sanitize(it, redactEndpoints) }
        is Array<*> -> value.map { sanitize(it, redactEndpoints) }
        is String -> sanitizeText(value)
        is Number, is Boolean -> value
        else -> sanitizeText(value.toString())
    }

    fun sanitizeText(text: String): String {
        val redacted = tokenQueryRegex.replace(urlRegex.replace(text, "<url>")) { m ->
            "${m.groupValues[1]}=<redacted>"
        }
        return if (redacted.length > MAX_TEXT_LENGTH) redacted.take(MAX_TEXT_LENGTH - 3) + "..." else redacted
    }

    fun stableShortHash(value: String): String {
        val digest = java.security.MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
        return digest.take(6).joinToString("") { String.format(Locale.US, "%02x", it) }
    }
}

/**
 * Dependency-free JSONL emitter. One event becomes exactly one line; values are sanitized first.
 * No subscription URL/token/node credential fields are ever allowed through.
 */
class JsonlDiagnosticsSink(
    private val writeLine: (String) -> Unit,
    private val redactEndpoints: Boolean = false,
    private val clock: () -> Long = { System.currentTimeMillis() },
) : DiagnosticsSink {
    override fun emit(schema: String, event: String, fields: Map<String, Any?>) {
        val sanitized = DiagnosticsPrivacy.sanitize(fields, redactEndpoints) as? Map<String, Any?> ?: emptyMap()
        val payload = LinkedHashMap<String, Any?>()
        // Header fields are written last so caller fields can never overwrite them.
        payload.putAll(sanitized.filterKeys { it !in headerKeys })
        payload["v"] = 1
        payload["schema"] = schema
        payload["event"] = event
        payload["ts"] = clock()
        var line = toJson(payload)
        if (line.toByteArray(Charsets.UTF_8).size > DiagnosticsPrivacy.MAX_EVENT_BYTES) {
            // Drop the largest optional string fields until the event fits; never emit malformed JSON.
            val compact = LinkedHashMap(payload)
            compact.entries
                .filter { it.key !in headerKeys && it.value is String && (it.value as String).length > 64 }
                .sortedByDescending { (it.value as String).length }
                .forEach { (k, v) -> compact[k] = (v as String).take(64) + "..." }
            line = toJson(compact)
        }
        if (line.toByteArray(Charsets.UTF_8).size > DiagnosticsPrivacy.MAX_EVENT_BYTES) {
            // Hard cap even for oversized nested structures: emit a minimal valid event.
            val minimal = LinkedHashMap<String, Any?>()
            minimal["v"] = 1
            minimal["schema"] = schema
            minimal["event"] = event
            minimal["ts"] = clock()
            minimal["truncated"] = true
            minimal["originalBytes"] = line.length
            line = toJson(minimal)
        }
        writeLine(line)
    }

    companion object {
        private val headerKeys = setOf("v", "schema", "event", "ts")

        fun toJson(value: Any?): String = when (value) {
            null -> "null"
            is String -> jsonQuote(value)
            is Boolean -> value.toString()
            is Int, is Long, is Short, is Byte -> value.toString()
            is Float, is Double -> {
                val d = (value as Number).toDouble()
                if (d.isFinite()) String.format(Locale.US, "%.6f", d).trimEnd('0').trimEnd('.') else "null"
            }
            is Map<*, *> -> value.entries.joinToString(",", "{", "}") { (k, v) ->
                "${jsonQuote(k?.toString() ?: "")}:${toJson(v)}"
            }
            is Iterable<*> -> value.joinToString(",", "[", "]") { toJson(it) }
            is Array<*> -> value.joinToString(",", "[", "]") { toJson(it) }
            else -> jsonQuote(value.toString())
        }
    }
}
