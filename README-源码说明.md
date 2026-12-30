# DuPlayer v3.32 — 完整源码（稳定性 / 流畅度 / 兼容性增强版）

> **v3.32（当前版本，2026-12-19）**：`versionCode 32 / versionName 3.32`，arm64-v8a，minSdk 31 / targetSdk 34。
> 本版聚焦稳定性、播放流畅度与格式兼容：修复 VLC 回调线程直接调用 native 的高风险路径，
> 修复「软件解码」设置未真正生效、纯音频退后台被多余重开、拖动进度条回弹、后台进度校准旧回调误触发；
> 扩充扫描格式（MXF/M2TS 变体/WTV/M2V/M4B/WV/TAK 等）、修复代理特殊字符凭据、QuickTime 缓存串卷、
> 微博相对地址；历史记录改为后台单线程写盘，续播快照降频到 1s 并保留退后台精确落盘，
> 缩略图/专辑封面补齐异常路径资源释放与缓存。完整改动见 `文档/v3.32-改动说明.md`。
>
> 构建：`./gradlew assembleRelease`（工程内 `keystore/duplayer-release.jks` 自动签名，产物
> `app/build/outputs/apk/release/app-release.apk`；也可用根目录 `./build_apk.sh`）。
> 新签名自 v3.29 启用，与 v3.28 及更早版本不同；v3.29~v3.31 可直接覆盖安装。
> v3.32 源码包内已同步更新构建脚本与 Gradle 内存配置。下文为历史迭代记录（保留原文）。

本包：`com.duplayer.app`，**versionCode 32 / versionName 3.32**，arm64-v8a，
关于页动态读取 APK 版本号；构建脚本见根目录 `build_apk.sh`，
本轮改动与验证边界见 `文档/v3.32-改动说明.md` 与 `交付说明-v3.32.md`。

> 本轮：iPhone MOV 文件头品牌探测补齐（改名成 .mp4 也能走 QuickTime 专用链路）；
> PiP 长时播放与返回后的二次画面复检；字幕整套设置即时生效；iOS UI 授权/分类切换兜底；
> 四套设置页各新增「浏览本地相册照片」「解析视频链接」入口（相册四套观感不同、Pager 滑动）；
> 四套 UI 播放音视频时底部常驻实时进度条，点击回到当前播放页；
> 在线解析只在线观看、不下载；网络播放大缓存 / 防盗链 / 重连优化。

## v3.21 交付版（本包，详见 `文档/v3.21-交付说明.md`）

- 版本：`versionCode 21 / versionName 3.21`，关于页与四套设置页版本文本同步。
- 交付 APK：`DuPlayer-v3.21-arm64.apk`（56 MB，release + R8 + 资源压缩，
  arm64-v8a，v2 签名，zipalign 4 字节对齐，CRC 完整）。
- 编译验证：Kotlin 0 error、R8 + lintVital + 打包全流程通过；
  静态回归 `python3 验证脚本/verify_v321.py`（47 条断言，含 Kotlin 括号平衡）。
- 边界：打包环境用临时搭建的 SDK / JDK 17，APK 用**新生成的 debug 证书**
  签名（SHA-256 `08:F6:B7:1E…75:16:39`），与既有包的 debug keystore
  `b12ef453…80a1` 不同，**不能覆盖安装**，需先卸载旧版或用原证书重签；
  无真机 / 模拟器，MOV 实机解码帧、四套 UI 渲染帧、PiP 长时画面与各站点
  解析成功率均未上机验证。

---

以下为历史迭代记录（保留原文，便于对照根因与禁区）：

## v3.22 整改（最近一轮，详见 `文档/v3.22-改动说明.md` / `文档/v3.22-验证报告.md`）

- iOS UI **重新设计排版**，不再与经典页同构：浮动玻璃胶囊 + Hero 轮播舞台 + 圆形分类岛 +
  横向竖版画廊 + 悬浮玻璃 Dock；设置页改两列 tile 控制台 + 半屏详情面板；
  播放页改悬浮胶囊顶栏 + 右侧竖轨 + 中央悬浮 Deck + 居中面板。液态玻璃与开关联动全部保留。
- MOV 根因修复：libVLC 3.6 无 `content://` access，上一版恢复链路跳过 afd 改传 Uri，
  一进恢复必然黑屏；多级 `advanceRoute` 又被反复触发成硬解/软解/Turbo 轮播（极卡）。
  本版改为 `movStage` 两档、只降一次：首播即 `:demux=avformat` + 硬解 + 可 seek fd/path，
  失败仅降级一次到 ffmpeg 全核软解 + 大缓存；QuickTime 永不交给 Turbo。
