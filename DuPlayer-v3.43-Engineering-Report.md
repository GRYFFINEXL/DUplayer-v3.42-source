# DuPlayer v3.43 Engineering & Build Report

## 1. Release Identification & Revision Alignment

| Item | Value |
|---|---|
| Repository | `GRYFFINEXL/DUplayer-v3.42-source` |
| Baseline Branch / Commit (untouched) | `main` @ `47e456427e7ad476e6dac514c56d61144734ea6a` (v3.42) |
| Delivery Branch / Commit | `fix/duplayer-v3.43` @ `159e10ce57a828e59ca759e434daca9ee759ed72` (v3.43) |
| Commit Summary | `Release DuPlayer v3.43: repair playback, UI, USB audio and extraction` |
| Files Changed | 84 total (`81 modified`, `3 added`, `+4,774 / -1,450` lines) |
| Source Archive | `DuPlayer-v3.43-Fixed-Source.zip` (generated via `git archive HEAD` from `159e10ce`) |
| Release APK | `DuPlayer-v3.43-Release.apk` (built from the identical working tree committed as `159e10ce`) |

All preserved baseline assets (`assets/disclaimer.html`, `assets/valentine.html`, `assets/splash*.html`), application ID (`com.duplayer.app`), and existing local settings / playback history storage schemas remain backward compatible.

---

## 2. Engineering Repairs by Task (Tasks 1–8)

### Task 1 — Liquid Glass State, Persistence, Toggle Synchronization & Lifecycle Recovery

#### Original Symptom
- Toggling Liquid Glass on/off or adjusting visual parameters could desynchronize across Classic, iOS, and NEO settings/player screens, revert after rapid taps, or fail to apply cleanly across recompositions.
- Returning from background or switching apps could leave Liquid Glass permanently downgraded or disabled because `onTrimMemory(TRIM_MEMORY_UI_HIDDEN)` permanently flipped the downgrade flag.

#### Verified Root Cause
1. Glass preferences were read through fragmented per-composable local collectors without a single process-wide optimistic state authority, causing race conditions during rapid toggles and inconsistent propagation across `GlassSurface`, `IosLiquidGlass`, `LiquidSurface`, and `com.kyant.backdrop` widgets.
2. `GlassMonitor` / `GlassCapabilities` treated `ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN` (level 20, dispatched on every normal backgrounding) as a critical memory downgrade and did not restore tier state cleanly upon foreground resume.
3. Backdrop layer capture and capability checks did not reactively expose `currentState` / `tierFlow`, so existing surfaces failed to recover once foregrounded.

#### Files Modified
- `Android/LumenPlayer/app/src/main/java/com/duplayer/app/ui/glass/GlassConfig.kt`
- `Android/LumenPlayer/app/src/main/java/com/duplayer/app/ui/glass/GlassMonitor.kt`
- `Android/LumenPlayer/app/src/main/java/com/duplayer/app/ui/glass/GlassBackdrop.kt`
- `Android/LumenPlayer/app/src/main/java/com/duplayer/app/ui/glass/GlassSurface.kt`
- `Android/LumenPlayer/app/src/main/java/com/duplayer/app/ui/liquidglass/LiquidSurface.kt`
- `Android/LumenPlayer/app/src/main/java/com/duplayer/app/ui/liquidglass/LiquidGlassContainer.kt`
- `Android/LumenPlayer/app/src/main/java/com/duplayer/app/ui/liquidglass/LiquidGlassLookSlider.kt`
- `Android/LumenPlayer/app/src/main/java/com/duplayer/app/ui/ios/IosLiquidGlass.kt`
- `Android/LumenPlayer/app/src/main/java/com/duplayer/app/ui/ios/IosGlass.kt`
- `Android/LumenPlayer/app/src/main/java/com/duplayer/app/ui/ios/IosTheme.kt`
- `Android/LumenPlayer/app/src/main/java/com/kyant/backdrop/catalog/components/LiquidToggle.kt`
- `Android/LumenPlayer/app/src/main/java/com/kyant/backdrop/catalog/components/LiquidSlider.kt`
- `Android/LumenPlayer/app/src/main/java/com/kyant/backdrop/catalog/components/LiquidBottomTabs.kt`
- `Android/LumenPlayer/app/src/main/res/values/liquid_glass_strings.xml`
- `Android/LumenPlayer/app/src/main/java/com/duplayer/app/MainActivity.kt`
- `Android/LumenPlayer/app/src/main/java/com/duplayer/app/ui/SettingsScreen.kt`
- `Android/LumenPlayer/app/src/main/java/com/duplayer/app/ui/ios/IosSettings.kt`
- `Android/LumenPlayer/app/src/main/java/com/duplayer/app/ui/neo/NeoSettings.kt`
- `Android/LumenPlayer/app/src/main/java/com/duplayer/app/ui/PlayerScreen.kt`

#### Technical Repair
- Introduced a process-singleton `GlassStateHolder` with optimistic in-memory `StateFlow` updates serialized via a coroutine `Mutex` to DataStore persistence, preventing stale overwrite races and clamping numeric visual parameters cleanly.
- Implemented `GlassTierPolicy` to explicitly ignore `TRIM_MEMORY_UI_HIDDEN` (level 20) and only downgrade tier on true critical pressure (`TRIM_MEMORY_RUNNING_CRITICAL = 15`, `TRIM_MEMORY_COMPLETE = 80`), paired with `GlassCapabilities.onForegroundResume()` clearing transient trim downgrade and emitting updated `tierFlow` / `currentState`.
- Wired `MainActivity` lifecycle hooks (`onStart`/`onResume`/`onTrimMemory`) and unified all glass wrappers (`GlassBackdrop`, `GlassSurface`, `LiquidSurface`, `IosLiquidGlass`, `IosGlass`, `LiquidGlassContainer`, `LiquidToggle`, `LiquidSlider`, `LiquidBottomTabs`) onto the single reactive state/tier authority.

#### Regression Risks
- Visual appearance changes under OFF mode or low-tier devices if fallback alpha/scrim deviates from v3.42.
- Repeated backdrop capture if tier changes trigger redundant allocations on low-end GPUs.

