# DuPlayer v3.40 PiP 黑屏专项测试报告

- 版本：versionCode 40 / versionName 3.40（包名 `com.duplayer.app`，minSdk 31 / targetSdk 34）
- 日期：2026-12-25
- 范围：Android 画中画（PiP）黑屏故障 A（小窗播放一段时间后黑屏）与故障 B（PiP 返回正常播放器后黑屏），覆盖 TurboCore 与 libVLC 两条解码路径、Classic / NEO / Fluid / iOS 四套 UI、MainActivity PiP 生命周期状态机、保留播放状态、黑屏检测与五级恢复。

## 一、结论摘要（如实说明测试边界）

| 项目 | 结果 |
|---|---|
| 源码修复完成（TurboCore / libVLC / MainActivity / 四套 UI 共用恢复逻辑） | 已完成 |
| 新增恢复逻辑 JVM 单元测试 `PlaybackRecoveryTest` | **28 / 28 通过，0 失败 / 0 错误 / 0 跳过** |
| 全量 JVM 单元测试 `:app:testReleaseUnitTest` | **11 个测试类、122 条用例全部通过**（含在线解析 72 条、USB/安全音量 22 条） |
| `:app:compileReleaseKotlin` / `:app:assembleRelease` | **BUILD SUCCESSFUL**，已产出签名 Release APK |
| 真实 Android 设备测试（A–J、四套 UI、7 类媒体、每项重复 10 次） | **未执行（0 / 10）**。当前为 Linux 云主机 + Android SDK，无真机也无模拟器；`adb devices` 输出为空。 |
| 模拟器测试 | **未执行**（环境无可用模拟器 / 系统镜像） |
| 真机结论 | **不能宣布真机验收通过**；需要通过下方第 6 节真机复测清单实测确认 |

> 本报告不虚报真机结果：所有“通过”仅指 JVM 逻辑测试、Kotlin 编译、Release 构建、APK 签名/对齐校验；Surface / MediaCodec / libVLC vout 在真实 ROM 上的行为未在本环境实测，必须在真机复测。

## 二、故障根因（源码审查结论）

### 故障 A：进入 PiP 播放一段时间突然黑屏（音频/进度仍正常）

1. `TurboCore.kt` 的 `turboWatchdogTick()` 在 `!hasValidOutputSurface()` 时直接 `return`。Surface 被系统回收/重建后，看门狗永久退出，解码器停止送显但音频时钟继续前进，形成“有声音、进度走、画面黑死”，只能重开视频恢复。
2. `TurboCore.setSurface()` / `applySurfaceInternal()` 只按 Surface 对象引用判断是否跳过重建，没有 generation。Surface 对象引用未变但底层窗口已换（或旧 Surface 已销毁但 `codecSurface` 仍指向旧对象）时不会重建 MediaCodec，输出继续打在已失效窗口上。
3. `createVideoCodec()` 没有在 configure 前后校验 `Surface.isValid`，可能在无效 Surface 上创建解码器。
4. `renderedFrames` 在 `releaseOutputBuffer` 抛异常时仍自增，掩盖输出丢失。

### 故障 B：PiP 返回正常播放器后黑屏

1. `MainActivity.onPictureInPictureModeChanged()` 在 260/420/900/1800ms 连续无条件调用 `reassertVideo()` / `onHostResumed()`，与用户操作和其他恢复任务互相覆盖，造成重复 reopen / 播放器状态错乱。
2. `onPause()` / `onStop()` / `onStart()` 用 `isInPictureInPictureMode || _pipMode || pipRequested` 粗略判断；Android 12+ 自动 PiP 系统回调晚于 `onPause()` 时会被误判为普通后台，触发 `setBackgroundSuspended(true)` / `:no-video` / 暂停，退出小窗时画面无法恢复。
3. `VlcEngine.hookSurface()`：`surfaceCreated` 未等待 Surface 真正有效就登记；`surfaceChanged` 不重新确认输出；`surfaceDestroyed` 不标记输出失效、不取消等待，libVLC 继续使用已销毁的 AWindow。
4. `VlcEngine.bindViews()` / `installTurboViews()` 使用 `layout.removeAllViews()`，会误删 `VLCVideoLayout` 原生子 View；PiP 中 Compose 重组时 `detachIfCurrent()` 直接 `detach()`，停止视频解码、释放 Surface。
5. `softRepair()` / `heavyRepair()` 受 `repairBudget >= REPAIR_MAX` 限制，达到历史上限后永久不再恢复，直接黑屏。
6. 四套 UI 各自复制了一份 `VideoSurface`，生命周期 / onRelease 行为不一致。

