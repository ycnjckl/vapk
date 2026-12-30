package com.vapk.core.config

import com.vapk.core.model.ProxyNode
import com.vapk.core.model.RoutingRule
import com.vapk.core.model.RuleMode
import com.vapk.core.rules.DirectDomainRules
import com.vapk.core.rules.GfwRule
import com.vapk.core.rules.RuleCompiler
import com.vapk.core.rules.XrayRouteRule

data class XrayBuildRequest(
    val nodes: List<ProxyNode>,
    val activeNodeKey: String? = null,
    val ruleMode: RuleMode = RuleMode.GFWLIST_GEOSITE,
    val providerRules: List<RoutingRule> = emptyList(),
    val gfwRules: List<GfwRule> = emptyList(),
    val preserveProviderRules: Boolean = true,
    val tunEnabled: Boolean = true,
    val socksPort: Int = 10808,
    val apiEnabled: Boolean = true,
    val apiPort: Int = 10815,
    val mtu: Int = 1500,
    val dnsServers: List<String> = listOf("1.1.1.1", "8.8.8.8"),
    val observatoryProbeUrl: String = "https://www.gstatic.com/generate_204",
    /**
     * edgetunnel Workers reject VLESS UDP (non-Trojan, non-53) and Xray TUN otherwise blackholes
     * QUIC packets; rejecting UDP/443 forces apps such as YouTube to fall back to TCP promptly.
     */
    val blockQuic: Boolean = true,
    val logLevel: String = "warning",
    val accessLogPath: String? = null,
    val errorLogPath: String? = null,
    /** Use FakeDNS for proxied domains so apps never wait on slow/poisoned remote DNS. */
    val fakeDnsEnabled: Boolean = true,
    val fakeDnsPool: String = "198.18.0.0/15",
    val fakeDnsPoolSize: Int = 65535,
    /** Domestic DNS answered directly for geosite:cn domains; other queries return fake IPs. */
    val domesticDns: String = SharedDns.DOMESTIC_SERVER,
    val domesticDnsTag: String = SharedDns.DOMESTIC_TAG,
    /** User-supplied direct domain rules (see DirectDomainRules); bypasses FakeDNS and proxy rules. */
    val directDomains: String = "",
    /** DNS resolver for custom direct domains; must be reachable directly (default AliDNS). */
    val directDnsServer: String = SharedDns.DOMESTIC_SERVER,
)

data class XrayBuildResult(
    val json: String,
    val tagsByNodeKey: Map<String, String>,
    val activeTag: String?,
    val warnings: List<String>,
)

/** Windows desktop local-proxy config: HTTP/SOCKS inbounds, no TUN or Android gRPC API. */
data class DesktopXrayBuildRequest(
    val node: ProxyNode,
    val ruleMode: RuleMode = RuleMode.GFWLIST_GEOSITE,
    val providerRules: List<RoutingRule> = emptyList(),
    val gfwRules: List<GfwRule> = emptyList(),
    val preserveProviderRules: Boolean = true,
    val socksPort: Int = 12808,
    val httpPort: Int = 12809,
    val logLevel: String = "warning",
    val accessLogPath: String? = null,
    val errorLogPath: String? = null,
    val blockQuic: Boolean = false,
    /**
     * Windows has no TUN to intercept and FakeDNS-resolve app queries like Android. Give the
     * local Xray its own DNS instead of inheriting Windows system DNS (which is commonly
     * polluted): domestic domains resolve via AliDNS directly, everything else via DoH over
     * the active proxy.
     */
    val domesticDns: String = SharedDns.DOMESTIC_SERVER,
    val domesticDnsTag: String = SharedDns.DOMESTIC_TAG,
    val directDomains: String = "",
    val directDnsServer: String = SharedDns.DOMESTIC_SERVER,
)

