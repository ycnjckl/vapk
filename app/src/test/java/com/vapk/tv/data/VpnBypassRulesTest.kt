package com.vapk.tv.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class VpnBypassRulesTest {
    @Test
    fun sanitizeTrimsDedupesAndRejectsInvalidPackageNames() {
        val result = VpnBypassRules.sanitize(
            listOf(
                " com.dangbei.screencast ",
                "com.dangbei.screencast",
                "app.orchard.tv",
                "",
                "bad/package",
                "single",
                "com..double",
                "com.example.app_2",
            ),
        )
        assertEquals(
            listOf("com.dangbei.screencast", "app.orchard.tv", "com.example.app_2"),
            result,
        )
    }

    @Test
    fun parseTextAcceptsCommaNewlineAndWhitespaceSeparators() {
        val parsed = VpnBypassRules.parseText("a.b.c,\nd.e.f; g.h.i\tx.y.z")
        assertEquals(listOf("a.b.c", "d.e.f", "g.h.i", "x.y.z"), parsed)
    }

    @Test
    fun vpnAppModeParsesStoredValueAndFallsBackToDefault() {
        assertEquals(VpnAppMode.ALL_APPS_EXCEPT_BYPASS, VpnAppMode.fromStored(null))
        assertEquals(VpnAppMode.ALL_APPS_EXCEPT_BYPASS, VpnAppMode.fromStored("unknown"))
        assertEquals(VpnAppMode.ONLY_SELECTED, VpnAppMode.fromStored("only_selected"))
        assertEquals(VpnAppMode.ALL_APPS_EXCEPT_BYPASS, VpnAppMode.fromStored("all_except_bypass"))
    }

    @Test
    fun sanitizeCapsListSize() {
        val many = (1..VpnBypassRules.MAX_PACKAGES + 10).map { "com.example.app$it" }
        val sanitized = VpnBypassRules.sanitize(many)
        assertEquals(VpnBypassRules.MAX_PACKAGES, sanitized.size)
        assertTrue(sanitized.none { it.endsWith(".app129") })
    }
}
