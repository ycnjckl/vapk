package com.vapk.core.scheduler

import com.vapk.core.config.AppDefaults

/**
 * Policy precision for incremental node scheduling. Values mirror
 * docs/NODE_SCHEDULING_DESIGN.md v2.1 and are shared by Android and Windows.
 */
data class SchedulerPolicy(
    val slotIntervalMs: Long = AppDefaults.SLOT_INTERVAL_MS,
    val slotJitterMs: Long = AppDefaults.SLOT_JITTER_MS,
    val warmupSlotIntervalMs: Long = AppDefaults.WARMUP_SLOT_INTERVAL_MS,
    val warmupSlotCount: Int = AppDefaults.WARMUP_SLOT_COUNT,
    val slotOverflowGuardMs: Long = AppDefaults.SLOT_OVERFLOW_GUARD_MS,
    val batchFetchMaxNodes: Int = AppDefaults.BATCH_FETCH_MAX_NODES,
    val newQueueMax: Int = AppDefaults.NEW_QUEUE_MAX,
    val newQueueLowWater: Int = AppDefaults.NEW_QUEUE_LOW_WATER,
    val screenedPendingMax: Int = AppDefaults.SCREENED_PENDING_MAX,
    val screenConcurrency: Int = AppDefaults.SCREEN_CONCURRENCY,
    val screenTimeoutMs: Long = AppDefaults.SCREEN_TIMEOUT_MS,
    val screenWallDeadlineMs: Long = AppDefaults.SCREEN_WALL_DEADLINE_MS,
    val bootstrapWaveSize: Int = AppDefaults.BOOTSTRAP_WAVE_SIZE,
    val bootstrapWaveConcurrency: Int = AppDefaults.BOOTSTRAP_WAVE_CONCURRENCY,
    val bootstrapMinSpeedMbps: Double = AppDefaults.BOOTSTRAP_MIN_SPEED_MBPS,
    val bootstrapMinReserveBytes: Long = AppDefaults.BOOTSTRAP_MIN_RESERVE_BYTES,
    val routineSampleBytes: Long = AppDefaults.ROUTINE_SAMPLE_BYTES,
    val confirmSampleBytes: Long = AppDefaults.CONFIRM_SAMPLE_BYTES,
    val latencySlotTimeoutMs: Long = AppDefaults.LATENCY_SLOT_TIMEOUT_MS,
    val routineTimeoutMs: Long = AppDefaults.ROUTINE_TIMEOUT_MS,
    val routineRetryTimeoutMs: Long = AppDefaults.ROUTINE_RETRY_TIMEOUT_MS,
    val confirmTimeoutMs: Long = AppDefaults.CONFIRM_TIMEOUT_MS,
    val probeWindowMaxMs: Long = AppDefaults.PROBE_WINDOW_MAX_MS,
    val retestReserveDenominator: Int = AppDefaults.RETEST_RESERVE_DENOMINATOR,
    val minFetchIntervalMs: Long = AppDefaults.MIN_FETCH_INTERVAL_MS,
    val fetchBackoffInitialMs: Long = AppDefaults.FETCH_BACKOFF_INITIAL_MS,
    val fetchBackoffSecondMs: Long = 300_000L,
    val fetchBackoffThirdMs: Long = 900_000L,
    val fetchBackoffMaxMs: Long = AppDefaults.FETCH_BACKOFF_MAX_MS,
    val maxRetestAgeMs: Long = AppDefaults.MAX_RETEST_AGE_MS,
    val nodeSampleTtlMs: Long = AppDefaults.NODE_SAMPLE_TTL_MS,
    val activeScoreFullConfidenceMs: Long = AppDefaults.ACTIVE_SCORE_FULL_CONF_MS,
    val activeScoreTtlMs: Long = AppDefaults.ACTIVE_SCORE_TTL_MS,
    val activeScoreMaxAgeMs: Long = AppDefaults.ACTIVE_SCORE_MAX_AGE_MS,
    val switchMargin: Double = AppDefaults.SWITCH_MARGIN,
    val speedRatioThreshold: Double = AppDefaults.SPEED_RATIO_THRESHOLD,
    val minDwellMs: Long = AppDefaults.MIN_DWELL_MS,
    val switchFailCooldownMs: Long = AppDefaults.SWITCH_FAIL_COOLDOWN_MS,
    val switchFailCooldownMaxMs: Long = AppDefaults.SWITCH_FAIL_COOLDOWN_MAX_MS,
    val lowSpeedStreakDemote: Int = AppDefaults.LOW_SPEED_STREAK_DEMOTE,
    val quarantineInitialMs: Long = AppDefaults.QUARANTINE_INITIAL_MS,
    val quarantineMaxMs: Long = AppDefaults.QUARANTINE_MAX_MS,
    val allowActiveCalibration: Boolean = AppDefaults.ALLOW_ACTIVE_CALIBRATION,
    val warmupAccelerationEnabled: Boolean = AppDefaults.WARMUP_ACCELERATION_ENABLED,
    val degradedDeferMaxMs: Long = AppDefaults.DEGRADED_DEFER_MAX_MS,
    val requestOverheadBytes: Long = AppDefaults.REQUEST_OVERHEAD_BYTES,
    val latencyReserveBytes: Long = AppDefaults.LATENCY_RESERVE_BYTES,
    val routineReserveBytes: Long = AppDefaults.ROUTINE_RESERVE_BYTES,
    val confirmReserveBytes: Long = AppDefaults.CONFIRM_RESERVE_BYTES,
    val screenReserveBytes: Long = AppDefaults.SCREEN_RESERVE_BYTES,
    val meteredMode: String = AppDefaults.METERED_MODE,
    val roamingMode: String = AppDefaults.ROAMING_MODE,
    val bootstrapAllowedOnMetered: Boolean = AppDefaults.BOOTSTRAP_ALLOWED_ON_METERED,
    val bootstrapAllowedOnRoaming: Boolean = AppDefaults.BOOTSTRAP_ALLOWED_ON_ROAMING,
    val deepAllowedOnMetered: Boolean = AppDefaults.DEEP_ALLOWED_ON_METERED,
    val deepAllowedOnRoaming: Boolean = AppDefaults.DEEP_ALLOWED_ON_ROAMING,
    val maxValidSamples: Int = AppDefaults.MAX_VALID_SAMPLES,
    val recentOutcomesWindow: Int = AppDefaults.RECENT_OUTCOMES_WINDOW,
    val poolMax: Int = AppDefaults.POOL_MAX,
    val meteredSlotIntervalMs: Long = AppDefaults.METERED_SLOT_INTERVAL_MS,
    val deepWindowMinutes: Int = AppDefaults.DEEP_WINDOW_MINUTES,
    val deepWindowReserveBytes: Long = AppDefaults.DEEP_WINDOW_RESERVE_BYTES,
    val deepSampleIntervalMs: Long = AppDefaults.DEEP_SAMPLE_INTERVAL_MS,
    val deepSampleBytes: Long = AppDefaults.DEEP_SAMPLE_BYTES,
    val deepSampleTimeoutMs: Long = AppDefaults.DEEP_SAMPLE_TIMEOUT_MS,
    val diagnosticsMaxBytes: Long = AppDefaults.DIAGNOSTICS_MAX_BYTES,
    val diagnosticsSegmentBytes: Long = AppDefaults.DIAGNOSTICS_SEGMENT_BYTES,
    val diagnosticsKeepDays: Int = AppDefaults.DIAGNOSTICS_KEEP_DAYS,
)