#### Test Cases
- `V343RegressionTest.task1_glass_trim_memory_never_degrades_on_background_ui_hidden`
- `V343RegressionTest.task1_glass_tier_evaluation_respects_api_ram_power_and_trim`
- `V343RegressionTest.task1_glass_state_holder_handles_rapid_toggles_and_clamping`

#### Actual Results & Remaining Limitations
- Automated JVM tests: **PASS** (3/3).
- Real GPU visual fidelity, backdrop shader behavior, and OFF-mode pixel drift comparison require a physical Android 12+ device (**BLOCKED** in sandbox).

---

### Task 2 — Smooth Scroll Auto-Collapse & Browsing Position Restoration

#### Original Symptom
- Bottom navigation bar and floating mini-player either failed to collapse cleanly on downward scroll, flickered on tiny touch jitter, or remained stuck collapsed after reaching list top.
- Navigating into playback, history, or switching tabs/folders lost the user's exact scroll anchor and reset lists back to index 0.

#### Verified Root Cause
1. Scroll direction detection lacked hysteresis and delta accumulation, causing micro-scroll jitter to toggle chrome visibility rapidly.
2. Scroll positions across media tabs (Video/Audio/Folders/History) and UI skins (`HomeScreen`, `IosHome`, `NeoHome`) were not persisted in a ViewModel-scoped anchor registry keyed by logical tab/folder slot and stable media key.

#### Files Modified
- `Android/LumenPlayer/app/src/main/java/com/duplayer/app/ui/HomeNavigationState.kt` *(new)*
- `Android/LumenPlayer/app/src/main/java/com/duplayer/app/viewmodel/PlayerViewModel.kt`
- `Android/LumenPlayer/app/src/main/java/com/duplayer/app/data/SettingsStore.kt`
- `Android/LumenPlayer/app/src/main/java/com/duplayer/app/ui/HomeScreen.kt`
- `Android/LumenPlayer/app/src/main/java/com/duplayer/app/ui/ios/IosHome.kt`
- `Android/LumenPlayer/app/src/main/java/com/duplayer/app/ui/neo/NeoHome.kt`
- `Android/LumenPlayer/app/src/main/java/com/duplayer/app/ui/liquidglass/LiquidGlassTabBar.kt`
- `Android/LumenPlayer/app/src/main/java/com/duplayer/app/ui/MiniPlayerBar.kt`
- `Android/LumenPlayer/app/src/main/java/com/duplayer/app/ui/HistoryScreen.kt`
- `Android/LumenPlayer/app/src/main/java/com/duplayer/app/MainActivity.kt`

#### Technical Repair
- Created `HomeNavigationState.kt` with:
  - `ScrollCollapseTracker`: thresholded directional accumulator with jitter filtering, immediate expand at top-of-list, and monotonic collapse/expand transitions.
  - `BrowsingPositionRegistry` & `ScrollAnchor`: slot-isolated (`tab`/`folder`/`skin`) anchor storage recording `firstVisibleItemIndex`, `firstVisibleItemScrollOffset`, and `mediaStableKey(item)` with stale-list bounds guards so removed items fall back safely without throwing or jumping to 0.
- Integrated `ScrollCollapseTracker` and `BrowsingPositionRegistry` across `PlayerViewModel`, `HomeScreen`, `IosHome`, `NeoHome`, `HistoryScreen`, `LiquidGlassTabBar`, and `MiniPlayerBar`.

#### Regression Risks
- Fast flings or dynamic folder filtering could overshoot saved offsets if key lookup is not clamped to current list size.
- Bottom padding overlap if mini-player and bottom tab bar animate independently.

#### Test Cases
- `V343RegressionTest.task2_scroll_collapse_tracker_direction_and_jitter_filtering`
- `V343RegressionTest.task2_browsing_position_registry_isolates_slots_and_guards_stale_restore`

#### Actual Results & Remaining Limitations
- Automated JVM tests: **PASS** (2/2).
- Real touch-fling smoothness and 60/120Hz frame pacing require physical device verification (**BLOCKED**).

---

### Task 3 — Playback Resume Prompt & Position Persistence

#### Original Symptom
- Resuming audio/video files with inaccurate MediaStore durations (e.g., MP3 VBR or spliced files reporting 0 ms or a few seconds) falsely treated saved positions as "already near end" and restarted from `00:00`.
- Users lacked a clear non-blocking resume prompt / "Restart from beginning" affordance, or dismissing a resume UI risked clearing saved history/positions.

#### Verified Root Cause
1. Resume eligibility compared saved position against `MediaStore` `item.duration` instead of authoritative engine duration (`VlcEngine` / playback history duration), violating the project invariant documented in `AGENTS.md`.
2. Player surfaces across Classic, iOS, NEO, and Fluid skins lacked a unified resume banner component wired to `MainActivity` / `VlcEngine` with non-destructive dismissal.

#### Files Modified
- `Android/LumenPlayer/app/src/main/java/com/duplayer/app/ui/ResumePromptBanner.kt` *(new)*
- `Android/LumenPlayer/app/src/main/java/com/duplayer/app/MainActivity.kt`
- `Android/LumenPlayer/app/src/main/java/com/duplayer/app/player/VlcEngine.kt`
- `Android/LumenPlayer/app/src/main/java/com/duplayer/app/ui/PlayerScreen.kt`
- `Android/LumenPlayer/app/src/main/java/com/duplayer/app/ui/ios/IosPlayer.kt`
- `Android/LumenPlayer/app/src/main/java/com/duplayer/app/ui/neo/NeoPlayer.kt`
- `Android/LumenPlayer/app/src/main/java/com/duplayer/app/ui/fluid/FluidPlayer.kt`
- `Android/LumenPlayer/app/src/main/java/com/duplayer/app/ui/SettingsScreen.kt`
- `Android/LumenPlayer/app/src/main/java/com/duplayer/app/ui/ios/IosSettings.kt`
- `Android/LumenPlayer/app/src/main/java/com/duplayer/app/ui/neo/NeoSettings.kt`

