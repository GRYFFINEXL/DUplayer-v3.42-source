# DuPlayer · 安卓版 v3.0 安装说明

## v3.3 增量更新（本次：无损瘦身 + 性能优化 + 音频续播修复）

### 一轮做了什么

| 目标 | 做法 | 结果 |
|---|---|---|
| 缩小 APK 体积 | 不改变任何功能与内置文件，只改构建类型与 ZIP 容器层 | **235.35 MB → 142.74 MB（-92.61 MB，-39.3%）** |
| 提升流畅度 / 不卡顿 | 由 debug 变体改为 release 变体（`debuggable=false`、移除仅 debug 引入的 `ui-tooling`、内置 `baseline.prof` 让 ART 安装时 AOT 编译热点代码） | 冷启动 **1259 ms → 823 ms（-34.6%）** |
| 降低内存占用 | 同上 + 原生库保持未压缩页对齐（系统直接 mmap，不复制） | 播放中 TOTAL PSS **170693 KB → 112216 KB（-34.3%，省约 57 MB）** |
| 修复音频返回后从头播 | 见下 | MP3 重开从 `0:03` 变为 `0:28`（续播生效） |

### 体积是怎么缩下来的（全部无损、不删任何东西）

1. **release 构建类型**（源码一行未改）：排除 `debugImplementation("androidx.compose.ui:ui-tooling")`，`debuggable=false`；同时消除了 debug 包里 45.96 MB 的无效填充间隙。→ 235.35 MB 降到 173.85 MB。
2. **dex 容器压缩**：3 个 `classes*.dex` 由 `STORED` 改为 `DEFLATED(9)`，字节码一字未变。→ 173.85 MB 降到 142.69 MB。
3. **保持 `lib/*.so`（三套 ABI 共 130 MB）与 `resources.arsc` 未压缩**：`AndroidManifest` 为 `extractNativeLibs=false`，系统要求原生库未压缩且页对齐才能直接 mmap；压缩会导致安装失败或运行时加载错误，也会增加内存。
4. **`zipalign -p 4` 页对齐** + **用与旧版完全相同的 debug keystore 重签名**（SHA-256 `b12ef453…80a1` 一致），因此可以直接覆盖安装，不会报签名冲突。
5. **逐条目 MD5 校验**：release 源包 250 个条目，内容改动数 = **0**；HTML 素材、图标、皮肤、字幕、原生库、全部资源一个字节都没动。

> 复现命令：`gradle assembleRelease` → `python optimize_apk.py` → 产物为签名好的最终 APK。

### 音频续播修复（本轮唯一改动的逻辑，共 3 处最小改动）

- **真因**：诊断日志 `UI start=0 resume=25279 dur=3239` —— MediaStore 对 MP3 / VBR / 拼接文件常把 `duration` 误报成几秒甚至 0，旧读取条件 `resume < item.duration - 3000` 会把合法的 25 秒续播位置误判为「已播到片尾」而丢弃。视频的时长通常准确，所以**只有音频中招**。
- `PlayerScreen.kt`：读取端信任保存时用 VLC 真实长度判定过的进度，不再依赖不可靠的 MediaStore 时长。
- `MainActivity.kt`：`len=0` 时不得用 `t >= -3000` 判定片尾，避免误清除合法进度。
- `VlcEngine.kt`：播放就绪后在主线程补一次 seek（仅当实际位置偏差 > 1.5s），并对音频去掉会干扰起始跳转的 `:input-fast-seek`（视频仍保留以降低卡顿）。

### 完整回归（Android 13 模拟器，最终交付 APK）

| 项 | 结果 |
|---|---|
| 音频续播 | MP3 保存 25.3s → 重开 `0:28` ✅；WAV 保存 45.7s → 重开 `0:48` ✅；视频续播不受影响 |
| 视频播放 / 字幕 | 真实画面 + 「LUMEN 字幕回归测试」显示正常 |
| 全屏 | 点击后 `ROTATION_90`，状态栏/导航条隐藏；返回恢复竖屏 |
| 画中画 | Home 进小窗持续 10 秒仍是真实画面 |
| 状态栏通知 | 通知 `id=1001` / `duplayer_playback` / 3 个动作按钮；真实点击「下一首」切歌生效 |
| 设置项 | 控件材质开关 ON/OFF、情人节表白信、底部署名「本软件由杜奥奇制作编写…」均正常 |
| 稳定性 | `vout 失败 = 0`、`字幕 Surface 警告 = 0`、`FATAL = 0`、`ANR = 0` |

