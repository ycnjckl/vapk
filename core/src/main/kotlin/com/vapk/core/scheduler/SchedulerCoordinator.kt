package com.vapk.core.scheduler

import com.vapk.core.model.CandidatePool
import com.vapk.core.model.ProxyNode
import com.vapk.core.profile.NetworkProfile
import com.vapk.core.profile.ProfileResolution
import com.vapk.core.model.NodeScoreRecord
import com.vapk.core.probe.CancellationSignal
import com.vapk.core.probe.ProbeResult
import com.vapk.core.refresh.ProbeSessionFactory
import com.vapk.core.refresh.RefreshPreferences
import com.vapk.core.refresh.RefreshRuntime
import com.vapk.core.refresh.RefreshStore
import com.vapk.core.subscription.NodeCatalog
import com.vapk.core.subscription.SubscriptionRefreshService
import java.io.File
import java.util.concurrent.Callable
import java.util.concurrent.ExecutorCompletionService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Platform file storage for per-(subscription, profile) scheduler snapshots. */
interface SchedulerStateStore {
    fun loadSchedulerSnapshot(subscriptionId: String, profileId: String): SchedulerSnapshot?
    fun saveSchedulerSnapshot(snapshot: SchedulerSnapshot)
    fun deleteSchedulerSnapshot(subscriptionId: String, profileId: String)

    /** Deletion tombstone: late writes for a deleted subscription must never recreate data. */
    fun isSubscriptionTombstoned(subscriptionId: String): Boolean = false
    fun tombstoneSubscription(subscriptionId: String) {}
    fun clearSubscriptionTombstone(subscriptionId: String) {}

    /** In-memory/test stores return 0; file store persists source generations across processes. */
    fun subscriptionEpoch(subscriptionId: String): Long = 0L
    fun bumpSubscriptionEpoch(subscriptionId: String): Long = 0L
}

/**
 * Simple atomic JSON file store shared by Android and Windows. Each profile has a single
 * `scheduler_<profileId>.json` snapshot written via temp file + rename.
 */
class FileSchedulerStateStore(
    private val profilesDir: (subscriptionId: String) -> File,
    private val tombstoneDir: (() -> File)? = null,
) : SchedulerStateStore {
    override fun loadSchedulerSnapshot(subscriptionId: String, profileId: String): SchedulerSnapshot? {
        if (isSubscriptionTombstoned(subscriptionId)) return null
        val file = snapshotFile(subscriptionId, profileId)
        if (!file.isFile) return null
        return runCatching { SchedulerSnapshotCodec.decode(file.readText()) }.getOrNull()
    }

    override fun saveSchedulerSnapshot(snapshot: SchedulerSnapshot) {
        synchronized(EPOCH_LOCK) {
            // Tombstone check and write share one lock so a concurrent delete cannot race mkdirs.
            if (isSubscriptionTombstoned(snapshot.subscriptionId)) return
            val file = snapshotFile(snapshot.subscriptionId, snapshot.profileId)
            file.parentFile?.mkdirs()
            val tmp = File(file.parentFile, file.name + ".tmp")
            tmp.writeText(SchedulerSnapshotCodec.encode(snapshot))
            try {
                java.nio.file.Files.move(
                    tmp.toPath(),
                    file.toPath(),
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                    java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                )
            } catch (_: Throwable) {
                runCatching {
                    java.nio.file.Files.move(
                        tmp.toPath(),
                        file.toPath(),
                        java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                    )
                }.onFailure {
                    tmp.copyTo(file, overwrite = true)
                    tmp.delete()
                }
            }
        }
    }

    override fun deleteSchedulerSnapshot(subscriptionId: String, profileId: String) {
        runCatching { snapshotFile(subscriptionId, profileId).delete() }
        runCatching { File(snapshotFile(subscriptionId, profileId).parentFile, "scheduler_$profileId.json.tmp").delete() }
    }

    override fun isSubscriptionTombstoned(subscriptionId: String): Boolean {
        val dir = tombstoneDir?.invoke() ?: defaultTombstoneDir(subscriptionId)
        return File(dir, tombstoneName(subscriptionId)).isFile
    }

    override fun tombstoneSubscription(subscriptionId: String) {
        synchronized(EPOCH_LOCK) {
            val dir = tombstoneDir?.invoke() ?: defaultTombstoneDir(subscriptionId)
            dir.mkdirs()
            val file = File(dir, tombstoneName(subscriptionId))
            val tmp = File(dir, file.name + ".tmp")
            tmp.writeText("${subscriptionId}\n${System.currentTimeMillis()}\n")
            runCatching {
                java.nio.file.Files.move(
                    tmp.toPath(), file.toPath(),
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                )
            }.onFailure {
                tmp.copyTo(file, overwrite = true)
                tmp.delete()
            }
        }
    }

    override fun clearSubscriptionTombstone(subscriptionId: String) {
        synchronized(EPOCH_LOCK) {
            val dir = tombstoneDir?.invoke() ?: defaultTombstoneDir(subscriptionId)
            runCatching { File(dir, tombstoneName(subscriptionId)).delete() }
        }
    }

    private fun defaultTombstoneDir(subscriptionId: String): File {
        val profileDir = profilesDir(subscriptionId)
        return File(profileDir.parentFile ?: profileDir, "tombstones")
    }

    override fun subscriptionEpoch(subscriptionId: String): Long {
        val dir = tombstoneDir?.invoke() ?: defaultTombstoneDir(subscriptionId)
        val file = File(dir, "epoch_${rawStableKey(subscriptionId)}")
        return runCatching { file.readText().trim().toLong() }.getOrDefault(0L)
    }

    override fun bumpSubscriptionEpoch(subscriptionId: String): Long = synchronized(EPOCH_LOCK) {
        val dir = tombstoneDir?.invoke() ?: defaultTombstoneDir(subscriptionId)
        runCatching {
            dir.mkdirs()
            val file = File(dir, "epoch_${rawStableKey(subscriptionId)}")
            val next = (runCatching { file.readText().trim().toLong() }.getOrDefault(0L)) + 1L
            val tmp = File(dir, file.name + ".tmp")
            tmp.writeText(next.toString())
            try {
                java.nio.file.Files.move(
                    tmp.toPath(), file.toPath(),
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                    java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                )
            } catch (_: Throwable) {
                tmp.copyTo(file, overwrite = true)
                tmp.delete()
            }
            next
        }.getOrDefault(subscriptionEpoch(subscriptionId))
    }

    private fun tombstoneName(subscriptionId: String): String =
        "deleted_${rawStableKey(subscriptionId)}.tombstone"

    /** Fixed storage key independent of optional diagnostics HMAC salt. */
    private fun rawStableKey(subscriptionId: String): String {
        val digest = java.security.MessageDigest.getInstance("SHA-256")
            .digest(subscriptionId.toByteArray(Charsets.UTF_8))
        return digest.take(8).joinToString("") { String.format(java.util.Locale.US, "%02x", it) }
    }

    companion object {
        private val EPOCH_LOCK = Any()
    }

    private fun snapshotFile(subscriptionId: String, profileId: String): File =
        File(profilesDir(subscriptionId), "scheduler_$profileId.json")
}

data class SchedulerTickInput(
    val subscriptionId: String,
    val profileId: String,
    val connected: Boolean,
    val isMetered: Boolean = false,
    val isRoaming: Boolean = false,
    val nowWallMs: Long,
    val nowElapsedMs: Long,
    val localDayKey: String,
    val bootId: String = "",
    val manualRefresh: Boolean = false,
    val currentHealthy: Boolean = true,
)

data class SchedulerTickResult(
    val action: String,
    val switched: Boolean = false,
    val message: String = "",
)

interface SchedulerProbeAdapter : ProbeSessionFactory

/**
 * Incremental scheduler coordinator shared by Android and Windows. It drives fetch, screening,
 * single-flight ROUTINE/CONFIRM slots, switching and diagnostics; platform layers only provide
 * timers, network state, storage and runtime switching.
 */
