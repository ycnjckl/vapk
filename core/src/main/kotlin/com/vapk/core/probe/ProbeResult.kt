package com.vapk.core.probe

import com.vapk.core.model.NodeScore
import com.vapk.core.model.NodeTestMetrics
import com.vapk.core.model.ProxyNode

/** Platform probe outcome shared by the Android native prober and Windows temporary Xray prober. */
data class ProbeResult(
    val node: ProxyNode,
    val metrics: NodeTestMetrics,
    val score: NodeScore,
)