data class SwitchDecision(
    val accepted: Boolean,
    val decisionCode: DecisionCode,
    val reason: String,
    val currentConfidence: Double = 0.0,
    val currentEffectiveScore: Double = 0.0,
    val currentReferenceSpeedMbps: Double = 0.0,
    val requiresOrderedFailover: Boolean = false,
)

/**
 * Incremental replacement for the old all-or-nothing `NodeSelector.decideWithStability`.
 * The active node is not download-tested, so its score/eligibility/stability may be stale or
 * unknown. UNKNOWN is never treated as "unhealthy/unstable".
 */
class IncrementalSwitchPolicy(private val policy: SchedulerPolicy = SchedulerPolicy()) {

    fun confidence(ageMs: Long): Double {
        if (ageMs <= 0L) return 1.0
        val full = policy.activeScoreFullConfidenceMs
        val ttl = policy.activeScoreTtlMs
        val maxAge = policy.activeScoreMaxAgeMs
        if (ageMs <= full) return 1.0
        if (ageMs < ttl) {
            val span = (ttl - full).coerceAtLeast(1L).toDouble()
            return 1.0 - 0.30 * (ageMs - full) / span
        }
        if (ageMs < maxAge) {
            val span = (maxAge - ttl).coerceAtLeast(1L).toDouble()
            return 0.70 - 0.20 * (ageMs - ttl) / span
        }
        return 0.50
    }