### 测试注意（非功能问题）

- release 版 `debuggable=false`，`adb shell run-as` 无法读取私有目录（原 debug 版可以）；这不影响任何用户功能。
- 用 `adb shell am broadcast` 从 shell 模拟通知广播会被系统按设计拒绝（`Exported Denial ... not specifying RECEIVER_EXPORTED`）；真实用户点击通知按钮走 App 自身 PendingIntent，已用真实点击验证可用。

## v3.2 增量更新（8 项一次性修复）

> 本轮严格只改下述问题相关链路，其余已验证功能一行未动；在 Android 13 模拟器上完整跑通回归后才重新打包 APK 与源码 ZIP。
> 下方 v3.1 章节中「镜像 = Compose scaleX」「玻璃 = 仅 4 处」两处描述已被本轮实现替换，以本节为准。

| # | 问题 | 修复 |
|---|---|---|
| 1 | 点最下角全屏按钮无法全屏，只有转屏才进全屏 | 新增 `applyFullscreen()`：隐藏系统栏 + `FLAG_FULLSCREEN` + 刘海区 `SHORT_EDGES` + 切 `SENSOR_LANDSCAPE`；`onWindowFocusChanged` 在下拉状态栏/切回后重新隐藏；再点或返回恢复 `UNSPECIFIED` 与系统栏；进 PiP 时暂不强制横屏 |
| 2 | 返回屏幕后画中画小窗放着放着变黑 | 新增 `VlcEngine.setPipActive()`：PiP 期间禁止任何 `:no-video` 挂起，已挂起立即恢复画面；`onPause/onStop` 用系统真实 `isInPictureInPictureMode` + `_pipMode` 双重判断，避免循环重播把小窗切成纯音频 |
| 3 | 打开软件要通知权限；状态栏上一首/下一首无效 | `POST_NOTIFICATIONS` 运行时申请（首次同意免责后弹，避免双弹窗叠加）；`ContextCompat.registerReceiver(..., RECEIVER_NOT_EXPORTED)` 修掉 targetSdk 34 下被 `catch` 吞掉的注册异常；`go(delta, force)` 忽略单曲循环强制切歌，并在 Activity 后台时延迟校验直接驱动引擎 |
| 4 | 开启镜像视频没反转 | 根因：VLC 用独立 `SurfaceView`，Compose `graphicsLayer` / `View.scaleX` 都不作用于独立 Surface；`video-filter=transform` 在 Android vout（含强制软解）下也被绕过。改为**镜像态切 TextureView**（普通 View，`scaleX=-1` 必生效），正常态仍用高性能 SurfaceView；并在 `build()` 补上 `mirror/audioOnly` 冷启动初始化 |
| 5 | 大体积/高码率视频黑屏卡顿 | 全局 `--drop-late-frames` / `--skip-frames`，省电模式解码线程由 2 提到 ≥4；`item.size >= 200MB` 时自适应 `:file-caching=1500`、`:network-caching=3000`、`:avcodec-skiploopfilter=4`、`:input-fast-seek`、丢帧与时钟容错 |
| 6 | 液态玻璃效果不明显、没扩展到 UI 与播放器内部 | 材质改为「GPU `RenderEffect` 磨砂底（独立层、不糊文字）+ 锐利 8~12dp 折射环带/微弱色散 + 上下缘冻结高光 + 1.5% 噪点 + 高对比描边」；新增 `Modifier.liquidGlass()` 一行式扩展到设置页 8 张卡片、设置页顶栏、首页计数/筛选/文件夹胶囊、播放器 toast/手势提示/返回与解锁圆钮。`SYSTEM` 分支返回**原 Modifier 对象**，OFF 零漂移 |
| 7 | 返回后再打开从头重播 | 致命 bug：`leavePlayer()` 先保存进度再 `engine.stop()`，随后 `PlayerScreen` 的 `DisposableEffect.onDispose` 用已归零的 `getTime()` 走到 `clearPosition()`，把刚存的进度删掉。改为只补充保存、绝不清除；并修正 `item.duration=0` 时 `resume < duration-3000` 恒 false 的条件 |
| 8 | 首次启动弹出免责声明 HTML，点「我已知晓并同意」后关闭且不再弹 | `assets/disclaimer.html` 原样渲染（HTML 一行未改）+ `DisclaimerScreen` JS 桥（按钮 click 与 `window.close()` 都回调 native）；`SettingsStore.isDisclaimerAccepted()` 持久化，只弹一次；返回键不允许跳过；同意后才申请通知权限 |

