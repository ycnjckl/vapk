package com.vapk.core.model

/**
 * Normalized proxy node parsed from a Clash YAML subscription.
 * Fields that do not apply to a protocol stay null/empty.
 */
data class ProxyNode(
    val name: String,
    val type: String,
    val server: String,
    val port: Int,
    val uuid: String? = null,
    val password: String? = null,
    val cipher: String? = null,
    val tls: Boolean = false,
    val servername: String? = null,
    val skipCertVerify: Boolean = false,
    val network: String? = null,
    val wsPath: String? = null,
    val wsHeaders: Map<String, String> = emptyMap(),
    val flow: String? = null,
    val realityPublicKey: String? = null,
    val realityShortId: String? = null,
    val clientFingerprint: String? = null,
    val udp: Boolean = false,
    val raw: Map<String, Any?> = emptyMap(),
) {
    val normalizedType: String
        get() = when (val t = type.trim().lowercase()) {
            "shadowsocks" -> "ss"
            else -> t
        }

    val supportsXray: Boolean
        get() = when (normalizedType) {
            "vless" -> !uuid.isNullOrBlank()
            "ss" -> !password.isNullOrBlank() && !cipher.isNullOrBlank()
            else -> false
        }

    /**
     * Stable identity for de-duplicating nodes collected from multiple subscription refreshes.
     * Names are deliberately excluded: edgetunnel may label the same endpoint differently between
     * refreshes while the actual link parameters stay identical.
     */
    fun uniqueKey(): String = buildList {
        add("type=${normalizedType}")
        add("server=${server.trim().lowercase()}")
        add("port=$port")
        add("uuid=${uuid.orEmpty()}")
        add("password=${password.orEmpty()}")
        add("cipher=${cipher.orEmpty().lowercase()}")
        add("tls=$tls")
        add("sni=${servername.orEmpty().lowercase()}")
        add("skipCertVerify=$skipCertVerify")
        add("network=${network.orEmpty().lowercase()}")
        add("wsPath=${wsPath.orEmpty()}")
        add("wsHeaders=${wsHeaders.toSortedMap().entries.joinToString("&") { "${it.key.lowercase()}=${it.value}" }}")
        add("flow=${flow.orEmpty().lowercase()}")
        add("realityPublicKey=${realityPublicKey.orEmpty()}")
        add("realityShortId=${realityShortId.orEmpty().lowercase()}")
        add("fingerprint=${clientFingerprint.orEmpty().lowercase()}")
        add("udp=$udp")
        val extraKeys = listOf("alpn", "packet-encoding", "plugin", "plugin-opts", "udp-over-tcp", "sni")
        add("extra=" + extraKeys.joinToString("&") { k -> "$k=${raw[k]?.toString().orEmpty()}" })
    }.joinToString("|")
}

data class ProxyGroup(
    val name: String,
    val type: String,
    val proxies: List<String> = emptyList(),
    val use: List<String> = emptyList(),
    val url: String? = null,
    val interval: Int? = null,
    val tolerance: Int? = null,
)

data class RoutingRule(
    val raw: String,
    val type: String,
    val matcher: String? = null,
    val target: String = "",
    val options: List<String> = emptyList(),
) {
    companion object {
        fun parse(line: String): RoutingRule? {
            val trimmed = line.trim()
            if (trimmed.isEmpty()) return null
            val parts = splitCsv(trimmed)
            if (parts.isEmpty()) return null
            val type = parts[0].trim().uppercase()
            return when (type) {
                "MATCH", "FINAL" -> {
                    val target = parts.getOrNull(1)?.trim().orEmpty()
                    if (target.isEmpty()) null
                    else RoutingRule(trimmed, type, null, target, parts.drop(2))
                }
                else -> {
                    val matcher = parts.getOrNull(1)?.trim()
                    val target = parts.getOrNull(2)?.trim().orEmpty()
                    if (target.isEmpty()) null
                    else RoutingRule(trimmed, type, matcher, target, parts.drop(3))
                }
            }
        }

        private fun splitCsv(line: String): List<String> {
            val out = ArrayList<String>()
            val current = StringBuilder()
            var quote: Char? = null
            for (ch in line) {
                when {
                    quote != null -> {
                        if (ch == quote) quote = null else current.append(ch)
                    }
                    ch == '"' || ch == '\'' -> quote = ch
                    ch == ',' -> {
                        out.add(current.toString())
                        current.setLength(0)
                    }
                    else -> current.append(ch)
                }
            }
            out.add(current.toString())
            return out
        }
    }
}

