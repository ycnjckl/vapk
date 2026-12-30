package com.vapk.core.rules

import com.vapk.core.model.ProxyNode
import com.vapk.core.model.ProxyGroup
import com.vapk.core.model.RoutingRule
import java.util.Base64

enum class DomainKind { DOMAIN, SUFFIX, KEYWORD, REGEX }

data class GfwRule(
    val pattern: String,
    val kind: DomainKind,
    val exception: Boolean = false,
)

/**
 * Parses AutoProxy/gfwlist syntax. Supports both raw text and base64-encoded content.
 */
object GfwListParser {
    fun parse(raw: String): List<GfwRule> {
        val text = decodeIfNeeded(raw.trim())
        val rules = ArrayList<GfwRule>()
        val seen = HashSet<String>()
        text.lineSequence().forEach { line ->
            val trimmed = line.trim()
            if (trimmed.isEmpty() || trimmed.startsWith("!") || trimmed.startsWith("[")) return@forEach
            val rule = parseLine(trimmed) ?: return@forEach
            val key = "${rule.exception}|${rule.kind}|${rule.pattern.lowercase()}"
            if (seen.add(key)) rules.add(rule)
        }
        return rules
    }

    private fun parseLine(rawLine: String): GfwRule? {
        var line = rawLine.substringBefore('#').trim()
        if (line.isEmpty()) return null
        var exception = false
        if (line.startsWith("@@")) {
            exception = true
            line = line.substring(2)
        }
        if (line.startsWith("/") && line.endsWith("/") && line.length > 2) {
            return GfwRule(line.substring(1, line.length - 1), DomainKind.REGEX, exception)
        }
        if (line.startsWith("||")) {
            val host = cleanHost(line.removePrefix("||")) ?: return null
            return GfwRule(host, DomainKind.SUFFIX, exception)
        }
        if (line.startsWith("|")) {
            val rest = line.removePrefix("|")
            if (rest.contains("://")) {
                val host = ExtractHost.findHost(rest) ?: return null
                return GfwRule(host, DomainKind.DOMAIN, exception)
            }
            val host = cleanHost(rest) ?: return null
            return GfwRule(host, DomainKind.DOMAIN, exception)
        }
        if (line.contains("://")) {
            val host = ExtractHost.findHost(line) ?: return null
            return GfwRule(host, DomainKind.DOMAIN, exception)
        }
        if (line.contains('*')) {
            val cleaned = line.trim('*', '.', '^', '|')
            if (cleaned.isEmpty()) return null
            if (cleaned.contains('*')) {
                return GfwRule(cleaned.replace("*.", "").replace("*", ""), DomainKind.KEYWORD, exception)
            }
            return GfwRule(cleanHost(cleaned) ?: return null, DomainKind.SUFFIX, exception)
        }
        val host = cleanHost(line) ?: return null
        // AutoProxy plain host rules match the host and its subdomains/URL paths; treating them as
        // suffix rules avoids missing subdomain traffic.
        return GfwRule(host, DomainKind.SUFFIX, exception)
    }

    private fun cleanHost(raw: String): String? {
        val withoutOptions = raw.substringBefore('/').substringBefore('?').substringBefore('^')
        val host = withoutOptions.substringBefore(':').trim().trimStart('.').lowercase()
        if (host.isEmpty()) return null
        if (host.any { it.isWhitespace() || it == '/' || it == '|' }) return null
        return host
    }

    private fun decodeIfNeeded(text: String): String {
        if (text.contains("[AutoProxy") || text.contains("||") || text.contains("@@") || text.contains("\n")) {
            // It may still be a single long base64 line without newlines. Probe base64 if it has no
            // obvious gfwlist markers.
            if (text.contains("[AutoProxy") || text.contains("||") || text.contains("@@")) return text
        }
        val compact = text.filterNot { it.isWhitespace() }
        if (compact.length < 16 || !compact.matches(Regex("[A-Za-z0-9+/=_-]+"))) return text
        return try {
            val decoded = Base64.getDecoder().decode(compact).toString(Charsets.UTF_8)
            if (decoded.contains("[AutoProxy") || decoded.contains("||") || decoded.contains(".")) decoded else text
        } catch (_: Exception) {
            try {
                val decoded = Base64.getUrlDecoder().decode(compact).toString(Charsets.UTF_8)
                if (decoded.contains("[AutoProxy") || decoded.contains("||") || decoded.contains(".")) decoded else text
            } catch (_: Exception) {
                text
            }
        }
    }

