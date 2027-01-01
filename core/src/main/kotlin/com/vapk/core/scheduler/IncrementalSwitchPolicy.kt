package com.vapk.core.scheduler

import com.vapk.core.config.AppDefaults

/**
 * Policy precision for incremental node scheduling. Values mirror
 * docs/NODE_SCHEDULING_DESIGN.md and are shared by Android and Windows.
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
    val speedRatioStrong: Double = AppDefaults.SPEED_RATIO_STRONG,
    val poolReplaceRatio: Double = AppDefaults.POOL_REPLACE_RATIO,
    val poolReplaceRatioSingleSample: Double = AppDefaults.POOL_REPLACE_RATIO_SINGLE_SAMPLE,
    val qualityMaxLatencyMs: Long = AppDefaults.QUALITY_MAX_LATENCY_MS,
    val degradedMaxLatencyMs: Long = AppDefaults.DEGRADED_MAX_LATENCY_MS,
    val qualityPoolMinSuccessRate: Double = AppDefaults.QUALITY_POOL_MIN_SUCCESS_RATE,
    val qualitySwitchMinSuccessRate: Double = AppDefaults.QUALITY_SWITCH_MIN_SUCCESS_RATE,
    val bootstrapEarlyStopSpeedMbps: Double = AppDefaults.BOOTSTRAP_EARLY_STOP_SPEED_MBPS,
    val bootstrapAllSlowMaxNodes: Int = AppDefaults.BOOTSTRAP_ALL_SLOW_MAX_NODES,
    val bootstrapAllSlowBudgetMs: Long = AppDefaults.BOOTSTRAP_ALL_SLOW_BUDGET_MS,
    val activeRefMaxAgeMs: Long = AppDefaults.ACTIVE_REF_MAX_AGE_MS,
    val activeRefUnknownAfterMs: Long = AppDefaults.ACTIVE_REF_UNKNOWN_AFTER_MS,
    val activeCalibrationSampleBytes: Long = AppDefaults.ACTIVE_CALIBRATION_SAMPLE_BYTES,
    val activeCalibrationRetryBackoffMs: Long = AppDefaults.ACTIVE_CALIBRATION_RETRY_BACKOFF_MS,
    val activeCalibrationTriggerMinAgeMs: Long = AppDefaults.ACTIVE_CALIBRATION_TRIGGER_MIN_AGE_MS,
    val activeCalibrationRejectStreak: Int = AppDefaults.ACTIVE_CALIBRATION_REJECT_STREAK,
    val activeCalibrationCohesionRatio: Double = AppDefaults.ACTIVE_CALIBRATION_COHESION_RATIO,
    val activeCalibrationSevereDropRatio: Double = AppDefaults.ACTIVE_CALIBRATION_SEVERE_DROP_RATIO,
    val activeSevereTriggerSuppressMs: Long = AppDefaults.ACTIVE_SEVERE_TRIGGER_SUPPRESS_MS,
    val activeRefRecheckTtlMs: Long = AppDefaults.ACTIVE_REF_RECHECK_TTL_MS,
    val activeRefMinConfidenceForCompare: Double = AppDefaults.ACTIVE_REF_MIN_CONFIDENCE_FOR_COMPARE,
    val confirmFailureCooldownMs: Long = AppDefaults.CONFIRM_FAILURE_COOLDOWN_MS,
    val confirmMaxAttemptsPerTtl: Int = AppDefaults.CONFIRM_MAX_ATTEMPTS_PER_TTL,
    val relativeTop8Enabled: Boolean = AppDefaults.RELATIVE_TOP8_ENABLED,
    val activeAutoCalibrationEnabled: Boolean = AppDefaults.ACTIVE_AUTO_CALIBRATION_ENABLED,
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
    val historicalCandidatesMax: Int = AppDefaults.HISTORICAL_CANDIDATES_MAX,
    val meteredSlotIntervalMs: Long = AppDefaults.METERED_SLOT_INTERVAL_MS,
    val deepWindowMinutes: Int = AppDefaults.DEEP_WINDOW_MINUTES,
    val deepWindowReserveBytes: Long = AppDefaults.DEEP_WINDOW_RESERVE_BYTES,
    val deepSampleIntervalMs: Long = AppDefaults.DEEP_SAMPLE_INTERVAL_MS,
    val deepSampleBytes: Long = AppDefaults.DEEP_SAMPLE_BYTES,
    val deepSampleTimeoutMs: Long = AppDefaults.DEEP_SAMPLE_TIMEOUT_MS,
    val diagnosticsMaxBytes: Long = AppDefaults.DIAGNOSTICS_MAX_BYTES,
    val diagnosticsSegmentBytes: Long = AppDefaults.DIAGNOSTICS_SEGMENT_BYTES,
    val diagnosticsKeepDays: Int = AppDefaults.DIAGNOSTICS_KEEP_DAYS,
    val bootstrapSampleTimeoutMs: Long = AppDefaults.BOOTSTRAP_SAMPLE_TIMEOUT_MS,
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

enum class ActiveRefStatus {
    FRESH,
    STALE,
    UNKNOWN,
}

/**
 * Incremental replacement for the old all-or-nothing `NodeSelector.decideWithStability`.
 * The active node is not download-tested, so its score/eligibility/stability may be stale or
 * unknown. UNKNOWN is never treated as "unhealthy/unstable".
 */
