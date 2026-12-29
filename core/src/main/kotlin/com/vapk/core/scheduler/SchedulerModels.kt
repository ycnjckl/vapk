package com.vapk.core.scheduler

import com.vapk.core.model.ProxyNode

enum class SchedulerState {
    NO_SUBSCRIPTION,
    IDLE,
    PAUSED,
    FETCHING,
    SCREENING,
    BOOTSTRAP,
    BOOTSTRAP_FAILED,
    WARMUP,
    PROBING,
    IDLE_NO_CANDIDATES,
}

enum class HoldReason {
    NO_NETWORK,
    UNVALIDATED,
    AUTH_REQUIRED,
    OTHER_VPN,
    QUOTA_EXHAUSTED,
    METERED_LIMIT,
    ROAMING_LIMIT,
    DOZE,
    USER_PAUSED,
}

enum class SampleKind {
    LATENCY_SCREEN,
    LATENCY_SLOT,
    ROUTINE,
    CONFIRM,
    ACTIVE_CALIBRATION,
    DEEP_DIAGNOSTIC,
}

enum class SampleOutcome {
    COMMITTED,
    DISCARDED_ABORTED,
    DISCARDED_STALE,
}

enum class NodeSource {
    FRESH,
    SCREENED_PENDING,
    HISTORICAL,
    SEED,
    LEGACY,
    CATALOG,
    ACTIVE,
}

enum class SampleEnvironment {
    OK,
    DEGRADED,
    UNKNOWN,
}

enum class ErrorClass {
    NONE,
    INVALID_URL,
    DNS_FAIL,
    SOCKS_CONNECT_FAIL,
    TLS_FAIL,
    PROXY_HTTP_STATUS,
    TIMEOUT_LATENCY,
    TIMEOUT_TRANSFER,
    TRUNCATED_BODY,
    CONNECTION_RESET,
    CANCELLED,
    PROBE_CORE_START_FAIL,
    OTHER,
}

enum class AttemptOutcome {
    COMMITTED,
    FAILED,
    DEGRADED,
}

enum class CurrentScoreSource {
    ACTIVE_HISTORY,
    SEED,
    LEGACY,
    NONE,
}

enum class ActiveRefSource {
    CALIBRATION,
    ROUTINE,
    CONFIRM,
    LEGACY_STALE,
    UNKNOWN,
}

object RetestReason {
    const val CONFIRM_FAILED = "confirm_failed"
    const val DWELL = "dwell"
    const val SWITCH_COOLDOWN = "switch_cooldown"
    const val RELATIVE_RECHECK = "relative_recheck"
    const val BOOTSTRAP = "bootstrap"
}

enum class DecisionCode {
    SWITCH_ACCEPTED,
    REJECT_NOT_ELIGIBLE,
    REJECT_MARGIN,
    REJECT_NOT_STABLE,
    REJECT_COOLDOWN,
    REJECT_DWELL,
    REJECT_MANUAL_LOCK,
    REJECT_CONFIRM_DEFERRED_BUDGET,
    CONFIRM_REQUIRED,
    UNHEALTHY_FAILOVER_REQUIRED,
    FAILOVER_ACCEPTED,
    FAILOVER_NO_CONFIRM,
    ROLLBACK,
    REJECT_ACTIVE_REF_STALE,
    REJECT_CONFIRM_COOLDOWN,
}

enum class SlotRole {
    NEW,
    RETEST,
    QUARANTINE_RETRY,
}

data class NodeSample(
    val sampleId: String,
    val slotId: String,
    val subscriptionId: String,
    val profileId: String,
    val nodeKey: String,
    val generation: Long,
    val slotToken: Long,
    val configVersion: Int,
    val testKind: SampleKind,
    val sampleBytes: Long,
    val latencyMs: Long,
    val status: Int,
    val bytesRead: Long,
    val speedMbps: Double,
    val downloadDurationMs: Long,
    val bodyDurationMs: Long = 0L,
    val responseDurationMs: Long = 0L,
    val totalMs: Long = 0L,
    val environment: SampleEnvironment = SampleEnvironment.OK,
    val outcome: SampleOutcome = SampleOutcome.COMMITTED,
    val errorClass: ErrorClass = ErrorClass.NONE,
    val timestampMs: Long,
    val retries: Int = 0,
    val probeCoreStartMs: Long = 0L,
    val complete: Boolean = true,
    val expectedBytes: Long = sampleBytes,
    val truncatedByServer: Boolean = false,
    val truncatedByLimit: Boolean = false,
) {
    val speedSampleValid: Boolean
        get() = outcome == SampleOutcome.COMMITTED &&
            environment == SampleEnvironment.OK &&
            (testKind == SampleKind.ROUTINE || testKind == SampleKind.CONFIRM) &&
            status in 200..299 &&
            bytesRead > 0L &&
            speedMbps > 0.0 &&
            complete

    val downloadSuccess: Boolean
        get() = outcome == SampleOutcome.COMMITTED &&
            environment == SampleEnvironment.OK &&
            status in 200..299 &&
            bytesRead > 0L &&
            complete &&
            !truncatedByServer

    /**
     * Valid sample definition used by the relative scheduling path: complete download success
     * with a real body (truncatedByLimit is allowed; latency is evaluated separately by quality).
     */
    val validSample: Boolean
        get() = downloadSuccess && (testKind == SampleKind.ROUTINE || testKind == SampleKind.CONFIRM)
}