    private object ExtractHost {
        private val urlRegex = Regex("""^[a-zA-Z][a-zA-Z0-9+.-]*://([^/:?#]+)""")
        fun findHost(line: String): String? = urlRegex.find(line)?.groupValues?.getOrNull(1)?.trim('.', '*', '|')?.lowercase()
    }
}

data class XrayRouteRule(
    val domains: List<String> = emptyList(),
    val ips: List<String> = emptyList(),
    val port: String? = null,
    val inboundTag: List<String> = emptyList(),
    val outboundTag: String? = null,
    val balancerTag: String? = null,
    val process: List<String> = emptyList(),
)

data class RuleCompileResult(
    val rules: List<XrayRouteRule>,
    val finalTarget: String,
    val warnings: List<String>,
)

/**
 * Converts normalized Clash/gfwlist rules into Xray routing rules.
 */
object RuleCompiler {
    const val TAG_PROXY = "proxy"
    const val TAG_DIRECT = "direct"
    const val TAG_BLOCK = "block"

    fun resolveTarget(target: String): String = when (target.trim().uppercase()) {
        "DIRECT", "PASS" -> TAG_DIRECT
        "REJECT", "REJECT-DROP", "BLOCK" -> TAG_BLOCK
        else -> TAG_PROXY
    }

    fun compileClashRules(rules: List<RoutingRule>): RuleCompileResult {
        val warnings = ArrayList<String>()
        val compiled = ArrayList<XrayRouteRule>()
        var finalTarget = TAG_PROXY
        // Batch consecutive domain-only rules aimed at the same target to keep config size manageable
        // while preserving rule order.
        val pendingDomains = ArrayList<String>()
        var pendingOutbound: String? = null

        fun flushDomains() {
            if (pendingDomains.isNotEmpty() && pendingOutbound != null) {
                compiled.add(XrayRouteRule(domains = pendingDomains.toList(), outboundTag = pendingOutbound))
            }
            pendingDomains.clear()
            pendingOutbound = null
        }

        for (rule in rules) {
            val type = rule.type.uppercase()
            if (type == "MATCH" || type == "FINAL") {
                flushDomains()
                finalTarget = resolveTarget(rule.target)
                continue
            }
            val target = resolveTarget(rule.target)
            val domainEntry: String? = when (type) {
                "DOMAIN" -> rule.matcher?.takeIf { it.isNotBlank() }?.let { "full:${it.lowercase()}" }
                "DOMAIN-SUFFIX" -> rule.matcher?.takeIf { it.isNotBlank() }?.let { "domain:${it.trimStart('.').lowercase()}" }
                "DOMAIN-KEYWORD" -> rule.matcher?.takeIf { it.isNotBlank() }?.let { "keyword:${it.lowercase()}" }
                else -> null
            }
            if (domainEntry != null) {
                if (pendingOutbound != null && pendingOutbound != target) flushDomains()
                pendingOutbound = target
                pendingDomains.add(domainEntry)
                continue
            }
            flushDomains()
            when (type) {
                "IP-CIDR", "IP-CIDR6", "IP" -> {
                    val matcher = rule.matcher?.trim().orEmpty()
                    if (matcher.isEmpty()) {
                        warnings.add("Skipped malformed $type rule: ${rule.raw}")
                    } else {
                        compiled.add(XrayRouteRule(ips = listOf(matcher), outboundTag = target))
                    }
                }
                "GEOIP" -> {
                    val code = rule.matcher?.trim()?.lowercase().orEmpty()
                    if (code.isEmpty()) warnings.add("Skipped malformed GEOIP rule: ${rule.raw}")
                    else {
                        val ip = when (code) {
                            "lan", "private" -> "geoip:private"
                            else -> "geoip:$code"
                        }
                        compiled.add(XrayRouteRule(ips = listOf(ip), outboundTag = target))
                    }
                }
                "GEOSITE" -> {
                    val code = rule.matcher?.trim()?.lowercase().orEmpty()
                    if (code.isEmpty()) warnings.add("Skipped malformed GEOSITE rule: ${rule.raw}")
                    else compiled.add(XrayRouteRule(domains = listOf("geosite:$code"), outboundTag = target))
                }
                "PROCESS-NAME" -> {
                    warnings.add("PROCESS-NAME rule is not reliably matchable in Android TUN; skipped: ${rule.raw}")
                }
                "DOMAIN-REGEX" -> {
                    val matcher = rule.matcher?.trim().orEmpty()
                    if (matcher.isNotEmpty()) compiled.add(XrayRouteRule(domains = listOf("regexp:$matcher"), outboundTag = target))
                }
                else -> warnings.add("Unsupported rule type '$type' skipped: ${rule.raw}")
            }
        }
        flushDomains()
        return RuleCompileResult(compiled, finalTarget, warnings)
    }

