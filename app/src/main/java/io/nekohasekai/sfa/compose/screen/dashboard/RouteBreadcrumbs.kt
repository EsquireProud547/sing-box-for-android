package io.nekohasekai.sfa.compose.screen.dashboard

import androidx.compose.runtime.Immutable
import io.nekohasekai.libbox.OutboundGroup

data class RouteGroupNode(
    val tag: String,
    val selectable: Boolean,
    val selected: String,
    val itemDelays: Map<String, Int> = emptyMap(),
)

@Immutable
data class RouteBreadcrumbSummary(
    val fullPath: List<String> = emptyList(),
    val displaySegments: List<String> = emptyList(),
    val leafDelayMs: Int = 0,
    val truncated: Boolean = false,
)

/**
 * Walks active outbound groups from the primary root selector to the leaf outbound node with
 * cycle detection and middle ellipsis when the chain exceeds [maxVisible] segments.
 */
internal fun buildRouteBreadcrumbs(
    groups: List<RouteGroupNode>,
    maxVisible: Int = 4,
): RouteBreadcrumbSummary {
    if (groups.isEmpty()) return RouteBreadcrumbSummary()

    val byTag = groups.associateBy { it.tag }
    val root = groups.firstOrNull { it.selectable } ?: groups.first()

    val path = mutableListOf<String>()
    val visited = HashSet<String>()
    var current: RouteGroupNode? = root
    var leafDelay = 0

    while (current != null && path.size < 16) {
        if (!visited.add(current.tag)) break
        path.add(current.tag)
        val nextTag = current.selected.trim()
        if (nextTag.isEmpty()) break
        val delayFromCurrent = current.itemDelays[nextTag] ?: 0
        if (delayFromCurrent > 0) {
            leafDelay = delayFromCurrent
        }
        val nextGroup = byTag[nextTag]
        if (nextGroup == null) {
            if (visited.add(nextTag)) {
                path.add(nextTag)
            }
            break
        }
        current = nextGroup
    }

    val truncated = maxVisible >= 4 && path.size > maxVisible
    val display = if (truncated) {
        listOf(path[0], path[1], "…", path[path.size - 2], path[path.size - 1])
    } else {
        path
    }
    return RouteBreadcrumbSummary(
        fullPath = path,
        displaySegments = display,
        leafDelayMs = leafDelay,
        truncated = truncated,
    )
}

internal fun List<OutboundGroup>.toRouteBreadcrumbSummary(): RouteBreadcrumbSummary {
    val nodes = map { group ->
        val delays = HashMap<String, Int>(group.items.size)
        for (item in group.items) {
            if (item.urlTestDelay > 0) {
                delays[item.tag] = item.urlTestDelay
            }
        }
        RouteGroupNode(
            tag = group.tag,
            selectable = group.selectable,
            selected = group.selected,
            itemDelays = delays,
        )
    }
    return buildRouteBreadcrumbs(nodes)
}