/** DNS choices shared by Android and Windows configs so the two platforms cannot drift. */
object SharedDns {
    const val DOMESTIC_SERVER = "223.5.5.5"
    const val DOMESTIC_TAG = "vapk-dns-cn"
    const val DIRECT_TAG = "vapk-direct-dns"
    const val QUERY_STRATEGY = "UseIPv4"
}

/** Multi-node local-SOCKS probe config used to measure each node's real egress region. */
data class ProbePoolConfig(
    val json: String,
    val portsByNodeKey: Map<String, Int>,
)

/**
 * Generates Xray JSON configuration from normalized nodes and rules.
 *
 * The config contains:
 *  - native TUN inbound for Android VpnService;
 *  - a local SOCKS inbound for diagnostics;
 *  - all candidate node outbounds plus an `active` balancer;
 *  - a local gRPC API endpoint used to hot-switch the `active` balancer without restarting Xray.
 */
class XrayConfigBuilder {

    fun build(request: XrayBuildRequest): XrayBuildResult {
        require(request.nodes.isNotEmpty()) { "At least one node is required" }
        val warnings = ArrayList<String>()
        val tagsByKey = LinkedHashMap<String, String>()
        val nodeTags = ArrayList<String>()
        val nodeObjBuilders = ArrayList<JsonObj.() -> Unit>()

        request.nodes.forEachIndexed { index, node ->
            val tag = "node-$index"
            tagsByKey[node.uniqueKey()] = tag
            nodeTags.add(tag)
            nodeObjBuilders.add { outboundFor(node, tag, warnings) }
        }
        val activeTag = request.activeNodeKey?.let { tagsByKey[it] }
            ?: tagsByKey.values.firstOrNull()
            ?: error("No node tags generated")

        val directDnsDomains = DirectDomainRules.xrayEntries(request.directDomains)
        val directDnsServer = DirectDomainRules.normalizeDnsServer(request.directDnsServer)
        val compiled = RuleCompiler.compileForMode(
            mode = request.ruleMode,
            providerRules = request.providerRules,
            gfwRules = request.gfwRules,
            preserveProviderRules = request.preserveProviderRules,
            directDomains = request.directDomains,
        )
        warnings.addAll(compiled.warnings)

        val json = buildObj {
            obj("log") {
                str("loglevel", request.logLevel)
                request.accessLogPath?.let { str("access", it) }
                request.errorLogPath?.let { str("error", it) }
            }
            obj("stats") {}
            obj("policy") {
                obj("system") {
                    bool("statsOutboundUplink", true)
                    bool("statsOutboundDownlink", true)
                }
            }
            if (request.apiEnabled) {
                obj("api") {
                    str("tag", "api")
                    str("listen", "127.0.0.1:${request.apiPort}")
                    strArray("services", listOf("HandlerService", "RoutingService", "StatsService"))
                }
            }
            if (request.apiEnabled) {
                // Xray 26.12 requires an observatory whenever a routing balancer is configured.
                // Our selector only contains the active node and the interval is long; node
                // selection is driven by our own speed-first scoring, not Observatory.
                obj("observatory") {
                    strArray("subjectSelector", listOf(activeTag))
                    str("probeURL", request.observatoryProbeUrl)
                    str("probeInterval", "24h")
                    bool("enableConcurrency", false)
                }
            }
            objArray("inbounds", buildList<JsonObj.() -> Unit> {
                if (request.tunEnabled) add {
                    str("tag", "tun")
                    str("protocol", "tun")
                    obj("settings") {
                        str("name", "xray0")
                        num("MTU", request.mtu)
                        num("userLevel", 8)
                    }
                    obj("sniffing") {
                        bool("enabled", true)
                        strArray("destOverride", sniffOverrides(request))
                    }
                }
                add {
                    str("tag", "socks")
                    str("listen", "127.0.0.1")
                    num("port", request.socksPort)
                    str("protocol", "socks")
                    obj("settings") {
                        str("auth", "noauth")
                        bool("udp", true)
                        num("userLevel", 8)
                    }
                    obj("sniffing") {
                        bool("enabled", true)
                        strArray("destOverride", sniffOverrides(request))
                    }
                }
            })
            objArray("outbounds", buildList<JsonObj.() -> Unit> {
                addAll(nodeObjBuilders)
                add {
                    str("tag", RuleCompiler.TAG_DIRECT)
                    str("protocol", "freedom")
                    obj("streamSettings") {
                        obj("sockopt") { str("domainStrategy", "UseIP") }
                    }
                }
                add {
                    str("tag", RuleCompiler.TAG_BLOCK)
                    str("protocol", "blackhole")
                    obj("settings") {
                        obj("response") { str("type", "http") }
                    }
                }
                add {
                    str("tag", "dns-out")
                    str("protocol", "dns")
                }
            })
            obj("routing") {
                str("domainStrategy", "AsIs")
                objArray("rules", buildList<JsonObj.() -> Unit> {
                    add {
                        str("type", "field")
                        strArray("inboundTag", listOf("tun", "socks"))
                        str("port", "53")
                        str("outboundTag", "dns-out")
                    }
                    if (request.fakeDnsEnabled) {
                        add {
                            str("type", "field")
                            strArray("inboundTag", listOf(request.domesticDnsTag))
                            str("outboundTag", RuleCompiler.TAG_DIRECT)
                        }
                    }
                    if (directDnsDomains.isNotEmpty()) {
                        add {
                            str("type", "field")
                            strArray("inboundTag", listOf(SharedDns.DIRECT_TAG))
                            str("outboundTag", RuleCompiler.TAG_DIRECT)
                        }
                    }
                    if (request.blockQuic) {
                        add {
                            str("type", "field")
                            str("network", "udp")
                            str("port", "443")
                            str("outboundTag", RuleCompiler.TAG_BLOCK)
                        }
                    }
                    compiled.rules.forEach { rule -> add { routeRule(rule) } }
                    add {
                        str("type", "field")
                        // Xray 26 rejects field rules without any matcher; tcp,udp makes this a
                        // true catch-all for all proxied traffic.
                        str("network", "tcp,udp")
                        if (compiled.finalTarget == RuleCompiler.TAG_PROXY) {
                            str("balancerTag", BALANCER_TAG)
                        } else {
                            str("outboundTag", compiled.finalTarget)
                        }
                    }
                })
                objArray("balancers", listOf {
                    str("tag", BALANCER_TAG)
                    // Keep the fallback selector restricted to the chosen node. Override target can
                    // still point to any configured outbound tag via gRPC; if the API override fails
                    // the core will never silently route traffic through a random node.
                    strArray("selector", listOf(activeTag))
                    str("fallbackTag", activeTag)
                    obj("strategy") { str("type", "random") }
                })
            }
            if (request.fakeDnsEnabled) {
                obj("fakeDns") {
                    str("ipPool", request.fakeDnsPool)
                    num("poolSize", request.fakeDnsPoolSize)
                }
                obj("dns") {
                    str("queryStrategy", SharedDns.QUERY_STRATEGY)
                    objArray("servers", buildList<JsonObj.() -> Unit> {
                        add { str("address", "fakedns") }
                        if (directDnsDomains.isNotEmpty()) {
                            add {
                                str("address", directDnsServer)
                                num("port", 53)
                                strArray("domains", directDnsDomains)
                                str("tag", SharedDns.DIRECT_TAG)
                            }
                        }
                        add {
                            str("address", request.domesticDns)
                            num("port", 53)
                            strArray("domains", listOf("geosite:cn"))
                            strArray("expectIPs", listOf("geoip:cn"))
                            str("tag", request.domesticDnsTag)
                        }
                    })
                }
            } else {
                obj("dns") {
                    if (directDnsDomains.isEmpty()) {
                        strArray("servers", request.dnsServers)
                    } else {
                        str("queryStrategy", SharedDns.QUERY_STRATEGY)
                        val directServer = buildObj {
                            str("address", directDnsServer)
                            num("port", 53)
                            strArray("domains", directDnsDomains)
                            str("tag", SharedDns.DIRECT_TAG)
                        }
                        val servers = buildList {
                            add(directServer)
                            addAll(request.dnsServers.map { jsonQuote(it) })
                        }.joinToString(",", "[", "]")
                        raw("servers", servers)
                    }
                }
            }
        }

        return XrayBuildResult(json, tagsByKey, activeTag, warnings)
    }

