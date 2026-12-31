# DuPlayer v3.43 Test Report

- **Source Revision:** `fix/duplayer-v3.43` @ `159e10ce57a828e59ca759e434daca9ee759ed72`
- **Release APK Under Static Verification:** `DuPlayer-v3.43-Release.apk` (SHA-256: `5ae6bd340f4e57622cc64c60c6f14ace08877cee98b64ccfb6eb1c15dd77ab6b`)
- **Test Environment:** Ubuntu 24.04 Linux remote VM (`x86_64`), OpenJDK `17.0.21.1`, Gradle `8.13`, `g++` (C++17), Node.js `v22`, Android SDK Build-Tools `35.0.0`, NDK `25.2.9519653`.
- **Hardware / Network Availability:** No physical Android device (`adb devices` empty), no physical USB DAC hardware, no Android TUN VPN / proxy exit node, and no live external YouTube / X / Instagram accounts or cookies available in this VM.

### Status Legend (Strictly Enforced)
- **PASS** — Executed and verified successfully.
- **FAIL** — Executed and failed.
- **NOT EXECUTED** — Not run.
- **BLOCKED** — Could not run because an external dependency, credential, device, or permission was unavailable.

---

## 1. Executive Summary

| Verification Category | Scope | Executed / Total | Status |
|---|---|---:|---|
| Android `:app:testDebugUnitTest` (JVM) | 14 suites, 149 tests (Tasks 1, 2, 3, 6, 7, 8 + baseline) | 149 / 149 | **PASS** |
| Android `:app:testReleaseUnitTest` (JVM) | 14 suites, 149 tests (Tasks 1, 2, 3, 6, 7, 8 + baseline) | 149 / 149 | **PASS** |
| Native C++ USB Host Unit Tests (`host_unit_tests.cpp`) | 5 tests (`-std=c++17 -Wall -Wextra`, 0 warnings) | 5 / 5 | **PASS** |
| WebView Static JS Syntax Check (`node --check`) | `assets/lumen/static/app.js` | 1 / 1 | **PASS** |
| Clean Release Build (`clean :app:assembleRelease`) | Kotlin 2.3.0, R8, `lintVital`, NDK CMake ARM64, signing | 1 / 1 | **PASS** |
| Static APK Verification (`aapt2`/`zipalign`/`apksigner`) | Metadata, alignment, v2 signature, `.so` & assets *(NOT device install)* | 6 / 6 | **PASS** |
| Source Archive Integrity & Hygiene (`DuPlayer-v3.43-Fixed-Source.zip`) | `unzip -tq`, required build files, zero secrets/caches | 3 / 3 | **PASS** |
| Physical Android Device Installation & UI/Playback QA | Real APK install, skins, glass, scroll, resume, PiP, mirror, subtitles | 0 / 12 | **BLOCKED** |
| Physical USB DAC Hardware Verification | USB Direct, AAudio Exclusive, API 34 Bit-Perfect, Native DSD, DoP, hot-unplug | 0 / 8 | **BLOCKED** |
| Live-Network Platform & Proxy Acceptance Tests | YouTube, X/Twitter, Instagram, Bilibili, Douyin, Xiaohongshu over Direct/VPN/Proxy | 0 / 16 | **BLOCKED** |

---

## 2. Executed Automated & Static Verification Results

### 2.1 JVM Unit Tests — `:app:testDebugUnitTest` & `:app:testReleaseUnitTest`

Both Debug and Release unit test variants ran from a clean build (`./gradlew clean :app:testDebugUnitTest :app:testReleaseUnitTest`). All 14 suites (149 tests each) passed with 0 failures, 0 errors, and 0 skipped tests.