## 三、已完成的代码修复

### 1. 第一优先级：TurboCore Surface 丢失自愈（`player/turbo/TurboCore.kt`）

- 新增 `decodedFrames`（实际 dequeue 出的帧，包含迟到帧）、`consecutiveDroppedFrames`、`codecErrorCount` / `lastCodecErrorAtMs`，`renderedFrames` 仅在 `releaseOutputBuffer` 真正成功后计数。
- `surfaceGen` 改为 Long，新增 `codecSurfaceGen`：**同一 Surface 对象引用但 generation 改变也会释放并重建 MediaCodec**；`setSurface(surface, texture, generation)` 按上层代次强制生效。
- 新增 `hasValidSurface()`、`codecMatchesSurface()`、`hasValidOutputSurface()`、`hasRecentCodecError()`、`currentSurfaceGeneration()`、`surfaceDiagnostics()`。
- `createVideoCodec()` 在 configure 前后校验 `surface.isValid`；无效时抛 `IOException` 并回收半初始化 codec，**绝不在无效 Surface 上创建解码器**；`applySurfaceInternal()` 只在 `valid` 时 `repositionVideoSource(posUs)` 后重建。
- `reassertOutput(): Boolean`：先校验最新 `surfaceRef` 有效，再在同一命令线程校验 Surface 引用 + generation 未变，重建视频解码器并重定位到当前实际播放位置；音频 codec、AudioTrack、音频时钟完全不动。
- Surface 在切换/configure 竞态中被销毁时（`!surface.isValid`）只标记输出失效、等待下一块有效 Surface，不误触发致命错误或降级。
- 对跨线程读取的 `vCodec` / `codecSurface` / `codecErrorCount` 补充 `@Volatile`。

### 2. 第二优先级：libVLC Surface 恢复（`player/VlcEngine.kt`）

- `hookSurface()` 重写：
  - `surfaceCreated`：递增 Surface 代次并调用 `waitVlcSurfaceReady()`，轮询 `surface.isValid && 宽高 > 0` 后才 `updateVideoSurfaces()` / `applyAspect()`，随后 `vlcSettleWait()` 验证 `displayedPictures` 是否有新帧；
  - `surfaceChanged`：更新代次与 `vlcSurfaceRef`，判断引用/有效性变化，有效则重新等待确认，无效则取消 settle 并标记失效；
  - `surfaceDestroyed`：**立即**置 `vlcSurfaceValid=false`、清空 `vlcSurfaceRef`、递增代次、作废 settle 任务，不依赖固定延时。
- `bindViews()` 不再 `removeAllViews()`：只移除自己添加的具体 Turbo View；仅已 attached 时才 `player.detachViews()`；复用已有效 Surface 时主动 `waitVlcSurfaceReady()` 再确认。
- 新增 `ensureVlcSurfaceBound()`、`rebuildVlcRendererOnce()`（保留进度/播放态/字幕后只重建渲染器绑定）、`rebuildVlcInstance()`（重建 libVLC 实例并保留进度、播放状态、音轨、字幕、镜像）。
- `softRepair()` 统一走逐级恢复；`heavyRepair()` 走 libVLC 实例重建；不再有达到 `REPAIR_MAX` 就永久黑屏的分支。
- 媒体重开统一保留当前实际位置 `resumePosition()/safeTime()`，`reopen` 按 `wantPlaying` 恢复暂停态，不自动播放。

### 3. 第三优先级：PiP 进入/退出状态机（`MainActivity.kt` + 新增 `player/PlaybackRecovery.kt`）

