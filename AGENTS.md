# AGENTS.md — DuPlayer 项目交接指南（给接手的 AI Agent / 其他工作台）

## 0. 先读这里，按顺序

1. **`文档/安卓APP安装说明.md`** — 完整迭代史 v3.0 → v3.3，记录了每个 bug 的真实根因和「试过但无效」的方案。**不要跳过**；本项目多个坑靠直觉一定会再踩一次。
2. **`README-源码说明.md`** — 目录结构、编译命令、本轮改动。
3. 本文件剩余部分（禁区 + 已知限制 + 验证方式）。

## 1. 项目事实（先建立正确心智模型）

- Android 播放器（本地 + 在线解析）：Jetpack Compose + **LibVLC 3.6** + **Media3 1.4.1**（DASH/分离音轨）。
- 在线解析使用 youtubedl-android 0.18.1（Python + QuickJS）执行内置 `res/raw/ytdlp` 与 `yt_dlp_ejs`。
- 两个模块：`app`（`com.duplayer.app`）与 `usb-exclusive-audio`，minSdk 31 / targetSdk 34 / compileSdk 34。
- UI 集中在少数大文件：`ui/PlayerScreen.kt`（约 1000 行）、`MainActivity.kt`、
  `ui/SettingsScreen.kt`、`ui/HomeScreen.kt`。没有细分的小组件文件。
- 依赖版本**钉死且不能随意升**：Compose BOM 2024.09.02 / Kotlin 1.9.24 / AGP 8.5.2。
- 两份 HTML 素材（`assets/disclaimer.html`、`assets/valentine.html`）是用户提供的原件，
  不要擅自改写文案。

## 2. 环境准备（接手第一件事）

- ZIP 内 `Android/LumenPlayer/local.properties` 是**原作者本机路径**，必须删除或改成你的
  SDK 路径，否则 Gradle 直接解析失败。可参考 `local.properties.example`。
- ZIP 内**没有 `gradlew` / `gradlew.bat` / `gradle-wrapper.jar`**，只有
  `gradle/wrapper/gradle-wrapper.properties`。请用本机 **Gradle 8.9 + JDK 17**，
  或直接用 Android Studio 打开 `Android/LumenPlayer/`。
- 构建：
  - 开发版：`gradle assembleDebug`
  - 交付版：`gradle assembleRelease` → `python 验证脚本/optimize_apk.py` → 产物改名 `DuPlayer-Android.apk`
- `optimize_apk.py` 内的 SDK / JDK / keystore 路径是硬编码的，换机器要改。
  **签名必须用同一个 debug keystore**（SHA-256 `b12ef453…80a1`），否则用户无法覆盖安装。
- 所有 `验证脚本/*.py` 里的 ADB 路径来自 `uitest.py`，已支持环境变量覆盖：
  `DU_ADB=...`、`DU_ROOT=...`（Windows 用 `set`，macOS/Linux 用 `export`）。
  不设置时才回落到原作者本机路径。部分脚本内的 JDK/keystore 绝对路径仍需按机器修改。

## 3. 绝对禁区（改错就回退，这些都是实测结论）

- **镜像**：不要用 Compose `graphicsLayer { scaleX = -1 }`，也不要用
  `SurfaceView.scaleX`（对 VLC 独立 Surface 无效）；不要用 `:video-filter=transform`
  （Android vout 会绕过滤镜，连强制软解都无效）。现方案：镜像态切 **TextureView** +
  `View.scaleX=-1`，正常态用高性能 SurfaceView。
- **液态玻璃**：不要 import 任何 `*.material3.*` 整包替换型玻璃库；不要用
  `Modifier.blur()` 冒充毛玻璃；不要引入 `io.github.kyant0:backdrop:2.0.1`
  （实际坐标是 `backdrop-android`，要求 Compose 1.12 / Kotlin 2.4，与本项目冲突）。
  高光角度冻结中点，禁止 `InfiniteTransition` / `SensorManager` / 陀螺仪。
- **字幕**：不要在播放中调用 native `player.addSlave`；字幕 Surface 由
  `attachViews(layout, dm, subtitles = true, textureView = ...)` 创建。
  字幕与回前台恢复共用一个防抖调度。
- **后台 / PiP**：退后台必须 `:no-video` 重开同一媒体，否则 VLC 每帧重试创建 vout
  （日志洪泛 + 黑屏 + 发热）；PiP 期间禁止任何纯音频挂起。
- **音频续播**：MediaStore 的 `duration` 对 MP3 / VBR / 拼接文件常误报成几秒甚至 0，
  **不要用 `item.duration` 判定「已播到片尾」**。保存时用 VLC 实际长度判定。
- **全屏**：仅 `InsetsController.hide()` 在 edge-to-edge 下无效，必须同时加
  `FLAG_FULLSCREEN` + 切 `SENSOR_LANDSCAPE`。

## 4. 已知限制（不要当成 bug 去「修」）

- 液态玻璃是**材质层 GPU 模糊**，不是逐像素实时背景采样折射。
  Compose 1.7 缺 `GraphicsLayer.record/drawLayer`，真 backdrop 需单独立项升级工具链。
- 镜像态走 TextureView，超高码率片的解码性能略低于默认 SurfaceView。
- 有 JUnit 单元测试（`app/src/test`）；无 Roborazzi / Macrobenchmark，界面与播放仍需手工回归。
- 交付 APK 是 release 变体：`debuggable=false`，因此 `adb shell run-as` 读不到私有目录。
- 从 shell 用 `am broadcast` 模拟通知按钮会被系统拒绝
  （`RECEIVER_NOT_EXPORTED` → `Exported Denial`），真实用户点击通知按钮是正常的。

## 5. 修改后如何验证（必做）

用 `验证脚本/uitest.py` 提供的 ADB 封装 + 各 `verify_*.py`（需改路径）。关键回归项：

- **字幕 SAF 往返**：导入后 `video output creation failed` 必须 = 0，且字幕真的显示
- **画中画**：Home 进小窗持续 10 秒仍是真实画面
- **音频续播**：MP3 返回再打开从上次位置继续（不是从头）
- **全屏 / 镜像 / 通知栏切歌**：点击真实生效
- **稳定性日志断言**：`video output creation failed` = 0、
  `can't get Subtitles Surface` = 0、`FATAL EXCEPTION` = 0、`ANR` = 0

## 6. 常见任务入口

| 任务 | 先看哪里 |
|---|---|
| 加设置项 | `ui/SettingsScreen.kt` + `data/SettingsStore.kt` |
| 修播放 bug | `player/VlcEngine.kt` 的 `play()/reopen()` 与事件监听；生命周期在 `MainActivity.kt` 的 `onPause/onStop/onStart/onPictureInPictureModeChanged` |
| 修 UI 显示 | `ui/PlayerScreen.kt`、`ui/HomeScreen.kt`、`ui/Components.kt` |
| 提性能 | 构建层看 `optimize_apk.py` 与 `app/build.gradle.kts`；运行期看 `VlcEngine.build()` 的 LibVLC 参数 |
| 加新语言 | `ui/Strings.kt` |
| 换皮肤 | `ui/Theme.kt` 的 `SKINS` 列表 |