data class NodeCandidateState(
    val node: ProxyNode,
    val nodeKey: String = node.uniqueKey(),
    /** Metadata origin; replaced by ACTIVE once a committed valid sample exists in this profile. */
    var source: NodeSource = NodeSource.FRESH,
    var provisional: Boolean = false,
    var validSamples: MutableList<NodeSample> = ArrayList(),
    var recentOutcomes: MutableList<AttemptOutcome> = ArrayList(),
    var routineMedianSpeedMbps: Double = 0.0,
    var routineMedianLatencyMs: Long = -1L,
    var routineScore: Double = 0.0,
    var routineEligible: Boolean = false,
    var confirmSpeedMbps: Double? = null,
    var confirmScore: Double? = null,
    var confirmEligible: Boolean = false,
    /** Latest decision sample score/speed kept as a matched pair. */
    var lastScore: Double = 0.0,
    var lastDecisionSpeedMbps: Double = 0.0,
    var lastDecisionScore: Double = 0.0,
    var lastDecisionAtMs: Long = 0L,
    var lastDecisionKind: SampleKind? = null,
    var lastLabel: String = "",
    var lastEligible: Boolean = false,
    var lastStable: Boolean = false,
    var lastTestedAtMs: Long = 0L,
    var lastTestedElapsedMs: Long = 0L,
    var lowStreak: Int = 0,
    var failStreak: Int = 0,
    var lowStreakSlots: MutableList<String> = ArrayList(),
    var failStreakSlots: MutableList<String> = ArrayList(),
    var quarantineUntilMs: Long = 0L,
    var quarantineCount: Int = 0,
    var screenedLatencyMs: Long? = null,
    var lastScreenedAtMs: Long = 0L,
    var admittedInCycle: Boolean = false,
    var lastSwitchFailureAtMs: Long = 0L,
    var switchFailureCount: Int = 0,
    var switchCooldownUntilMs: Long = 0L,
    var lastSwitchSuccessAtMs: Long = 0L,
    var retestAfterMs: Long = 0L,
    /** Transient diagnostics for the most recent quarantine transition (not persisted). */
    var lastQuarantineReason: String = "",
    var lastQuarantineLowStreak: Int = 0,
    var lastQuarantineFailStreak: Int = 0,
    // Relative Top 8 additive fields (schema v2).
    var rankingSpeedMbps: Double = 0.0,
    var rankingSampleCount: Int = 0,
    var qualityUsable: Boolean = false,
    var degradedUsable: Boolean = false,
    var confirmAttempts: Int = 0,
    var confirmAttemptsFirstAtMs: Long = 0L,
    var retestReason: String = "",
    var lastDecisionCode: String = "",
    var lastConfirmDecisionAtMs: Long = 0L,
    var lastConfirmTriggerCode: String = "",
    var lastConfirmTriggerAtMs: Long = 0L,
    var recheckPriority: Boolean = false,
    /** Transient diagnostics: latest relative pool replacement decision for this candidate. */
    var lastPoolReplaceDecision: String = "",
) {
    val lowSuspect: Boolean
        get() = lowStreak > 0 && quarantineUntilMs <= lastTestedAtMs

    val successRateRecent: Double
        get() {
            val attempts = recentOutcomes.filter { it != AttemptOutcome.DEGRADED }
            return if (attempts.isEmpty()) 0.0 else attempts.count { it == AttemptOutcome.COMMITTED }.toDouble() / attempts.size
        }

    fun isQuarantined(nowMs: Long): Boolean = quarantineUntilMs > nowMs

    /** A quarantine that expired and is now due for a low-priority retest. */
    fun quarantineRetestDue(nowMs: Long): Boolean =
        quarantineUntilMs in 1L..nowMs && (lastTestedAtMs == 0L || lastTestedAtMs < quarantineUntilMs)
}

data class InFlightSlot(
    val slotId: String,
    val nodeKey: String,
    val token: Long,
    val kind: SampleKind,
    val role: SlotRole,
    val startedAtMs: Long,
    val generation: Long,
    val slotIntervalMs: Long,
    val isNewQueue: Boolean,
    val routineCommitted: Boolean = false,
    val routineAwaitingConfirm: Boolean = false,
)

data class DailyBudgetState(
    var dayKey: String = "",
    var dayStartWallMs: Long = 0L,
    var dayStartElapsedMs: Long = 0L,
    var usedBytes: Long = 0L,
    var bootId: String = "",
)

data class ConfirmTriggerDecision(
    val requestConfirm: Boolean,
    val decisionCode: DecisionCode,
    val reason: String,
)

