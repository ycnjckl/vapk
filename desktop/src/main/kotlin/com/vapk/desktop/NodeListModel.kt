package com.vapk.desktop

import com.vapk.core.scheduler.ActiveRefSource
import com.vapk.core.scheduler.NodeDisplayCatalog
import com.vapk.core.scheduler.NodeDisplayGroup
import com.vapk.core.scheduler.NodeDisplayItem
import com.vapk.core.scheduler.NodeSource
import com.vapk.core.scheduler.SampleKind
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import javax.swing.AbstractListModel

enum class NodeStatusFilter(val label: String) {
    ALL("全部"),
    POOL("进池"),
    ADMITTED("待测"),
    PENDING("待筛选"),
    TESTED("已测"),
    UNTESTED("未测"),
    ABNORMAL("异常"),
}

sealed class NodeListRow {
    data class Header(
        val group: NodeDisplayGroup,
        val count: Int,
        val expanded: Boolean,
        /** Total items in this group before the active query/filter is applied. */
        val totalCount: Int = count,
    ) : NodeListRow()

    data class Item(
        val item: NodeDisplayItem,
        val group: NodeDisplayGroup,
    ) : NodeListRow()

    data class Empty(val message: String) : NodeListRow()
}

object NodeListRows {
    fun matchesQuery(item: NodeDisplayItem, query: String): Boolean {
        val q = query.trim().lowercase(Locale.ROOT)
        if (q.isEmpty()) return true
        val name = item.node.name.lowercase(Locale.ROOT)
        val endpoint = "${item.node.server}:${item.node.port}".lowercase(Locale.ROOT)
        return name.contains(q) || endpoint.contains(q)
    }

    fun matchesFilter(item: NodeDisplayItem, filter: NodeStatusFilter, nowMs: Long): Boolean = when (filter) {
        NodeStatusFilter.ALL -> true
        NodeStatusFilter.POOL -> item.group == NodeDisplayGroup.POOL
        NodeStatusFilter.ADMITTED -> item.group == NodeDisplayGroup.ADMITTED
        NodeStatusFilter.PENDING -> item.group == NodeDisplayGroup.PENDING_SCREEN
        NodeStatusFilter.TESTED -> item.group == NodeDisplayGroup.TESTED
        NodeStatusFilter.UNTESTED -> item.group == NodeDisplayGroup.UNTESTED
        NodeStatusFilter.ABNORMAL ->
            item.quarantineUntilMs > nowMs ||
                item.status.contains("隔离") ||
                item.status.contains("异常") ||
                item.status.contains("失败") ||
                item.status.contains("未达标")
    }

    fun build(
        catalog: NodeDisplayCatalog?,
        query: String,
        filter: NodeStatusFilter,
        expandedGroups: Set<NodeDisplayGroup>,
        nowMs: Long,
    ): List<NodeListRow> {
        if (catalog == null) {
            return listOf(NodeListRow.Empty("还没有订阅，请先到“订阅管理”添加订阅。"))
        }
        val filteredByGroup = ArrayList<Triple<NodeDisplayGroup, List<NodeDisplayItem>, Int>>()
        var total = 0
        for (group in NodeDisplayGroup.values()) {
            val allItems = catalog.items(group)
            val items = allItems.filter { item ->
                matchesQuery(item, query) && matchesFilter(item, filter, nowMs)
            }
            filteredByGroup.add(Triple(group, items, allItems.size))
            total += items.size
        }
        val rows = ArrayList<NodeListRow>()
        val filtering = query.isNotBlank() || filter != NodeStatusFilter.ALL
        for ((group, items, totalInGroup) in filteredByGroup) {
            // When searching/filtering, hide groups with no matches instead of showing a stack of
            // "0" headers that contradict the filter-chip counts and waste vertical space.
            if (filtering && items.isEmpty()) continue
            val expanded = group in expandedGroups
            rows.add(
                NodeListRow.Header(
                    group = group,
                    count = items.size,
                    expanded = expanded,
                    totalCount = totalInGroup,
                ),
            )
            if (expanded) {
                items.forEach { item -> rows.add(NodeListRow.Item(item = item, group = group)) }
            }
        }
        if (total == 0) {
            val message = if (filter != NodeStatusFilter.ALL || query.isNotBlank()) {
                "没有匹配搜索/筛选条件的节点。"
            } else {
                "暂无节点，请先刷新订阅。"
            }
            rows.add(NodeListRow.Empty(message))
        }
        return rows
    }
}

class NodeListModel : AbstractListModel<NodeListRow>() {
    var catalog: NodeDisplayCatalog? = null
        private set
    var query: String = ""
        private set
    var filter: NodeStatusFilter = NodeStatusFilter.ALL
        private set
    var nowMs: Long = 0L
        private set
    private val manuallyExpandedGroups: MutableSet<NodeDisplayGroup> = linkedSetOf(NodeDisplayGroup.POOL)