- 新增六阶段枚举 `PlaybackPhase`：`NORMAL_PLAYBACK` → `ENTERING_PIP` → `PIP_ACTIVE` → `EXITING_PIP` → `RESTORING_SURFACE` / `RECOVERING_VIDEO` → `NORMAL_PLAYBACK`（由 `PiPStateMachine` 管理）。
- `PiPStateMachine`：播放会话 ID `sessionId`、Surface 代次 `surfaceGen`、任务 token `taskToken`；`RecoveryGuard(sessionId, surfaceGen, taskToken)` 校验延迟任务；支持 Android 12+ 自动 PiP（`NORMAL → PIP_ACTIVE`）；`onUserOperation` 作废所有旧恢复任务；`newPlaybackSession` 清空旧会话任务。
- `MainActivity`：
  - `enterPip()` 先让引擎进入 `ENTERING_PIP`，`enterPictureInPictureMode` 返回 false/异常时回滚 `onPipEnterCanceled()`；1.5s 兜底仅处理“请求成功但 ROM 不回调”的情况。
  - Android 12+ `buildPipParams()` 开启 `setAutoEnterEnabled(auto)` 与 `setSeamlessResizeEnabled(true)`；仅播放页且 autoPip 开启时启用。
  - `onPictureInPictureModeChanged(true)`：设置 `_pipMode=true`、`requestedOrientation=UNSPECIFIED`，调用 `engine.onPipEntered()`（不停止解码、不切 `:no-video`、不释放播放器）；900ms 后仅做带 token 的非破坏性 `verifyPipSurface()`。
  - `onPictureInPictureModeChanged(false)`：`onPipExiting()` → `onPipExited(guard)`，不再叠加旧的 260/900ms 强制 reassert；延迟 settle 带 guard。
  - `onPause` / `onStop`：`isPipOrTransition()` 命中时直接取消后台挂起并返回，不暂停、不切 `:no-video`；非 PiP 时对自动 PiP 用 260ms 防抖 `scheduleBackgroundSuspend()` 等系统回调，避免 Android 12+ 自动 PiP 被误当普通后台。
  - `onStart` / `onResume`：PiP 流程内不调用 `onHostResumed()`；`reconcilePipState()` 用系统真实 `isInPictureInPictureMode` 对账，处理丢失回调；`onResume` 仅在非 PiP 时兜底恢复。
  - PiP 期间 `applyFullscreen()` 不再修改 `requestedOrientation`，避免小窗反复重排/重建。
  - `onDestroy` 递增 `pipLifecycleToken`、取消待执行挂起任务并释放引擎。
- `VlcEngine.setPipActive()`：不停止视频解码、不切 `:no-video`、不盲目 reopen；仅在无效时重新确认 Surface。
- `VlcEngine.onHostResumed()`：幂等、不盲重建；Turbo 做 320ms guard 确认新帧，libVLC 按 `backgroundSuspended` / restore 状态恢复。
- `detachIfCurrent(layout)`：PiP / 过渡期间改为 `unbindLayoutKeepOutput()`，只解绑旧视图、保留解码器与音频会话（Turbo 只释放视频 codec 并 `setSurface(null)`，音频不动；libVLC 只 `detachViews()`），新 layout attach 后自动恢复。

### 4. 第四优先级：四套 UI 共用视频层

- 新增 `ui/DuVideoSurface.kt`（`DuVideoSurface(engine, mirror, gen)`）：`key(mirror, gen)` + `AndroidView(VLCVideoLayout)`，factory 调 `engine.attach()`，update 调 `engine.applyMirror()`，onRelease 调 `engine.detachIfCurrent(layout)`。
- `ui/PlayerScreen.kt`（Classic）、`ui/neo/NeoPlayer.kt`、`ui/fluid/FluidPlayer.kt`、`ui/ios/IosPlayer.kt` 全部改为调用 `DuVideoSurface(engine, mirror = s.mirrorFlip && !audioOnly, gen = es.kernelGen)`，删除各自私有 VideoSurface 实现。
- PiP 期间 Compose 重组/旧 layout 回收不会 `detach()` 停止正在输出视频的播放器；`onRelease` 只释放当前 layout 自己，不会误伤新 attach 的 layout。