    fun compileGfwRules(gfwRules: List<GfwRule>): RuleCompileResult {
        val warnings = ArrayList<String>()
        val rules = ArrayList<XrayRouteRule>()
        fun safeEntry(rule: GfwRule): String? {
            if (rule.kind == DomainKind.REGEX && !isRe2Compatible(rule.pattern)) {
                warnings.add("Skipped non-RE2-compatible gfwlist regex: ${rule.pattern}")
                return null
            }
            return toDomainEntry(rule)
        }
        // Exceptions should win over proxy rules, so place their direct matches first.
        val exceptions = gfwRules.filter { it.exception }.mapNotNull { safeEntry(it) }
        if (exceptions.isNotEmpty()) {
            rules.add(XrayRouteRule(domains = exceptions, outboundTag = TAG_DIRECT))
        }
        val blocked = gfwRules.filterNot { it.exception }.mapNotNull { safeEntry(it) }
        if (blocked.isNotEmpty()) {
            rules.add(XrayRouteRule(domains = blocked, outboundTag = TAG_PROXY))
        }
        return RuleCompileResult(rules, TAG_PROXY, warnings)
    }

    private fun isRe2Compatible(pattern: String): Boolean {
        // Go RE2 does not support lookaround, backreferences or named groups.
        if (pattern.contains("(?")) return false
        if (Regex("""\\[1-9]""").containsMatchIn(pattern)) return false
        if (pattern.contains("\\k<")) return false
        return true
    }

    private fun toDomainEntry(rule: GfwRule): String? {
        val p = rule.pattern.trim()
        if (p.isEmpty()) return null
        return when (rule.kind) {
            DomainKind.DOMAIN -> "full:${p.lowercase()}"
            DomainKind.SUFFIX -> "domain:${p.trimStart('.').lowercase()}"
            DomainKind.KEYWORD -> "keyword:${p.lowercase()}"
            DomainKind.REGEX -> "regexp:$p"
        }
    }

    /**
     * Builds the generic APK ruleset: LAN direct, user direct domains, gfwlist proxy (plus
     * exceptions), geosite:cn and geoip:cn direct, everything else proxy.
     */
    fun compileGenericRules(gfwRules: List<GfwRule>, directDomains: String = ""): RuleCompileResult {
        val compiled = ArrayList<XrayRouteRule>()
        compiled.add(XrayRouteRule(ips = listOf("geoip:private"), outboundTag = TAG_DIRECT))
        val directEntries = DirectDomainRules.xrayEntries(directDomains)
        if (directEntries.isNotEmpty()) {
            compiled.add(XrayRouteRule(domains = directEntries, outboundTag = TAG_DIRECT))
        }
        val gfw = compileGfwRules(gfwRules)
        compiled.addAll(gfw.rules)
        compiled.add(XrayRouteRule(domains = listOf("geosite:cn"), outboundTag = TAG_DIRECT))
        compiled.add(XrayRouteRule(ips = listOf("geoip:cn"), outboundTag = TAG_DIRECT))
        return RuleCompileResult(compiled, TAG_PROXY, gfw.warnings)
    }

    /**
     * Converts provider rules and/or generic rules according to the selected rule mode.
     * User-supplied direct domains always win over provider rules and the proxy fallback.
     */
    fun compileForMode(
        mode: com.vapk.core.model.RuleMode,
        providerRules: List<RoutingRule>,
        gfwRules: List<GfwRule>,
        preserveProviderRules: Boolean = true,
        directDomains: String = "",
    ): RuleCompileResult {
        val directEntries = DirectDomainRules.xrayEntries(directDomains)
        val provider = if (preserveProviderRules) compileClashRules(providerRules) else RuleCompileResult(emptyList(), TAG_PROXY, emptyList())
        return when (mode) {
            com.vapk.core.model.RuleMode.EDGETUNNEL_BUILTIN ->
                prependDirect(provider, directEntries)
            com.vapk.core.model.RuleMode.GFWLIST_GEOSITE ->
                compileGenericRules(gfwRules, directDomains)
            com.vapk.core.model.RuleMode.CUSTOM ->
                prependDirect(provider, directEntries)
        }
    }

    private fun prependDirect(result: RuleCompileResult, directEntries: List<String>): RuleCompileResult {
        if (directEntries.isEmpty()) return result
        val rules = ArrayList<XrayRouteRule>(result.rules.size + 1)
        rules.add(XrayRouteRule(domains = directEntries, outboundTag = TAG_DIRECT))
        rules.addAll(result.rules)
        return result.copy(rules = rules)
    }
}
