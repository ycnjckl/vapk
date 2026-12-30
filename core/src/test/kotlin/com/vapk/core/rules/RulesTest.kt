package com.vapk.core.rules

import com.vapk.core.model.RoutingRule
import com.vapk.core.model.RuleMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RulesTest {

    @Test
    fun parsesRawAndBase64Gfwlist() {
        val raw = """
            [AutoProxy 0.2.9]
            ! comment
            ||youtube.com
            @@||example.com
            |http://blocked.example.org/path
            .openai.com
            keyword-test*
            /regex\d+/
            plain.example.net
        """.trimIndent()
        val rules = GfwListParser.parse(raw)
        assertTrue(rules.any { it.pattern == "youtube.com" && it.kind == DomainKind.SUFFIX && !it.exception })
        assertTrue(rules.any { it.pattern == "example.com" && it.exception })
        assertTrue(rules.any { it.pattern == "blocked.example.org" && it.kind == DomainKind.DOMAIN })
        assertTrue(rules.any { it.pattern == "openai.com" && it.kind == DomainKind.SUFFIX })
        assertTrue(rules.any { it.pattern == "plain.example.net" && it.kind == DomainKind.SUFFIX })
        assertTrue(rules.any { it.pattern.contains("regex") && it.kind == DomainKind.REGEX })

        val encoded = java.util.Base64.getEncoder().encodeToString(raw.toByteArray())
        val decodedRules = GfwListParser.parse(encoded)
        assertEquals(rules.size, decodedRules.size)
    }

    @Test
    fun compilesClashRulesAndBatchesDomains() {
        val rules = listOf(
            "DOMAIN-SUFFIX,play.googleapis.com,🚀 节点选择",
            "DOMAIN,dl.google.com,🚀 节点选择",
            "DOMAIN-KEYWORD,google,🚀 节点选择",
            "IP-CIDR,10.0.0.0/8,DIRECT,no-resolve",
            "GEOIP,LAN,DIRECT",
            "GEOIP,CN,DIRECT",
            "GEOSITE,cn,DIRECT",
            "PROCESS-NAME,com.example.app,DIRECT",
            "MATCH,🚀 节点选择",
        ).mapNotNull { RoutingRule.parse(it) }
        val result = RuleCompiler.compileClashRules(rules)
        assertEquals("proxy", result.finalTarget)
        // Batched domain rule + IP + GEOIP private + GEOIP cn + GEOSITE
        assertEquals(5, result.rules.size)
        val first = result.rules[0]
        assertEquals("proxy", first.outboundTag)
        assertEquals(
            listOf("domain:play.googleapis.com", "full:dl.google.com", "keyword:google"),
            first.domains,
        )
        assertEquals("direct", result.rules[1].outboundTag)
        assertEquals(listOf("10.0.0.0/8"), result.rules[1].ips)
        assertEquals(listOf("geoip:private"), result.rules[2].ips)
        assertEquals(listOf("geoip:cn"), result.rules[3].ips)
        assertEquals(listOf("geosite:cn"), result.rules[4].domains)
        assertTrue(result.warnings.any { it.contains("PROCESS-NAME") })
    }

    @Test
    fun compilesGenericGfwlistAndGeositeRulesInOrder() {
        val gfw = GfwListParser.parse(
            """
            ||youtube.com
            @@||direct.example.com
            """.trimIndent()
        )
        val result = RuleCompiler.compileGenericRules(gfw)
        assertEquals("proxy", result.finalTarget)
        // private direct, exception direct, proxy gfw, geosite cn direct, geoip cn direct
        assertEquals(5, result.rules.size)
        assertEquals("direct", result.rules[0].outboundTag)
        assertEquals(listOf("geoip:private"), result.rules[0].ips)
        assertEquals("direct", result.rules[1].outboundTag)
        assertEquals("proxy", result.rules[2].outboundTag)
        assertEquals(listOf("domain:youtube.com"), result.rules[2].domains)
        assertEquals(listOf("geosite:cn"), result.rules[3].domains)
        assertEquals(listOf("geoip:cn"), result.rules[4].ips)
    }

    @Test
    fun edgetunnelModePreservesProviderRulesAndIgnoresGenericRules() {
        val provider = listOf(RoutingRule.parse("DOMAIN-SUFFIX,youtube.com,🚀 节点选择")!!, RoutingRule.parse("MATCH,DIRECT")!!)
        val gfw = GfwListParser.parse("||example.org")
        val result = RuleCompiler.compileForMode(RuleMode.EDGETUNNEL_BUILTIN, provider, gfw)
        assertEquals("direct", result.finalTarget)
        assertTrue(result.rules.any { it.domains.contains("domain:youtube.com") })
        assertFalse(result.rules.any { it.domains.contains("domain:example.org") })
    }
    @Test
    fun customDirectDomainsBeatGfwProxyInGenericMode() {
        val gfw = GfwListParser.parse("||xiang1tech.com\n||youtube.com")
        val result = RuleCompiler.compileGenericRules(gfw, "xiang1tech.com\nfull:mail.private.example")
        assertEquals("proxy", result.finalTarget)
        // private direct, custom direct, gfw proxy, geosite, geoip
        assertEquals(5, result.rules.size)
        assertEquals("direct", result.rules[0].outboundTag)
        assertEquals(listOf("geoip:private"), result.rules[0].ips)
        assertEquals("direct", result.rules[1].outboundTag)
        assertEquals(listOf("domain:xiang1tech.com", "full:mail.private.example"), result.rules[1].domains)
        assertEquals("proxy", result.rules[2].outboundTag)
        assertEquals(listOf("domain:xiang1tech.com", "domain:youtube.com"), result.rules[2].domains)
    }

    @Test
    fun customDirectDomainsArePrependedInProviderModes() {
        val provider = listOf(
            RoutingRule.parse("DOMAIN-SUFFIX,xiang1tech.com,PROXY")!!,
            RoutingRule.parse("MATCH,PROXY")!!,
        )
        for (mode in listOf(RuleMode.EDGETUNNEL_BUILTIN, RuleMode.CUSTOM)) {
            val result = RuleCompiler.compileForMode(
                mode = mode,
                providerRules = provider,
                gfwRules = emptyList(),
                preserveProviderRules = true,
                directDomains = "xiang1tech.com",
            )
            assertEquals("direct", result.rules.first().outboundTag)
            assertEquals(listOf("domain:xiang1tech.com"), result.rules.first().domains)
            assertEquals("proxy", result.rules[1].outboundTag)
        }
    }

}