### 5. 第五优先级：保留播放状态

- Turbo 恢复只重建视频解码器并 `repositionVideoSource(currentMediaUs())`，音频 codec / AudioTrack / 音频时钟保持独立，不从头播放；暂停时 `wantPlaying=false`，`setVideoActive(true)` 后保持暂停。
- libVLC 恢复使用 `resumePosition()` / 当前 `safeTime()` 重开；`reopen` 按 `wantPlaying` 决定 `pauseWhenReady`。字幕通过 `extraSubtitle` / `openMedia` 的 subtitle slave 重新挂接；镜像、音量、速度、当前解码内核（`turboFailed` / `sessionMode`）、音画同步配置均沿用同一会话字段。
- `noteUserOperation()` 在 `togglePlay` / `pause` / `resume` / `seek` / `switchKernel` 时清除 pending recovery 并递增 token，旧延迟任务不会覆盖用户最新操作。

### 6. 第六优先级：黑屏检测（`BlackScreenDetector`）

综合 10 类信号：`playing`、`positionMs`、`decodedFrames`、`renderedFrames`、`surfaceValid`、`surfaceGen`、`decoderHealthy`、`codecError`、`consecutiveDroppedFrames`、`inPipOrRecovering`；输出六类原因：

| 原因 | 处理 |
|---|---|
| `USER_PAUSED` | 不误判，清零停滞计数 |
| `ENDED` | 不误判（`vlcEnded` / 尾帧判断） |
| `BUFFERING` | 不误判，清零停滞计数 |
| `DECODER_STALL` | 请求恢复（音频时钟前进但视频解码不前进、连续无解码帧、近期 MediaCodec 错误） |
| `SURFACE_INVALID` | 进入 Surface 等待/重绑流程，不计为解码器卡死 |
| `OUTPUT_LOST` | 解码帧增加但渲染帧不增 / 连续丢帧 → 请求恢复 |

- 首次采样只建立基线；Surface 代次变化重置基线；恢复成功必须以**实际新渲染帧**（Turbo `renderedFrames`、libVLC `displayedPictures`）增加为依据，而不是 `isPlaying()`。

### 7. 第七优先级：五级恢复与资源管理（`RecoveryPolicy` + `VlcEngine`）

1. 重新获取并绑定 Surface（`ensureTurboSurfaceBound(force=true)` / `ensureVlcSurfaceBound`）
2. 重新绑定视频输出目标（`reassertOutput` / `updateVideoSurfaces` + `applyVideoState` + `applyAspect`）
3. 重建视频解码器，保留音频会话（Turbo `reassertOutput` / libVLC `rebuildVlcRendererOnce`）
4. 重建当前播放器视频输出（Turbo `rebuildTurboSurfaceView` / libVLC `rebuildVlcInstance`）
5. 切换到备用 libVLC 路径（Turbo `fallbackFromTurbo`，保留进度/播放状态；libVLC 已无备用路径，显示明确错误 `failPlaybackExplicitly`，不保持黑屏假装播放）

- `RecoveryPolicy`：冷却 700ms；每级 3 次 / 60s 窗口；窗口内总尝试上限 15 次；失败升级；耗尽返回 `Exhausted` 并触发明确错误或 Turbo→libVLC 回退；`onHealthy()` / `onUserRetry()` 清零预算，**不会因历史修复次数达到上限永久黑屏**。
- 防并发：`pendingRecovery != null` 时拒绝新请求；每次恢复分配 `recoveryRunId` + `sessionId` 校验超时任务（修复了恢复动作自身推进 Surface 代次导致旧 guard 失效、超时任务被误丢弃的问题）。
- 日志：`logRecovery()` 写入 logcat tag `DuPiP` 与内存 `recoveryLogSnapshot()`（最多 120 条），记录恢复前后 Surface 状态与每一级成功/失败。

### 8. Android 系统兼容性评估