- 删除 mux 专用的 `:avformat-format=mov`；afd 声明长度 -1 时改用裸 `FileDescriptor`。
- 本机 42 条断言 + 状态机模拟全部通过；无真机，实机解码帧未验证。

## v3.21 整改（详见 `文档/v3.21-改动说明.md`）

- `ui/ios/IosGlass.kt` 新增液态玻璃材质系统；`IosTheme` / `IosHome` / `IosSettings` /
  `IosPlayer` 全面重画为 iOS 27 审美（光晕底、玻璃分组卡片、折射环带、色散、大圆角）。
- 「iOS 27 液态玻璃」开关通过 `LocalIosGlass` 覆盖 iOS UI 全界面（含弹窗、面板、工具栏），
  关闭时仍保留基础玻璃质感；皮肤 11 同步换成液态玻璃色板。
- 播放链引入 `recoveryLevel` 三级兼容链路：标准 → avformat + ffmpeg 软解 →
  Android 原生 MediaExtractor/MediaCodec，修掉 MOV「有声音没画面 / 一直 opening」的三条死路。
- 起播看门狗 6s→2.8s、Turbo 初始化超时 6s→3.5s；高码率最终链路补大缓存 / 丢帧 / 跳环路滤波。
- 正常播放路径、其余三套 UI 逻辑与已验证可用功能全部未动；本轮无真机，见文档第 5 节边界。

## v3.20 本轮改动

### A. 苹果手机拍摄的 MOV / QuickTime 能完整打开

- 新增 `data/MediaFormats.kt`：按扩展名 / MIME / `ftyp qt  ` 主品牌识别 QuickTime。
- `VlcEngine.wantTurbo()` 对 QuickTime 直接返回 false：MOV 的样本表是绝对文件偏移，
  Turbo 的「初始化段 + 尾部」虚拟分片窗口会把它改坏，MediaExtractor 读不出轨。
- `FragmentedMp4.probe()` 读文件头，命中 `qt  ` 立即放弃分片索引。
- `openMedia()` 对 QuickTime 优先用完整文件路径、关 `input-fast-seek`、加大缓存；
  6 秒还没进 Playing 或收到 `EncounteredError` 时自动切「avformat 解封装 + ffmpeg 软解」
  兼容链路（顶栏显示 `MOV 兼容模式`），不再「点了完全没反应」。

### B. 音频模式 → 视频模式不再黑屏

- 旧逻辑用 `setVideoTrack()` 补轨，再用 `shownPictures() > 0` 判断是否出画；
  该计数是整条 media 的累计值，切音频前早已大于 0，黑屏永远校验不出来。
- 现在 `updateSettings()` 在「音频 → 视频」时统一 `cancelRestore + reopen(带视频)`，
  走 `startVideoOutput` 的「等 surface → 重绑 → 开媒体 → 出帧校验」标准链路。
- `applyVideoState()` / `scheduleVideoRestore()` 的判据全部改为「本次切换后的帧增量」。

### C. 小窗 / PiP 不再放着变黑

- 默认内核从 v3.13 起就是 Turbo，而旧看门狗只覆盖 libVLC，Turbo 下帧停滞无人处理。
- `startWatchdog()` 新增 `turboWatchdogTick()`：`renderedFrames` 不涨且输出 Surface 仍有效时，
  调 `TurboCore.reassertOutput()` 释放并重建视频解码器、重新定位数据源（不动音频与主时钟）。
- `setPipActive()` 的 Turbo 分支不再误走 libVLC 的 `scheduleRestore()`；
  PiP 进出、回前台、`reassertVideo()` 都补一次强制输出重建。
- libVLC 看门狗在 PiP 期间每轮 `updateVideoSurfaces()`，并在画面恢复后重置自愈预算，
  避免长时间小窗把 `REPAIR_MAX` 一次耗光。

### D. 第四套界面：iOS UI（uiStyle = 3）

- 新增 `ui/ios/`：`IosTheme.kt`（系统色 / Large Title / insetGrouped / Segmented / sheet）、
  `IosHome.kt`、`IosSettings.kt`、`IosPlayer.kt`。