class IncrementalSwitchPolicy(private val policy: SchedulerPolicy = SchedulerPolicy()) {

    fun activeRefStatus(
        speedMbps: Double?,
        measuredAtMs: Long,
        source: ActiveRefSource,
        nowMs: Long,
    ): ActiveRefStatus {
        if (speedMbps == null || speedMbps <= 0.0 || measuredAtMs <= 0L || source == ActiveRefSource.UNKNOWN) {
            return ActiveRefStatus.UNKNOWN
        }
        val age = (nowMs - measuredAtMs).coerceAtLeast(0L)
        if (age >= policy.activeRefUnknownAfterMs) return ActiveRefStatus.UNKNOWN
        if (source == ActiveRefSource.LEGACY_STALE) return ActiveRefStatus.STALE
        if (age >= policy.activeRefMaxAgeMs) return ActiveRefStatus.STALE
        return ActiveRefStatus.FRESH
    }

    fun shouldRequestConfirmRelative(
        routineSpeedMbps: Double,
        routineQualityUsable: Boolean,
        routineDegradedUsable: Boolean,
        degradedMode: Boolean,
        activeRefSpeedMbps: Double?,
        activeRefMeasuredAtMs: Long,
        activeRefSource: ActiveRefSource,
        nowMs: Long,
        currentHealthy: Boolean,
        manualLocked: Boolean,
        autoSelect: Boolean,
        canAffordConfirm: Boolean,
        confirmAttempts: Int = 0,
        confirmAttemptsFirstAtMs: Long = 0L,
    ): ConfirmTriggerDecision {
        val candidateUsable = routineQualityUsable || (degradedMode && routineDegradedUsable)
        if (!candidateUsable || routineSpeedMbps <= 0.0) {
            return ConfirmTriggerDecision(false, DecisionCode.REJECT_NOT_ELIGIBLE, "routine sample not valid/quality usable")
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
        val attemptsWindowActive = confirmAttemptsFirstAtMs <= 0L ||
            nowMs - confirmAttemptsFirstAtMs < policy.nodeSampleTtlMs
        if (confirmAttempts >= policy.confirmMaxAttemptsPerTtl && attemptsWindowActive) {
            return ConfirmTriggerDecision(
                false,
                DecisionCode.REJECT_CONFIRM_COOLDOWN,
                "CONFIRM attempt limit reached within sample TTL",
            )
        }
        return when (activeRefStatus(activeRefSpeedMbps, activeRefMeasuredAtMs, activeRefSource, nowMs)) {
            ActiveRefStatus.UNKNOWN ->
                ConfirmTriggerDecision(true, DecisionCode.CONFIRM_REQUIRED, "active reference unknown; quality candidate needs CONFIRM")
            ActiveRefStatus.STALE ->
                ConfirmTriggerDecision(false, DecisionCode.REJECT_ACTIVE_REF_STALE, "ACTIVE_REF_STALE: defer to active calibration/recheck")
            ActiveRefStatus.FRESH -> {
                val ref = activeRefSpeedMbps ?: 0.0
                if (routineSpeedMbps >= ref * policy.speedRatioThreshold) {
                    ConfirmTriggerDecision(true, DecisionCode.CONFIRM_REQUIRED, "routine clearly faster than fresh active reference")
                } else {
                    ConfirmTriggerDecision(
                        false,
                        DecisionCode.REJECT_MARGIN,
                        "routine ${fmt(routineSpeedMbps)} < activeRef ${fmt(ref)} * ${fmt(policy.speedRatioThreshold)}",
                    )
                }
            }
        }
    }

    fun decideRelative(
        currentHealthy: Boolean,
        autoSelect: Boolean,
        manualLocked: Boolean,
        inDwell: Boolean,
        inCooldown: Boolean,
        confirmValid: Boolean,
        confirmSpeedMbps: Double?,
        confirmQualityOk: Boolean,
        temporalStable: Boolean,
        activeRefSpeedMbps: Double?,
        activeRefMeasuredAtMs: Long,
        activeRefSource: ActiveRefSource,
        nowMs: Long,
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
            return SwitchDecision(false, DecisionCode.REJECT_MANUAL_LOCK, "manual selection lock active")
        }
        if (!confirmValid || confirmSpeedMbps == null) {
            return SwitchDecision(false, DecisionCode.CONFIRM_REQUIRED, "candidate needs CONFIRM 1MiB sample")
        }
        if (inDwell) {
            return SwitchDecision(false, DecisionCode.REJECT_DWELL, "minimum dwell after successful switch")
        }
        if (inCooldown) {
            return SwitchDecision(false, DecisionCode.REJECT_COOLDOWN, "switch failure cooldown active")
        }
        if (!confirmQualityOk) {
            return SwitchDecision(false, DecisionCode.REJECT_NOT_ELIGIBLE, "candidate CONFIRM quality gate failed")
        }
        val status = activeRefStatus(activeRefSpeedMbps, activeRefMeasuredAtMs, activeRefSource, nowMs)
        val ref = activeRefSpeedMbps ?: 0.0
        val conf = if (status == ActiveRefStatus.FRESH) 1.0 else 0.0
        return when (status) {
            ActiveRefStatus.STALE -> SwitchDecision(
                accepted = false,
                decisionCode = DecisionCode.REJECT_ACTIVE_REF_STALE,
                reason = "ACTIVE_REF_STALE: active reference age ${nowMs - activeRefMeasuredAtMs}ms; defer to calibration/recheck",
                currentConfidence = conf,
                currentEffectiveScore = 0.0,
                currentReferenceSpeedMbps = ref,
            )
            ActiveRefStatus.UNKNOWN -> {
                if (!temporalStable) {
                    SwitchDecision(
                        accepted = false,
                        decisionCode = DecisionCode.REJECT_NOT_STABLE,
                        reason = "active reference unknown; candidate requires temporalStable",
                        currentConfidence = 0.0,
                        currentEffectiveScore = 0.0,
                        currentReferenceSpeedMbps = 0.0,
                    )
                } else {
                    SwitchDecision(
                        accepted = true,
                        decisionCode = DecisionCode.SWITCH_ACCEPTED,
                        reason = "active reference unknown; CONFIRM+quality+temporalStable accepted",
                        currentConfidence = 0.0,
                        currentEffectiveScore = 0.0,
                        currentReferenceSpeedMbps = 0.0,
                    )
                }
            }
            ActiveRefStatus.FRESH -> {
                val marginOk = confirmSpeedMbps >= ref * policy.speedRatioThreshold
                if (!marginOk) {
                    SwitchDecision(
                        accepted = false,
                        decisionCode = DecisionCode.REJECT_MARGIN,
                        reason = "confirm ${fmt(confirmSpeedMbps)} < activeRef ${fmt(ref)} * ${fmt(policy.speedRatioThreshold)}",
                        currentConfidence = conf,
                        currentEffectiveScore = 0.0,
                        currentReferenceSpeedMbps = ref,
                    )
                } else {
                    val strong = confirmSpeedMbps >= ref * policy.speedRatioStrong
                    if (!temporalStable && !strong) {
                        SwitchDecision(
                            accepted = false,
                            decisionCode = DecisionCode.REJECT_NOT_STABLE,
                            reason = "candidate needs temporalStable or confirm >= ${fmt(policy.speedRatioStrong)}x activeRef",
                            currentConfidence = conf,
                            currentEffectiveScore = 0.0,
                            currentReferenceSpeedMbps = ref,
                        )
                    } else {
                        SwitchDecision(
                            accepted = true,
                            decisionCode = DecisionCode.SWITCH_ACCEPTED,
                            reason = "confirmed candidate >= ${fmt(policy.speedRatioThreshold)}x activeRef (${if (temporalStable) "temporalStable" else "strong ratio"})",
                            currentConfidence = conf,
                            currentEffectiveScore = 0.0,
                            currentReferenceSpeedMbps = ref,
                        )
                    }
                }
            }
        }
    }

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
     * Effective current-node speed baseline. When a node has a measured speed but a zero score
     * (common in low-baseline networks where the absolute 2 Mbps C line scores 0), keep using its
     * measured speed as the baseline instead of treating the current node as unknown.
     */
    private fun currentSpeedReference(
        lastKnownSpeedMbps: Double,
        ageMs: Long,
        source: CurrentScoreSource,
    ): Double {
        if (lastKnownSpeedMbps <= 0.0) return 0.0
        // Preserve decaying age semantics even for zero-score/legacy speed baselines.
        if (source == CurrentScoreSource.NONE) return lastKnownSpeedMbps * confidence(ageMs)
        return referenceSpeed(lastKnownSpeedMbps, ageMs, source)
    }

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
        lowBaselineEnvironment: Boolean = false,
        candidateQualityUsable: Boolean = true,
    ): ConfirmTriggerDecision {
        val currentSpeedRef = currentSpeedReference(currentLastSpeedMbps, scoreAgeMs, source)
        val lowSpeedContext = lowBaselineEnvironment
        val minSpeed = if (lowSpeedContext) policy.bootstrapMinSpeedMbps else 2.0
        val eligible = if (lowSpeedContext) {
            (candidateQualityUsable || routineEligible) && routineSpeedMbps >= minSpeed
        } else {
            routineEligible && routineSpeedMbps >= minSpeed
        }
        if (!eligible) {
            return ConfirmTriggerDecision(false, DecisionCode.REJECT_NOT_ELIGIBLE, "routine sample ineligible or below speed floor")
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
        val hasScoreBaseline = source != CurrentScoreSource.NONE && currentLastScore > 0.0 && currentLastSpeedMbps > 0.0
        if (lowSpeedContext) {
            if (currentSpeedRef <= 0.0) {
                return ConfirmTriggerDecision(true, DecisionCode.CONFIRM_REQUIRED, "NO_CURRENT_BASELINE: low-baseline routine usable")
            }
            val ratioOk = routineSpeedMbps >= currentSpeedRef * policy.speedRatioThreshold
            return if (ratioOk) {
                ConfirmTriggerDecision(true, DecisionCode.CONFIRM_REQUIRED, "low-speed context: routine clearly faster")
            } else {
                ConfirmTriggerDecision(false, DecisionCode.REJECT_MARGIN, "low-speed context: routine below relative threshold")
            }
        }
        if (!hasScoreBaseline && currentSpeedRef <= 0.0) {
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
        lowBaselineEnvironment: Boolean = false,
        candidateQualityUsable: Boolean = true,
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
        val confirmedSpeed = candidateConfirmSpeedMbps
        val lowSpeedContext = lowBaselineEnvironment
        val speedRef = if (lowSpeedContext) {
            currentSpeedReference(currentLastSpeedMbps, scoreAgeMs, source)
        } else {
            0.0
        }
        val speedEligible = if (lowSpeedContext) {
            // Low-baseline relative mode never bypasses quality: the engine supplies quality
            // evidence for both eligible fast candidates and provisional slow candidates.
            candidateQualityUsable && confirmedSpeed >= policy.bootstrapMinSpeedMbps
        } else {
            confirmEligible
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
        if (!speedEligible) {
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
        val hasScoreBaseline = source != CurrentScoreSource.NONE && currentLastScore > 0.0 && currentLastSpeedMbps > 0.0

        if (lowSpeedContext) {
            if (speedRef <= 0.0) {
                val accepted = candidateQualityUsable &&
                    confirmedSpeed >= policy.bootstrapMinSpeedMbps
                return SwitchDecision(
                    accepted = accepted,
                    decisionCode = if (accepted) DecisionCode.SWITCH_ACCEPTED else DecisionCode.REJECT_NOT_ELIGIBLE,
                    reason = if (accepted) {
                        "NO_CURRENT_BASELINE: low-baseline usable candidate"
                    } else {
                        "low-baseline candidate lacks usable quality"
                    },
                    currentConfidence = conf,
                    currentEffectiveScore = effective,
                    currentReferenceSpeedMbps = 0.0,
                )
            }
            val clearlyFaster = confirmedSpeed >= speedRef * policy.speedRatioThreshold
            return SwitchDecision(
                accepted = clearlyFaster,
                decisionCode = if (clearlyFaster) DecisionCode.SWITCH_ACCEPTED else DecisionCode.REJECT_MARGIN,
                reason = if (clearlyFaster) {
                    "low-speed context: confirmed candidate >= ${fmt(policy.speedRatioThreshold)}x reference"
                } else {
                    "low-speed context: confirmed ${fmt(confirmedSpeed)} < ${fmt(speedRef * policy.speedRatioThreshold)}"
                },
                currentConfidence = conf,
                currentEffectiveScore = effective,
                currentReferenceSpeedMbps = speedRef,
            )
        }

        if (!hasScoreBaseline) {
            val accepted = confirmedSpeed >= 2.0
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
        val clearlyFaster = confirmedSpeed >= referenceSpeed * policy.speedRatioThreshold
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