## 7. 协作约定

- 一次只改一个关注点；每改一处就跑一次 OFF 模式（玻璃默认关闭）截图对比，确认零漂移。
- 不要「顺手优化」没提到的正常功能；这个项目经过多轮回归，未触碰的代码是已验证稳定的。
- 打包前必须完整跑一遍回归，确认无崩溃 / 黑屏 / 功能缺失，再复制 APK 与源码 ZIP。

---

## 8. v3.4 性能与体积基线（2026-11-23）

> 完整说明见根目录 `优化说明-v3.4.md`；逐行改动见 `文档/优化改动-v3.4.diff`。

### 8.1 体积（release，同 debug 证书）

| 变体 | 构建命令 | 体积 |
|---|---|---:|
| arm64 交付 | `gradlew assembleRelease` | **48.0 MB** |
| arm64 极简（压缩 so） | `gradlew assembleRelease -PcompressNative=true` | **23.5 MB** |
| 模拟器测试（+x86_64） | `gradlew assembleRelease -PincludeX86=true` | ≈100 MB |
| 32 位兼容（+v7a） | `gradlew assembleRelease -PincludeV7a=true` | ≈86 MB |

- `libvlc-all` 的 arm64 原生库固定 42.2 MB，这已是该依赖的地板；想再小只能裁剪 VLC 插件或压 so。
- dex 4.58 MB 是 R8 之后的结果；关掉 `isMinifyEnabled` 会立刻回到 ≈40 MB。

### 8.2 不许回退的 8 条（违反任一条，发热/体积立刻回归）

1. `VlcEngine` 的 `MediaPlayer.Event.TimeChanged` 必须保持 `-> Unit`。
   State 写 time 会让 `PlayerScreen` 顶层 `collectAsState()` 每 250ms 重组整页（玻璃/Slider/AnimatedVisibility）。
   进度由 `PlayerScreen` 轮询 + 通知栏直读 `player.time`，`State.time` 无消费方。
2. `--avcodec-threads` 在 `powerSave` 下必须是 `(cores / 2).coerceIn(2, 4)`；`0` 表示交给 libVLC 自适应。
3. `MainActivity` 通知栏封面：**每个条目只解码一次** + IO 线程 + ≤512px + 缓存；
   绝不允许在 `while(true)` 里每秒调 `getThumbnail` / `getAlbumArt`。刷新 2s（播放）/4s（暂停）。
4. `MediaRepository.getThumbnail` 必须走 `LruCache`；抽帧必须优先 `getScaledFrameAtTime(w,h)`。
5. `getAlbumArt` / `SettingsStore.getCover` 必须按目标尺寸采样解码（`inJustDecodeBounds` + `inSampleSize`）。
6. 动效统一用 `rememberLoopClock`；**只允许在 `Canvas` / `graphicsLayer` 的 lambda 里读 `clock.value`**。
   在 composable 体里读成 `Float` = 组合阶段读取 = 重组；一个组件开多份时钟 = 多次全屏重绘。
7. `GlassSurface.drawGrain` 必须是 64×64 `BitmapShader(REPEAT)` 一次绘制，禁止恢复逐点 `drawRect` 双重循环。
8. R8 必须保持 `-dontobfuscate` + `-keep class org.videolan.**`；不要图省事关掉 minify。

### 8.3 性能实测基线（Android 13 x86_64 模拟器，SwiftShader 软 GPU）

| 场景 | v3.3 | v3.4 |
|---|---:|---:|
| 首页待机 10s 进程 CPU | 89.0% | 20–28% |
| 首页 RenderThread | 80.7% | 12–25% |
| 播放 1080p 进程 CPU | 20.0% | 16.5% |
| 播放 4K 进程 CPU | 111% | 114%（软解主导，代码无解） |

> 模拟器是软 GPU，全屏渐变单帧约 20ms，绝对值不可移植到真机；只用于同机新旧对比。

### 8.4 已知限制（不是 bug，不要「顺手修」）

- 4K HEVC / AV1 软解满载：由手机 MediaCodec 能力决定，代码层无解。
- 首启免责声明页 WebView 的 CSS 动画实测 100% CPU：`assets/disclaimer.html` 是用户原件（sha256 `7012125d…`，
  与 v3.3 基线逐字节一致），该开销 v3.0 同样存在、**非本次回归**，只在首启出现一次。
- 播放页「更多」面板 × 与顶栏锁定按钮热区重叠（v3.3 既有），偶发点 × 误入锁定态。
- 4K MP4 / AVI 无缩略图、AVI 时长 `--:--`：`MediaMetadataRetriever` 取帧失败的既有回退。
- `gradle.properties` 里的 `android.overridePathCheck=true` 是为了放行「源码」等非 ASCII 目录名，不改变产物。

### 8.5 本轮验证

- 19 PASS / 0 FAIL / 0 已知缺陷（极简包已在等价 x86+压缩包上完成 9 项独立复核并闭环）。
- 稳定性断言全 0：`FATAL EXCEPTION`、`ANR`、`video output creation failed`、`can't get Subtitles Surface`。
- 极简包（压缩 so）闭环证据：`extractNativeLibs=true` + 10 个 so 全 DEFLATED，root 实测安装后
  `/data/app/…/lib/x86_64/` 解压落地且 `libvlc.so` 尺寸一致，播放有真实画面、错误计数全 0，
  见 `文档/极简包验证-压缩so.txt`。

---

## 9. v3.5 播放链路基线（2026-11-24）

> 本轮只修 3 个 Bug + 加 2 秒开屏，没有改任何页面布局/文案/设置。详见 `文档/v3.5-修复说明.md`。

### 9.1 不许回退的 5 条（违反任一条，黑屏/卡死会复发）

1. **视频必须等 surface 真正就绪再开媒体**。
   libVLC 的 `AWindow.setSurface` 在 `Surface.isValid()==false` 时会**静默丢弃**新 surface：
   日志无 `video output creation failed`、`Event.Vout` 照样触发、进度照走，但画面全黑。
   现方案：`withReadySurface()` 轮询 `surfaceReady()`（isValid + 宽高>0）后再 `openMedia + play`。
   不要改回「attach 后立刻 play」。
2. **所有视频播放入口统一走 `startVideoOutput()`**（内部：等 surface → 开媒体 → `ensureVideoOut()` 校验）。
   不要新增第二条直接 `player.play()` 的旁路，否则时序又散。
3. **`ensureVideoOut()` 是唯一自愈点**：900ms 内 `disp/dec` 无增长 → `repairVideoOutput()` 一次
   （stop → 重绑 surface → 保留进度重开），同一 `playSeq` 最多一次，禁止改成循环重试。
4. **镜像切换必须换新的 `VLCVideoLayout`**（`PlayerScreen.VideoSurface` 的 `key(mirror)`）。
   SurfaceView 与 TextureView 是两种渲染器，在同一个 layout 上重挂会让 vout 停在旧 surface。
5. **音频返回不打断播放**：`leavePlayer()` 对「音频且正在播」只切页面不 stop；
   通知栏循环条件必须是 `screen=="player" || (cur!=null && !cur.isVideo)`；
   点通知正文通过 `MediaNotification.EXTRA_OPEN_PLAYER` 回播放页。

