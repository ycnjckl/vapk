package com.vapk.core.probe

import com.vapk.core.model.NodeScore
import com.vapk.core.model.NodeTestMetrics
import com.vapk.core.model.ProxyNode

/** Platform probe outcome produced by the shared [SharedProbeSession]. */
data class ProbeResult(
    val node: ProxyNode,
    val metrics: NodeTestMetrics,
    val score: NodeScore,
)