- 按 Apple SwiftUI / HIG 规则重画视觉层；不复制播放逻辑，全部共用
  `PlayerViewModel` / `SettingsStore` / `VlcEngine` / `MediaRepository`。
- 四套设置页（经典 / NEO / 虚幻流体 / iOS UI）都加入 4 选 1 切换入口；
  `MainActivity` 里 `if (ios) … else if (fluid) … else if (neo) … else 经典`。
- iOS UI 下全局皮肤切到第 11 套「iOS UI · 深色」，让复用的关于 / 历史 / 属性 /
  权限 / 解码选择器浮层也保持 Apple 语义色；切回其它界面自动恢复用户原皮肤。
- 功能清单与经典页逐项对齐：扫描/权限/搜索/分类/目录/四种排版/长按菜单/导出 MP3、
  全部设置分组、播放页手势/字幕/音轨/EQ/比例/倍速/镜像/音频模式/PiP/全屏/封面/
  导出/属性/睡眠定时/锁屏/解码选择/续播。

### E. 版本与交付

- `versionCode = 20`，`versionName = "3.20"`，关于页与三套旧设置页版本号同步。
- 构建产物：`DuPlayer-v3.20-arm64.apk`（完整 release，同一 debug 证书，可覆盖安装）。
- 完整源码 ZIP：`DuPlayer-v3.20-完整源码.zip`。

## v3.19 改动（仍有效）

### A. 「选 Turbo 却变硬解」的三个真因

1. `startTurbo()` 只要 `attachedLayout == null` 就立刻判定 Turbo 失败并回退 libVLC ——
   而切换瞬间新渲染层要等 Compose 下一帧才 attach。现在改为最多等 1.5s 等 layout。
2. `doPlay()` 用默认 `State` 把 `kernelGen` 重置成 0，刚 +1 的代次被抹掉，
   Compose 来回重建渲染层，attach/detach 交错 → 黑屏。现在沿用当前代次。
3. 切换完成后又把 `attached / attachedLayout` 置空，可 Compose 已经 attach 了新 layout，
   后续 startTurbo/startVideoOutput 永远等不到 layout。现在不置空。

### B. 切换卡死

`switchKernel()` 里 `player.stop()` / `releaseMedia()` / Turbo 线程回收全部移到后台线程，
主线程只负责更新 UI 状态；`kernelSwitchToken` 保证连续切换只有最后一次生效。

### C. 渲染层不再互相踩

- `installTurboViews()` 幂等：同一块 layout 已装过就复用，不再把正在出帧的 SurfaceView 摘掉。
- `bindViews()` 抢回 layout 前先摘掉 Turbo 的 SurfaceView，避免盖住 libVLC 的 vout。
- Turbo → libVLC 时先重绑 view 再等 surface，省掉 1.5s 白等。

### D. 顺带修的两个 Turbo 边界

- 循环重播 / 复用 SurfaceView 时从 `holder.surface` 现取 Surface，解决 `video surface not ready` 黑屏。
- 片尾 EOS 不回报导致时钟钉死：加 1.5s 兜底强制收尾（判据用真实时长 `lengthUs`）。

## 目录结构

```
DuPlayer-v3.7-完整源码/
├── AGENTS.md               ← 交接指南（禁区 + v3.4/v3.5/v3.6 不许回退的红线）
├── 优化说明-v3.4.md        ← 体积/发热优化说明（仍然有效）
├── 文档/v3.7-改动说明.md   ← 本轮：第三套界面「虚幻流体」
├── 文档/v3.6-改动说明.md   ← v3.6：小窗黑屏四层自愈 + NEO 界面
├── 文档/v3.5-修复说明.md   ← v3.5：音频→视频黑屏 / 音频续播 / 镜像 / 开屏
├── Android/LumenPlayer/    ← 完整可编译 Android 工程（含 gradlew 8.9）
├── Web/                    ← 网页版播放器源码（项目前身，含 ffmpeg.wasm 依赖）
├── 文档/                   ← 修复说明 + 改动 diff + 安装说明 + HTML 素材
├── 验证脚本/               ← 模拟器回归 / 分析 / 打包脚本（含本轮 package_v36.py）
└── 本轮验证截图/           ← v3.2 ~ v3.7 关键实测截图（v37_*.png 为本次）
```

## v3.6 本轮改动

### A. 小窗（PiP）黑屏：四个入口一次修完

