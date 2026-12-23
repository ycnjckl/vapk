package com.vapk.core.parser

import com.vapk.core.model.ClashSubscription
import com.vapk.core.model.ProxyGroup
import com.vapk.core.model.ProxyNode
import com.vapk.core.model.RoutingRule
import org.yaml.snakeyaml.LoaderOptions
import org.yaml.snakeyaml.Yaml
import org.yaml.snakeyaml.constructor.SafeConstructor
import java.util.Base64

class ClashParseException(message: String, cause: Throwable? = null) : Exception(message, cause)

/**
 * Parses Clash YAML subscriptions into normalized Vapk models.
 *
 * The parser is intentionally tolerant of unknown fields and partially malformed nodes: valid nodes
 * are kept and warnings are recorded so a single bad entry does not discard a whole subscription.
 */
class ClashYamlParser {

    fun parse(content: String): ClashSubscription {
        val text = content.trim()
        if (text.isEmpty()) throw ClashParseException("Empty subscription content")

        val decoded = maybeDecodeBase64Yaml(text)
        val root: Map<*, *> = try {
            val options = LoaderOptions().apply {
                isAllowDuplicateKeys = true
                maxAliasesForCollections = 50
                codePointLimit = 50 * 1024 * 1024
            }
            val yaml = Yaml(SafeConstructor(options))
            val parsed: Any? = yaml.load<Any?>(decoded)
            parsed as? Map<*, *> ?: throw ClashParseException("Subscription root is not a YAML mapping")
        } catch (e: ClashParseException) {
            throw e
        } catch (e: Exception) {
            throw ClashParseException("Invalid Clash YAML: ${e.message}", e)
        }

        val warnings = ArrayList<String>()
        val nodes = ArrayList<ProxyNode>()
        val rawProxies = root["proxies"]
        if (rawProxies !is List<*>) {
            warnings.add("Missing or empty 'proxies' list")
        } else {
            rawProxies.forEachIndexed { index, item ->
                if (item !is Map<*, *>) {
                    warnings.add("Proxy #$index is not a mapping; skipped")
                    return@forEachIndexed
                }
                val node = parseProxy(item, index, warnings)
                if (node != null) nodes.add(node)
            }
        }

        val groups = parseGroups(root["proxy-groups"], warnings)
        val rules = parseRules(root["rules"], warnings)

        return ClashSubscription(
            nodes = nodes,
            groups = groups,
            rules = rules,
            warnings = warnings,
            topLevelKeys = root.keys.filterIsInstance<String>().toSet(),
        )
    }

    private fun parseProxy(raw: Map<*, *>, index: Int, warnings: MutableList<String>): ProxyNode? {
        val type = raw.string("type")?.lowercase()
        val server = raw.string("server")?.trim()
        val port = raw.int("port")
        val name = raw.string("name")?.trim().orEmpty().ifEmpty { "node-$index" }

        if (type.isNullOrBlank()) {
            warnings.add("Proxy #$index ($name): missing type; skipped")
            return null
        }
        if (server.isNullOrBlank()) {
            warnings.add("Proxy #$index ($name): missing server; skipped")
            return null
        }
        if (port == null || port !in 1..65535) {
            warnings.add("Proxy #$index ($name): invalid port '$port'; skipped")
            return null
        }

        val tls = raw.boolean("tls") ?: false
        val wsOpts = raw["ws-opts"] as? Map<*, *>
        val wsHeaders = when (val headers = wsOpts?.get("headers")) {
            is Map<*, *> -> headers.entries.associate { (k, v) -> k.toString() to v.toString() }
            else -> emptyMap()
        }
        val realityOpts = raw["reality-opts"] as? Map<*, *>

        val node = ProxyNode(
            name = name,
            type = type,
            server = server,
            port = port,
            uuid = raw.string("uuid"),
            password = raw.string("password"),
            cipher = raw.string("cipher"),
            tls = tls,
            servername = raw.string("servername") ?: raw.string("sni"),
            skipCertVerify = raw.boolean("skip-cert-verify") ?: false,
            network = raw.string("network"),
            wsPath = wsOpts?.string("path"),
            wsHeaders = wsHeaders,
            flow = raw.string("flow"),
            realityPublicKey = realityOpts?.string("public-key"),
            realityShortId = realityOpts?.string("short-id"),
            clientFingerprint = raw.string("client-fingerprint"),
            udp = raw.boolean("udp") ?: false,
            raw = raw.entries.associate { (k, v) -> k.toString() to v },
        )

        if (!node.supportsXray) {
            warnings.add("Proxy #$index ($name): type '${node.type}' missing required credentials; skipped")
            return null
        }
        if (node.normalizedType == "vless" && node.tls && node.realityPublicKey.isNullOrBlank() &&
            node.network.isNullOrBlank()
        ) {
            warnings.add("Proxy #$index ($name): VLESS TLS node has no network/Reality options; kept as-is")
        }
        return node
    }