### 完整回归结果（最终 APK，Android 13 模拟器）

| 验证项 | 结果 |
|---|---|
| 首次冷启动 | 免责声明完整渲染 → 同意 → 通知授权 → 首页；二次冷启动不再弹免责、不再弹权限 |
| 续播（60 秒 WAV） | 保存 `pos_…=14095`，重开显示 `0:17`（从上次位置继续） |
| 镜像 | 同一冻结帧像素判定：`OFF vs 翻转后(ON)=48.8` 远小于 `OFF vs ON=93.3` → 真实水平翻转；点击切换渲染层 vout 失败 0 |
| 全屏 | 点击进入 `ROTATION_90` + 状态栏/导航条隐藏；返回恢复 `ROTATION_0` |
| 画中画 | 小窗持续播放 12 秒仍是真实画面，不黑屏 |
| 大文件 | 198.3 MB 视频正常起播、画面完整 |
| 液态玻璃 | ON 时设置页/首页/播放器内部浮层均为明显多层磨砂；关闭后恢复，OFF 前后像素均差仅 1.4/1.2/1.9（来自时钟与背景动画） |
| 字幕 SAF 往返 | 导入落盘成功，SAF 打开与返回全程 `video output creation failed = 0`、`can't get Subtitles Surface = 0` |
| 全程稳定性 | `video output creation failed = 0`、`FATAL EXCEPTION = 0`、`ANR = 0`、无 native 崩溃 |

> **已知限制**：GPU 磨砂底是「材质层模糊」而非实时背景采样模糊 —— Compose 1.7 缺少 `GraphicsLayer.record/drawLayer`，且 `backdrop-android:2.0.1` 要求 Compose 1.12 / Kotlin 2.4 与本工程不兼容。要做到逐像素真 backdrop 折射，需单独立项升级 Compose/Kotlin。镜像开启时走 TextureView，超高码率片在该模式下的性能略低于 SurfaceView（默认关闭，不影响正常播放）。

## v3.1 增量更新（上一轮）

**Bug 修复**
- 镜像反转：改由 Compose 渲染层 `scaleX(-1)` 实现，硬解下也真实反转，不再重建 vout、不再黑屏。
- 全屏按钮：补充 `FLAG_FULLSCREEN` + insets 同步，点击真正铺满屏幕。
- 返回续播：在 `stop()` / 切歌前保存进度，再次点击同一视频或音频从上次位置继续。
- 列表位置：媒体库滚动状态提升到 Activity，退出播放器再回来不回到列表顶部。

**新增**
- 下拉状态栏媒体控制：封面 / 标题 / 进度 / 播放暂停 / 上一首 / 下一首（Android 原生 MediaSession + MediaStyle）。
- 设置页最底部软件名称下方新增署名：本软件由杜奥奇制作编写，仅供于测试学习日常个人使用请勿商用。
- 设置页独立入口「情人节皮肤 · 玫瑰信」：一键切换玫瑰皮肤并打开用户提供的 HTML 表白信，点返回即回正常播放器主页。
- App 图标替换为用户提供的 DUPlayer 紫蓝渐变图标（各密度 mipmap + 圆形图标）。
- **iOS 27 液态玻璃外观开关**（设置 → 外观与皮肤 → 控件材质）：默认 OFF，OFF 时 App 与旧版像素级一致；ON 时仅 4 类浮层（底部控制条 / 顶栏 / 倍速胶囊 / 侧滑面板）挂玻璃材质，附无级「通透度」滑块。配置走 DataStore；三档降级集中在 `GlassCapabilities`（Full API33+ / Blur API31~32 / Tint 低内存·省电·API<31）；高光冻结中点，无陀螺仪、无 InfiniteTransition、无整包 Material3 替换。