data class ClashSubscription(
    val nodes: List<ProxyNode> = emptyList(),
    val groups: List<ProxyGroup> = emptyList(),
    val rules: List<RoutingRule> = emptyList(),
    val warnings: List<String> = emptyList(),
    val topLevelKeys: Set<String> = emptySet(),
)

enum class RuleMode {
    EDGETUNNEL_BUILTIN,
    GFWLIST_GEOSITE,
    CUSTOM,
}

enum class UserAgentMode {
    AUTO,
    MIHOMO,
    CUSTOM,
}

data class SubscriptionConfig(
    val id: String,
    val name: String,
    val url: String,
    val enabled: Boolean = true,
    val refreshCount: Int = 1,
    val updateIntervalHours: Int = 12,
    val ruleMode: RuleMode = RuleMode.GFWLIST_GEOSITE,
    val preserveProviderRules: Boolean = true,
    val quotaLimited: Boolean = false,
    val dailyTestBudgetMb: Int = 100,
    val userAgentMode: UserAgentMode = UserAgentMode.AUTO,
    val customUserAgent: String? = null,
    val downloadViaProxy: Boolean = false,
    val lastUpdatedAt: Long? = null,
) {
    fun effectiveRefreshCount(): Int = refreshCount.coerceIn(MIN_REFRESH_COUNT, MAX_REFRESH_COUNT)

    companion object {
        const val MIN_REFRESH_COUNT = 1
        const val MAX_REFRESH_COUNT = 10
        const val DEFAULT_CLASH_USER_AGENT = "mihomo/1.19.28;clash-verge;FLClash;ClashMeta"
    }
}

enum class Grade {
    A, B, C, D
}

data class NodeTestMetrics(
    val handshakeMs: Long,
    val ttfbMs: Long,
    val downloadBytes: Long,
    val downloadDurationMs: Long,
    val successes: Int,
    val failures: Int,
) {
    /** Sustained download throughput in megabits per second. */
    val speedMbps: Double
        get() = if (downloadDurationMs <= 0 || downloadBytes <= 0) 0.0
        else downloadBytes * 8.0 / (downloadDurationMs.toDouble() * 1000.0)

    /** Connection responsiveness; TTFB is preferred when present. */
    val latencyMs: Long
        get() = if (ttfbMs > 0) ttfbMs else handshakeMs

    val successRate: Double
        get() {
            val total = successes + failures
            return if (total <= 0) 0.0 else successes.toDouble() / total.toDouble()
        }
}

data class ScoringConfig(
    val speedAMbps: Double = 20.0,
    val speedBMbps: Double = 8.0,
    val speedCMbps: Double = 2.0,
    val latencyAms: Long = 300,
    val latencyBms: Long = 800,
    val latencyCms: Long = 2000,
    val speedWeight: Double = 0.80,
    val latencyWeight: Double = 0.20,
    val minSuccessRate: Double = 0.80,
    val switchMargin: Double = 5.0,
    val failurePenalty: Double = 20.0,
)

data class NodeScore(
    val speedMbps: Double,
    val latencyMs: Long,
    val successRate: Double,
    val speedGrade: Grade,
    val latencyGrade: Grade,
    val score: Double,
    val eligible: Boolean,
    val reason: String,
) {
    /** Two-letter composite label: speed grade first, latency grade second (e.g. AA, AB, AC, BB). */
    val label: String
        get() = "${speedGrade.name}${latencyGrade.name}"
}

data class CandidatePool(
    val nodes: List<ProxyNode>,
    val groups: List<ProxyGroup> = emptyList(),
    val rules: List<RoutingRule> = emptyList(),
    val duplicatesRemoved: Int = 0,
    val warnings: List<String> = emptyList(),
)

data class SubscriptionSnapshot(
    val config: SubscriptionConfig,
    val pool: CandidatePool,
)
