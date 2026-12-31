package com.duplayer.app

import com.duplayer.app.ui.liquidglass.layerBackdrop
import com.kyant.backdrop.backdrops.rememberLayerBackdrop
import com.duplayer.app.ui.I18n
import android.app.PictureInPictureParams
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import android.util.Rational
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.background
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import com.duplayer.app.data.MediaItem
import com.duplayer.app.data.MediaRepository
import com.duplayer.app.data.MediaType
import com.duplayer.app.data.PlayOptions
import com.duplayer.app.data.SettingsStore
import com.duplayer.app.data.LumenServer
import com.duplayer.app.ui.FloatingBarController
import com.duplayer.app.player.MediaNotification
import com.duplayer.app.player.VlcEngine
import com.duplayer.app.ui.DuPlayerTheme
import com.duplayer.app.ui.HomeScreen
import com.duplayer.app.ui.PlayerScreen
import com.duplayer.app.ui.SettingsScreen
import com.duplayer.app.ui.SplashScreen
import com.duplayer.app.ui.glass.GlassCapabilities
import com.duplayer.app.ui.glass.GlassMonitor
import com.duplayer.app.ui.ValentineScreen
import com.duplayer.app.ui.DisclaimerScreen
import com.duplayer.app.viewmodel.PlayerViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext

class MainActivity : ComponentActivity() {

    private lateinit var store: SettingsStore
    private lateinit var vm: PlayerViewModel
    private var engine: VlcEngine? = null
    private lateinit var usbController: com.duplayer.app.usb.UsbExclusiveController

    // v3.32：关于页改读 APK 真实 versionName，不再写死旧版本号（旧代码一直显示 3.29）
    private val appVersionName: String by lazy {
        runCatching {
            packageManager.getPackageInfo(packageName, 0).versionName
        }.getOrNull()?.takeIf { it.isNotBlank() } ?: "3.32"
    }

    private val _screen = MutableStateFlow("home")     // home | player | settings
    private val screenFlow: StateFlow<String> = _screen
    private val _playing = MutableStateFlow<MediaItem?>(null)
    private val _queue = MutableStateFlow<List<MediaItem>>(emptyList())
    private val _pipMode = MutableStateFlow(false)
    private val _playOptions = MutableStateFlow(PlayOptions())
    private val _playToken = MutableStateFlow(0)
    private val _resumePrompt = MutableStateFlow<com.duplayer.app.ui.ResumePromptState?>(null)
    private val _fullscreen = MutableStateFlow(false)
    private var settingsFrom = "home"
    /** 播放页是从哪个界面进来的（返回键要回这里，不能一律回首页） */
    private var playerFrom = "home"
    /** 这次播放是从「历史记录」浮层点进来的：返回时要回到原界面并把历史浮层还原 */
    private var playerReturnHistory = false
    /** 关于/情人节页面的来源 */
    private var valentineFrom = "settings"
    /** 首页「再按一次退出」的上次按键时间 */
    private var lastBackPressedAt = 0L
    private var fullscreen = false
    private var pipRequested = false
    /** v3.40：PiP 生命周期/延迟任务令牌，任何切换或用户重新起播都会作废旧任务 */
    private var pipLifecycleToken = 0
    /** v3.43：离开播放页异步 stop() 令牌，防止快速重进播放页时被旧停止线程误杀 */
    @Volatile private var stopSessionSeq = 0
    private var bgSuspendRunnable: Runnable? = null
    private val uiHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private var afterDisclaimer = "home"
    /** v3.25：本地在线解析服务端口（0 = 未启动）；进度快照上次落盘时间 */
    private var lumenPort = 0
    private var lastPositionWriteAt = 0L

