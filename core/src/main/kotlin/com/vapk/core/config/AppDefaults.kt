package com.vapk.core.config

/**
 * Shared application defaults used by both the Android and Windows clients.
 * Keep tuning/default values here so the two UI layers cannot drift apart.
 */
object AppDefaults {
    const val REFRESH_INTERVAL_MINUTES = 60
    const val REFRESH_INTERVAL_MIN_MINUTES = 30
    const val REFRESH_INTERVAL_MAX_MINUTES = 1440

    const val TEST_CONCURRENCY = 3
    const val TEST_CONCURRENCY_MIN = 1
    const val TEST_CONCURRENCY_MAX = 3

    const val SPEED_TEST_BYTES = 1_048_576
    const val SPEED_TEST_BYTES_MIN = 20_000
    const val SPEED_TEST_BYTES_MAX = 20_000_000

    // edgetunnel Worker intercepts cp.cloudflare.com / speed.cloudflare.com with a synthetic
    // 204. Plain HTTP works for both edgetunnel and normal proxies; HTTPS stalls on edgetunnel.
    const val LATENCY_TEST_URL = "http://cp.cloudflare.com/generate_204"
    const val SPEED_TEST_URL = "https://proof.ovh.net/files/1Mb.dat"
    const val GFWLIST_URL = "https://cdn.jsdelivr.net/gh/gfwlist/gfwlist@master/gfwlist.txt"
    const val GEOSITE_URL = "https://cdn.jsdelivr.net/gh/v2fly/domain-list-community@release/dlc.dat"
    const val GEOIP_URL = "https://cdn.jsdelivr.net/gh/v2fly/geoip@release/geoip.dat"

    // Quick first-pass filter: small real file. These URLs must match a real response body.
    const val QUICK_SPEED_URL = "https://i.ytimg.com/vi/dQw4w9WgXcQ/maxresdefault.jpg"
    const val QUICK_SPEED_BYTES = 65_324L

    // Shared probe request budgets (one total deadline per request, covering SOCKS/TLS/body).
    const val LATENCY_PROBE_TIMEOUT_MS = 15_000
    const val QUICK_PROBE_TIMEOUT_MS = 25_000
    const val SUSTAINED_PROBE_TIMEOUT_MS = 35_000
    const val PROBE_RETRY_TIMEOUT_MS = 15_000

    // Refresh pipeline shape and probe concurrency.
    const val STABILITY_TOP_N = 3
    const val STABILITY_EXTRA_ROUNDS = 1
    const val SUSTAINED_TOP_N = 8
    const val QUICK_PROBE_CONCURRENCY = 4
    const val SUSTAINED_PROBE_CONCURRENCY = 3
    const val STABILITY_PROBE_CONCURRENCY = 2
}