| Test Suite | Tests | Failures | Errors | Skipped | Debug Time | Release Time | Status |
|---|---:|---:|---:|---:|---:|---:|---|
| `com.duplayer.app.V343RegressionTest` *(new v3.43)* | 18 | 0 | 0 | 0 | 0.220s | 0.263s | **PASS** |
| `com.duplayer.app.data.BiliCookiesTest` | 3 | 0 | 0 | 0 | 0.004s | 0.002s | **PASS** |
| `com.duplayer.app.data.CookieScopeTest` | 4 | 0 | 0 | 0 | 0.001s | 0.001s | **PASS** |
| `com.duplayer.app.data.FallbackExtractorsTest` | 9 | 0 | 0 | 0 | 0.012s | 0.016s | **PASS** |
| `com.duplayer.app.data.V337RegressionTest` | 7 | 0 | 0 | 0 | 0.008s | 0.014s | **PASS** |
| `com.duplayer.app.data.YtDlpPackagingTest` | 5 | 0 | 0 | 0 | 0.031s | 0.034s | **PASS** |
| `com.duplayer.app.data.YtDlpParserTest` | 19 | 0 | 0 | 0 | 0.039s | 0.032s | **PASS** |
| `com.duplayer.app.data.manifest.ManifestCoreTest` | 26 | 0 | 0 | 0 | 0.059s | 0.070s | **PASS** |
| `com.duplayer.app.data.manifest.V335BiliAndJsonTest` | 3 | 0 | 0 | 0 | 0.004s | 0.004s | **PASS** |
| `com.duplayer.app.data.manifest.V336ProbeResilienceTest` | 5 | 0 | 0 | 0 | 0.002s | 0.008s | **PASS** |
| `com.duplayer.app.player.PlaybackRecoveryTest` | 28 | 0 | 0 | 0 | 0.011s | 0.017s | **PASS** |
| `com.duplayer.app.usb.SafeVolumeRegressionTest` | 9 | 0 | 0 | 0 | 0.006s | 0.005s | **PASS** |
| `com.duplayer.app.usb.UsbExclusiveFixRegressionTest` | 6 | 0 | 0 | 0 | 0.017s | 0.008s | **PASS** |
| `com.duplayer.app.usb.UsbdacIntegrationRegressionTest` | 7 | 0 | 0 | 0 | 0.003s | 0.003s | **PASS** |
| **Total (per variant)** | **149** | **0** | **0** | **0** | **0.417s** | **0.477s** | **PASS** |

#### Newly Added v3.43 Regression Cases (`V343RegressionTest.kt`)

| Task | Test Method | Assertion Summary | Status |
|---|---|---|---|
| Task 1 | `task1_glass_trim_memory_never_degrades_on_background_ui_hidden` | `TRIM_MEMORY_UI_HIDDEN` (20) does not downgrade glass tier; critical trim (15/80) downgrades and clears on foreground resume | **PASS** |
| Task 1 | `task1_glass_tier_evaluation_respects_api_ram_power_and_trim` | Tier calculation honors Android API level, RAM class, power-saver, and trim flags | **PASS** |
| Task 1 | `task1_glass_state_holder_handles_rapid_toggles_and_clamping` | Rapid optimistic toggles remain consistent and clamp visual parameter bounds | **PASS** |
| Task 2 | `task2_scroll_collapse_tracker_direction_and_jitter_filtering` | Downward scroll past threshold collapses chrome; sub-threshold jitter is ignored; upward/top expands | **PASS** |
| Task 2 | `task2_browsing_position_registry_isolates_slots_and_guards_stale_restore` | Independent tab/folder anchors restore exact index/offset and guard against shortened/stale lists | **PASS** |
| Task 3 | `task3_resume_prompt_uses_engine_duration_not_unreliable_mediastore_duration` | Resume prompt trusts real engine duration instead of bogus short/zero MediaStore MP3 duration | **PASS** |
| Task 6 | `task6_pip_exit_settles_cleanly_even_after_surface_generation_changes` | PiP exit completes without deadlocking in `EXITING_PIP` across `surfaceGen` increments | **PASS** |
| Task 8 | `task8_cookie_scope_handles_two_level_public_suffixes_and_mobile_hosts` | Strips `mobile.` and computes eTLD+1 correctly for `.co.uk`, `.com.cn`, `.co.jp`, etc. | **PASS** |
| Task 8 | `task8_network_proxy_masks_passwords_and_formats_ipv6_brackets` | Masks proxy passwords in status output and brackets IPv6 literals across proxy URL builders | **PASS** |
| Task 8 | `task8_proxy_ports_and_youtube_clients_preference` | Classifies Clash `7891` under `SOCKS_FIRST` and orders YouTube Innertube client preferences accurately | **PASS** |
| Task 8 | `task8_header_classifier_no_oob_on_188_bytes_and_distinguishes_jpeg_mp3_ts` | No OOB on 188-byte buffer; separates JPEG, MP3/ADTS/ID3 (`AUDIO`), and valid MPEG-TS | **PASS** |
| Task 8 | `task8_ytdlp_json_filters_drm_and_pairs_container_matched_audio_with_acodec` | Rejects `has_drm=true`; pairs MP4→M4A/AAC and WebM→Opus/WebM preserving `acodec` & `audioMime` | **PASS** |
| Task 8 | `task8_manifest_compiler_preserves_audio_headers_and_demotes_403_below_200` | Preserves `audioHeaders`/`audioMime` during merge and ranks HTTP 200 above 403-probed candidates | **PASS** |
| Task 8 | `task8_manifest_json_never_leaks_raw_upstream_cdn_backups` | Serialized session JSON omits raw upstream CDN `backups` URLs | **PASS** |
| Task 8 | `task8_ytdlp_engine_redacts_socks_and_preserves_raw_ssl_detail_and_fast_fails_no_video` | Redacts `socks5h://user:pass@`, keeps SSL `rawDetail` for failover, and fast-fails `NO_VIDEO_IN_POST` | **PASS** |
| Task 8 | `task8_ytdlp_packaging_supports_pep508_ejs_specifiers` | Parses PEP 508 (`>=`/`~=`/`==`) version constraints for `yt-dlp-ejs` | **PASS** |
| Task 8 | `task8_x_single_video_ig_shortcodes_wall_guard_and_youtube_hls` | Deterministic mocked responses for X single-video variants, IG `/<user>/reel/` & `/share/` + login-wall guard, and YouTube Innertube HLS livestream | **PASS** |
| Task 8 | `task8_xiaohongshu_motion_only_item_and_douyin_embed_and_url_expiry` | Xiaohongshu motion-only video classification, Douyin embed fallback preservation, and signed URL expiry detection (`expire=`/`expires=`/`deadline=`/hex `oe=`) | **PASS** |