    fun sourceFactor(source: CurrentScoreSource): Double = when (source) {
        CurrentScoreSource.ACTIVE_HISTORY -> 1.0
        CurrentScoreSource.SEED -> 0.7
        CurrentScoreSource.LEGACY -> 0.8
        CurrentScoreSource.NONE -> 0.0
    }

    fun effectiveScore(lastKnownScore: Double, ageMs: Long, source: CurrentScoreSource): Double =
        if (source == CurrentScoreSource.NONE || lastKnownScore <= 0.0) 0.0
        else lastKnownScore * confidence(ageMs) * sourceFactor(source)

    fun referenceSpeed(lastKnownSpeedMbps: Double, ageMs: Long, source: CurrentScoreSource): Double =
        if (source == CurrentScoreSource.NONE || lastKnownSpeedMbps <= 0.0) 0.0
        else lastKnownSpeedMbps * confidence(ageMs) * sourceFactor(source)

    /**
     * Stage-1 ROUTINE gate: decides whether a routine 256KB sample should trigger a
     * same-slot or next-priority CONFIRM 1MiB sample. Budget insufficiency is reported as
     * REJECT_CONFIRM_DEFERRED_BUDGET without switching.
     */
    fun shouldRequestConfirm(
        routineSpeedMbps: Double,
        routineScore: Double,
        routineEligible: Boolean,
        currentLastScore: Double,
        currentLastSpeedMbps: Double,
        scoreAgeMs: Long,
        source: CurrentScoreSource,
        currentHealthy: Boolean,
        manualLocked: Boolean,
        autoSelect: Boolean,
        canAffordConfirm: Boolean,
    ): ConfirmTriggerDecision {
        if (!routineEligible || routineSpeedMbps < 2.0) {
            return ConfirmTriggerDecision(false, DecisionCode.REJECT_NOT_ELIGIBLE, "routine sample ineligible or below C line")
        }
        if (!autoSelect || manualLocked) {
            return ConfirmTriggerDecision(false, DecisionCode.REJECT_MANUAL_LOCK, "manual selection lock active")
        }
        if (!currentHealthy) {
            return ConfirmTriggerDecision(false, DecisionCode.UNHEALTHY_FAILOVER_REQUIRED, "active unhealthy; use ordered failover")
        }
        if (!canAffordConfirm) {
            return ConfirmTriggerDecision(false, DecisionCode.REJECT_CONFIRM_DEFERRED_BUDGET, "CONFIRM reserve unavailable")
        }
        val hasBaseline = source != CurrentScoreSource.NONE && currentLastScore > 0.0 && currentLastSpeedMbps > 0.0
        if (!hasBaseline) {
            return ConfirmTriggerDecision(true, DecisionCode.CONFIRM_REQUIRED, "NO_CURRENT_BASELINE: routine eligible")
        }
        val effective = effectiveScore(currentLastScore, scoreAgeMs, source)
        val refSpeed = referenceSpeed(currentLastSpeedMbps, scoreAgeMs, source)
        val marginOk = routineScore >= effective + policy.switchMargin
        val ratioOk = routineSpeedMbps >= refSpeed * policy.speedRatioThreshold && routineScore >= effective
        return if (marginOk || ratioOk) {
            ConfirmTriggerDecision(true, DecisionCode.CONFIRM_REQUIRED, if (marginOk) "routine >= effective + margin" else "routine clearly faster")
        } else {
            ConfirmTriggerDecision(false, DecisionCode.REJECT_MARGIN, "routine below confirm trigger threshold")
        }
    }

