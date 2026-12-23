package com.vapk.tv.service

import android.content.Context
import com.vapk.core.model.CandidatePool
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
    val lastError: String? = null,
    val tagsByNodeKey: Map<String, String> = emptyMap(),
    val nodeKeyByTag: Map<String, String> = emptyMap(),
    val activePool: CandidatePool? = null,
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
        update { it.copy(updateRunning = running, updateStatus = status) }
    }

    fun setError(message: String?) {
        update { it.copy(lastError = message) }
    }
}