### 2.2 Native C++ USB Host Unit Tests (`usb-exclusive-audio/tests/host_unit_tests.cpp`)

Compiled and executed on host with `g++ -std=c++17 -Wall -Wextra` (0 warnings):

| Test Case | Scope | Status |
|---|---|---|
| `testBitReverseAndDoP32` | DSD bit reversal, DoP 32-bit marker alternation (`0x05`/`0xFA`), and `0x69` DoP silence frame generation | **PASS** |
| `testNativeDsd32` | Native `DSD_U32_BE` / `DSD_U32_LE` stereo 32-bit word packing | **PASS** |
| `testSpscRingBuffer` | Lock-free SPSC ring buffer wrap-around, partial reads/writes, flush, and boundary invariants | **PASS** |
| `testUac2DescriptorParser` | Multi-config UAC2 descriptor parsing, RW Feature Unit controls, HS `wMaxPacketSize` multiplier, explicit feedback endpoint | **PASS** |
| `testUac1DescriptorParser` | UAC1 descriptor parsing, format type I sample rates, and endpoint attributes | **PASS** |

> [!NOTE]
> C++ host unit tests and JVM tests validate packet math, descriptor parsing, ring-buffer invariants, and state logic only. They are **NOT** proof of real hardware USB exclusive or bit-perfect audio output.

### 2.3 Build, Static APK, JS & Archive Verification

| Check | Command / Tool | Observed Output | Status |
|---|---|---|---|
| WebView JS Syntax | `node --check Android/LumenPlayer/app/src/main/assets/lumen/static/app.js` | Exit code 0, zero syntax errors | **PASS** |
| Clean Release Build | `./gradlew clean :app:assembleRelease` | `BUILD SUCCESSFUL`; R8 & `lintVital` clean; ARM64 `libusb_exclusive_audio.so` compiled | **PASS** |
| APK Manifest & Metadata *(static)* | `aapt2 dump badging` / `xmltree` | `com.duplayer.app`, `versionCode=43`, `versionName=3.43`, `minSdk=31`, `targetSdk=34`, `debuggable=false`, `arm64-v8a`, `extractNativeLibs=true` | **PASS** |
| APK Alignment *(static)* | `zipalign -c -v 4 DuPlayer-v3.43-Release.apk` | `Verification succesful` (exit code 0) | **PASS** |
| APK Signature *(static)* | `apksigner verify --verbose --print-certs DuPlayer-v3.43-Release.apk` | `Verifies`, APK Signature Scheme v2 `true`, RSA-2048 | **PASS** |
| APK Native Libs & Assets *(static)* | `unzip -l` / `aapt2 dump resources` | `classes.dex`, `raw/ytdlp`, `assets/lumen/*`, and all 11 `lib/arm64-v8a/*.so` libs present | **PASS** |
| Source ZIP Integrity & Hygiene | `unzip -tq` + entry audit | 529 entries valid; required wrapper/modules/tests present; zero `.git/`, build caches, or secrets | **PASS** |