#### Technical Repair
- Added `ResumePromptBanner.kt` (`ResumePromptState.createIfEligible(...)`), which strictly uses real playback engine / verified duration (falling back cleanly when engine duration is still unknown/0 rather than rejecting based on bad `MediaStore` duration) and provides explicit **Continue** / **Restart** / auto-dismiss behavior without wiping persisted position or history on dismiss.
- Wired resume prompt state, settings preference synchronization, and `VlcEngine` position continuity across Classic, iOS, NEO, and Fluid player screens and settings pages.

#### Regression Risks
- Premature dismissal or overlapping toast/overlay banners on narrow landscape displays.

#### Test Cases
- `V343RegressionTest.task3_resume_prompt_uses_engine_duration_not_unreliable_mediastore_duration`
- Existing `PlaybackRecoveryTest` (28 tests covering `resumePosition`, `playSeq`, and reopen continuity)

#### Actual Results & Remaining Limitations
- Automated JVM tests: **PASS**.
- Real VBR MP3 and long-video resume UX checks require physical device execution (**BLOCKED**).

---

### Tasks 4 & 5 — Glass Layering Coverage & iOS / Classic Player Control Wiring

#### Original Symptom
- Several player controls, sheets, overlays, and iOS settings sections had missing or broken glass layering, transparent/unreadable dialogs (`DecoderPickerDialog`), or control overlap in portrait/landscape modes.
- In `IosPlayer` and `PlayerScreen`, several callbacks had subtle defects: swipe-seek division/clamp hazards on zero duration, fullscreen icon toggle desync, missing `BackHandler` in iOS player overlays, subtitle picker running on main thread or failing silently when Turbo engine was active, playback speed not persisting via `saveSpeed`, and USB audio settings missing from iOS Settings `domain == 5`.

#### Verified Root Cause
1. `IosPlayer.kt` lacked `BackHandler` for open sheets/overlays, ran subtitle/audio file pickers without offloading IO, had overlapping top/bottom control bars across aspect ratios, lacked swipe-seek parity, rendered `DecoderPickerDialog` without legible surface contrast, did not refresh subtitle list (`subRefresh`) or persist speed (`saveSpeed`), and did not reflect `isFullscreen` state on its toggle icon.
2. `PlayerScreen.kt` lacked zero-duration guarding on horizontal swipe-seek, needed `displayCutoutPadding` and `PlayerPanel` scrim + `audioStageGlass` layering, and needed `subRefresh`/`saveSpeed` alignment.
3. `VlcEngine.kt` did not fall back silently from Turbo kernel (which lacks subtitle rendering) to LibVLC when the user enabled, selected, or imported subtitles.
4. `IosSettings.kt` had a backdrop layering bug and omitted the `UsbExclusiveSection` inside the playback/audio domain (`domain == 5`).

#### Files Modified
- `Android/LumenPlayer/app/src/main/java/com/duplayer/app/ui/PlayerScreen.kt`
- `Android/LumenPlayer/app/src/main/java/com/duplayer/app/ui/ios/IosPlayer.kt`
- `Android/LumenPlayer/app/src/main/java/com/duplayer/app/ui/ios/IosSettings.kt`
- `Android/LumenPlayer/app/src/main/java/com/duplayer/app/ui/HomeScreen.kt`
- `Android/LumenPlayer/app/src/main/java/com/duplayer/app/ui/HistoryScreen.kt`
- `Android/LumenPlayer/app/src/main/java/com/duplayer/app/ui/AboutOverlay.kt`
- `Android/LumenPlayer/app/src/main/java/com/duplayer/app/ui/MediaInfoScreen.kt`
- `Android/LumenPlayer/app/src/main/java/com/duplayer/app/player/VlcEngine.kt`

#### Technical Repair
- Repaired `IosPlayer.kt`: fixed portrait/landscape control layout overlap, wired `isFullscreen` state and icon toggle, added `BackHandler` for active overlays, moved subtitle/SAF IO off the main thread, added swipe-seek with zero-duration guard, fixed `DecoderPickerDialog` readability, and wired `subRefresh` + `saveSpeed`.
- Repaired `PlayerScreen.kt`: guarded swipe-seek against `duration <= 0`, added `audioStageGlass`, `isFullscreen` toggle parity, `displayCutoutPadding`, `PlayerPanel` scrim, `subRefresh`, and `saveSpeed`.
- Added automatic silent Turbo → LibVLC fallback in `VlcEngine.kt` whenever subtitles are enabled, selected, or added via SAF, preserving `key(mirror)` and surface lifecycle invariants.
- Fixed glass scrim/backdrop layering in `IosSettings.kt` (including exposing `UsbExclusiveSection` inside `domain == 5`), `HomeScreen.kt`, `HistoryScreen.kt`, `AboutOverlay.kt`, and `MediaInfoScreen.kt`.

#### Regression Risks
- Visual density differences on very small screens (< 360dp width) or foldable aspect ratios.
- Turbo → LibVLC fallback briefly pauses playback during kernel switch while re-binding the `VLCVideoLayout`.

#### Test Cases
- Verified compilation under both Debug and Release (R8) builds and `PlaybackRecoveryTest` (28 tests).
- Static UI callback/layout audit completed across all 4 skins.

#### Actual Results & Remaining Limitations
- Build & JVM unit tests: **PASS**.
- Real touch interaction, cutout margins, SAF subtitle round-trip, and skin visual QA require a physical Android device (**BLOCKED**).

---

### Task 6 — Lifecycle, PiP, Turbo Core, Memory Leaks & Stability Fixes

