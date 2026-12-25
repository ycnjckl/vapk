package com.vapk.core.subscription

import com.vapk.core.model.CandidatePool
import com.vapk.core.model.ProxyGroup
import com.vapk.core.model.ProxyNode
import com.vapk.core.model.RoutingRule

/** Persistent catalog of every node metadata previously seen for a subscription. */
data class NodeCatalogSnapshot(
    val nodes: List<ProxyNode> = emptyList(),
    val groups: List<ProxyGroup> = emptyList(),
    val rules: List<RoutingRule> = emptyList(),
) {
    fun toCandidatePool(): CandidatePool = CandidatePool(
        nodes = nodes,
        groups = groups,
        rules = rules,
    )
}

/**
 * Merges freshly fetched subscription nodes into the long-lived node catalog.
 * Pinned/manual/active/last-good entries are always reserved within the capacity limit;
 * fresh nodes come first otherwise and update metadata for re-seen nodes.
 */
object NodeCatalog {
    const val DEFAULT_MAX_NODES = 400

    fun merge(
        existing: NodeCatalogSnapshot,
        fresh: CandidatePool,
        maxNodes: Int = DEFAULT_MAX_NODES,
        protectKeys: Set<String> = emptySet(),
    ): NodeCatalogSnapshot {
        val limit = maxNodes.coerceAtLeast(1)
        val freshByKey = LinkedHashMap<String, ProxyNode>()
        fresh.nodes.forEach { node -> freshByKey[node.uniqueKey()] = node }
        val existingByKey = LinkedHashMap<String, ProxyNode>()
        existing.nodes.forEach { node -> existingByKey.putIfAbsent(node.uniqueKey(), node) }

        // Reserved pinned entries first: fresh metadata wins when available, otherwise existing.
        val protectedNodes = ArrayList<ProxyNode>()
        val protectedSeen = HashSet<String>()
        for (node in fresh.nodes) {
            val key = node.uniqueKey()
            if (key in protectKeys && protectedSeen.add(key)) protectedNodes.add(node)
        }
        for (node in existing.nodes) {
            val key = node.uniqueKey()
            if (key in protectKeys && key !in freshByKey && protectedSeen.add(key)) protectedNodes.add(node)
        }

        val merged = LinkedHashMap<String, ProxyNode>()
        protectedNodes.forEach { node -> merged[node.uniqueKey()] = node }
        freshByKey.values.forEach { node ->
            if (merged.size < limit) merged.putIfAbsent(node.uniqueKey(), node)
        }
        existingByKey.values.forEach { node ->
            if (merged.size < limit) merged.putIfAbsent(node.uniqueKey(), node)
        }
        // If pinned count alone exceeded the limit, keep only the first deterministic entries.
        val nodes = if (merged.size > limit) merged.values.take(limit) else merged.values.toList()

        val groups = if (fresh.groups.isNotEmpty()) fresh.groups else existing.groups
        val rules = if (fresh.rules.isNotEmpty()) fresh.rules else existing.rules
        return NodeCatalogSnapshot(nodes = nodes, groups = groups, rules = rules)
    }
}