---

## 3. Physical Android Device Verification (Phase 5)

**Environment Blocker:** No physical Android 12+ device or Android emulator with GPU/USB passthrough is connected in this remote Linux VM (`adb devices` returns no devices).

| Test ID | Test Scenario | Status | Blocker / Notes |
|---|---|---|---|
| DEV-01 | Real APK installation (`adb install DuPlayer-v3.43-Release.apk`) & cold start | **BLOCKED** | No physical Android device attached; uninstall prior differently-signed build before installing on-device |
| DEV-02 | Liquid Glass toggle & visual slider sync across Classic / iOS / NEO skins | **BLOCKED** | Requires physical Android 12+ GPU device |
| DEV-03 | Background/foreground app switching & memory pressure glass recovery | **BLOCKED** | Requires physical Android device |
| DEV-04 | OFF-mode (glass disabled) visual drift check vs v3.42 | **BLOCKED** | Requires physical Android device screenshots |
| DEV-05 | Smooth list scrolling, auto-collapse chrome & return-to-position restoration | **BLOCKED** | Requires physical Android device touch/fling |
| DEV-06 | Local MP3 VBR & long video resume prompt, Continue/Restart & persistence | **BLOCKED** | Requires physical Android device + local media |
| DEV-07 | Classic & iOS Player controls (fullscreen, mirror TextureView, aspect ratio, zoom, speed save, swipe-seek) | **BLOCKED** | Requires physical Android device |
| DEV-08 | Subtitle SAF import round-trip & Turbo → LibVLC automatic fallback | **BLOCKED** | Requires physical Android device + logcat check (`video output creation failed = 0`) |
| DEV-09 | Picture-in-Picture entry, 10s+ sustained playback & PiP exit without black screen | **BLOCKED** | Requires physical Android device |
| DEV-10 | Background audio continuity, media notification controls & Activity leak check | **BLOCKED** | Requires physical Android device |
| DEV-11 | Extended local 1080p/4K video & long-duration audio playback stability | **BLOCKED** | Requires physical Android device |
| DEV-12 | Logcat stability assertions (`FATAL EXCEPTION=0`, `ANR=0`, `video output creation failed=0`, `can't get Subtitles Surface=0`) | **BLOCKED** | Requires physical Android device |

---

## 4. Physical USB DAC Hardware Verification (Task 7)

**Environment Blocker:** No physical Android device or physical UAC1/UAC2/DSD-capable USB DAC hardware is available in this remote VM.

| Test ID | Hardware Scenario | Status | Blocker / Notes |
|---|---|---|---|
| USB-01 | USB DAC plug-in detection, `UsbManager` permission prompt & descriptor parsing | **BLOCKED** | No physical Android device or USB DAC hardware |
| USB-02 | USB Direct mode PCM playback (44.1 / 48 / 96 / 192 / 384 kHz, 16/24/32-bit) & DAC-reported rate match | **BLOCKED** | No physical USB DAC hardware |
| USB-03 | AAudio Exclusive (`AAUDIO_SHARING_MODE_EXCLUSIVE`) negotiation & truthful status badge | **BLOCKED** | No physical Android device + USB DAC |
| USB-04 | Android 14+ (API 34) Bit-Perfect `AudioMixerAttributes` negotiation & bypass verification | **BLOCKED** | No physical Android 14+ device + USB DAC |
| USB-05 | Native DSD (`DSD_U32_BE` / `DSD_U32_LE`) playback & DAC native DSD lock confirmation | **BLOCKED** | No physical DSD-capable USB DAC |
| USB-06 | DoP (DSD over PCM) playback, pause/resume `0x69` silence (click-free) & DAC DoP lock | **BLOCKED** | No physical DoP-capable USB DAC |
| USB-07 | Hot unplug during active USB streaming (safe interface release, no freeze, fallback to system route) | **BLOCKED** | No physical Android device + USB DAC |
| USB-08 | Reconnection & live mode switching between USB Exclusive and System Audio | **BLOCKED** | No physical Android device + USB DAC |