- minSdk 31（Android 12）→ targetSdk / compileSdk 34；`supportsPictureInPicture=true`、`resizeableActivity=true`、`singleTask`、`configChanges` 已覆盖转屏/尺寸变化。
- Android 12+：使用 `setAutoEnterEnabled` + `setSeamlessResizeEnabled(true)`，并用 `onPause` 260ms 防抖 + `onResume` 系统状态对账兜底回调时序。
- Android 14+ Surface 生命周期：**不将 SurfaceView 统一改为 TextureView**；继续使用 `SurfaceView` 以保留 HDR / 硬件解码 / 性能优势。渲染层按“SurfaceHolder 回调 + `holder.surface.isValid` + `SurfaceControl` 指纹 + generation”综合判断，无论系统采用何种 detach/re-attach 策略，旧 Surface 销毁即失效、新 Surface 有效后重绑，不依赖对象引用相等。是否需要对特定机型提供 TextureView 替代方案，需在真机验证后再决定（**本环境未验证**）。

## 四、实际执行的测试（本环境可执行部分）

环境：Linux 云主机，JDK 17（`/home/user/tools/jdk-17.0.2`）、Android SDK 34（build-tools 34.0.0）、Gradle 8.9。

执行命令：

```bash
gradle :app:testReleaseUnitTest --console=plain --no-daemon
# BUILD SUCCESSFUL in 3m 57s，41 actionable tasks

gradle :app:assembleRelease --console=plain --no-daemon
# BUILD SUCCESSFUL in 6m 5s，92 actionable tasks
```

### 4.1 新增 `PlaybackRecoveryTest`（28 / 28 PASS）

位置：`app/src/test/java/com/duplayer/app/player/PlaybackRecoveryTest.kt`。覆盖：

- PiP 状态机：`pipFlow_normalToActiveToExit`、`autoPipFromNormal_allowed`、`enterPipRejectedWhenAlreadyInPip`、`resetToNormalAfterCancel`、`recoverySuccess_returnsToPipIfWindowVisible`、`recoverySuccess_returnsToNormalAfterPipExit`；
- 过期凭证：`staleGuard_rejectedAfterSessionChange`、`staleGuard_rejectedOnSurfaceGenerationChange`、`staleGuard_rejectedAfterUserOperation`；
- 黑屏检测：`detector_firstSampleIsBaseline`、`detector_pausedIsNotBlackScreen`、`detector_endedIsNotBlackScreen`、`detector_bufferingIsNotBlackScreen`、`detector_surfaceInvalidIsNotDecoderStall`、`detector_normalPlaybackHasNoCause`、`detector_outputLost_whenDecodedAdvancesButRenderedStalls`、`detector_decoderStall_whenFramesAndClockStop`、`detector_audioClockAdvancesButVideoDecoderStalls_isDecoderStall`、`detector_codecError_immediateStall`、`detector_consecutiveDroppedFrames_outputLost`、`detector_surfaceGenerationChange_resetsBaselineNotBlackScreen`；
- 恢复策略：`policy_cooldownLimitsFrequency`、`policy_escalatesThroughAllFiveLevels`、`policy_attemptFailedEscalatesAfterLevelBudget`、`policy_exhaustedSignalsExplicitError_notSilentPermanentWait`、`policy_userRetryAllowsRecoveryAgainAfterExhaustion`、`policy_healthyResetsBudget`、`policy_windowExpiryAllowsFreshAttempts`。

结果：`28 tests, 0 failures, 0 errors, 0 skipped`。

### 4.2 全量 JVM 回归（122 / 122 PASS）

| 测试类 | 用例数 | 失败 | 错误 |
|---|---:|---:|---:|
| `data.BiliCookiesTest` | 3 | 0 | 0 |
| `data.FallbackExtractorsTest` | 9 | 0 | 0 |
| `data.V337RegressionTest` | 7 | 0 | 0 |
| `data.YtDlpParserTest` | 19 | 0 | 0 |
| `data.manifest.ManifestCoreTest` | 26 | 0 | 0 |
| `data.manifest.V335BiliAndJsonTest` | 3 | 0 | 0 |
| `data.manifest.V336ProbeResilienceTest` | 5 | 0 | 0 |
| `player.PlaybackRecoveryTest`（新增） | 28 | 0 | 0 |
| `usb.SafeVolumeRegressionTest` | 9 | 0 | 0 |
| `usb.UsbExclusiveFixRegressionTest` | 6 | 0 | 0 |
| `usb.UsbdacIntegrationRegressionTest` | 7 | 0 | 0 |
| **合计** | **122** | **0** | **0** |

