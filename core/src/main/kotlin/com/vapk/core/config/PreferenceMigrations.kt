package com.vapk.core.config

/**
 * Pure normalization/migration rules for stored preference values.
 * Both clients persist preferences differently, but old defaults and replacements must agree.
 */
object PreferenceMigrations {
    /** Marker persisted after writing back the direct-evolution forced defaults. */
    const val DIRECT_EVOLUTION_MIGRATED_KEY = "relativeTop8V2Migrated"

    // Direct-evolution forced values shared by all clients. Keep sourced from AppDefaults.
    const val DIRECT_EVOLUTION_ALLOW_ACTIVE_CALIBRATION = AppDefaults.ALLOW_ACTIVE_CALIBRATION
    const val DIRECT_EVOLUTION_RELATIVE_TOP8_ENABLED = AppDefaults.RELATIVE_TOP8_ENABLED
    const val DIRECT_EVOLUTION_ACTIVE_AUTO_CALIBRATION_ENABLED = AppDefaults.ACTIVE_AUTO_CALIBRATION_ENABLED

    private const val LEGACY_SPEED_GSTATIC = "https://www.gstatic.com/webp/gallery/4.jpg"
    private const val LEGACY_SPEED_YTIMG = "https://i.ytimg.com/vi/dQw4w9WgXcQ/maxresdefault.jpg"
    private const val LEGACY_SPEED_BYTES_GSTATIC = 257_056
    private const val LEGACY_SPEED_BYTES_YTIMG = 65_324

    private const val LEGACY_LATENCY_GSTATIC = "https://www.gstatic.com/generate_204"
    private const val LEGACY_LATENCY_HTTPS_CP = "https://cp.cloudflare.com/generate_204"

    private const val LEGACY_GFWLIST_RAW = "https://raw.githubusercontent.com/gfwlist/gfwlist/master/gfwlist.txt"
    private const val LEGACY_GEOSITE_RELEASES = "https://github.com/v2fly/domain-list-community/releases/latest/download/dlc.dat"
    private const val LEGACY_GEOSITE_RAW = "https://raw.githubusercontent.com/v2fly/domain-list-community/release/dlc.dat"

    fun normalizeLatencyUrl(stored: String?): String = when (stored) {
        null, "", LEGACY_LATENCY_GSTATIC, LEGACY_LATENCY_HTTPS_CP -> AppDefaults.LATENCY_TEST_URL
        else -> stored
    }

    /**
     * Returns (speedTestUrl, speedTestBytes). Legacy URL/byte pairs are migrated only when both
     * values are recognizable old defaults, so user-customised values are preserved.
     */
    fun normalizeSpeedTest(storedUrl: String?, storedBytes: Int?): Pair<String, Int> {
        val url = storedUrl?.takeIf { it.isNotBlank() } ?: AppDefaults.SPEED_TEST_URL
        val bytes = storedBytes ?: AppDefaults.SPEED_TEST_BYTES
        val legacyUrl = url == LEGACY_SPEED_GSTATIC || url == LEGACY_SPEED_YTIMG
        val legacyBytes = bytes == LEGACY_SPEED_BYTES_GSTATIC || bytes == LEGACY_SPEED_BYTES_YTIMG
        return if (legacyUrl) {
            AppDefaults.SPEED_TEST_URL to (if (legacyBytes) AppDefaults.SPEED_TEST_BYTES else bytes)
        } else {
            url to bytes
        }
    }

    fun normalizeGfwlistUrl(stored: String?): String = when (stored) {
        null, "", LEGACY_GFWLIST_RAW -> AppDefaults.GFWLIST_URL
        else -> stored
    }

    fun normalizeGeositeUrl(stored: String?): String = when (stored) {
        null, "", LEGACY_GEOSITE_RELEASES, LEGACY_GEOSITE_RAW -> AppDefaults.GEOSITE_URL
        else -> stored
    }

    fun clampRefreshInterval(minutes: Int): Int =
        minutes.coerceIn(AppDefaults.REFRESH_INTERVAL_MIN_MINUTES, AppDefaults.REFRESH_INTERVAL_MAX_MINUTES)

    fun clampConcurrency(value: Int): Int =
        value.coerceIn(AppDefaults.TEST_CONCURRENCY_MIN, AppDefaults.TEST_CONCURRENCY_MAX)

    fun clampSpeedTestBytes(bytes: Int): Int =
        bytes.coerceIn(AppDefaults.SPEED_TEST_BYTES_MIN, AppDefaults.SPEED_TEST_BYTES_MAX)
}
