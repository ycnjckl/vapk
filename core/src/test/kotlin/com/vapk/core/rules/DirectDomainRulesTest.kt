package com.vapk.core.rules

import com.vapk.core.config.SharedDns
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DirectDomainRulesTest {

    @Test
    fun parsesSuffixExactCommentsAndSeparators() {
        val raw = """
            # self-hosted mail
            xiang1tech.com
            .Example.COM.
            *.sub.example.org, full:mail.example.net
            =exact.example.net
            domain:prefixed.example.cn
            bad_host.example
            full:
        """.trimIndent()
        assertEquals(
            listOf(
                "domain:xiang1tech.com",
                "domain:example.com",
                "domain:sub.example.org",
                "full:mail.example.net",
                "full:exact.example.net",
                "domain:prefixed.example.cn",
            ),
            DirectDomainRules.xrayEntries(raw),
        )
        assertEquals(
            "xiang1tech.com\nexample.com\nsub.example.org\nfull:mail.example.net\nfull:exact.example.net\nprefixed.example.cn",
            DirectDomainRules.sanitize(raw),
        )
        assertEquals(
            "xiang1tech.com, example.com, sub.example.org, full:mail.example.net, full:exact.example.net, prefixed.example.cn",
            DirectDomainRules.formatInline(raw),
        )
    }

    @Test
    fun deduplicatesAndCapsEntries() {
        assertEquals(listOf("domain:example.com"), DirectDomainRules.xrayEntries("example.com\nEXAMPLE.com\n*.example.com"))
        val many = (1..(DirectDomainRules.MAX_ENTRIES + 20)).joinToString("\n") { "h$it.example.com" }
        assertEquals(DirectDomainRules.MAX_ENTRIES, DirectDomainRules.xrayEntries(many).size)
    }

    @Test
    fun normalizesDnsServerToIpLiteralOrDefault() {
        assertEquals("223.5.5.5", DirectDomainRules.normalizeDnsServer(null))
        assertEquals("223.5.5.5", DirectDomainRules.normalizeDnsServer(""))
        assertEquals("192.168.1.1", DirectDomainRules.normalizeDnsServer(" 192.168.1.1 "))
        assertEquals("2400:3200::1", DirectDomainRules.normalizeDnsServer("[2400:3200::1]"))
        assertEquals(SharedDns.DOMESTIC_SERVER, DirectDomainRules.normalizeDnsServer("dns.example.com"))
        assertEquals(SharedDns.DOMESTIC_SERVER, DirectDomainRules.normalizeDnsServer("192.168.1.1:53"))
        assertEquals(SharedDns.DOMESTIC_SERVER, DirectDomainRules.normalizeDnsServer("999.1.1.1"))
        assertTrue(DirectDomainRules.xrayEntries("").isEmpty())
    }
}