### 9.2 开屏（新）

- `assets/splash.html` 是用户提供的原件，**不要改内容**；要换开屏直接替换文件。
- `ui/SplashScreen.kt`：全屏 WebView、无点击跳过、透明层吞触摸、`onPageFinished` 后 2000ms 进 App，
  另有 +3s 兜底。运行时隐藏 HTML 里的 `.player-shell` 占位主界面（不改文件）。
- `MainActivity` 用 `splashDone`（`rememberSaveable`）门控，开屏结束后才进入原有状态机。
- 验证开屏必须用 **host GPU** 模拟器；`-gpu swiftshader_indirect` 软件渲染画不出 CSS 滤镜，会全黑误判。

### 9.3 排查工具

- `VlcEngine.diag()` 里的 `DUVOUT` 日志默认已移除（release 不能留高频日志）。
  复现黑屏时临时打开，可打印：layout 尺寸、SurfaceView 尺寸/`isValid`、`vlcVout.areViewsAttached()`、
  `disp/dec/lost`（VLC 视频统计）、`playSeq`。
- 判断「真出画面」不要只看 `playing=true`：要看 `disp` 递增，或隔 3 秒两张截图 hash 不同。

### 9.4 本轮已知限制（未改）

- 4K HEVC / AV1 软解仍然 ≈1.1 核（v3.4 已记录，代码层无解）。
- AVI / 4K 无缩略图、AVI 时长 `--:--`：`MediaMetadataRetriever` 取帧失败的既有回退。
- 首启免责声明页仍是用户 HTML 的 CSS 动画（一次性页面）。

---

## 10. v3.6 自愈机制与 NEO 界面基线（2026-11-25）

> 完整说明见 `文档/v3.6-改动说明.md`。本轮只修「小窗黑屏」三类问题 + 新增「切换 App UI」，
> 经典三屏（HomeScreen / SettingsScreen / PlayerScreen）与开屏 HTML **未改动**。

### 10.1 不许回退的 6 条（违反任一条，小窗黑屏会复发）

1. **Surface 生命周期必须由 `hookSurface()` 旁听**。
   在 `bindViews()` 里给真正的 SurfaceView 追加 `SurfaceHolder.Callback`（与 libVLC 自己的并存）。
   禁止 remove libVLC 的 callback；禁止把我们的监听挂到 TextureView 的 `surfaceTextureListener`
   （那个 setter 是覆盖式的，会把 VLC 的监听顶掉，镜像态直接黑）。
2. **自愈必须走三层阶梯**：`settleSurface`（updateVideoSurfaces + 帧数核对）
   → `softRepair()`（重绑 + 保留进度重开）→ `heavyRepair()`（重建 libVLC）。
   不要改回「一次性重建、失败即永久放弃」。
3. **`repairBudget` 单次播放最多 3 次**（`REPAIR_MAX`），`doPlay()` 里归零。
   去掉上限 = 坏文件无限重建 = 烫手 + 掉电。
4. **看门狗只在 `playing && decodedVideo > 0 && displayedPictures 停滞` 时介入**。
   起播阶段（decoded<=0）禁止判定黑屏，否则慢文件会被反复重开。
5. **PiP 进出必须 reassert**：进入 420ms、退出 260ms（等窗口尺寸稳定）。
   不要合并回「180ms 一次空跑」——旧 `reassertVideo()` 在 attached 时是空函数，等于没修。
6. **`surfaceDestroyed` 会 `cancelSurfaceWait()`**，所以 `settleSurface` 里必须保留
   「`currentMedia == null` 且状态仍是 opening/playing → 补一次 reopen」这条补偿，
   且必须带状态判断（否则已 stop 的条目会被重新拉起，主页会突然出声）。

### 10.2 NEO 界面（ui/neo/）约定

- `PlayerSettings.uiStyle`：0 经典（默认）/ 1 NEO。**经典界面的代码一行都不能删**，
  它同时是「切换回去」的落点，也是所有新逻辑的回归基线。
- 切换入口只放在**设置页**。播放页里切换会让 `VLCVideoLayout` 在播放中被销毁重建，
  虽然引擎能恢复，但没有必要制造这个风险。
- NEO 的颜色**只用 `NeoTheme.kt` 里的常量**（NeoAcid / NeoSignal / NeoInk…）。
  不要用经典皮肤的全局 `Cyan/Violet/Pink`——那些变量随皮肤切换而变，会让 NEO 失去统一性。
- 动效只允许 `rememberLoopClock` + 在 `Canvas` / `graphicsLayer` 的 lambda 里读值。
  新增一份时钟 = 新增一次全屏重绘，这是 v3.4 花大力气才消掉的发热源。
- 不引入任何新依赖（字体 / 动画库 / 图标库 / 玻璃库）。等宽字用系统 `FontFamily.Monospace`。
- NEO 四屏（NeoHome / NeoSettings / NeoPlayer / NeoAudioStage）与经典屏共用
  `PlayerViewModel`、`SettingsStore`、`VlcEngine`、`MediaThumbnail`，**不要复制业务逻辑**。

### 10.3 打包

`验证脚本/package_v36.py`：release 未签名产物 → 容器级重打包（dex DEFLATE / so+arsc STORED）
→ zipalign -p 4 → 同一 debug keystore 签名 → 逐条目内容一致性校验。

### 10.4 冷门编码自动软解（v3.6 追加，`player/CodecProbe.kt`）

1. **只在 `openMedia()` 里做一次判定**，结果按 `uri` 缓存（≤256 条）。不要在播放中反复探测，
   也不要在 UI 组合里调 `CodecProbe`（会有主线程 IO）。
2. **视频只按视频轨判定**：`:avcodec-hw=none` 会同时关掉视频硬解，
   「H.264 + Opus 的 mkv」不能因为音轨被拖回软解。
3. **混合容器不参与扩展名推断**（`.mkv` / `.avi` / `.mp4` 一律只看 mime）；
   只有 webm/ogv/wmv/rmvb/flv/ogg/ape 这类「装的基本都是冷门编码」的扩展名才兜底。
4. 命中后必须同时做两件事：`setHWDecoderEnabled(false)` + `:avcodec-hw=none`，
   并把 `softwareRetry = true`（否则后续自愈重开会弹回硬解，白切一次）。
5. `PlayerSettings.autoSoftDecode` 默认 true，**刻意不做 UI 开关**：这是自动兜底，
   不是让用户理解的选项。要关只能改默认值。
6. 运行时兜底不要删：`armSeekGuard`（seek 后位置不动 → 软解重开，单次播放一次）
   与 `softRepair` 第二次失败降级软解，是探测不到时的唯一退路。

### 10.5 开屏（v3.6 追加，`ui/SplashScreen.kt` + `assets/splash*.html`）

1. **4 张都用同一套计时**：`SPLASH_ASSETS` 里加文件即可，不要在 HTML 里写自己的跳转逻辑。
2. 计时锚点是**组合开始**，不是 WebView 首帧：`1680ms → onPrepare → 320ms → onFinish`。
   任何「等页面加载完再计时」的改动都会让低端机/冷启动卡在开屏超过 2 秒（用户明确禁止）。