    /**
     * Builds a Windows desktop proxy config: local SOCKS + HTTP inbounds forwarding to one node,
     * with the same rule compiler as the Android client. No TUN/FakeDNS/API is required; the
     * desktop app restarts Xray only when the chosen node or rules change.
     */
    fun buildDesktop(request: DesktopXrayBuildRequest): XrayBuildResult {
        val warnings = ArrayList<String>()
        val directDnsDomains = DirectDomainRules.xrayEntries(request.directDomains)
        val directDnsServer = DirectDomainRules.normalizeDnsServer(request.directDnsServer)
        val compiled = RuleCompiler.compileForMode(
            mode = request.ruleMode,
            providerRules = request.providerRules,
            gfwRules = request.gfwRules,
            preserveProviderRules = request.preserveProviderRules,
            directDomains = request.directDomains,
        )
        warnings.addAll(compiled.warnings)
        val proxyTag = "proxy"
        val json = buildObj {
            obj("log") {
                str("loglevel", request.logLevel)
                request.accessLogPath?.let { str("access", it) }
                request.errorLogPath?.let { str("error", it) }
            }
            objArray("inbounds", listOf(
                {
                    str("tag", "socks")
                    str("listen", "127.0.0.1")
                    num("port", request.socksPort)
                    str("protocol", "socks")
                    obj("settings") {
                        str("auth", "noauth")
                        bool("udp", true)
                        num("userLevel", 8)
                    }
                    obj("sniffing") {
                        bool("enabled", true)
                        strArray("destOverride", listOf("http", "tls", "quic"))
                    }
                },
                {
                    str("tag", "http")
                    str("listen", "127.0.0.1")
                    num("port", request.httpPort)
                    str("protocol", "http")
                    obj("settings") {
                        bool("allowTransparent", false)
                        num("userLevel", 8)
                    }
                    obj("sniffing") {
                        bool("enabled", true)
                        strArray("destOverride", listOf("http", "tls", "quic"))
                    }
                },
            ))
            objArray("outbounds", listOf(
                { outboundFor(request.node, proxyTag, warnings) },
                {
                    str("tag", RuleCompiler.TAG_DIRECT)
                    str("protocol", "freedom")
                    obj("streamSettings") {
                        obj("sockopt") { str("domainStrategy", "UseIP") }
                    }
                },
                {
                    str("tag", RuleCompiler.TAG_BLOCK)
                    str("protocol", "blackhole")
                    obj("settings") {
                        obj("response") { str("type", "http") }
                    }
                },
            ))
            obj("dns") {
                str("queryStrategy", SharedDns.QUERY_STRATEGY)
                objArray("servers", buildList<JsonObj.() -> Unit> {
                    if (directDnsDomains.isNotEmpty()) {
                        add {
                            str("address", directDnsServer)
                            num("port", 53)
                            strArray("domains", directDnsDomains)
                            str("tag", SharedDns.DIRECT_TAG)
                        }
                    }
                    add {
                        // Same domestic resolver as Android. Foreign domains are not resolved
                        // here: with AsIs routing they are forwarded as domain names to the
                        // active proxy and resolved at the exit node, matching Android FakeDNS.
                        str("address", request.domesticDns)
                        str("tag", request.domesticDnsTag)
                    }
                })
            }
            obj("routing") {
                // Match Android: domain rules and sniffed domains are routed without local DNS;
                // proxied targets keep their domain and are resolved at the exit node. Local DNS
                // is only used by direct outbounds.
                str("domainStrategy", "AsIs")
                objArray("rules", buildList<JsonObj.() -> Unit> {
                    add {
                        str("type", "field")
                        strArray("inboundTag", listOf(request.domesticDnsTag))
                        str("outboundTag", RuleCompiler.TAG_DIRECT)
                    }
                    if (directDnsDomains.isNotEmpty()) {
                        add {
                            str("type", "field")
                            strArray("inboundTag", listOf(SharedDns.DIRECT_TAG))
                            str("outboundTag", RuleCompiler.TAG_DIRECT)
                        }
                    }
                    if (request.blockQuic) {
                        add {
                            str("type", "field")
                            str("network", "udp")
                            str("port", "443")
                            str("outboundTag", RuleCompiler.TAG_BLOCK)
                        }
                    }
                    compiled.rules.forEach { rule -> add { routeRule(rule, proxyOutboundTag = proxyTag) } }
                    add {
                        str("type", "field")
                        str("network", "tcp,udp")
                        if (compiled.finalTarget == RuleCompiler.TAG_PROXY) {
                            str("outboundTag", proxyTag)
                        } else {
                            str("outboundTag", compiled.finalTarget)
                        }
                    }
                })
            }
        }
        return XrayBuildResult(
            json = json,
            tagsByNodeKey = mapOf(request.node.uniqueKey() to proxyTag),
            activeTag = proxyTag,
            warnings = warnings,
        )
    }

