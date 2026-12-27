package com.vapk.core.probe

import com.vapk.core.model.NodeScore
import com.vapk.core.model.NodeTestMetrics
import com.vapk.core.model.ProxyNode
import com.vapk.core.scheduler.ErrorClass
import com.vapk.core.scheduler.SampleEnvironment

/** Platform probe outcome produced by the shared [SharedProbeSession]. */
data class ProbeResult(
    val node: ProxyNode,
    val metrics: NodeTestMetrics,
    val score: NodeScore,
    val status: Int = -1,
    val bytesRead: Long = metrics.downloadBytes,
    val totalMs: Long = 0L,
    val bodyDurationMs: Long = metrics.downloadDurationMs,
    val responseDurationMs: Long = 0L,
    val errorClass: ErrorClass = ErrorClass.NONE,
    val environment: SampleEnvironment = SampleEnvironment.OK,
    val complete: Boolean = false,
    val expectedBytes: Long = 0L,
    val contentLength: Long = -1L,
    val truncatedByServer: Boolean = false,
    val truncatedByLimit: Boolean = false,
    val attempts: Int = 1,
    val redirectCount: Int = 0,
)
