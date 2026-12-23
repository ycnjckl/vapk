package com.vapk.core.config

import com.vapk.core.model.ProxyNode
import com.vapk.core.model.RoutingRule
import com.vapk.core.model.RuleMode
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
)

data class XrayBuildResult(
    val json: String,
    val tagsByNodeKey: Map<String, String>,
    val activeTag: String?,
    val warnings: List<String>,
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

        val compiled = RuleCompiler.compileForMode(
            mode = request.ruleMode,
            providerRules = request.providerRules,
            gfwRules = request.gfwRules,
            preserveProviderRules = request.preserveProviderRules,
        )
        warnings.addAll(compiled.warnings)

        val json = buildObj {
            obj("log") { str("loglevel", "warning") }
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
                        strArray("destOverride", listOf("http", "tls", "quic"))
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
                        strArray("destOverride", listOf("http", "tls", "quic"))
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
            obj("dns") {
                strArray("servers", request.dnsServers)
            }
        }

        return XrayBuildResult(json, tagsByKey, activeTag, warnings)
    }

    /**
     * Builds a minimal config for one outbound, used with AndroidLibXrayLite's
     * `measureOutboundDelay` native probe (no inbound or TUN needed).
     */
    fun buildProbeConfig(node: ProxyNode): String {
        val warnings = ArrayList<String>()
        return buildObj {
            obj("log") { str("loglevel", "warning") }
            objArray("outbounds", listOf(
                { outboundFor(node, "probe", warnings) },
                {
                    str("tag", RuleCompiler.TAG_DIRECT)
                    str("protocol", "freedom")
                },
            ))
        }
    }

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
                    obj("tlsSettings") {
                        str("serverName", node.servername ?: node.server)
                        bool("allowInsecure", node.skipCertVerify)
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

    private fun JsonObj.routeRule(rule: XrayRouteRule) {
        str("type", "field")
        if (rule.inboundTag.isNotEmpty()) strArray("inboundTag", rule.inboundTag)
        if (rule.domains.isNotEmpty()) strArray("domain", rule.domains)
        if (rule.ips.isNotEmpty()) strArray("ip", rule.ips)
        if (!rule.port.isNullOrBlank()) str("port", rule.port)
        if (rule.process.isNotEmpty()) strArray("process", rule.process)
        val outbound = rule.outboundTag
        if (outbound == RuleCompiler.TAG_PROXY) {
            str("balancerTag", BALANCER_TAG)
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