> 技术说明：未引入 `io.github.kyant0:backdrop:2.0.1`（其要求 Compose 1.12 / Kotlin 2.4，与本工程 Compose 1.7 / Kotlin 1.9 不兼容），改用自实现效果原语，保证不冲击既有正常代码。
> **已知限制**：当前 Compose 版本缺少 `GraphicsLayer.capture/drawLayer` 真 backdrop 采样 API，玻璃浮层采用「多层着色 + 边缘折射环带 + 冻结高光 + 1.5% 噪点 + tint 反相关」近似实现，视觉接近 iOS 27 但并非逐像素背景模糊采样；若需真折射/真模糊，需升级 Compose/Kotlin 后接入 backdrop 2.0.1（属独立立项）。

## 安装
1. 把 `DuPlayer-Android.apk` 传到安卓手机（数据线、微信文件传输、QQ、网盘均可）。
2. 在手机上点开 APK 安装，系统提示「禁止安装未知来源应用」时选择「允许 / 仍要安装」。
3. 打开后授予「读取视频 / 音频 / 图片」权限，App 会自动扫描全机媒体。

> 适用系统：安卓 12（API 31）及以上。APK 内置 arm64-v8a / armeabi-v7a / x86_64 三套解码库，手机、平板、模拟器均可安装。
> 包名：`com.duplayer.app`，版本 `3.0`（versionCode 3），Launcher 与 UI 名称均为 **DuPlayer**（原 LUMEN 光影已更名）。

---

## v3.0 本轮修复与新增（只改了这些，其余已验证功能保持不动）

### 指定 Bug 修复
| 问题 | 修复 |
|---|---|
| 播放视频时 UI 一直固定钉在屏幕最上方、控件隐藏逻辑异常 | 顶栏改为随控件淡入淡出；精简为「返回 / 标题 / 耳机 / 设置 / 更多 / 锁定」，深色不透明底避免浅色画面文字重影；控件隐藏后只保留左上角 34dp 小圆形返回按钮 |
| 画中画后台播放黑屏、点回视频卡死黑屏 | `VLCVideoLayout` attach 幂等化（PiP 进出不重建 SurfaceView）；`onPictureInPictureModeChanged` 主动 `reassertVideo()` 刷新 vout；PiP 小窗只保留画面；Activity 退到后台时统一切到 `:no-video` 音频播放，surface 销毁期间不再产生 vout 重试洪泛 |
| 播放流程卡顿 / ANR | VLC 事件回调线程内不再调用任何 `player.*` / `addSlave`，统一由主线程 `onPlayingReady()` 下发；进度轮询省电模式由 250ms 降为 500ms；皮肤图片异步 IO 解码；纯音频模式用不透明音频舞台覆盖而非销毁视频 Surface |
| 字幕完全不可用，上传 SRT 黑屏 / 闪退 / 不加载 / 不显示 | 见下方「字幕系统」 |