public class SchedulerCoordinator(
    private val store: RefreshStore,
    private val stateStore: SchedulerStateStore,
    private val runtime: RefreshRuntime,
    private val probeFactory: ProbeSessionFactory,
    private val preferencesProvider: () -> RefreshPreferences,
    private val subscriptionServiceFactory: () -> SubscriptionRefreshService = {
        SubscriptionRefreshService(com.vapk.core.subscription.HttpSubscriptionFetcher())
    },
    private var policy: SchedulerPolicy = SchedulerPolicy(),
    private var engine: SchedulerEngine = SchedulerEngine(policy),
    private val diagnostics: DiagnosticsSink? = null,
    private val subscriptionService: String = "sub",
    private val allowActiveCalibrationProvider: () -> Boolean = { false },
    private val diagnosticsEnabledProvider: () -> Boolean = { true },
    private val deepDiagnosticsAllowedProvider: () -> Boolean = { diagnosticsEnabledProvider() },
    private val sessionId: String = java.util.UUID.randomUUID().toString(),
    private val policyProvider: (() -> SchedulerPolicy)? = null,
) {
    /** Re-read dynamic platform switches (rollback/grey-release flags) on each scheduler entry. */
    private fun syncDynamicPolicy() {
        val next = policyProvider?.invoke() ?: return
        if (next != policy) {
            policy = next
            engine = SchedulerEngine(next)
        }
    }
    private val deepLock = Any()
    @Volatile
    private var activeSignal: CancellationSignal? = null
    @Volatile
    private var deepUntilWallMs: Long = 0L
    @Volatile
    private var deepUntilElapsedMs: Long = 0L
    @Volatile
    private var deepNodeKey: String? = null
    @Volatile
    private var deepLastSampleAtMs: Long = 0L
    @Volatile
    private var deepBytes: Long = 0L
    @Volatile
    private var deepSamples: Int = 0
    @Volatile
    private var lastCalibrationAction: String = "none"

    private var statusPrevious: String = "暂无已完成任务"
    private var statusDetail: String = "调度：等待任务"

    private fun queueDetail(snapshot: SchedulerSnapshot?): String {
        if (snapshot == null) return "调度：等待首次刷新"
        val admitted = snapshot.admittedKeys.size
        val pending = snapshot.screenedPending.size
        val candidates = snapshot.candidates.size
        val deep = if (deepUntilWallMs > 0L) " · 深度诊断进行中" else ""
        return "调度：待测队列 $admitted · 待筛选 $pending · 候选 $candidates$deep"
    }

    private fun publishTaskRunning(current: String, snapshot: SchedulerSnapshot?) {
        statusDetail = queueDetail(snapshot)
        runCatching {
            runtime.updateTaskStatus(
                running = true,
                current = current,
                previous = statusPrevious,
                detail = statusDetail,
            )
        }
    }

    private fun publishTaskCompleted(previous: String, snapshot: SchedulerSnapshot?) {
        if (previous.isNotBlank()) statusPrevious = previous
        statusDetail = queueDetail(snapshot)
        runCatching {
            runtime.updateTaskStatus(
                running = false,
                current = "空闲",
                previous = statusPrevious,
                detail = statusDetail,
            )
        }
    }

    private fun publishTaskIdle(snapshot: SchedulerSnapshot?) {
        statusDetail = queueDetail(snapshot)
        runCatching {
            runtime.updateTaskStatus(
                running = false,
                current = "空闲",
                previous = statusPrevious,
                detail = statusDetail,
            )
        }
    }

    fun isDeepActive(nowMs: Long = System.currentTimeMillis()): Boolean = deepUntilWallMs > nowMs

    fun startDeepWindow(
        nowMs: Long,
        nodeKey: String?,
        durationMinutes: Int = policy.deepWindowMinutes,
        nowElapsedMs: Long = 0L,
        trigger: String = "manual",
        isMetered: Boolean = false,
        isRoaming: Boolean = false,
    ): Boolean = synchronized(deepLock) {
        if (!diagnosticsEnabledProvider() || !deepDiagnosticsAllowedProvider()) return@synchronized false
        if (isMetered && !policy.deepAllowedOnMetered) {
            emit("scheduler-events/1", "deep_window_rejected", mapOf("reason" to "metered"))
            return@synchronized false
        }
        if (isRoaming && !policy.deepAllowedOnRoaming) {
            emit("scheduler-events/1", "deep_window_rejected", mapOf("reason" to "roaming"))
            return@synchronized false
        }
        val key = nodeKey ?: runtime.activeNodeKey() ?: return@synchronized false
        val activeSubId = lastLoadedSnapshot?.subscriptionId ?: store.getActiveSubscriptionId()
        val snapshot = lastLoadedSnapshot ?: run {
            val pid = (store.currentProfileResolution() as? ProfileResolution.Resolved)?.profileId
            if (activeSubId != null && pid != null) stateStore.loadSchedulerSnapshot(activeSubId, pid) else null
        }
        if (activeSubId != null) {
            val sub = store.loadSubscription(activeSubId)
            if (sub != null && sub.quotaLimited) {
                val budgetBytes = sub.dailyTestBudgetMb.coerceAtLeast(0).toLong() * 1024L * 1024L
                val usedBytes = snapshot?.takeIf { it.budget.dayKey.isNotEmpty() }?.budget?.usedBytes
                    ?: store.getTestBytesUsedToday(activeSubId)
                if (budgetBytes <= 0L || usedBytes + policy.deepWindowReserveBytes > budgetBytes) {
                    emit(
                        "scheduler-events/1", "deep_window_rejected",
                        mapOf("reason" to "budget", "reserveBytes" to policy.deepWindowReserveBytes, "usedBytes" to usedBytes),
                    )
                    return@synchronized false
                }
            }
        }
        val durationMs = durationMinutes.coerceAtLeast(1) * 60_000L
        deepUntilWallMs = nowMs + durationMs
        deepUntilElapsedMs = if (nowElapsedMs > 0L) nowElapsedMs + durationMs else 0L
        deepNodeKey = key
        deepLastSampleAtMs = 0L
        deepBytes = 0L
        deepSamples = 0
        emit(
            "scheduler-events/1", "deep_window_started",
            mapOf(
                "nodeId" to DiagnosticsPrivacy.stableShortHash(key),
                "durationMinutes" to durationMinutes,
                "untilWallMs" to deepUntilWallMs,
                "untilElapsedMs" to deepUntilElapsedMs,
                "trigger" to trigger,
                "reserveBytes" to policy.deepWindowReserveBytes,
            ),
        )
        true
    }

    fun stopDeepWindow(reason: String) {
        synchronized(deepLock) {
            if (deepUntilWallMs <= 0L && deepNodeKey == null) return
            val bytes = deepBytes
            val samples = deepSamples
            val nodeKey = deepNodeKey
            deepUntilWallMs = 0L
            deepUntilElapsedMs = 0L
            deepNodeKey = null
            deepLastSampleAtMs = 0L
            emit(
                "scheduler-events/1", "deep_window_stopped",
                mapOf(
                    "reason" to reason,
                    "bytesUsed" to bytes,
                    "samples" to samples,
                    "nodeId" to nodeKey?.let { DiagnosticsPrivacy.stableShortHash(it) }.orEmpty(),
                    "override" to (reason == "manual"),
                ),
            )
        }
    }

    private fun handleDeepWindow(input: SchedulerTickInput, sub: com.vapk.core.model.SubscriptionConfig): SchedulerTickResult? {
        if (deepUntilWallMs <= 0L) return null
        if (!diagnosticsEnabledProvider() || !deepDiagnosticsAllowedProvider()) {
            stopDeepWindow("diagnostics_disabled")
            return SchedulerTickResult("deep_stopped_disabled")
        }
        val now = input.nowWallMs
        val expired = if (deepUntilElapsedMs > 0L) {
            input.nowElapsedMs >= deepUntilElapsedMs
        } else {
            now >= deepUntilWallMs
        }
        if (expired) {
            stopDeepWindow("expired")
            return null
        }
        val activeKey = runtime.activeNodeKey() ?: snapshotActiveKeyForDeep()
        if (activeKey == null || activeKey != deepNodeKey) {
            stopDeepWindow("active_node_changed")
            return null
        }
        if (input.isMetered && !policy.deepAllowedOnMetered) {
            stopDeepWindow("metered")
            return SchedulerTickResult("deep_stopped_metered")
        }
        if (input.isRoaming && !policy.deepAllowedOnRoaming) {
            stopDeepWindow("roaming")
            return SchedulerTickResult("deep_stopped_roaming")
        }
        // DEEP window pauses regular probes and samples the current node every 2 minutes.
        val due = deepLastSampleAtMs == 0L || now - deepLastSampleAtMs >= policy.deepSampleIntervalMs
        if (due) {
            val reserve = if (deepSamples == 0) {
                policy.deepWindowReserveBytes
            } else {
                policy.deepSampleBytes + policy.requestOverheadBytes * 2L
            }
            if (!engineCanAfford(sub, reserve, input)) {
                stopDeepWindow("budget")
                return SchedulerTickResult("deep_stopped_budget")
            }
            val key = deepNodeKey ?: return null
            val snapshot = lastLoadedSnapshot ?: SchedulerSnapshot.create(input.subscriptionId, input.profileId, now)
            val node = snapshot.candidates[key]?.node ?: store.loadNodeCatalog(input.subscriptionId).nodes.firstOrNull { it.uniqueKey() == key }
            if (node == null) {
                stopDeepWindow("active_node_missing")
                publishTaskCompleted("深度诊断已停止：当前节点不存在", lastLoadedSnapshot)
                return SchedulerTickResult("deep_stopped_node_missing")
            }
            publishTaskRunning("正在深度诊断采样 ${node.name}...", snapshot)
            val ok = runDeepSample(node, key, snapshot, sub, input)
            if (!ok) {
                // A single failed diagnostic sample does not end the explicit window; wait for the
                // next 2-minute sample or another stop condition (budget/network/switch/expiry).
                deepLastSampleAtMs = now
                publishTaskCompleted("深度诊断采样失败 ${node.name}（稍后重试）", snapshot)
                return SchedulerTickResult("deep_probe_failed")
            }
            synchronized(deepLock) {
                if (deepNodeKey == key) {
                    deepLastSampleAtMs = now
                    deepSamples += 1
                }
            }
            publishTaskCompleted("深度诊断采样完成 ${node.name}（累计 ${deepSamples} 次）", snapshot)
            return SchedulerTickResult("deep_sample")
        }
        return SchedulerTickResult("deep_waiting")
    }

    private fun snapshotActiveKeyForDeep(): String? = lastLoadedSnapshot?.activeNodeKey

    private fun chargeProbeResult(
        snapshot: SchedulerSnapshot,
        result: ProbeResult,
        input: SchedulerTickInput,
    ) {
        // Charge actual bytes plus one overhead unit per request attempt: one latency request
        // plus each speed download attempt, plus redirects.
        val extraOverhead = policy.requestOverheadBytes *
            (result.attempts.coerceAtLeast(0) + 1L + result.redirectCount.coerceAtLeast(0)).toLong()
        engine.chargeBudget(
            snapshot,
            result.bytesRead + extraOverhead,
            wasRequestSent = true,
            nowWallMs = input.nowWallMs,
            nowElapsedMs = input.nowElapsedMs,
            localDayKey = input.localDayKey,
            bootId = input.bootId,
        )
    }

    private fun engineCanAfford(
        sub: com.vapk.core.model.SubscriptionConfig,
        reserveBytes: Long,
        input: SchedulerTickInput,
    ): Boolean {
        val snapshot = lastLoadedSnapshot ?: return !sub.quotaLimited
        return engine.canAfford(
            snapshot, sub.quotaLimited, sub.dailyTestBudgetMb, reserveBytes,
            input.nowWallMs, input.nowElapsedMs, input.localDayKey, input.bootId,
        )
    }

    private fun runDeepSample(
        node: com.vapk.core.model.ProxyNode,
        nodeKey: String,
        snapshot: SchedulerSnapshot,
        sub: com.vapk.core.model.SubscriptionConfig,
        input: SchedulerTickInput,
    ): Boolean {
        val prefs = preferencesProvider()
        val signal = CancellationSignal()
        activeSignal = signal
        val session = try {
            probeFactory.open(listOf(node), probePreferences(prefs))
        } catch (t: Throwable) {
            if (activeSignal === signal) activeSignal = null
            emit(
                "scheduler-events/1", "probe_core_failed",
                mapOf("phase" to "deep", "error" to errorDetail(t), "errorClass" to t.javaClass.simpleName),
            )
            return false
        }
        return try {
            val res = session.probeDeep(node, signal)
            val bytes = res.bytesRead.coerceAtLeast(0L)
            chargeProbeResult(snapshot, res, input)
            deepBytes += bytes + policy.requestOverheadBytes *
                (res.attempts.coerceAtLeast(0) + res.redirectCount.coerceAtLeast(0) + 1).toLong()
            emit(
                "probe-samples/1", "probe_sample",
                mapOf(
                    "slotId" to "deep-${input.nowWallMs}",
                    "nodeId" to DiagnosticsPrivacy.stableShortHash(nodeKey),
                    "nodeName" to node.name,
                    "testKind" to "DEEP_DIAGNOSTIC",
                    "speedMbps" to res.score.speedMbps,
                    "latencyMs" to res.metrics.latencyMs,
                    "bytesRead" to bytes,
                    "expectedBytes" to policy.deepSampleBytes,
                    "contentLength" to res.contentLength,
                    "truncatedByServer" to res.truncatedByServer,
                    "truncatedByLimit" to res.truncatedByLimit,
                    "attempts" to res.attempts,
                    "redirectCount" to res.redirectCount,
                    "status" to res.status,
                    "bodyMs" to res.bodyDurationMs,
                    "responseMs" to res.responseDurationMs,
                    "totalMs" to res.totalMs,
                    "errorClass" to res.errorClass.name,
                    "environment" to res.environment.name,
                    "outcome" to if (res.complete) "COMMITTED" else "DISCARDED_ABORTED",
                    "complete" to res.complete,
                ),
            )
            res.complete
        } catch (t: Throwable) {
            emit(
                "scheduler-events/1", "deep_sample_failed",
                mapOf("error" to errorDetail(t), "errorClass" to t.javaClass.simpleName),
            )
            false
        } finally {
            runCatching { session.close() }
            if (activeSignal === signal) activeSignal = null
        }
    }

    @Volatile
    private var lastLoadedSnapshot: SchedulerSnapshot? = null

    @Synchronized
    fun manualRefresh(input: SchedulerTickInput, hasUsablePool: Boolean): SchedulerTickResult {
        syncDynamicPolicy()
        val snapshot = stateStore.loadSchedulerSnapshot(input.subscriptionId, input.profileId)
            ?: SchedulerSnapshot.create(input.subscriptionId, input.profileId, input.nowWallMs)
        if (snapshot.activeNodeKey == null && snapshot.candidates.isEmpty()) {
            hydrateFromLegacySnapshot(snapshot, input.subscriptionId, input.profileId)
        }
        if (!stateAlive(input.subscriptionId)) {
            stateStore.deleteSchedulerSnapshot(input.subscriptionId, input.profileId)
            return SchedulerTickResult("subscription_deleted", message = "订阅已删除")
        }
        val manualResolution = store.currentProfileResolution()
        if (manualResolution !is ProfileResolution.Resolved) {
            return SchedulerTickResult("hold_network", message = "当前无可用网络或网络环境解析失败")
        }
        if (manualResolution.profileId != input.profileId) {
            return SchedulerTickResult("profile_mismatch", message = "网络已切换，更新已取消")
        }
        recoverAbandonedSlot(snapshot, input.nowWallMs, input.bootId, "manual_refresh")
        snapshot.ownerSessionId = sessionId
        if (input.bootId.isNotEmpty()) snapshot.ownerBootId = input.bootId
        if (!input.connected || !hasUsablePool || snapshot.activeNodeKey == null) {
            return runBootstrap(input, snapshot)
        }
        if (snapshot.state != SchedulerState.WARMUP) snapshot.state = SchedulerState.PROBING
        snapshot.nextSlotDueAtMs = 0L
        stateStore.saveSchedulerSnapshot(snapshot)
        return tick(input.copy(manualRefresh = true))
    }

    /**
     * Explicit user-triggered full scan: fetch once, then latency/speed-test every node returned
     * by the subscription with the configured probe concurrency. The user accepts waiting a few
     * minutes and a larger test budget; afterwards the normal rolling scheduler resumes.
     */
    @Synchronized
    fun manualFullRefresh(
        input: SchedulerTickInput,
        @Suppress("UNUSED_PARAMETER") hasUsablePool: Boolean = true,
    ): SchedulerTickResult {
        syncDynamicPolicy()
        val sub = store.loadSubscription(input.subscriptionId)
            ?: return SchedulerTickResult("failed", message = "未找到订阅")
        if (!stateAlive(input.subscriptionId)) {
            stateStore.deleteSchedulerSnapshot(input.subscriptionId, input.profileId)
            return SchedulerTickResult("subscription_deleted", message = "订阅已删除")
        }
        if ((input.isRoaming && !policy.bootstrapAllowedOnRoaming) ||
            (input.isMetered && !policy.bootstrapAllowedOnMetered)
        ) {
            return SchedulerTickResult("failed", message = "当前网络下已暂停节点测速")
        }
        val manualResolution = store.currentProfileResolution()
        if (manualResolution !is ProfileResolution.Resolved) {
            return SchedulerTickResult("hold_network", message = "当前无可用网络或网络环境解析失败")
        }
        if (manualResolution.profileId != input.profileId) {
            return SchedulerTickResult("profile_mismatch", message = "网络已切换，更新已取消")
        }
        val snapshot = stateStore.loadSchedulerSnapshot(input.subscriptionId, input.profileId)
            ?: SchedulerSnapshot.create(input.subscriptionId, input.profileId, input.nowWallMs)
        if (snapshot.activeNodeKey == null && snapshot.candidates.isEmpty()) {
            hydrateFromLegacySnapshot(snapshot, input.subscriptionId, input.profileId)
        }
        lastLoadedSnapshot = snapshot
        publishTaskRunning("正在拉取订阅（全量刷新）...", snapshot)
        recoverAbandonedSlot(snapshot, input.nowWallMs, input.bootId, "manual_full_refresh")
        snapshot.ownerSessionId = sessionId
        if (input.bootId.isNotEmpty()) snapshot.ownerBootId = input.bootId
        val prefs = preferencesProvider()
        applyConfigFingerprint(snapshot, prefs, input.nowWallMs)
        val autoSelect = store.loadAutoSelect()
        snapshot.manualNodeKey = store.getManualNodeKey(input.subscriptionId)
        store.getAutoSelectedNodeKey(input.subscriptionId)?.let { snapshot.autoSelectedNodeKey = it }
        engine.ensureBudgetDay(snapshot, input.nowWallMs, input.nowElapsedMs, input.localDayKey, input.bootId)

        val fetchEpoch = stateStore.subscriptionEpoch(input.subscriptionId)
        val startedNs = System.nanoTime()
        snapshot.lastFetchStartedAtMs = input.nowWallMs
        snapshot.fetchGeneration += 1L
        val fetchGeneration = snapshot.fetchGeneration
        emit(
            "scheduler-events/1", "fetch_started",
            mapOf(
                "subscriptionIdHash" to DiagnosticsPrivacy.stableShortHash(input.subscriptionId),
                "profileId" to input.profileId,
                "fetchGeneration" to fetchGeneration,
                "minIntervalMs" to maxOf(prefs.refreshIntervalMinutes * 60_000L, policy.minFetchIntervalMs),
                "fullRefresh" to true,
            ),
        )
        val fetched = try {
            subscriptionServiceFactory().refresh(sub, 1)
        } catch (t: Throwable) {
            snapshot.fetchFailureCount += 1
            val backoff = when (snapshot.fetchFailureCount) {
                1 -> policy.fetchBackoffInitialMs
                2 -> policy.fetchBackoffSecondMs
                3 -> policy.fetchBackoffThirdMs
                else -> policy.fetchBackoffMaxMs
            }.coerceAtMost(policy.fetchBackoffMaxMs)
            snapshot.fetchBackoffUntilMs = input.nowWallMs + backoff
            emit(
                "scheduler-events/1", "fetch_finished",
                mapOf(
                    "error" to t.javaClass.simpleName,
                    "errorClass" to t.javaClass.simpleName,
                    "failureCount" to snapshot.fetchFailureCount,
                    "backoffMs" to backoff,
                    "fetchGeneration" to fetchGeneration,
                    "durationMs" to ((System.nanoTime() - startedNs) / 1_000_000L),
                    "fullRefresh" to true,
                ),
            )
            stateStore.saveSchedulerSnapshot(snapshot)
            publishTaskCompleted("全量刷新失败：拉取订阅失败", snapshot)
            return SchedulerTickResult("fetch_failed", message = "拉取订阅失败：${t.javaClass.simpleName}")
        }
        snapshot.fetchFailureCount = 0
        snapshot.fetchBackoffUntilMs = 0L
        if (!stateAlive(input.subscriptionId)) return deletedResult(snapshot, input.subscriptionId, input.profileId)
        if (stateStore.subscriptionEpoch(input.subscriptionId) != fetchEpoch) {
            return staleEpochResult(snapshot, input.subscriptionId, input.profileId)
        }
        val catalog = store.loadNodeCatalog(input.subscriptionId)
        val merged = NodeCatalog.merge(
            catalog, fetched.pool,
            protectKeys = setOfNotNull(snapshot.activeNodeKey, snapshot.manualNodeKey, snapshot.lastGoodNodeKey),
        )
        store.saveNodeCatalog(input.subscriptionId, merged)
        store.setProfileLastUpdate(input.subscriptionId, input.profileId, input.nowWallMs)
        if (policy.relativeTop8Enabled) {
            snapshot.latestFetchedKeys = fetched.pool.nodes.map { it.uniqueKey() }.distinct().toMutableList()
        }
        emit(
            "scheduler-events/1", "fetch_finished",
            mapOf(
                "nodeCount" to fetched.pool.nodes.size,
                "catalogCount" to merged.nodes.size,
                "attempts" to fetched.attempts,
                "fetchGeneration" to fetchGeneration,
                "newCount" to fetched.pool.nodes.count { node -> catalog.nodes.none { it.uniqueKey() == node.uniqueKey() } },
                "durationMs" to ((System.nanoTime() - startedNs) / 1_000_000L),
                "fullRefresh" to true,
            ),
        )
        val freshNodes = fetched.pool.nodes.distinctBy { it.uniqueKey() }
        if (freshNodes.isEmpty()) {
            stateStore.saveSchedulerSnapshot(snapshot)
            publishTaskCompleted("全量刷新失败：订阅没有可用节点", snapshot)
            return SchedulerTickResult("failed", message = "订阅没有可用节点")
        }
        snapshot.latestFetchedKeys = freshNodes.map { it.uniqueKey() }.toMutableList()
        // Full refresh scans the newly fetched subscription nodes AND the existing optimized pool
        // (including quarantined pool members so a good node can recover) plus current/manual/last-good
        // anchors. Relative Top 8 additionally includes inherited seed/legacy pool members.
        val existingPool = store.loadProfilePool(input.subscriptionId, input.profileId)
        val scanMap = LinkedHashMap<String, com.vapk.core.model.ProxyNode>()
        freshNodes.forEach { scanMap[it.uniqueKey()] = it }
        if (policy.relativeTop8Enabled) {
            resolveCandidateScope(snapshot, input.subscriptionId, input.profileId, freshNodes).nodes.forEach {
                scanMap.putIfAbsent(it.uniqueKey(), it)
            }
        } else {
            existingPool?.nodes?.forEach { scanMap.putIfAbsent(it.uniqueKey(), it) }
            for (anchorKey in listOfNotNull(snapshot.activeNodeKey, snapshot.manualNodeKey, snapshot.lastGoodNodeKey)) {
                snapshot.candidates[anchorKey]?.node?.let { scanMap.putIfAbsent(anchorKey, it) }
            }
        }
        val scanNodes = scanMap.values.toList()
        val freshKeySet = freshNodes.map { it.uniqueKey() }.toSet()
        val fullRefreshScopeKeys = scanNodes.map { it.uniqueKey() }.toSet()
        val fullRefreshScope = if (policy.relativeTop8Enabled) fullRefreshScopeKeys else null
        val fullRefreshPrune = fullRefreshScope?.let { engine.pruneOutOfScopeQueues(snapshot, it) }
        engine.pruneHistoricalCandidates(snapshot, fullRefreshScopeKeys)
        for (node in scanNodes) {
            val key = node.uniqueKey()
            if (snapshot.candidates[key] == null) {
                snapshot.candidates[key] = NodeCandidateState(
                    node = node,
                    nodeKey = key,
                    source = if (key in freshKeySet) NodeSource.FRESH else NodeSource.HISTORICAL,
                )
            }
        }
        val waveSize = prefs.testConcurrency.coerceIn(1, 3)
        val nodesByKey = scanNodes.associateBy { it.uniqueKey() }
        var testedCount = 0
        var usableCount = 0
        var qualityUsableCount = 0
        var degradedUsableCount = 0
        val testedKeys = ArrayList<String>()
        val requeueKeys = LinkedHashSet<String>()
        var budgetStopped = false
        var coreFailures = 0
        var consecutiveCoreFailures = 0
        emit(
            "scheduler-events/1", "full_refresh_started",
            mapOf(
                "nodeCount" to scanNodes.size,
                "freshCount" to freshNodes.size,
                "existingPoolCount" to (existingPool?.nodes?.size ?: 0),
                "relativeTop8Enabled" to policy.relativeTop8Enabled,
                "concurrency" to waveSize,
                "fetchGeneration" to fetchGeneration,
                "subscriptionIdHash" to DiagnosticsPrivacy.stableShortHash(input.subscriptionId),
                "candidateScopeSize" to fullRefreshScopeKeys.size,
                "droppedOutOfScopePending" to (fullRefreshPrune?.droppedPending ?: 0),
                "droppedOutOfScopeAdmitted" to (fullRefreshPrune?.droppedAdmitted ?: 0),
            ),
        )
        publishTaskRunning("正在全量刷新 0/${scanNodes.size}（逐节点测速）...", snapshot)
        val fullRefreshWaves = scanNodes.chunked(waveSize)
        for ((waveIndex, chunk) in fullRefreshWaves.withIndex()) {
            if (!stateAlive(input.subscriptionId)) return deletedResult(snapshot, input.subscriptionId, input.profileId)
            if (stateStore.subscriptionEpoch(input.subscriptionId) != fetchEpoch) {
                return staleEpochResult(snapshot, input.subscriptionId, input.profileId)
            }
            if (!profileMatches(input.profileId)) {
                return SchedulerTickResult("profile_mismatch", message = "网络已切换，更新已取消")
            }
            var waveNodes = chunk
            if (sub.quotaLimited) {
                while (waveNodes.isNotEmpty() && !engine.canAfford(
                        snapshot,
                        quotaLimited = true,
                        dailyBudgetMb = sub.dailyTestBudgetMb,
                        reserveBytes = policy.routineReserveBytes * waveNodes.size,
                        nowWallMs = input.nowWallMs,
                        nowElapsedMs = input.nowElapsedMs,
                        localDayKey = input.localDayKey,
                        bootId = input.bootId,
                    )
                ) {
                    waveNodes = waveNodes.dropLast(1)
                }
                if (waveNodes.isEmpty()) {
                    budgetStopped = true
                    break
                }
            }
            val signal = CancellationSignal()
            activeSignal = signal
            publishTaskRunning(
                "正在全量刷新 $testedCount/${scanNodes.size}：${waveNodes.joinToString("、") { it.name }}",
                snapshot,
            )
            val coreStartedMs = System.nanoTime() / 1_000_000L
            emitProbeCore("probe_core_started", "full_refresh", waveNodes.size, coreStartedMs)
            val session = try {
                probeFactory.open(waveNodes, probePreferences(prefs))
            } catch (t: Throwable) {
                if (activeSignal === signal) activeSignal = null
                coreFailures += 1
                consecutiveCoreFailures += 1
                emit(
                    "scheduler-events/1", "probe_core_failed",
                    mapOf(
                        "phase" to "full_refresh", "error" to errorDetail(t),
                        "errorClass" to t.javaClass.simpleName, "nodeCount" to waveNodes.size,
                        "wave" to waveIndex + 1, "waveCount" to fullRefreshWaves.size,
                        "consecutiveFailures" to consecutiveCoreFailures,
                    ),
                )
                emitProbeCore("probe_core_closed", "full_refresh", waveNodes.size, coreStartedMs, errorDetail(t))
                requeueKeys.addAll(waveNodes.map { it.uniqueKey() })
                if (coreFailures >= 2) {
                    for (later in fullRefreshWaves.drop(waveIndex + 1)) {
                        requeueKeys.addAll(later.map { it.uniqueKey() })
                    }
                    break
                } else {
                    continue
                }
            }
            consecutiveCoreFailures = 0
            val waveResults = ArrayList<Pair<com.vapk.core.model.ProxyNode, ProbeResult>>()
            try {
                val pool = Executors.newFixedThreadPool(waveNodes.size.coerceAtLeast(1)) { r ->
                    Thread(r, "vapk-full-refresh").apply { isDaemon = true }
                }
                try {
                    val futures = waveNodes.map { node ->
                        pool.submit(Callable {
                            val res = runCatching { session.probeRoutine(node, signal) }.getOrNull()
                            node.uniqueKey() to res
                        })
                    }
                    val deadline = System.nanoTime() + policy.probeWindowMaxMs * 1_000_000L
                    for (f in futures) {
                        val remaining = ((deadline - System.nanoTime()) / 1_000_000L).coerceAtLeast(1L)
                        val pair = runCatching { f.get(remaining, TimeUnit.MILLISECONDS) }.getOrNull() ?: continue
                        val res = pair.second ?: continue
                        val node = nodesByKey[pair.first] ?: continue
                        waveResults.add(node to res)
                    }
                } finally {
                    pool.shutdownNow()
                    runCatching { pool.awaitTermination(2, TimeUnit.SECONDS) }
                }
            } finally {
                runCatching { session.close() }
                emitProbeCore("probe_core_closed", "full_refresh", waveNodes.size, coreStartedMs)
                if (activeSignal === signal) activeSignal = null
            }
            if (signal.isCancelled) {
                emit(
                    "scheduler-events/1", "full_refresh_finished",
                    mapOf(
                        "status" to "cancelled",
                        "tested" to testedCount,
                        "total" to scanNodes.size,
                        "usable" to usableCount,
                    ),
                )
                publishTaskCompleted("全量刷新已取消（已完成 $testedCount/${scanNodes.size}）", snapshot)
                return SchedulerTickResult("cancelled", message = "已取消")
            }
            for ((node, res) in waveResults) {
                val key = node.uniqueKey()
                val cand = snapshot.candidates[key] ?: NodeCandidateState(
                    node = node, nodeKey = key, source = NodeSource.FRESH,
                ).also { snapshot.candidates[key] = it }
                chargeProbeResult(snapshot, res, input)
                val token = snapshot.slotCounter + 1L
                snapshot.slotCounter = token
                val slotId = "full-$token"
                snapshot.inFlight = InFlightSlot(
                    slotId = slotId, nodeKey = key, token = token,
                    kind = SampleKind.ROUTINE, role = SlotRole.NEW,
                    startedAtMs = input.nowWallMs, generation = snapshot.profileGeneration,
                    slotIntervalMs = policy.slotIntervalMs, isNewQueue = true,
                )
                val plan = SlotPlan(slotId, key, node.name, SlotRole.NEW, SampleKind.ROUTINE, token, input.nowWallMs, policy.slotIntervalMs)
                val sample = toSample(snapshot, plan, res, SampleKind.ROUTINE, policy.routineSampleBytes, cand, input.nowWallMs)
                engine.recordSample(
                    snapshot, sample, input.nowWallMs, input.nowElapsedMs, 0L,
                    canAffordConfirm = false, currentHealthy = true, autoSelect = autoSelect,
                    scopeKeys = fullRefreshScope,
                )
                if (snapshot.inFlight != null) engine.completeSlot(snapshot, input.nowWallMs, 0L)
                testedCount++
                testedKeys.add(key)
                val after = snapshot.candidates[key]
                val usable: Boolean
                if (policy.relativeTop8Enabled) {
                    val q = after != null && engine.isQualityUsable(after, input.nowWallMs)
                    val d = after != null && engine.isDegradedUsable(after, input.nowWallMs)
                    if (q) qualityUsableCount++
                    if (d) degradedUsableCount++
                    usable = q || d
                } else {
                    usable = after != null && after.quarantineUntilMs == 0L &&
                        (after.lastEligible || after.provisional || after.confirmEligible)
                }
                if (usable) usableCount++
                emit(
                    "probe-samples/1", "probe_sample",
                    sampleEventFields(snapshot, slotId, key, node.name, "FULL_REFRESH_ROUTINE", res, sample).toMutableMap().apply {
                        put("outcome", sample.outcome.name)
                        put("scoreAfter", after?.lastDecisionScore ?: 0.0)
                        put("eligibleAfter", after?.lastEligible ?: false)
                        put("provisionalAfter", after?.provisional ?: false)
                        put("lowStreak", after?.lowStreak ?: 0)
                        put("failStreak", after?.failStreak ?: 0)
                        put("awaitingConfirm", false)
                        put("commitResult", if (usable) "full refresh usable" else "full refresh sampled")
                        put("fullRefresh", true)
                        put("validSample", sample.validSample)
                        put("qualityUsable", after?.qualityUsable ?: false)
                        put("degradedUsable", after?.degradedUsable ?: false)
                        put("rankingSpeedMbps", after?.rankingSpeedMbps ?: 0.0)
                        put("rankingSampleCount", after?.rankingSampleCount ?: 0)
                    },
                )
            }
            publishTaskRunning("正在全量刷新 $testedCount/${scanNodes.size}（可用 $usableCount）...", snapshot)
            emit(
                "scheduler-events/1", "full_refresh_progress",
                mapOf(
                    "tested" to testedCount, "total" to scanNodes.size, "usable" to usableCount,
                    "qualityUsableCount" to qualityUsableCount,
                    "degradedUsableCount" to degradedUsableCount,
                ),
            )
        }
        if (!stateAlive(input.subscriptionId)) return deletedResult(snapshot, input.subscriptionId, input.profileId)
        if (stateStore.subscriptionEpoch(input.subscriptionId) != fetchEpoch) {
            return staleEpochResult(snapshot, input.subscriptionId, input.profileId)
        }
        if (!profileMatches(input.profileId)) {
            return SchedulerTickResult("profile_mismatch", message = "网络已切换，更新已取消")
        }
        if (requeueKeys.isNotEmpty()) {
            var admitted = 0
            for (key in requeueKeys) {
                if (fullRefreshScope != null && key !in fullRefreshScope) continue
                val c = snapshot.candidates[key] ?: continue
                if (c.isQuarantined(input.nowWallMs)) continue
                if (key !in snapshot.screenedPending && snapshot.screenedPending.size < policy.screenedPendingMax) {
                    snapshot.screenedPending.add(key)
                }
                if (key in snapshot.screenedPending &&
                    key !in snapshot.admittedKeys && snapshot.admittedKeys.size < policy.newQueueMax
                ) {
                    snapshot.admittedKeys.add(key)
                    c.admittedInCycle = true
                    admitted++
                }
            }
            emit(
                "scheduler-events/1", "full_refresh_requeued",
                mapOf("nodeCount" to requeueKeys.size, "admitted" to admitted, "coreFailures" to coreFailures),
            )
        }
        val testedCandidates = testedKeys.mapNotNull { snapshot.candidates[it] }
        val currentActive = snapshot.activeNodeKey
        val manualKey = snapshot.manualNodeKey
        val best: NodeCandidateState?
        val chosenKey: String?
        val degradedModeUsed: Boolean
        if (policy.relativeTop8Enabled) {
            val qualityCandidates = testedCandidates.filter {
                it.quarantineUntilMs == 0L && engine.isQualityUsable(it, input.nowWallMs)
            }
            val degradedCandidates = testedCandidates.filter {
                it.quarantineUntilMs == 0L && engine.isDegradedUsable(it, input.nowWallMs)
            }
            degradedModeUsed = qualityCandidates.isEmpty() && degradedCandidates.isNotEmpty()
            val modeCandidates = if (qualityCandidates.isNotEmpty()) qualityCandidates else degradedCandidates
            best = modeCandidates.minWithOrNull(relativePoolComparator(input.nowWallMs))
            chosenKey = when {
                !autoSelect -> currentActive
                    ?: manualKey?.takeIf { k -> snapshot.candidates[k]?.let { it.quarantineUntilMs == 0L } == true }
                    ?: best?.nodeKey
                best == null -> currentActive
                best.nodeKey == currentActive -> currentActive
                currentActive == null -> best.nodeKey
                else -> {
                    val activeCand = snapshot.candidates[currentActive]
                    val activeQualified = activeCand != null && activeCand.quarantineUntilMs == 0L &&
                        (engine.isQualityUsable(activeCand, input.nowWallMs) ||
                            (degradedModeUsed && engine.isDegradedUsable(activeCand, input.nowWallMs)))
                    if (!activeQualified) {
                        best.nodeKey
                    } else {
                        when (engine.activeRefStatus(snapshot, input.nowWallMs)) {
                            ActiveRefStatus.FRESH -> {
                                val ref = snapshot.activeRefSpeedMbps ?: 0.0
                                if (ref > 0.0 && best.rankingSpeedMbps >= ref * policy.speedRatioThreshold) {
                                    best.nodeKey
                                } else currentActive
                            }
                            ActiveRefStatus.UNKNOWN, ActiveRefStatus.STALE -> {
                                if (best.lastStable) best.nodeKey else currentActive
                            }
                        }
                    }
                }
            }
        } else {
            degradedModeUsed = false
            best = testedCandidates
                .filter {
                    it.quarantineUntilMs == 0L &&
                        (it.lastEligible || it.provisional || it.confirmEligible)
                }
                .maxWithOrNull(
                    compareBy<NodeCandidateState> { it.lastEligible }
                        .thenBy { it.lastDecisionScore }
                        .thenBy { it.lastDecisionSpeedMbps },
                )
            chosenKey = when {
                autoSelect -> best?.nodeKey ?: currentActive
                    ?: testedCandidates.firstOrNull { it.quarantineUntilMs == 0L }?.nodeKey
                else -> currentActive
                    ?: manualKey?.takeIf { k -> snapshot.candidates[k]?.let { it.quarantineUntilMs == 0L } == true }
                    ?: best?.nodeKey
            }
        }
        snapshot.inFlight = null
        snapshot.lastUpdatedAtMs = input.nowWallMs
        val elapsedMs = ((System.nanoTime() - startedNs) / 1_000_000L)
        if (chosenKey == null) {
            snapshot.state = if (snapshot.activeNodeKey != null) SchedulerState.PROBING else SchedulerState.IDLE_NO_CANDIDATES
            stateStore.saveSchedulerSnapshot(snapshot)
            lastLoadedSnapshot = snapshot
            val message = if (budgetStopped) "今日测试预算不足，已保留缓存节点" else "全量刷新未找到可用节点"
            emit(
                "scheduler-events/1", "full_refresh_finished",
                mapOf(
                    "status" to "failed", "tested" to testedCount, "total" to scanNodes.size,
                    "usable" to usableCount, "durationMs" to elapsedMs,
                    "qualityUsableCount" to qualityUsableCount,
                    "degradedUsableCount" to degradedUsableCount,
                    "degradedMode" to degradedModeUsed,
                    "budgetStopped" to budgetStopped, "coreFailures" to coreFailures,
                    "fullRefresh" to true,
                ),
            )
            publishTaskCompleted(message, snapshot)
            return SchedulerTickResult("failed", message = message)
        }
        snapshot.activeNodeKey = chosenKey
        if (autoSelect) {
            snapshot.autoSelectedNodeKey = chosenKey
            snapshot.lastGoodNodeKey = chosenKey
            store.setAutoSelectedNodeKey(input.subscriptionId, chosenKey)
            store.setLastGoodNodeKey(input.subscriptionId, chosenKey)
        }
        snapshot.state = SchedulerState.PROBING
        snapshot.holdReason = null
        snapshot.warmupSlotsRemaining = 0
        snapshot.nextSlotDueAtMs = input.nowWallMs + policy.slotIntervalMs
        val previousActiveRefSpeed = snapshot.activeRefSpeedMbps
        val previousActiveRefMeasuredAt = snapshot.activeRefMeasuredAtMs
        val previousActiveRefSource = snapshot.activeRefSource
        fun applyRoutineActiveRef(key: String) {
            if (!policy.relativeTop8Enabled) return
            val cand = snapshot.candidates[key] ?: return
            // Full refresh just measured this node with ROUTINE; never let an older CONFIRM cache
            // overwrite the fresh routine result.
            val speed = cand.lastDecisionSpeedMbps.takeIf { it > 0.0 }
                ?: cand.rankingSpeedMbps.takeIf { it > 0.0 }
            if (speed != null && speed > 0.0) {
                engine.updateActiveRef(snapshot, speed, input.nowWallMs, ActiveRefSource.ROUTINE)
            }
        }
        var pool = buildFullRefreshPool(snapshot, input.subscriptionId, input.profileId, existingPool, input.nowWallMs)
        var switched = false
        if (pool.nodes.isNotEmpty()) {
            savePoolAndScores(snapshot, pool, input.subscriptionId, input.profileId)
            if (autoSelect && runtime.isConnectedTo(input.subscriptionId)) {
                val current = runtime.activeNodeKey() ?: currentActive
                if (current != null && current != chosenKey) {
                    publishTaskRunning("正在切换节点到 ${snapshot.candidates[chosenKey]?.node?.name ?: chosenKey}...", snapshot)
                    val ok = runCatching {
                        runtime.switchToNode(input.subscriptionId, input.profileId, pool, chosenKey)
                    }.getOrDefault(false)
                    if (ok) {
                        switched = true
                        if (chosenKey != currentActive) applyRoutineActiveRef(chosenKey)
                        runtime.syncActivePool(input.subscriptionId, input.profileId, pool)
                    } else {
                        snapshot.activeNodeKey = current
                        snapshot.autoSelectedNodeKey = current
                        snapshot.lastGoodNodeKey = current
                        snapshot.activeRefSpeedMbps = previousActiveRefSpeed
                        snapshot.activeRefMeasuredAtMs = previousActiveRefMeasuredAt
                        snapshot.activeRefSource = previousActiveRefSource
                        store.setAutoSelectedNodeKey(input.subscriptionId, current)
                        store.setLastGoodNodeKey(input.subscriptionId, current)
                        pool = buildFullRefreshPool(snapshot, input.subscriptionId, input.profileId, existingPool, input.nowWallMs)
                        if (pool.nodes.isNotEmpty()) {
                            savePoolAndScores(snapshot, pool, input.subscriptionId, input.profileId)
                            runtime.syncActivePool(input.subscriptionId, input.profileId, pool)
                        }
                    }
                } else {
                    if (chosenKey != currentActive) applyRoutineActiveRef(chosenKey)
                    runtime.syncActivePool(input.subscriptionId, input.profileId, pool)
                }
            } else if (chosenKey != currentActive) {
                applyRoutineActiveRef(chosenKey)
            }
            snapshot.activeNodeKey?.let { activeKey ->
                publishActiveMetrics(snapshot, input.profileId, activeKey)
            }
        }
        stateStore.saveSchedulerSnapshot(snapshot)
        lastLoadedSnapshot = snapshot
        val finalCand = snapshot.candidates[snapshot.activeNodeKey ?: chosenKey]
        emit(
            "scheduler-events/1", "full_refresh_finished",
            mapOf(
                "status" to if (budgetStopped || coreFailures > 0) "partial" else "done",
                "tested" to testedCount,
                "total" to scanNodes.size,
                "usable" to usableCount,
                "switched" to switched,
                "bestNodeId" to DiagnosticsPrivacy.stableShortHash(snapshot.activeNodeKey ?: chosenKey),
                "bestNodeName" to (finalCand?.node?.name ?: ""),
                "bestSpeedMbps" to (finalCand?.lastDecisionSpeedMbps ?: 0.0),
                "durationMs" to elapsedMs,
                "qualityUsableCount" to qualityUsableCount,
                "degradedUsableCount" to degradedUsableCount,
                "degradedMode" to degradedModeUsed,
                "budgetStopped" to budgetStopped,
                "coreFailures" to coreFailures,
                "fullRefresh" to true,
            ),
        )
        val speedText = String.format(java.util.Locale.US, "%.1f", finalCand?.lastDecisionSpeedMbps ?: 0.0)
        val notes = buildString {
            if (switched) append("，已切换")
            if (budgetStopped) append("（预算不足提前停止）")
        }
        val completion = "全量刷新完成：测速 $testedCount/${scanNodes.size} 个，可用 $usableCount 个，当前 ${finalCand?.node?.name ?: "-"}（$speedText Mbps）$notes"
        publishTaskCompleted(completion, snapshot)
        return SchedulerTickResult(
            action = "full_refresh_done",
            switched = switched,
            message = completion,
        )
    }

    /**
     * Records the outcome of the platform's ordered-pool emergency failover (current path failed
     * health check outside probe windows). The previous active node is quarantined and the healthy
     * fallback becomes active + pool head; manual lock is preserved.
     */
    @Synchronized
    fun recordHealthFailover(
        subscriptionId: String,
        profileId: String,
        failedKey: String?,
        successKey: String,
        nowMs: Long,
        failedKeys: List<String> = emptyList(),
    ): Boolean {
        syncDynamicPolicy()
        if (!profileMatches(profileId) || !stateAlive(subscriptionId)) return false
        val snapshot = stateStore.loadSchedulerSnapshot(subscriptionId, profileId)
            ?: SchedulerSnapshot.create(subscriptionId, profileId, nowMs)
        if (snapshot.activeNodeKey == null && snapshot.candidates.isEmpty()) {
            hydrateFromLegacySnapshot(snapshot, subscriptionId, profileId)
        }
        if (snapshot.candidates[successKey] == null) {
            // Seed/legacy pools may contain a node that was never hydrated into this snapshot.
            val node = store.loadProfilePool(subscriptionId, profileId)?.nodes
                ?.firstOrNull { it.uniqueKey() == successKey }
                ?: store.loadNodeCatalog(subscriptionId).nodes.firstOrNull { it.uniqueKey() == successKey }
                ?: return false
            snapshot.candidates[successKey] = NodeCandidateState(
                node = node,
                nodeKey = successKey,
                source = NodeSource.HISTORICAL,
            )
        }
        val previous = failedKey ?: snapshot.activeNodeKey
        if (previous != null && previous != snapshot.activeNodeKey) {
            snapshot.activeNodeKey = previous
        }
        snapshot.ownerSessionId = sessionId
        snapshot.manualNodeKey = store.getManualNodeKey(subscriptionId)
        val failedCandidateKeys = (failedKeys + listOfNotNull(previous)).filter { it != successKey }.distinct()
        val wasQuarantinedBefore = failedCandidateKeys.associateWith { key ->
            snapshot.candidates[key]?.isQuarantined(nowMs) == true
        }
        engine.recordFailoverResult(snapshot, successKey, true, nowMs)
        // Quarantine every failed node from a multi-step fallback so buildPool cannot re-add an
        // intermediate failure once the platform demotes it from the persisted pool.
        val extraFailed = failedCandidateKeys.filter { it != previous }
        val newlyQuarantined = LinkedHashSet<String>()
        if (previous != null && wasQuarantinedBefore[previous] != true) {
            val pc = snapshot.candidates[previous]
            if (pc != null && pc.isQuarantined(nowMs)) newlyQuarantined.add(previous)
        }
        for (key in extraFailed) {
            val c = snapshot.candidates[key] ?: continue
            if (!c.isQuarantined(nowMs)) {
                c.lastQuarantineReason = "health_failover"
                c.lastQuarantineLowStreak = c.lowStreak
                c.lastQuarantineFailStreak = c.failStreak
                c.quarantineUntilMs = maxOf(c.quarantineUntilMs, nowMs + policy.quarantineInitialMs)
                c.quarantineCount += 1
                if (wasQuarantinedBefore[key] != true) newlyQuarantined.add(key)
            }
            c.retestAfterMs = nowMs
            snapshot.admittedKeys.remove(key)
            snapshot.screenedPending.remove(key)
            c.admittedInCycle = false
        }
        for (key in newlyQuarantined) {
            val c = snapshot.candidates[key] ?: continue
            if (c.isQuarantined(nowMs)) {
                emitQuarantineTransition(
                    key, c.node.name, wasActiveQuarantine = false, hadQurantineMarker = false,
                    candidate = c, nowMs = nowMs,
                )
            }
        }
        snapshot.state = SchedulerState.PROBING
        snapshot.holdReason = null
        enqueueBestChallenger(snapshot, nowMs)
        val pool = buildPool(snapshot, subscriptionId, profileId, nowMs)
        if (pool.nodes.isNotEmpty()) {
            savePoolAndScores(snapshot, pool, subscriptionId, profileId)
            runtime.syncActivePool(subscriptionId, profileId, pool)
        }
        stateStore.saveSchedulerSnapshot(snapshot)
        publishActiveMetrics(snapshot, profileId, successKey)
        emit(
            "scheduler-events/1", "failover_result",
            mapOf(
                "result" to "ACCEPTED",
                "fromNodeId" to previous?.let { DiagnosticsPrivacy.stableShortHash(it) }.orEmpty(),
                "toNodeId" to DiagnosticsPrivacy.stableShortHash(successKey),
                "failedCount" to failedCandidateKeys.size,
            ),
        )
        return true
    }

    /**
     * After an emergency failover to a weaker/stale pool member, immediately keep the best
     * non-quarantined eligible challenger queued so the next slot can re-confirm it instead of
     * leaving a faster routine-scored candidate idle until the 2h sample TTL.
     */
    private fun enqueueBestChallenger(snapshot: SchedulerSnapshot, nowMs: Long) {
        if (!store.loadAutoSelect()) return
        val activeKey = snapshot.activeNodeKey ?: return
        val active = snapshot.candidates[activeKey]
        val activeScore = active?.lastDecisionScore ?: 0.0
        val activeSpeed = active?.lastDecisionSpeedMbps?.takeIf { it > 0.0 }
            ?: active?.confirmSpeedMbps
            ?: active?.routineMedianSpeedMbps?.takeIf { it > 0.0 }
            ?: 0.0
        fun usableSpeed(c: NodeCandidateState): Double =
            c.lastDecisionSpeedMbps.takeIf { it > 0.0 }
                ?: c.confirmSpeedMbps
                ?: c.routineMedianSpeedMbps.takeIf { it > 0.0 }
                ?: c.lastDecisionSpeedMbps
        fun qualityUsable(c: NodeCandidateState): Boolean =
            c.confirmEligible || c.routineEligible || c.provisional || c.lastEligible
        val challenger = snapshot.candidates.values
            .filter { c ->
                if (c.nodeKey == activeKey || c.quarantineUntilMs != 0L || c.isQuarantined(nowMs)) {
                    return@filter false
                }
                if (c.lastTestedAtMs <= 0L || nowMs - c.lastTestedAtMs > policy.nodeSampleTtlMs) {
                    return@filter false
                }
                if (!qualityUsable(c)) return@filter false
                val speed = usableSpeed(c)
                if (speed <= 0.0) return@filter false
                val score = c.confirmScore?.takeIf { it > 0.0 } ?: c.routineScore
                val scoreBetter = score > activeScore + policy.switchMargin
                val speedBetter = if (activeSpeed <= 0.0) {
                    speed >= policy.bootstrapMinSpeedMbps
                } else {
                    speed >= activeSpeed * policy.speedRatioThreshold
                }
                scoreBetter || speedBetter
            }
            .maxByOrNull { c ->
                (c.confirmScore?.takeIf { it > 0.0 } ?: c.routineScore) * 1000.0 + usableSpeed(c)
            }
            ?: return
        snapshot.screenedPending.remove(challenger.nodeKey)
        snapshot.screenedPending.add(0, challenger.nodeKey)
        snapshot.admittedKeys.remove(challenger.nodeKey)
        snapshot.admittedKeys.add(0, challenger.nodeKey)
        while (snapshot.admittedKeys.size > policy.newQueueMax) {
            snapshot.admittedKeys.removeAt(snapshot.admittedKeys.size - 1)
        }
        for (c in snapshot.candidates.values) {
            c.admittedInCycle = c.nodeKey in snapshot.admittedKeys
        }
        challenger.retestAfterMs = nowMs
        emit(
            "scheduler-events/1", "challenger_enqueued",
            mapOf(
                "nodeId" to DiagnosticsPrivacy.stableShortHash(challenger.nodeKey),
                "nodeName" to challenger.node.name,
                "routineScore" to challenger.routineScore,
                "routineSpeedMbps" to challenger.routineMedianSpeedMbps,
                "confirmScore" to challenger.confirmScore,
                "activeScore" to activeScore,
                "reason" to "post_failover",
            ),
        )
    }

    /**
     * Records a user-selected node switch in the scheduler snapshot: invalidates the current
     * slot token, bumps selectionVersion, preserves the manual lock, and starts the dwell period.
     */
    @Synchronized
    fun recordManualSwitch(
        subscriptionId: String,
        profileId: String,
        nodeKey: String,
        nowMs: Long,
    ): Boolean {
        syncDynamicPolicy()
        if (!profileMatches(profileId) || !stateAlive(subscriptionId)) return false
        val snapshot = stateStore.loadSchedulerSnapshot(subscriptionId, profileId)
            ?: SchedulerSnapshot.create(subscriptionId, profileId, nowMs)
        if (snapshot.activeNodeKey == null && snapshot.candidates.isEmpty()) {
            hydrateFromLegacySnapshot(snapshot, subscriptionId, profileId)
        }
        var candidate = snapshot.candidates[nodeKey]
        if (candidate == null) {
            val node = store.loadNodeCatalog(subscriptionId).nodes.firstOrNull { it.uniqueKey() == nodeKey }
                ?: return false
            candidate = NodeCandidateState(node = node, nodeKey = nodeKey, source = NodeSource.HISTORICAL)
            snapshot.candidates[nodeKey] = candidate
        }
        activeSignal?.cancel()
        snapshot.ownerSessionId = sessionId
        snapshot.activeNodeKey = nodeKey
        snapshot.manualNodeKey = store.getManualNodeKey(subscriptionId)
        if (store.loadAutoSelect()) snapshot.autoSelectedNodeKey = nodeKey
        snapshot.selectionVersion += 1
        candidate.lastSwitchSuccessAtMs = nowMs
        candidate.lastSwitchFailureAtMs = 0L
        candidate.switchFailureCount = 0
        candidate.switchCooldownUntilMs = 0L
        snapshot.inFlight = null
        snapshot.lastUpdatedAtMs = nowMs
        val pool = buildPool(snapshot, subscriptionId, profileId, nowMs)
        if (pool.nodes.isNotEmpty()) {
            savePoolAndScores(snapshot, pool, subscriptionId, profileId)
            runtime.syncActivePool(subscriptionId, profileId, pool)
        }
        stateStore.saveSchedulerSnapshot(snapshot)
        publishActiveMetrics(snapshot, profileId, nodeKey)
        emit(
            "scheduler-events/1", "manual_switch",
            mapOf("nodeId" to DiagnosticsPrivacy.stableShortHash(nodeKey), "nodeName" to candidate.node.name),
        )
        return true
    }

    private fun profileMatches(expectedProfileId: String): Boolean {
        val resolution = store.currentProfileResolution()
        return resolution is ProfileResolution.Resolved && resolution.profileId == expectedProfileId
    }

    private fun recoverAbandonedSlot(
        snapshot: SchedulerSnapshot,
        nowMs: Long,
        bootId: String,
        phase: String,
    ) {
        val slot = snapshot.inFlight ?: return
        val sameOwner = snapshot.ownerSessionId == sessionId &&
            (bootId.isEmpty() || snapshot.ownerBootId == bootId)
        val reason = if (sameOwner) "abandoned_slot" else "process_or_boot_changed"
        snapshot.inFlight = null
        // Do not charge the node, do not consume a warmup slot, and do not catch up missed slots:
        // schedule the next slot forward from now.
        snapshot.nextSlotDueAtMs = nowMs + policy.slotOverflowGuardMs
        snapshot.lastUpdatedAtMs = nowMs
        emit(
            "scheduler-events/1", "slot_recovered_abandoned",
            mapOf(
                "slotId" to slot.slotId,
                "nodeId" to DiagnosticsPrivacy.stableShortHash(slot.nodeKey),
                "reason" to reason,
                "phase" to phase,
                "discardedOutcome" to SampleOutcome.DISCARDED_ABORTED.name,
                "nextSlotDueAtMs" to snapshot.nextSlotDueAtMs,
            ),
        )
    }

    private fun runBootstrap(input: SchedulerTickInput, snapshot: SchedulerSnapshot): SchedulerTickResult {
        lastLoadedSnapshot = snapshot
        val sub = store.loadSubscription(input.subscriptionId)
            ?: run {
                publishTaskCompleted("更新失败：未找到订阅", snapshot)
                return SchedulerTickResult("failed", message = "未找到订阅")
            }
        if ((input.isRoaming && !policy.bootstrapAllowedOnRoaming) ||
            (input.isMetered && !policy.bootstrapAllowedOnMetered)
        ) {
            publishTaskCompleted("当前网络下已暂停节点测速", snapshot)
            return SchedulerTickResult("failed", message = "当前网络下已暂停节点测速")
        }
        val prefs = preferencesProvider()
        val bootstrapEpoch = stateStore.subscriptionEpoch(input.subscriptionId)
        applyConfigFingerprint(snapshot, prefs, input.nowWallMs)
        publishTaskRunning("正在拉取订阅（首次连接）...", snapshot)
        emit(
            "scheduler-events/1", "bootstrap_started",
            mapOf(
                "connected" to input.connected,
                "isMetered" to input.isMetered,
                "isRoaming" to input.isRoaming,
                "candidateCount" to snapshot.candidates.size,
            ),
        )
        val fetched = try {
            subscriptionServiceFactory().refresh(sub, 1)
        } catch (t: Throwable) {
            val message = "拉取订阅失败：${t.message ?: t.javaClass.simpleName}"
            publishTaskCompleted("更新失败：$message", snapshot)
            return SchedulerTickResult("failed", message = message)
        }
        if (!stateAlive(input.subscriptionId)) return deletedResult(snapshot, input.subscriptionId, input.profileId)
        if (stateStore.subscriptionEpoch(input.subscriptionId) != bootstrapEpoch) {
            return staleEpochResult(snapshot, input.subscriptionId, input.profileId)
        }
        val catalog = store.loadNodeCatalog(input.subscriptionId)
        val merged = NodeCatalog.merge(catalog, fetched.pool, protectKeys = setOfNotNull(snapshot.activeNodeKey, snapshot.manualNodeKey, snapshot.lastGoodNodeKey))
        store.saveNodeCatalog(input.subscriptionId, merged)
        if (policy.relativeTop8Enabled) {
            snapshot.latestFetchedKeys = fetched.pool.nodes.map { it.uniqueKey() }.distinct().toMutableList()
        }
        // Keep the scheduler snapshot's manual lock aligned with persisted preferences if the
        // user cleared or changed the manual key outside the node-switch path.
        val manualKey = store.getManualNodeKey(input.subscriptionId)
        snapshot.manualNodeKey = manualKey
        store.getAutoSelectedNodeKey(input.subscriptionId)?.let { snapshot.autoSelectedNodeKey = it }
        val autoSelect = store.loadAutoSelect()
        engine.ensureBudgetDay(snapshot, input.nowWallMs, input.nowElapsedMs, input.localDayKey, input.bootId)
        val bootstrapScope = if (policy.relativeTop8Enabled) {
            resolveCandidateScope(snapshot, input.subscriptionId, input.profileId, fetched.pool.nodes)
        } else null
        bootstrapScope?.let { engine.pruneHistoricalCandidates(snapshot, it.keys) }
        val bootstrapUniverse = if (bootstrapScope != null) {
            (fetched.pool.nodes + bootstrapScope.nodes).distinctBy { it.uniqueKey() }
        } else {
            merged.nodes
        }
        val selected = engine.selectCandidatesForScreening(
            snapshot, bootstrapUniverse, input.nowWallMs, policy.batchFetchMaxNodes,
            forceRefresh = input.manualRefresh,
        )
        val candidates = if (!autoSelect && manualKey != null) {
            selected.sortedByDescending { it.uniqueKey() == manualKey }
        } else selected
        if (candidates.isEmpty()) {
            stateStore.saveSchedulerSnapshot(snapshot)
            publishTaskCompleted("更新失败：订阅没有可用节点", snapshot)
            return SchedulerTickResult("failed", message = "订阅没有可用节点")
        }
        val singleReserve = policy.routineSampleBytes + policy.requestOverheadBytes * 2L + policy.latencyReserveBytes
        val screenPlusSingleReserve = policy.screenReserveBytes + singleReserve
        if (sub.quotaLimited && !engine.canAfford(
                snapshot,
                quotaLimited = true,
                dailyBudgetMb = sub.dailyTestBudgetMb,
                reserveBytes = screenPlusSingleReserve,
                nowWallMs = input.nowWallMs,
                nowElapsedMs = input.nowElapsedMs,
                localDayKey = input.localDayKey,
                bootId = input.bootId,
            )
        ) {
            emit("scheduler-events/1", "bootstrap_failed", mapOf("reason" to "budget"))
            stateStore.saveSchedulerSnapshot(snapshot)
            publishTaskCompleted("更新失败：今日测试预算不足，已保留缓存节点", snapshot)
            return SchedulerTickResult("failed", message = "今日测试预算不足，已保留缓存节点")
        }
        publishTaskRunning("正在延迟筛选 ${candidates.size} 个节点（首次连接）...", snapshot)
        val screening = runScreeningPhase(candidates, prefs, phase = "bootstrap_screen")
        if (!screening.started) {
            val error = screening.errorClass ?: "unknown"
            emit("scheduler-events/1", "bootstrap_failed", mapOf("reason" to "screen_core", "error" to error))
            stateStore.saveSchedulerSnapshot(snapshot)
            publishTaskCompleted("筛选核心启动失败：$error", snapshot)
            return SchedulerTickResult("failed", message = "筛选核心启动失败：$error")
        }
        val latencies = screening.latencies
        repeat(screening.probeStartedCount) {
            engine.chargeBudget(
                snapshot, 0L, wasRequestSent = true,
                nowWallMs = input.nowWallMs, nowElapsedMs = input.nowElapsedMs,
                localDayKey = input.localDayKey, bootId = input.bootId,
            )
        }
        engine.applyScreening(
            snapshot, candidates, latencies, input.nowWallMs,
            scopeKeys = bootstrapScope?.keys,
        )
        engine.promoteNewQueue(
            snapshot, snapshot.activeNodeKey, input.nowWallMs,
            scopeKeys = bootstrapScope?.keys,
        )
        val waveLimit = (if (input.isRoaming) 1 else policy.bootstrapWaveSize).coerceAtLeast(1)
        var probeNodes = snapshot.admittedKeys.mapNotNull { snapshot.candidates[it]?.node }
        if (probeNodes.isEmpty() && input.manualRefresh) {
            // Single-node subscriptions exclude the active node from the new queue, so a manual
            // refresh still re-probes it instead of reporting that no node is usable.
            val activeKey = snapshot.activeNodeKey
            if (activeKey != null) {
                val activeNode = snapshot.candidates[activeKey]?.node
                    ?: merged.nodes.firstOrNull { it.uniqueKey() == activeKey }
                if (activeNode != null) probeNodes = listOf(activeNode)
            }
        }
        if (probeNodes.isEmpty()) {
            stateStore.saveSchedulerSnapshot(snapshot)
            publishTaskCompleted("节点延迟筛选后均不可用", snapshot)
            return SchedulerTickResult("failed", message = "节点延迟筛选后均不可用")
        }
        if (sub.quotaLimited && !engine.canAfford(
                snapshot,
                quotaLimited = true,
                dailyBudgetMb = sub.dailyTestBudgetMb,
                reserveBytes = singleReserve,
                nowWallMs = input.nowWallMs,
                nowElapsedMs = input.nowElapsedMs,
                localDayKey = input.localDayKey,
                bootId = input.bootId,
            )
        ) {
            emit("scheduler-events/1", "bootstrap_failed", mapOf("reason" to "budget_after_screen"))
            stateStore.saveSchedulerSnapshot(snapshot)
            publishTaskCompleted("更新失败：今日测试预算不足，已保留缓存节点", snapshot)
            return SchedulerTickResult("failed", message = "今日测试预算不足，已保留缓存节点")
        }
        if (policy.relativeTop8Enabled) {
            val maxNodes = policy.bootstrapAllSlowMaxNodes
                .coerceAtMost(policy.newQueueMax)
                .coerceAtLeast(1)
            probeNodes = probeNodes.take(maxNodes)
        }
        val results = LinkedHashMap<String, ProbeResult>()
        val chargedResultKeys = HashSet<String>()
        var cancelledExternally = false
        var coreFailures = 0
        var consecutiveCoreFailures = 0
        var budgetStopped = false
        val totalPlanned = probeNodes.size
        val waves = probeNodes.chunked(waveLimit)
        val plannedWaves = waves.size
        val overallDeadlineNs = if (policy.relativeTop8Enabled) {
            System.nanoTime() + policy.bootstrapAllSlowBudgetMs * 1_000_000L
        } else Long.MAX_VALUE
        var completedWaves = 0
        var budgetExhausted = false
        var earlyStopSucceeded = false
        var bootstrapPartial = false
        for ((waveIndex, wave) in waves.withIndex()) {
            if (!stateAlive(input.subscriptionId)) return deletedResult(snapshot, input.subscriptionId, input.profileId)
            if (stateStore.subscriptionEpoch(input.subscriptionId) != bootstrapEpoch) {
                return staleEpochResult(snapshot, input.subscriptionId, input.profileId)
            }
            if (!profileMatches(input.profileId)) {
                stateStore.saveSchedulerSnapshot(snapshot)
                publishTaskCompleted("网络已切换，更新已取消", snapshot)
                return SchedulerTickResult("profile_mismatch", message = "网络已切换，更新已取消")
            }
            if (policy.relativeTop8Enabled && overallDeadlineNs - System.nanoTime() <= 0L) {
                budgetExhausted = true
                bootstrapPartial = true
                break
            }
            var waveNodes = wave
            var waveConcurrency = if (waveNodes.size == 1 || input.isRoaming || input.connected) {
                1
            } else {
                policy.bootstrapWaveConcurrency
            }
            if (sub.quotaLimited) {
                fun waveReserve(nodes: Int): Long = if (nodes > 1) {
                    nodes.toLong() * (policy.routineSampleBytes + policy.requestOverheadBytes * 2L)
                } else {
                    singleReserve
                }
                while (waveNodes.isNotEmpty() && !engine.canAfford(
                        snapshot,
                        quotaLimited = true,
                        dailyBudgetMb = sub.dailyTestBudgetMb,
                        reserveBytes = waveReserve(waveNodes.size),
                        nowWallMs = input.nowWallMs,
                        nowElapsedMs = input.nowElapsedMs,
                        localDayKey = input.localDayKey,
                        bootId = input.bootId,
                    )
                ) {
                    waveNodes = waveNodes.dropLast(1)
                }
                if (waveNodes.isEmpty()) {
                    budgetStopped = true
                    break
                }
                if (waveNodes.size < wave.size) {
                    waveConcurrency = 1
                    emit(
                        "scheduler-events/1", "bootstrap_wave",
                        mapOf("wave" to waveIndex + 1, "degraded" to "single_route"),
                    )
                }
            }
            val signal = CancellationSignal()
            activeSignal = signal
            publishTaskRunning("正在测速 ${waveNodes.joinToString("、") { it.name }}（首次连接）...", snapshot)
            emit(
                "scheduler-events/1", "bootstrap_wave",
                mapOf(
                    "wave" to waveIndex + 1,
                    "waveCount" to waves.size,
                    "nodeCount" to waveNodes.size,
                    "concurrency" to waveConcurrency,
                ),
            )
            val bootstrapCoreMs = System.nanoTime() / 1_000_000L
            emitProbeCore("probe_core_started", "bootstrap", waveNodes.size, bootstrapCoreMs)
            val session = try {
                probeFactory.open(waveNodes, probePreferences(prefs))
            } catch (t: Throwable) {
                if (activeSignal === signal) activeSignal = null
                coreFailures += 1
                consecutiveCoreFailures += 1
                emit(
                    "scheduler-events/1", "probe_core_failed",
                    mapOf(
                        "phase" to "bootstrap", "error" to errorDetail(t),
                        "errorClass" to t.javaClass.simpleName, "nodeCount" to waveNodes.size,
                        "wave" to waveIndex + 1, "consecutiveFailures" to consecutiveCoreFailures,
                    ),
                )
                emitProbeCore("probe_core_closed", "bootstrap", waveNodes.size, bootstrapCoreMs, errorDetail(t))
                if (consecutiveCoreFailures >= 2) break else continue
            }
            consecutiveCoreFailures = 0
            var waveEarlyStopped = false
            var waveFoundUsable = false
            var waveBudgetCut = false
            var waveCompleted = false
            val earlyStopSpeed = if (policy.relativeTop8Enabled) {
                policy.bootstrapEarlyStopSpeedMbps
            } else {
                policy.bootstrapMinSpeedMbps
            }
            try {
                val pool = Executors.newFixedThreadPool(minOf(waveConcurrency, waveNodes.size.coerceAtLeast(1))) { r ->
                    Thread(r, "vapk-bootstrap").apply { isDaemon = true }
                }
                try {
                    val completion = ExecutorCompletionService<Pair<String, ProbeResult?>>(pool)
                    val futures = waveNodes.map { node ->
                        completion.submit(Callable {
                            val res = runCatching {
                                session.probeRoutineBootstrap(node, signal, policy.bootstrapSampleTimeoutMs)
                            }.getOrNull()
                            node.uniqueKey() to res
                        })
                    }
                    val waveDeadlineNs = System.nanoTime() + policy.probeWindowMaxMs * 1_000_000L
                    val deadlineNanos = if (policy.relativeTop8Enabled) {
                        minOf(waveDeadlineNs, overallDeadlineNs)
                    } else waveDeadlineNs
                    var completed = 0
                    while (completed < waveNodes.size) {
                        val remainingNs = deadlineNanos - System.nanoTime()
                        if (remainingNs <= 0L) {
                            if (policy.relativeTop8Enabled && overallDeadlineNs - System.nanoTime() <= 0L) {
                                waveBudgetCut = true
                                budgetExhausted = true
                                bootstrapPartial = true
                                signal.cancel()
                            }
                            break
                        }
                        val future = runCatching { completion.poll(remainingNs, TimeUnit.NANOSECONDS) }.getOrNull()
                        if (future == null) {
                            if (policy.relativeTop8Enabled && overallDeadlineNs - System.nanoTime() <= 0L) {
                                waveBudgetCut = true
                                budgetExhausted = true
                                bootstrapPartial = true
                                signal.cancel()
                            }
                            break
                        }
                        completed += 1
                        val pair = runCatching { future.get() }.getOrNull() ?: continue
                        val res = pair.second ?: continue
                        results[pair.first] = res
                        if (res.complete && res.score.speedMbps >= earlyStopSpeed) {
                            // First-connection priority: reuse completed results, cancel rest of wave
                            // and let steady WARMUP handle remaining candidates.
                            waveEarlyStopped = true
                            waveFoundUsable = true
                            signal.cancel()
                            break
                        }
                    }
                    waveCompleted = completed == waveNodes.size && !waveBudgetCut && !waveEarlyStopped
                    if (waveEarlyStopped || waveBudgetCut) futures.forEach { it.cancel(true) }
                } finally {
                    pool.shutdownNow()
                    runCatching { pool.awaitTermination(2, TimeUnit.SECONDS) }
                }
            } finally {
                runCatching { session.close() }
                emitProbeCore("probe_core_closed", "bootstrap", waveNodes.size, bootstrapCoreMs)
                if (activeSignal === signal) activeSignal = null
            }
            if (waveCompleted) completedWaves++
            if (waveEarlyStopped) earlyStopSucceeded = true
            // Charge this wave's actual probe bytes before checking budget for the next wave.
            for ((resultKey, result) in results) {
                if (chargedResultKeys.add(resultKey)) {
                    chargeProbeResult(snapshot, result, input)
                }
            }
            if (signal.isCancelled && !waveEarlyStopped && !waveBudgetCut) {
                cancelledExternally = true
                break
            }
            if (waveBudgetCut) break
            if (waveFoundUsable) break
        }
        if (policy.relativeTop8Enabled && !earlyStopSucceeded &&
            (budgetExhausted || budgetStopped || completedWaves < plannedWaves || results.size < totalPlanned)
        ) {
            bootstrapPartial = true
        }
        if (cancelledExternally) {
            stateStore.saveSchedulerSnapshot(snapshot)
            publishTaskCompleted("更新已取消", snapshot)
            return SchedulerTickResult("cancelled", message = "已取消")
        }
        if (results.isEmpty() && coreFailures > 0) {
            stateStore.saveSchedulerSnapshot(snapshot)
            val message = "测速核心启动失败（已尝试 $coreFailures 次）"
            publishTaskCompleted(message, snapshot)
            return SchedulerTickResult("failed", message = message)
        }
        if (results.isEmpty() && budgetStopped) {
            stateStore.saveSchedulerSnapshot(snapshot)
            publishTaskCompleted("更新失败：今日测试预算不足，已保留缓存节点", snapshot)
            return SchedulerTickResult("failed", message = "今日测试预算不足，已保留缓存节点")
        }
        var best: Pair<String, ProbeResult>? = null
        for ((key, res) in results) {
            val cand = snapshot.candidates[key] ?: continue
            if (chargedResultKeys.add(key)) chargeProbeResult(snapshot, res, input)
            val token = snapshot.slotCounter + 1L
            snapshot.slotCounter = token
            val slotId = "boot-$token"
            snapshot.inFlight = InFlightSlot(
                slotId = slotId, nodeKey = key, token = token,
                kind = SampleKind.ROUTINE, role = SlotRole.NEW,
                startedAtMs = input.nowWallMs, generation = snapshot.profileGeneration,
                slotIntervalMs = policy.slotIntervalMs, isNewQueue = true,
            )
            val plan = SlotPlan(slotId, key, cand.node.name, SlotRole.NEW, SampleKind.ROUTINE, token, input.nowWallMs, policy.slotIntervalMs)
            val sample = toSample(snapshot, plan, res, SampleKind.ROUTINE, policy.routineSampleBytes, cand, input.nowWallMs)
            engine.recordSample(
                snapshot, sample, input.nowWallMs, input.nowElapsedMs, 0L,
                canAffordConfirm = false, currentHealthy = true, autoSelect = autoSelect,
                scopeKeys = bootstrapScope?.keys,
            )
            if (snapshot.inFlight != null) engine.completeSlot(snapshot, input.nowWallMs, 0L)
            if (!policy.relativeTop8Enabled && res.complete && res.score.speedMbps >= policy.bootstrapMinSpeedMbps) {
                if (best == null || res.score.speedMbps > best.second.score.speedMbps) {
                    best = key to res
                }
            }
        }
        val scannedCount = results.values.count { it.complete }
        val firstHandKeys = results.keys.toList()
        val qualityUsableCount = if (policy.relativeTop8Enabled) {
            firstHandKeys.count { key ->
                snapshot.candidates[key]?.let {
                    it.quarantineUntilMs == 0L && results[key]?.complete == true &&
                        engine.isQualityUsable(it, input.nowWallMs)
                } == true
            }
        } else 0
        val degradedUsableCount = if (policy.relativeTop8Enabled) {
            firstHandKeys.count { key ->
                snapshot.candidates[key]?.let {
                    it.quarantineUntilMs == 0L && results[key]?.complete == true &&
                        engine.isDegradedUsable(it, input.nowWallMs)
                } == true
            }
        } else 0
        val degradedModeUsed = policy.relativeTop8Enabled &&
            qualityUsableCount == 0 && degradedUsableCount > 0
        val relativeBest: Pair<String, ProbeResult>? = if (policy.relativeTop8Enabled) {
            val modeKeys = firstHandKeys.filter { key ->
                val c = snapshot.candidates[key] ?: return@filter false
                if (c.quarantineUntilMs != 0L || results[key]?.complete != true) return@filter false
                val q = engine.isQualityUsable(c, input.nowWallMs)
                val d = engine.isDegradedUsable(c, input.nowWallMs)
                if (degradedModeUsed) d else q
            }
            val bestKey = modeKeys.maxWithOrNull(
                compareBy<String> { snapshot.candidates[it]?.rankingSpeedMbps ?: 0.0 }
                    .thenBy { results[it]?.score?.speedMbps ?: 0.0 },
            )
            bestKey?.let { key -> results[key]?.let { res -> key to res } }
        } else null
        val manualChoice = if (!autoSelect && manualKey != null) {
            if (policy.relativeTop8Enabled) {
                val res = results[manualKey]
                val mc = snapshot.candidates[manualKey]
                val usable = res?.complete == true && mc != null && mc.quarantineUntilMs == 0L &&
                    (engine.isQualityUsable(mc, input.nowWallMs) ||
                        engine.isDegradedUsable(mc, input.nowWallMs))
                if (usable) manualKey to res!! else null
            } else {
                results[manualKey]?.takeIf { it.complete && it.score.speedMbps >= policy.bootstrapMinSpeedMbps }?.let { manualKey to it }
            }
        } else null
        val budgetLimited = budgetStopped || budgetExhausted
        val chosen = (if (policy.relativeTop8Enabled) manualChoice ?: relativeBest else manualChoice ?: best) ?: run {
            stateStore.saveSchedulerSnapshot(snapshot)
            val message = if (budgetLimited) "今日测试预算不足，已保留缓存节点" else "本轮未找到可用节点"
            emit(
                "scheduler-events/1", "bootstrap_failed",
                mapOf(
                    "reason" to if (budgetLimited) "budget" else "no_usable_candidate",
                    "bootstrapPartial" to bootstrapPartial,
                    "bootstrap_partial" to bootstrapPartial,
                    "scannedCount" to scannedCount,
                    "totalPlanned" to totalPlanned,
                    "completedWaves" to completedWaves,
                    "plannedWaves" to plannedWaves,
                    "budgetExhausted" to budgetExhausted,
                    "qualityUsableCount" to qualityUsableCount,
                    "degradedUsableCount" to degradedUsableCount,
                    "degradedMode" to degradedModeUsed,
                ),
            )
            publishTaskCompleted(message, snapshot)
            return SchedulerTickResult("failed", message = message)
        }
        val bestCand = snapshot.candidates[chosen.first]
        if (policy.relativeTop8Enabled) {
            engine.updateActiveRef(
                snapshot, chosen.second.score.speedMbps, input.nowWallMs, ActiveRefSource.ROUTINE,
            )
        }
        snapshot.activeNodeKey = chosen.first
        snapshot.autoSelectedNodeKey = chosen.first
        snapshot.lastGoodNodeKey = chosen.first
        snapshot.warmupSlotsRemaining = if (policy.warmupAccelerationEnabled) policy.warmupSlotCount else 0
        snapshot.state = if (snapshot.warmupSlotsRemaining > 0) SchedulerState.WARMUP else SchedulerState.PROBING
        snapshot.nextSlotDueAtMs = input.nowWallMs + policy.slotIntervalMs
        snapshot.lastFetchStartedAtMs = input.nowWallMs
        bestCand?.source = NodeSource.ACTIVE
        if (!stateAlive(input.subscriptionId)) return deletedResult(snapshot, input.subscriptionId, input.profileId)
        if (stateStore.subscriptionEpoch(input.subscriptionId) != bootstrapEpoch) {
            return staleEpochResult(snapshot, input.subscriptionId, input.profileId)
        }
        if (!profileMatches(input.profileId)) {
            stateStore.saveSchedulerSnapshot(snapshot)
            publishTaskCompleted("网络已切换，更新已取消", snapshot)
            return SchedulerTickResult("profile_mismatch", message = "网络已切换，更新已取消")
        }
        val pool = buildPool(snapshot, input.subscriptionId, input.profileId, input.nowWallMs, allowRoutineEntries = true)
        savePoolAndScores(snapshot, pool, input.subscriptionId, input.profileId)
        store.setProfileLastUpdate(input.subscriptionId, input.profileId, input.nowWallMs)
        var switched = false
        if (profileMatches(input.profileId) && runtime.isConnectedTo(input.subscriptionId)) {
            val ok = runCatching {
                runtime.switchToNode(input.subscriptionId, input.profileId, pool, chosen.first)
            }.getOrDefault(false)
            if (ok) {
                switched = true
                runtime.syncActivePool(input.subscriptionId, input.profileId, pool)
            }
        }
        publishActiveMetrics(snapshot, input.profileId, snapshot.activeNodeKey ?: chosen.first)
        stateStore.saveSchedulerSnapshot(snapshot)
        emit(
            "scheduler-events/1", "bootstrap_connected",
            mapOf(
                "switched" to switched,
                "nodeId" to DiagnosticsPrivacy.stableShortHash(chosen.first),
                "nodeName" to (bestCand?.node?.name ?: ""),
                "speedMbps" to chosen.second.score.speedMbps,
                "bytesRead" to chosen.second.bytesRead,
                "bootstrapPartial" to bootstrapPartial,
                "bootstrap_partial" to bootstrapPartial,
                "scannedCount" to scannedCount,
                "totalPlanned" to totalPlanned,
                "completedWaves" to completedWaves,
                "plannedWaves" to plannedWaves,
                "budgetExhausted" to budgetExhausted,
                "qualityUsableCount" to qualityUsableCount,
                "degradedUsableCount" to degradedUsableCount,
                "degradedMode" to degradedModeUsed,
            ),
        )
        if (bootstrapPartial) {
            emit(
                "scheduler-events/1", "bootstrap_partial",
                mapOf(
                    "scannedCount" to scannedCount,
                    "totalPlanned" to totalPlanned,
                    "completedWaves" to completedWaves,
                    "plannedWaves" to plannedWaves,
                    "budgetExhausted" to budgetExhausted,
                ),
            )
        }
        val completion = "已找到可用节点 ${bestCand?.node?.name ?: "-"}（${String.format(java.util.Locale.US, "%.1f", chosen.second.score.speedMbps)} Mbps）"
        publishTaskCompleted(completion, snapshot)
        return SchedulerTickResult(
            action = "bootstrap_ready",
            switched = switched,
            message = completion,
        )
    }

    private data class ScreeningProbeOutcome(
        val latencies: Map<String, Long?>,
        val started: Boolean,
        val errorClass: String? = null,
        val probeStartedCount: Int = 0,
    )

    private fun probePreferences(prefs: RefreshPreferences): RefreshPreferences = prefs.copy(
        latencySlotTimeoutMs = policy.latencySlotTimeoutMs,
        routineSampleBytes = policy.routineSampleBytes,
        routineTimeoutMs = policy.routineTimeoutMs,
        routineRetryTimeoutMs = policy.routineRetryTimeoutMs,
        confirmSampleBytes = policy.confirmSampleBytes,
        confirmTimeoutMs = policy.confirmTimeoutMs,
        deepSampleBytes = policy.deepSampleBytes,
        deepSampleTimeoutMs = policy.deepSampleTimeoutMs,
    )

    private fun runScreeningPhase(
        candidates: List<com.vapk.core.model.ProxyNode>,
        prefs: RefreshPreferences,
        phase: String = "bootstrap_screen",
    ): ScreeningProbeOutcome {
        val latencies = LinkedHashMap<String, Long?>()
        val signal = CancellationSignal()
        activeSignal = signal
        val coreStartedMs = System.nanoTime() / 1_000_000L
        emitProbeCore("probe_core_started", phase, candidates.size, coreStartedMs)
        val startedProbes = java.util.concurrent.atomic.AtomicInteger(0)
        val session = try {
            probeFactory.open(candidates, probePreferences(prefs))
        } catch (t: Throwable) {
            if (activeSignal === signal) activeSignal = null
            emit(
                "scheduler-events/1", "probe_core_failed",
                mapOf(
                    "phase" to phase, "error" to errorDetail(t),
                    "errorClass" to t.javaClass.simpleName, "nodeCount" to candidates.size,
                ),
            )
            emitProbeCore("probe_core_closed", phase, candidates.size, coreStartedMs, errorDetail(t))
            return ScreeningProbeOutcome(latencies, started = false, errorClass = t.javaClass.simpleName)
        }
        try {
            val concurrency = minOf(policy.screenConcurrency, candidates.size.coerceAtLeast(1))
            val pool = Executors.newFixedThreadPool(concurrency) { r ->
                Thread(r, "vapk-screen").apply { isDaemon = true }
            }
            try {
                val completion = ExecutorCompletionService<Pair<String, Long?>>(pool)
                // Collect in completion order (never in submission order) so one slow head node
                // cannot block already-finished candidates from being recorded before the deadline.
                val futures = candidates.map { node ->
                    completion.submit(Callable {
                        startedProbes.incrementAndGet()
                        val ms = runCatching {
                            session.probeLatencyForScreen(node, signal, policy.screenTimeoutMs)
                        }.getOrNull()
                        node.uniqueKey() to ms
                    })
                }
                // The wall budget must cover all waves of the configured per-request timeout;
                // otherwise a normal slow batch is cancelled mid-flight and reports timeouts even
                // though each probe was still inside its own timeout.
                val waves = ((candidates.size + concurrency - 1) / concurrency).coerceAtLeast(1)
                val wallBudgetMs = maxOf(
                    policy.screenWallDeadlineMs,
                    policy.screenTimeoutMs.coerceAtLeast(1L) * waves,
                )
                val deadlineNs = System.nanoTime() + wallBudgetMs * 1_000_000L
                var collected = 0
                while (collected < candidates.size) {
                    val remainingNs = deadlineNs - System.nanoTime()
                    if (remainingNs <= 0L) break
                    val future = runCatching { completion.poll(remainingNs, TimeUnit.NANOSECONDS) }.getOrNull() ?: break
                    collected++
                    val pair = runCatching { future.get() }.getOrNull() ?: continue
                    latencies[pair.first] = pair.second
                }
                if (collected < futures.size) {
                    signal.cancel()
                    futures.forEach { it.cancel(true) }
                }
            } finally {
                pool.shutdownNow()
            }
            return ScreeningProbeOutcome(
                latencies = latencies,
                started = true,
                probeStartedCount = startedProbes.get(),
            )
        } catch (t: Throwable) {
            emit(
                "scheduler-events/1", "screen_failed",
                mapOf("error" to errorDetail(t), "errorClass" to t.javaClass.simpleName),
            )
        } finally {
            runCatching { session.close() }
            emitProbeCore("probe_core_closed", phase, candidates.size, coreStartedMs)
            if (activeSignal === signal) activeSignal = null
        }
        return ScreeningProbeOutcome(latencies, started = true, probeStartedCount = startedProbes.get())
    }

    fun cancelCurrent(reason: String) {
        activeSignal?.cancel()
        if (reason == "network_lost" || reason == "network_unresolved" || reason == "vpn_stop" ||
            reason.startsWith("subscription_") || reason == "profile_changed"
        ) {
            stopDeepWindow(reason)
        }
        emit("scheduler-events/1", "slot_cancelled", mapOf("reason" to reason))
    }

    @Synchronized
    fun tick(input: SchedulerTickInput): SchedulerTickResult {
        syncDynamicPolicy()
        val sub = store.loadSubscription(input.subscriptionId)
            ?: return SchedulerTickResult("no_subscription", message = "subscription not found")
        if (!stateAlive(input.subscriptionId)) {
            stopDeepWindow("subscription_deleted")
            stateStore.deleteSchedulerSnapshot(input.subscriptionId, input.profileId)
            return SchedulerTickResult("subscription_deleted")
        }
        val tickEpoch = stateStore.subscriptionEpoch(input.subscriptionId)
        val snapshot = stateStore.loadSchedulerSnapshot(input.subscriptionId, input.profileId)
            ?: SchedulerSnapshot.create(input.subscriptionId, input.profileId, input.nowWallMs)
        if (snapshot.activeNodeKey == null && snapshot.candidates.isEmpty()) {
            hydrateFromLegacySnapshot(snapshot, input.subscriptionId, input.profileId)
        }
        if (policy.relativeTop8Enabled) {
            val scope = resolveCandidateScope(snapshot, input.subscriptionId, input.profileId)
            engine.pruneHistoricalCandidates(snapshot, scope.keys)
            for (c in snapshot.candidates.values) {
                engine.refreshCandidateQuality(c, input.nowWallMs)
            }
        }
        recoverAbandonedSlot(snapshot, input.nowWallMs, input.bootId, "tick")
        val resolution = store.currentProfileResolution()
        if (input.profileId == NetworkProfile.DEFAULT_PROFILE_ID && resolution !is ProfileResolution.Resolved) {
            stopDeepWindow("network_unresolved")
            return if (input.connected) {
                SchedulerTickResult("hold_network", message = "network profile unresolved")
            } else {
                SchedulerTickResult("idle_disconnected")
            }
        }
        snapshot.ownerSessionId = sessionId
        snapshot.ownerBootId = input.bootId
        snapshot.manualNodeKey = store.getManualNodeKey(input.subscriptionId)
        store.getAutoSelectedNodeKey(input.subscriptionId)?.let { snapshot.autoSelectedNodeKey = it }
        if (!input.connected) {
            stopDeepWindow("vpn_disconnected")
            transitionState(snapshot, SchedulerState.IDLE, null, input.nowWallMs, "disconnected")
            stateStore.saveSchedulerSnapshot(snapshot)
            publishTaskIdle(snapshot)
            return SchedulerTickResult("idle_disconnected")
        }
        if (resolution !is ProfileResolution.Resolved) {
            val wasPaused = snapshot.state == SchedulerState.PAUSED && snapshot.holdReason == HoldReason.NO_NETWORK
            stopDeepWindow("network_unresolved")
            transitionState(snapshot, SchedulerState.PAUSED, HoldReason.NO_NETWORK, input.nowWallMs, "network_unresolved")
            stateStore.saveSchedulerSnapshot(snapshot)
            emit(
                "scheduler-events/1", "network_hold",
                mapOf(
                    "resolution" to resolution.javaClass.simpleName,
                    "reason" to when (resolution) {
                        is ProfileResolution.NoNetwork -> resolution.reason.orEmpty()
                        is ProfileResolution.Failed -> resolution.reason.orEmpty()
                        else -> ""
                    },
                    "holdReason" to HoldReason.NO_NETWORK.name,
                ),
            )
            if (resolution is ProfileResolution.Failed) {
                emit("scheduler-events/1", "network_resolve_failed", mapOf("error" to (resolution.reason ?: "unknown")))
            }
            if (!wasPaused) {
                emit("scheduler-events/1", "paused", mapOf("holdReason" to HoldReason.NO_NETWORK.name))
            }
            publishTaskIdle(snapshot)
            return SchedulerTickResult("hold_network", message = "network profile unresolved")
        }
        if (resolution.profileId != input.profileId) {
            stopDeepWindow("profile_changed")
            stateStore.saveSchedulerSnapshot(snapshot)
            publishTaskIdle(snapshot)
            return SchedulerTickResult("profile_mismatch", message = "网络已切换，调度已暂停")
        }
        if (runtime.isConnectedTo(input.subscriptionId)) {
            runtime.activeNodeKey()?.let { liveActive ->
                if (liveActive != snapshot.activeNodeKey) {
                    snapshot.activeNodeKey = liveActive
                    snapshot.candidates[liveActive]?.source = NodeSource.ACTIVE
                }
            }
        }
        engine.ensureBudgetDay(snapshot, input.nowWallMs, input.nowElapsedMs, input.localDayKey, input.bootId)
        lastLoadedSnapshot = snapshot
        handleDeepWindow(input, sub)?.let { deepResult ->
            stateStore.saveSchedulerSnapshot(snapshot)
            return deepResult
        }
        if (input.isRoaming) {
            val wasPaused = snapshot.state == SchedulerState.PAUSED && snapshot.holdReason == HoldReason.ROAMING_LIMIT
            transitionState(snapshot, SchedulerState.PAUSED, HoldReason.ROAMING_LIMIT, input.nowWallMs, "roaming")
            stateStore.saveSchedulerSnapshot(snapshot)
            if (!wasPaused) {
                emit("scheduler-events/1", "paused", mapOf("holdReason" to HoldReason.ROAMING_LIMIT.name))
            }
            publishTaskIdle(snapshot)
            return SchedulerTickResult("hold_roaming")
        }
        if (snapshot.state == SchedulerState.PAUSED && snapshot.holdReason != HoldReason.USER_PAUSED) {
            val previousHold = snapshot.holdReason
            snapshot.holdReason = null
            snapshot.state = if (snapshot.activeNodeKey != null) SchedulerState.PROBING else SchedulerState.IDLE_NO_CANDIDATES
            emit("scheduler-events/1", "resumed", mapOf("previousHoldReason" to previousHold?.name.orEmpty()))
        }
        if (sub.quotaLimited && !engine.canAfford(
                snapshot,
                quotaLimited = true,
                dailyBudgetMb = sub.dailyTestBudgetMb,
                reserveBytes = 0L,
                nowWallMs = input.nowWallMs,
                nowElapsedMs = input.nowElapsedMs,
                localDayKey = input.localDayKey,
                bootId = input.bootId,
            )
        ) {
            val wasPaused = snapshot.state == SchedulerState.PAUSED && snapshot.holdReason == HoldReason.QUOTA_EXHAUSTED
            transitionState(snapshot, SchedulerState.PAUSED, HoldReason.QUOTA_EXHAUSTED, input.nowWallMs, "quota_exhausted")
            stateStore.saveSchedulerSnapshot(snapshot)
            emit(
                "scheduler-events/1", "quota_state",
                mapOf(
                    "quotaLimited" to sub.quotaLimited,
                    "dailyBudgetMb" to sub.dailyTestBudgetMb,
                    "usedBytes" to snapshot.budget.usedBytes,
                    "dayKey" to snapshot.budget.dayKey,
                    "hold" to true,
                ),
            )
            if (!wasPaused) {
                emit("scheduler-events/1", "paused", mapOf("holdReason" to HoldReason.QUOTA_EXHAUSTED.name))
            }
            publishTaskIdle(snapshot)
            return SchedulerTickResult("hold_quota")
        }
        if (!policy.relativeTop8Enabled) {
            when (snapshot.state) {
                SchedulerState.PAUSED, SchedulerState.BOOTSTRAP, SchedulerState.BOOTSTRAP_FAILED -> Unit
                else -> runActiveCalibrationIfDue(input, sub)?.let { calResult ->
                    stateStore.saveSchedulerSnapshot(snapshot)
                    return calResult
                }
            }
        }

        val prefs = preferencesProvider()
        applyConfigFingerprint(snapshot, prefs, input.nowWallMs)
        if (!profileMatches(input.profileId)) {
            stateStore.saveSchedulerSnapshot(snapshot)
            return SchedulerTickResult("profile_mismatch")
        }
        if (policy.relativeTop8Enabled &&
            snapshot.state !in setOf(
                SchedulerState.PAUSED, SchedulerState.BOOTSTRAP, SchedulerState.BOOTSTRAP_FAILED,
            )
        ) {
            val calibrationGuard = runRelativeActiveCalibrationIfNeeded(input, sub, snapshot)
            if (calibrationGuard != null) {
                return when (calibrationGuard.action) {
                    "subscription_deleted" -> deletedResult(snapshot, input.subscriptionId, input.profileId)
                    "subscription_changed" -> staleEpochResult(snapshot, input.subscriptionId, input.profileId)
                    "profile_mismatch" -> {
                        stateStore.saveSchedulerSnapshot(snapshot)
                        calibrationGuard
                    }
                    "cancelled" -> {
                        stateStore.saveSchedulerSnapshot(snapshot)
                        publishTaskCompleted("更新已取消", snapshot)
                        calibrationGuard
                    }
                    else -> calibrationGuard
                }
            }
        }

        var action = "idle"
        var switched = false
        var message = ""

        val fetchIntervalMs = maxOf(
            prefs.refreshIntervalMinutes.coerceAtLeast(1) * 60_000L,
            policy.minFetchIntervalMs,
        )
        val fetchDue = input.manualRefresh ||
            (input.nowWallMs >= snapshot.fetchBackoffUntilMs &&
                (snapshot.lastFetchStartedAtMs <= 0L || input.nowWallMs - snapshot.lastFetchStartedAtMs >= fetchIntervalMs))
        if (fetchDue) {
            val fetchResult = fetchAndScreen(snapshot, sub, prefs, input)
            action = fetchResult.action
            message = fetchResult.message
            if (stateStore.subscriptionEpoch(input.subscriptionId) != tickEpoch) {
                return staleEpochResult(snapshot, input.subscriptionId, input.profileId)
            }
            if (!profileMatches(input.profileId)) {
                stateStore.saveSchedulerSnapshot(snapshot)
                return SchedulerTickResult("profile_mismatch", message = "网络已切换，更新已取消")
            }
        }

        var deferredSwitchHandled = false
        if (profileMatches(input.profileId)) {
            tryDeferredConfirmedSwitch(snapshot, input)?.let { deferred ->
                action = deferred.action
                switched = deferred.switched
                if (deferred.message.isNotBlank()) message = deferred.message
                deferredSwitchHandled = true
            }
            processPendingRelativeRecheck(snapshot, input)
            if (!deferredSwitchHandled) {
                tryDeferredConfirmedSwitch(snapshot, input)?.let { deferred ->
                    action = deferred.action
                    switched = deferred.switched
                    if (deferred.message.isNotBlank()) message = deferred.message
                    deferredSwitchHandled = true
                }
            }
        }
        val canRunSlot = snapshot.state == SchedulerState.PROBING ||
            snapshot.state == SchedulerState.WARMUP ||
            snapshot.state == SchedulerState.IDLE_NO_CANDIDATES ||
            snapshot.state == SchedulerState.IDLE ||
            snapshot.state == SchedulerState.SCREENING
        if (!deferredSwitchHandled && canRunSlot && profileMatches(input.profileId)) {
            val jitter = ((input.nowWallMs / 1000L) % 31L - 15L) * 1000L
            val planScopeKeys = if (policy.relativeTop8Enabled) {
                resolveCandidateScope(snapshot, input.subscriptionId, input.profileId).keys
            } else null
            val plan = engine.planNextSlot(
                snapshot = snapshot,
                activeNodeKey = runtime.activeNodeKey() ?: snapshot.activeNodeKey,
                nowMs = input.nowWallMs,
                isConnected = true,
                isMetered = input.isMetered,
                isRoaming = false,
                jitterMs = jitter,
                scopeKeys = planScopeKeys,
            )
            if (plan != null) {
                val result = executeSlot(snapshot, plan, sub, prefs, input, jitter)
                if (result.switched) {
                    action = "switched"
                    switched = true
                    if (result.message.isNotBlank()) message = result.message
                } else if (action == "idle") {
                    action = result.action
                    if (result.message.isNotBlank()) message = result.message
                } else if (message.isBlank()) {
                    message = result.message
                }
            }
        }
        if (!stateAlive(input.subscriptionId)) {
            return deletedResult(snapshot, input.subscriptionId, input.profileId)
        }
        if (stateStore.subscriptionEpoch(input.subscriptionId) != tickEpoch) {
            return staleEpochResult(snapshot, input.subscriptionId, input.profileId)
        }
        stateStore.saveSchedulerSnapshot(snapshot)
        publishTaskIdle(snapshot)
        return SchedulerTickResult(action, switched, message)
    }

    private fun severeActiveRefTrigger(
        snapshot: SchedulerSnapshot,
        scopeCandidates: List<NodeCandidateState>,
        activeRefSpeed: Double?,
        activeRefMeasuredAt: Long,
        nowMs: Long,
    ): Boolean {
        if (!policy.relativeTop8Enabled) return false
        val ref = activeRefSpeed ?: return false
        if (ref <= 0.0 || activeRefMeasuredAt <= 0L) return false
        if (snapshot.activeRefSource == ActiveRefSource.UNKNOWN) return false
        if (nowMs - activeRefMeasuredAt < policy.activeCalibrationTriggerMinAgeMs) return false
        if (nowMs < snapshot.activeSevereTriggerSuppressedUntilMs) return false
        val recentWindowStart = nowMs - 15 * 60_000L
        val evidence = ArrayList<Pair<NodeCandidateState, NodeSample>>()
        for (c in scopeCandidates) {
            if (c.quarantineUntilMs != 0L) continue
            val sample = engine.freshValidRoutineSample(c, nowMs) ?: continue
            if (sample.timestampMs < recentWindowStart) continue
            if (sample.timestampMs <= activeRefMeasuredAt) continue
            evidence.add(c to sample)
        }
        if (evidence.size < 2) return false
        val speeds = evidence.map { (c, s) -> c.rankingSpeedMbps.takeIf { it > 0.0 } ?: s.speedMbps }
        val sorted = speeds.sorted()
        val mid = sorted.size / 2
        val median = if (sorted.size % 2 == 1) sorted[mid] else (sorted[mid - 1] + sorted[mid]) / 2.0
        if (median <= ref * policy.activeCalibrationSevereDropRatio) return true
        val rejected = evidence.filter { (c, _) ->
            c.lastConfirmTriggerCode == DecisionCode.REJECT_MARGIN.name &&
                c.lastConfirmTriggerAtMs >= recentWindowStart &&
                c.lastConfirmTriggerAtMs > activeRefMeasuredAt
        }.map { (c, s) -> c.rankingSpeedMbps.takeIf { it > 0.0 } ?: s.speedMbps }
        if (rejected.size >= policy.activeCalibrationRejectStreak) {
            val max = rejected.maxOrNull() ?: 0.0
            val min = rejected.minOrNull() ?: 0.0
            if (min > 0.0 && max / min <= policy.activeCalibrationCohesionRatio) return true
        }
        return false
    }

    private fun calibrationContextGuard(
        input: SchedulerTickInput,
        epochAtStart: Long,
        signal: CancellationSignal,
    ): SchedulerTickResult? {
        fun discard(action: String, message: String): SchedulerTickResult {
            lastCalibrationAction = "none"
            return SchedulerTickResult(action, message = message)
        }
        if (!stateAlive(input.subscriptionId)) {
            return discard("subscription_deleted", "订阅已删除")
        }
        if (stateStore.subscriptionEpoch(input.subscriptionId) != epochAtStart) {
            return discard("subscription_changed", "订阅内容已变更，旧结果已丢弃")
        }
        if (!profileMatches(input.profileId)) {
            return discard("profile_mismatch", "网络已切换，更新已取消")
        }
        if (signal.isCancelled) {
            return discard("cancelled", "已取消")
        }
        return null
    }

    private fun runRelativeActiveCalibrationIfNeeded(
        input: SchedulerTickInput,
        sub: com.vapk.core.model.SubscriptionConfig,
        snapshot: SchedulerSnapshot,
    ): SchedulerTickResult? {
        if (!policy.relativeTop8Enabled || !policy.activeAutoCalibrationEnabled) return null
        if (input.manualRefresh || !input.currentHealthy || input.isRoaming || input.isMetered) return null
        if (snapshot.inFlight != null) return null
        val now = input.nowWallMs
        if (now < snapshot.activeCalibrationBackoffUntilMs) return null
        val autoSelect = store.loadAutoSelect()
        val manualKey = store.getManualNodeKey(input.subscriptionId) ?: snapshot.manualNodeKey
        if (!autoSelect && manualKey != null) return null
        val activeKey = runtime.activeNodeKey() ?: snapshot.activeNodeKey ?: return null
        val activeCand = snapshot.candidates[activeKey] ?: return null
        val scopeKeys = resolveCandidateScope(snapshot, input.subscriptionId, input.profileId).keys
        val scopeCandidates = scopeKeys.mapNotNull { snapshot.candidates[it] }
        val peerCandidates = scopeCandidates.filter { it.nodeKey != activeKey }
        val hasFreshPeer = peerCandidates.any {
            it.quarantineUntilMs == 0L && engine.freshValidRoutineSample(it, now) != null
        }
        val activeAge = if (snapshot.activeRefMeasuredAtMs > 0L) {
            (now - snapshot.activeRefMeasuredAtMs).coerceAtLeast(0L)
        } else Long.MAX_VALUE
        val periodic = snapshot.activeRefMeasuredAtMs <= 0L || activeAge >= policy.activeRefMaxAgeMs
        val legacyTrigger = snapshot.activeRefSource == ActiveRefSource.LEGACY_STALE && hasFreshPeer
        val severe = severeActiveRefTrigger(
            snapshot, peerCandidates, snapshot.activeRefSpeedMbps, snapshot.activeRefMeasuredAtMs, now,
        )
        val triggerReason = when {
            severe -> "severe_degradation"
            periodic -> "periodic"
            legacyTrigger -> "legacy_stale"
            else -> return null
        }
        val preRef = snapshot.activeRefSpeedMbps
        snapshot.preCalibrationRefSpeedMbps = preRef
        val reserve = policy.latencyReserveBytes +
            maxOf(policy.routineReserveBytes, policy.activeCalibrationSampleBytes + policy.requestOverheadBytes)
        if (!engine.canAfford(
                snapshot, sub.quotaLimited, sub.dailyTestBudgetMb, reserve,
                input.nowWallMs, input.nowElapsedMs, input.localDayKey, input.bootId,
            )
        ) {
            snapshot.activeCalibrationBackoffUntilMs = now + policy.activeCalibrationRetryBackoffMs
            lastCalibrationAction = "rejected_budget"
            emit(
                "scheduler-events/1", "active_calibration_rejected",
                mapOf(
                    "reason" to "budget",
                    "triggerReason" to triggerReason,
                    "nodeId" to DiagnosticsPrivacy.stableShortHash(activeKey),
                    "reserveBytes" to reserve,
                    "usedBytes" to snapshot.budget.usedBytes,
                    "backoffUntilMs" to snapshot.activeCalibrationBackoffUntilMs,
                ),
            )
            return null
        }
        val epochAtStart = stateStore.subscriptionEpoch(input.subscriptionId)
        val prefs = probePreferences(preferencesProvider()).copy(
            routineSampleBytes = policy.activeCalibrationSampleBytes,
        )
        val signal = CancellationSignal()
        activeSignal = signal
        lastCalibrationAction = "calibrating"
        publishTaskRunning("正在校准当前节点 ${activeCand.node.name}...", snapshot)
        emit(
            "scheduler-events/1", "active_calibration_started",
            mapOf(
                "nodeId" to DiagnosticsPrivacy.stableShortHash(activeKey),
                "nodeName" to activeCand.node.name,
                "triggerReason" to triggerReason,
                "preCalibrationRefSpeedMbps" to preRef,
                "activeRefAgeMs" to activeAge.takeIf { it != Long.MAX_VALUE },
                "reserveBytes" to reserve,
            ),
        )
        val coreStartedMs = System.nanoTime() / 1_000_000L
        emitProbeCore("probe_core_started", "active_calibration", 1, coreStartedMs)
        val session = try {
            probeFactory.open(listOf(activeCand.node), prefs)
        } catch (t: Throwable) {
            if (activeSignal === signal) activeSignal = null
            val guard = calibrationContextGuard(input, epochAtStart, signal)
            if (guard != null) {
                emitProbeCore("probe_core_closed", "active_calibration", 1, coreStartedMs, errorDetail(t))
                return guard
            }
            snapshot.activeCalibrationBackoffUntilMs = now + policy.activeCalibrationRetryBackoffMs
            lastCalibrationAction = "failed"
            emitProbeCore("probe_core_closed", "active_calibration", 1, coreStartedMs, errorDetail(t))
            emit(
                "scheduler-events/1", "active_calibration_failed",
                mapOf(
                    "reason" to "probe_core",
                    "triggerReason" to triggerReason,
                    "nodeId" to DiagnosticsPrivacy.stableShortHash(activeKey),
                    "nodeName" to activeCand.node.name,
                    "error" to errorDetail(t),
                    "backoffUntilMs" to snapshot.activeCalibrationBackoffUntilMs,
                ),
            )
            publishTaskCompleted("当前节点校准失败 ${activeCand.node.name}：探测核心启动失败", snapshot)
            return null
        }
        try {
            val result = session.probeRoutine(activeCand.node, signal)
            chargeProbeResult(snapshot, result, input)
            val token = snapshot.slotCounter + 1L
            val slotId = "cal-$token-$now"
            val plan = SlotPlan(
                slotId, activeKey, activeCand.node.name, SlotRole.RETEST,
                SampleKind.ACTIVE_CALIBRATION, token, now, policy.slotIntervalMs,
            )
            val sample = toSample(
                snapshot, plan, result, SampleKind.ACTIVE_CALIBRATION,
                policy.activeCalibrationSampleBytes, activeCand, now,
            )
            emit(
                "probe-samples/1", "probe_sample",
                sampleEventFields(
                    snapshot, slotId, activeKey, activeCand.node.name, "ACTIVE_CALIBRATION",
                    result, sample,
                    mapOf(
                        "activeCalibrationReason" to triggerReason,
                        "preCalibrationRefSpeedMbps" to snapshot.preCalibrationRefSpeedMbps,
                    ),
                ),
            )
            val validSuccess = sample.downloadSuccess
            // Context guards invalidate the calibration result without advancing/staining state.
            calibrationContextGuard(input, epochAtStart, signal)?.let { return it }
            if (!validSuccess) {
                snapshot.activeCalibrationBackoffUntilMs = now + policy.activeCalibrationRetryBackoffMs
                lastCalibrationAction = "failed"
                emit(
                    "scheduler-events/1", "active_calibration_failed",
                    mapOf(
                        "reason" to "invalid_sample",
                        "triggerReason" to triggerReason,
                        "nodeId" to DiagnosticsPrivacy.stableShortHash(activeKey),
                        "nodeName" to activeCand.node.name,
                        "backoffUntilMs" to snapshot.activeCalibrationBackoffUntilMs,
                    ),
                )
                publishTaskCompleted("当前节点校准失败 ${activeCand.node.name}（invalid_sample）", snapshot)
                return null
            }
            val measuredSpeed = sample.speedMbps
            val oldRef = snapshot.preCalibrationRefSpeedMbps
            engine.updateActiveRef(snapshot, measuredSpeed, now, ActiveRefSource.CALIBRATION)
            publishActiveMetrics(snapshot, input.profileId, activeKey)
            snapshot.activeCalibrationBackoffUntilMs = 0L
            if (triggerReason == "severe_degradation" && oldRef != null && oldRef > 0.0 &&
                measuredSpeed >= oldRef * 0.80
            ) {
                snapshot.activeSevereTriggerSuppressedUntilMs = now + policy.activeSevereTriggerSuppressMs
                lastCalibrationAction = "suppressed"
                emit(
                    "scheduler-events/1", "active_calibration_suppressed",
                    mapOf(
                        "nodeId" to DiagnosticsPrivacy.stableShortHash(activeKey),
                        "nodeName" to activeCand.node.name,
                        "preCalibrationRefSpeedMbps" to oldRef,
                        "measuredSpeedMbps" to measuredSpeed,
                        "suppressedUntilMs" to snapshot.activeSevereTriggerSuppressedUntilMs,
                    ),
                )
            } else {
                lastCalibrationAction = "calibrated"
            }
            emit(
                "scheduler-events/1", "active_calibration_completed",
                mapOf(
                    "nodeId" to DiagnosticsPrivacy.stableShortHash(activeKey),
                    "nodeName" to activeCand.node.name,
                    "triggerReason" to triggerReason,
                    "preCalibrationRefSpeedMbps" to oldRef,
                    "measuredSpeedMbps" to measuredSpeed,
                    "activeRefMeasuredAtMs" to now,
                    "activeRefSource" to snapshot.activeRefSource.name,
                ),
            )
            val speedText = String.format(java.util.Locale.US, "%.1f", measuredSpeed)
            publishTaskCompleted("当前节点校准完成 ${activeCand.node.name}：$speedText Mbps", snapshot)
            return null
        } catch (t: Throwable) {
            calibrationContextGuard(input, epochAtStart, signal)?.let { return it }
            snapshot.activeCalibrationBackoffUntilMs = now + policy.activeCalibrationRetryBackoffMs
            lastCalibrationAction = "failed"
            emit(
                "scheduler-events/1", "active_calibration_failed",
                mapOf(
                    "reason" to errorDetail(t),
                    "triggerReason" to triggerReason,
                    "nodeId" to DiagnosticsPrivacy.stableShortHash(activeKey),
                    "nodeName" to activeCand.node.name,
                    "backoffUntilMs" to snapshot.activeCalibrationBackoffUntilMs,
                ),
            )
            publishTaskCompleted("当前节点校准失败 ${activeCand.node.name}：${t.javaClass.simpleName}", snapshot)
            return null
        } finally {
            runCatching { session.close() }
            emitProbeCore("probe_core_closed", "active_calibration", 1, coreStartedMs)
            if (activeSignal === signal) activeSignal = null
        }
    }

    private fun runActiveCalibrationIfDue(input: SchedulerTickInput, sub: com.vapk.core.model.SubscriptionConfig): SchedulerTickResult? {
        // Relative Top 8 uses the dedicated gated auto-calibration flow; the legacy mutation path
        // must not run in relative mode.
        if (policy.relativeTop8Enabled) return null
        if (!allowActiveCalibrationProvider()) return null
        if (input.manualRefresh || !input.currentHealthy || input.isRoaming || input.isMetered) return null
        val snapshot = lastLoadedSnapshot ?: return null
        val activeKey = runtime.activeNodeKey() ?: snapshot.activeNodeKey ?: return null
        val cand = snapshot.candidates[activeKey] ?: return null
        val age = if (cand.lastTestedAtMs > 0L) input.nowWallMs - cand.lastTestedAtMs else Long.MAX_VALUE
        if (age < policy.activeScoreFullConfidenceMs * 4L) return null
        val scopeKeys = if (policy.relativeTop8Enabled) {
            resolveCandidateScope(snapshot, input.subscriptionId, input.profileId).keys
        } else null
        if (!engine.hasConfirmedCandidateBlockedByCurrent(
                snapshot, activeKey, input.nowWallMs, store.loadAutoSelect(), scopeKeys,
            )
        ) {
            return null
        }
        val reserve = policy.latencyReserveBytes + policy.routineReserveBytes
        if (!engine.canAfford(snapshot, sub.quotaLimited, sub.dailyTestBudgetMb, reserve, input.nowWallMs, input.nowElapsedMs, input.localDayKey, input.bootId)) return null
        val prefs = preferencesProvider()
        val signal = CancellationSignal()
        activeSignal = signal
        publishTaskRunning("正在复测当前节点 ${cand.node.name}...", snapshot)
        val session = try {
            probeFactory.open(listOf(cand.node), probePreferences(prefs))
        } catch (_: Throwable) {
            if (activeSignal === signal) activeSignal = null
            publishTaskCompleted("当前节点复测失败 ${cand.node.name}：核心启动失败", snapshot)
            return null
        }
        return try {
            val res = session.probeRoutine(cand.node, signal)
            chargeProbeResult(snapshot, res, input)
            val token = snapshot.slotCounter + 1L
            snapshot.slotCounter = token
            val slotId = "cal-$token"
            snapshot.inFlight = InFlightSlot(
                slotId = slotId, nodeKey = activeKey, token = token,
                kind = SampleKind.ACTIVE_CALIBRATION, role = SlotRole.RETEST,
                startedAtMs = input.nowWallMs, generation = snapshot.profileGeneration,
                slotIntervalMs = policy.slotIntervalMs, isNewQueue = false,
            )
            val plan = SlotPlan(slotId, activeKey, cand.node.name, SlotRole.RETEST, SampleKind.ACTIVE_CALIBRATION, token, input.nowWallMs, policy.slotIntervalMs)
            val sample = toSample(snapshot, plan, res, SampleKind.ACTIVE_CALIBRATION, policy.routineSampleBytes, cand, input.nowWallMs)
            engine.recordSample(
                snapshot, sample, input.nowWallMs, input.nowElapsedMs, 0L,
                canAffordConfirm = false, currentHealthy = input.currentHealthy,
                autoSelect = store.loadAutoSelect(), allowActiveCalibration = true,
                scopeKeys = resolveCandidateScope(snapshot, input.subscriptionId, input.profileId).keys,
            )
            if (snapshot.inFlight != null) engine.completeSlot(snapshot, input.nowWallMs, 0L)
            if (!res.complete && res.errorClass != ErrorClass.CANCELLED) cand.lastTestedAtMs = input.nowWallMs
            emit(
                "probe-samples/1", "probe_sample",
                sampleEventFields(snapshot, slotId, activeKey, cand.node.name, "ACTIVE_CALIBRATION", res, sample),
            )
            val speedText = String.format(java.util.Locale.US, "%.1f", cand.lastDecisionSpeedMbps)
            publishTaskCompleted("当前节点复测完成 ${cand.node.name}：$speedText Mbps", snapshot)
            SchedulerTickResult("active_calibrated")
        } catch (_: Throwable) {
            publishTaskCompleted("当前节点复测失败 ${cand.node.name}", snapshot)
            null
        } finally {
            runCatching { session.close() }
            if (activeSignal === signal) activeSignal = null
        }
    }

    private fun stateAlive(subscriptionId: String): Boolean =
        store.loadSubscription(subscriptionId) != null && !stateStore.isSubscriptionTombstoned(subscriptionId)

    private fun staleEpochResult(snapshot: SchedulerSnapshot, subscriptionId: String, profileId: String): SchedulerTickResult {
        snapshot.inFlight = null
        emit(
            "scheduler-events/1", "discarded_stale",
            mapOf(
                "reason" to "subscription_changed",
                "subscriptionIdHash" to DiagnosticsPrivacy.stableShortHash(subscriptionId),
                "profileId" to profileId,
            ),
        )
        return SchedulerTickResult("subscription_changed", message = "订阅内容已变更，旧结果已丢弃")
    }

    private fun transitionState(
        snapshot: SchedulerSnapshot,
        state: SchedulerState,
        holdReason: HoldReason?,
        nowMs: Long,
        reason: String,
    ) {
        val previous = snapshot.state
        val previousHold = snapshot.holdReason
        engine.updateState(snapshot, state, holdReason, nowMs)
        if (previous != state || previousHold != holdReason) {
            emit(
                "scheduler-events/1", "scheduler_state_changed",
                mapOf(
                    "previousState" to previous.name,
                    "newState" to state.name,
                    "previousHoldReason" to previousHold?.name.orEmpty(),
                    "holdReason" to (if (state == SchedulerState.PAUSED) holdReason?.name.orEmpty() else ""),
                    "reason" to reason,
                ),
            )
        }
    }

    private fun errorDetail(t: Throwable): String = DiagnosticsPrivacy.sanitizeText(
        t.message?.takeIf { it.isNotBlank() } ?: t.javaClass.simpleName,
    )

    private fun emitProbeCore(event: String, phase: String, nodeCount: Int, startedAtMs: Long, error: String? = null) {
        val fields = linkedMapOf<String, Any?>(
            "phase" to phase,
            "nodeCount" to nodeCount,
        )
        if (event == "probe_core_closed") {
            fields["durationMs"] = (System.nanoTime() / 1_000_000L - startedAtMs).coerceAtLeast(0L)
        }
        if (error != null) fields["error"] = error
        emit("scheduler-events/1", event, fields)
    }

    private fun deletedResult(snapshot: SchedulerSnapshot, subscriptionId: String, profileId: String): SchedulerTickResult {
        stateStore.deleteSchedulerSnapshot(subscriptionId, profileId)
        emit(
            "scheduler-events/1", "discarded_stale",
            mapOf(
                "reason" to "subscription_deleted",
                "subscriptionIdHash" to DiagnosticsPrivacy.stableShortHash(subscriptionId),
                "profileId" to profileId,
            ),
        )
        snapshot.inFlight = null
        return SchedulerTickResult("subscription_deleted", message = "订阅已删除")
    }

    private data class CandidateScopeInfo(
        val nodes: List<com.vapk.core.model.ProxyNode>,
        val keys: Set<String>,
    )

    /**
     * CandidateScope = latestFetchedKeys ∪ current profile pool ∪ inherited seed/legacy pool ∪
     * active/manual/lastGood anchors. Missing scope nodes are hydrated as candidates so seed/legacy
     * members can be retested and later enter the new Top 8.
     */
    private fun resolveCandidateScope(
        snapshot: SchedulerSnapshot,
        subscriptionId: String,
        profileId: String,
        extraNodes: List<com.vapk.core.model.ProxyNode> = emptyList(),
    ): CandidateScopeInfo {
        val ownPool = store.loadProfilePool(subscriptionId, profileId)
        // Only a brand-new profile without its own pool inherits another profile's seed.
        val seed = if (ownPool == null) store.loadSeedSnapshot(subscriptionId, profileId) else null
        val catalog = store.loadNodeCatalog(subscriptionId)
        val catalogByKey = catalog.nodes.associateBy { it.uniqueKey() }
        val map = LinkedHashMap<String, com.vapk.core.model.ProxyNode>()
        val sourceHints = HashMap<String, NodeSource>()
        extraNodes.forEach { n ->
            map.putIfAbsent(n.uniqueKey(), n)
            sourceHints.putIfAbsent(n.uniqueKey(), NodeSource.FRESH)
        }
        ownPool?.nodes?.forEach { n ->
            map.putIfAbsent(n.uniqueKey(), n)
            sourceHints.putIfAbsent(n.uniqueKey(), NodeSource.LEGACY)
        }
        seed?.pool?.nodes?.forEach { n ->
            map.putIfAbsent(n.uniqueKey(), n)
            sourceHints.putIfAbsent(n.uniqueKey(), NodeSource.SEED)
        }
        snapshot.latestFetchedKeys.forEach { key ->
            val node = snapshot.candidates[key]?.node ?: map[key] ?: catalogByKey[key]
            if (node != null) {
                map.putIfAbsent(key, node)
                sourceHints.putIfAbsent(key, NodeSource.FRESH)
            }
        }
        val anchors = listOfNotNull(snapshot.activeNodeKey, snapshot.manualNodeKey, snapshot.lastGoodNodeKey)
        anchors.forEachIndexed { idx, key ->
            val node = snapshot.candidates[key]?.node ?: map[key] ?: catalogByKey[key]
            if (node != null) {
                map.putIfAbsent(key, node)
                sourceHints.putIfAbsent(key, if (idx == 0) NodeSource.ACTIVE else NodeSource.HISTORICAL)
            }
        }
        for ((key, node) in map) {
            if (snapshot.candidates[key] == null) {
                val source = sourceHints[key] ?: when {
                    ownPool?.nodes?.any { it.uniqueKey() == key } == true -> NodeSource.LEGACY
                    seed?.pool?.nodes?.any { it.uniqueKey() == key } == true -> NodeSource.SEED
                    key in snapshot.latestFetchedKeys -> NodeSource.FRESH
                    else -> NodeSource.HISTORICAL
                }
                snapshot.candidates[key] = NodeCandidateState(
                    node = node,
                    nodeKey = key,
                    source = source,
                )
            }
        }
        return CandidateScopeInfo(map.values.toList(), map.keys)
    }

    private fun hydrateFromLegacySnapshot(snapshot: SchedulerSnapshot, subscriptionId: String, profileId: String) {
        val ownPool = store.loadProfilePool(subscriptionId, profileId)
        val seed = if (ownPool == null) store.loadSeedSnapshot(subscriptionId, profileId) else null
        val pool = ownPool ?: seed?.pool ?: return
        if (pool.nodes.isEmpty()) return
        val scores = store.loadProfileScores(subscriptionId, profileId)
            .ifEmpty { seed?.scores.orEmpty() }
            .associateBy { it.nodeKey }
        val sourcePool = ownPool != null
        for (node in pool.nodes) {
            val key = node.uniqueKey()
            val score = scores[key]
            val state = NodeCandidateState(
                node = node,
                nodeKey = key,
                source = when {
                    !sourcePool -> NodeSource.SEED
                    score != null -> NodeSource.LEGACY
                    else -> NodeSource.HISTORICAL
                },
                lastScore = score?.score ?: 0.0,
                lastDecisionScore = score?.score ?: 0.0,
                lastDecisionSpeedMbps = score?.speedMbps ?: 0.0,
                lastDecisionAtMs = score?.timestamp ?: 0L,
                // Legacy persisted scores are historical records with unknown sample kind;
                // do not pretend they were ROUTINE samples.
                lastDecisionKind = null,
                lastLabel = score?.label.orEmpty(),
                lastEligible = score?.eligible ?: false,
                lastStable = score?.stable ?: false,
                lastTestedAtMs = score?.timestamp ?: 0L,
                retestAfterMs = 0L,
            )
            snapshot.candidates[key] = state
        }
        val liveActive = if (runtime.isConnectedTo(subscriptionId)) runtime.activeNodeKey() else null
        val activeKey = liveActive ?: pool.nodes.firstOrNull()?.uniqueKey()
        snapshot.activeNodeKey = activeKey
        snapshot.autoSelectedNodeKey = snapshot.autoSelectedNodeKey ?: activeKey
        if (snapshot.activeRefSpeedMbps == null || snapshot.activeRefMeasuredAtMs <= 0L) {
            val activeState = activeKey?.let { snapshot.candidates[it] }
            val speed = activeState?.confirmSpeedMbps?.takeIf { it > 0.0 }
                ?: activeState?.lastDecisionSpeedMbps?.takeIf { it > 0.0 }
                ?: activeState?.routineMedianSpeedMbps?.takeIf { it > 0.0 }
            if (speed != null && speed > 0.0) {
                snapshot.activeRefSpeedMbps = speed
                snapshot.activeRefMeasuredAtMs = activeState?.lastDecisionAtMs?.takeIf { it > 0L }
                    ?: (activeState?.lastTestedAtMs ?: 0L)
                snapshot.activeRefSource = if (snapshot.activeRefMeasuredAtMs > 0L) {
                    ActiveRefSource.LEGACY_STALE
                } else {
                    ActiveRefSource.UNKNOWN
                }
            } else {
                snapshot.activeRefSource = ActiveRefSource.UNKNOWN
            }
        }
        snapshot.lastFetchStartedAtMs = store.getProfileLastUpdate(subscriptionId, profileId) ?: 0L
        snapshot.warmupSlotsRemaining = if (activeKey != null && policy.warmupAccelerationEnabled) {
            policy.warmupSlotCount
        } else {
            0
        }
        snapshot.state = when {
            activeKey == null -> SchedulerState.IDLE_NO_CANDIDATES
            snapshot.warmupSlotsRemaining > 0 -> SchedulerState.WARMUP
            else -> SchedulerState.PROBING
        }
    }

    private fun fetchAndScreen(
        snapshot: SchedulerSnapshot,
        sub: com.vapk.core.model.SubscriptionConfig,
        prefs: RefreshPreferences,
        input: SchedulerTickInput,
    ): SchedulerTickResult {
        val fetchEpoch = stateStore.subscriptionEpoch(input.subscriptionId)
        snapshot.lastFetchStartedAtMs = input.nowWallMs
        snapshot.fetchGeneration += 1L
        val fetchGeneration = snapshot.fetchGeneration
        val fetchStartedNs = System.nanoTime()
        publishTaskRunning("正在拉取订阅...", snapshot)
        emit(
            "scheduler-events/1", "fetch_started",
            mapOf(
                "subscriptionIdHash" to DiagnosticsPrivacy.stableShortHash(input.subscriptionId),
                "profileId" to input.profileId,
                "fetchGeneration" to fetchGeneration,
                "minIntervalMs" to maxOf(preferencesProvider().refreshIntervalMinutes * 60_000L, policy.minFetchIntervalMs),
            ),
        )
        val result = try {
            subscriptionServiceFactory().refresh(sub, 1)
        } catch (t: Throwable) {
            snapshot.fetchFailureCount += 1
            val backoff = when (snapshot.fetchFailureCount) {
                1 -> policy.fetchBackoffInitialMs
                2 -> policy.fetchBackoffSecondMs
                3 -> policy.fetchBackoffThirdMs
                else -> policy.fetchBackoffMaxMs
            }.coerceAtMost(policy.fetchBackoffMaxMs)
            snapshot.fetchBackoffUntilMs = input.nowWallMs + backoff
            emit(
                "scheduler-events/1", "fetch_finished",
                mapOf(
                    "error" to (t.javaClass.simpleName),
                    "errorClass" to t.javaClass.simpleName,
                    "failureCount" to snapshot.fetchFailureCount,
                    "backoffMs" to backoff,
                    "fetchGeneration" to fetchGeneration,
                    "durationMs" to ((System.nanoTime() - fetchStartedNs) / 1_000_000L),
                ),
            )
            val message = "拉取订阅失败：${t.javaClass.simpleName}"
            publishTaskCompleted(message, snapshot)
            return SchedulerTickResult("fetch_failed", message = message)
        }
        snapshot.fetchFailureCount = 0
        snapshot.fetchBackoffUntilMs = 0L
        if (!stateAlive(input.subscriptionId)) return deletedResult(snapshot, input.subscriptionId, input.profileId)
        if (stateStore.subscriptionEpoch(input.subscriptionId) != fetchEpoch) {
            return staleEpochResult(snapshot, input.subscriptionId, input.profileId)
        }
        val catalog = store.loadNodeCatalog(input.subscriptionId)
        val merged = NodeCatalog.merge(catalog, result.pool, protectKeys = setOfNotNull(snapshot.activeNodeKey, snapshot.manualNodeKey, snapshot.lastGoodNodeKey))
        store.saveNodeCatalog(input.subscriptionId, merged)
        store.setProfileLastUpdate(input.subscriptionId, input.profileId, input.nowWallMs)
        if (policy.relativeTop8Enabled) {
            snapshot.latestFetchedKeys = result.pool.nodes.map { it.uniqueKey() }.distinct().toMutableList()
        }
        emit(
            "scheduler-events/1", "fetch_finished",
            mapOf(
                "nodeCount" to result.pool.nodes.size,
                "catalogCount" to merged.nodes.size,
                "attempts" to result.attempts,
                "fetchGeneration" to fetchGeneration,
                "newCount" to result.pool.nodes.count { node -> catalog.nodes.none { it.uniqueKey() == node.uniqueKey() } },
                "durationMs" to ((System.nanoTime() - fetchStartedNs) / 1_000_000L),
            ),
        )

        val candidateScope = if (policy.relativeTop8Enabled) {
            resolveCandidateScope(snapshot, input.subscriptionId, input.profileId, result.pool.nodes)
        } else null
        val screeningUniverse = if (candidateScope != null) {
            (result.pool.nodes + candidateScope.nodes).distinctBy { it.uniqueKey() }
        } else {
            merged.nodes
        }
        val scopeKeys = candidateScope?.keys
        scopeKeys?.let { engine.pruneHistoricalCandidates(snapshot, it) }
        val candidates = engine.selectCandidatesForScreening(
            snapshot, screeningUniverse, input.nowWallMs, policy.batchFetchMaxNodes,
            forceRefresh = input.manualRefresh,
        )
        if (candidates.isEmpty()) {
            val pruned = scopeKeys?.let { engine.pruneOutOfScopeQueues(snapshot, it) }
            emit(
                "scheduler-events/1", "queue_empty",
                mapOf(
                    "reason" to "no_screening_candidates",
                    "catalogCount" to merged.nodes.size,
                    "droppedOutOfScopePending" to (pruned?.droppedPending ?: 0),
                    "droppedOutOfScopeAdmitted" to (pruned?.droppedAdmitted ?: 0),
                ),
            )
            val message = "已更新订阅（${result.pool.nodes.size} 个节点）"
            publishTaskCompleted(message, snapshot)
            return SchedulerTickResult("fetch_only", message = message)
        }
        if (sub.quotaLimited && !engine.canAfford(
                snapshot,
                quotaLimited = true,
                dailyBudgetMb = sub.dailyTestBudgetMb,
                reserveBytes = policy.screenReserveBytes,
                nowWallMs = input.nowWallMs,
                nowElapsedMs = input.nowElapsedMs,
                localDayKey = input.localDayKey,
                bootId = input.bootId,
            )
        ) {
            emit("scheduler-events/1", "screening_skipped", mapOf("reason" to "budget"))
            emit("scheduler-events/1", "queue_deferred", mapOf("reason" to "budget", "candidateCount" to candidates.size))
            val message = "订阅已更新；预算不足，已跳过本轮延迟筛选"
            publishTaskCompleted(message, snapshot)
            return SchedulerTickResult("fetch_only", message = message)
        }
        publishTaskRunning("正在延迟筛选 ${candidates.size} 个节点...", snapshot)
        val screening = runScreeningPhase(candidates, prefs, phase = "screen")
        if (!screening.started) {
            val error = screening.errorClass ?: "unknown"
            val message = "筛选核心启动失败：$error"
            publishTaskCompleted("筛选失败：$error", snapshot)
            return SchedulerTickResult("screen_core_failed", message = message)
        }
        val latencies = screening.latencies
        val fetchedKeys = result.pool.nodes.map { it.uniqueKey() }.toSet()
        val newKeys = result.pool.nodes
            .filter { node -> catalog.nodes.none { it.uniqueKey() == node.uniqueKey() } }
            .map { it.uniqueKey() }
            .toSet()
        val prioritizeFreshKeys = if (input.manualRefresh) fetchedKeys else newKeys
        val apply = engine.applyScreening(
            snapshot,
            candidates,
            latencies,
            input.nowWallMs,
            prioritizeFreshKeys = prioritizeFreshKeys,
            scopeKeys = scopeKeys,
        )
        // Only screen tasks that actually started are charged; queued-but-cancelled tasks never
        // sent a request and must not consume budget.
        repeat(screening.probeStartedCount) {
            engine.chargeBudget(
                snapshot, 0L, wasRequestSent = true,
                nowWallMs = input.nowWallMs, nowElapsedMs = input.nowElapsedMs,
                localDayKey = input.localDayKey, bootId = input.bootId,
            )
        }
        snapshot.state = SchedulerState.PROBING
        emit(
            "scheduler-events/1", "queue_admitted",
            mapOf(
                "candidateCount" to candidates.size,
                "qualified" to apply.keptKeys.size,
                "admitted" to apply.admittedKeys.size,
                "timedOut" to apply.timedOutKeys.size,
                "overflow" to apply.overflowKeys.size,
                "evicted" to apply.evictedKeys.size,
                "rejected" to apply.rejectedByLatencyKeys.size,
                "medianLatencyMs" to apply.medianLatencyMs,
                "screenedPendingSize" to snapshot.screenedPending.size,
                "newQueueSize" to snapshot.admittedKeys.size,
                "candidateScopeSize" to apply.candidateScopeSize,
                "inScopePending" to apply.inScopePending,
                "inScopeAdmitted" to apply.inScopeAdmitted,
                "admittedInScope" to apply.admittedInScope,
                "droppedOutOfScopePending" to apply.droppedOutOfScopePending,
                "droppedOutOfScopeAdmitted" to apply.droppedOutOfScopeAdmitted,
            ),
        )
        val overflow = apply.overflowKeys.size
        val evicted = apply.evictedKeys.size
        val message = buildString {
            append("订阅已更新：延迟筛选 ${candidates.size} 个，通过 ${apply.keptKeys.size} 个；")
            append("待测队列 ${snapshot.admittedKeys.size} 个，待筛选 ${snapshot.screenedPending.size} 个")
            if (evicted > 0) append("，新节点优先替换旧待筛 $evicted 个")
            if (overflow > 0) append("（$overflow 个通过但未入队）")
        }
        publishTaskCompleted(message, snapshot)
        return SchedulerTickResult("screened", message = message)
    }

    private fun hasCachedConfirmEvidence(
        snapshot: SchedulerSnapshot,
        c: NodeCandidateState,
        nowMs: Long,
    ): Boolean =
        if (policy.relativeTop8Enabled) {
            c.confirmSpeedMbps != null && c.confirmScore != null &&
                engine.hasUsableConfirmCache(snapshot, c, nowMs)
        } else {
            c.confirmEligible && c.confirmSpeedMbps != null && c.confirmScore != null
        }

    private fun processPendingRelativeRecheck(
        snapshot: SchedulerSnapshot,
        input: SchedulerTickInput,
    ) {
        if (!policy.relativeTop8Enabled) return
        if (snapshot.pendingRelativeRecheck.isEmpty()) return
        val now = input.nowWallMs
        val scopeKeys = resolveCandidateScope(snapshot, input.subscriptionId, input.profileId).keys
        val autoSelect = store.loadAutoSelect()
        val entries = snapshot.pendingRelativeRecheck.toList()
        val removeKeys = HashSet<String>()
        for (entry in entries) {
            val candidate = snapshot.candidates[entry.nodeKey]
            if (candidate == null || candidate.quarantineUntilMs != 0L) {
                removeKeys.add(entry.nodeKey)
                continue
            }
            if (entry.expiresAtMs in 1L..now) {
                removeKeys.add(entry.nodeKey)
                emit(
                    "scheduler-events/1", "relative_recheck_expired",
                    mapOf(
                        "nodeId" to DiagnosticsPrivacy.stableShortHash(entry.nodeKey),
                        "nodeName" to candidate.node.name,
                        "reason" to entry.reason,
                        "expiresAtMs" to entry.expiresAtMs,
                    ),
                )
                continue
            }
            val fresh = engine.freshValidRoutineSample(candidate, now)
            if (fresh == null) {
                removeKeys.add(entry.nodeKey)
                continue
            }
            val decision = engine.decideSwitch(
                snapshot, entry.nodeKey, input.currentHealthy, autoSelect, now, scopeKeys,
                enqueuePendingRelativeRecheck = false,
            )
            if (decision.accepted && hasCachedConfirmEvidence(snapshot, candidate, now)) {
                candidate.retestAfterMs = now
                candidate.retestReason = ""
                candidate.recheckPriority = false
                removeKeys.add(entry.nodeKey)
                emit(
                    "scheduler-events/1", "relative_recheck_ready",
                    mapOf(
                        "nodeId" to DiagnosticsPrivacy.stableShortHash(entry.nodeKey),
                        "nodeName" to candidate.node.name,
                        "decisionCode" to decision.decisionCode.name,
                    ),
                )
                continue
            }
            val sub = store.loadSubscription(input.subscriptionId)
            val canAffordConfirm = sub == null || engine.canAfford(
                snapshot,
                quotaLimited = sub.quotaLimited,
                dailyBudgetMb = sub.dailyTestBudgetMb,
                reserveBytes = policy.confirmReserveBytes,
                nowWallMs = input.nowWallMs,
                nowElapsedMs = input.nowElapsedMs,
                localDayKey = input.localDayKey,
                bootId = input.bootId,
            )
            val trigger = engine.shouldRequestConfirmNow(
                snapshot = snapshot,
                candidateKey = entry.nodeKey,
                nowMs = now,
                canAffordConfirm = canAffordConfirm,
                currentHealthy = input.currentHealthy,
                autoSelect = autoSelect,
                scopeKeys = scopeKeys,
            )
            if (trigger?.requestConfirm == true) {
                candidate.recheckPriority = true
                candidate.retestAfterMs = now
                candidate.retestReason = RetestReason.RELATIVE_RECHECK
                removeKeys.add(entry.nodeKey)
                emit(
                    "scheduler-events/1", "relative_recheck_queued",
                    mapOf(
                        "nodeId" to DiagnosticsPrivacy.stableShortHash(entry.nodeKey),
                        "nodeName" to candidate.node.name,
                        "decisionCode" to trigger.decisionCode.name,
                        "routineSampleAtMs" to fresh.timestampMs,
                    ),
                )
            }
        }
        if (removeKeys.isNotEmpty()) {
            snapshot.pendingRelativeRecheck.removeAll { it.nodeKey in removeKeys }
        }
    }

    private fun tryDeferredConfirmedSwitch(
        snapshot: SchedulerSnapshot,
        input: SchedulerTickInput,
    ): SchedulerTickResult? {
        if (!input.connected || snapshot.inFlight != null) return null
        val activeKey = runtime.activeNodeKey() ?: snapshot.activeNodeKey ?: return null
        val autoSelect = store.loadAutoSelect()
        if (!autoSelect) return null
        val now = input.nowWallMs
        if (policy.relativeTop8Enabled) engine.pruneExpiredConfirmCache(snapshot, now)
        val scopeKeys = if (policy.relativeTop8Enabled) {
            resolveCandidateScope(snapshot, input.subscriptionId, input.profileId).keys
        } else null
        val due = snapshot.candidates.values
            .filter { c ->
                if (c.nodeKey == activeKey) return@filter false
                // Quarantined nodes must be retested through the normal retest slot before they
                // can ever be promoted again, even after quarantine expiry.
                if (c.quarantineUntilMs != 0L) return@filter false
                if (!hasCachedConfirmEvidence(snapshot, c, now)) return@filter false
                val deferred = c.retestAfterMs in 1L..now
                // Also recover confirmed candidates that were rejected by dwell/cooldown before
                // this deferred marker existed (upgrade path) or whose marker was cleared. The
                // confirmation timestamp is tracked independently because a later ROUTINE sample
                // changes lastDecisionKind/lastDecisionAtMs without invalidating confirmEligible.
                val confirmSampleAt = c.validSamples
                    .lastOrNull { it.testKind == SampleKind.CONFIRM }
                    ?.timestampMs
                    ?: if (c.lastDecisionKind == SampleKind.CONFIRM) c.lastDecisionAtMs else 0L
                val cachedConfirmed = c.retestAfterMs == 0L &&
                    confirmSampleAt > 0L &&
                    now - confirmSampleAt <= policy.nodeSampleTtlMs &&
                    (!policy.relativeTop8Enabled || engine.hasUsableConfirmCache(snapshot, c, now))
                deferred || cachedConfirmed
            }
            .mapNotNull { c ->
                val decision = engine.decideSwitch(
                    snapshot, c.nodeKey, input.currentHealthy, autoSelect, now, scopeKeys,
                )
                if (decision.accepted) c to decision else null
            }
            .maxByOrNull { it.first.confirmScore ?: 0.0 }
            ?: return null
        val (candidate, decision) = due
        if (!stateAlive(input.subscriptionId)) {
            return deletedResult(snapshot, input.subscriptionId, input.profileId)
        }
        val epochAtStart = stateStore.subscriptionEpoch(input.subscriptionId)
        val planName = candidate.node.name
        val speedText = String.format(java.util.Locale.US, "%.1f", candidate.confirmSpeedMbps ?: 0.0)
        emit(
            "scheduler-events/1", "deferred_switch_due",
            mapOf(
                "nodeId" to DiagnosticsPrivacy.stableShortHash(candidate.nodeKey),
                "nodeName" to planName,
                "deferUntilMs" to candidate.retestAfterMs,
                "confirmSpeedMbps" to candidate.confirmSpeedMbps,
                "decisionCode" to decision.decisionCode.name,
            ),
        )
        emit(
            "decisions/1", "switch_decision",
            mapOf(
                "nodeId" to DiagnosticsPrivacy.stableShortHash(candidate.nodeKey),
                "nodeName" to planName,
                "decision" to "ACCEPTED",
                "decisionCode" to decision.decisionCode.name,
                "reason" to "deferred_confirmed:${decision.reason}",
                "currentEffectiveScore" to decision.currentEffectiveScore,
                "currentConfidence" to decision.currentConfidence,
                "currentReferenceSpeedMbps" to decision.currentReferenceSpeedMbps,
                "candidateConfirmScore" to candidate.confirmScore,
                "candidateConfirmSpeedMbps" to candidate.confirmSpeedMbps,
                "candidateTemporalStable" to candidate.lastStable,
                "mode" to "auto_deferred",
            ) + relativeDiagnosticFields(
                snapshot, input.subscriptionId, input.profileId, candidate.nodeKey, now,
            ),
        )
        publishTaskRunning("驻留期结束，正在切换到 $planName...", snapshot)
        val pool = buildPool(snapshot, input.subscriptionId, input.profileId, now)
        savePoolAndScores(snapshot, pool, input.subscriptionId, input.profileId)
        val ok = runCatching {
            runtime.switchToNode(input.subscriptionId, input.profileId, pool, candidate.nodeKey)
        }.getOrDefault(false)
        engine.recordSwitchResult(snapshot, candidate.nodeKey, ok, now, reason = "auto_deferred")
        var switched = false
        if (ok) {
            switched = true
            candidate.retestAfterMs = 0L
            candidate.retestReason = ""
            candidate.recheckPriority = false
            val committedPool = buildPool(snapshot, input.subscriptionId, input.profileId, now)
            savePoolAndScores(snapshot, committedPool, input.subscriptionId, input.profileId)
            runtime.syncActivePool(input.subscriptionId, input.profileId, committedPool)
            publishActiveMetrics(snapshot, input.profileId, candidate.nodeKey)
        } else {
            candidate.retestAfterMs = candidate.switchCooldownUntilMs.coerceAtLeast(now + 1_000L)
            candidate.retestReason = RetestReason.SWITCH_COOLDOWN
            emit(
                "scheduler-events/1", "confirm_deferred",
                mapOf(
                    "nodeId" to DiagnosticsPrivacy.stableShortHash(candidate.nodeKey),
                    "nodeName" to planName,
                    "reason" to "switch_cooldown",
                    "attempts" to candidate.confirmAttempts,
                    "budgetBytes" to (policy.confirmSampleBytes + policy.requestOverheadBytes),
                    "retestAtMs" to candidate.retestAfterMs,
                    "untilMs" to candidate.switchCooldownUntilMs,
                ),
            )
            val restoredPool = buildPool(snapshot, input.subscriptionId, input.profileId, now)
            if (restoredPool.nodes.isNotEmpty()) {
                savePoolAndScores(snapshot, restoredPool, input.subscriptionId, input.profileId)
                runtime.syncActivePool(input.subscriptionId, input.profileId, restoredPool)
            }
            snapshot.activeNodeKey?.let { key ->
                publishActiveMetrics(snapshot, input.profileId, key)
            }
        }
        emit(
            "decisions/1", "switch_result",
            mapOf(
                "result" to if (ok) "SUCCESS" else "FAILED",
                "nodeId" to DiagnosticsPrivacy.stableShortHash(candidate.nodeKey),
                "deferred" to true,
            ),
        )
        emit(
            "scheduler-events/1", "deferred_switch_result",
            mapOf(
                "nodeId" to DiagnosticsPrivacy.stableShortHash(candidate.nodeKey),
                "nodeName" to planName,
                "switched" to switched,
                "epochUnchanged" to (stateStore.subscriptionEpoch(input.subscriptionId) == epochAtStart),
            ),
        )
        val summary = if (switched) {
            "驻留期结束，已切换到 $planName（$speedText Mbps，${decision.decisionCode.name}）"
        } else {
            "驻留期结束切换 $planName 失败（$speedText Mbps）"
        }
        publishTaskCompleted(summary, snapshot)
        return SchedulerTickResult(
            if (switched) "switched" else "switch_failed",
            switched,
            message = if (switched) "已切换到更优节点：$planName" else "",
        )
    }

    private fun executeSlot(
        snapshot: SchedulerSnapshot,
        plan: SlotPlan,
        sub: com.vapk.core.model.SubscriptionConfig,
        prefs: RefreshPreferences,
        input: SchedulerTickInput,
        jitter: Long,
    ): SchedulerTickResult {
        val selectionAtStart = snapshot.selectionVersion
        val slotEpoch = stateStore.subscriptionEpoch(input.subscriptionId)
        val slotScopeKeys = if (policy.relativeTop8Enabled) {
            resolveCandidateScope(snapshot, input.subscriptionId, input.profileId).keys
        } else null
        val candidate = snapshot.candidates[plan.nodeKey]
            ?: run {
                engine.completeSlot(snapshot, input.nowWallMs, jitter)
                return SchedulerTickResult("slot_missing_node")
            }
        val reserve = policy.latencyReserveBytes + policy.routineReserveBytes
        if (!engine.canAfford(snapshot, sub.quotaLimited, sub.dailyTestBudgetMb, reserve, input.nowWallMs, input.nowElapsedMs, input.localDayKey, input.bootId)) {
            engine.completeSlot(snapshot, input.nowWallMs, jitter)
            transitionState(snapshot, SchedulerState.PAUSED, HoldReason.QUOTA_EXHAUSTED, input.nowWallMs, "quota_exhausted")
            emit(
                "scheduler-events/1", "slot_deferred",
                mapOf(
                    "slotId" to plan.slotId,
                    "nodeId" to DiagnosticsPrivacy.stableShortHash(plan.nodeKey),
                    "reason" to "QUOTA_EXHAUSTED",
                    "usedBytes" to snapshot.budget.usedBytes,
                    "reserveBytes" to reserve,
                ),
            )
            emit("scheduler-events/1", "paused", mapOf("holdReason" to HoldReason.QUOTA_EXHAUSTED.name))
            publishTaskCompleted("跳过测速 ${plan.nodeName}：今日测试预算不足", snapshot)
            return SchedulerTickResult("slot_deferred_budget")
        }
        val roleLabel = when (plan.role) {
            SlotRole.NEW -> "新节点"
            SlotRole.RETEST -> "复测"
            SlotRole.QUARANTINE_RETRY -> "隔离复测"
        }
        publishTaskRunning("正在测速 ${plan.nodeName}（$roleLabel）...", snapshot)
        emit(
            "scheduler-events/1", "slot_scheduled",
            mapOf(
                "slotId" to plan.slotId,
                "nodeId" to DiagnosticsPrivacy.stableShortHash(plan.nodeKey),
                "nodeName" to plan.nodeName,
                "role" to plan.role.name,
                "kind" to plan.kind.name,
                "jitterMs" to jitter,
                "slotIntervalMs" to plan.slotIntervalMs,
            ),
        )
        emit(
            "scheduler-events/1", "slot_started",
            mapOf(
                "slotId" to plan.slotId,
                "relatedEventId" to plan.slotId,
                "nodeId" to DiagnosticsPrivacy.stableShortHash(plan.nodeKey),
                "nodeName" to plan.nodeName,
                "role" to plan.role.name,
                "generation" to snapshot.profileGeneration,
                "configVersion" to snapshot.configVersion,
            ),
        )
        val signal = CancellationSignal()
        activeSignal = signal
        val probeCoreStartedMs = System.nanoTime() / 1_000_000L
        emitProbeCore("probe_core_started", "slot", 1, probeCoreStartedMs)
        val session = try {
            probeFactory.open(listOf(candidate.node), probePreferences(prefs))
        } catch (t: Throwable) {
            engine.completeSlot(snapshot, input.nowWallMs, jitter)
            emit(
                "scheduler-events/1", "probe_core_failed",
                mapOf("phase" to "slot", "error" to errorDetail(t), "errorClass" to t.javaClass.simpleName),
            )
            emitProbeCore("probe_core_closed", "slot", 1, probeCoreStartedMs, errorDetail(t))
            if (activeSignal === signal) activeSignal = null
            publishTaskCompleted("测速失败 ${plan.nodeName}：核心启动失败", snapshot)
            return SchedulerTickResult("probe_core_failed", message = "probe core failed: ${t.javaClass.simpleName}")
        }
        var switched = false
        var decisionOutcome = "SKIPPED"
        var lastSampleOutcome = "NONE"
        var confirmRequested = false
        var confirmAttempted = false
        var confirmTriggerCode: DecisionCode? = null
        try {
            val hadMarkerBefore = candidate.quarantineUntilMs != 0L
            val wasActiveBefore = candidate.isQuarantined(input.nowWallMs)
            val routine = session.probeRoutine(candidate.node, signal)
            val routineSample = toSample(snapshot, plan, routine, SampleKind.ROUTINE, policy.routineSampleBytes, candidate, input.nowWallMs)
            chargeProbeResult(snapshot, routine, input)
            val canConfirm = engine.canAfford(snapshot, sub.quotaLimited, sub.dailyTestBudgetMb, policy.confirmReserveBytes, input.nowWallMs, input.nowElapsedMs, input.localDayKey, input.bootId)
            val routineResult = engine.recordSample(
                snapshot,
                routineSample,
                input.nowWallMs,
                input.nowElapsedMs,
                jitter,
                canAffordConfirm = canConfirm,
                currentHealthy = input.currentHealthy,
                autoSelect = store.loadAutoSelect(),
                scopeKeys = slotScopeKeys,
            )
            lastSampleOutcome = routineSample.outcome.name
            confirmTriggerCode = routineResult.confirmTrigger?.decisionCode
            emit(
                "probe-samples/1", "probe_sample",
                sampleEventFields(
                    snapshot, plan.slotId, plan.nodeKey, plan.nodeName, "ROUTINE", routine, routineSample,
                    mapOf(
                        "scoreAfter" to candidate.lastDecisionScore,
                        "eligibleAfter" to candidate.lastEligible,
                        "provisionalAfter" to candidate.provisional,
                        "lowStreak" to candidate.lowStreak,
                        "failStreak" to candidate.failStreak,
                        "awaitingConfirm" to routineResult.awaitingConfirm,
                        "commitResult" to routineResult.reason,
                    ),
                ),
            )
            emitQuarantineTransition(
                plan.nodeKey, plan.nodeName, wasActiveBefore, hadMarkerBefore, candidate, input.nowWallMs,
            )
            if (signal.isCancelled || routineSample.outcome != SampleOutcome.COMMITTED || routineResult.discarded) {
                engine.invalidateConfirm(snapshot, plan.nodeKey)
                if (snapshot.inFlight != null) engine.completeSlot(snapshot, input.nowWallMs, jitter)
                publishTaskCompleted("槽位已取消 ${plan.nodeName}", snapshot)
                return SchedulerTickResult("slot_cancelled", message = "槽位已取消")
            }
            confirmRequested = routineResult.awaitingConfirm
            if (routineResult.awaitingConfirm) {
                confirmAttempted = true
                if (policy.relativeTop8Enabled) {
                    emit(
                        "scheduler-events/1", "confirm_attempt",
                        mapOf(
                            "slotId" to plan.slotId,
                            "nodeId" to DiagnosticsPrivacy.stableShortHash(plan.nodeKey),
                            "nodeName" to plan.nodeName,
                            "attempt" to candidate.confirmAttempts + 1,
                            "budgetBytes" to (policy.confirmSampleBytes + policy.requestOverheadBytes),
                            "retestAtMs" to candidate.retestAfterMs,
                            "triggerCode" to confirmTriggerCode?.name.orEmpty(),
                        ),
                    )
                }
                publishTaskRunning("正在确认 ${plan.nodeName}（CONFIRM）...", snapshot)
                val confirmHadMarker = candidate.quarantineUntilMs != 0L
                val confirmWasActive = candidate.isQuarantined(input.nowWallMs)
                val confirm = session.probeConfirm(candidate.node, signal)
                val confirmSample = toSample(snapshot, plan, confirm, SampleKind.CONFIRM, policy.confirmSampleBytes, candidate, input.nowWallMs)
                chargeProbeResult(snapshot, confirm, input)
                val confirmResult = engine.recordSample(
                    snapshot,
                    confirmSample,
                    input.nowWallMs,
                    input.nowElapsedMs,
                    jitter,
                    canAffordConfirm = false,
                    currentHealthy = input.currentHealthy,
                    autoSelect = store.loadAutoSelect(),
                    scopeKeys = slotScopeKeys,
                )
                lastSampleOutcome = confirmSample.outcome.name
                emit(
                    "probe-samples/1", "probe_sample",
                    sampleEventFields(
                        snapshot, plan.slotId, plan.nodeKey, plan.nodeName, "CONFIRM", confirm, confirmSample,
                        mapOf(
                            "scoreAfter" to candidate.lastDecisionScore,
                            "eligibleAfter" to candidate.lastEligible,
                            "provisionalAfter" to candidate.provisional,
                            "lowStreak" to candidate.lowStreak,
                            "failStreak" to candidate.failStreak,
                            "commitResult" to confirmResult.reason,
                        ),
                    ),
                )
                emitQuarantineTransition(
                    plan.nodeKey, plan.nodeName, confirmWasActive, confirmHadMarker, candidate, input.nowWallMs,
                )
                if (signal.isCancelled || confirmSample.outcome != SampleOutcome.COMMITTED || confirmResult.discarded) {
                    val rejectReason = if (signal.isCancelled || confirmSample.outcome != SampleOutcome.COMMITTED) {
                        "cancelled"
                    } else {
                        "confirm_invalid"
                    }
                    if (policy.relativeTop8Enabled) {
                        emit(
                            "scheduler-events/1", "confirm_rejected",
                            mapOf(
                                "slotId" to plan.slotId,
                                "nodeId" to DiagnosticsPrivacy.stableShortHash(plan.nodeKey),
                                "nodeName" to plan.nodeName,
                                "reason" to rejectReason,
                                "attempts" to candidate.confirmAttempts,
                                "budgetBytes" to (policy.confirmSampleBytes + policy.requestOverheadBytes),
                                "retestAtMs" to candidate.retestAfterMs,
                            ),
                        )
                    }
                    engine.invalidateConfirm(snapshot, plan.nodeKey)
                    if (snapshot.inFlight != null) engine.completeSlot(snapshot, input.nowWallMs, jitter)
                    publishTaskCompleted("槽位已取消 ${plan.nodeName}", snapshot)
                    return SchedulerTickResult("slot_cancelled", message = "槽位已取消")
                }
                if (policy.relativeTop8Enabled && candidate.confirmSpeedMbps == null) {
                    emit(
                        "scheduler-events/1", "confirm_rejected",
                        mapOf(
                            "slotId" to plan.slotId,
                            "nodeId" to DiagnosticsPrivacy.stableShortHash(plan.nodeKey),
                            "nodeName" to plan.nodeName,
                            "reason" to when {
                                !confirmSample.validSample -> "confirm_invalid"
                                candidate.lastDecisionCode.isNotBlank() -> candidate.lastDecisionCode
                                else -> "confirm_failed"
                            },
                            "attempts" to candidate.confirmAttempts,
                            "budgetBytes" to (policy.confirmSampleBytes + policy.requestOverheadBytes),
                            "retestAtMs" to candidate.retestAfterMs,
                            "bytesRead" to confirm.bytesRead,
                        ),
                    )
                }
            }
        } finally {
            runCatching { session.close() }
            emitProbeCore("probe_core_closed", "slot", 1, probeCoreStartedMs)
            if (activeSignal === signal) activeSignal = null
        }
        if (snapshot.inFlight != null) engine.completeSlot(snapshot, input.nowWallMs, jitter)
        if (!stateAlive(input.subscriptionId)) {
            publishTaskCompleted("测速结果已丢弃：订阅已删除", snapshot)
            return deletedResult(snapshot, input.subscriptionId, input.profileId)
        }
        if (stateStore.subscriptionEpoch(input.subscriptionId) != slotEpoch) {
            publishTaskCompleted("测速结果已丢弃：订阅已变更", snapshot)
            return staleEpochResult(snapshot, input.subscriptionId, input.profileId)
        }

        val autoSelect = store.loadAutoSelect()
        val rawDecision = engine.decideSwitch(
            snapshot, plan.nodeKey, input.currentHealthy, autoSelect, input.nowWallMs, slotScopeKeys,
        )
        // CONFIRM_REQUIRED is only truthful when the routine qualified for CONFIRM and the slot
        // stopped before a confirm result. A routine that never qualified, or a confirm that was
        // actually attempted and failed, is REJECT_NOT_ELIGIBLE instead of a misleading
        // "needs CONFIRM" code.
        val triggerCode = confirmTriggerCode
        val decision = if (!rawDecision.accepted &&
            rawDecision.decisionCode == DecisionCode.CONFIRM_REQUIRED &&
            (!confirmRequested || confirmAttempted)
        ) {
            when {
                policy.relativeTop8Enabled && candidate.retestReason == RetestReason.CONFIRM_FAILED -> rawDecision.copy(
                    decisionCode = DecisionCode.REJECT_CONFIRM_COOLDOWN,
                    reason = "CONFIRM sample failed/invalid/quality; cooldown ${policy.confirmFailureCooldownMs}ms",
                )
                policy.relativeTop8Enabled && triggerCode == DecisionCode.REJECT_CONFIRM_COOLDOWN -> rawDecision.copy(
                    decisionCode = DecisionCode.REJECT_CONFIRM_COOLDOWN,
                    reason = "CONFIRM attempt limit reached within sample TTL",
                )
                policy.relativeTop8Enabled && triggerCode == DecisionCode.REJECT_ACTIVE_REF_STALE -> rawDecision.copy(
                    decisionCode = DecisionCode.REJECT_ACTIVE_REF_STALE,
                    reason = "ACTIVE_REF_STALE: active reference needs calibration/recheck",
                )
                else -> rawDecision.copy(
                    decisionCode = DecisionCode.REJECT_NOT_ELIGIBLE,
                    reason = if (confirmAttempted) {
                        "CONFIRM sample did not produce a valid eligible confirmation"
                    } else {
                        "routine sample did not qualify for CONFIRM"
                    },
                )
            }
        } else {
            rawDecision
        }
        val slotDecisionDiag = relativeDiagnosticFields(
            snapshot, input.subscriptionId, input.profileId, plan.nodeKey, input.nowWallMs,
        )
        emit(
            "decisions/1", "switch_decision",
            mapOf(
                "slotId" to plan.slotId,
                "relatedEventId" to plan.slotId,
                "nodeId" to DiagnosticsPrivacy.stableShortHash(plan.nodeKey),
                "nodeName" to plan.nodeName,
                "decision" to if (decision.accepted) "ACCEPTED" else "REJECTED",
                "decisionCode" to decision.decisionCode.name,
                "reason" to decision.reason,
                "currentEffectiveScore" to decision.currentEffectiveScore,
                "currentConfidence" to decision.currentConfidence,
                "currentReferenceSpeedMbps" to decision.currentReferenceSpeedMbps,
                "requiresOrderedFailover" to decision.requiresOrderedFailover,
                "candidateRoutineScore" to candidate.routineScore,
                "candidateConfirmScore" to candidate.confirmScore,
                "candidateConfirmSpeedMbps" to candidate.confirmSpeedMbps,
                "candidateTemporalStable" to candidate.lastStable,
                "switchMargin" to policy.switchMargin,
                "speedRatioThreshold" to policy.speedRatioThreshold,
                "currentHealthy" to input.currentHealthy,
                "autoSelect" to autoSelect,
                "manualLocked" to (snapshot.manualNodeKey != null && snapshot.manualNodeKey == snapshot.activeNodeKey),
                "mode" to if (autoSelect) "auto" else "manual",
                "retestReason" to candidate.retestReason,
            ) + slotDecisionDiag,
        )
        if (policy.relativeTop8Enabled &&
            (decision.decisionCode == DecisionCode.REJECT_ACTIVE_REF_STALE ||
                confirmTriggerCode == DecisionCode.REJECT_ACTIVE_REF_STALE)
        ) {
            emit(
                "scheduler-events/1", "active_ref_stale",
                mapOf(
                    "slotId" to plan.slotId,
                    "nodeId" to DiagnosticsPrivacy.stableShortHash(plan.nodeKey),
                    "nodeName" to plan.nodeName,
                    "decisionCode" to decision.decisionCode.name,
                    "activeRefSpeedMbps" to snapshot.activeRefSpeedMbps,
                    "activeRefMeasuredAtMs" to snapshot.activeRefMeasuredAtMs,
                    "activeRefSource" to snapshot.activeRefSource.name,
                    "reason" to "ACTIVE_REF_STALE",
                ),
            )
        }
        if (policy.relativeTop8Enabled && plan.role == SlotRole.RETEST) {
            if (candidate.recheckPriority || candidate.retestReason == RetestReason.RELATIVE_RECHECK) {
                candidate.recheckPriority = false
                if (candidate.retestReason == RetestReason.RELATIVE_RECHECK) {
                    candidate.retestReason = ""
                    candidate.retestAfterMs = 0L
                }
            }
            if (candidate.retestReason == RetestReason.CONFIRM_FAILED &&
                candidate.retestAfterMs <= input.nowWallMs
            ) {
                candidate.retestReason = ""
                candidate.retestAfterMs = 0L
            }
        }
        if (!decision.accepted && decision.decisionCode in setOf(
                DecisionCode.REJECT_DWELL,
                DecisionCode.REJECT_COOLDOWN,
            )
        ) {
            val hasConfirm = if (policy.relativeTop8Enabled) {
                hasCachedConfirmEvidence(snapshot, candidate, input.nowWallMs)
            } else {
                candidate.confirmEligible && candidate.confirmSpeedMbps != null
            }
            if (hasConfirm) {
                // A confirmed candidate rejected only by dwell/cooldown must be reconsidered
                // automatically once that window expires, instead of disappearing for the 2h TTL.
                val deferUntil = when (decision.decisionCode) {
                    DecisionCode.REJECT_DWELL -> {
                        val activeState = snapshot.activeNodeKey?.let { snapshot.candidates[it] }
                        val switchedAt = activeState?.lastSwitchSuccessAtMs ?: 0L
                        if (switchedAt > 0L) switchedAt + policy.minDwellMs else input.nowWallMs + policy.minDwellMs
                    }
                    else -> candidate.switchCooldownUntilMs
                }.coerceAtLeast(input.nowWallMs + 1_000L)
                candidate.retestAfterMs = maxOf(candidate.retestAfterMs, deferUntil)
                if (policy.relativeTop8Enabled) {
                    candidate.retestReason = if (decision.decisionCode == DecisionCode.REJECT_DWELL) {
                        RetestReason.DWELL
                    } else {
                        RetestReason.SWITCH_COOLDOWN
                    }
                }
                emit(
                    "scheduler-events/1", "switch_deferred",
                    mapOf(
                        "slotId" to plan.slotId,
                        "nodeId" to DiagnosticsPrivacy.stableShortHash(plan.nodeKey),
                        "nodeName" to plan.nodeName,
                        "decisionCode" to decision.decisionCode.name,
                        "deferUntilMs" to deferUntil,
                        "retestReason" to candidate.retestReason,
                    ),
                )
                emit(
                    "scheduler-events/1", "confirm_deferred",
                    mapOf(
                        "slotId" to plan.slotId,
                        "nodeId" to DiagnosticsPrivacy.stableShortHash(plan.nodeKey),
                        "nodeName" to plan.nodeName,
                        "reason" to when (decision.decisionCode) {
                            DecisionCode.REJECT_DWELL -> "dwell"
                            else -> "switch_cooldown"
                        },
                        "retestAtMs" to deferUntil,
                        "attempts" to candidate.confirmAttempts,
                        "budgetBytes" to (policy.confirmSampleBytes + policy.requestOverheadBytes),
                        "untilMs" to deferUntil,
                    ),
                )
            }
        }
        if (decision.accepted && snapshot.selectionVersion != selectionAtStart) {
            decisionOutcome = "STALE_SELECTION"
            emit(
                "decisions/1", "switch_result",
                mapOf(
                    "result" to "STALE_SELECTION",
                    "nodeId" to DiagnosticsPrivacy.stableShortHash(plan.nodeKey),
                    "selectionVersionBefore" to selectionAtStart,
                    "selectionVersionAfter" to snapshot.selectionVersion,
                ),
            )
        } else if (decision.accepted) {
            if (!stateAlive(input.subscriptionId) || stateStore.subscriptionEpoch(input.subscriptionId) != slotEpoch) {
                publishTaskCompleted("测速结果已丢弃：订阅已变更", snapshot)
                return staleEpochResult(snapshot, input.subscriptionId, input.profileId)
            }
            val pool = buildPool(snapshot, input.subscriptionId, input.profileId, input.nowWallMs)
            // Persist updated candidate scores before asking the platform to switch, otherwise
            // Android/Windows read the stale score store during core reload and show "--".
            savePoolAndScores(snapshot, pool, input.subscriptionId, input.profileId)
            publishTaskRunning("正在切换节点到 ${plan.nodeName}...", snapshot)
            val ok = runCatching { runtime.switchToNode(input.subscriptionId, input.profileId, pool, plan.nodeKey) }.getOrDefault(false)
            engine.recordSwitchResult(snapshot, plan.nodeKey, ok, input.nowWallMs, reason = "auto")
            decisionOutcome = if (ok) "SUCCESS" else "FAILED"
            if (ok) {
                // Rebuild after activeNodeKey moved so the persisted pool lists the new active first.
                val committedPool = buildPool(snapshot, input.subscriptionId, input.profileId, input.nowWallMs)
                savePoolAndScores(snapshot, committedPool, input.subscriptionId, input.profileId)
                runtime.syncActivePool(input.subscriptionId, input.profileId, committedPool)
                publishActiveMetrics(snapshot, input.profileId, plan.nodeKey)
                switched = true
            } else {
                // Keep cached confirm evidence reusable after the switch-failure cooldown.
                if (policy.relativeTop8Enabled) {
                    candidate.retestAfterMs = candidate.switchCooldownUntilMs
                    candidate.retestReason = RetestReason.SWITCH_COOLDOWN
                }
                emit(
                    "scheduler-events/1", "confirm_deferred",
                    mapOf(
                        "slotId" to plan.slotId,
                        "nodeId" to DiagnosticsPrivacy.stableShortHash(plan.nodeKey),
                        "nodeName" to plan.nodeName,
                        "reason" to "switch_cooldown",
                        "attempts" to candidate.confirmAttempts,
                        "budgetBytes" to (policy.confirmSampleBytes + policy.requestOverheadBytes),
                        "retestAtMs" to candidate.retestAfterMs,
                        "untilMs" to candidate.switchCooldownUntilMs,
                    ),
                )
                // Keep the persisted pool/scores aligned with the unchanged active node after a
                // failed switch, including the candidate's updated cooldown bookkeeping.
                val restoredPool = buildPool(snapshot, input.subscriptionId, input.profileId, input.nowWallMs)
                if (restoredPool.nodes.isNotEmpty()) {
                    savePoolAndScores(snapshot, restoredPool, input.subscriptionId, input.profileId)
                    runtime.syncActivePool(input.subscriptionId, input.profileId, restoredPool)
                }
                snapshot.activeNodeKey?.let { activeKey ->
                    publishActiveMetrics(snapshot, input.profileId, activeKey)
                }
                emit("decisions/1", "switch_result", mapOf("result" to "FAILED", "nodeId" to DiagnosticsPrivacy.stableShortHash(plan.nodeKey)))
            }
        } else {
            // Pool maintenance on every committed slot: existing members are reordered by their
            // updated scores, and newly confirmed eligible nodes may enter the non-active tail.
            val pool = buildPool(snapshot, input.subscriptionId, input.profileId, input.nowWallMs)
            if (pool.nodes.isNotEmpty()) {
                savePoolAndScores(snapshot, pool, input.subscriptionId, input.profileId)
                runtime.syncActivePool(input.subscriptionId, input.profileId, pool)
            }
            snapshot.activeNodeKey?.let { activeKey ->
                publishActiveMetrics(snapshot, input.profileId, activeKey)
            }
        }
        emit(
            "scheduler-events/1", "slot_finished",
            mapOf(
                "slotId" to plan.slotId,
                "nodeId" to DiagnosticsPrivacy.stableShortHash(plan.nodeKey),
                "nodeName" to plan.nodeName,
                "testKind" to plan.kind.name,
                "sampleOutcome" to lastSampleOutcome,
                "decisionCode" to decision.decisionCode.name,
                "switchResult" to decisionOutcome,
                "switched" to switched,
                "durationMs" to (input.nowWallMs - plan.startedAtMs).coerceAtLeast(0L),
            ) + relativeDiagnosticFields(
                snapshot, input.subscriptionId, input.profileId, plan.nodeKey, input.nowWallMs,
            ),
        )
        val speedText = String.format(java.util.Locale.US, "%.1f", candidate.lastDecisionSpeedMbps)
        val summary = if (switched) {
            "已切换到 ${plan.nodeName}（${speedText} Mbps，${decision.decisionCode.name}）"
        } else if (decisionOutcome == "FAILED") {
            "切换 ${plan.nodeName} 失败（${speedText} Mbps，${decision.decisionCode.name}）"
        } else {
            "${plan.nodeName} 测速完成：${speedText} Mbps，${decision.decisionCode.name}，未切换"
        }
        publishTaskCompleted(summary, snapshot)
        return SchedulerTickResult(
            if (switched) "switched" else "slot_done",
            switched,
            message = if (switched) "已切换到更优节点：${plan.nodeName}" else "",
        )
    }

    private fun emitQuarantineTransition(
        nodeKey: String,
        nodeName: String,
        wasActiveQuarantine: Boolean,
        hadQurantineMarker: Boolean,
        candidate: NodeCandidateState,
        nowMs: Long,
    ) {
        val quarantinedNow = candidate.isQuarantined(nowMs)
        if (!wasActiveQuarantine && quarantinedNow) {
            emit(
                "scheduler-events/1", "node_quarantined",
                mapOf(
                    "nodeId" to DiagnosticsPrivacy.stableShortHash(nodeKey),
                    "nodeName" to nodeName,
                    "quarantineUntilMs" to candidate.quarantineUntilMs,
                    "quarantineCount" to candidate.quarantineCount,
                    "reason" to candidate.lastQuarantineReason.ifBlank { "unknown" },
                    "lowStreak" to candidate.lastQuarantineLowStreak,
                    "failStreak" to candidate.lastQuarantineFailStreak,
                ),
            )
        } else if (hadQurantineMarker && candidate.quarantineUntilMs == 0L) {
            // Restored only after a successful retest that actually cleared the quarantine marker
            // (merely crossing quarantineUntilMs does not count as restored).
            emit(
                "scheduler-events/1", "node_restored",
                mapOf(
                    "nodeId" to DiagnosticsPrivacy.stableShortHash(nodeKey),
                    "nodeName" to nodeName,
                    "score" to candidate.lastDecisionScore,
                    "eligible" to candidate.lastEligible,
                    "stable" to candidate.lastStable,
                    "reason" to "retest_success",
                ),
            )
        }
    }

    private fun sampleEventFields(
        snapshot: SchedulerSnapshot,
        slotId: String,
        nodeKey: String,
        nodeName: String,
        testKind: String,
        result: ProbeResult,
        sample: NodeSample,
        extra: Map<String, Any?> = emptyMap(),
    ): Map<String, Any?> = linkedMapOf<String, Any?>(
        "slotId" to slotId,
        "relatedEventId" to slotId,
        "nodeId" to DiagnosticsPrivacy.stableShortHash(nodeKey),
        "nodeName" to nodeName,
        "testKind" to testKind,
        "generation" to snapshot.profileGeneration,
        "configVersion" to snapshot.configVersion,
        "speedMbps" to result.score.speedMbps,
        "latencyMs" to sample.latencyMs,
        "bytesRead" to sample.bytesRead,
        "expectedBytes" to sample.expectedBytes,
        "sampleBytes" to sample.sampleBytes,
        "contentLength" to result.contentLength,
        "truncatedByServer" to result.truncatedByServer,
        "truncatedByLimit" to result.truncatedByLimit,
        "attempts" to result.attempts,
        "redirectCount" to result.redirectCount,
        "status" to sample.status,
        "errorClass" to result.errorClass.name,
        "environment" to result.environment.name,
        "outcome" to sample.outcome.name,
        "bodyMs" to result.bodyDurationMs,
        "responseMs" to result.responseDurationMs,
        "totalMs" to result.totalMs,
        "retries" to sample.retries,
        "complete" to result.complete,
    ).apply {
        putAll(relativeDiagnosticFields(
            snapshot, snapshot.subscriptionId, snapshot.profileId, nodeKey, sample.timestampMs, sample.validSample,
        ))
        putAll(extra)
    }

    private fun toSample(
        snapshot: SchedulerSnapshot,
        plan: SlotPlan,
        result: ProbeResult,
        kind: SampleKind,
        sampleBytes: Long,
        candidate: NodeCandidateState,
        nowWallMs: Long,
    ): NodeSample {
        val ok = result.complete
        val aborted = !ok && result.errorClass == ErrorClass.CANCELLED
        val speed = if (ok) result.score.speedMbps else 0.0
        val bytes = result.bytesRead.coerceAtLeast(0L)
        val duration = result.metrics.downloadDurationMs
        val latency = result.metrics.latencyMs.takeIf { it > 0L } ?: -1L
        return NodeSample(
            sampleId = "${plan.slotId}-${kind.name.lowercase()}",
            slotId = plan.slotId,
            subscriptionId = snapshot.subscriptionId,
            profileId = snapshot.profileId,
            nodeKey = candidate.nodeKey,
            generation = snapshot.profileGeneration,
            slotToken = plan.token,
            configVersion = snapshot.configVersion,
            testKind = kind,
            sampleBytes = sampleBytes,
            latencyMs = latency,
            status = result.status,
            bytesRead = bytes,
            speedMbps = speed,
            downloadDurationMs = duration,
            bodyDurationMs = result.bodyDurationMs,
            responseDurationMs = result.responseDurationMs,
            totalMs = result.totalMs,
            environment = result.environment,
            outcome = if (aborted) SampleOutcome.DISCARDED_ABORTED else SampleOutcome.COMMITTED,
            errorClass = result.errorClass,
            timestampMs = nowWallMs,
            retries = (result.attempts - 1).coerceAtLeast(0),
            complete = ok,
            expectedBytes = sampleBytes,
            truncatedByServer = result.truncatedByServer,
            truncatedByLimit = result.truncatedByLimit,
        )
    }

    private fun isConfirmedUsable(c: NodeCandidateState): Boolean =
        c.confirmEligible && c.confirmSpeedMbps != null

    /** Shared admission rule for retained pool members; quarantine requires a successful retest. */
    private fun poolMemberStillUsable(c: NodeCandidateState): Boolean {
        if (c.quarantineUntilMs != 0L) return false
        return c.lastDecisionAtMs <= 0L ||
            c.lastEligible ||
            isConfirmedUsable(c) ||
            c.provisional ||
            c.lastDecisionSpeedMbps >= policy.bootstrapMinSpeedMbps
    }

    /**
     * Full-refresh merge: preserve every still-valid member of the existing optimized pool, add
     * the current chosen active node, then fill remaining slots from the freshly ranked candidates.
     * This prevents a single routine sample from wiping the previously proven pool.
     */
    private fun buildFullRefreshPool(
        snapshot: SchedulerSnapshot,
        subscriptionId: String,
        profileId: String,
        existingPool: CandidatePool?,
        nowMs: Long,
    ): CandidatePool {
        if (policy.relativeTop8Enabled) {
            return buildRelativeTop8Pool(snapshot, subscriptionId, profileId, existingPool, nowMs)
        }
        val base = buildPool(snapshot, subscriptionId, profileId, nowMs, allowRoutineEntries = true)
        val selected = LinkedHashSet<String>()
        snapshot.activeNodeKey?.let { key ->
            val c = snapshot.candidates[key]
            if (c != null && c.quarantineUntilMs == 0L) selected.add(key)
        }
        existingPool?.nodes?.forEach { node ->
            val c = snapshot.candidates[node.uniqueKey()] ?: return@forEach
            if (c.node.port > 0 && c.node.server.isNotBlank() && poolMemberStillUsable(c)) {
                selected.add(node.uniqueKey())
            }
        }
        base.nodes.forEach { node ->
            if (selected.size < policy.poolMax) selected.add(node.uniqueKey())
        }
        val ordered = selected
            .mapNotNull { snapshot.candidates[it] }
            .filter { it.node.port > 0 && it.node.server.isNotBlank() }
            .sortedWith(
                compareByDescending<NodeCandidateState> { it.nodeKey == snapshot.activeNodeKey }
                    .thenByDescending { c -> c.confirmEligible || c.lastEligible }
                    .thenByDescending { c -> c.confirmScore?.takeIf { it > 0.0 } ?: c.lastDecisionScore }
                    .thenByDescending { c ->
                        c.confirmSpeedMbps ?: c.routineMedianSpeedMbps
                    }
                    .thenByDescending { it.lastStable }
                    .thenByDescending { it.lastDecisionAtMs },
            )
            .take(policy.poolMax)
            .map { it.node }
        val groups = existingPool?.groups?.takeIf { it.isNotEmpty() } ?: base.groups
        val rules = existingPool?.rules?.takeIf { it.isNotEmpty() } ?: base.rules
        return CandidatePool(nodes = ordered, groups = groups, rules = rules)
    }

    private fun freshRoutineLatency(c: NodeCandidateState, nowMs: Long): Long =
        engine.freshValidRoutineSample(c, nowMs)?.latencyMs
            ?: c.routineMedianLatencyMs.takeIf { it > 0L }
            ?: Long.MAX_VALUE

    private fun relativeDiagnosticFields(
        snapshot: SchedulerSnapshot,
        subscriptionId: String,
        profileId: String,
        nodeKey: String,
        nowMs: Long,
        sampleValidOverride: Boolean? = null,
    ): Map<String, Any?> {
        val candidate = snapshot.candidates[nodeKey]
        val rank = if (policy.relativeTop8Enabled) {
            val pool = buildRelativeTop8Pool(
                snapshot, subscriptionId, profileId,
                store.loadProfilePool(subscriptionId, profileId), nowMs, emitDiagnostics = false,
            )
            pool.nodes.indexOfFirst { it.uniqueKey() == nodeKey }.takeIf { it >= 0 }?.plus(1)
        } else {
            store.loadProfilePool(subscriptionId, profileId)?.nodes
                ?.indexOfFirst { it.uniqueKey() == nodeKey }?.takeIf { it >= 0 }?.plus(1)
        }
        val activeStatus = if (policy.relativeTop8Enabled) engine.activeRefStatus(snapshot, nowMs) else ActiveRefStatus.UNKNOWN
        return linkedMapOf(
            "validSample" to (sampleValidOverride ?: candidate?.validSamples?.any { it.validSample } ?: false),
            "qualityUsable" to (candidate?.qualityUsable ?: false),
            "degradedUsable" to (candidate?.degradedUsable ?: false),
            "rankingSpeedMbps" to (candidate?.rankingSpeedMbps ?: 0.0),
            "rankingSampleCount" to (candidate?.rankingSampleCount ?: 0),
            "poolRank" to rank,
            "poolReplaceDecision" to (candidate?.lastPoolReplaceDecision?.ifBlank { null }
                ?: if (rank != null) "in_pool:rank=$rank" else "not_in_pool"),
            "activeRefSpeedMbps" to snapshot.activeRefSpeedMbps,
            "activeRefMeasuredAtMs" to snapshot.activeRefMeasuredAtMs,
            "activeRefSource" to snapshot.activeRefSource.name,
            "activeRefStale" to (activeStatus != ActiveRefStatus.FRESH),
            "activeCalibrationAction" to lastCalibrationAction,
        )
    }

    private fun relativeQualified(c: NodeCandidateState, degradedMode: Boolean, nowMs: Long): Boolean {
        if (c.quarantineUntilMs != 0L || c.isQuarantined(nowMs)) return false
        if (engine.freshValidRoutineSample(c, nowMs) == null) return false
        return engine.isQualityUsable(c, nowMs) ||
            (degradedMode && engine.isDegradedUsable(c, nowMs))
    }

    private fun relativePoolComparator(nowMs: Long): Comparator<NodeCandidateState> =
        compareByDescending<NodeCandidateState> { it.rankingSpeedMbps }
            .thenByDescending { it.lastStable }
            .thenBy { freshRoutineLatency(it, nowMs) }
            .thenByDescending { it.lastDecisionAtMs }
            .thenBy { it.nodeKey }

    private fun buildRelativeTop8Pool(
        snapshot: SchedulerSnapshot,
        subscriptionId: String,
        profileId: String,
        existingPool: CandidatePool?,
        nowMs: Long,
        emitDiagnostics: Boolean = true,
    ): CandidatePool {
        val scope = resolveCandidateScope(snapshot, subscriptionId, profileId)
        val scopeKeys = scope.keys
        val degraded = engine.degradedMode(snapshot, nowMs, scopeKeys)
        val scopeCandidates = scopeKeys.mapNotNull { snapshot.candidates[it] }
        for (c in scopeCandidates) engine.refreshCandidateQuality(c, nowMs)
        val existingKeys = existingPool?.nodes?.map { it.uniqueKey() }.orEmpty()
        val existingKeySet = existingKeys.toSet()
        val activeKey = snapshot.activeNodeKey
        val activeCandidate = activeKey?.let { snapshot.candidates[it] }

        val maxNonActive = (policy.poolMax - 1).coerceAtLeast(0)
        val resultKeys = LinkedHashSet<String>()
        if (activeCandidate != null && activeCandidate.node.port > 0 &&
            activeCandidate.node.server.isNotBlank() &&
            activeCandidate.quarantineUntilMs == 0L && !activeCandidate.isQuarantined(nowMs)
        ) {
            resultKeys.add(activeCandidate.nodeKey)
        }

        val qualified = scopeCandidates
            .filter { it.nodeKey != activeKey && relativeQualified(it, degraded, nowMs) }
            .filter { it.node.port > 0 && it.node.server.isNotBlank() }
            .sortedWith(relativePoolComparator(nowMs))
        val incumbents = qualified.filter { it.nodeKey in existingKeySet }.toMutableList()
        val challengers = qualified.filter { it.nodeKey !in existingKeySet }

        if (incumbents.size > maxNonActive) {
            incumbents.subList(maxNonActive, incumbents.size).clear()
        }
        val freshSelected = ArrayList<NodeCandidateState>()
        val current = incumbents.sortedWith(relativePoolComparator(nowMs)).toMutableList()
        var challengerIndex = 0
        // Stale/legacy pool members are replaceable without hysteresis: use free fresh capacity
        // first, then apply 1.10/1.15 hysteresis to any remaining challengers once fresh slots fill.
        while (current.size < maxNonActive && challengerIndex < challengers.size) {
            current.add(challengers[challengerIndex])
            challengerIndex++
        }
        if (current.size > 1) {
            val reSorted = current.sortedWith(relativePoolComparator(nowMs))
            current.clear()
            current.addAll(reSorted)
        }
        while (challengerIndex < challengers.size) {
            val challenger = challengers[challengerIndex++]
            val weakest = current.lastOrNull() ?: break
            val base = weakest.rankingSpeedMbps
            val speed = challenger.rankingSpeedMbps
            val threshold = if (challenger.rankingSampleCount < 2) {
                policy.poolReplaceRatioSingleSample
            } else {
                policy.poolReplaceRatio
            }
            val replace = base <= 0.0 || speed >= base * threshold
            if (replace) {
                current.remove(weakest)
                current.add(challenger)
                val reSorted = current.sortedWith(relativePoolComparator(nowMs))
                current.clear()
                current.addAll(reSorted)
                challenger.lastPoolReplaceDecision = "replace:ratio_threshold"
                if (emitDiagnostics) emit(
                    "scheduler-events/1", "pool_replace_decision",
                    mapOf(
                        "nodeId" to DiagnosticsPrivacy.stableShortHash(challenger.nodeKey),
                        "nodeName" to challenger.node.name,
                        "decision" to "replace",
                        "reason" to "ratio_threshold",
                        "candidateRankingSpeedMbps" to speed,
                        "weakestRankingSpeedMbps" to base,
                        "thresholdRatio" to threshold,
                        "candidateSampleCount" to challenger.rankingSampleCount,
                        "weakestNodeId" to DiagnosticsPrivacy.stableShortHash(weakest.nodeKey),
                    ),
                )
            } else {
                challenger.lastPoolReplaceDecision = "reject:ratio_below_threshold"
                if (emitDiagnostics) emit(
                    "scheduler-events/1", "pool_replace_decision",
                    mapOf(
                        "nodeId" to DiagnosticsPrivacy.stableShortHash(challenger.nodeKey),
                        "nodeName" to challenger.node.name,
                        "decision" to "reject",
                        "reason" to "ratio_below_threshold",
                        "candidateRankingSpeedMbps" to speed,
                        "weakestRankingSpeedMbps" to base,
                        "thresholdRatio" to threshold,
                        "candidateSampleCount" to challenger.rankingSampleCount,
                    ),
                )
            }
        }
        freshSelected.addAll(current)
        freshSelected.forEach { resultKeys.add(it.nodeKey) }

        // Fill remaining display slots with degradedUsable candidates first (quality already ranked),
        // then preserve stale/legacy/seed pool members as fallback display/retest targets.
        if (resultKeys.size < policy.poolMax) {
            val degradedDisplay = scopeCandidates
                .filter { it.nodeKey !in resultKeys && it.nodeKey != activeKey }
                .filter {
                    it.node.port > 0 && it.node.server.isNotBlank() &&
                        it.quarantineUntilMs == 0L && !it.isQuarantined(nowMs)
                }
                .filter { engine.freshValidRoutineSample(it, nowMs) != null && engine.isDegradedUsable(it, nowMs) }
                .sortedWith(relativePoolComparator(nowMs))
            for (c in degradedDisplay) {
                if (resultKeys.size >= policy.poolMax) break
                resultKeys.add(c.nodeKey)
            }
        }
        if (resultKeys.size < policy.poolMax) {
            val fallbackKeys = LinkedHashSet<String>()
            existingKeys.forEach { if (it != activeKey && it !in resultKeys) fallbackKeys.add(it) }
            scope.nodes.forEach { n ->
                val c = snapshot.candidates[n.uniqueKey()] ?: return@forEach
                if ((c.source == NodeSource.SEED || c.source == NodeSource.LEGACY) && c.nodeKey != activeKey) {
                    fallbackKeys.add(c.nodeKey)
                }
            }
            for (key in fallbackKeys) {
                if (resultKeys.size >= policy.poolMax) break
                val c = snapshot.candidates[key] ?: continue
                if (c.quarantineUntilMs != 0L || c.isQuarantined(nowMs)) continue
                if (c.node.port <= 0 || c.node.server.isBlank()) continue
                resultKeys.add(key)
            }
        }

        val ordered = resultKeys.mapNotNull { key ->
            snapshot.candidates[key]?.node ?: scope.nodes.firstOrNull { it.uniqueKey() == key }
        }.distinctBy { it.uniqueKey() }.take(policy.poolMax)
        val catalog = store.loadNodeCatalog(subscriptionId)
        val groups = existingPool?.groups?.takeIf { it.isNotEmpty() } ?: catalog.groups
        val rules = existingPool?.rules?.takeIf { it.isNotEmpty() } ?: catalog.rules
        val qualityCount = scopeCandidates.count { engine.isQualityUsable(it, nowMs) }
        val degradedCount = scopeCandidates.count { engine.isDegradedUsable(it, nowMs) }
        ordered.forEachIndexed { idx, n ->
            snapshot.candidates[n.uniqueKey()]?.lastPoolReplaceDecision =
                "in_pool:rank=${idx + 1}"
        }
        for (c in scopeCandidates) {
            if (c.lastPoolReplaceDecision.isBlank()) c.lastPoolReplaceDecision = "not_in_pool"
        }
        if (emitDiagnostics && (!snapshot.degradedModeKnown || snapshot.lastDegradedMode != degraded)) {
            emit(
                "scheduler-events/1", "degraded_mode_changed",
                mapOf(
                    "degradedMode" to degraded,
                    "previousDegradedMode" to if (snapshot.degradedModeKnown) snapshot.lastDegradedMode else null,
                    "qualityUsableCount" to qualityCount,
                    "degradedUsableCount" to degradedCount,
                    "scopeCount" to scopeKeys.size,
                ),
            )
            snapshot.lastDegradedMode = degraded
            snapshot.degradedModeKnown = true
        }
        if (emitDiagnostics) emit(
            "scheduler-events/1", "pool_built",
            mapOf(
                "poolCount" to ordered.size,
                "poolNodeIds" to ordered.map { DiagnosticsPrivacy.stableShortHash(it.uniqueKey()) },
                "poolRanks" to ordered.mapIndexed { idx, n -> mapOf("nodeId" to DiagnosticsPrivacy.stableShortHash(n.uniqueKey()), "rank" to idx + 1) },
                "degradedMode" to degraded,
                "scopeCount" to scopeKeys.size,
                "qualityUsableCount" to qualityCount,
                "degradedUsableCount" to degradedCount,
            ),
        )
        return CandidatePool(nodes = ordered, groups = groups, rules = rules)
    }

    internal fun buildPool(
        snapshot: SchedulerSnapshot,
        subscriptionId: String,
        profileId: String,
        nowMs: Long,
        allowRoutineEntries: Boolean = false,
    ): CandidatePool {
        syncDynamicPolicy()
        val existing = store.loadProfilePool(subscriptionId, profileId)
        if (policy.relativeTop8Enabled) {
            return buildRelativeTop8Pool(snapshot, subscriptionId, profileId, existing, nowMs)
        }

        val existingKeys = existing?.nodes?.map { it.uniqueKey() }?.toSet().orEmpty()
        val catalog = store.loadNodeCatalog(subscriptionId)
        val activeKey = snapshot.activeNodeKey
        val ranked = snapshot.candidates.values
            .filter { it.node.port > 0 && it.node.server.isNotBlank() }
            .filter { c ->
                val notQuarantined = c.quarantineUntilMs == 0L
                val isActive = c.nodeKey == activeKey && c.source != NodeSource.SEED && notQuarantined
                val isSeed = c.source == NodeSource.SEED
                val ownSampled = !isSeed && c.lastDecisionAtMs > 0L
                val existingMember = c.nodeKey in existingKeys && !isSeed
                val confirmedUsable = isConfirmedUsable(c)
                val routineUsable = c.lastEligible || c.routineEligible
                val routableNew = ownSampled && notQuarantined && (
                    confirmedUsable ||
                        c.provisional ||
                        (allowRoutineEntries && routineUsable)
                    )
                val existingStillUsable = existingMember && poolMemberStillUsable(c)
                isActive || existingStillUsable || routableNew
            }
            .sortedWith(
                compareByDescending<NodeCandidateState> { it.nodeKey == activeKey }
                    .thenByDescending { c -> c.confirmEligible || c.lastEligible }
                    .thenByDescending { c -> c.confirmScore?.takeIf { it > 0.0 } ?: c.lastDecisionScore }
                    .thenByDescending { c ->
                        c.confirmSpeedMbps ?: listOfNotNull(
                            c.routineMedianSpeedMbps.takeIf { it > 0.0 },
                            c.lastDecisionSpeedMbps.takeIf { it > 0.0 },
                        ).maxOrNull() ?: 0.0
                    }
                    .thenByDescending { it.lastStable }
                    .thenByDescending { it.lastDecisionAtMs }
            )
            .take(policy.poolMax)
            .map { it.node }
        val groups = existing?.groups?.takeIf { it.isNotEmpty() } ?: catalog.groups
        val rules = existing?.rules?.takeIf { it.isNotEmpty() } ?: catalog.rules
        return CandidatePool(nodes = ranked, groups = groups, rules = rules)
    }

    private fun publishActiveMetrics(
        snapshot: SchedulerSnapshot,
        profileId: String,
        nodeKey: String,
    ) {
        val record = candidateScoreRecord(snapshot, nodeKey) ?: return
        val candidate = snapshot.candidates[nodeKey]
        runtime.updateActiveMetrics(
            profileId = profileId,
            record = record,
            rankingSpeedMbps = candidate?.rankingSpeedMbps ?: 0.0,
            rankingSampleCount = candidate?.rankingSampleCount ?: 0,
            activeRefSpeedMbps = snapshot.activeRefSpeedMbps,
            activeRefMeasuredAtMs = snapshot.activeRefMeasuredAtMs,
            activeRefSource = snapshot.activeRefSource,
        )
    }

    private fun candidateScoreRecord(snapshot: SchedulerSnapshot, nodeKey: String): NodeScoreRecord? {
        val c = snapshot.candidates[nodeKey] ?: return null
        return NodeScoreRecord(
            nodeKey = c.nodeKey,
            nodeName = c.node.name,
            speedMbps = c.lastDecisionSpeedMbps,
            latencyMs = c.routineMedianLatencyMs.coerceAtLeast(-1L),
            successRate = c.successRateRecent,
            score = c.lastDecisionScore,
            label = c.lastLabel,
            speedGrade = c.lastLabel.firstOrNull()?.toString().orEmpty(),
            latencyGrade = c.lastLabel.getOrNull(1)?.toString().orEmpty(),
            eligible = c.lastEligible,
            reason = if (c.quarantineUntilMs > 0L) "quarantined" else "ok",
            timestamp = c.lastDecisionAtMs,
            stable = c.lastStable,
        )
    }

    private fun savePoolAndScores(snapshot: SchedulerSnapshot, pool: CandidatePool, subscriptionId: String, profileId: String) {
        if (pool.nodes.isEmpty()) return
        store.saveProfilePool(subscriptionId, profileId, pool)
        val poolKeys = pool.nodes.map { it.uniqueKey() }.toSet()
        val scores = snapshot.candidates.keys
            .filter { it in poolKeys }
            .mapNotNull { candidateScoreRecord(snapshot, it) }
        store.saveProfileScores(subscriptionId, profileId, scores)
    }

    private fun applyConfigFingerprint(
        snapshot: SchedulerSnapshot,
        prefs: RefreshPreferences,
        nowWallMs: Long,
    ) {
        val raw = listOf(
            prefs.latencyTestUrl,
            prefs.speedTestUrl,
            policy.routineSampleBytes.toString(),
            policy.confirmSampleBytes.toString(),
        ).joinToString("|")
        val digest = java.security.MessageDigest.getInstance("SHA-256").digest(raw.toByteArray(Charsets.UTF_8))
        val fingerprint = digest.take(8).joinToString("") { String.format(java.util.Locale.US, "%02x", it) }
        val previous = snapshot.configFingerprint
        if (previous.isEmpty()) {
            snapshot.configFingerprint = fingerprint
            return
        }
        if (previous == fingerprint) return
        snapshot.configFingerprint = fingerprint
        snapshot.configVersion += 1
        snapshot.profileGeneration += 1
        snapshot.inFlight = null
        snapshot.activeRefSpeedMbps = null
        snapshot.activeRefMeasuredAtMs = 0L
        snapshot.activeRefSource = ActiveRefSource.UNKNOWN
        snapshot.preCalibrationRefSpeedMbps = null
        snapshot.activeSevereTriggerSuppressedUntilMs = 0L
        snapshot.activeCalibrationBackoffUntilMs = 0L
        snapshot.pendingRelativeRecheck.clear()
        val retestAnchor = nowWallMs - policy.maxRetestAgeMs - 1L
        for (c in snapshot.candidates.values) {
            c.validSamples.clear()
            c.confirmSpeedMbps = null
            c.confirmScore = null
            c.confirmEligible = false
            c.routineMedianSpeedMbps = 0.0
            c.routineMedianLatencyMs = -1L
            c.routineScore = 0.0
            c.routineEligible = false
            c.rankingSpeedMbps = 0.0
            c.rankingSampleCount = 0
            c.qualityUsable = false
            c.degradedUsable = false
            c.confirmAttempts = 0
            c.confirmAttemptsFirstAtMs = 0L
            c.retestReason = ""
            c.lastDecisionCode = ""
            c.lastConfirmDecisionAtMs = 0L
            c.lastConfirmTriggerCode = ""
            c.lastConfirmTriggerAtMs = 0L
            c.recheckPriority = false
            c.lastDecisionKind = null
            c.lastDecisionAtMs = 0L
            c.lastDecisionSpeedMbps = 0.0
            c.lastEligible = false
            c.lastStable = false
            c.lastLabel = ""
            c.provisional = false
            if (c.source != NodeSource.SEED && c.source != NodeSource.HISTORICAL) {
                c.source = if (c.lastScore > 0.0) NodeSource.LEGACY else NodeSource.FRESH
            }
            c.lastTestedAtMs = retestAnchor
            c.retestAfterMs = 0L
            c.lowStreak = 0
            c.failStreak = 0
            c.lowStreakSlots.clear()
            c.failStreakSlots.clear()
            c.quarantineUntilMs = 0L
            c.quarantineCount = 0
        }
        emit(
            "scheduler-events/1", "config_changed",
            mapOf(
                "configVersion" to snapshot.configVersion,
                "profileGeneration" to snapshot.profileGeneration,
                "configFingerprint" to fingerprint,
            ),
        )
    }

    private fun emit(schema: String, event: String, fields: Map<String, Any?>) {
        val sink = diagnostics ?: return
        runCatching {
            sink.emit(
                schema,
                event,
                fields + mapOf("source" to "scheduler"),
            )
        }
    }
}
