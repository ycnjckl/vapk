package com.vapk.core.config

import com.vapk.core.model.ProxyNode
import com.vapk.core.model.RoutingRule
import com.vapk.core.model.RuleMode
import com.vapk.core.rules.GfwListParser
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class XrayConfigBuilderTest {

    private val edgeNode = ProxyNode(
        name = "CF官方优选1",
        type = "vless",
        server = "104.19.39.165",
        port = 2083,
        uuid = "11111111-1111-1111-1111-111111111111",
        tls = true,
        servername = "edge.example.com",
        network = "ws",
        wsPath = "/ws",
        wsHeaders = mapOf("Host" to "edge.example.com"),
        clientFingerprint = "chrome",
    )

    private val realityNode = ProxyNode(
        name = "JMS-Reality",
        type = "vless",
        server = "65.49.206.179",
        port = 443,
        uuid = "22222222-2222-2222-2222-222222222222",
        tls = true,
        servername = "portal.example.com",
        network = "tcp",
        flow = "xtls-rprx-vision",
        realityPublicKey = "PUBLICKEY",
        realityShortId = "051f20c2344a2dfd",
        clientFingerprint = "chrome",
    )

    private val ssNode = ProxyNode(
        name = "JMS-SS",
        type = "ss",
        server = "104.225.238.178",
        port = 18756,
        cipher = "aes-256-gcm",
        password = "secret",
        udp = true,
    )

    @Test
    fun catalogOnlyEmptyGroupsRulesStillBuildsConfigFromRuleMode() {
        val builder = XrayConfigBuilder()
        val result = builder.build(
            XrayBuildRequest(
                nodes = listOf(ssNode),
                activeNodeKey = ssNode.uniqueKey(),
                ruleMode = RuleMode.GFWLIST_GEOSITE,
                providerRules = emptyList(),
                gfwRules = emptyList(),
                preserveProviderRules = true,
                tunEnabled = true,
            )
        )
        val root = JSONObject(result.json)
        assertEquals("tun", root.getJSONArray("inbounds").getJSONObject(0).getString("protocol"))
        assertTrue(root.getJSONArray("outbounds").length() >= 4)
        assertTrue(root.getJSONObject("routing").getJSONArray("rules").length() > 0)
        assertEquals(ssNode.uniqueKey(), result.tagsByNodeKey.keys.single())
    }

    @Test
    fun buildsValidXrayConfigWithTunBalancerApiAndAllProtocols() {
        val builder = XrayConfigBuilder()
        val rules = listOf(
            RoutingRule.parse("DOMAIN-SUFFIX,youtube.com,🚀 节点选择")!!,
            RoutingRule.parse("IP-CIDR,10.0.0.0/8,DIRECT")!!,
            RoutingRule.parse("GEOIP,CN,DIRECT")!!,
            RoutingRule.parse("MATCH,🚀 节点选择")!!,
        )
        val result = builder.build(
            XrayBuildRequest(
                nodes = listOf(edgeNode, realityNode, ssNode),
                activeNodeKey = realityNode.uniqueKey(),
                ruleMode = RuleMode.EDGETUNNEL_BUILTIN,
                providerRules = rules,
                tunEnabled = true,
            )
        )
        val root = JSONObject(result.json)
        assertEquals(3, result.tagsByNodeKey.size)
        assertEquals("node-1", result.activeTag)
        assertEquals("node-1", result.tagsByNodeKey[realityNode.uniqueKey()])

        val inbounds = root.getJSONArray("inbounds")
        assertEquals("tun", inbounds.getJSONObject(0).getString("protocol"))
        assertEquals("socks", inbounds.getJSONObject(1).getString("protocol"))
        assertEquals(1500, inbounds.getJSONObject(0).getJSONObject("settings").getInt("MTU"))

        val outbounds = root.getJSONArray("outbounds")
        assertEquals(3 + 3, outbounds.length()) // nodes + direct + block + dns-out
        val vless = outbounds.getJSONObject(0)
        assertEquals("vless", vless.getString("protocol"))
        val stream = vless.getJSONObject("streamSettings")
        assertEquals("ws", stream.getString("network"))
        assertEquals("tls", stream.getString("security"))
        assertEquals("/ws", stream.getJSONObject("wsSettings").getString("path"))
        assertEquals("edge.example.com", stream.getJSONObject("tlsSettings").getString("serverName"))
        assertTrue(!stream.getJSONObject("tlsSettings").has("allowInsecure"))

        assertEquals("104.19.39.165", vless.getJSONObject("settings").getString("address"))
        assertEquals(2083, vless.getJSONObject("settings").getInt("port"))
        assertEquals("none", vless.getJSONObject("settings").getString("encryption"))

        val reality = outbounds.getJSONObject(1)
        val realityStream = reality.getJSONObject("streamSettings")
        assertEquals("reality", realityStream.getString("security"))
        assertEquals("PUBLICKEY", realityStream.getJSONObject("realitySettings").getString("publicKey"))
        assertEquals("xtls-rprx-vision", reality.getJSONObject("settings").getString("flow"))
        assertEquals("22222222-2222-2222-2222-222222222222", reality.getJSONObject("settings").getString("id"))

        val ss = outbounds.getJSONObject(2)
        assertEquals("shadowsocks", ss.getString("protocol"))
        assertEquals("aes-256-gcm", ss.getJSONObject("settings").getString("method"))
        assertEquals("104.225.238.178", ss.getJSONObject("settings").getString("address"))

        val api = root.getJSONObject("api")
        assertEquals("127.0.0.1:10815", api.getString("listen"))
        assertTrue(api.getJSONArray("services").toString().contains("HandlerService"))
        assertTrue(api.getJSONArray("services").toString().contains("RoutingService"))
        val observatory = root.getJSONObject("observatory")
        assertEquals("node-1", observatory.getJSONArray("subjectSelector").getString(0))
        val catchAllRule = root.getJSONObject("routing").getJSONArray("rules")
            .getJSONObject(root.getJSONObject("routing").getJSONArray("rules").length() - 1)
        assertEquals("tcp,udp", catchAllRule.getString("network"))

        val routing = root.getJSONObject("routing")
        val balancers = routing.getJSONArray("balancers")
        assertEquals("active", balancers.getJSONObject(0).getString("tag"))
        assertEquals(1, balancers.getJSONObject(0).getJSONArray("selector").length())
        assertEquals("node-1", balancers.getJSONObject(0).getJSONArray("selector").getString(0))
        val routeRules = routing.getJSONArray("rules")
        // dns hijack + domestic-dns direct + quic block + youtube + ip + geoip + catch-all
        assertEquals(7, routeRules.length())
        assertEquals("direct", routeRules.getJSONObject(1).getString("outboundTag"))
        assertEquals("block", routeRules.getJSONObject(2).getString("outboundTag"))
        assertEquals("udp", routeRules.getJSONObject(2).getString("network"))
        assertEquals("443", routeRules.getJSONObject(2).getString("port"))
        assertEquals("active", routeRules.getJSONObject(3).getString("balancerTag"))
        assertEquals("direct", routeRules.getJSONObject(4).getString("outboundTag"))
        val catchAll = routeRules.getJSONObject(routeRules.length() - 1)
        assertEquals("active", catchAll.getString("balancerTag"))

        // Every routing target must reference an existing outbound or balancer.
        val outboundTags = (0 until outbounds.length()).map { outbounds.getJSONObject(it).getString("tag") }.toSet()
        val balancerTags = (0 until balancers.length()).map { balancers.getJSONObject(it).getString("tag") }.toSet()
        for (i in 0 until routeRules.length()) {
            val r = routeRules.getJSONObject(i)
            if (r.has("outboundTag")) assertTrue(outboundTags.contains(r.getString("outboundTag")))
            if (r.has("balancerTag")) assertTrue(balancerTags.contains(r.getString("balancerTag")))
        }

        val dns = root.getJSONObject("dns")
        assertEquals("UseIPv4", dns.getString("queryStrategy"))
        assertEquals("fakedns", dns.getJSONArray("servers").getJSONObject(0).getString("address"))
        assertEquals("223.5.5.5", dns.getJSONArray("servers").getJSONObject(1).getString("address"))
        assertEquals("198.18.0.0/15", root.getJSONObject("fakeDns").getString("ipPool"))
        assertTrue(inbounds.getJSONObject(0).getJSONObject("sniffing").getJSONArray("destOverride").toString().contains("fakedns"))
    }

    @Test
    fun genericModeUsesGfwlistAndGeositeInsteadOfProviderRules() {
        val builder = XrayConfigBuilder()
        val gfw = GfwListParser.parse("||youtube.com")
        val result = builder.build(
            XrayBuildRequest(
                nodes = listOf(edgeNode),
                ruleMode = RuleMode.GFWLIST_GEOSITE,
                providerRules = listOf(RoutingRule.parse("MATCH,DIRECT")!!),
                gfwRules = gfw,
                tunEnabled = false,
            )
        )
        val root = JSONObject(result.json)
        val inbounds = root.getJSONArray("inbounds")
        assertEquals(1, inbounds.length())
        assertEquals("socks", inbounds.getJSONObject(0).getString("protocol"))
        val rules = root.getJSONObject("routing").getJSONArray("rules")
        // dns + domestic-dns direct + quic block + private + exception? none + gfw proxy + geosite cn + geoip cn + catch-all
        assertEquals(8, rules.length())
        assertEquals("active", rules.getJSONObject(rules.length() - 1).getString("balancerTag"))
        val catchAllOutbound = rules.getJSONObject(rules.length() - 1).optString("outboundTag", "")
        assertEquals("", catchAllOutbound)
    }

    @Test
    fun buildsProbePoolConfigWithOneLocalSocksPortPerNode() {
        val builder = XrayConfigBuilder()
        val pool = builder.buildProbePoolConfig(listOf(realityNode), 39000)
        val root = JSONObject(pool.json)
        val inbounds = root.getJSONArray("inbounds")
        assertEquals(1, inbounds.length())
        assertEquals("socks", inbounds.getJSONObject(0).getString("protocol"))
        assertEquals(39000, inbounds.getJSONObject(0).getInt("port"))
        val outbounds = root.getJSONArray("outbounds")
        assertEquals("p0", outbounds.getJSONObject(0).getString("tag"))
        assertEquals("vless", outbounds.getJSONObject(0).getString("protocol"))
        assertEquals("direct", outbounds.getJSONObject(1).getString("tag"))
        assertEquals(mapOf(realityNode.uniqueKey() to 39000), pool.portsByNodeKey)
        assertEquals("AsIs", root.getJSONObject("routing").getString("domainStrategy"))
    }
    @Test
    fun customDirectDomainsAddRealDnsServerAndRouteBeforeGfwProxy() {
        val builder = XrayConfigBuilder()
        val gfw = GfwListParser.parse("||youtube.com\n||xiang1tech.com")
        val result = builder.build(
            XrayBuildRequest(
                nodes = listOf(edgeNode),
                ruleMode = RuleMode.GFWLIST_GEOSITE,
                gfwRules = gfw,
                tunEnabled = true,
                directDomains = "xiang1tech.com\nfull:mail.private.example",
                directDnsServer = "192.168.1.1",
            )
        )
        val root = JSONObject(result.json)
        val routingRules = root.getJSONObject("routing").getJSONArray("rules")
        // dns hijack, domestic-dns direct, custom-dns direct, quic block, private, custom direct, gfw proxy...
        val customDnsRule = routingRules.getJSONObject(2)
        assertEquals("vapk-direct-dns", customDnsRule.getJSONArray("inboundTag").getString(0))
        assertEquals("direct", customDnsRule.getString("outboundTag"))
        val customRoute = routingRules.getJSONObject(5)
        assertEquals("direct", customRoute.getString("outboundTag"))
        assertEquals(
            listOf("domain:xiang1tech.com", "full:mail.private.example"),
            (0 until customRoute.getJSONArray("domain").length())
                .map { customRoute.getJSONArray("domain").getString(it) },
        )
        val proxyRoute = routingRules.getJSONObject(6)
        assertEquals("active", proxyRoute.getString("balancerTag"))
        assertTrue(proxyRoute.getJSONArray("domain").toString().contains("youtube.com"))

        val servers = root.getJSONObject("dns").getJSONArray("servers")
        assertEquals(3, servers.length())
        assertEquals("fakedns", servers.getJSONObject(0).getString("address"))
        val directServer = servers.getJSONObject(1)
        assertEquals("192.168.1.1", directServer.getString("address"))
        assertEquals(53, directServer.getInt("port"))
        assertEquals("vapk-direct-dns", directServer.getString("tag"))
        assertEquals("domain:xiang1tech.com", directServer.getJSONArray("domains").getString(0))
        assertTrue(!directServer.has("expectIPs"))
        assertEquals("223.5.5.5", servers.getJSONObject(2).getString("address"))
    }

    @Test
    fun desktopCustomDirectDomainsUseDirectDnsServer() {
        val result = XrayConfigBuilder().buildDesktop(
            DesktopXrayBuildRequest(
                node = edgeNode,
                ruleMode = RuleMode.GFWLIST_GEOSITE,
                gfwRules = GfwListParser.parse("||youtube.com"),
                directDomains = "xiang1tech.com",
                directDnsServer = "192.168.1.1",
            )
        )
        val root = JSONObject(result.json)
        val servers = root.getJSONObject("dns").getJSONArray("servers")
        assertEquals(2, servers.length())
        assertEquals("192.168.1.1", servers.getJSONObject(0).getString("address"))
        assertEquals("vapk-direct-dns", servers.getJSONObject(0).getString("tag"))
        assertEquals("domain:xiang1tech.com", servers.getJSONObject(0).getJSONArray("domains").getString(0))
        assertEquals("223.5.5.5", servers.getJSONObject(1).getString("address"))
        val rules = root.getJSONObject("routing").getJSONArray("rules")
        assertEquals("vapk-direct-dns", rules.getJSONObject(1).getJSONArray("inboundTag").getString(0))
        assertEquals("direct", rules.getJSONObject(1).getString("outboundTag"))
    }

}
