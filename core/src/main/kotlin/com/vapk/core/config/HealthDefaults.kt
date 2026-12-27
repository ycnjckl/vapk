package com.vapk.core.config

/**
 * Shared active-path health check defaults used by both Android and Windows adapters.
 * Keeping the timing here prevents the two clients from drifting apart again.
 */
object HealthDefaults {
    /** Per-check request timeout; CF nodes can legitimately take 1-2.5s for the probe URL. */
    const val TIMEOUT_MS = 5_000L
    /** Normal interval between active-path health checks while connected. */
    const val PERIOD_MS = 60_000L
    /** Fast recheck after the first failed check; still requires two consecutive failures. */
    const val RETRY_AFTER_FIRST_FAILURE_MS = 15_000L
    /** Android shows the startup health task separately, so the periodic loop starts later. */
    const val ANDROID_INITIAL_DELAY_MS = 120_000L
    /** Windows has no separate startup health thread, so check shortly after connecting. */
    const val WINDOWS_INITIAL_DELAY_MS = 5_000L
    /** Cap for health latency samples used in the rolling baseline median. */
    const val BASELINE_SAMPLE_CAP_MS = TIMEOUT_MS
}