    /**
     * Builds a temporary core config with one local SOCKS inbound per node (ports basePort..),
     * each routed to its corresponding node outbound. Used for per-node exit IP/region probes
     * without touching the active VPN core or TUN.
     */
    fun buildProbePoolConfig(nodes: List<ProxyNode>, basePort: Int): ProbePoolConfig {
        require(nodes.isNotEmpty()) { "At least one node is required" }
        val warnings = ArrayList<String>()
        val ports = LinkedHashMap<String, Int>()
        val inboundBuilders = ArrayList<JsonObj.() -> Unit>()
        val outboundBuilders = ArrayList<JsonObj.() -> Unit>()
        val ruleBuilders = ArrayList<JsonObj.() -> Unit>()
        nodes.forEachIndexed { index, node ->
            val port = basePort + index
            ports[node.uniqueKey()] = port
            inboundBuilders.add {
                str("tag", "s$index")
                str("listen", "127.0.0.1")
                num("port", port)
                str("protocol", "socks")
                obj("settings") {
                    str("auth", "noauth")
                    bool("udp", false)
                }
            }
            outboundBuilders.add { outboundFor(node, "p$index", warnings) }
            ruleBuilders.add {
                str("type", "field")
                strArray("inboundTag", listOf("s$index"))
                str("outboundTag", "p$index")
            }
        }
        outboundBuilders.add {
            str("tag", RuleCompiler.TAG_DIRECT)
            str("protocol", "freedom")
        }
        val json = buildObj {
            obj("log") { str("loglevel", "error") }
            objArray("inbounds", inboundBuilders)
            objArray("outbounds", outboundBuilders)
            obj("routing") {
                str("domainStrategy", "AsIs")
                objArray("rules", ruleBuilders)
            }
        }
        return ProbePoolConfig(json, ports)
    }

