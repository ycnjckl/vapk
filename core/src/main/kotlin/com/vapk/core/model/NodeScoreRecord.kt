package com.vapk.core.model

/** Persisted per-node score snapshot shared by the Android and Windows clients. */
data class NodeScoreRecord(
    val nodeKey: String,
    val nodeName: String,
    val speedMbps: Double,
    val latencyMs: Long,
    val successRate: Double,
    val score: Double,
    val label: String,
    val speedGrade: String,
    val latencyGrade: String,
    val eligible: Boolean,
    val reason: String,
    val timestamp: Long,
    val stable: Boolean = false,
)
