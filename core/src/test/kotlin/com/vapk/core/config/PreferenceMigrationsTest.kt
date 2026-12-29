package com.vapk.core.config

import org.junit.Assert.assertEquals
import org.junit.Test

class PreferenceMigrationsTest {
    @Test
    fun latencyDefaultsUsePlainHttpAndMigrateOldHttpsDefaults() {
        assertEquals("http://cp.cloudflare.com/generate_204", AppDefaults.LATENCY_TEST_URL)
        assertEquals(AppDefaults.LATENCY_TEST_URL, PreferenceMigrations.normalizeLatencyUrl(null))
        assertEquals(AppDefaults.LATENCY_TEST_URL, PreferenceMigrations.normalizeLatencyUrl("https://cp.cloudflare.com/generate_204"))
        assertEquals(AppDefaults.LATENCY_TEST_URL, PreferenceMigrations.normalizeLatencyUrl("https://www.gstatic.com/generate_204"))
        assertEquals("http://custom.example/204", PreferenceMigrations.normalizeLatencyUrl("http://custom.example/204"))
    }

    @Test
    fun speedTestLegacyPairMigratesTogether() {
        assertEquals(
            AppDefaults.SPEED_TEST_URL to AppDefaults.SPEED_TEST_BYTES,
            PreferenceMigrations.normalizeSpeedTest("https://www.gstatic.com/webp/gallery/4.jpg", 257_056),
        )
        assertEquals(
            AppDefaults.SPEED_TEST_URL to AppDefaults.SPEED_TEST_BYTES,
            PreferenceMigrations.normalizeSpeedTest("https://i.ytimg.com/vi/dQw4w9WgXcQ/maxresdefault.jpg", 65_324),
        )
        assertEquals(
            "https://custom.example/speed.bin" to 3_000_000,
            PreferenceMigrations.normalizeSpeedTest("https://custom.example/speed.bin", 3_000_000),
        )
    }

    @Test
    fun directEvolutionDefaultsStayAlignedWithAppDefaults() {
        assertEquals("relativeTop8V2Migrated", PreferenceMigrations.DIRECT_EVOLUTION_MIGRATED_KEY)
        assertEquals(AppDefaults.ALLOW_ACTIVE_CALIBRATION, PreferenceMigrations.DIRECT_EVOLUTION_ALLOW_ACTIVE_CALIBRATION)
        assertEquals(AppDefaults.RELATIVE_TOP8_ENABLED, PreferenceMigrations.DIRECT_EVOLUTION_RELATIVE_TOP8_ENABLED)
        assertEquals(
            AppDefaults.ACTIVE_AUTO_CALIBRATION_ENABLED,
            PreferenceMigrations.DIRECT_EVOLUTION_ACTIVE_AUTO_CALIBRATION_ENABLED,
        )
    }

    @Test
    fun ruleUrlsMigrateOldDefaultsAndKeepCustomValues() {
        assertEquals(AppDefaults.GFWLIST_URL, PreferenceMigrations.normalizeGfwlistUrl("https://raw.githubusercontent.com/gfwlist/gfwlist/master/gfwlist.txt"))
        assertEquals(AppDefaults.GEOSITE_URL, PreferenceMigrations.normalizeGeositeUrl("https://raw.githubusercontent.com/v2fly/domain-list-community/release/dlc.dat"))
        assertEquals("https://custom.example/rules.txt", PreferenceMigrations.normalizeGfwlistUrl("https://custom.example/rules.txt"))
    }
}