    private var rows: List<NodeListRow> = emptyList()
    private var itemsByKey: Map<String, NodeDisplayItem> = emptyMap()

    val rowCount: Int get() = rows.size

    private val autoExpandAll: Boolean
        get() = query.isNotBlank() || filter != NodeStatusFilter.ALL

    override fun getSize(): Int = rows.size

    override fun getElementAt(index: Int): NodeListRow = rows[index]

    fun rowAt(index: Int): NodeListRow? = rows.getOrNull(index)

    fun itemAt(index: Int): NodeDisplayItem? = (rows.getOrNull(index) as? NodeListRow.Item)?.item

    fun itemByKey(key: String): NodeDisplayItem? = itemsByKey[key]

    fun indexOfKey(key: String): Int = rows.indexOfFirst { row ->
        row is NodeListRow.Item && row.item.nodeKey == key
    }

    fun isExpanded(group: NodeDisplayGroup): Boolean =
        if (autoExpandAll) true else group in manuallyExpandedGroups

    fun updateCatalog(catalog: NodeDisplayCatalog?, nowMs: Long) {
        this.catalog = catalog
        this.nowMs = nowMs
        rebuild()
    }

    fun updateNow(nowMs: Long) {
        this.nowMs = nowMs
        rebuild()
    }

    fun setQuery(value: String) {
        if (query == value) return
        query = value
        rebuild()
    }

    fun setFilter(value: NodeStatusFilter) {
        if (filter == value) return
        filter = value
        rebuild()
    }

    fun toggleGroup(group: NodeDisplayGroup) {
        // During search/filter all groups are force-expanded; keep manual state untouched.
        if (autoExpandAll) return
        if (!manuallyExpandedGroups.add(group)) manuallyExpandedGroups.remove(group)
        rebuild()
    }

    private fun rebuild() {
        val expanded = if (autoExpandAll) NodeDisplayGroup.values().toSet() else manuallyExpandedGroups.toSet()
        val newRows = NodeListRows.build(catalog, query, filter, expanded, nowMs)
        val oldCount = rows.size
        rows = emptyList()
        itemsByKey = newRows.filterIsInstance<NodeListRow.Item>().associate { it.item.nodeKey to it.item }
        if (oldCount > 0) fireIntervalRemoved(this, 0, oldCount - 1)
        rows = newRows
        if (rows.isNotEmpty()) fireIntervalAdded(this, 0, rows.size - 1)
    }
}

/** Shared display formatting used by home, node list and node detail dialog. */
object NodeUiFormat {
    fun nodeTime(ms: Long, seconds: Boolean = true): String {
        if (ms <= 0L) return "--"
        val now = Calendar.getInstance()
        val then = Calendar.getInstance().apply { timeInMillis = ms }
        val sameDay = now.get(Calendar.YEAR) == then.get(Calendar.YEAR) &&
            now.get(Calendar.DAY_OF_YEAR) == then.get(Calendar.DAY_OF_YEAR)
        val pattern = when {
            !sameDay -> "MM-dd HH:mm"
            seconds -> "HH:mm:ss"
            else -> "HH:mm"
        }
        return SimpleDateFormat(pattern, Locale.getDefault()).format(Date(ms))
    }

    fun speedMbps(value: Double): String = String.format(Locale.US, "%.1f", value)

    fun speedMbps2(value: Double): String = String.format(Locale.US, "%.2f", value)

    fun score(value: Double): String = String.format(Locale.US, "%.1f", value)

    fun sampleBytes(bytes: Long): String = when {
        bytes <= 0L -> "--"
        bytes >= 1024L * 1024L -> String.format(Locale.US, "%.1f MiB", bytes / (1024.0 * 1024.0))
        bytes >= 1024L -> "${bytes / 1024L} KB"
        else -> "$bytes B"
    }

    fun sampleKindLabel(kind: SampleKind?): String = when (kind) {
        null -> "历史记录"
        SampleKind.ROUTINE -> "ROUTINE 256KB"
        SampleKind.CONFIRM -> "CONFIRM 1MiB"
        SampleKind.ACTIVE_CALIBRATION -> "CALIBRATION"
        SampleKind.DEEP_DIAGNOSTIC -> "DEEP_DIAGNOSTIC"
        SampleKind.LATENCY_SCREEN -> "LATENCY_SCREEN"
        SampleKind.LATENCY_SLOT -> "LATENCY_SLOT"
    }

    fun activeRefSourceLabel(source: ActiveRefSource?): String = source?.name ?: "--"

    fun nodeSourceLabel(source: NodeSource?): String = when (source) {
        NodeSource.FRESH -> "新订阅"
        NodeSource.ACTIVE -> "历史活跃"
        NodeSource.LEGACY -> "历史"
        NodeSource.SCREENED_PENDING -> "延迟筛选"
        NodeSource.HISTORICAL -> "历史候选"
        NodeSource.CATALOG -> "节点目录"
        NodeSource.SEED -> "种子"
        null -> "未知"
    }
}
