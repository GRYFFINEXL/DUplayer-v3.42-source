package com.duplayer.app.ui

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshotFlow
import com.duplayer.app.data.MediaItem
import kotlinx.coroutines.flow.distinctUntilChanged

/**
 * 滚动方向与导航栏自动收起/展开状态机（纯逻辑，可独立 JVM 单测）。
 *
 * 规则：
 * 1. 位于顶部（index == 0 && offset < topAlwaysExpandPx）时始终展开；
 * 2. 向下滚动累计超过 [collapseThresholdPx] 且离开顶部时平滑收起；
 * 3. 向上滚动累计超过 [expandThresholdPx] 时立即恢复展开（即使身处列表深处，不必滚回顶部）；
 * 4. 方向反转时立刻清零反向累计值，消除微抖与闪烁。
 */
class ScrollCollapseTracker(
    private val collapseThresholdPx: Int = 28,
    private val expandThresholdPx: Int = 20,
    private val topAlwaysExpandPx: Int = 24,
    private val minOffsetToCollapsePx: Int = 40
) {
    private var prevIndex: Int = -1
    private var prevOffset: Int = 0
    private var downAccumPx: Int = 0
    private var upAccumPx: Int = 0

    var collapsed: Boolean = false
        private set

    fun reset(expanded: Boolean = true) {
        prevIndex = -1
        prevOffset = 0
        downAccumPx = 0
        upAccumPx = 0
        collapsed = !expanded
    }

    fun forceExpanded() {
        downAccumPx = 0
        upAccumPx = 0
        collapsed = false
    }

    /**
     * 处理一次滚动快照，返回最新是否收起。
     * @param index 当前首可见项索引
     * @param offset 当前首可见项滚动像素偏移
     */
    fun onScroll(index: Int, offset: Int): Boolean {
        val safeIdx = index.coerceAtLeast(0)
        val safeOff = offset.coerceAtLeast(0)

        if (safeIdx == 0 && safeOff < topAlwaysExpandPx) {
            prevIndex = safeIdx
            prevOffset = safeOff
            downAccumPx = 0
            upAccumPx = 0
            collapsed = false
            return false
        }

        if (prevIndex < 0) {
            prevIndex = safeIdx
            prevOffset = safeOff
            return collapsed
        }

        val deltaPx: Int = when {
            safeIdx > prevIndex -> (safeIdx - prevIndex) * 160 + (safeOff - prevOffset).coerceAtLeast(0)
            safeIdx < prevIndex -> -((prevIndex - safeIdx) * 160 + (prevOffset - safeOff).coerceAtLeast(0))
            else -> safeOff - prevOffset
        }

        prevIndex = safeIdx
        prevOffset = safeOff

        if (deltaPx > 0) {
            upAccumPx = 0
            downAccumPx += deltaPx
            if (!collapsed && downAccumPx >= collapseThresholdPx && (safeIdx > 0 || safeOff >= minOffsetToCollapsePx)) {
                collapsed = true
                downAccumPx = 0
            }
        } else if (deltaPx < 0) {
            downAccumPx = 0
            upAccumPx += -deltaPx
            if (collapsed && upAccumPx >= expandThresholdPx) {
                collapsed = false
                upAccumPx = 0
            }
        }
        return collapsed
    }
}

/** 列表/网格精确滚动锚点（同时保留索引与像素偏移 + 稳定媒体标识）。 */
data class ScrollAnchor(
    val index: Int = 0,
    val offset: Int = 0,
    val mediaKey: String = "",
    val generation: Long = 0L
)

/** 按（排版、分类、目录、排序、搜索）隔离的精确浏览位置仓库（纯逻辑，支持跨页面与进程重建恢复）。 */
class BrowsingPositionRegistry {
    private val slots = LinkedHashMap<String, ScrollAnchor>()
    private var generationCounter = 0L

    fun slotKey(
        layoutOrdinal: Int,
        tab: Int,
        folder: String?,
        sortMode: Int,
        query: String
    ): String = "$layoutOrdinal|$tab|${folder.orEmpty()}|$sortMode|${query.trim().lowercase()}"