    private fun sniffOverrides(request: XrayBuildRequest): List<String> =
        if (request.fakeDnsEnabled) listOf("http", "tls", "quic", "fakedns")
        else listOf("http", "tls", "quic")

    private fun JsonObj.outboundFor(node: ProxyNode, tag: String, warnings: MutableList<String>) {
        str("tag", tag)
        when (node.normalizedType) {
            "vless" -> vlessOutbound(node, warnings)
            "ss" -> shadowsocksOutbound(node)
            else -> {
                warnings.add("Unsupported node type '${node.type}' for '${node.name}'; emitting blocked outbound")
                str("protocol", "blackhole")
            }
        }
    }

    private fun JsonObj.vlessOutbound(node: ProxyNode, warnings: MutableList<String>) {
        str("protocol", "vless")
        // Xray-core v26.12+ removed the legacy "vnext/users" nesting in favour of flat settings.
        obj("settings") {
            str("address", node.server)
            num("port", node.port)
            str("id", node.uuid.orEmpty())
            str("encryption", "none")
            val flow = node.flow?.takeIf { it.isNotBlank() }
            if (flow != null) str("flow", flow)
        }
        val reality = !node.realityPublicKey.isNullOrBlank()
        val network = node.network?.lowercase()?.takeIf { it.isNotBlank() } ?: "tcp"
        obj("streamSettings") {
            str("network", network)
            when {
                reality -> {
                    str("security", "reality")
                    obj("realitySettings") {
                        str("serverName", node.servername ?: node.server)
                        str("fingerprint", node.clientFingerprint ?: "chrome")
                        str("publicKey", node.realityPublicKey)
                        str("shortId", node.realityShortId ?: "")
                        str("spiderX", "/")
                    }
                }
                node.tls -> {
                    str("security", "tls")
                    // Xray-core v26.12+ removed allowInsecure (true is rejected even though
                    // Clash subscriptions commonly set skip-cert-verify). TLS certificates are
                    // verified normally against serverName instead.
                    if (node.skipCertVerify) {
                        warnings.add("Node '${node.name}': skip-cert-verify ignored; Xray 26 removed allowInsecure and verifies certificates normally")
                    }
                    obj("tlsSettings") {
                        str("serverName", node.servername ?: node.server)
                        str("fingerprint", node.clientFingerprint ?: "chrome")
                    }
                }
                else -> str("security", "none")
            }
            if (network == "ws") {
                obj("wsSettings") {
                    str("path", node.wsPath ?: "/")
                    if (node.wsHeaders.isNotEmpty()) {
                        obj("headers") {
                            node.wsHeaders.forEach { (k, v) -> str(k, v) }
                        }
                    }
                }
            }
        }
        if (node.flow != null && !reality && network != "ws") {
            warnings.add("Node '${node.name}' has flow '${node.flow}' on non-Reality transport; kept as configured")
        }
    }

