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

    // Incremental scheduler defaults (see docs/NODE_SCHEDULING_DESIGN.md).
    const val SLOT_INTERVAL_MS = 300_000L
    const val SLOT_JITTER_MS = 15_000L
    const val WARMUP_SLOT_INTERVAL_MS = 120_000L
    const val WARMUP_SLOT_COUNT = 4
    const val SLOT_OVERFLOW_GUARD_MS = 5_000L
    const val BATCH_FETCH_MAX_NODES = 16
    const val NEW_QUEUE_MAX = 10
    const val NEW_QUEUE_LOW_WATER = 2
    const val SCREENED_PENDING_MAX = 24
    const val SCREEN_CONCURRENCY = 4
    const val SCREEN_TIMEOUT_MS = 5_000L
    const val SCREEN_WALL_DEADLINE_MS = 8_000L
    const val BOOTSTRAP_WAVE_SIZE = 4
    const val BOOTSTRAP_WAVE_CONCURRENCY = 2
    const val BOOTSTRAP_FETCH_TIMEOUT_MS = 15_000L
    const val BOOTSTRAP_SAMPLE_TIMEOUT_MS = 12_000L
    /** Legacy baseline floor retained for the rollback path; relative Top8 uses it only for early-stop. */
    const val BOOTSTRAP_MIN_SPEED_MBPS = 1.0
    const val BOOTSTRAP_EARLY_STOP_SPEED_MBPS = 1.0
    const val BOOTSTRAP_ALL_SLOW_MAX_NODES = NEW_QUEUE_MAX
    const val BOOTSTRAP_ALL_SLOW_BUDGET_MS = 60_000L
    const val ROUTINE_SAMPLE_BYTES = 256_000L
    const val CONFIRM_SAMPLE_BYTES = 1_048_576L
    const val LATENCY_SLOT_TIMEOUT_MS = 8_000L
    const val ROUTINE_TIMEOUT_MS = 15_000L
    const val ROUTINE_RETRY_TIMEOUT_MS = 8_000L
    const val CONFIRM_TIMEOUT_MS = 20_000L
    const val PROBE_WINDOW_MAX_MS = 60_000L
    const val RETEST_RESERVE_DENOMINATOR = 3
    const val MIN_FETCH_INTERVAL_MS = 1_800_000L
    const val FETCH_BACKOFF_INITIAL_MS = 60_000L
    const val FETCH_BACKOFF_MAX_MS = 1_800_000L
    const val MAX_RETEST_AGE_MS = 10_800_000L
    const val NODE_SAMPLE_TTL_MS = 7_200_000L
    const val ACTIVE_SCORE_FULL_CONF_MS = 1_800_000L
    const val ACTIVE_SCORE_TTL_MS = 7_200_000L
    const val ACTIVE_SCORE_MAX_AGE_MS = 21_600_000L
    const val SWITCH_MARGIN = 5.0
    const val SPEED_RATIO_THRESHOLD = 1.20
    const val SPEED_RATIO_STRONG = 1.35
    const val POOL_REPLACE_RATIO = 1.10
    const val POOL_REPLACE_RATIO_SINGLE_SAMPLE = 1.15
    const val QUALITY_MAX_LATENCY_MS = 2_000L
    const val DEGRADED_MAX_LATENCY_MS = 8_000L
    const val QUALITY_POOL_MIN_SUCCESS_RATE = 0.60
    const val QUALITY_SWITCH_MIN_SUCCESS_RATE = 0.80
    const val MIN_DWELL_MS = 600_000L
    const val SWITCH_FAIL_COOLDOWN_MS = 120_000L
    const val SWITCH_FAIL_COOLDOWN_MAX_MS = 600_000L
    const val LOW_SPEED_STREAK_DEMOTE = 2
    const val QUARANTINE_INITIAL_MS = 1_800_000L
    const val QUARANTINE_MAX_MS = 7_200_000L
    const val ALLOW_ACTIVE_CALIBRATION = false
    const val RELATIVE_TOP8_ENABLED = true
    const val ACTIVE_AUTO_CALIBRATION_ENABLED = true
    const val ACTIVE_REF_MAX_AGE_MS = 3_600_000L
    const val ACTIVE_REF_UNKNOWN_AFTER_MS = 7_200_000L
    const val ACTIVE_CALIBRATION_SAMPLE_BYTES = 256_000L
    const val ACTIVE_CALIBRATION_RETRY_BACKOFF_MS = 900_000L
    const val ACTIVE_CALIBRATION_TRIGGER_MIN_AGE_MS = 300_000L
    const val ACTIVE_CALIBRATION_REJECT_STREAK = 2
    const val ACTIVE_CALIBRATION_COHESION_RATIO = 1.25
    const val ACTIVE_CALIBRATION_SEVERE_DROP_RATIO = 0.70
    const val ACTIVE_SEVERE_TRIGGER_SUPPRESS_MS = 3_600_000L
    const val ACTIVE_REF_RECHECK_TTL_MS = 900_000L
    const val ACTIVE_REF_MIN_CONFIDENCE_FOR_COMPARE = 1.0
    const val CONFIRM_FAILURE_COOLDOWN_MS = 1_800_000L
    const val CONFIRM_MAX_ATTEMPTS_PER_TTL = 2
    const val DEGRADED_DEFER_MAX_MS = 900_000L
    const val BOOTSTRAP_MIN_RESERVE_BYTES = 2L * (ROUTINE_SAMPLE_BYTES + 4_096L)
    const val REQUEST_OVERHEAD_BYTES = 4_096L
    const val LATENCY_RESERVE_BYTES = 2L * REQUEST_OVERHEAD_BYTES
    const val ROUTINE_RESERVE_BYTES = 2L * (ROUTINE_SAMPLE_BYTES + REQUEST_OVERHEAD_BYTES)
    const val CONFIRM_RESERVE_BYTES = CONFIRM_SAMPLE_BYTES + REQUEST_OVERHEAD_BYTES
    const val SCREEN_RESERVE_BYTES = BATCH_FETCH_MAX_NODES * REQUEST_OVERHEAD_BYTES
    const val METERED_MODE = "REDUCE"
    const val ROAMING_MODE = "PAUSE_PROBES"
    const val BOOTSTRAP_ALLOWED_ON_METERED = true
    const val BOOTSTRAP_ALLOWED_ON_ROAMING = true
    const val DEEP_ALLOWED_ON_METERED = false
    const val DEEP_ALLOWED_ON_ROAMING = false
    const val WARMUP_ACCELERATION_ENABLED = true
    const val MAX_VALID_SAMPLES = 3
    const val RECENT_OUTCOMES_WINDOW = 5
    const val POOL_MAX = 8
    /** Recent tested historical candidates kept outside CandidateScope for UI history. */
    const val HISTORICAL_CANDIDATES_MAX = 100
    const val METERED_SLOT_INTERVAL_MS = 900_000L
    const val DEEP_WINDOW_MINUTES = 15
    const val DEEP_WINDOW_RESERVE_BYTES = 8L * (ROUTINE_SAMPLE_BYTES + 4_096L)
    const val DEEP_SAMPLE_INTERVAL_MS = 120_000L
    const val DEEP_SAMPLE_BYTES = ROUTINE_SAMPLE_BYTES
    const val DEEP_SAMPLE_TIMEOUT_MS = 10_000L
    const val DIAGNOSTICS_MAX_BYTES = 20_971_520L
    const val DIAGNOSTICS_SEGMENT_BYTES = 4_194_304L
    const val DIAGNOSTICS_KEEP_DAYS = 7
}