#### Original Symptom
- Exiting Picture-in-Picture (PiP) could deadlock in `EXITING_PIP` state if the surface generation changed mid-transition, leaving video stuck or black.
- Switching mirror / TextureView under Turbo kernel risked native use-after-free on a detached `Surface`.
- Returning to player after detach could fail to restart the Turbo watchdog.
- USB audio progress callbacks wrote `time` into `VlcEngine._state` at 5 Hz, triggering unnecessary full-screen Compose recomposition (violating `AGENTS.md` §8.2 rule #1).
- `MediaNotification` held a strong `Activity` context reference; `OnlineScreens` leaked Bilibili `WebView` instances and lost error state on recomposition; `UsbExclusiveController.shutdown()` could block the main thread and wipe user's `isExclusiveEnabled` toggle.

#### Verified Root Cause
1. `VlcEngine.kt`: `EXITING_PIP` transition guard dropped completion when `surfaceGen` incremented during PiP resize; `TurboCore` lacked a synchronous `onDetached` surface release handshake; `attach(layout)` did not restart Turbo watchdog; `release()` did not clear `mainHandler` callbacks; USB `onProgress` mutated `_state.value.time` at 5 Hz.
2. `TurboCore.kt`: `AudioTrack` lifecycle lacked a dedicated lock (`audioTrackLock`), command loop spun with busy `Thread.sleep`, `aCodec` leaked on `configure()` failure, and `feedAudio()` did not clamp negative/pre-roll PTS values.
3. `MediaGuard.kt`: Lossless audio formats supported by LibVLC could be misclassified when container metadata was empty.
4. `MediaNotification.kt`: Stored `Activity` instead of `applicationContext`.
5. `OnlineScreens.kt`: `mainFailed` was recreated outside `remember`, `WebView` did not reset cleanly on `webEpoch`, and Bilibili `WebView` lacked `onRelease` cleanup (`stopLoading`/`destroy`).
6. `UsbExclusiveController.kt`: Shutdown ran synchronously on caller thread and overwrote `isExclusiveEnabled = false`.

#### Files Modified
- `Android/LumenPlayer/app/src/main/java/com/duplayer/app/player/VlcEngine.kt`
- `Android/LumenPlayer/app/src/main/java/com/duplayer/app/player/turbo/TurboCore.kt`
- `Android/LumenPlayer/app/src/main/java/com/duplayer/app/MainActivity.kt`
- `Android/LumenPlayer/app/src/main/java/com/duplayer/app/player/MediaGuard.kt`
- `Android/LumenPlayer/app/src/main/java/com/duplayer/app/player/MediaNotification.kt`
- `Android/LumenPlayer/app/src/main/java/com/duplayer/app/ui/online/OnlineScreens.kt`
- `Android/LumenPlayer/app/src/main/java/com/duplayer/app/usb/UsbExclusiveController.kt`

#### Technical Repair
- Fixed `VlcEngine` PiP exit state machine (`EXITING_PIP` settles cleanly across `surfaceGen` changes) and added `MainActivity.reconcilePipState()`.
- Added `TurboCore.setSurface(..., onDetached)` handshake, `audioTrackLock`, `commands.poll(50L)` replacing busy-sleep, `aCodec` cleanup on configure exception, and `feedAudio` pre-roll PTS clamp.
- Restarted Turbo watchdog on `VlcEngine.attach(layout)`, cleared `mainHandler.removeCallbacksAndMessages(null)` in `release()`, and stopped writing USB `time` into `_state` at 5 Hz.
- Expanded `MediaGuard` with explicit LibVLC lossless audio extension allowlist + non-empty container fallback.
- Bound `MediaNotification` to `applicationContext`.
- Fixed `OnlineScreens` with `remember { mutableStateOf(false) }` for `mainFailed`, `key(webEpoch)` on `WebView`, and `onRelease` destruction for Bilibili `WebView`.
- Offloaded `UsbExclusiveController` teardown to a dedicated background thread (`"du-usb-shutdown"`) while preserving the user's `isExclusiveEnabled` preference.

#### Regression Risks
- Background USB teardown races if user immediately re-enables exclusive mode during shutdown (mitigated via native `lifecycleMutex_` in Task 7).

#### Test Cases
- `V343RegressionTest.task6_pip_exit_settles_cleanly_even_after_surface_generation_changes`
- `PlaybackRecoveryTest` (28 tests)

#### Actual Results & Remaining Limitations
- Automated JVM tests: **PASS** (29/29).
- Extended PiP (10s+ stability), hot background/foreground transitions, and LeakCanary/heap profiling require physical Android execution (**BLOCKED**).

---

### Task 7 — USB Exclusive Audio Engine (C++ Native & Kotlin Pipeline)

#### Original Symptom
- USB Direct, AAudio Exclusive, API 34 Bit-Perfect, and DSD/DoP paths contained protocol, memory-safety, framing, and status-reporting defects:
  - UAC2 control requests used incorrect request codes instead of USB Audio Class 2.0 Table A-14 (`GET_CUR=0x01`, `GET_RANGE=0x02`).
  - Descriptor parsing did not properly handle multi-configuration devices, read/write Feature Unit volume/mute controls, High-Speed `wMaxPacketSize` transaction multipliers, or explicit feedback endpoint usage.
  - DSD packing lacked `DSD_U32_BE` and proper DoP `0x69` silence bytes during pause/underrun.
  - SPSC ring buffer, USB URB reaping, JNI callback lifecycle, and AAudio stream pause/write locking had concurrency and bounds-safety hazards.
  - Audio sources (`DffSource`, `WavPcmSource`, `ResamplingPcmSource`, `MediaCodecPcmSource`) and backends (`Api34BitPerfectBackend`, `AudioTrackHiResBackend`, `UsbExclusiveAudioEngine`) could misreport output modes or mis-negotiate sample rates/formats.

#### Verified Root Cause
Audited every C++ and Kotlin file in `usb-exclusive-audio` and `app/.../usb/`:
1. `usb_direct_engine.cpp`: UAC2 request codes, missing per-channel volume/mute control, non-lock-free flush, unaligned frame reads/writes, missing DoP `0x69` silence on pause/underrun, incomplete URB reaping on disconnect/error, and unprotected lifecycle transitions (`lifecycleMutex_`).
2. `uac_descriptor_parser.cpp`: Single-config assumption, incomplete FU control bitmap check, HS `maxPacketSize` bitmasking omission, and missing feedback endpoint usage parsing.
3. `dsd_packer.cpp/.h`: Missing `DSD_U32_BE` packing path and zeroed (instead of `0x69` DSD silence) DoP fill causing clicks/pops on pause/underrun.
4. `spsc_ring_buffer.h`: Atomic memory-order and wrap-around framing hardening required.
5. `aaudio_exclusive_engine.cpp/.h`: Missing format validation, missing wait-for-paused synchronization, and shared lock contention between stream lifecycle and audio writes.
6. `jni_bridge.cpp`: Unsynchronized `JniCallbackRef` teardown and missing array/buffer bounds validation.
7. Kotlin sources & backends: Frame/header edge cases in `DffSource` / `WavPcmSource` / `ResamplingPcmSource` / `MediaCodecPcmSource`, truthful output mode distinction across `Api34BitPerfectBackend`, `AudioTrackHiResBackend`, `UsbExclusiveAudioEngine`, `UsbPlaybackSession`, and `UsbExclusiveSection`.

#### Files Modified
- `Android/LumenPlayer/usb-exclusive-audio/build.gradle.kts`
- `Android/LumenPlayer/usb-exclusive-audio/src/main/cpp/common/spsc_ring_buffer.h`
- `Android/LumenPlayer/usb-exclusive-audio/src/main/cpp/common/dsd_packer.h`
- `Android/LumenPlayer/usb-exclusive-audio/src/main/cpp/common/dsd_packer.cpp`
- `Android/LumenPlayer/usb-exclusive-audio/src/main/cpp/usb/uac_descriptor_parser.cpp`
- `Android/LumenPlayer/usb-exclusive-audio/src/main/cpp/usb/usb_direct_engine.h`
- `Android/LumenPlayer/usb-exclusive-audio/src/main/cpp/usb/usb_direct_engine.cpp`
- `Android/LumenPlayer/usb-exclusive-audio/src/main/cpp/aaudio/aaudio_exclusive_engine.h`
- `Android/LumenPlayer/usb-exclusive-audio/src/main/cpp/aaudio/aaudio_exclusive_engine.cpp`
- `Android/LumenPlayer/usb-exclusive-audio/src/main/cpp/jni_bridge.cpp`
- `Android/LumenPlayer/usb-exclusive-audio/tests/host_unit_tests.cpp`
- `Android/LumenPlayer/usb-exclusive-audio/src/main/kotlin/com/musicplayer/usbexclusive/backend/Api34BitPerfectBackend.kt`
- `Android/LumenPlayer/usb-exclusive-audio/src/main/kotlin/com/musicplayer/usbexclusive/backend/AudioTrackHiResBackend.kt`
- `Android/LumenPlayer/usb-exclusive-audio/src/main/kotlin/com/musicplayer/usbexclusive/engine/UsbExclusiveAudioEngine.kt`
- `Android/LumenPlayer/usb-exclusive-audio/src/main/kotlin/com/musicplayer/usbexclusive/source/DffSource.kt`
- `Android/LumenPlayer/usb-exclusive-audio/src/main/kotlin/com/musicplayer/usbexclusive/source/WavPcmSource.kt`
- `Android/LumenPlayer/usb-exclusive-audio/src/main/kotlin/com/musicplayer/usbexclusive/source/ResamplingPcmSource.kt`
- `Android/LumenPlayer/usb-exclusive-audio/src/main/kotlin/com/musicplayer/usbexclusive/source/MediaCodecPcmSource.kt`
- `Android/LumenPlayer/app/src/main/java/com/duplayer/app/usb/UsbPlaybackSession.kt`
- `Android/LumenPlayer/app/src/main/java/com/duplayer/app/ui/UsbExclusiveSection.kt`
- `Android/LumenPlayer/app/src/main/java/com/duplayer/app/player/VlcEngine.kt`

#### Technical Repair
- **C++ Native (`libusb_exclusive_audio.so`):**
  - Hardened `spsc_ring_buffer.h` acquire/release semantics and capacity clamping.
  - Added `DSD_U32_BE` native DSD packing and valid DoP `0x69` silence frames in `dsd_packer.cpp/.h`.
  - Repaired `uac_descriptor_parser.cpp` for multi-configuration descriptors, RW Feature Unit controls, HS `wMaxPacketSize` multiplier decoding, and explicit isochronous feedback endpoint detection.
  - Fixed `usb_direct_engine.cpp/.h`: UAC2 Table A-14 `GET_CUR=0x01`/`GET_RANGE=0x02`, per-channel hardware volume/mute, lock-free ring flush, frame-aligned writes/reads, DoP `0x69` silence on pause/underrun, disconnect/error checks, complete URB reaping on shutdown, and `lifecycleMutex_`.
  - Fixed `aaudio_exclusive_engine.cpp/.h`: format validation, deterministic wait-for-paused barrier, and separate `writeMutex_`.
  - Secured `jni_bridge.cpp`: mutex-guarded `JniCallbackRef` and strict JNI buffer length/offset bounds checks.
  - Expanded `tests/host_unit_tests.cpp` and compiled cleanly with `g++ -std=c++17 -Wall -Wextra` (0 warnings).
- **Kotlin Pipeline & UI:**
  - Repaired `DffSource`, `WavPcmSource`, `ResamplingPcmSource`, and `MediaCodecPcmSource` header/EOS/framing edge cases.
  - Enforced truthful output mode reporting across `Api34BitPerfectBackend`, `AudioTrackHiResBackend`, `UsbExclusiveAudioEngine`, `UsbPlaybackSession`, and `UsbExclusiveSection` (distinguishing Android System Audio, AAudio Exclusive, API 34 Bit-Perfect, USB Direct, Hi-Res PCM, Native DSD, and DoP; never labeling ordinary `AudioTrack` as USB Exclusive or Bit-Perfect).

#### Regression Risks
- Device-specific USB DAC firmware quirks (non-compliant UAC1/UAC2 descriptors, clock-source selectors, or Android vendor USB host kernel patches) cannot be discovered without real hardware testing.

#### Test Cases
- C++ host unit tests (`tests/host_unit_tests.cpp`): `testBitReverseAndDoP32`, `testNativeDsd32`, `testSpscRingBuffer`, `testUac2DescriptorParser`, `testUac1DescriptorParser` (5/5 **PASS**).
- JVM regression tests: `SafeVolumeRegressionTest` (9 tests), `UsbExclusiveFixRegressionTest` (6 tests), `UsbdacIntegrationRegressionTest` (7 tests) — 22/22 **PASS**.
- NDK CMake ARM64 cross-compilation (`libusb_exclusive_audio.so` packaged in Release APK) — **PASS**.

#### Actual Results & Remaining Limitations
- Host C++ unit tests, JVM tests, and ARM64 NDK build: **PASS**.
- **CRITICAL LIMITATION:** No physical Android device or physical USB DAC hardware exists in this Linux VM environment. Real USB Direct streaming, AAudio Exclusive negotiation, API 34 bit-perfect verification, Native DSD / DoP lock on DAC display, hot-unplug/replug, and glitch-free endurance are **BLOCKED** and NOT claimed as hardware-verified.

---

### Task 8 — YouTube, X/Twitter, Instagram Extraction, Proxy Routing, Optional Auth & Playback Handoff

#### Original Symptom
- YouTube, X/Twitter, and Instagram extraction/playback failed or degraded under Android TUN VPN, IPv6/SOCKS5 proxies, expired CDN URLs, or platform HTML/client changes.
- Proxy credentials could leak in status JSON or error logs; IPv6 proxy URLs lacked brackets; Clash SOCKS port `7891` was misclassified under `HTTP_FIRST`.
- Cookie scoping failed for `mobile.*` hosts and 2-level public suffixes (`.co.uk`, `.com.cn`, `.co.jp`), and `CookieVault` only held a single site's cookies instead of multi-site storage.
- `CandidateProbe.HeaderClassifier` had an out-of-bounds read on 188-byte payloads and misclassified JPEG/MP3/ADTS as `MPEG_TS`.
- `YtDlpJson` did not filter `has_drm=true` and paired incompatible container audio streams; `ManifestCompiler` lost `audioHeaders`/`audioMime`/`vcodec`/`acodec` on merge and did not demote 403/5xx-failed candidates below healthy ones; `ManifestJson` leaked raw upstream CDN `backups` URLs (bypassing local proxy/headers).
- X single-video syndication returned `gallery` instead of `video` with variants; Instagram failed on `/<user>/(p|reel|reels|tv)/<code>`, `instagr.am`, and `/share/` URLs, and could silently return a fake cover-only gallery when video extraction failed behind a login wall.
- `LumenServer` lacked session/media cache eviction, URL expiry detection (`expire=`/`expires=`/`deadline=`/hex `oe=`), forced re-extraction on refresh, and proper WebView `switchVariant` position preservation.

#### Verified Root Cause
1. Audited `youtubedl-android:0.18.1` bytecode (`YoutubeDL.executeImpl`) and confirmed `--js-runtimes quickjs:<nativeLibraryDir>/libqjs.so` is auto-injected and bundled `res/raw/ytdlp` (`2026.12.12`) ships `yt_dlp_ejs` (6 files) and 15 `INNERTUBE_CLIENTS`. However, `ManifestBridge` only scanned a small window for `INNERTUBE_CLIENTS`, did not pass explicit `--proxy ""` in direct/TUN mode (allowing inherited env proxies to hijack TUN routes), passed `--no-warnings` (suppressing diagnostic EJS/client warnings), lacked subprocess timeout watchdog (`scheduleKill`), and `YtDlpEngine` dropped `rawDetail` so SSL/IPv6 failover never fired.
2. `ProxyPath.kt` placed port `7891` (Clash SOCKS) in `HTTP_FIRST`, and `YouTubeClients.PREFERENCE` needed prioritization of `tv_samsung`, `tv_downgraded`, `tv`, `web_safari`, `android_vr` while maintaining fallback ordering.
3. `NetworkProxy.kt` omitted IPv6 `[host]` brackets, registered an unscoped global `Authenticator`, and exposed raw `custom_url` / `ytdlp_proxy` credentials in `statusJson()`.
4. `CookieScope.kt` and `CookieVault.kt` lacked `mobile.` stripping, multi-label public suffix handling, and encrypted multi-site storage.
5. `FallbackExtractors.kt`, `MediaCarouselExtractor.kt`, and `LumenExtractors.kt` had the X single-video classification bug, narrow Instagram shortcode regex, missing login-wall / poster-only guards, missing YouTube Innertube `hlsManifestUrl` livestream extraction, Xiaohongshu motion-only classification bug, unbounded Bilibili WBI key cache, and `SESSDATA` cookie leakage on `b23.tv` redirects.
6. `LumenServer.kt` and `assets/lumen/static/app.js` / `index.html` lacked URL expiry checks, `force` reparse, case-insensitive/cross-site `Authorization` stripping, `#EXTM3U` content-based HLS detection, multi-site cookie management UI, and Media3 position preservation in `switchVariant`.

#### Files Modified
- `Android/LumenPlayer/app/src/main/java/com/duplayer/app/data/CookieScope.kt`
- `Android/LumenPlayer/app/src/main/java/com/duplayer/app/data/CookieVault.kt`
- `Android/LumenPlayer/app/src/main/java/com/duplayer/app/data/NetworkProxy.kt`
- `Android/LumenPlayer/app/src/main/java/com/duplayer/app/data/manifest/ProxyPath.kt`
- `Android/LumenPlayer/app/src/main/java/com/duplayer/app/data/manifest/CandidateProbe.kt`
- `Android/LumenPlayer/app/src/main/java/com/duplayer/app/data/manifest/MediaManifest.kt`
- `Android/LumenPlayer/app/src/main/java/com/duplayer/app/data/manifest/YtDlpJson.kt`
- `Android/LumenPlayer/app/src/main/java/com/duplayer/app/data/manifest/ManifestCompiler.kt`
- `Android/LumenPlayer/app/src/main/java/com/duplayer/app/data/manifest/ManifestJson.kt`
- `Android/LumenPlayer/app/src/main/java/com/duplayer/app/data/ManifestBridge.kt`
- `Android/LumenPlayer/app/src/main/java/com/duplayer/app/data/YtDlpEngine.kt`
- `Android/LumenPlayer/app/src/main/java/com/duplayer/app/data/YtDlpPackaging.kt`
- `Android/LumenPlayer/app/src/main/java/com/duplayer/app/data/YtDlpUpdater.kt`
- `Android/LumenPlayer/app/src/main/java/com/duplayer/app/data/FallbackExtractors.kt`
- `Android/LumenPlayer/app/src/main/java/com/duplayer/app/data/MediaCarouselExtractor.kt`
- `Android/LumenPlayer/app/src/main/java/com/duplayer/app/data/LumenExtractors.kt`
- `Android/LumenPlayer/app/src/main/java/com/duplayer/app/data/LumenServer.kt`
- `Android/LumenPlayer/app/src/main/assets/lumen/index.html`
- `Android/LumenPlayer/app/src/main/assets/lumen/static/app.js`

#### Technical Repair
- **Proxy & Credential Hygiene:** Fixed IPv6 bracket formatting (`formatHost`) across all proxy helpers; scoped `Authenticator` to matching proxy host/port; masked credentials in `statusJson()` and `cleanError()` (including `socks[45]h?://`); moved port `7891` to `SOCKS_FIRST`; passed explicit `--proxy ""` for direct/TUN routes; preserved masked `custom_url` on proxy save in `LumenServer`.
- **Optional Multi-Site Auth (`CookieVault` / `CookieScope` / UI):** Upgraded `CookieVault` to synchronized encrypted v2 JSON multi-site vault (`{"v":2,"sites":{...}}`) with backward-compatible legacy read, atomic writes, per-site list/clear, `/api/cookies` endpoints, and optional Cookies panel in `assets/lumen/index.html` + `app.js`. Fixed `CookieScope` for `mobile.` and 2-level public suffixes.
- **yt-dlp, EJS & Manifest Pipeline:** Atomic binary replacement (`Files.move`), exposed `withReadLock` & `scheduleKill` timeout watchdog, `--no-playlist` for single-video YouTube watch URLs, preserved `rawDetail` in `ExtractException`, fast-failed `NO_VIDEO_IN_POST`, supported PEP 508 (`>=`/`~=`/`==`) + PyPI fallback for `yt-dlp-ejs`, expanded `INNERTUBE_CLIENTS` scan window to 80 KB, filtered `has_drm=true`, enforced container-matched DASH audio pairing (MP4→M4A/AAC, WebM→Opus/WebM) preserving `acodec`/`audioMime`/`audioHeaders`, demoted failed probes (403/5xx/timeout) below healthy candidates, removed raw upstream CDN `backups` leak from `ManifestJson`, and fixed `HeaderClassifier` bounds & JPEG/MP3/TS classification.
- **Independent Fallback Extractors & Domestic Preservation:** Fixed X single-video syndication (`kind="video"` with variants); broadened Instagram shortcode regex (`/<user>/(p|reel|reels|tv)/`, `instagr.am`, `/share/`) and guarded against login-wall / fake cover-only gallery false positives; added YouTube Innertube `hlsManifestUrl` livestream support; preserved Douyin `embed` fallback in `applyManifest()` and `completeAndMerge()`; fixed Xiaohongshu motion-only video classification; added 6-hour TTL to Bilibili WBI keys and prevented `SESSDATA` leakage on `b23.tv` redirects.
- **Local Server & WebView Player (`LumenServer` / `app.js`):** Added TTL cache eviction (`evictExpired()`), signed URL expiry detection (`isUrlExpired()`), `force: true` re-extraction, cross-site `Authorization` stripping + terminal `404`/`410` fast stop, content-based `#EXTM3U` HLS detection, and fixed `switchVariant` position preservation + `variant.audio_mime` forwarding to Media3.

#### Regression Risks
- Upstream YouTube/X/Instagram API, challenge-solver, or anti-bot changes can alter extraction behavior independently of client code.
- Cookie-authenticated sessions expire per platform policy and cannot bypass DRM, paid tiers, private-account permissions, or regional blocks.

#### Test Cases
- `V343RegressionTest`: 11 deterministic unit tests covering `CookieScope`, `NetworkProxy`, `ProxyPath`, `HeaderClassifier`, `YtDlpJson`, `ManifestCompiler`, `ManifestJson`, `YtDlpEngine`, `YtDlpPackaging`, `FallbackExtractors`, `MediaCarouselExtractor`, `LumenExtractors`, and `LumenServer.isUrlExpired`.
- Existing suites: `BiliCookiesTest` (3), `CookieScopeTest` (4), `FallbackExtractorsTest` (9), `V337RegressionTest` (7), `YtDlpPackagingTest` (5), `YtDlpParserTest` (19), `ManifestCoreTest` (26), `V335BiliAndJsonTest` (3), `V336ProbeResilienceTest` (5) — 77/77 **PASS** (88/88 including new Task 8 tests).
- JavaScript syntax validation: `node --check Android/LumenPlayer/app/src/main/assets/lumen/static/app.js` — **PASS**.

#### Actual Results & Remaining Limitations
- Deterministic JVM unit tests & JS syntax check: **PASS**.
- **CRITICAL LIMITATION:** Live end-to-end network extraction and real CDN playback on YouTube, X/Twitter, Instagram, Bilibili, Douyin, and Xiaohongshu (over Direct, Android TUN VPN, HTTP, and SOCKS5 proxies) were **NOT EXECUTED / BLOCKED** in this sandboxed Linux VM without a physical Android device, VPN exit, or live platform accounts.

---

### Build & Configuration Hardening (Supporting Deliverables)

- `.gitignore`: Added `keystore.properties` and `**/.kotlin/` to prevent committing local signing config or Kotlin incremental caches.
- `Android/LumenPlayer/app/build.gradle.kts`: Bumped `versionCode = 43`, `versionName = "3.43"`; removed hardcoded `"duplayer2026"` keystore password and wired signing strictly through environment variables (`DUPLAYER_STORE_FILE`, `DUPLAYER_STORE_PASSWORD`, `DUPLAYER_KEY_ALIAS`, `DUPLAYER_KEY_PASSWORD`) or gitignored `keystore.properties`.
- `Android/LumenPlayer/app/proguard-rules.pro`: Added explicit `@android.webkit.JavascriptInterface` keep rule so R8 never strips WebView bridge methods.
- `build_apk.sh`: Updated release script defaults to v3.43 without embedded credentials.
- `Android/LumenPlayer/app/src/test/java/com/duplayer/app/V343RegressionTest.kt` *(new)*: Added 18 regression unit tests covering Tasks 1, 2, 3, 6, and 8.

---

## 3. Verified Build & Packaging Report

### 3.1 Toolchain & SDK Versions

| Component | Verified Version |
|---|---|
| Operating System (Build Host) | Ubuntu 24.04 Linux (`x86_64`) |
| JDK Version | OpenJDK `17.0.21.1` (`build 17.0.21.1+2-1-24.04.1-Ubuntu`, `/usr/lib/jvm/java-17-openjdk-amd64`) |
| Gradle Version | `8.13` (`gradle-8.13-bin.zip` via project wrapper) |
| Android Gradle Plugin (AGP) | `8.13.2` |
| Kotlin & Compose Compiler Plugin | `2.3.0` |
| Jetpack Compose BOM | `2025.12.00` (`io.github.kyant0:backdrop:1.0.3`) |
| Android SDK (`compileSdk` / `targetSdk` / `minSdk`) | `36` / `34` / `31` (Android 12+) |
| Android Build Tools | `35.0.0` |
| Android NDK | `25.2.9519653` |
| CMake | `3.22.1` |

### 3.2 Build Execution

- **Build Command:**
  ```bash
  JAVA_HOME=/usr/lib/jvm/java-17-openjdk-amd64 \
  DUPLAYER_STORE_FILE=/tmp/duplayer-v343-sign.jks \
  DUPLAYER_STORE_PASSWORD="<ephemeral>" \
  DUPLAYER_KEY_ALIAS="duplayer" \
  DUPLAYER_KEY_PASSWORD="<ephemeral>" \
  ./gradlew --init-script /tmp/gcs-maven-mirror.gradle \
    clean :app:testDebugUnitTest :app:testReleaseUnitTest :app:assembleRelease
  ```
  *(Note: `--init-script /tmp/gcs-maven-mirror.gradle` routed Maven Central artifact downloads through Google's Maven Central mirror to bypass upstream HTTP 429 rate limits; no source or dependency versions were altered. The ephemeral keystore was deleted immediately after signing.)*
- **Build Status:** **BUILD SUCCESSFUL** (clean build + Debug/Release unit tests + R8 minification + CMake NDK native build + `lintVitalAnalyzeRelease` + APK signing).

### 3.3 Release APK Static Verification (`DuPlayer-v3.43-Release.apk`)

> [!IMPORTANT]
> The checks below represent **static APK verification** (`aapt2`, `zipalign`, `apksigner`, archive inspection). Physical Android device installation (`adb install`) was **BLOCKED** due to no physical Android device in the remote VM.

| Metric / Check | Verified Result |
|---|---|
| File Name | `DuPlayer-v3.43-Release.apk` |
| File Size | `51,831,870 bytes` (`49.43 MiB`) |
| SHA-256 | `5ae6bd340f4e57622cc64c60c6f14ace08877cee98b64ccfb6eb1c15dd77ab6b` |
| Application ID (`package`) | `com.duplayer.app` |
| Version Code / Name | `versionCode = 43` / `versionName = "3.43"` |
| SDK Levels | `minSdkVersion = 31` / `targetSdkVersion = 34` / `compileSdkVersion = 36` |
| Debuggable | `false` (`android:debuggable` absent) |
| Native ABI | `arm64-v8a` (`extractNativeLibs = true`) |
| Launchable Activity | `com.duplayer.app.MainActivity` |
| ZIP Alignment (`zipalign -c -v 4`) | **PASS** (`Verification succesful`, exit code 0) |
| APK Signature (`apksigner verify --verbose --print-certs`) | **PASS** (`Verifies`; APK Signature Scheme v2: `true`; RSA-2048; Cert DN: `CN=DuPlayer v3.43 Release, OU=Android, O=DuPlayer, L=Unknown, ST=Unknown, C=CN`; Cert SHA-256: `4b1b1abda5d23bf662ecd2205df0ced091e79e1362888e3db44707811b104748`) |
| DEX & Packaged Assets | `classes.dex` (`8,518,824 bytes`), `res/raw/ytdlp` (`res/Nc`, `3,080,686 bytes`), `assets/lumen/index.html` (`23,413 bytes`), `assets/lumen/static/app.js` (`120,758 bytes`) |
| Packaged `lib/arm64-v8a/*.so` (11 libraries) | `libvlc.so`, `libvlcjni.so`, `libpython.so`, `libpython.zip.so`, `libqjs.so`, `libusb_exclusive_audio.so`, `libmediainfo.so`, `libzen.so`, `libc++_shared.so`, `libandroidx.graphics.path.so`, `libdatastore_shared_counter.so` |

> [!WARNING]
> **Signing Key Compatibility Notice (In-Place Upgrade):** The repository properly excluded the original private release keystore (`keystore/duplayer-release.jks`), so it was unavailable in this environment. `DuPlayer-v3.43-Release.apk` was signed with a freshly generated ephemeral RSA-2048 release certificate (deleted immediately after build). Consequently, Android will reject an in-place update over an existing DuPlayer installation signed with a different key. To install this APK directly, uninstall the prior build first — or rebuild from commit `159e10ce` on `fix/duplayer-v3.43` using your original keystore via `DUPLAYER_STORE_FILE`, `DUPLAYER_STORE_PASSWORD`, `DUPLAYER_KEY_ALIAS`, and `DUPLAYER_KEY_PASSWORD` (or a local gitignored `Android/LumenPlayer/keystore.properties`).

### 3.4 Source Archive Verification (`DuPlayer-v3.43-Fixed-Source.zip`)

| Metric / Check | Verified Result |
|---|---|
| File Name | `DuPlayer-v3.43-Fixed-Source.zip` |
| Source Revision | `git archive --format=zip --prefix=DUplayer-v3.43-source/ HEAD` (`159e10ce57a828e59ca759e434daca9ee759ed72`) |
| File Size | `45,220,507 bytes` (`43.13 MiB`) |
| SHA-256 | `92adb2e824dcaa482b304a718a52ec395d1285d4a749ba60735f774b2ec428ed` |
| Entry Count | `529` files/directories |
| Archive Integrity (`unzip -tq`) | **PASS** (`No errors detected in compressed data`) |
| Hygiene Audit | **PASS** — contains Gradle wrapper (`gradlew`, `gradle-wrapper.jar`), both modules (`app`, `usb-exclusive-audio`), tests, and docs; zero `.git/`, `build/`, `.gradle/`, `.cxx/`, `.kotlin/`, `*.jks`, `local.properties`, `keystore.properties`, or APK files. |
