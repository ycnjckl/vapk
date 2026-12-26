package com.vapk.core.probe

import com.vapk.core.model.ProxyNode
import java.util.Locale

/** Per-node probe diagnostics shared by Windows file logging and Android logcat. */
data class ProbeDiagnostic(
    val timestamp: Long,
    val node: ProxyNode,
    val latencyMs: Long,
    val status: Int,
    val bytesRead: Long,
    val totalMs: Long,
    val bodyDurationMs: Long,
    val responseDurationMs: Long,
    val error: String?,
    val label: String,
    val eligible: Boolean,
    val speedMbps: Double,
) {
    fun formatLine(): String {
        return "$timestamp node=${node.name} server=${node.server}:${node.port} " +
            "latencyMs=$latencyMs status=$status bytes=$bytesRead totalMs=$totalMs " +
            "bodyMs=$bodyDurationMs responseMs=$responseDurationMs " +
            "label=$label eligible=$eligible " +
            "speedMbps=${String.format(Locale.US, "%.2f", speedMbps)}" +
            (error?.let { " error=$it" } ?: "")
    }
}