data class PendingRelativeRecheck(
    val nodeKey: String,
    val routineSampleAtMs: Long,
    val speedMbps: Double,
    val latencyMs: Long,
    val reason: String,
    val queuedAtMs: Long,
    val expiresAtMs: Long,
)

data class SchedulerSnapshot(
    val subscriptionId: String,
    val profileId: String,
    val schemaVersion: Int = 2,
    var coordinatorEpoch: Long = 0L,
    var subscriptionEpoch: Long = 0L,
    var profileGeneration: Long = 1L,
    var configVersion: Int = 1,
    var configFingerprint: String = "",
    var ownerBootId: String = "",
    var ownerSessionId: String = "",
    var selectionVersion: Long = 0L,
    var fetchGeneration: Long = 0L,
    var state: SchedulerState = SchedulerState.IDLE,
    var holdReason: HoldReason? = null,
    var activeNodeKey: String? = null,
    var manualNodeKey: String? = null,
    var autoSelectedNodeKey: String? = null,
    var lastGoodNodeKey: String? = null,
    var candidates: MutableMap<String, NodeCandidateState> = LinkedHashMap(),
    /** Screened untested node keys, including admitted newQueue keys; oldest/fair first. */
    var screenedPending: MutableList<String> = ArrayList(),
    /** Logical subset of screenedPending admitted for the current round (newQueue). */
    var admittedKeys: MutableList<String> = ArrayList(),
    var lastFetchStartedAtMs: Long = 0L,
    var fetchFailureCount: Int = 0,
    var fetchBackoffUntilMs: Long = 0L,
    var lastSlotStartedAtMs: Long = 0L,
    var nextSlotDueAtMs: Long = 0L,
    var slotCounter: Long = 0L,
    var warmupSlotsRemaining: Int = 0,
    var inFlight: InFlightSlot? = null,
    var budget: DailyBudgetState = DailyBudgetState(),
    var lastUpdatedAtMs: Long = 0L,
    var latestFetchedKeys: MutableList<String> = ArrayList(),
    var activeRefSpeedMbps: Double? = null,
    var activeRefMeasuredAtMs: Long = 0L,
    var activeRefSource: ActiveRefSource = ActiveRefSource.UNKNOWN,
    var preCalibrationRefSpeedMbps: Double? = null,
    var activeSevereTriggerSuppressedUntilMs: Long = 0L,
    var activeCalibrationBackoffUntilMs: Long = 0L,
    var pendingRelativeRecheck: MutableList<PendingRelativeRecheck> = ArrayList(),
    var lastDegradedMode: Boolean = false,
    var degradedModeKnown: Boolean = false,
) {
    companion object {
        fun create(subscriptionId: String, profileId: String, nowMs: Long = 0L): SchedulerSnapshot =
            SchedulerSnapshot(
                subscriptionId = subscriptionId,
                profileId = profileId,
                lastUpdatedAtMs = nowMs,
            )
    }
}

data class OutOfScopePruneResult(
    val droppedPending: Int = 0,
    val droppedAdmitted: Int = 0,
)

data class ScreeningResult(
    /** All nodes that passed relative-latency filtering (may include overflow). */
    val keptKeys: List<String>,
    /** Subset actually inserted into screenedPending. */
    val admittedKeys: List<String>,
    val keptLatencyMs: Map<String, Long>,
    val timedOutKeys: List<String>,
    val rejectedByLatencyKeys: List<String>,
    val overflowKeys: List<String>,
    val medianLatencyMs: Long?,
    /** Existing pending keys replaced when fresh subscription nodes are prioritized. */
    val evictedKeys: List<String> = emptyList(),
    /** Size of the CandidateScope applied to this screening (0 when unscoped). */
    val candidateScopeSize: Int = 0,
    /** screenedPending entries inside CandidateScope after screening. */
    val inScopePending: Int = 0,
    /** admittedKeys entries inside CandidateScope after screening. */
    val inScopeAdmitted: Int = 0,
    /** True when every admitted key lies inside CandidateScope (or no scope was supplied). */
    val admittedInScope: Boolean = true,
    /** Out-of-scope pending entries removed on entry to this screening. */
    val droppedOutOfScopePending: Int = 0,
    /** Out-of-scope admitted entries removed on entry to this screening. */
    val droppedOutOfScopeAdmitted: Int = 0,
)

data class SlotPlan(
    val slotId: String,
    val nodeKey: String,
    val nodeName: String,
    val role: SlotRole,
    val kind: SampleKind,
    val token: Long,
    val startedAtMs: Long,
    val slotIntervalMs: Long,
)

data class SampleCommitResult(
    val committed: Boolean,
    val updated: Boolean,
    val degraded: Boolean = false,
    val discarded: Boolean = false,
    val decision: SwitchDecision? = null,
    val confirmTrigger: ConfirmTriggerDecision? = null,
    val awaitingConfirm: Boolean = false,
    val nextSlotDueAtMs: Long = 0L,
    val reason: String = "",
)