3. HTML 只允许纯 CSS + 内联 SVG，**禁止外链字体/图片/CDN**；
   WebView 已开 `blockNetworkLoads = true`，任何外链都会静默失败。
4. 大面积 `filter: blur` 与 `mix-blend-mode` 在 WebView 硬件合成下会在屏幕边缘漏灰块，
   新模板别再用；旧页面靠运行时注入的两行样式压住，不要删那段注入。
5. 动画只用 `transform` / `opacity` / `stroke-dashoffset`，总时长 ≤1.9s（留 100ms 余量给切换帧）。

### 10.6 第三套界面：虚幻流体（v3.7，`ui/fluid/`）

1. **三套界面平级**：`PlayerSettings.uiStyle` 0 / 1 / 2，`MainActivity` 里是
   `if (fluid) … else if (neo) … else 经典`。新增第四套时照这个顺序加，**不要动前两套的分支**。
2. 流体层的三条硬约束（性能来源，违反就烫手）：
   - 全屏背景只允许 `FluidBackdrop` 里那 3 个径向渐变，靠**一份 12fps 时钟**驱动；
   - 立体反馈只用 `Modifier.fluidTilt`（graphicsLayer 的 rotation/scale，不带阴影、不带模糊）；
   - 自转元素只允许 `FluidDial` 的扫掠弧与刻度，周期 9s，不新增时钟。
3. 播放逻辑**一个字都不许复制**：改播放行为只改 `VlcEngine`，三套界面同时受益。
4. `FluidPanels` 的七个面板与经典 / NEO 的能力要一直对齐；加新能力时三套一起加。
5. 首页卡片的长按菜单走 `combinedClickable(onClick, onLongClick)`（本模块已 `@OptIn`），
   不要再写 `detectTapGestures` + 计时器那种土办法。


### 10.7 v3.8：历史 / MediaInfo / 解码策略

1. **历史只有一份实现**：写入点全部在 `MainActivity`（进入 / 6s 心跳 / 离开 / 片尾），
   不要在三个 UI 里各写一遍。清空要同时清 `SettingsStore.clearAllPositions()` 与 `PlayHistory.clear()`。
2. **MediaInfo 的 fd 不能二次 close**：`detachFd()` 之后 fd 归 MediaInfoLib，它自己会关；
   再关会触发 `fdsan: double-close` 直接 SIGABRT。只有「库不可用、fd 未交出」时才 close。
3. MediaInfo 的 AAR 是 Kotlin 2.1 编译的，本工程 1.9.24 一律用**反射**调用，不要直接 import
   `net.mediaarea.mediainfo.lib.*`，否则编译器会报 metadata 版本不兼容。
4. **解码策略**：视频默认硬解，只有 >30Mbps / >60fps / ≥4GB 才预选软解；音频冷门编码保持软解。
   改阈值只改 `CodecProbe` 顶部常量，不要在别处判断码率。
5. 音频 seek：`reopen()` 对音频必须设置 `pendingSeekMs`，否则 OGG/Opus 重开会回到 0。


### 10.8 v3.9：浮层返回键 / 比例 / 体积

1. **所有全屏浮层必须自带返回键处理**，统一在 MainActivity 根布局用 `BackHandler` 拦截；
   没有拦截就等于「按返回 = finish()」，播放中会直接闪退。
2. **比例只在 vout 存在时生效**：改比例、PiP 进出、音频↔视频切换后都要在 `Event.Vout` 后复贴，
   现在由 `schedulePostVoutSync()` 统一处理，不要各页面自己调 `setVideoScale`。
3. **交付默认 release + `-PcompressNative=true`**（24 MB 量级）；debug 包只用于联调，
   它的 dex 未裁剪，体积是 release 的 3~4 倍，不能拿去分发。
4. 重打包脚本必须**保留源包的压缩方式**：`package_v37.py` 早期版本强制 `.so` STORED，
   会把压缩后的 26MB 顶回 53MB，已在 `package_v39.py` 修正。

### 10.9 v3.11：比例 / 黑屏 / 镜像

1. **`setScale(0f)` 才是自适应**，`1f` 是「100% 原始像素」。任何地方想「恢复默认缩放」都写 0f，
   这是「比例点了没反应」的根因（libVLC 自己的 changeMediaPlayerLayout 也用 0f）。
2. **`setVideoScale()` 只算子 View 尺寸，不管 DAR**。切换比例后必须显式 `setAspectRatio(该模式的 DAR)`
   覆盖 libVLC 里开局时写死的旧值，否则画面按旧比例拉伸。
3. **`:no-video` 打开的媒体无法用 setVideoTrack 救活**。凡是这种媒体（`mediaOpenedNoVideo`），
   任何「恢复画面」的逻辑都必须走 reopen，不能以 `decodedPictures() > 0` 作为前置条件。
4. **三套 UI 的 `VLCVideoLayout` 都必须套 `key(mirror)`**，少一个那套 UI 的镜像就失效。
5. 设置页「关于」图标用 `R.drawable.ic_brand`，尺寸 46dp（改尺寸会破坏原有版式）。

### 10.10 v3.12：续播位置

1. **任何「恢复」都不能直接拿 `player.time` 当进度**：重开瞬间它是 0，写进 `currentStartMs`
   就是从 0 重播。统一走 `resumePosition()`（当前值 → `lastKnownPosMs` → `currentStartMs`）。
2. **延迟恢复要带播放代次（`playSeq`）**：`scheduleRestore` 执行前比对调度时的代次，
   被更新的 reopen 接管就放弃，避免两次 reopen 互相覆盖。
3. **视频续播要校验**：部分容器不认 `:start-time`，`verifyStartMs` 在 `onPlayingReady()`
   里核对一次，只在明显偏早时补 seek。

### 10.11 v3.13：三种解码内核

1. **不要用「文件大小 / 码率」判软解**。200Mb/s 的 4K60 被推去软解 = 必卡死；
   只用 MediaCodecList 查分辨率/帧率/编码能力，码率上限是框架的保守值，不能当门槛。
2. **Turbo 内核（`player/turbo/TurboCore.kt`）完全绕开 libVLC**：
   两条 extractor、视频 `releaseOutputBuffer(idx, ptsNs)` 直出 + 迟到丢帧、
   音频 AudioTrack 当主时钟。改它之前先读类注释。
3. **Turbo 失败必须换 layout**：`kernelGen` +1 让 Compose 重建 `VLCVideoLayout`，
   再走 `doPlay`。在旧 layout 上混挂两种渲染器 = vout 创建失败（黑屏）。
4. **`bindViews` 里绝不能 `removeAllViews()`**：VLCVideoLayout 的子 View 归 libVLC 管，
   摘掉它会导致 vout 创建失败。
5. Turbo v1 不支持字幕/多音轨/EQ，音频文件仍走 libVLC（`wantTurbo` 里已挡）。

### 10.12 v3.14：解码选择入口 + Turbo 时序

1. **解码选择只有一个数据源**：`PlayerSettings.decodeMode`（0/1/2）。设置页与播放页顶栏共用
   `ui/DecoderPicker.kt` 的 `DecoderPickerDialog`，别在别处再写一套三选一。