| 现象 | 根因 | 修法 |
|---|---|---|
| 播放中进小窗，放着放着黑屏 | 进 PiP 时窗口被交给 SystemUI，SurfaceView 的 Surface 销毁重建；libVLC 的 `AWindow.setSurface` 在 `Surface.isValid()==false` 时**静默丢弃**新 Surface（日志无错、Vout 照触发、进度照走） | 自有 `SurfaceHolder.Callback` 接管生命周期：`surfaceCreated/Changed` → `updateVideoSurfaces()` + 帧数核对 → 不前进则保留进度重开 |
| 从小窗回全屏，直接黑屏 | 同上，且旧 `reassertVideo()` 在 `attached==true` 时**什么都没做** | `reassertVideo()` 重写：重新登记 + 900ms 帧数校验 + 按需自愈；PiP 进/出分别 420ms / 260ms 触发 |
| 关闭小窗再回 App，视频黑屏 | 部分 ROM 保留 Activity 只走 onStop/onStart，恢复路径没重绑 Surface | 起播等待被 `surfaceDestroyed` 打断后自动补一次；回前台仍走 `onHostResumed → scheduleRestore` |
| 极端情况（没有任何 Surface 事件）静默死亡 | 无 | 帧停滞看门狗：每 2s 读 `displayedPictures`，连续 3 次不涨而解码帧在涨 → 轻量自愈，再失败 → 重建 libVLC（单次播放最多 3 次） |

### B. 新功能：设置 → 切换 App UI（NEO）

- 入口：设置 → 外观与皮肤 → 「切换 App UI」；NEO 设置页 00 INTERFACE 同样可切回。
- **经典界面一行未删**：`uiStyle == 0` 走的就是 v3.5 原来的 `HomeScreen / SettingsScreen / PlayerScreen`。
- NEO 是独立设计的第二套界面（`ui/neo/`，约 2.4k 行）：
  近黑油墨 + 发丝线网格 + 酸性柠檬绿单色高亮 + 等宽仪表读数 + 直角方框控件；
  首页（四种排版 / 搜索 / 目录 / 长按菜单 / 导出）、设置（00~07 规格表）、
  播放页（视频 HUD / 雷达式音频舞台 / 五个抽屉面板）全部重做。
- 动效只用一份低频时钟、只在绘制阶段读值，切换不重新扫描、不重建播放状态。

### C. 冷门编码自动软解（`player/CodecProbe.kt`）

- 打开媒体前用 `MediaExtractor` 读一次轨道 mime（缓存在内存，同一条目只探一次，通常 <15ms），
  命中冷门表就自动 `:avcodec-hw=none` —— 不用再去设置里手动勾「强制软件解码」。
- 视频：VP9 / VP8 / AV1 / VC-1 / MPEG-4 / Theora；音频：OGG / Vorbis / Opus / WMA / APE / DTS /
  AC3-EAC3 / TrueHD / WavPack / TTA / FLAC / ALAC。
- 框架读不到头的容器（rmvb/flv/ape…）按扩展名兜底；`.mkv` `.avi` 这类混合容器不参与推断。
- **视频文件只看视频轨**，避免「H.264 + Opus 的 mkv」为了音轨把 4K 视频拖回软解。
- 运行时兜底：seek 后位置不动 → 自动切软解重开；自愈第二次失败 → 自动降级软解。
- 顶部状态会显示「软解·自动 VP9」/「软解·自动 Vorbis」；H.264/H.265/AAC/MP3 仍是「硬解优先」，参数零改动。

### D. 开屏：4 张随机 + 2 秒硬上限

| 文件 | 风格 |
|---|---|
| `splash.html` | 原版（用户提供，**逐字节未改**，md5 `10ae8755…`） |
| `splash_pulse.html` | 心电脉冲 + 逐字上浮品牌（酸性绿） |
| `splash_grid.html` | 3D 线框地平线 + 工业排版（薄荷绿） |
| `splash_beam.html` | 纵向光束扫过 + 描边错位大字（橙） |

每次冷启动随机取一张（不会连续两次重复），计时锚点改为**组合开始**：
`1680ms → onPrepare → 320ms → onFinish`，总时长恒定 2 秒，页面再慢也只会截断动画。
主框架加载失败直接进 App；运行期隐藏原版占位界面，并去掉 `.glow` 的 `filter:blur`
与 `.scan` 的 `mix-blend-mode`（这两类图层在 WebView 硬件合成下偶尔会在屏幕左缘漏出灰块）。

### E. 第三套界面：虚幻流体（v3.7，`ui/fluid/`）