    private fun parseGroups(raw: Any?, warnings: MutableList<String>): List<ProxyGroup> {
        if (raw !is List<*>) return emptyList()
        val groups = ArrayList<ProxyGroup>()
        raw.forEachIndexed { index, item ->
            if (item !is Map<*, *>) {
                warnings.add("Proxy group #$index is not a mapping; skipped")
                return@forEachIndexed
            }
            val name = item.string("name")?.trim()
            if (name.isNullOrBlank()) {
                warnings.add("Proxy group #$index missing name; skipped")
                return@forEachIndexed
            }
            groups.add(
                ProxyGroup(
                    name = name,
                    type = item.string("type")?.lowercase().orEmpty().ifEmpty { "select" },
                    proxies = item["proxies"].toStringList(),
                    use = item["use"].toStringList(),
                    url = item.string("url"),
                    interval = item.int("interval"),
                    tolerance = item.int("tolerance"),
                )
            )
        }
        return groups
    }

    private fun parseRules(raw: Any?, warnings: MutableList<String>): List<RoutingRule> {
        if (raw !is List<*>) return emptyList()
        val rules = ArrayList<RoutingRule>()
        raw.forEachIndexed { index, item ->
            val line = item?.toString()?.trim().orEmpty()
            if (line.isEmpty()) return@forEachIndexed
            val rule = RoutingRule.parse(line)
            if (rule == null) {
                warnings.add("Rule #$index '$line' is malformed; skipped")
            } else {
                rules.add(rule)
            }
        }
        return rules
    }

    private fun maybeDecodeBase64Yaml(text: String): String {
        if (text.contains("proxies:") || text.contains("proxy-groups:") || text.startsWith("{")) {
            return text
        }
        val compact = text.filterNot { it.isWhitespace() }
        if (compact.length < 16) return text
        if (!compact.matches(Regex("[A-Za-z0-9+/=_-]+"))) return text
        return try {
            val bytes = Base64.getDecoder().decode(compact)
            val decoded = bytes.toString(Charsets.UTF_8)
            if (decoded.contains("proxies:") || decoded.contains("proxy-groups:")) decoded else text
        } catch (_: Exception) {
            try {
                val bytes = Base64.getUrlDecoder().decode(compact)
                val decoded = bytes.toString(Charsets.UTF_8)
                if (decoded.contains("proxies:") || decoded.contains("proxy-groups:")) decoded else text
            } catch (_: Exception) {
                text
            }
        }
    }

    private fun Map<*, *>.string(key: String): String? = this[key]?.toString()?.trim()?.takeIf { it.isNotEmpty() }

    private fun Map<*, *>.int(key: String): Int? = when (val value = this[key]) {
        is Number -> value.toInt()
        is String -> value.toIntOrNull()
        else -> null
    }

    private fun Map<*, *>.boolean(key: String): Boolean? = when (val value = this[key]) {
        is Boolean -> value
        is String -> when (value.lowercase()) {
            "true", "yes", "1" -> true
            "false", "no", "0" -> false
            else -> null
        }
        else -> null
    }

    private fun Any?.toStringList(): List<String> = when (this) {
        is List<*> -> mapNotNull { it?.toString() }
        null -> emptyList()
        else -> listOf(toString())
    }
}