2. **Turbo 必须有解码背压**：`lastQueuedPtsUs - master <= 400ms` 才继续喂视频输入。
   v3.15 起背压**只拦输入**，输出 drain 每轮必须执行；旧实现在背压分支直接 return，
   会形成「等时钟 → 不写音频/不取输出 → 时钟更不走」的自锁，是黑屏卡死的首要根因。
3. **播完判定要看最后一帧是否上屏**：`masterUs >= lastPtsUs - 100ms`，否则会提前 onEnded。
4. **音频主时钟要看门狗**：`playbackHeadPosition` 600ms 不动 → 切系统时钟；
   否则无声卡设备上进度条永远停在 0。

### 10.13 v3.15：Turbo 直出完整恢复（本轮唯一代码范围）

1. **drain 无条件执行**：`step()` 每轮都取视频/音频输出，背压只限制 `feedVideo()`。
   不要再把「领先 400ms」做成提前 return。
2. **输入零拷贝**：视频/音频样本直接 `readSampleData(codecInputBuffer, 0)`；
   删除 12MB 固定暂存与 `size=0/pts=0` 伪样本。样本大于 codec 输入缓冲时明确返回失败降级，
   绝不丢关键帧后继续硬解。
3. **音频只有一个未写完输出**：写不完就持有该 `MediaCodec` 输出索引，写完后才释放；
   禁止把旧 `ByteArray` 与新数据不断合并（旧实现会无限增长至 OOM）。
   `drainAudio` 在 pending 存在时停止继续出队，形成背压。
4. **时钟统一进 `clockLock`**：系统单调时钟为底，音频头可用时用实际播放头校准；
   头从未启动/停摆超过 600ms 就永久切系统时钟。pause/resume/setSpeed 都先锚定当前位置。
   `pendingSeekUs` 让 UI 拖动后立即显示目标值；不能再用 `lastKnownPosMs` 替换合法的 0。
5. **seek 基线必须读 flush 后的真实头**：`pause → flush → 读 playbackHeadPosition → 重建
   audioBaseHead/audioBaseMediaUs`。不要假设 `flush()` 一定把播放头归零。
   暂停中 seek 只解一帧预览，不自动出声。
6. **Surface 销毁只停视频 codec**：`setSurface(null)` 或 Surface 无效时 stop/release 视频解码器，
   绝不在 null Surface 上 configure。新 Surface 到了按当前进度 seek 后重建。
7. **异常/释放不跨线程打架**：worker 捕获全部 codec 异常并只回调一次 `onError`；
   `release()` 只 join，超时后由 worker 的 `finally` 释放，避免 use-after-release。
8. **Turbo UI 状态同步**：`togglePlay()` 必须更新 `_state.playing`；`onEnded()` 回主线程；
   `seekBy()` 在 Turbo 下以 `getTime()` 为基准，不能再用恒为 0 的 `player.time`。
9. 本轮实测（Android 13 x86_64 模拟器，debug 与完整 release 均跑过）：普通 1080p、带 AAC 音轨的 H.264、
   3840×2160 H.264 均能连续出画；1080p 拖动至 0:13/0:28、暂停在 0:16 保持不动；
   4K 拖动 0:03→0:16、连续 5 次拖动至 0:24/0:28。Turbo 日志 `rendered` 持续增长、
   `dropped=0`，所有 v3.15 日志 FATAL/ANR/OOM/TooManyCodecs 均为 0；release PSS 约 136MB。
   用户提供的 207Mb/s、4K60、5.26GiB 原片不在本机，仍需真机复测该项。
10. 交付按用户要求只出**完整 release**（`assembleRelease`，不传 `-PcompressNative=true`），
    不再生成压缩 so 的迷你包。

### 10.14 v3.16：分片 MP4 拖动 + 完整文件访问（本轮唯一代码范围）

1. **分片 MP4 的 seek 必须自己建索引**：`mvhd.duration=0`、无 `stsz`、无 `sidx` 的文件，
   `MediaExtractor.seekTo()` 是空操作（实测 7–16ms 返回，帧时间仍是 0）。
   新增 `FragmentedMp4.kt`：只读 moof 头建 `tfdt → 文件偏移` 表并算真实时长（459 片 / 44–55ms），
   seek 时用「初始化段 + 目标 moof 起的尾部」虚拟 `MediaDataSource` 把定位压到当前 GOP。
2. **必须平移 `tfhd.base_data_offset`**：分片文件里该字段是原文件绝对偏移，截断后若不改，
   解封装器算出的样本地址越界，`readSampleData` 直接返回 -1（黑屏）。读取落在 moof 内的字节时
   统一加 `initBytes.size - startOffset`，按需读入 + 最近 8 个缓存。
3. **截断后时间轴从 0 重算**：`MediaExtractor` 在窗口内从 0 计时，播放层用 `fragmentBaseUs`
   （窗口首片 tfdt 时间）加回绝对时间；`seekTargetUs` 丢帧、主时钟、结束判断都依赖它。
4. **分片链路任何异常都必须可降级**：建窗口/选轨/首样本失败 → `fragmentIndex = null` →
   退回普通 fd 数据源；`selectTrack` 的 `IllegalArgumentException`（"track N is empty"）必须吞掉。
5. **解码器按 format 能力选**：用 `MediaCodecList.findDecoderForFormat()`，不要用
   `createDecoderByType()` 盲选（它不看 profile/level/分辨率，4K Main10 会选中不支持的解码器）。
   平台声明不支持时立刻交回 libVLC，不要 configure 失败后再黑屏几秒。
6. **高码率输入缓冲**：`KEY_MAX_INPUT_SIZE` 取 max(探测最大样本, 4MB)，上限 24MB；
   4K 关键帧常 1–3MB，默认 ~1MB 输入缓冲塞不下。
7. **完整访问权限**：`MANAGE_EXTERNAL_STORAGE` 只在设置里主动开启时申请（默认关闭），
   三套设置页同一文案「可访问部分文件和完整访问权限」；授权后 `scanFullStorage()` 只补
   MediaStore 没有的条目（canonical path + `name|size` 去重），跳过 Android/data、obb、回收站。
8. **不许动的地方**：MediaStore 原有扫描顺序与过滤、三套 UI 其它设置项、libVLC 播放链路、
   字幕/音轨/EQ、历史记录、MediaInfo 全部保持原样。
9. 本轮实测（Android 14 x86_64 模拟器）：1080p / 4K H.264 起播与连续拖动正常（`dropped` 仅 seek 瞬间增加）；
   5.26GiB / 4K60 / 167Mbps HEVC 原片分片索引 459 片 / 218.4s / 32–55ms，
   窗口 seek 67ms 并读出真实样本；模拟器无 4K Main10 解码器 → 立即降级 libVLC 正常出画；
   全盘扫描能扫出 `.nomedia` 目录里媒体库看不到的文件并播放；无 FATAL/ANR/OOM。

### 10.15 v3.17：高码率音频 / 掉帧 / 扫描 / 权限（本轮代码范围）