    fun decide(
        currentLastScore: Double,
        currentLastSpeedMbps: Double,
        scoreAgeMs: Long,
        source: CurrentScoreSource,
        currentHealthy: Boolean,
        currentLastEligible: Boolean,
        currentLastStable: Boolean,
        candidateRoutineScore: Double?,
        candidateRoutineEligible: Boolean,
        candidateConfirmScore: Double?,
        candidateConfirmSpeedMbps: Double?,
        confirmValid: Boolean,
        confirmEligible: Boolean,
        temporalStable: Boolean,
        manualLocked: Boolean,
        autoSelect: Boolean,
        inDwell: Boolean,
        inCooldown: Boolean,
    ): SwitchDecision {
        if (!currentHealthy) {
            return SwitchDecision(
                accepted = false,
                decisionCode = DecisionCode.UNHEALTHY_FAILOVER_REQUIRED,
                reason = "active node unhealthy; ordered-pool emergency failover required",
                requiresOrderedFailover = true,
            )
        }
        if (!autoSelect || manualLocked) {
            return SwitchDecision(
                accepted = false,
                decisionCode = DecisionCode.REJECT_MANUAL_LOCK,
                reason = "manual selection lock active",
            )
        }
        if (!confirmValid || candidateConfirmScore == null || candidateConfirmSpeedMbps == null) {
            return SwitchDecision(
                accepted = false,
                decisionCode = DecisionCode.CONFIRM_REQUIRED,
                reason = "candidate needs CONFIRM 1MiB sample",
            )
        }
        if (inDwell) {
            return SwitchDecision(
                accepted = false,
                decisionCode = DecisionCode.REJECT_DWELL,
                reason = "minimum dwell after successful switch",
            )
        }
        if (inCooldown) {
            return SwitchDecision(
                accepted = false,
                decisionCode = DecisionCode.REJECT_COOLDOWN,
                reason = "switch failure cooldown active",
            )
        }
        if (!confirmEligible) {
            return SwitchDecision(
                accepted = false,
                decisionCode = DecisionCode.REJECT_NOT_ELIGIBLE,
                reason = "candidate CONFIRM sample not eligible",
            )
        }

        val conf = confidence(scoreAgeMs)
        val factor = sourceFactor(source)
        val effective = effectiveScore(currentLastScore, scoreAgeMs, source)
        val referenceSpeed = referenceSpeed(currentLastSpeedMbps, scoreAgeMs, source)
        val hasBaseline = source != CurrentScoreSource.NONE && currentLastScore > 0.0 && currentLastSpeedMbps > 0.0

        if (!hasBaseline) {
            val accepted = candidateConfirmSpeedMbps >= 2.0
            return SwitchDecision(
                accepted = accepted,
                decisionCode = if (accepted) DecisionCode.SWITCH_ACCEPTED else DecisionCode.REJECT_NOT_ELIGIBLE,
                reason = if (accepted) "NO_CURRENT_BASELINE: confirmed eligible candidate" else "candidate below C line (2 Mbps)",
                currentConfidence = conf,
                currentEffectiveScore = 0.0,
                currentReferenceSpeedMbps = 0.0,
            )
        }

        val fresh = scoreAgeMs <= policy.activeScoreTtlMs
        val eligibleEffectiveKnownFalse = fresh && !currentLastEligible
        val clearlyFaster = candidateConfirmSpeedMbps >= referenceSpeed * policy.speedRatioThreshold
        if (eligibleEffectiveKnownFalse) {
            val accepted = temporalStable || clearlyFaster
            return SwitchDecision(
                accepted = accepted,
                decisionCode = if (accepted) DecisionCode.SWITCH_ACCEPTED else DecisionCode.REJECT_NOT_STABLE,
                reason = if (accepted) "active node known ineligible; confirmed candidate accepted" else "active known ineligible but candidate lacks stable/faster proof",
                currentConfidence = conf,
                currentEffectiveScore = effective,
                currentReferenceSpeedMbps = referenceSpeed,
            )
        }

        val marginThreshold = effective + policy.switchMargin
        if (candidateConfirmScore < marginThreshold) {
            return SwitchDecision(
                accepted = false,
                decisionCode = DecisionCode.REJECT_MARGIN,
                reason = "confirmScore ${fmt(candidateConfirmScore)} < effective ${fmt(effective)} + margin ${fmt(policy.switchMargin)} = ${fmt(marginThreshold)}",
                currentConfidence = conf,
                currentEffectiveScore = effective,
                currentReferenceSpeedMbps = referenceSpeed,
            )
        }
        if (!temporalStable && !clearlyFaster) {
            return SwitchDecision(
                accepted = false,
                decisionCode = DecisionCode.REJECT_NOT_STABLE,
                reason = "candidate needs temporalStable or speed >= ${fmt(policy.speedRatioThreshold)}x reference",
                currentConfidence = conf,
                currentEffectiveScore = effective,
                currentReferenceSpeedMbps = referenceSpeed,
            )
        }
        // Keep currentLastStable referenced so callers cannot mistakenly use stale stability as a reason
        // to bypass hysteresis; it is deliberately not required to be true here.
        @Suppress("UNUSED_VARIABLE")
        val ignoredStaleStable = currentLastStable
        return SwitchDecision(
            accepted = true,
            decisionCode = DecisionCode.SWITCH_ACCEPTED,
            reason = "confirmed candidate accepted (margin + ${if (temporalStable) "temporalStable" else "clearlyFaster"})",
            currentConfidence = conf,
            currentEffectiveScore = effective,
            currentReferenceSpeedMbps = referenceSpeed,
        )
    }

    private fun fmt(value: Double): String = String.format(java.util.Locale.US, "%.2f", value)
}
