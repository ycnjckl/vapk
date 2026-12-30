package com.vapk.core.rules

import com.vapk.core.config.SharedDns

/**
 * Parses and normalizes user-supplied direct domain rules.
 *
 * Accepted token forms (separated by newlines, commas, semicolons or whitespace):
 *  - example.com / .example.com / *.example.com / domain:example.com -> suffix rule
 *  - full:mail.example.com / =mail.example.com -> exact rule
 *  - # starts a line comment
 */
object DirectDomainRules {
    const val MAX_ENTRIES = 256
    private const val DOMAIN_PREFIX = "domain:"
    private const val FULL_PREFIX = "full:"

    private val separators = Regex("""[\s,;，；]+""")
    private val hostChars = Regex("""^[a-z0-9.-]+$""")
    private val ipv4Like = Regex("""^\d{1,3}(\.\d{1,3}){3}$""")
    private val numericChars = Regex("""^[0-9a-fA-F:.]+$""")

    /** Returns canonical Xray domain entries (`domain:` / `full:`), deduplicated in input order. */
    fun xrayEntries(raw: String): List<String> = parse(raw).map { it.xrayEntry }

    /** Returns user-facing canonical lines (suffix entries without the `domain:` prefix). */
    fun sanitize(raw: String): String = parse(raw).joinToString("\n") { it.displayToken }

    /** Returns a single-line comma separated representation for text fields. */
    fun formatInline(raw: String): String = parse(raw).joinToString(", ") { it.displayToken }

    fun normalizeDnsServer(raw: String?): String {
        val text = raw?.trim()?.removeSurrounding("[", "]").orEmpty()
        if (text.isEmpty()) return SharedDns.DOMESTIC_SERVER
        return if (isIpLiteral(text)) text.lowercase() else SharedDns.DOMESTIC_SERVER
    }

    private data class Entry(val host: String, val exact: Boolean) {
        val displayToken: String get() = if (exact) "$FULL_PREFIX$host" else host
        val xrayEntry: String get() = if (exact) "$FULL_PREFIX$host" else "$DOMAIN_PREFIX$host"
    }

    private fun parse(raw: String): List<Entry> {
        val out = LinkedHashMap<String, Entry>()
        raw.lineSequence().forEach { line ->
            val content = line.substringBefore('#')
            content.split(separators).forEach { token ->
                if (out.size >= MAX_ENTRIES) return out.values.toList()
                parseToken(token)?.let { entry ->
                    out.putIfAbsent(entry.xrayEntry, entry)
                }
            }
        }
        return out.values.toList()
    }

    private fun parseToken(rawToken: String): Entry? {
        var token = rawToken.trim().trim('"', '\'')
        if (token.isEmpty()) return null
        var exact = false
        val lower = token.lowercase()
        when {
            lower.startsWith(FULL_PREFIX) -> {
                exact = true
                token = token.substring(FULL_PREFIX.length)
            }
            lower.startsWith(DOMAIN_PREFIX) -> token = token.substring(DOMAIN_PREFIX.length)
            token.startsWith("=") -> {
                exact = true
                token = token.substring(1)
            }
            token.startsWith("*.") -> token = token.substring(2)
            token.startsWith(".") -> token = token.substring(1)
        }
        val host = token.trim().trimEnd('.').lowercase()
        if (!isValidHost(host)) return null
        return Entry(host, exact)
    }

    private fun isValidHost(host: String): Boolean {
        if (host.isEmpty() || host.length > 253) return false
        if (!hostChars.matches(host)) return false
        return host.split('.').all { label ->
            label.isNotEmpty() &&
                label.length <= 63 &&
                label.first().isLetterOrDigit() &&
                label.last().isLetterOrDigit() &&
                label.all { it.isLetterOrDigit() || it == '-' }
        }
    }

    private fun isIpLiteral(text: String): Boolean {
        if (!numericChars.matches(text)) return false
        if (!text.contains(':')) {
            if (!ipv4Like.matches(text)) return false
            if (text.split('.').any { it.toIntOrNull() !in 0..255 }) return false
        } else if (text.none { it.isDigit() || it in 'a'..'f' || it in 'A'..'F' }) {
            return false
        }
        return runCatching { java.net.InetAddress.getByName(text) }.isSuccess
    }
}