1. **音频负时间戳不能抛异常**：AAC 首个样本常见 -8333µs（编码器 priming）。旧代码 `pts<0` 直接
   `throw IOException`，导致所有 AAC 文件在 Turbo 下整条中断（表现为有画面没声音或不播）。
   现在跳过并占位，连续 200 个才判 EOS。
2. **音频优先调度**：`step()` 先音频输入/输出，再视频；`drainVideo` 单轮上限 `MAX_VIDEO_DRAIN=12`，
   否则 4K/60 会饿死 AudioTrack（欠载=没声音）。
3. **音频模式切回视频必须重新定位**：`repositionVideoSource(pos)`（分片重建窗口 / 普通 seekTo），
   `applySurfaceInternal` 与 `applyVideoActiveInternal` 都调用。否则旧位置数据错位 → 长时间黑屏。
4. **Surface 失效要同步停渲染**：`outputSurfaceValid` 在 `setSurface()` 里同步置位；
   `releaseOutputBuffer` 全部 runCatching。否则 Codec2 会进 UNINITIALIZED，抛 CodecException 打死会话。
5. **丢中间帧、保最新帧**：迟到帧只保留最新一张，排空结束 `releaseOutputBuffer(true)`；
   阈值 `max(80ms, 3×帧间隔)`。禁止回到“超过 250ms 才强制出画”的旧策略（会退化成 4fps）。
6. **扫描必须缓存优先 + 有上限**：`ScanCache` + `scanMediaStore()` + `scanFullStorage(budgetMs=8000)`；
   进度用目录队列比，UI 必须显示真实百分比。全盘遍历禁止 `canonicalPath`。
7. **权限请求跟随生命周期**：`MediaPermissionEffect` 在首次组合与每次 ON_RESUME 补请求；
   空态按钮未授权时申请权限而不是直接 scan。
8. **内核切换不能重播**：`sessionActive` 为 false 时 `switchKernel` 只记设置。
9. **硬件加速四档只作用于 libVLC**：`hwAccelLevel` 0/1/2/3 → setHWDecoderEnabled + avcodec-hw/mediacodec-dr；
   Turbo 固定直出。验证方法：`/proc/<pid>/task/*/comm` 里 `CodecLooper` 数量。
10. **损坏音频不进播放页**：`MediaGuard.checkAudio()` 预检（有音轨且能读出样本），失败 Toast 并留在列表；
    另加 8s 打开看门狗。仅对音频条目生效，视频链路不动。
11. 本轮实测（Android 13 x86_64 模拟器，release）：720p60+AAC 30fps/dropped=0/head 正常推进；
    4K H.264 29fps/dropped=0；分片 8 片 10.01s 拖动正常；三种损坏音频全部拦截；首启 2s 出列表；
    扫描 17 目录 52ms；无 FATAL/ANR/CodecException。

### 10.16 v3.18：返回键 / 固定解码 / 音频判定 / Turbo 音频自愈

1. **返回键只留一个 BackHandler**：多个 BackHandler 在 `enabled` 变化时会重新入队，
   出现「该回上一页却提示退出」。统一优先级：属性 → 关于 → 历史 → 播放页 → 设置页 →
   情人节页 → 首页双击退出。播放页必须记 `playerFrom`，从历史点进来的还要 `playerReturnHistory`
   才能还原历史浮层。
2. **解码方式整片锁定**：`sessionMode` 在 `doPlay()` 取一次；禁止在 `softRepair()` /
   seek 守卫里自动改 `softwareRetry` —— 4K 高码率只要丢几帧就会触发，来回切换要重建
   解码器 + 视频输出，表现就是卡顿、黑屏、声音丢失。结构性失败只允许起播时降级一次。
3. **音频判定不许读样本**：`MediaExtractor.sampleSize` 在带 ID3 的 mp3、部分 aac 上
   会返回 -1，v3.17 因此把所有音频判成损坏。只允许用「打不开 / 长度 0 / 无音轨」判死。
4. **列表侧不许拦播放**：判定放进播放页，失败显示错误态；`leavePlayer()` 必须先切界面
   再把 `engine.stop()` 丢后台线程，否则坏文件会把主线程卡住，返回键也退不出去。
5. **AudioTrack 失败不能抛异常**：`write()<0`（DEAD_OBJECT）或 track 为空时丢块 + 重建，
   抛出去会经 `loop()` → `fail()` 打死整条 Turbo。另加 `checkAudioHealth()`：
   播放中被暂停立即 play，播放头 2 秒不动就重建音轨；seek 后要重置健康基线。
6. 本轮实测（Android 13 x86_64 模拟器，debug + release）：4K60 30Mbps + AAC 连续拖动 8 次
   `head` 持续增长、标签恒为 `Turbo·硬解`；音频模式往返画面/声音都恢复；
   1080p60 硬件解码档 28 秒不跳软解；正常音频点击即播；三种损坏音频进播放页提示且可返回；
   返回键 历史→设置→首页→双击退出 逐级正确；0 FATAL / 0 ANR / 0 CodecException。

### 10.17 v3.19：解码内核选择的「粘性」与切换安全

1. **`startTurbo()` 必须等 layout**：切换内核时新 `VLCVideoLayout` 要等 Compose 下一帧才 attach。
   旧代码 `attachedLayout == null` 直接判 Turbo 失败并回退 libVLC → 用户看到「选 Turbo 变硬解」，
   且 `turboFailed` 记住条目后本次会话不再重试。现在最多等 1.5s（SURFACE_WAIT_MS），
   Surface 等待 2s。
2. **`doPlay()` 不许重置 `kernelGen`**：默认 State 的 `kernelGen = 0` 会抹掉切换时刚 +1 的代次，
   Compose 的 `key(mirror, gen)` 反复重建渲染层 → attach/detach 交错 → 黑屏。
3. **切换后不许置空 `attached/attachedLayout`**：Compose 可能已经 attach 了新 layout，
   置空会让 startTurbo/startVideoOutput 永远等不到 layout。
4. **切换的拆解必须离开主线程**：`player.stop()` / `releaseMedia()` / Turbo 线程回收在 4K 上能阻塞
   数百毫秒到数秒，放主线程就是「一切换就卡死、进度条不动」。用 `kernelSwitchToken` 只让最后一次生效。
5. **渲染层清理要对称**：`installTurboViews()` 幂等复用；`bindViews()` 先摘 Turbo 的 SurfaceView，
   否则会盖住 libVLC 的 vout（有进度全黑）。
6. **复用 SurfaceView 时从 holder 现取 Surface**：holder 不会二次回调 surfaceCreated，
   `turboSurfaceRef` 为空会让 prepare 报 "video surface not ready"。
7. **片尾兜底**：EOS 不回报的封装会让时钟停在 length-50ms；用 `lengthUs` 判断并 1.5s 强制收尾。
   禁止用 `lastPtsUs` 做这个判断（解码落后时会每 1.5s 误判一次）。
8. 本轮实测（Android 13 x86_64，debug + release）：Turbo↔硬件解码播放中互切，
   标签分别变「硬件优先 / Turbo·硬解」，画面都正常、无黑屏卡死、0 CodecException；
   切到 Turbo 后 12s 标签不回落；4K60 30Mbps 拖动音频头持续增长；分片文件播完能重建解码器循环。