    /** 状态栏按钮：播放暂停 / 上一首 / 下一首 */
    private val notifyReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                MediaNotification.ACTION_PLAY -> if (engine?.state?.value?.playing == true)
                    engine?.pause() else engine?.resume()
                MediaNotification.ACTION_PREV -> go(-1, true)
                MediaNotification.ACTION_NEXT -> go(1, true)
            }
        }
    }

    /**
     * v3.5 开屏期间的返回键闸门。
     *
     * 开屏时主内容（含 Compose 的 BackHandler）还没进组合，Activity 上没有任何 back 回调，
     * 系统会把任务切到后台（实测 `input keyevent 4` → moveTaskToBack）。
     * 这里在 setContent 之前挂一个始终吞掉返回键的 callback：
     * 开屏期间不跳过、不退出、不切后台；开屏结束后只 `isEnabled = false`
     * （不 remove，避免与 Compose BackHandler 的回调顺序打架）。
     */
    private val splashBackGuard = object : androidx.activity.OnBackPressedCallback(true) {
        override fun handleOnBackPressed() {
            // 开屏期间吞掉返回键：无点击跳过，也不允许切后台
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        GlassCapabilities.compute(applicationContext)
        GlassMonitor.install(application)
        com.duplayer.app.ui.glass.GlassStateHolder.init(applicationContext)

        store = SettingsStore(applicationContext)
        vm = PlayerViewModel(application, store)
        engine = VlcEngine(this, store.state.value)
        usbController = com.duplayer.app.usb.UsbExclusiveController(applicationContext)
        engine?.attachUsbController(usbController)
        if (usbController.isEnabledPref()) usbController.startServiceSafely()
        WindowCompat.setDecorFitsSystemWindows(window, false)
        // v3.25：lumen 前端 + 本地解析服务随 App 一起启动，WebView 同源加载，无需外部服务
        lumenPort = LumenServer.start(applicationContext)

        // Android 13+ 必须运行时申请通知权限，否则下拉状态栏看不到播放通知。
        // 首次启动时先显示免责声明，同意后再申请，避免两个弹窗叠加。
        if (store.isDisclaimerAccepted()) askNotificationPermission()
        // 显式注册（RECEIVER_NOT_EXPORTED）：targetSdk 34 下不带 flags 会抛异常被吞，
        // 导致通知栏播放/暂停/上一首/下一首全部失效
        try {
            androidx.core.content.ContextCompat.registerReceiver(
                this, notifyReceiver,
                IntentFilter().apply {
                    addAction(MediaNotification.ACTION_PLAY)
                    addAction(MediaNotification.ACTION_PREV)
                    addAction(MediaNotification.ACTION_NEXT)
                },
                androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED
            )
        } catch (_: Throwable) {}

        // v3.8：播放历史（独立 SP，不动设置项）
        com.duplayer.app.data.PlayHistory.init(this)

        val external = itemFromIntent(intent)
        if (external != null) {
            _playing.value = external
            _queue.value = listOf(external)
            afterDisclaimer = "player"
        }
        // 首次使用必须先阅读并同意免责声明；同意后写入标记，之后永不再弹
        if (!store.isDisclaimerAccepted()) _screen.value = "disclaimer"
        else if (external != null) _screen.value = "player"

        engine?.onEndReached = { runOnUiThread { handleEnd() } }

        // v3.5：必须在 setContent 之前注册，才能覆盖「开屏那一帧的返回键」
        onBackPressedDispatcher.addCallback(this, splashBackGuard)

        setContent {
            val settings by store.state.collectAsState()
            val rootScreen by screenFlow.collectAsState()
            val glassCfg by com.duplayer.app.ui.glass.GlassStateHolder.config.collectAsState()
            val glassTier by GlassCapabilities.tierFlow.collectAsState()
            LaunchedEffect(glassCfg.tint) {
                com.duplayer.app.ui.liquidglass.LiquidGlassLook.tint = glassCfg.tint
            }
            // v3.20：iOS UI 用第 11 套 Apple 深色系统色板，让复用的浮层 / 权限卡片
            // / 解码选择器也保持 SwiftUI 语义色；切回其它界面自动恢复用户原皮肤。
            val iosSkin = settings.uiStyle == 3
            val legacySamplerActive = (settings.uiStyle == 1 || settings.uiStyle == 2) && rootScreen != "player"
            CompositionLocalProvider(
                com.duplayer.app.ui.glass.LocalGlassConfig provides glassCfg,
                com.duplayer.app.ui.glass.LocalGlassTier provides glassTier
            ) {
            // v3.43：经典与 iOS 皮肤走 Kyant layerBackdrop，播放页含 SurfaceView 绝不启用 8fps 软件抓屏
            com.duplayer.app.ui.glass.GlassBackdropHost(active = legacySamplerActive) {
            DuPlayerTheme(
                skinId = if (iosSkin) 11 else settings.skinId,
                language = settings.language,
                customSkinPath = settings.customSkinPath
            ) {
                // v3.5 开屏：先展示 2 秒开屏 HTML，再进入原有流程（状态机/免责/外部播放均不改）
                var splashDone by rememberSaveable { mutableStateOf(false) }
                // 首页提前组合（被开屏完全遮住）：让首页的缩略图解码与开屏重叠，
                // 开屏一消失首页就已经画好 —— 既消掉「开屏 WebView 销毁 → 首页首帧」之间的未绘制帧
                // （实测偶发整屏纯黑一帧），又让「首页可见」提前约 0.2~0.3s。
                var mainReady by rememberSaveable { mutableStateOf(splashDone) }
                // 开屏闸门与开屏状态严格同步：进程重建后 splashDone 恢复为 true 时，
                // guard 也必须立刻关闭，否则主界面返回键会失效。
                androidx.compose.runtime.SideEffect {
                    splashBackGuard.isEnabled = !splashDone
                }
                androidx.compose.foundation.layout.Box(
                    modifier = Modifier.fillMaxSize().background(Color(0xFF03050B))
                ) {
                // v3.18：三个浮层的状态提到这里，返回键统一处理与浮层渲染共用同一份
                val historyOpen by com.duplayer.app.ui.HistoryLauncher.openState.collectAsState()
                val aboutOpen by com.duplayer.app.ui.AboutLauncher.openState.collectAsState()
                val metaItem by com.duplayer.app.ui.MediaInfoLauncher.item.collectAsState()
                // v3.21：相册浏览 / 在线解析两个功能页与四套 UI 共用同一份界面风格
                val photoOpen by com.duplayer.app.ui.PhotoLauncher.openState.collectAsState()
                val onlineOpen by com.duplayer.app.ui.OnlineLauncher.openState.collectAsState()
                val uiStyle = settings.uiStyle.coerceIn(0, 3)
                if (mainReady || splashDone) {
                    val screen by screenFlow.collectAsState()
                    val item by _playing.collectAsState()
                    val queue by _queue.collectAsState()
                    val pipMode by _pipMode.collectAsState()
                    val playOptions by _playOptions.collectAsState()
                    val playToken by _playToken.collectAsState()
                    val resumePrompt by _resumePrompt.collectAsState()
                    val isFullscreen by _fullscreen.collectAsState()
                    val all by vm.all.collectAsState()
                    // v3.6：三套界面共用同一份状态机与引擎，仅切换呈现层
                    // 0 = 经典（原版） 1 = NEO 2 = 虚幻流体（v3.7）
                    // v3.8：进入播放即登记历史；播放中每 6s 刷新进度，播到片尾由 handleEnd 标记看完
                    androidx.compose.runtime.LaunchedEffect(item?.id, item?.type) {
                        val cur = item ?: return@LaunchedEffect
                        com.duplayer.app.data.PlayHistory.record(
                            cur, store.getPosition(cur), 0L
                        )
                        while (true) {
                            kotlinx.coroutines.delay(6000)
                            val t = try { engine?.getTime() ?: 0L } catch (_: Throwable) { 0L }
                            val len = try { engine?.getLength() ?: 0L } catch (_: Throwable) { 0L }
                            if (t > 0) com.duplayer.app.data.PlayHistory.record(cur, t, len)
                        }
                    }

                    // v3.20：第四套「iOS UI」与前 3 套平级，共用同一状态机与引擎
                    // v3.21：uiStyle 提到外层，功能页覆盖层与迷你进度条也要用同一风格
                    val neo = uiStyle == 1
                    val fluid = uiStyle == 2
                    val ios = uiStyle == 3

                    // v3.43：媒体库滚动位置由 PlayerViewModel 统一持有，跨播放页/设置页/皮肤切换精准保持
                    val libraryListState = vm.scrollStates.list
                    val libraryGridState = vm.scrollStates.grid

                    // 下拉状态栏媒体控制：实时更新封面/标题/进度/上下首
                    // v3.4：旧实现每 1000ms 在主线程调 getThumbnail/getAlbumArt ——
                    // MKV/AVI/4K 会走 MediaMetadataRetriever 每秒解码一整帧 4K，再跨 Binder
                    // 塞进 MediaSession 与通知，是第二大热源。改为「每个条目只解码一次
                    // + IO 线程 + 512px + 2s/4s 刷新」。
                    val npItem by _playing.collectAsState()
                    LaunchedEffect(npItem?.id, npItem?.type, screen) {
                        var artId: Long = Long.MIN_VALUE
                        var art: android.graphics.Bitmap? = null
                        while (true) {
                            val cur = npItem
                            val e = engine
                            // v3.5：离开播放页后音频仍在播，通知栏必须继续更新（否则会被 hide 掉）
                            val keepNotify = screen == "player" || (cur != null && !cur.isVideo)
                            if (keepNotify && cur != null && e != null) {
                                if (artId != cur.id) {
                                    artId = cur.id
                                    // 缓存命中后这里是一次内存查表；未命中才真正解码，且只在 IO 线程
                                    art = withContext(Dispatchers.IO) {
                                        runCatching {
                                            MediaRepository.getNotificationArt(this@MainActivity, cur)
                                                ?: store.getCover(cur.id)
                                        }.getOrNull()
                                    }
                                }
                                val st = e.state.value
                                MediaNotification.update(
                                    this@MainActivity, cur.name,
                                    if (cur.isVideo) I18n.l("视频 · ${cur.ext}") else I18n.l("音频 · ${cur.ext}"),
                                    st.playing, e.getTime(),
                                    e.getLength().let { if (it > 0) it else cur.duration },
                                    art, hasPrev = true, hasNext = true
                                )
                            } else {
                                MediaNotification.hide(this@MainActivity)
                                artId = Long.MIN_VALUE
                                art = null
                            }
                            delay(if (engine?.state?.value?.playing == true) 2000L else 4000L)
                        }
                    }

                    // v3.32：500ms 采样、1s 落盘。旧实现 4Hz 写 SharedPreferences（每次 apply 都会
// 触发整份 XML 序列化），长播时既占主线程又耗电；暂停/退后台时 saveCurrentPosition()
// 还会再补一次精确落盘，1s 粒度已足够覆盖进程被回收的情况。
                    LaunchedEffect(Unit) {
                        while (true) {
                            delay(500L)
                            val cur = _playing.value ?: continue
                            if (!store.state.value.resumePlayback) continue
                            val t = try { engine?.getTime() ?: 0L } catch (_: Throwable) { 0L }
                            val len = try { engine?.getLength() ?: 0L } catch (_: Throwable) { 0L }
                            val now = System.currentTimeMillis()
                            if (t > 0 && now - lastPositionWriteAt >= 1000L) {
                                lastPositionWriteAt = now
                                if (len <= 0 || t < len - 3000) store.setPosition(cur, t)
                                else store.clearPosition(cur)
                            }
                        }
                    }

                    LaunchedEffect(settings.keepScreenOn) {
                        if (settings.keepScreenOn)
                            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                        else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    }

                    // v3.18 返回键统一规则（只注册一个回调，避免多个 BackHandler 在
                    // enabled 切换时重新入队、导致「该回上一页却直接退出」）：
                    //   1) 有浮层先关浮层（属性 / 关于 / 历史）
                    //   2) 非首页 → 回上一页（播放页回它的来源页，设置页回来源页）
                    //   3) 首页 → 第一次提示「再按一次退出 DuPlayer」，2 秒内再按才退出
                    BackHandler(enabled = true) {
                        when {
                            metaItem != null -> com.duplayer.app.ui.MediaInfoLauncher.dismiss()
                            aboutOpen -> com.duplayer.app.ui.AboutLauncher.dismiss()
                            historyOpen -> com.duplayer.app.ui.HistoryLauncher.dismiss()
                            photoOpen -> com.duplayer.app.ui.PhotoLauncher.dismiss()
                            onlineOpen -> com.duplayer.app.ui.OnlineLauncher.dismiss()
                            screen == "player" -> leavePlayer()
                            screen == "settings" -> _screen.value = settingsFrom
                            screen == "valentine" -> _screen.value = valentineFrom
                            screen == "disclaimer" -> Unit   // 首次必须确认，不允许返回键跳过
                            else -> {
                                val now = System.currentTimeMillis()
                                if (now - lastBackPressedAt < 2_000L) {
                                    finish()
                                } else {
                                    lastBackPressedAt = now
                                    android.widget.Toast.makeText(
                                        this@MainActivity,
                                        I18n.l("再按一次退出 DuPlayer"),
                                        android.widget.Toast.LENGTH_SHORT
                                    ).show()
                                }
                            }
                        }
                    }

                    // 迷你播放条与续播提示条是它的兄弟节点，采样这一层；播放页含 SurfaceView 或关闭玻璃时不录制
                    val rootGlass = rememberLayerBackdrop()
                    val rootGlassActive = screen != "player" && (uiStyle == 0 || ios) &&
                        glassCfg.mode == com.duplayer.app.ui.glass.GlassMode.LIQUID &&
                        GlassCapabilities.canRefract(glassTier)
                    Box(Modifier.fillMaxSize().then(
                        if (rootGlassActive) Modifier.layerBackdrop(rootGlass)
                        else Modifier)) {
                    when (screen) {
                        "home" -> if (ios) com.duplayer.app.ui.ios.IosHomeScreen(
                            vm = vm,
                            listState = libraryListState,
                            gridState = libraryGridState,
                            onPlay = { picked, list, options ->
                                openPlayer(picked, list, options)
                            },
                            onSettings = {
                                settingsFrom = "home"
                                _screen.value = "settings"
                            }
                        ) else if (fluid) com.duplayer.app.ui.fluid.FluidHomeScreen(
                            vm = vm,
                            listState = libraryListState,
                            gridState = libraryGridState,
                            onPlay = { picked, list, options ->
                                openPlayer(picked, list, options)
                            },
                            onSettings = {
                                settingsFrom = "home"
                                _screen.value = "settings"
                            }
                        ) else if (neo) com.duplayer.app.ui.neo.NeoHomeScreen(
                            vm = vm,
                            listState = libraryListState,
                            gridState = libraryGridState,
                            onPlay = { picked, list, options ->
                                openPlayer(picked, list, options)
                            },
                            onSettings = {
                                settingsFrom = "home"
                                _screen.value = "settings"
                            }
                        ) else HomeScreen(
                            vm = vm,
                            listState = libraryListState,
                            gridState = libraryGridState,
                            onPlay = { picked, list, options ->
                                openPlayer(picked, list, options)
                            },
                            onSettings = {
                                settingsFrom = "home"
                                _screen.value = "settings"
                            }
                        )
                        "settings" -> if (ios) com.duplayer.app.ui.ios.IosSettingsScreen(
                            store = store,
                            engine = engine!!,
                            libraryCount = all.size,
                            onBack = { _screen.value = settingsFrom },
                            onRescan = { vm.refreshPermission(); vm.scan() },
                            onValentine = { valentineFrom = "settings"; _screen.value = "valentine" }
                        ) else if (fluid) com.duplayer.app.ui.fluid.FluidSettingsScreen(
                            store = store,
                            engine = engine!!,
                            libraryCount = all.size,
                            onBack = { _screen.value = settingsFrom },
                            onRescan = { vm.refreshPermission(); vm.scan() },
                            onValentine = { valentineFrom = "settings"; _screen.value = "valentine" }
                        ) else if (neo) com.duplayer.app.ui.neo.NeoSettingsScreen(
                            store = store,
                            engine = engine!!,
                            libraryCount = all.size,
                            onBack = { _screen.value = settingsFrom },
                            onRescan = { vm.refreshPermission(); vm.scan() },
                            onValentine = { valentineFrom = "settings"; _screen.value = "valentine" }
                        ) else SettingsScreen(
                            store = store,
                            engine = engine!!,
                            libraryCount = all.size,
                            onBack = { _screen.value = settingsFrom },
                            onRescan = { vm.refreshPermission(); vm.scan() },
                            onValentine = { valentineFrom = "settings"; _screen.value = "valentine" }
                        )
                        "valentine" -> ValentineScreen(onBack = { _screen.value = valentineFrom })
                        "disclaimer" -> DisclaimerScreen(onAgree = {
                            store.acceptDisclaimer()
                            askNotificationPermission()
                            _screen.value = afterDisclaimer
                        })
                        "player" -> if (item != null) {
                            val idx = queue.indexOfFirst { it.id == item!!.id && it.type == item!!.type }
                            if (ios) com.duplayer.app.ui.ios.IosPlayerScreen(
                                item = item!!,
                                engine = engine!!,
                                store = store,
                                queue = queue,
                                playOptions = playOptions,
                                playToken = playToken,
                                hasPrev = idx > 0,
                                hasNext = idx >= 0 && idx < queue.size - 1,
                                pipMode = pipMode,
                                isFullscreen = isFullscreen,
                                onPrev = { go(-1) },
                                onNext = { go(1) },
                                onBack = { leavePlayer() },
                                onSelectItem = { picked ->
                                    saveCurrentPosition()
                                    _playOptions.value = PlayOptions()
                                    _playToken.value++
                                    vm.setCurrent(picked)
                                    _playing.value = picked
                                },
                                onPip = { enterPip() },
                                onToggleFullscreen = { toggleFullscreen() },
                                onBrightness = { v -> setBrightness(v) },
                                onSettings = {
                                    settingsFrom = "player"
                                    _screen.value = "settings"
                                },
                                onSubtitleImported = { path -> vm.attachSubtitle(path) }
                            ) else if (fluid) com.duplayer.app.ui.fluid.FluidPlayerScreen(
                                item = item!!,
                                engine = engine!!,
                                store = store,
                                queue = queue,
                                playOptions = playOptions,
                                playToken = playToken,
                                hasPrev = idx > 0,
                                hasNext = idx >= 0 && idx < queue.size - 1,
                                pipMode = pipMode,
                                onPrev = { go(-1) },
                                onNext = { go(1) },
                                onBack = { leavePlayer() },
                                onSelectItem = { picked ->
                                    saveCurrentPosition()
                                    _playOptions.value = PlayOptions()
                                    _playToken.value++
                                    vm.setCurrent(picked)
                                    _playing.value = picked
                                },
                                onPip = { enterPip() },
                                onToggleFullscreen = { toggleFullscreen() },
                                onBrightness = { v -> setBrightness(v) },
                                onSettings = {
                                    settingsFrom = "player"
                                    _screen.value = "settings"
                                },
                                onSubtitleImported = { path -> vm.attachSubtitle(path) }
                            ) else if (neo) com.duplayer.app.ui.neo.NeoPlayerScreen(
                                item = item!!,
                                engine = engine!!,
                                store = store,
                                queue = queue,
                                playOptions = playOptions,
                                playToken = playToken,
                                hasPrev = idx > 0,
                                hasNext = idx >= 0 && idx < queue.size - 1,
                                pipMode = pipMode,
                                onPrev = { go(-1) },
                                onNext = { go(1) },
                                onBack = { leavePlayer() },
                                onSelectItem = { picked ->
                                    saveCurrentPosition()
                                    _playOptions.value = PlayOptions()
                                    _playToken.value++
                                    vm.setCurrent(picked)
                                    _playing.value = picked
                                },
                                onPip = { enterPip() },
                                onToggleFullscreen = { toggleFullscreen() },
                                onBrightness = { v -> setBrightness(v) },
                                onSettings = {
                                    settingsFrom = "player"
                                    _screen.value = "settings"
                                },
                                onSubtitleImported = { path -> vm.attachSubtitle(path) }
                            ) else PlayerScreen(
                                item = item!!,
                                engine = engine!!,
                                store = store,
                                queue = queue,
                                playOptions = playOptions,
                                playToken = playToken,
                                hasPrev = idx > 0,
                                hasNext = idx >= 0 && idx < queue.size - 1,
                                pipMode = pipMode,
                                isFullscreen = isFullscreen,
                                onPrev = { go(-1) },
                                onNext = { go(1) },
                                onBack = { leavePlayer() },
                                onSelectItem = { picked ->
                                    saveCurrentPosition()
                                    _playOptions.value = PlayOptions()
                                    _playToken.value++
                                    vm.setCurrent(picked)
                                    _playing.value = picked
                                },
                                onPip = { enterPip() },
                                onToggleFullscreen = { toggleFullscreen() },
                                onBrightness = { v -> setBrightness(v) },
                                onSettings = {
                                    settingsFrom = "player"
                                    _screen.value = "settings"
                                },
                                onSubtitleImported = { path -> vm.attachSubtitle(path) }
                            )
                        }
                    }
                    }
                    // v3.21：四套 UI 播放视频 / 音频时的底部实时进度条，点击回到当前播放页
                    if (item != null && screen != "player" && !photoOpen && !onlineOpen &&
                        !historyOpen && !aboutOpen && metaItem == null) {
                        androidx.compose.runtime.CompositionLocalProvider(
                            com.duplayer.app.ui.glass.LocalClassicBackdrop provides
                                rootGlass.takeIf { rootGlassActive }
                        ) {
                        com.duplayer.app.ui.MiniPlayerBar(
                            uiStyle = uiStyle,
                            item = item!!,
                            engine = engine!!,
                            modifier = Modifier.align(androidx.compose.ui.Alignment.BottomCenter),
                            onClick = { resumePlayerSession() }
                        )
                        }
                    } else if (screen == "home" && resumePrompt != null && !photoOpen && !onlineOpen &&
                        !historyOpen && !aboutOpen && metaItem == null) {
                        // v3.43：离开播放页回到媒体库后的紧凑续播提示条；关闭仅隐藏提示，绝不清进度/历史
                        androidx.compose.runtime.CompositionLocalProvider(
                            com.duplayer.app.ui.glass.LocalClassicBackdrop provides
                                rootGlass.takeIf { rootGlassActive }
                        ) {
                        com.duplayer.app.ui.ResumePromptBanner(
                            prompt = resumePrompt,
                            uiStyle = uiStyle,
                            store = store,
                            onContinue = { p ->
                                _resumePrompt.value = null
                                openPlayer(p.item, p.queue, PlayOptions(startMs = p.positionMs))
                            },
                            onDismiss = { _resumePrompt.value = null },
                            modifier = Modifier.align(androidx.compose.ui.Alignment.BottomCenter)
                        )
                        }
                    }
                }
                // v3.8：播放历史页（从设置进入，覆盖在当前界面之上）
                // 返回键已在上面统一处理（historyOpen 优先于页面返回）
                if (historyOpen) {
                    com.duplayer.app.ui.HistoryScreen(
                        store = store,
                        onPlay = { picked ->
                            // 从历史记录点进播放：返回键必须先回到「打开历史的那一页」，
                            // 并把历史浮层还原（v3.18）。
                            playerFrom = _screen.value
                            playerReturnHistory = true
                            com.duplayer.app.ui.HistoryLauncher.dismiss()
                            openPlayer(picked, listOf(picked), PlayOptions())
                        },
                        onBack = { com.duplayer.app.ui.HistoryLauncher.dismiss() }
                    )
                }

                // v3.21：浏览本地相册照片（只在四套设置的入口里打开，不在主 UI 首页出现）
                if (photoOpen) {
                    com.duplayer.app.ui.photo.PhotoBrowserScreen(
                        uiStyle = uiStyle,
                        onBack = { com.duplayer.app.ui.PhotoLauncher.dismiss() }
                    )
                }
                // v3.21：解析视频链接 → 仅在线观看，不下载
                if (onlineOpen) {
                    com.duplayer.app.ui.online.OnlineVideoScreen(
                        uiStyle = uiStyle,
                        port = lumenPort,
                        onBack = { com.duplayer.app.ui.OnlineLauncher.dismiss() }
                    )
                }

                // v3.8：完整属性（MediaInfo）浮层
                metaItem?.let { target ->
                    com.duplayer.app.ui.MediaInfoScreen(
                        item = target,
                        onDismiss = { com.duplayer.app.ui.MediaInfoLauncher.dismiss() }
                    )
                }
                if (aboutOpen) {
                    com.duplayer.app.ui.AboutOverlay(
                        versionName = appVersionName,
                        onClose = { com.duplayer.app.ui.AboutLauncher.dismiss() }
                    )
                }

                // 开屏画在首页之上（后画的在上面）：只在开屏结束前存在，结束即移出组合，
                // 此时下面的首页已经完成首帧绘制，切换无未绘制帧。
                if (!splashDone) {
                    SplashScreen(
                        onFinish = { splashDone = true },
                        onPrepare = { mainReady = true }
                    )
                }
                }
            }
            }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        // v3.5：点通知栏回到正在播放的音频（离开播放页后音频仍在后台播放），不重播
        if (intent.getBooleanExtra(MediaNotification.EXTRA_OPEN_PLAYER, false)) {
            resumePlayerSession()
            return
        }
        val item = itemFromIntent(intent) ?: return
        stopSessionSeq++
        _resumePrompt.value = null
        _playOptions.value = PlayOptions()
        _playToken.value++
        pipLifecycleToken++
        cancelPendingBackgroundSuspend()
        _playing.value = item
        _queue.value = listOf(item)
        _screen.value = "player"
        uiHandler.post { updatePipParams() }
    }

    /** Android 13+ 通知权限申请（只弹一次，系统自动记忆） */
    private fun askNotificationPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) !=
            android.content.pm.PackageManager.PERMISSION_GRANTED) {
            try {
                requestPermissions(
                    arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 100
                )
            } catch (_: Throwable) {}
        }
    }

    private fun itemFromIntent(intent: Intent?): MediaItem? {
        val uri = intent?.data ?: return null
        if (intent.action != Intent.ACTION_VIEW) return null
        val name = try {
            contentResolver.query(uri, null, null, null, null)?.use { c ->
                val i = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (i >= 0 && c.moveToFirst()) c.getString(i) else null
            }
        } catch (_: Exception) { null } ?: uri.lastPathSegment ?: I18n.l("外部媒体")
        val size = try {
            contentResolver.query(uri, null, null, null, null)?.use { c ->
                val i = c.getColumnIndex(OpenableColumns.SIZE)
                if (i >= 0 && c.moveToFirst()) c.getLong(i) else 0L
            }
        } catch (_: Exception) { 0L } ?: 0L
        val mime = try { contentResolver.getType(uri) ?: "" } catch (_: Exception) { "" }
        val video = mime.startsWith("video") || MediaRepository.isVideoName(name)
        return MediaItem(
            id = -System.currentTimeMillis(),
            uri = uri.toString(),
            name = name,
            type = if (video) MediaType.VIDEO else MediaType.AUDIO,
            duration = 0L,
            size = size,
            bucket = I18n.l("外部打开"),
            mime = mime,
            dateAdded = System.currentTimeMillis() / 1000,
            path = if (uri.scheme == "file") uri.path ?: "" else ""
        )
    }

    /**
     * force = 来自状态栏通知：忽略单曲循环/随机，必须切歌；
     * 且 Activity 可能处于后台（Compose 不重组），延迟校验后直接驱动引擎，
     * 避免「点了上一首/下一首没反应」。
     */
    private fun go(delta: Int, force: Boolean = false) {
        val list = _queue.value
        val cur = _playing.value ?: return
        val s = store.state.value
        val i = list.indexOfFirst { it.id == cur.id && it.type == cur.type }
        val next = when {
            s.shuffle && !force && list.size > 1 -> list.filter { it.id != cur.id }.randomOrNull()
            delta > 0 -> list.getOrNull(i + 1)
                ?: if (force || s.repeatMode == 0) list.firstOrNull() else null
            delta < 0 -> list.getOrNull(i - 1)
                ?: if (force || s.repeatMode == 0) list.lastOrNull() else null
            else -> null
        }
        if (next != null) {
            saveCurrentPosition()
            stopSessionSeq++
            _playOptions.value = PlayOptions()
            val nextToken = _playToken.value + 1
            _playToken.value = nextToken
            vm.setCurrent(next)
            _playing.value = next
            if (force) {
                android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
                    // 前台时 Compose 已重组并 play，避免重复重开；后台时补一次
                    if (engine?.currentItemKey() != "${next.id}_${next.type}") {
                        val r = if (store.state.value.resumePlayback) store.getPosition(next) else 0L
                        engine?.markSessionToken(nextToken)
                        engine?.play(next, if (r > 3000) r else 0L)
                    }
                }, 500)
            }
        }
    }

    private fun handleEnd() {
        val s = store.state.value
        val cur = _playing.value ?: return
        // v3.8：播到片尾 = 看完，历史里保留一条「已看完」
        runCatching {
            com.duplayer.app.data.PlayHistory.markCompleted(
                cur, try { engine?.getLength() ?: 0L } catch (_: Throwable) { 0L }
            )
            store.clearPosition(cur)
        }
        if (s.repeatMode == 1) { engine?.play(cur); return }
        if (!s.autoNext) return
        val list = _queue.value
        if (list.isEmpty()) return
        val start = list.indexOfFirst { it.id == cur.id && it.type == cur.type }
        var idx = start
        var target: MediaItem? = null
        for (n in 1..minOf(12, list.size + 1)) {
            idx = if (idx + 1 >= list.size) {
                if (s.repeatMode == 0) 0 else -1
            } else idx + 1
            if (idx < 0) break
            val m = list[idx]
            if (m.duration !in 1L..1500L) { target = m; break }
        }
        if (target != null) {
            saveCurrentPosition()
            stopSessionSeq++
            _playOptions.value = PlayOptions()
            val nextToken = _playToken.value + 1
            _playToken.value = nextToken
            vm.setCurrent(target)
            _playing.value = target
            // v3.5：音频在媒体库后台播放时 PlayerScreen 不在组合里，必须直接驱动引擎切下一首
            if (_screen.value != "player") {
                val r = if (s.resumePlayback) store.getPosition(target) else 0L
                engine?.markSessionToken(nextToken)
                engine?.play(target, if (r > 3000) r else 0L)
            }
        }
    }

    /** 在 stop / 切歌 / 离开播放页前保存进度与历史，返回采样到的 (positionMs, engineLengthMs) */
    private fun saveCurrentPosition(): Pair<Long, Long> {
        val cur = _playing.value ?: return 0L to 0L
        val e = engine ?: return 0L to 0L
        val t = try { e.getTime() } catch (_: Throwable) { 0L }
        val len = try { e.getLength() } catch (_: Throwable) { 0L }
        if (store.state.value.resumePlayback) {
            // len=0（VLC 尚未报出长度）时不能用 t >= -3000 判定片尾，否则会误清除合法进度
            if (t > 3000L && (len <= 0L || t < len - 3000L)) store.setPosition(cur, t)
            else if (len > 0L && t >= len - 3000L) store.clearPosition(cur)
        }
        // 即使关闭续播开关，依然写入播放历史，避免历史记录出现空白
        com.duplayer.app.data.PlayHistory.record(cur, t, len)
        return t to len
    }

    /**
     * 统一播放入口（v3.18）。
     *
     * 音频不再在列表侧做「预检拦截」：v3.17 的预检会误判正常文件，导致所有音频都点不动。
     * 现在一律先进入播放页，由引擎在页面内做一次快速判定；确实损坏的文件在播放页
     * 显示错误提示（带返回按钮），不会再出现「点了没反应/退不出去」。
     */
    private fun openPlayer(item: MediaItem, queue: List<MediaItem>, options: PlayOptions) {
        beginPlay(item, queue, options)
    }

    /**
     * v3.21：解析结果 → 在线播放。
     * 只把源站直链交给现有播放引擎，附站点 Referer / UA 保证 CDN 校验通过；
     * 不写文件、不缓存、不导出，符合「只支持在线浏览」的口径。
     */
    private fun playOnline(r: com.duplayer.app.data.OnlineResolver.Result) {
        val e = engine ?: return
        e.networkReferer = r.referer
        e.networkUserAgent = r.userAgent
        val online = MediaItem(
            id = r.playUrl.hashCode().toLong(),
            uri = r.playUrl,
            name = r.title,
            type = MediaType.VIDEO,
            duration = 0L,
            size = 0L,
            bucket = I18n.l("在线视频"),
            mime = "video/*",
            dateAdded = System.currentTimeMillis()
        )
        com.duplayer.app.ui.OnlineLauncher.dismiss()
        openPlayer(online, listOf(online), PlayOptions())
    }

    private fun beginPlay(item: MediaItem, queue: List<MediaItem>, options: PlayOptions) {
        // 只有从首页/历史进来的才重置来源；从设置页内部「选解码」触发的重新起播不能覆盖它
        val now = _screen.value
        if (now != "player") {
            playerFrom = now
            if (now != "settings") playerReturnHistory = false
        }
        stopSessionSeq++
        _resumePrompt.value = null
        _queue.value = queue
        _playOptions.value = options
        _playToken.value++
        pipLifecycleToken++
        cancelPendingBackgroundSuspend()
        vm.setCurrent(item)
        _playing.value = item
        _screen.value = "player"
        uiHandler.post { updatePipParams() }
    }

    /** v3.25：底部迷你进度条 / 通知栏点击后回到当前播放会话，不重新起播、不重置进度。 */
    private fun resumePlayerSession() {
        if (_playing.value == null) return
        stopSessionSeq++
        _resumePrompt.value = null
        pipLifecycleToken++
        _screen.value = "player"
        uiHandler.post { updatePipParams() }
    }

    private fun leavePlayer() {
        // v3.5：音频播放中按返回，只退出播放页，不打断播放（通知栏与迷你条保留，可随时回到播放页）。
        // 视频 / 已暂停音频 / 已播完：先精确保存进度，弹出紧凑续播提示条，再序列化后台停止引擎。
        val cur = _playing.value
        val curQueue = _queue.value
        val keepAudio = cur != null && !cur.isVideo &&
            (engine?.state?.value?.playing == true || engine?.isUsbActive() == true)
        val (savedPosMs, savedLenMs) = saveCurrentPosition()
        val from = playerFrom
        val backToHistory = playerReturnHistory
        playerReturnHistory = false
        pipLifecycleToken++
        cancelPendingBackgroundSuspend()
        _pipMode.value = false
        _screen.value = from
        updatePipParams()
        if (backToHistory && from == "settings") {
            com.duplayer.app.ui.HistoryLauncher.show()
        }
        setBrightness(-1f)
        if (fullscreen) toggleFullscreen()
        if (keepAudio) {
            _resumePrompt.value = null
            return
        }
        if (cur != null && from == "home") {
            _resumePrompt.value = com.duplayer.app.ui.ResumePromptState.createIfEligible(
                item = cur,
                positionMs = savedPosMs,
                engineDurationMs = savedLenMs,
                queue = curQueue,
                resumeEnabled = store.state.value.resumePlayback
            )
        }
        _playing.value = null
        val stopSeqAt = ++stopSessionSeq
        Thread({
            // 用户可能马上又点开另一条：序列化校验令牌，绝不误停新会话
            if (stopSeqAt != stopSessionSeq || _screen.value == "player") return@Thread
            runCatching { engine?.setBackgroundSuspended(false) }
            if (stopSeqAt != stopSessionSeq || _screen.value == "player") return@Thread
            runCatching { engine?.stop() }
        }, "du-leave-stop").start()
    }

    // ---------- 画中画（v3.40 显式状态机） ----------
    private fun isPlayerPipEligible(): Boolean {
        val item = _playing.value ?: return false
        return _screen.value == "player" && item.isVideo &&
            !store.state.value.audioOnlyMode
    }

    /** 当前是否处于 PiP 或 PiP 进出过渡（任一层判定为是都按 PiP 处理，绝不误当普通后台）。 */
    private fun isPipOrTransition(): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && isInPictureInPictureMode) return true
        if (_pipMode.value || pipRequested) return true
        val e = engine ?: return false
        return e.isInPipFlow()
    }

    private fun cancelPendingBackgroundSuspend() {
        bgSuspendRunnable?.let { uiHandler.removeCallbacks(it) }
        bgSuspendRunnable = null
    }

    /** onPause/onStop 的后台挂起带 260ms 防抖：Android 12+ 自动 PiP 的系统回调可能晚于 onPause。 */
    private fun scheduleBackgroundSuspend(alsoPause: Boolean) {
        cancelPendingBackgroundSuspend()
        val tokenAt = pipLifecycleToken
        val r = Runnable {
            bgSuspendRunnable = null
            if (tokenAt != pipLifecycleToken) return@Runnable
            if (isFinishing || isDestroyed) return@Runnable
            if (_screen.value != "player") return@Runnable
            if (isPipOrTransition()) return@Runnable
            engine?.setBackgroundSuspended(true)
            if (alsoPause && !store.state.value.backgroundAudioOnly &&
                engine?.isUsbActive() != true
            ) engine?.pause()
        }
        bgSuspendRunnable = r
        uiHandler.postDelayed(r, 260L)
    }

    private fun buildPipParams(item: MediaItem?, autoEnter: Boolean): PictureInPictureParams {
        val ratio = if (item != null && item.width > 0 && item.height > 0)
            Rational(item.width, item.height) else Rational(16, 9)
        val clamped = when {
            ratio.toFloat() > 2.39f -> Rational(239, 100)
            ratio.toFloat() < 0.42f -> Rational(100, 239)
            else -> ratio
        }
        val b = PictureInPictureParams.Builder().setAspectRatio(clamped)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            // Android 12+：支持系统手势自动无缝进入 PiP + 小窗缩放不重建 Activity
            b.setAutoEnterEnabled(autoEnter)
            b.setSeamlessResizeEnabled(true)
        }
        return b.build()
    }

    /** 在播放页且允许自动 PiP 时打开 Android 12+ 的 autoEnter；其它页面关闭，避免系统误触。 */
    private fun updatePipParams() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        try {
            val auto = isPlayerPipEligible() && store.state.value.autoPip && !_pipMode.value
            setPictureInPictureParams(buildPipParams(_playing.value, autoEnter = auto))
        } catch (_: Throwable) {}
    }

    private fun enterPip() {
        if (!isPlayerPipEligible()) return
        if (_pipMode.value || (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && isInPictureInPictureMode)) return
        val e = engine
        // 先在引擎状态机里进入 ENTERING_PIP（音频/纯音频条目会返回 false）
        if (e != null && !e.onPipEntering()) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            try {
                pipRequested = true
                pipLifecycleToken++
                cancelPendingBackgroundSuspend()
                val ok = enterPictureInPictureMode(buildPipParams(_playing.value, autoEnter = false))
                if (!ok) {
                    pipRequested = false
                    e?.onPipEnterCanceled()
                } else {
                    // 兜底：个别 ROM 请求成功却不回调 onPictureInPictureModeChanged
                    val tokenAt = pipLifecycleToken
                    uiHandler.postDelayed({
                        if (tokenAt != pipLifecycleToken) return@postDelayed
                        if (_pipMode.value) return@postDelayed
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && isInPictureInPictureMode) return@postDelayed
                        if (!pipRequested && e?.isInPipFlow() != true) return@postDelayed
                        pipRequested = false
                        e?.onPipEnterCanceled()
                        if (_screen.value == "player" && !isFinishing) {
                            if (!store.state.value.backgroundAudioOnly && engine?.isUsbActive() != true) {
                                engine?.setBackgroundSuspended(true)
                                engine?.pause()
                            } else {
                                engine?.setBackgroundSuspended(true)
                            }
                        }
                    }, 1_500L)
                }
            } catch (_: Exception) {
                pipRequested = false
                e?.onPipEnterCanceled()
            }
        }
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if (store.state.value.autoPip && isPlayerPipEligible() &&
            !_pipMode.value && !isPipOrTransition()
        ) {
            enterPip()
        }
    }

    override fun onPictureInPictureModeChanged(
        isInPictureInPictureMode: Boolean,
        newConfig: android.content.res.Configuration
    ) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        pipRequested = false
        pipLifecycleToken++
        cancelPendingBackgroundSuspend()
        val e = engine
        if (isInPictureInPictureMode) {
            _pipMode.value = true
            requestedOrientation =
                android.content.pm.ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
            // 进入 PiP：不停止解码、不切 :no-video、不释放播放器；只确认 Surface 绑定
            e?.onPipEntered()
            e?.applyMirror()
            if (fullscreen) applyFullscreen(true)
            val tokenAt = pipLifecycleToken
            uiHandler.postDelayed({
                if (tokenAt != pipLifecycleToken) return@postDelayed
                if (isFinishing || isDestroyed || !_pipMode.value) return@postDelayed
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !isInPictureInPictureMode) return@postDelayed
                e?.verifyPipSurface("pip-enter+900")
            }, 900L)
        } else {
            _pipMode.value = false
            // 退出 PiP：进入 EXITING_PIP；由引擎按最新 Surface + 真实新帧确认，
            // 不再在 Activity 里叠加 260/900ms 两次强制 reassert，避免重复 reopen 相互冲突。
            val g = e?.onPipExiting()
            e?.onPipExited(g)
            if (fullscreen) applyFullscreen(true)
            e?.applyMirror()
        }
    }

    /** 个别 ROM 可能漏发 onPictureInPictureModeChanged；onResume 时用系统真实状态对账一次。 */
    private fun reconcilePipState() {
        val actualPip = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && isInPictureInPictureMode
        val e = engine
        if (!actualPip && !_pipMode.value) {
            // 请求进入 PiP 但系统没回调：回滚 ENTERING_PIP，避免状态机卡在过渡态
            val phase = e?.currentPlaybackPhase()
            if (pipRequested || phase == com.duplayer.app.player.PlaybackPhase.ENTERING_PIP) {
                pipRequested = false
                e?.onPipEnterCanceled()
            } else if (phase == com.duplayer.app.player.PlaybackPhase.EXITING_PIP) {
                // 退出过渡若因 Surface 重建使 guard 变化而滞留，回到前台时主动收敛
                e.onPipExited(null)
            }
            return
        }
        if (actualPip == _pipMode.value) return
        if (actualPip) {
            _pipMode.value = true
            e?.onPipEntered()
        } else {
            _pipMode.value = false
            val g = e?.onPipExiting()
            e?.onPipExited(g)
        }
    }

    // ---------- 后台省电 ----------
    /**
     * 尽量早地切到后台纯音频：SAF 文件选择器一启动就会让 SurfaceView 的 surface 失效，
     * 若等到 onStop 才停视频解码，中间会有约 0.5s 的 vout 创建重试抖动。
     * 正在请求画中画时跳过（小窗必须保留画面）。
     */
    override fun onPause() {
        super.onPause()
        if (isPipOrTransition()) {
            // 正在 PiP 或进出过渡：绝不当普通后台
            cancelPendingBackgroundSuspend()
            return
        }
        if (_screen.value == "player") {
            if (store.state.value.autoPip && isPlayerPipEligible()) {
                // 等一个极短窗口看系统是否随后发 PiP 回调（Android 12+ 自动 PiP 时序）
                scheduleBackgroundSuspend(alsoPause = false)
            } else {
                engine?.setBackgroundSuspended(true)
            }
        }
    }

    override fun onStop() {
        super.onStop()
        // 退后台/锁屏前补一次精确进度（清后台前可能只来得及走到 onStop，不能等 1s 定时快照）
        saveCurrentPosition()
        if (isPipOrTransition()) {
            // PiP 小窗仍可见：保持视频解码与 Surface，不切 :no-video、不暂停
            cancelPendingBackgroundSuspend()
            return
        }
        if (_screen.value == "player") {
            val alsoPause = !store.state.value.backgroundAudioOnly &&
                engine?.isUsbActive() != true
            if (store.state.value.autoPip && isPlayerPipEligible() && !isFinishing) {
                scheduleBackgroundSuspend(alsoPause = alsoPause)
            } else {
                engine?.setBackgroundSuspended(true)
                if (alsoPause) engine?.pause()
            }
        }
    }

    override fun onStart() {
        super.onStart()
        cancelPendingBackgroundSuspend()
        val e = engine ?: return
        // 返回的是 PiP 窗口/退出过渡：交给 PiP 状态机，不按普通后台恢复
        if (e.isInPipFlow() || _pipMode.value) return
        // 延迟到 surface 重建后再恢复画面与字幕，避免在无效 surface 上创建 vout。
        e.onHostResumed()
    }

    // ---------- 全屏 / 亮度 ----------
    /** 点击全屏按钮立即生效：隐藏系统栏 + 铺满刘海区 + 切横屏；再点恢复。
     *  兼容 edge-to-edge、刘海屏、下拉状态栏后回焦、转屏、画中画。 */
    private fun toggleFullscreen() { applyFullscreen(!fullscreen) }

    private fun applyFullscreen(on: Boolean) {
        fullscreen = on
        _fullscreen.value = on
        val c = WindowCompat.getInsetsController(window, window.decorView)
        if (on) {
            WindowCompat.setDecorFitsSystemWindows(window, false)
            window.addFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN)
            c.hide(WindowInsetsCompat.Type.systemBars())
            c.systemBarsBehavior =
                android.view.WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                val lp = window.attributes
                lp.layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                window.attributes = lp
            }
            // PiP 小窗显示期间不改 Activity 方向：否则会触发小窗反复重排/重建，甚至抢占返回后的方向。
            if (!_pipMode.value) {
                requestedOrientation =
                    android.content.pm.ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            }
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN)
            c.show(WindowInsetsCompat.Type.systemBars())
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                val lp = window.attributes
                lp.layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_DEFAULT
                window.attributes = lp
            }
            if (!_pipMode.value) {
                requestedOrientation =
                    android.content.pm.ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
            }
        }
        window.decorView.requestLayout()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        // 下拉状态栏 / 切出再回后系统栏会重新出现，全屏态下重新隐藏
        if (hasFocus && fullscreen && !_pipMode.value) {
            window.decorView.post {
                WindowCompat.getInsetsController(window, window.decorView)
                    .hide(WindowInsetsCompat.Type.systemBars())
            }
        }
    }

    private fun setBrightness(v: Float) {
        val lp = window.attributes
        lp.screenBrightness = if (v < 0) WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE else v
        window.attributes = lp
    }

    override fun onResume() {
        super.onResume()
        GlassCapabilities.onForegroundResume(applicationContext)
        // v3.24：点了系统文件选择器 / 权限页 / 其它功能再回来，统一兜底媒体库，
        // 避免 MediaStore 瞬时返回空导致首页「未找到媒体文件」。
        if (::vm.isInitialized) vm.ensureMedia()
        cancelPendingBackgroundSuspend()
        reconcilePipState()
        updatePipParams()
        if (!isPipOrTransition()) {
            // 只经历 onPause/onResume 没有 onStop/onStart（如系统弹窗、权限框）时也要恢复
            engine?.onHostResumed()
        }
    }

    override fun onDestroy() {
        pipLifecycleToken++
        cancelPendingBackgroundSuspend()
        try { unregisterReceiver(notifyReceiver) } catch (_: Throwable) {}
        // 真正退出（不是转屏重建）时撤掉通知，避免留下点不动的“幽灵媒体通知”
        if (isFinishing) runCatching { MediaNotification.hide(this) }
        // 退出 App 时：释放 USB 独占、归还 DAC、恢复系统音频路由并停止前台服务
        if (isFinishing && ::usbController.isInitialized) {
            runCatching { usbController.shutdown() }
        }
        engine?.release()
        engine = null
        super.onDestroy()
    }
}