    fun save(
        key: String,
        index: Int,
        offset: Int,
        mediaKey: String = ""
    ): ScrollAnchor {
        val anchor = ScrollAnchor(
            index = index.coerceAtLeast(0),
            offset = offset.coerceAtLeast(0),
            mediaKey = mediaKey,
            generation = ++generationCounter
        )
        slots[key] = anchor
        return anchor
    }

    fun get(key: String): ScrollAnchor? = slots[key]

    /**
     * 判断待恢复回调是否已过期：如果用户在回调落地前已经主动滚动产生更新代次，
     * 绝不用旧位置覆盖用户的新浏览位置。
     */
    fun isRestoreStale(key: String, expectedGeneration: Long): Boolean {
        val cur = slots[key] ?: return false
        return cur.generation > expectedGeneration
    }

    /** 根据稳定媒体键解析安全恢复位置：优先匹配精确 index/offset，列表重排时回退到同媒体条目。 */
    fun resolveRestorePosition(
        anchor: ScrollAnchor,
        itemKeys: List<String>
    ): Pair<Int, Int> {
        if (itemKeys.isEmpty()) return 0 to 0
        val idx = anchor.index.coerceIn(0, itemKeys.lastIndex)
        if (anchor.mediaKey.isNotEmpty()) {
            if (itemKeys[idx] == anchor.mediaKey) {
                return idx to anchor.offset.coerceAtLeast(0)
            }
            val moved = itemKeys.indexOf(anchor.mediaKey)
            if (moved >= 0) {
                return moved to anchor.offset.coerceAtLeast(0)
            }
        }
        return idx to anchor.offset.coerceAtLeast(0)
    }

    fun clear() = slots.clear()
}

/** 稳定且跨存储卷不冲突的媒体唯一键，防止多卷/CRC32 重复导致 Compose Lazy key 崩溃。 */
fun mediaStableKey(item: MediaItem): String =
    "${item.id}_${item.type.name}_${item.uri.hashCode()}"

/**
 * 观察 LazyList / LazyGrid 的实际滚动方向，输出防抖、无连续动画循环的导航栏收起状态。
 * 返回的 [MutableState] 允许点击收起后的胶囊/搜索按钮主动展开导航栏。
 */
@Composable
fun rememberScrollCollapsed(
    indexProvider: () -> Int,
    offsetProvider: () -> Int,
    resetKey: Any? = null
): MutableState<Boolean> {
    val tracker = remember(resetKey) { ScrollCollapseTracker() }
    val collapsed = remember(resetKey) { mutableStateOf(false) }

    LaunchedEffect(tracker, resetKey) {
        snapshotFlow { indexProvider() to offsetProvider() }
            .distinctUntilChanged()
            .collect { (idx, off) ->
                val next = tracker.onScroll(idx, off)
                if (collapsed.value != next) {
                    collapsed.value = next
                }
            }
    }
    LaunchedEffect(collapsed.value) {
        if (!collapsed.value && tracker.collapsed) {
            tracker.forceExpanded()
        }
    }
    return collapsed
}

/** 进程/ViewModel 级多排版独立滚动状态组：彻底隔离 GRID / LARGE / LIST / SHELF / 目录条。 */
class LibraryScrollStates(
    initialGridIndex: Int = 0,
    initialGridOffset: Int = 0,
    initialLargeIndex: Int = 0,
    initialLargeOffset: Int = 0,
    initialListIndex: Int = 0,
    initialListOffset: Int = 0,
    initialShelfIndex: Int = 0,
    initialShelfOffset: Int = 0
) {
    val grid = LazyGridState(initialGridIndex, initialGridOffset)
    val large = LazyGridState(initialLargeIndex, initialLargeOffset)
    val list = LazyListState(initialListIndex, initialListOffset)
    val shelf = LazyListState(initialShelfIndex, initialShelfOffset)
    val folderRow = LazyListState()
    val shelfRows = LinkedHashMap<String, LazyListState>()

    fun shelfRowFor(bucket: String): LazyListState =
        shelfRows.getOrPut(bucket) { LazyListState() }
}