### 10.18 v3.20：MOV / 音频切换 / PiP / 第四套 iOS UI

1. ~~**QuickTime 不许走 Turbo**~~ **（v3.28 已取代，见 10.21）**：`MediaFormats.isQuickTime()` 命中后 `wantTurbo()` 必须 false，
   `FragmentedMp4.probe()` 必须按 `ftyp qt  ` 放弃分片索引。MOV 的样本表是绝对偏移，
   虚拟窗口会把它改坏（表现为 prepare 失败 / 完全播不了）。
2. **MOV 兼容链路只触发一次**：`movRecoveryActive` 由 `doPlay()/stop()` 归零；
   6s 打开看门狗与 `EncounteredError` 共用它，避免无限重开。恢复时固定
   `avformat 解封装 + avcodec-hw=none`，标签显示 `MOV 兼容模式`。
3. **音频模式切回视频一律 `reopen(带视频)`**，不要回退到 `setVideoTrack(id)` 补轨；
   任何「有没有画面」的判据都要用「本次调度之后的帧增量」，绝不能用累计
   `shownPictures() > 0`（切音频前播过的片子恒为真，黑屏永远发现不了）。
4. **Turbo 必须有自己的帧停滞看门狗**：默认 decodeMode=2，旧看门狗只覆盖 libVLC。
   `TurboCore.reassertOutput()` 只重建视频解码器 + 重新定位数据源，不动音频/主时钟。
5. **PiP 的 Turbo 分支禁止 `scheduleRestore()`**（那条路会用 libVLC 的 player 开媒体，
   等于在同一 layout 上混挂两种渲染器 → 小窗黑屏）。
6. **四套界面平级**：`uiStyle` 0/1/2/3，`MainActivity` 分支顺序固定为
   `ios → fluid → neo → 经典`。`ios` 时全局皮肤用 id 11（iOS 深色），切回自动恢复。
7. **iOS UI 不复制播放逻辑**：`ui/ios/` 只做呈现层，状态机/引擎/媒体库/历史全部共用；
   新增能力时四套 UI 一起加。
8. `versionCode=20 / versionName=3.20`，签名必须与既有包同一 debug keystore。

### 10.19 v3.21：iOS 27 液态玻璃整改 + MOV 兼容链路收口

1. **iOS UI 的玻璃状态只有一个来源**：`ProvideIosGlass`（在 `IosBackground`）广播
   `LocalIosGlass`，所有 iOS 控件读它；新增控件必须走 `Modifier.iosGlass` / `IosGlassBox`，
   否则「液态玻璃」开关在该处不生效（v3.20 就是整个 `ui/ios/` 没接材质导致全界面不兼容）。
2. **玻璃不糊内容**：模糊只允许出现在 `IosGlassBox` 的独立材质层；文字、缩略图、
   视频帧一律在内容层。tint 必须与通透度反相关，否则深色底上泛白。
3. **兼容链路由 `recoveryLevel` 统一**：0 标准 / 1 avformat+软解 / 2 原生 MediaExtractor。
   `movRecoveryActive` 只是它的布尔代理；新增判断请用 `recoveryLevel`，别再单独加布尔标志。
4. **MOV 的三条死路不许回填**：`checkVideoOut` 的 `decoded<=0` 不能对 QuickTime 直接放弃；
   打开看门狗不能只看 `st.playing`（时钟跑了不等于有画面）；`handleError` 不能只切一次恢复。
5. **升级只由真实失败驱动**：超时 / 明确报错 / 无解出帧 / 有帧未落屏。
   `doPlay` 只在换条目时归零 level，同条目往返要保留级别；level 2 的 Turbo 每条目只试一次。
6. `:demux=avformat` 与 `:avformat-format=mov` 只在 level>=1 加；QuickTime 永远关
   `:input-fast-seek`。level 2 的 Turbo 走普通数据源，`FragmentedMp4.probe()` 对 `qt  `
   必须返回 null，绝不启用分片窗口。
7. 本轮不升 versionCode/versionName（仍 20 / 3.20），同一 debug 证书可覆盖安装。
8. 沙盒无真机：编译/打包/签名可验证，MOV 与高码率实机画面不可验证，交接时必须明说。

### 10.20 v3.22：玻璃舞台排版 + MOV 确定性链路

1. **iOS UI 的排版不得与经典页同构**：不允许出现「大标题导航栏 + 常驻搜索框 +
   分类横条 + 纵向列表/网格 + 底部导航条」这套结构。当前是浮动胶囊 → Hero 轮播 →
   圆形分类岛 → 横向画廊 → 悬浮 Dock；设置页是 tile 控制台 + 半屏详情；
   播放页是悬浮胶囊 + 右侧竖轨 + 中央 Deck + 居中面板。新增 iOS 控件仍必须走
   `Modifier.iosGlass` / `IosGlassBox`，液态玻璃开关要覆盖全界面。
2. **libVLC 3.6 没有 content:// access**：QuickTime 必须给可 seek 的 path / afd / 裸 fd，
   绝不能在「恢复链路」里跳过 afd 改传 `content://` Uri（这是黑屏的根因）。
   `avformat-format` 是 mux 专用选项，不要当 demux 参数用。
3. **MOV 的 libVLC 链路只允许 `movStage` 0→1 一次**（v3.28：MOV 先试 Turbo，Turbo 失败才进入这条链路，见 10.21）：stage 0 = avformat demux + MediaCodec 硬解；
   stage 1 = ffmpeg 全核软解 + 大缓存/丢帧/跳环路滤波。禁止再加多级 advanceRoute、
   禁止把 QuickTime 塞给 Turbo（`wantTurbo` 对其恒 false），否则会重演「自动切换所有
   解码方式、黑屏/有声无画/极卡」的轮播故障。
4. 起播看门狗只挂 stage 0，触发一次后永久取消；`checkVideoOut` 不触发链路切换。
5. `验证/test_v322.py` 是可复跑的静态断言 + 状态机模拟；改动 MOV 链路后必须跑它，
   并如实说明「沙盒无真机，实机解码帧未验证」。
6. 入口名 `IosHomeScreen` / `IosSettingsScreen` / `IosPlayerScreen` 不变，MainActivity 不动；
   versionCode 20 / versionName 3.20 不变，同一 debug 证书可覆盖安装。

### 10.21 v3.28：iPhone MOV / 4K60 重新开放 Turbo + 解码器匹配放宽

> 完整说明见 `文档/v3.28-改动说明.md`；可复跑验证 `验证/test_v328.py`（59 条，不含真机）。

**本节取代 10.18 第 1 条 / 10.20 第 3 条里「QuickTime 不许走 Turbo」的部分**；
但「MOV 永远不走分片窗口」这条**依然有效且是本方案的前提**。

1. **`wantTurbo()` 不再按 QuickTime 拒绝**。MOV 走 Turbo 的**普通 fd 数据源**
   （MediaExtractor → MediaCodec），与分片窗口无关：`FragmentedMp4.probe()` 对 `ftyp qt  ` 恒返回 null，
   这是隔离点，**不许删**。
