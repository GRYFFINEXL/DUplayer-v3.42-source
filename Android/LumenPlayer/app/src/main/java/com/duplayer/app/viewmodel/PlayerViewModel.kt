package com.duplayer.app.viewmodel

import com.duplayer.app.ui.I18n
import android.Manifest
import android.app.Application
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.duplayer.app.data.MediaItem
import com.duplayer.app.data.MediaRepository
import com.duplayer.app.data.ScanCache
import com.duplayer.app.data.SettingsStore
import com.duplayer.app.util.StorageAccess
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

class PlayerViewModel(
    app: Application,
    val store: SettingsStore
) : AndroidViewModel(app) {

    private val _all = MutableStateFlow<List<MediaItem>>(emptyList())
    val all: StateFlow<List<MediaItem>> = _all

    private val _loading = MutableStateFlow(false)
    val loading: StateFlow<Boolean> = _loading

    private val _query = MutableStateFlow("")
    val query: StateFlow<String> = _query

    private val _tab = MutableStateFlow(store.loadHomePosition().tab)
    val tab: StateFlow<Int> = _tab

    private val _folder = MutableStateFlow<String?>(store.loadHomePosition().folder)
    val folder: StateFlow<String?> = _folder

    private val _searchOpen = MutableStateFlow(false)
    val searchOpen: StateFlow<Boolean> = _searchOpen

    /** v3.43：跨皮肤/跨播放页/跨进程重建持久的独立排版滚动状态（GRID/LARGE/LIST/SHELF 互不干扰） */
    val scrollStates = com.duplayer.app.ui.LibraryScrollStates(
        initialGridIndex = store.loadHomePosition(com.duplayer.app.ui.LibraryLayout.GRID.ordinal).index,
        initialGridOffset = store.loadHomePosition(com.duplayer.app.ui.LibraryLayout.GRID.ordinal).offset,
        initialLargeIndex = store.loadHomePosition(com.duplayer.app.ui.LibraryLayout.LARGE.ordinal).index,
        initialLargeOffset = store.loadHomePosition(com.duplayer.app.ui.LibraryLayout.LARGE.ordinal).offset,
        initialListIndex = store.loadHomePosition(com.duplayer.app.ui.LibraryLayout.LIST.ordinal).index,
        initialListOffset = store.loadHomePosition(com.duplayer.app.ui.LibraryLayout.LIST.ordinal).offset,
        initialShelfIndex = store.loadHomePosition(com.duplayer.app.ui.LibraryLayout.SHELF.ordinal).index,
        initialShelfOffset = store.loadHomePosition(com.duplayer.app.ui.LibraryLayout.SHELF.ordinal).offset
    )
    val browsingRegistry = com.duplayer.app.ui.BrowsingPositionRegistry()

    fun setSearchOpen(open: Boolean) { _searchOpen.value = open }

    fun saveScrollSnapshot(
        layoutOrdinal: Int,
        index: Int,
        offset: Int,
        mediaKey: String = ""
    ) {
        val key = browsingRegistry.slotKey(
            layoutOrdinal = layoutOrdinal,
            tab = _tab.value,
            folder = _folder.value,
            sortMode = store.state.value.sortMode,
            query = _query.value
        )
        browsingRegistry.save(key, index, offset, mediaKey)
        store.saveHomePosition(
            SettingsStore.SavedHomePosition(
                layoutOrdinal = layoutOrdinal,
                index = index,
                offset = offset,
                tab = _tab.value,
                folder = _folder.value,
                mediaKey = mediaKey
            )
        )
    }

    /** 排序变更时在内存中即时重排，无需触发慢速全盘重扫 */
    fun rearrangeInMemory() {
        val cur = _all.value
        if (cur.isEmpty()) return
        _all.value = MediaRepository.arrange(cur, store.state.value, emptyMap())
    }

    private val _current = MutableStateFlow<MediaItem?>(null)
    val current: StateFlow<MediaItem?> = _current

    private val _permissionGranted = MutableStateFlow(false)
    val permissionGranted: StateFlow<Boolean> = _permissionGranted

    private val _scanMessage = MutableStateFlow("")
    val scanMessage: StateFlow<String> = _scanMessage

    /** 扫描进度 0..1（真实进度：已处理目录 / 待处理+已处理） */
    private val _scanProgress = MutableStateFlow(0f)
    val scanProgress: StateFlow<Float> = _scanProgress

    /** 0 空闲 / 1 媒体库快扫 / 2 全盘遍历 */
    private val _scanPhase = MutableStateFlow(0)
    val scanPhase: StateFlow<Int> = _scanPhase

    private var scanJob: kotlinx.coroutines.Job? = null
    /** 本进程内是否已经完成过一次扫描：避免每次回前台都重扫。 */
    private var lastScanAt = 0L

    /** 筛选 + 搜索 + 文件夹，自动响应所有源的变化 */
    val visible: StateFlow<List<MediaItem>> =
        combine(_all, _query, _tab, _folder) { list, q, t, folder ->
            val kw = q.trim()
            list.filter { item ->
                val typeOk = t == 0 || (t == 1 && item.isVideo) || (t == 2 && !item.isVideo)
                val qOk = kw.isEmpty() || item.name.contains(kw, true) ||
                    item.bucket.contains(kw, true) || item.artist.contains(kw, true)
                val folderOk = folder == null || item.bucket == folder
                typeOk && qOk && folderOk
            }
        }.stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    /**
     * v3.24：媒体库唯一写入口 —— **拒绝把已有列表清空**。
     *
     * 用户复现路径：在首页点过设置 / 关于 / 属性 / 导入字幕等功能后回到首页，
     * 再连续点「视频」「音频」板块，偶发整屏「未找到媒体文件」。
     * 根因是 SAF 文件选择器、权限回调、onRescan 期间 Mediastore 快扫会瞬时返回空，
     * 旧代码多处直接 `_all.value = 空结果`，把整库抹掉；`ScanCache.save` 又跳过空列表，
     * 于是磁盘缓存还在、内存库却空了。这里统一兜底：空结果一律不覆盖，
     * 内存也空时先从磁盘缓存（忽略过滤指纹）恢复，之后再交给 [ensureMedia] 触发重扫。
     */
    private fun publish(next: List<MediaItem>) {
        if (next.isNotEmpty()) { _all.value = next; return }
        if (_all.value.isNotEmpty()) return
        val cached = runCatching { ScanCache.loadAny(getApplication()) }.getOrDefault(emptyList())
        if (cached.isNotEmpty()) _all.value = cached
    }

    /** 是否「媒体库有文件，但被分类/搜索/目录筛没了」——UI 不该显示成未找到媒体文件 */
    val isFilteredEmpty: StateFlow<Boolean> =
        combine(_all, visible, _query, _folder, _tab) { all, vis, q, f, t ->
            all.isNotEmpty() && vis.isEmpty() &&
                (q.isNotBlank() || f != null || t != 0)
        }.stateIn(viewModelScope, SharingStarted.Eagerly, false)

    init {
        // v3.17：先把上次扫描结果铺出来（封面/列表立即可见），再后台增量刷新。
        publish(ScanCache.load(app, store.state.value))
        refreshPermission()
        // v3.43：排序变更时直接内存重排，无需触发全盘重扫且保留当前列表
        viewModelScope.launch {
            var lastSort = store.state.value.sortMode
            store.state.collect { st ->
                if (st.sortMode != lastSort) {
                    lastSort = st.sortMode
                    rearrangeInMemory()
                }
            }
        }
    }

    fun refreshPermission() {
        val full = StorageAccess.hasAllFilesAccess()
        val granted = full || if (Build.VERSION.SDK_INT >= 33) {
            ContextCompat.checkSelfPermission(getApplication(), Manifest.permission.READ_MEDIA_VIDEO) ==
                PackageManager.PERMISSION_GRANTED ||
            ContextCompat.checkSelfPermission(getApplication(), Manifest.permission.READ_MEDIA_AUDIO) ==
                PackageManager.PERMISSION_GRANTED
        } else {
            ContextCompat.checkSelfPermission(getApplication(), Manifest.permission.READ_EXTERNAL_STORAGE) ==
                PackageManager.PERMISSION_GRANTED
        }
        _permissionGranted.value = granted
        // 授权返回/首启后立刻扫描一次：这是「首次安装要重启才出文件」的修复点。
        // 已经扫过且有内容时不再重复扫（设置页的“立即重新扫描”会显式调用 scan()）。
        if (granted && (lastScanAt == 0L || _all.value.isEmpty())) scan()
    }

    /**
     * 扫描（v3.17 三段式）：
     * 1. 列表先用缓存/上次结果，界面不空；
     * 2. MediaStore 快扫（通常 <1s）替换主列表；
     * 3. 完整访问时并行全盘遍历，带真实进度，最多 8 秒，超时先出已扫到的部分。
     */
    fun scan() {
        if (!_permissionGranted.value) return
        if (scanJob?.isActive == true) return
        scanJob = viewModelScope.launch {
            _loading.value = _all.value.isEmpty()
            _scanPhase.value = 1
            _scanProgress.value = 0.02f
            _scanMessage.value = ""
            try {
                val settings = store.state.value
                val fast = MediaRepository.scanMediaStore(getApplication(), settings)
                // v3.23：缓存里保留「仍然存在的」本地文件，避免显示已删除条目。
                // 旧版只认 file://，而 MediaStore 条目是 content:// —— 一旦快扫瞬时返回空，
                // 上一次的完整列表会被整体丢掉，首页就整屏空白。现在按 path 判活，
                // 快扫为空时额外保留上一轮条目作为兜底。
                val prev = _all.value
                val cachedExtras = prev.filter { item ->
                    val p = item.path.ifEmpty {
                        if (item.uri.startsWith("file://"))
                            android.net.Uri.parse(item.uri).path ?: "" else ""
                    }
                    p.isNotEmpty() && runCatching { java.io.File(p).exists() }.getOrDefault(false)
                }
                val fallback = if (fast.items.isEmpty()) prev else emptyList()
                var merged = MediaRepository.merge(
                    MediaRepository.merge(fast.items, cachedExtras), fallback
                )
                val arranged = MediaRepository.arrange(merged, settings, fast.subs)
                // 绝不让一次失败的扫描把已有媒体库清空（磁盘缓存也只存非空结果）
                publish(arranged)
                _scanProgress.value = 0.35f

                if (StorageAccess.hasAllFilesAccess()) {
                    _scanPhase.value = 2
                    val full = MediaRepository.scanFullStorage(
                        getApplication(), settings, fast.subs,
                        onProgress = { p -> _scanProgress.value = 0.35f + p * 0.62f },
                        budgetMs = 8_000L
                    )
                    merged = MediaRepository.merge(_all.value, full.items)
                    publish(MediaRepository.arrange(merged, settings, fast.subs))
                    _scanMessage.value = if (full.completed) {
                        I18n.l("已扫描 ${_all.value.size} 个文件")
                    } else {
                        I18n.l("已显示 ${_all.value.size} 个文件，其余后台继续")
                    }
                } else {
                    _scanMessage.value = I18n.l("已扫描 ${_all.value.size} 个文件")
                }
                _scanProgress.value = 1f
                ScanCache.save(getApplication(), settings, _all.value)
                lastScanAt = System.currentTimeMillis()
            } catch (e: Exception) {
                _scanMessage.value = I18n.l("扫描失败：${e.message}")
            } finally {
                // v3.24：扫描全过程结束仍为空 → 立刻用磁盘缓存铺回，绝不把空库交给界面
                if (_all.value.isEmpty()) publish(emptyList())
                _loading.value = false
                _scanPhase.value = 0
                _scanProgress.value = 0f
            }
        }
    }

    /**
     * v3.23：iOS 首页进入时的媒体库兜底。
     *
     * 「点了其它功能（设置 / 关于 / 属性 / 导入字幕 / 皮肤选择）再回首页，本地视频音频
     * 全都不见了」的根因：这些操作会触发 onRescan / SAF 文件选择器 / 权限回调，
     * 期间 MediaStore 查询可能瞬时返回空，scan() 会用空结果覆盖 _all；
     * 而 ScanCache.save 遇到空列表直接跳过，磁盘缓存仍在，内存里却是空的 —— 界面就整屏空白。
     *
     * 这里只在「内存列表为空」时做恢复：先读磁盘缓存，再按权限触发一次扫描；
     * 有内容时完全不介入，不改变任何已验证的扫描/播放逻辑。
     */
    fun ensureMedia() {
        if (_all.value.isNotEmpty()) { refreshPermission(); return }
        // ① 先忽略指纹读一次磁盘缓存（设置项变化会让 load() 作废，但缓存内容仍可用）
        val restored = runCatching { ScanCache.loadAny(getApplication()) }.getOrDefault(emptyList())
        if (restored.isNotEmpty()) publish(restored)
        // ② 刷新权限并（在授权且库仍为空时）触发一次重扫
        refreshPermission()
        if (_all.value.isEmpty() && _permissionGranted.value && scanJob?.isActive != true) scan()
    }

    /** 清除全部筛选条件并回到「全部」分类，用于「筛没了」的一键恢复 */
    fun clearFilters() {
        _query.value = ""
        _folder.value = null
        _tab.value = 0
        ensureMedia()
    }

    fun setQuery(q: String) { ensureMedia(); _query.value = q }

    /**
     * v3.24：切换分类时同步保证媒体库可用，并自动清理与所选分类不兼容的目录筛选。
     * 「点视频板块（可能还选了某目录）→ 再点音频板块」时，若那个目录里没有音频，
     * 旧代码会直接得出空列表并显示「未找到媒体文件」；这里把目录筛选自动解掉。
     */
    fun setTab(t: Int) {
        ensureMedia()
        _tab.value = t
        val f = _folder.value ?: return
        val compatible = _all.value.any { item ->
            item.bucket == f && (t == 0 || (t == 1 && item.isVideo) || (t == 2 && !item.isVideo))
        }
        if (!compatible) _folder.value = null
    }

    fun setFolder(f: String?) { ensureMedia(); _folder.value = f }
    fun setCurrent(item: MediaItem) { _current.value = item }

    fun buckets(): List<Pair<String, Int>> = _all.value
        .groupBy { it.bucket }
        .map { it.key to it.value.size }
        .sortedByDescending { it.second }

    /** 把外部导入的字幕附加到当前条目 */
    fun attachSubtitle(path: String) {
        val c = _current.value ?: return
        _current.value = c.copy(subtitle = path)
        publish(_all.value.map { if (it.id == c.id) it.copy(subtitle = path) else it })
    }

    fun queueFrom(item: MediaItem): List<MediaItem> {
        val list = visible.value
        return if (list.any { it.id == item.id }) list else listOf(item)
    }

    fun next(current: MediaItem?, queue: List<MediaItem>, shuffle: Boolean): MediaItem? {
        if (queue.isEmpty()) return null
        if (shuffle) return queue.filter { it.id != current?.id }.randomOrNull() ?: queue.first()
        val i = queue.indexOfFirst { it.id == current?.id }
        return if (i < 0) queue.first() else queue.getOrNull(i + 1)
    }

    fun prev(current: MediaItem?, queue: List<MediaItem>): MediaItem? {
        if (queue.isEmpty()) return null
        val i = queue.indexOfFirst { it.id == current?.id }
        return if (i <= 0) queue.last() else queue.getOrNull(i - 1)
    }
}