### 4.3 构建 / 产物静态检查

- `:app:compileReleaseKotlin` 通过（仅有项目原有资源/弃用 API 警告，以及 R8 解析较新 Kotlin metadata 的常规警告，不影响产物）。
- `:app:assembleRelease` 产出 `app/build/outputs/apk/release/app-release.apk`（51,437,408 字节，SHA-256 `b4979298e63024ce6b2de556fb70be91c752a0d35ffaf7b1e13133cb1dd596be`）。
- `apksigner verify --verbose --print-certs`：**Verifies**，v2 签名 true，单签名者，证书 SHA-256 `6fa04a9e4e1d92c3e032878649aff6a1f58f83780b9871021c5fde3069dd34f3`。
- `zipalign -c -v 4`：**Verification succesful**（exit 0）。
- `aapt2 dump badging`：`com.duplayer.app`，versionCode 40 / versionName 3.40，minSdk 31 / targetSdk 34，native-code `arm64-v8a`；APK 内含 `libvlc.so` / `libvlcjni.so` / `libusb_exclusive_audio.so` / `libpython*.so`。
- 详细记录见《Release构建和签名验证报告.md》。

## 五、必须进行的真机测试（未执行，如实标注）

### 5.1 测试矩阵 A–J

| 编号 | 场景 | 要求次数 | 已执行 | 结果 |
|---|---|---:|---:|---|
| A | 正常播放 → 进入 PiP → 连续播放 ≥10 分钟 | 10 | **0** | **未验证（无真机）** |
| B | 正常播放 → 进入 PiP → 返回播放器 → 继续播放 ≥10 分钟 | 10 | **0** | **未验证（无真机）** |
| C | 正常播放 → PiP → 切换其他应用 → 返回 PiP → 返回 DUplayer | 10 | **0** | **未验证（无真机）** |
| D | 正常播放 → PiP → 锁屏 → 解锁 → 返回播放 | 10 | **0** | **未验证（无真机）** |
| E | 正常播放 → PiP → 连续进入和退出 10 次 | 10 | **0** | **未验证（无真机）** |
| F | 正常播放 → PiP → 调节小窗大小 → 改变方向 → 返回 | 10 | **0** | **未验证（无真机）** |
| G | 正常播放 → PiP → 暂停 → 恢复 → 退出 PiP | 10 | **0** | **未验证（无真机）** |
| H | 正常播放 → PiP → 进度条跳转 → 退出 PiP | 10 | **0** | **未验证（无真机）** |
| I | 正常播放 → PiP → 切换硬解/软解或 Turbo/libVLC → 继续播放 | 10 | **0** | **未验证（无真机）** |
| J | 四套 UI（Classic / NEO / Fluid / iOS）分别执行上述测试 | 每套 10 | **0** | **未验证（无真机）** |

### 5.2 测试媒体覆盖（均未真机验证）

| 媒体类型 | 状态 |
|---|---|
| 普通 H.264 MP4 | 未验证 |
| H.265 / HEVC | 未验证 |
| 高码率 1080P | 未验证 |
| 4K 视频 | 未验证 |
| 网络视频 | 未验证 |
| 长视频 | 未验证 |
| 本地视频 | 未验证 |

真机测试时需记录：实际播放时间、Surface 生命周期、解码帧（`TurboCore.decodedFrames` / libVLC `decodedVideo`）、渲染帧（`renderedFrames` / `displayedPictures`）、恢复次数、错误日志。本环境无真机 / 模拟器（`adb devices` 为空），因此无法执行并在报告中记录以上数据。

### 5.3 真机复测建议与日志采集