- 与经典 / NEO 并列，`uiStyle = 2`。流体光团背景 + 按下倾斜的立体反馈 + 自转虹彩刻度盘 +
  液态进度条/开关/滑杆；首页 / 设置 / 视频播放 / 音频舞台四屏全部独立设计。
- 入口：经典设置、NEO 设置、流体设置三处都能切（同一个 `uiStyle` 字段）。
- 播放时序、面板能力、导出/字幕/睡眠定时与经典页完全一致，只是换了呈现层。
- 详见 `文档/v3.7-改动说明.md`。

改动文件：`player/VlcEngine.kt`、`MainActivity.kt`、`data/SettingsStore.kt`、
`ui/SettingsScreen.kt`（只新增一张「切换 App UI」卡片）、`app/build.gradle.kts`（版本号）、
新增 `ui/neo/*`（4 个文件）、`ui/fluid/*`（4 个文件）、`player/CodecProbe.kt`、
`assets/splash_pulse|grid|beam.html` 与 `验证脚本/package_v37.py`。

### F. v3.8：播放历史 + MediaInfo + 解码策略

- `data/PlayHistory.kt`：独立 SP 存历史（进入登记 / 每 6s 刷进度 / 片尾标记看完），设置里「历史记录」页、
  清空按钮、以及「清除全部播放记录」联动清空。
- `util/mediainfo/*` + `ui/MediaInfoScreen.kt`：MediaInfo（BSD-2-Clause）读全部轨道参数，
  长按 / 播放页更多均有「查看完整属性」入口。依赖 `io.github.marlboro-advance:mediainfo-android:1.0.2`。
- 解码策略：视频默认硬解，仅 >30Mbps / >60fps / ≥4GB 预选软解；音频冷门编码仍软解。
- OGG/Opus 拖动：重开时补 `pendingSeekMs`、500ms 二次 setTime、音频专用 seek 守卫。
- 详见 `文档/v3.8-改动说明.md` 与 `文档/THIRD-PARTY-LICENSES.md`。

### G. v3.9：稳定性与体积

- 比例失效 / PiP 长宽比 / 音频↔视频切换黑屏：`Event.Vout` 后异步复贴比例与 surface，
  切回视频轨 700ms 校验显示帧数，异常直接 `reassertVideo()`。
- 返回键：关于 / 历史 / 完整属性三个浮层统一 `BackHandler`，不再退到桌面。
- NEO 跑马灯改帧驱动（`withFrameNanos`），消除 12fps 顿挫。
- 虚幻流体视频两侧灰光删除；历史记录加封面缩略图；新增「关于 App」页。
- 交付改 release + 压缩原生库：109.56 MB → **24.27 MB**。详见 `文档/v3.9-改动说明.md`。

## v3.5 改动（播放链路，仍然有效）

| # | 问题 | 修法（详见 `文档/v3.5-修复说明.md`） |
|---|---|---|
| 1 | 音频 → 视频 **概率性黑屏**（进度在走、画面全黑，之后所有视频都黑） | 根因是 libVLC 的 `AWindow.setSurface` 在 surface 尚未 `isValid()` 时**静默丢弃**新 surface；改为 `withReadySurface` 等 surface 真正就绪再开媒体，并统一走 `startVideoOutput` + `ensureVideoOut`（900ms 内无出帧则重绑重开一次） |
| 2 | 音频播放时按返回，音频被关掉 | `leavePlayer()` 对「音频且正在播」只退出播放页、不 stop；通知栏保留，点通知可回播放页；后台曲末自动下一首 |
| 3 | 开镜像再关，视频卡死/黑屏，下一个视频也黑 | 镜像切换时用 `key(mirror)` **重建 VLCVideoLayout**（不能在同一 layout 上重挂 SurfaceView/TextureView），引擎在 `attach()` 里按新渲染器重绑并保留进度重开 |
| 4 | 2 秒开屏 UI | `assets/splash.html`（用户原件）+ `ui/SplashScreen.kt`：WebView 全屏、**无点击跳过**、`onPageFinished` 后精确 2s 进 App |
| 5 | 追加：排除其它黑屏/卡顿路径 | 10 条播放链路逐项实测，统一用同一套出画保障机制 |

## v3.4 改动（体积/发热，仍然有效）


**体积**