2. **不回环**：Turbo 失败 → `turboFailed` 记账 → 回退 libVLC → `wantTurbo()` 恒 false →
   MOV 走 v3.22 的 `movStage` 0→1。Turbo 与 libVLC 之间最多切一次，禁止再加第三级。
3. **MOV 起播看门狗只在「确定走 libVLC」时挂载**（`doPlay` 里带 `!wantTurbo(item)`）。
   否则 2.8s 的看门狗会在 Turbo 的 3.5s prepare 期间把 libVLC 软解拉起来，两条内核抢 Surface。
   4K / ≥512MB 的 MOV 看门狗放宽到 7s（`MOV_OPEN_GUARD_HEAVY_MS`）。
4. **解码器匹配不要只信 `findDecoderForFormat`**（`TurboCore.resolveVideoDecoderName`）：
   - 4K60 HEVC 是 Level 5.1（x265 实测 `level=153`，4K30 是 150），很多机型只声明到 5.0 或把 4K 帧率上限报成 30；
   - 严格匹配落空**或只匹配到软件解码器（c2.android.\*）**且画面 ≥ 250 万像素时，
     先试「同 mime + 同 profile + 尺寸可用 + 非 DRM」的**硬件**解码器；
   - Main10 系（Main10 / HDR10 / HDR10+）互通，Main 不能充当 Main10；
   - 放宽命中时不把 `level` 带进 configure；真起不来由 configure 失败→软解、运行期 CodecException→软解兜底。
   - **`CodecProbe` 同理不许再拿帧率上限当门槛**（libVLC 路径的自动软解判定）。
5. **旋转**：MediaCodec 直出 Surface 时由解码器应用 `KEY_ROTATION`，但 MediaFormat / 输出格式里的
   宽高仍是编码方向。`TurboCore.videoWidth()/videoHeight()` 现在返回**显示方向**（90/270 已交换），
   `applyTurboAspect()` 靠它算比例。不要在别处再对 Turbo 的宽高自行换算。
6. **轨道选择**：视频取分辨率最大的轨，音频优先取平台有解码器的轨；负时间戳视频样本钳到 0，**不许丢**
   （丢 IDR 会让整个 GOP 花屏）。
7. **4K60 实时提示**：`KEY_PRIORITY=0` + `KEY_OPERATING_RATE=fps`，仅 fps≥50 时设置，configure 失败会去掉提示重试一次。
8. **不许动**：libVLC 的 MOV 参数链、`downgradeMov` 单次降级、`FragmentedMp4` 的 qt 隔离、
   用户的 `decodeMode`（模式 0/1 下 MOV 仍走 libVLC，不擅自改写用户选择）。
9. 沙盒无真机、无 Kotlin 编译器：**未编译、未上机**。交接时必须明说，并先跑 `验证/test_v328.py`，
   再按 `文档/v3.28-改动说明.md` 第 6 节在真机回归。


### 10.22 v3.31：后台挂起的进度保真 / 释放不阻塞主线程 / 玻璃滑杆

1. **后台 `:no-video` 重开必须带位置校验**：`setBackgroundSuspended()` 的重开靠 `:start-time`，部分容器会忽略它。
   `armBackgroundResumeGuard()` 负责在后台核对并补 `setTime`；`bgResumeAnchorMs` 让 `resumePosition()`
   在追上锚点前不信任 `player.time`。**不要**为了「省事」把这条重开取消——后台必须 `:no-video`（见第 3 节禁区）。
2. **用户 seek 目标要先记账**：libVLC 的 `setTime()` 异步，`seek()` 里写入 `userSeekTargetMs`，
   `resumePosition()` 在落地前以它为准。新增任何「取当前进度再重开」的代码都走 `resumePosition()`，别直接读 `player.time`。
3. **`release()` 的重活在后台线程**：`Activity.onDestroy` 在主线程调用它，视图解绑留在主线程，
   `stop()` / `player.release()` / `libVLC.release()` 在守护线程。别改回同步。
4. **滑杆统一用 `IosGlassSlider`**（`ui/ios/`）：iOS 界面与经典播放页已接入；NEO / 流体界面仍用各自的 `NeoSlider` / `FluidSlider`。
   它只在绘制阶段读拖动状态，不要在里面加 `Modifier.blur` / `InfiniteTransition` / 传感器。
5. **YouTube 全是「仅画面」要重试**：`YtDlpEngine.retryIfVideoOnly()`；`parseInfo` 的选流策略（优先合并流）不变。
6. 本轮在没有 SDK 的沙盒完成，**未编译、未实机回归**；交接后第一件事是构建并按第 5 节回归。

### 10.23 v3.32：回调线程安全 / 软解模式落地 / 后台与 seek 收口 / 格式与 I/O 优化

> 完整说明见 `文档/v3.32-改动说明.md`；本机已验证 `testDebugUnitTest` 与 `assembleRelease`，无真机/模拟器。

1. **VLC 回调线程只投递、不碰 native**：`Event.Playing` 不读 `player.length`；
   `EndReached` / `EncounteredError` 用 `AtomicBoolean` 合并后 `mainHandler.post`，并核对
   `@Volatile playSeq` 再执行 `onEndReached` / `handleError`。新增事件回调也必须遵守这条。
2. **软件解码只有一套判据**：`sessionWantsSoftware()`（`sessionMode==1` / 未起播时的
   `settings.decodeMode==1`）；`openMedia()`、`decodeLabel()`、`handleError()` 共用，
   不要只认 `forceSoftware`。`switchKernel()` 必须重置 `softwareRetry=false` / `movStage=0`。
3. **后台挂起只对真正有视频输出的会话生效**：纯音频条目、`audioOnly`、PiP 直接跳过；
   `bgResumeGuardSeq` 在挂起开始/取消/恢复/seek/doPlay 都要递增，`armBackgroundResumeGuard()`
   只认传入的本次代次（旧回调不得拉回新一次播放）。
4. **libVLC seek 未落稳前 `getTime()` 返回 `userSeekTargetMs`**（≤2.5s 且偏差 >2.5s），
   防止进度条先弹回旧值；不要在 UI 层另取 `player.time` 绕过。
5. **Turbo 分片重定位与轨道选择**：`trySoftwareVideoRecovery()` 重建解码器前必须
   `repositionVideoSource(pos)`；`selectTracks()` 开头清空 `vFormat/aFormat`，避免过期 format。
6. **扫描与缓存**：全盘扫描入队前先 `pending++`；缩略图/专辑封面解码必须 `finally` 释放
   retriever/afd，临时整帧缩图后 recycle；`MediaFormats.brandCache` 键必须 `id|uri`，禁止只按 id。
7. **I/O 放后台**：`PlayHistory.persist/clear` 走单线程 writer；`MainActivity` 续播快照
   500ms 采样 / 1s 落盘，`onStop()` 调 `saveCurrentPosition()`；不要恢复 4Hz SharedPreferences 写入。
8. **构建**：4GB 机器必须保持 `org.gradle.daemon=false`、`workers.max=1`、
   `kotlin.compiler.execution.strategy=in-process`，避免 R8 阶段多 JVM OOM。
9. 版本 `versionCode=32 / versionName=3.32`，关于页动态读 `versionName`，不再写死版本字符串。
