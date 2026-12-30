package com.vapk.core.config

import com.vapk.core.model.ProxyNode
import com.vapk.core.model.RoutingRule
import com.vapk.core.model.RuleMode
import com.vapk.core.rules.GfwListParser
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.util.Base64

/**
 * Optional integration test: validates the generated JSON with a real Xray-core binary.
 * Set VAPK_XRAY_BIN=/path/to/xray to enable (skipped otherwise so normal unit tests stay fast).
 */
class XrayValidationTest {
    private val xrayBin: String? = System.getenv("VAPK_XRAY_BIN")?.takeIf { File(it).canExecute() }

    private fun requireXray(): String {
        assumeTrue("VAPK_XRAY_BIN not set; skipping real Xray config validation", xrayBin != null)
        return xrayBin!!
    }

    private val edgeNode = ProxyNode(
        name = "edge",
        type = "vless",
        server = "104.19.39.165",
        port = 2083,
        uuid = "11111111-1111-1111-1111-111111111111",
        tls = true,
        skipCertVerify = true,
        servername = "fq1.example.com",
        network = "ws",
        wsPath = "/",
        wsHeaders = mapOf("Host" to "fq1.example.com"),
        clientFingerprint = "chrome",
    )

    private val realityNode = ProxyNode(
        name = "reality",
        type = "vless",
        server = "65.49.206.179",
        port = 443,
        uuid = "22222222-2222-2222-2222-222222222222",
        tls = true,
        servername = "portal.example.com",
        network = "tcp",
        flow = "xtls-rprx-vision",
        realityPublicKey = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32) { 7 }),
        realityShortId = "051f20c2344a2dfd",
        clientFingerprint = "chrome",
    )

    private val ssNode = ProxyNode(
        name = "ss",
        type = "shadowsocks",
        server = "104.225.238.178",
        port = 18756,
        cipher = "aes-256-gcm",
        password = "secret",
        udp = true,
    )

    private fun validate(json: String, label: String) {
        val bin = requireXray()
        val file = File.createTempFile("vapk-$label-", ".json")
        try {
            file.writeText(json)
            val process = ProcessBuilder(bin, "run", "-test", "-c", file.absolutePath)
                .redirectErrorStream(true)
                .start()
            val output = process.inputStream.bufferedReader().readText()
            val code = process.waitFor()
            assertTrue("Xray rejected $label config (exit=$code):\n$output", code == 0 && output.contains("Configuration OK"))
        } finally {
            file.delete()
        }
    }

    @Test
    fun generatedEdgetunnelTunConfigIsAcceptedByXray() {
        val rules = listOf(
            "DOMAIN-SUFFIX,play.googleapis.com,🚀 节点选择",
            "DOMAIN,dl.google.com,🚀 节点选择",
            "DOMAIN-KEYWORD,google,🚀 节点选择",
            "IP-CIDR,10.0.0.0/8,DIRECT,no-resolve",
            "GEOIP,LAN,DIRECT",
            "GEOSITE,cn,DIRECT",
            "PROCESS-NAME,com.example.app,DIRECT",
            "MATCH,🚀 节点选择",
        ).mapNotNull { RoutingRule.parse(it) }
        val result = XrayConfigBuilder().build(
            XrayBuildRequest(
                nodes = listOf(edgeNode, realityNode, ssNode),
                activeNodeKey = edgeNode.uniqueKey(),
                ruleMode = RuleMode.EDGETUNNEL_BUILTIN,
                providerRules = rules,
                tunEnabled = true,
                apiEnabled = true,
            )
        )
        validate(result.json, "edge-full")
    }

    @Test
    fun generatedGenericConfigIsAcceptedByXray() {
        val gfw = GfwListParser.parse(
            """
            [AutoProxy 0.2.9]
            ||youtube.com
            @@||direct.example.com
            |http://blocked.example.org/path
            /regex[0-9]+/
            """.trimIndent()
        )
        val result = XrayConfigBuilder().build(
            XrayBuildRequest(
                nodes = listOf(edgeNode, realityNode, ssNode),
                activeNodeKey = realityNode.uniqueKey(),
                ruleMode = RuleMode.GFWLIST_GEOSITE,
                gfwRules = gfw,
                tunEnabled = true,
                apiEnabled = true,
            )
        )
        validate(result.json, "generic-full")
    }

    @Test
    fun buildsDesktopLocalProxyConfigWithSocksAndHttpInbounds() {
        val gfw = GfwListParser.parse("||youtube.com\n")
        val result = XrayConfigBuilder().buildDesktop(
            DesktopXrayBuildRequest(
                node = edgeNode,
                ruleMode = RuleMode.GFWLIST_GEOSITE,
                gfwRules = gfw,
                socksPort = 12808,
                httpPort = 12809,
            )
        )
        val root = JSONObject(result.json)
        val inbounds = root.getJSONArray("inbounds")
        assertEquals(2, inbounds.length())
        assertEquals("socks", inbounds.getJSONObject(0).getString("protocol"))
        assertEquals(12808, inbounds.getJSONObject(0).getInt("port"))
        assertEquals("http", inbounds.getJSONObject(1).getString("protocol"))
        assertEquals(12809, inbounds.getJSONObject(1).getInt("port"))
        val outbounds = root.getJSONArray("outbounds")
        assertEquals("vless", outbounds.getJSONObject(0).getString("protocol"))
        assertEquals("proxy", outbounds.getJSONObject(0).getString("tag"))
        assertEquals("direct", outbounds.getJSONObject(1).getString("tag"))
        assertEquals("block", outbounds.getJSONObject(2).getString("tag"))
        val routing = root.getJSONObject("routing")
        val rules = routing.getJSONArray("rules")
        val catchAll = rules.getJSONObject(rules.length() - 1)
        assertEquals("tcp,udp", catchAll.getString("network"))
        assertEquals("proxy", catchAll.getString("outboundTag"))
        assertTrue(!result.json.contains("\"api\""))
        assertEquals("AsIs", routing.getString("domainStrategy"))
        val dns = root.getJSONObject("dns")
        assertEquals("UseIPv4", dns.getString("queryStrategy"))
        val servers = dns.getJSONArray("servers")
        assertEquals(1, servers.length())
        assertEquals("223.5.5.5", servers.getJSONObject(0).getString("address"))
        assertEquals("vapk-dns-cn", servers.getJSONObject(0).getString("tag"))
        val dnsCnRule = rules.getJSONObject(0)
        assertEquals("vapk-dns-cn", dnsCnRule.getJSONArray("inboundTag").getString(0))
        assertEquals("direct", dnsCnRule.getString("outboundTag"))
    }

    @Test
    fun generatedDesktopProxyConfigIsAcceptedByXray() {
        val gfw = GfwListParser.parse("||youtube.com\n@@||direct.example.com\n")
        val result = XrayConfigBuilder().buildDesktop(
            DesktopXrayBuildRequest(
                node = edgeNode,
                ruleMode = RuleMode.GFWLIST_GEOSITE,
                gfwRules = gfw,
                socksPort = 12808,
                httpPort = 12809,
            )
        )
        validate(result.json, "desktop-proxy")
    }

    @Test
    fun probePoolConfigIsAcceptedByXray() {
        val builder = XrayConfigBuilder()
        val pool = builder.buildProbePoolConfig(listOf(edgeNode, realityNode, ssNode), 39000)
        validate(pool.json, "probe-pool")
        assertTrue(pool.portsByNodeKey.values.containsAll(listOf(39000, 39001, 39002)))
    }
    @Test
    fun generatedGenericConfigWithCustomDirectDomainsIsAcceptedByXray() {
        val gfw = GfwListParser.parse("||youtube.com\n")
        val result = XrayConfigBuilder().build(
            XrayBuildRequest(
                nodes = listOf(edgeNode, realityNode, ssNode),
                activeNodeKey = realityNode.uniqueKey(),
                ruleMode = RuleMode.GFWLIST_GEOSITE,
                gfwRules = gfw,
                tunEnabled = true,
                apiEnabled = true,
                directDomains = "xiang1tech.com\nfull:mail.example.com",
                directDnsServer = "192.168.1.1",
            )
        )
        validate(result.json, "generic-direct-domains")
    }

    @Test
    fun generatedDesktopConfigWithCustomDirectDomainsIsAcceptedByXray() {
        val gfw = GfwListParser.parse("||youtube.com\n")
        val result = XrayConfigBuilder().buildDesktop(
            DesktopXrayBuildRequest(
                node = edgeNode,
                ruleMode = RuleMode.GFWLIST_GEOSITE,
                gfwRules = gfw,
                directDomains = "xiang1tech.com",
                directDnsServer = "192.168.1.1",
            )
        )
        validate(result.json, "desktop-direct-domains")
    }

}