- `abiFilters` 默认仅 `arm64-v8a`（`-PincludeX86` / `-PincludeV7a` 单独出测试包 / 32 位包）。
- `isMinifyEnabled=true` + `isShrinkResources=true`，dex 40 MB → 4.58 MB。
- `resourceConfigurations = ["zh","en"]`、剔除 META-INF 冗余、删除未使用的 `coil-compose`。
- `-PcompressNative=true` 可出 23.5 MB 极简包（`.so` DEFLATE，安装时解压）。

**发热 / 卡顿**

- `VlcEngine`：`TimeChanged` 不再写 State（消除 4Hz 整页重组）；省电线程数改为半核；
  软解 + 省电加 `:avcodec-fast`。
- `MainActivity`：通知栏封面每条目只解码一次（IO/512px/缓存），刷新 2s/4s。
- `MediaRepository`：缩略图 LruCache + `getScaledFrameAtTime` 小图；专辑图按尺寸采样。
- `SettingsStore`：封面路径内存缓存 + 720px 采样。
- `Effects`：`rememberLoopClock` 单 State 低帧率时钟（12–20fps，绘制阶段读取，后台停摆）。
- `GlassSurface`：噪点改 64×64 `BitmapShader`，上千次 drawRect → 1 次。
- `PlayerScreen`：进度轮询分级（拖动 250 / 隐藏 1200 / 省电 500）。

实测（同机）：APK 142.74 → **47.99 MB（−66.4%）**；首页待机进程 CPU 89% → **20–28%**；
首页 RenderThread 80.7% → **12–25%**；播放 4K 两版等价（软解主导）。
回归：**19 PASS / 0 FAIL / 0 已知缺陷**，FATAL/ANR/vout 失败/字幕 Surface 失败全 0；
极简包的「解压→加载→解码」链路已用等价 x86+压缩包 root 级实测闭环。

## 重新编译

环境要求：**JDK 17 + Android SDK 34**（AGP 8.5.2 / Kotlin 1.9.24 / Compose BOM 2024.09.02，版本钉死别升）。
ZIP **已带 Gradle wrapper 8.9**，无需本机装 Gradle。

```bat
:: 1. 复制 SDK 模板并改成你本机的 SDK 路径（ZIP 不含 local.properties）
copy local.properties.example Android\LumenPlayer\local.properties

:: 2. 构建
cd Android\LumenPlayer
gradlew.bat assembleRelease                        :: ① 真机交付包（仅 arm64，48.0 MB）
gradlew.bat assembleRelease -PcompressNative=true  :: ② 极简包（23.5 MB）
gradlew.bat assembleRelease -PincludeX86=true      :: ③ 模拟器测试包（arm64 + x86_64）
```

产物：`app/build/outputs/apk/release/app-release.apk`（v3.29 起 build.gradle.kts 已配置工程内 keystore 自动签名）。若需手动重签，参考：

```bat
zipalign -f -p 4 app-release-unsigned.apk aligned.apk
apksigner sign --ks %USERPROFILE%\.android\debug.keystore --ks-pass pass:android ^
  --ks-key-alias androiddebugkey --key-pass pass:android --out DuPlayer-v3.4.apk aligned.apk
```

**签名必须沿用同一个 keystore**，否则无法覆盖安装旧版。
`验证脚本/*.py` 内的 ADB / SDK 绝对路径是原作者本机路径，换机器须改（或设 `DU_ADB` / `DU_ROOT`）。
用 Android Studio 打开 `Android/LumenPlayer/` 也可直接编译。

> 注：`gradle.properties` 中的 `android.overridePathCheck=true` 仅用于放行「源码」等非 ASCII 目录名，
> 不改变产物形态。

## 网页版

`Web/LUMEN-Player.html` 需用本地 HTTP 服务打开（ffmpeg.wasm Worker 不能走 file://）：

```bat
双击 Web\启动播放器.bat
```

## 说明

- 本包只含源码、文档、HTML 素材、验证脚本与关键截图，**不含** APK、`build/` 中间产物、
  `.gradle/` 缓存、模拟器镜像、测试用大体积音视频或全部截图。
- 本轮改动逐行见 `文档/优化改动-v3.4.diff`（相对 v3.3 基线，可直接 `git apply -p1`）。
- 极简包（压缩 .so）的加载闭环证据见 `文档/极简包验证-压缩so.txt`。
- APK 为 debug 证书签名的 release 构建，直接安装即可；上架商店需另做正式签名。
- 液态玻璃的已知限制、4K 软解限制见 `优化说明-v3.4.md` 第 5 节。
