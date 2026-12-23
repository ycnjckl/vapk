package com.vapk.core.parser

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ClashYamlParserTest {

    private val edgeSample = """
        port: 7890
        mode: rule
        proxies:
          - {name: CF官方优选1, server: 104.19.39.165, port: 2083, type: vless, uuid: 11111111-1111-1111-1111-111111111111, tls: true, servername: edge.example.com, network: ws, skip-cert-verify: false, client-fingerprint: chrome, ws-opts: {path: /ws, headers: {Host: edge.example.com}}}
          - {name: CF官方优选2, server: 104.18.35.162, port: 2083, type: vless, uuid: 11111111-1111-1111-1111-111111111111, tls: true, servername: edge.example.com, network: ws, ws-opts: {path: /ws}}
        proxy-groups:
          - name: 🚀 节点选择
            type: select
            proxies: [♻️ 自动选择, DIRECT]
          - name: ♻️ 自动选择
            type: url-test
            url: http://www.gstatic.com/generate_204
            interval: 300
            tolerance: 50
            proxies: [CF官方优选1, CF官方优选2]
        rules:
          - DOMAIN-SUFFIX,play.googleapis.com,🚀 节点选择
          - DOMAIN,dl.google.com,🚀 节点选择
          - IP-CIDR,10.0.0.0/8,DIRECT,no-resolve
          - GEOIP,LAN,DIRECT
          - GEOSITE,cn,DIRECT
          - PROCESS-NAME,com.example.app,DIRECT
          - MATCH,🚀 节点选择
    """.trimIndent()

    private val jmsSample = """
        mixed-port: 7890
        proxies:
          - name: "JMS-1"
            type: ss
            server: 104.225.238.178
            port: 18756
            cipher: aes-256-gcm
            password: secret
            udp: true
          - name: "JMS-2"
            type: vless
            server: 65.49.206.179
            port: 443
            uuid: 22222222-2222-2222-2222-222222222222
            flow: xtls-rprx-vision
            network: tcp
            udp: true
            tls: true
            servername: portal.example.com
            client-fingerprint: chrome
            reality-opts:
              public-key: PUBLICKEY
              short-id: 051f20c2344a2dfd
        proxy-groups:
          - name: JMS
            type: select
            proxies: [JMS Auto, JMS-1, JMS-2, DIRECT]
          - name: JMS Auto
            type: url-test
            proxies: [JMS-1, JMS-2]
            url: https://www.gstatic.com/generate_204
            interval: 300
        rules:
          - MATCH,JMS
    """.trimIndent()

    @Test
    fun parsesEdgetunnelStyleVlessWsTlsAndRules() {
        val parsed = ClashYamlParser().parse(edgeSample)
        assertEquals(2, parsed.nodes.size)
        val node = parsed.nodes[0]
        assertEquals("vless", node.type)
        assertEquals("104.19.39.165", node.server)
        assertEquals(2083, node.port)
        assertTrue(node.tls)
        assertEquals("edge.example.com", node.servername)
        assertEquals("ws", node.network)
        assertEquals("/ws", node.wsPath)
        assertEquals("edge.example.com", node.wsHeaders["Host"])
        assertEquals(listOf("🚀 节点选择", "♻️ 自动选择"), parsed.groups.map { it.name })
        assertEquals(7, parsed.rules.size)
        assertEquals("DOMAIN-SUFFIX", parsed.rules[0].type)
        assertEquals("play.googleapis.com", parsed.rules[0].matcher)
        assertEquals("🚀 节点选择", parsed.rules[0].target)
        assertEquals("MATCH", parsed.rules.last().type)
        assertEquals("🚀 节点选择", parsed.rules.last().target)
        assertTrue(parsed.warnings.isEmpty())
    }

    @Test
    fun parsesJmsRealityAndShadowsocks() {
        val parsed = ClashYamlParser().parse(jmsSample)
        assertEquals(2, parsed.nodes.size)
        val ss = parsed.nodes[0]
        assertEquals("ss", ss.normalizedType)
        assertEquals("aes-256-gcm", ss.cipher)
        assertEquals("secret", ss.password)
        val vless = parsed.nodes[1]
        assertEquals("xtls-rprx-vision", vless.flow)
        assertEquals("portal.example.com", vless.servername)
        assertEquals("PUBLICKEY", vless.realityPublicKey)
        assertEquals("051f20c2344a2dfd", vless.realityShortId)
        assertEquals(2, parsed.groups.size)
        assertEquals("url-test", parsed.groups[1].type)
        assertEquals(1, parsed.rules.size)
        assertEquals("JMS", parsed.rules[0].target)
    }

    @Test
    fun dedupKeyIncludesEndpointButNotName() {
        val a = ClashYamlParser().parse(edgeSample).nodes[0]
        val renamed = a.copy(name = "renamed")
        assertEquals(a.uniqueKey(), renamed.uniqueKey())
        assertTrue(a.uniqueKey() != a.copy(port = 443).uniqueKey())
        assertTrue(a.uniqueKey() != a.copy(wsPath = "/other").uniqueKey())
    }

    @Test
    fun skipsMalformedNodesAndKeepsValidOnes() {
        val content = """
            proxies:
              - name: bad1
                type: vless
                server: 1.2.3.4
                port: 443
              - name: bad2
                type: ss
                server: 1.2.3.4
                port: 99999
                cipher: aes-256-gcm
                password: x
              - name: good
                type: vless
                server: 1.2.3.4
                port: 443
                uuid: u
                tls: true
                network: ws
                ws-opts: {path: /x}
            rules:
              - BAD-RULE
        """.trimIndent()
        val parsed = ClashYamlParser().parse(content)
        assertEquals(1, parsed.nodes.size)
        assertEquals("good", parsed.nodes[0].name)
        assertTrue(parsed.warnings.any { it.contains("bad1") })
        assertTrue(parsed.warnings.any { it.contains("bad2") })
    }

    @Test
    fun parsesBase64EncodedClashYaml() {
        val encoded = java.util.Base64.getEncoder().encodeToString(jmsSample.toByteArray())
        val parsed = ClashYamlParser().parse(encoded)
        assertEquals(2, parsed.nodes.size)
        assertNotNull(parsed.nodes.firstOrNull())
        assertFalse(parsed.nodes.isEmpty())
    }

    @Test(expected = ClashParseException::class)
    fun rejectsEmptyContent() {
        ClashYamlParser().parse("   ")
    }
}
