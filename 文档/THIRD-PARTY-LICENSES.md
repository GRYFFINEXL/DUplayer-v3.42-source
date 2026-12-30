# 第三方开源许可（v3.8 新增）

本工程在 v3.8 引入 MediaInfo 读取媒体元数据，按其许可证要求在此完整转载版权声明与许可文本。
应用内「设置 → 关于」与「完整属性」页底部也展示了同样的声明。

---

## MediaInfo / MediaInfoLib

- 组件：`io.github.marlboro-advance:mediainfo-android:1.0.2`
  （MediaInfoLib 的 Android JNI 封装，Maven Central）
- 上游：MediaInfoLib — https://mediaarea.net/MediaInfo
- 封装仓库：https://github.com/marlboro-advance/mediainfoAndroid
- 许可证：**BSD-2-Clause**

```
MediaInfo(Lib) - Copyright (c) MediaArea.net SARL. All Rights Reserved.

Redistribution and use in source and binary forms, with or without modification,
are permitted provided that the following conditions are met:

1. Redistributions of source code must retain the above copyright notice, this
   list of conditions and the following disclaimer.

2. Redistributions in binary form must reproduce the above copyright notice,
   this list of conditions and the following disclaimer in the documentation
   and/or other materials provided with the distribution.

THIS SOFTWARE IS PROVIDED BY THE COPYRIGHT HOLDERS AND CONTRIBUTORS "AS IS" AND
ANY EXPRESS OR IMPLIED WARRANTIES, INCLUDING, BUT NOT LIMITED TO, THE IMPLIED
WARRANTIES OF MERCHANTABILITY AND FITNESS FOR A PARTICULAR PURPOSE ARE
DISCLAIMED. IN NO EVENT SHALL THE COPYRIGHT HOLDER OR CONTRIBUTORS BE LIABLE FOR
ANY DIRECT, INDIRECT, INCIDENTAL, SPECIAL, EXEMPLARY, OR CONSEQUENTIAL DAMAGES
(INCLUDING, BUT NOT LIMITED TO, PROCUREMENT OF SUBSTITUTE GOODS OR SERVICES;
LOSS OF USE, DATA, OR PROFITS; OR BUSINESS INTERRUPTION) HOWEVER CAUSED AND ON
ANY THEORY OF LIABILITY, WHETHER IN CONTRACT, STRICT LIABILITY, OR TORT
(INCLUDING NEGLIGENCE OR OTHERWISE) ARISING IN ANY WAY OUT OF THE USE OF THIS
SOFTWARE, EVEN IF ADVISED OF THE POSSIBILITY OF SUCH DAMAGE.
```

---

## LibVLC（既有依赖，v3.4 起的许可说明）

- 组件：`org.videolan.android:libvlc-all:3.6.0`
- 许可证：LGPL-2.1+（动态链接，未修改源码）

## AndroidX / Kotlin / Compose

- 许可证：Apache License 2.0

---

## v3.41 液态玻璃移植（2026-12-28）

| 来源 | 许可证 | 全文 |
|---|---|---|
| Based on SimpMusic by maxrave-dev — https://github.com/maxrave-dev/SimpMusic | GPL-3.0 附加条款（分发须公开完整源码、关于页署名、禁止用于训练 AI 模型） | `文档/licenses/SimpMusic-GPL-3.0-LICENSE.txt` |
| AndroidLiquidGlass / Backdrop by Kyant — https://github.com/Kyant0/AndroidLiquidGlass | Apache-2.0 | `文档/licenses/AndroidLiquidGlass-Apache-2.0-LICENSE.txt` |

- 新依赖：`io.github.kyant0:backdrop:1.0.3`（Apache-2.0）。
- 移植文件头部声明与「修改说明」全部保留；关于页已增加署名与许可说明。
- 公开分发时需连同完整源码一起提供上述两份许可证全文。