### 新增功能
1. **App 改名 DuPlayer**：包名 / namespace / applicationId / 主题名 / rootProject / Launcher 名 / UI 标题全部同步。
2. **视频纯音频模式**：播放页顶栏耳机按钮或「更多」面板开关；后台不渲染画面，可随时切回。
3. **10 套科技感皮肤**：极光紫 / 赛博青 / 霓虹粉 / 深海蓝 / 熔岩橙 / 翡翠绿 / 星夜银 / 量子红 / 全息幻彩 / 暗金黑曜；支持**自定义上传图片作皮肤**；**一键还原默认**（重置皮肤、语言、排版、流光强度、镜像）。
4. **播放页镜像翻转**（VLC transform 滤镜）+ **EQ 均衡器**：18 种预设 + 自定义 10 段 EQ（31Hz~16kHz）与 Preamp。
5. **中英文切换**：设置页「界面语言」，全应用文案即时切换。
6. **音频播放自定义封面海报**：「更多」面板可更换 / 恢复默认封面。
7. **4 种媒体库排版**：封面网格 / 紧凑列表 / 大卡海报 / 横向货架（按目录分组）。
8. **后台进程 / 内存 / 发热优化**：省电模式、后台纯音频播放、默认视频纯音频模式三个开关；Activity 一退到后台（含系统文件选择器、按 Home）即以 `:no-video` 重开同一媒体，视频解码器从源头不再创建，音频连续播放；回前台再保留进度恢复画面；降低解码线程与轮询频率。实测后台与 SAF 往返期间 `video output creation failed` 为 0。
9. **视频封面长按菜单**：「播放设置」（播放 / 从头播放 / 续播 / 倍速 / 比例 / 软解）与「完整属性」（格式、MIME、编码、分辨率、码率、帧率、时长、大小、采样率、声道、轨道数、路径、字幕、解码引擎）。
10. **当前视频转 MP3 保存到本地**：优先无损直抽 MP3 音轨，否则 LibVLC `sout` + libmp3lame 转 192 kb/s MP3，保存到 `Music/DuPlayer`。
11. **字幕导入可靠入口**：播放页顶栏「更多」面板新增「导入外挂字幕」，直接调起系统文件选择器。

### 字幕系统（重点修复）
- **字幕 Surface 修复（根因之一）**：`attachViews(layout, dm, subtitles, textureView)` 的第 3 个参数必须为 `true`，否则 VLC 不会创建字幕 Surface，日志持续报 `can't get Subtitles Surface`，外挂字幕永远不显示。现已全链路启用。
- 导入校验：扩展名白名单（SRT / ASS / SSA / VTT / SUB / SBV / TXT）、8MB 上限、时间轴正则校验，避免把任意文本交给 VLC 引发黑屏 / 闪退。
- 编码归一：UTF-8 BOM、UTF-16LE/BE、GB18030 统一转 UTF-8 + LF，存入私有 `files/subtitles/`。
- 同名 SRT / ASS / SSA / VTT 与手动导入字幕都在**打开媒体前**用 `media.addSlave()` 挂载，字幕轨必然存在。
- **后台 vout 洪泛修复（根因之二）**：SAF 文件选择器会让 Activity 退到后台并销毁 SurfaceView 的 surface，仅 `setVideoTrack(-1)` 无法停在解码器，VLC 会每帧重试创建 vout（实测 3 秒内上百条 `video output creation failed` + `no frame!`）。现改为后台 `:no-video` 重开、回前台合并成一次「重绑定 surface + 保留进度重开」。
- 导入字幕与回前台恢复共用一个防抖调度：只记录字幕路径，等 surface 真正有效后统一重开并挂载，全程**不在播放中调用 native `addSlave`**；单文件循环重播也会保留手动导入的字幕。
- 播放中删除字幕只关闭 spu 轨道，不重开媒体。

---

## 保留的 v2.0 基础能力（未改动）
- **媒体库**：MediaStore 三路扫描（Video / Audio / Files 兜底）、系统缩略图秒开、0 时长与 NULL 元数据文件不漏、格式 / 画质 / 时长 / 大小 / 文件夹 / CC 角标、分类、搜索、排序、重扫、隐藏系统提示音。
- **视频 UI**：影院黑舞台、单击显隐控件、双击播放暂停、横向快进快退、左侧音量 / 右侧亮度、锁定、全屏、睡眠定时、进度记忆、跳过片头、0.25×–4× 倍速、9 种画面比例 + 自由缩放、播放列表、音量增强至 200%。
- **音频 UI**：流光渐变 + 旋转唱片 + 呼吸光环 + 动态频谱。
- **设置**：解码（硬解优先 / 强制软解 / 环路滤波 / 线程 / 缓冲）、播放行为（自动连播 / 循环 / 随机 / 自动 PiP / 常亮）、字幕样式、画面、界面、媒体库共 7+ 分组，SharedPreferences 持久化。
- **画中画**：播放页「小窗」或按 Home 自动进入，系统播放 / 全屏 / 关闭控件可用。
- **外部打开**：系统文件管理器「用 DuPlayer 打开」直接播放视频 / 音频。
- **解码**：LibVLC 3.6 —— H.264 / HEVC / VP9 / AV1 / MPEG-2 / WMV / MOV（iPhone）/ MKV / AVI / FLV / TS / WebM / 3GP / AC3 / DTS 等；硬解优先且失败自动回退软解；`content://` 通过 AssetFileDescriptor + 文件路径 + Uri 三重回退。