---

## 5. Live-Network Platform & Proxy Acceptance Matrix (Task 8 Part I)

**Environment Blocker:** Live end-to-end extraction and real CDN playback tests require a physical Android runtime (for `youtubedl-android` Python/QuickJS subprocess + Media3/LibVLC playback), external platform network connectivity / Android TUN VPN / local proxy endpoints, and optional user credentials where platforms gate access. Deterministic mocked extraction/manifest/proxy tests passed in Section 2.1 (`V343RegressionTest`, `ManifestCoreTest`, `FallbackExtractorsTest`, `YtDlpParserTest`), while live-network acceptance tests below are strictly **BLOCKED**.

| Test ID | Platform | Scenario | Network Route | Extraction | Extractor Used | Returned Media Type | Quality | HTTP Status | Playback | Stability | Status | Blocker / Notes |
|---|---|---|---|---|---|---|---|---|---|---|---|---|
| NET-01 | YouTube | Standard watch URL (`?v=...`) | Direct / TUN VPN | — | — | — | — | — | — | — | **BLOCKED** | No Android runtime / live network |
| NET-02 | YouTube | Shorts URL (`/shorts/...`) | TUN VPN / SOCKS5 | — | — | — | — | — | — | — | **BLOCKED** | No Android runtime / live network |
| NET-03 | YouTube | High-res 1080p/4K separate DASH A/V (Media3 track pairing) | TUN VPN / HTTP Proxy | — | — | — | — | — | — | — | **BLOCKED** | No Android runtime / live network |
| NET-04 | YouTube | Public embedded & public livestream URL (`hlsManifestUrl`) | TUN VPN | — | — | — | — | — | — | — | **BLOCKED** | No Android runtime / live network |
| NET-05 | YouTube | Optional cookie-authenticated playback & signed URL expiry re-extract | TUN VPN + Cookies | — | — | — | — | — | — | — | **BLOCKED** | No Android runtime / user cookies |
| NET-06 | X / Twitter | Public single-video post + multiple bitrate variants | TUN VPN / SOCKS5 | — | — | — | — | — | — | — | **BLOCKED** | No Android runtime / live network |
| NET-07 | X / Twitter | Single image & multi-image post | TUN VPN | — | — | — | — | — | — | — | **BLOCKED** | No Android runtime / live network |
| NET-08 | X / Twitter | Mixed image + video post & GIF-style MP4 | TUN VPN | — | — | — | — | — | — | — | **BLOCKED** | No Android runtime / live network |
| NET-09 | Instagram | Public Reel (`/reel/...` & `/<user>/reel/...`) | TUN VPN / SOCKS5 | — | — | — | — | — | — | — | **BLOCKED** | No Android runtime / live network |
| NET-10 | Instagram | Public video post & `/share/` redirect | TUN VPN | — | — | — | — | — | — | — | **BLOCKED** | No Android runtime / live network |
| NET-11 | Instagram | Single image & multi-item carousel (with login-wall check) | TUN VPN / Optional Cookies | — | — | — | — | — | — | — | **BLOCKED** | No Android runtime / live network |
| NET-12 | Proxy Routing | Android TUN VPN vs HTTP vs HTTPS vs SOCKS5 vs SOCKS5H vs Direct CDN consistency | Multi-route | — | — | — | — | — | — | — | **BLOCKED** | No Android VPN/proxy test harness |
| NET-13 | Bilibili *(regression)* | Public video + multi-part (`?p=`) + `b23.tv` shortlink | Direct | — | — | — | — | — | — | — | **BLOCKED** | No Android runtime / live network |
| NET-14 | Douyin *(regression)* | Public short video + embed fallback | Direct | — | — | — | — | — | — | — | **BLOCKED** | No Android runtime / live network |
| NET-15 | Xiaohongshu *(regression)* | Video, image carousel & motion-only Live Photo | Direct | — | — | — | — | — | — | — | **BLOCKED** | No Android runtime / live network |
| NET-16 | Online WebView | `switchVariant` quality change preserves Media3 playback timestamp & tears down gallery in mixed mode | Direct / TUN VPN | — | — | — | — | — | — | — | **BLOCKED** | No Android WebView + Media3 runtime |