    private fun JsonObj.shadowsocksOutbound(node: ProxyNode) {
        str("protocol", "shadowsocks")
        // Xray-core v26.12+ also uses flat outbound settings for Shadowsocks.
        obj("settings") {
            str("address", node.server)
            num("port", node.port)
            str("method", node.cipher.orEmpty())
            str("password", node.password.orEmpty())
        }
    }

    private fun JsonObj.routeRule(rule: XrayRouteRule, proxyOutboundTag: String? = null) {
        str("type", "field")
        if (rule.inboundTag.isNotEmpty()) strArray("inboundTag", rule.inboundTag)
        if (rule.domains.isNotEmpty()) strArray("domain", rule.domains)
        if (rule.ips.isNotEmpty()) strArray("ip", rule.ips)
        if (!rule.port.isNullOrBlank()) str("port", rule.port)
        if (rule.process.isNotEmpty()) strArray("process", rule.process)
        val outbound = rule.outboundTag
        if (outbound == RuleCompiler.TAG_PROXY) {
            if (proxyOutboundTag != null) str("outboundTag", proxyOutboundTag)
            else str("balancerTag", BALANCER_TAG)
        } else if (outbound != null) {
            str("outboundTag", outbound)
        } else if (rule.balancerTag != null) {
            str("balancerTag", rule.balancerTag)
        }
    }

    companion object {
        const val BALANCER_TAG = "active"
    }
}
