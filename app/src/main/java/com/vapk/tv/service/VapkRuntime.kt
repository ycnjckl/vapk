package com.vapk.tv.service

import android.content.Context
import com.vapk.core.model.CandidatePool
import com.vapk.core.scheduler.ActiveRefSource
import com.vapk.tv.data.AppRepository

data class RuntimeState(
    val serviceRunning: Boolean = false,
    val connected: Boolean = false,
    val statusText: String = "未连接",
    val subscriptionId: String? = null,
    val subscriptionName: String = "",
    val activeNodeKey: String? = null,
    val activeNodeTag: String? = null,
    val activeNodeName: String = "",
    val activeLabel: String = "--",
    val activeSpeedMbps: Double = 0.0,
    val activeLatencyMs: Long = -1,
    val updateRunning: Boolean = false,
    val updateStatus: String = "空闲",
    val updateCurrent: String = "空闲",
    val updatePrevious: String = "暂无已完成任务",
    val updateDetail: String = "调度：等待任务",
    val lastError: String? = null,
    val tagsByNodeKey: Map<String, String> = emptyMap(),
    val nodeKeyByTag: Map<String, String> = emptyMap(),
    val activePool: CandidatePool? = null,
    /** Result of the latest active-path health check; used to gate scheduler switching. */
    val lastHealthHealthy: Boolean = true,
    /** TTL-valid ROUTINE median used by scheduler ranking. */
    val activeRankingSpeedMbps: Double = 0.0,
    val activeRankingSampleCount: Int = 0,
    /** Current active reference speed used for switching thresholds. */
    val activeRefSpeedMbps: Double? = null,
    val activeRefMeasuredAtMs: Long = 0L,
    val activeRefSource: ActiveRefSource? = null,
)

interface RuntimeListener {
    fun onRuntimeChanged(state: RuntimeState)
}

object VapkRuntime {
    @Volatile
    private var state = RuntimeState()

    private val listeners = java.util.concurrent.CopyOnWriteArrayList<RuntimeListener>()
    private lateinit var appContext: Context

    fun init(context: Context) {
        appContext = context.applicationContext
    }

    fun context(): Context = appContext

    fun state(): RuntimeState = state

    fun addListener(listener: RuntimeListener) {
        if (!listeners.contains(listener)) listeners.add(listener)
    }

    fun removeListener(listener: RuntimeListener) {
        listeners.remove(listener)
    }

    fun update(transform: (RuntimeState) -> RuntimeState) {
        val snapshot: RuntimeState
        synchronized(this) {
            state = transform(state)
            snapshot = state
        }
        // Notify outside the lock so a listener cannot deadlock or block state mutations.
        listeners.forEach { runCatching { it.onRuntimeChanged(snapshot) } }
    }

    fun refreshSubscriptionInfo() {
        val sub = AppRepository.activeSubscription()
        update {
            it.copy(
                subscriptionId = sub?.id,
                subscriptionName = sub?.name ?: "未选择订阅",
            )
        }
    }

    fun setUpdateState(running: Boolean, status: String) {
        update {
            if (running) {
                val current = status.ifBlank { "正在执行任务..." }
                it.copy(
                    updateRunning = true,
                    updateStatus = current,
                    updateCurrent = current,
                )
            } else {
                it.copy(
                    updateRunning = false,
                    updateStatus = "空闲",
                    updateCurrent = "空闲",
                    updatePrevious = if (status.isNotBlank() && status != "空闲") status else it.updatePrevious,
                )
            }
        }
    }

    fun setTaskStatus(
        running: Boolean,
        current: String,
        previous: String,
        detail: String,
    ) {
        update {
            it.copy(
                updateRunning = running,
                updateStatus = current,
                updateCurrent = current,
                updatePrevious = previous.ifBlank { it.updatePrevious },
                updateDetail = detail.ifBlank { it.updateDetail },
            )
        }
    }

    fun setError(message: String?) {
        update { it.copy(lastError = message) }
    }
}