---

## 手势速查
| 操作 | 效果 |
|---|---|
| 单击画面 | 显示 / 隐藏控件 |
| 双击画面 | 播放 / 暂停 |
| 左右拖动 | 快进 / 快退 |
| 左侧上下拖动 | 音量 |
| 右侧上下拖动 | 亮度 |
| 顶部 ← / 系统返回键 | 返回媒体库（不会退出 App） |
| 锁形按钮 | 锁定触控 |
| 长按媒体封面 | 播放设置 + 完整属性 + 转 MP3 |

---

## 实测验证（Android 13 x86_64 模拟器，真实 MP4 / AVI / MKV / MP3 / SRT 文件）
| 项目 | 结果 |
|---|---|
| 冷启动 / 全盘扫描 | 媒体全部扫出，首页封面墙正常，零 ANR / 零崩溃 |
| 顶栏与控件 | 控件显示时顶栏完整；4 秒后自动隐藏，仅剩左上角小圆返回，画面与字幕持续 |
| 音频模式 / 镜像压力测试 | 连续 3 轮共 9 次快速切换，进程始终存活，logcat 无 ANR / FATAL / Watchdog，画面与字幕正常 |
| 画中画 | 桌面悬浮小窗显示真实视频画面 + 系统控件；返回全屏后进度继续推进、无黑屏卡死 |
| 皮肤 / 语言 / 排版 | 霓虹粉切换、自定义图片皮肤上传、英文全界面、紧凑列表 / 大卡海报 / 横向货架、一键还原默认全部生效 |
| EQ | 18 种预设（实测 Dance）+ 自定义 Preamp/10 段滑杆正常 |
| 长按菜单 | 播放设置与完整属性（1920×1080 / AVC / 3956 kb/s / 30fps / 44100Hz / 2ch）完整显示 |
| 视频转 MP3 | `Music/DuPlayer/test_h264.mp3`，137926 B，文件头 `ff fb b0 64`（真 MPEG Layer III），UI 提示 192 kb/s |
| 字幕 | 同名 SRT 自动显示；UTF-8 BOM 与 GB18030 两种 SRT 手动上传均转码为 UTF-8/LF、落入私有目录并各自生成独立字幕轨；画面正常显示「手动导入字幕 第二条」；SAF 往返全程 `video output creation failed` = 0，无 ANR / 闪退 |
| 后台 / Surface 生命周期 | 打开选择器、Home 进画中画、返回全屏三种路径均正常；后台无 vout 洪泛，小窗与全屏都是真实画面 |
| 音频自定义封面 | 更换封面后唱片圆图显示自定义图片；恢复默认后私有 `files/covers` 清空 |
| 性能省电 | 设置页三项开关与说明完整，默认开启 |

## 说明与边界
- APK 约 187MB，体积来自三套完整解码库（全格式支持的前提）。
- 这是 **debug 签名版**，可直接安装使用；上架应用商店需另做 release 签名。
- 4K60 / 8K 是否流畅取决于手机 SoC 的硬解能力，App 已做硬解优先、多线程解码与软解兜底，但无法突破硬件上限。
- AVI 等系统不生成缩略图的格式会显示格式占位卡；App 已尝试多层抽帧兜底。
- 字幕导入依赖系统文件选择器（SAF），不同 ROM 的目录导航路径略有差异。

## 源码
完整 Kotlin + Jetpack Compose 工程在 `android/LumenPlayer/`，用 Android Studio 打开即可重新编译（Gradle 8.9 / JDK 17 / compileSdk 34）。