1. 安装 `DuPlayer-Android.apk`（arm64-v8a，Android 12+）。
2. 连接设备后采集日志：`adb logcat -c && adb logcat -v time -s DuPiP:V DUVOUT:V > pip_test.log`；打开设置中的诊断日志（如可用）可同时看到 `DUVOUT` 的帧数采样。
3. 关键日志标记：`PIP_ENTERING`、`PIP_ACTIVE`、`PIP_EXITING`、`PIP exit settled`、`turbo bindSurface`、`vlc surfaceCreated`、`vlc surfaceChanged`、`vlc surfaceDestroyed`、`turbo surface WAIT`、`vlc surface WAIT`、`RECOVERY L1..L5`、`RECOVERED via ...`、`FAILED explicit error`。
4. 按 A–J 每种 10 次执行，记录每次是否黑屏、是否重头播放、是否音频中断/音画不同步、是否误退出 PiP、CPU/解码器是否持续占用；任一失败保留 logcat 与恢复日志。
5. 如真机出现特定 ROM 仍黑屏，先确认 logcat 中是否出现 `SURFACE_INVALID` 等待 → `RECOVERY L1..L5` 的升级链与最终 `FAILED explicit error`，再决定是否需要针对该机型启用 TextureView 渲染路径（当前版本未启用，未经验证不做全局替换）。

## 六、最终验收项对照（12 条）

| # | 验收要求 | 当前证据 | 真机状态 |
|---:|---|---|---|
| 1 | 进入 PiP 后画面持续正常 | PiP 状态机不停止解码/不切 `:no-video`；Turbo/libVLC 看门狗持续监控 Surface/帧；单测覆盖阶段流转 | **未真机验证** |
| 2 | 长时间播放不无故黑屏 | Surface 无效不再 return，等待重绑 + 五级恢复；`BlackScreenDetector` 单测 | **未真机验证** |
| 3 | 退出 PiP 后立即正常显示 | `onPipExiting` 重绑当前 Surface + 360/1100ms guard verify；不盲目 reopen | **未真机验证** |
| 4 | 进出 PiP 不重置进度 | 所有 reopen 使用 `resumePosition()/safeTime()`；Turbo 音频时钟独立并重定位视频源；单测/代码审查 | **未真机验证** |
| 5 | 音频不中断 | Turbo 恢复只重建视频 codec；libVLC 恢复路径保留媒体/音频，`unbindLayoutKeepOutput` 不停止音频；平台音频链路未真机验证 | **未真机验证** |
| 6 | 不出现音画不同步 | 重建视频解码器前按当前位置重新定位；libVLC `reopen` 按当前进度；未真机测量 | **未真机验证** |
| 7 | 不需要重开视频才能恢复 | 看门狗/verify 自动重绑、重建、降级、显式报错；单测覆盖恢复成功判定 | **未真机验证** |
| 8 | 四套 UI 全部正常 | 四套均接入共用 `DuVideoSurface`，PiP 中 `unbindLayoutKeepOutput`；编译通过 | **未真机验证** |
| 9 | Turbo 与 libVLC 两条路径均测试 | 代码两条路径均修改并编译；JVM 单测覆盖恢复策略/检测逻辑；未真机测试任一路径 | **未真机验证** |
| 10 | 多次进出 PiP 无累积故障 | `newPlaybackSession`/guard/`recoveryRunId` 防过期任务与并发；未真机连续 10 次验证 | **未真机验证** |
| 11 | 无持续高 CPU / 解码器泄漏 | Surface 无效时释放视频 codec、看门狗等待而非空转重建；`recoveryPolicy` 限频；`releaseVideoCodec` 释放旧 codec；未做真机 CPU/内存测量 | **未真机验证** |
| 12 | 不影响普通全屏/非全屏播放 | 非 PiP 生命周期保留 `setBackgroundSuspended` / `onHostResumed` 逻辑；Release 构建和现有 122 条 JVM 测试通过 | **未真机验证** |

**结论：代码修复、JVM 单测、Release 构建与签名验证已完成；真实设备 A–J 测试全部未执行，不能标注为已通过真机验收。**