# 如何验证 USB 独占输出（Bit-Perfect）是否真正生效

本文档对应验收标准（Definition of Done），提供可执行的实测验证步骤。

---

## 1. 看系统授权弹窗（仅 USB Direct 真独占路线）

1. 打开 App 设置页 → 将 **“USB 独占输出（Bit-perfect）”** 开关打开。
2. 插入外接 USB DAC（小尾巴 / 台式解码耳放）。
3. 路线选 **“自动”** 或 **“真·全局硬件独占（USB Direct）”**，点击 **“请求 USB DAC 权限”**。
4. **预期现象**：弹出 Android 系统对话框 *“允许 [App名] 访问 [DAC 型号] 吗？”* → 点“允许”后，UI 应显示 `USB 权限：已授权`。

> 如果你没有点允许，系统会如实自动降级到 API 34+ BIT_PERFECT 或 AAudio 路线，并在 UI 警示“未授予 USB Direct 权限，已跳过真·全局硬件独占”。

---

## 2. 看日志（最准确：`adb logcat -s UsbExclusiveAudio`）

连接电脑运行：
```bash
adb logcat -s UsbExclusiveAudio
```

### ✅ 真·全局硬件独占成功（USB Direct）日志特征
```text
I/UsbExclusiveAudio: UsbDirect opened | UAC2 iface=1 alt=1 epOut=0x01 epFb=0x81 | rate=192000Hz | slot=4B/32bits | dsdMode=0 | hwVol=1
I/UsbExclusiveAudio: [USB_DIRECT_OPEN] 路线=USB_DIRECT (真·全局硬件独占（USB Direct）) | 请求=192kHz / 24bit / 2ch | 实际输出=192000Hz/32bit (RAW_USB_PCM_32BIT) | DSD模式=NONE | 是否BIT_PERFECT=true | 是否绕过混音器=true | 采样率匹配=true | 音量策略=DAC_HARDWARE | 输出设备=...
```

### ✅ Android 14+ 官方位完美成功日志特征
```text
I/UsbExclusiveAudio: API 34 getSupportedMixerAttributes(...): 总数=4, BIT_PERFECT 候选=3 [44100Hz/enc=PCM_24BIT_PACKED, 96000Hz/enc=PCM_24BIT_PACKED, 192000Hz/enc=PCM_24BIT_PACKED]
I/UsbExclusiveAudio: [AUDIOTRACK_OPEN] 路线=API34_BIT_PERFECT | ... | 是否BIT_PERFECT=true | 是否绕过混音器=true | 采样率匹配=true
```

### ⚠️ 机型 HAL 未开放官方位完美 / 锁 48kHz 时的诚实降级日志特征
```text
I/UsbExclusiveAudio: API 34 getSupportedMixerAttributes(...): 总数=1, BIT_PERFECT 候选=0 []
W/UsbExclusiveAudio: 当前机型/HAL 未向 XXX 开放 MIXER_BEHAVIOR_BIT_PERFECT 通道（将自动降级）
W/UsbExclusiveAudio: [AAUDIO_OPEN] 路线=AAUDIO_EXCLUSIVE | 请求=192kHz / 24bit / 2ch | 实际输出=48000Hz/32bit | 是否BIT_PERFECT=false | 是否绕过混音器=false | 采样率匹配=false | 提示=...HAL 实际返回 48000Hz...
```
看到此日志说明**机型 HAL 把 AudioFlinger 锁死了 48kHz**，请改用 **USB Direct** 路线即可突破 48kHz 限制！

---

## 3. 看 DAC 屏显 / 指示灯颜色跳动（硬件级实锤）

依次播放不同采样率的测试 WAV/FLAC/DSF 文件：
- `44.1kHz / 16bit` → DAC 显示 `44.1k` / 对应灯色
- `96kHz / 24bit` → DAC 显示 `96k` / 灯色切换
- `192kHz / 24bit` → DAC 显示 `192k` / 灯色切换
- `384kHz / 32bit` → DAC 显示 `384k`
- `768kHz / 32bit` → DAC 显示 `768k`（需 DAC 自身支持）
- `DSD64 (.dsf/.dff)` → Native DSD 时 DAC 显示 `DSD 2.8M / DSD64`；DoP 时 DAC 仍识别为 `DSD64`（注意若错误变成 PCM `176.4k` 沙沙白噪，说明通道并非 bit-perfect，应立即切换回 USB Direct）。

---

## 4. 验收测试清单（Definition of Done）

| 序号 | 验收项 | 操作 | 通过标准 |
| --- | --- | --- | --- |
| 1 | 采样率随歌切换 | 连续播放 44.1k → 96k → 192k → 384k 文件 | DAC 屏显码率逐首跳变，日志 `采样率匹配=true` |
| 2 | 独占接管声卡 | 开启独占播放时，用其他 App 播放提示音/视频 | USB Direct 下其他声音自动走手机扬声器或静音，不混入 DAC；关闭开关后可正常混音 |
| 3 | Ownership 归还 | 关闭开关、或点击通知栏“释放独占”、或划掉 App | 系统声音立即恢复 DAC 输出，无占用残留、无爆音 |
| 4 | 高码率与 DSD 稳定性 | 播放 ≥192k/24bit 与 DSD64/128，息屏后台运行 10 分钟 | 无断播、无爆音、不被省电杀进程 |
| 5 | 降级诚实披露 | 在未开放 `BIT_PERFECT` 的手机选“官方位完美” | 自动降级到 AAudio/AudioTrack，UI 与日志如实显示 `BIT_PERFECT：否` 与降级原因 |
| 6 | 热插拔与通话中断 | 播放中拔出 DAC；播放中拨打/接听电话或语音 | 不崩溃、自动释放独占；通话期间让路；插回不残留旧句柄 |
| 7 | 音量策略 | 对比有/无硬件音量的 DAC | 有硬件音量显示 dB 滑块且位完美为“是”；无硬件音量回退软件音量时 UI 标红提示“非完全位完美” |

---

## 5. 可选：查看底层内核 USB 音频状态（如设备已 root / adb shell）
```bash
# USB Direct 接管成功后，AudioFlinger 不会再持有该 USB 声卡 PCM 节点
adb shell dumpsys media.audio_flinger | grep -i usb
# 在非 USB Direct 模式下可对比其 sampleRate 是否为 48000 或原生采样率
```

---

## 6. 宿主机 C++ 核心算法单元测试（无需真机即可跑）
```bash
g++ -std=c++17 -O2 -Wall -Wextra -Iusb-exclusive-audio/src/main/cpp \
    usb-exclusive-audio/src/main/cpp/common/dsd_packer.cpp \
    usb-exclusive-audio/src/main/cpp/usb/uac_descriptor_parser.cpp \
    usb-exclusive-audio/src/main/cpp/usb/usb_direct_engine.cpp \
    usb-exclusive-audio/tests/host_unit_tests.cpp \
    -lpthread -o /tmp/usb_excl_tests && /tmp/usb_excl_tests
```
