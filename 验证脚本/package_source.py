# -*- coding: utf-8 -*-
"""把 DuPlayer v3.3 的完整源码 + 本轮全部新增文件打包成一个 ZIP 汇总包。"""
import os, shutil, zipfile

ROOT = r"C:\Users\JARED\WorkBuddy\2026-11-22-14-37-42"
OUT_DIR = os.path.join(ROOT, "DuPlayer-源码汇总")
ZIP_PATH = os.path.join(OUT_DIR, "DuPlayer-v3.3-完整源码.zip")
OLD_ZIP = os.path.join(OUT_DIR, "DuPlayer-v3.2-完整源码.zip")
APK = os.path.join(ROOT, "DuPlayer-Android.apk")
ARC = "DuPlayer-v3.3-源码"

EXCLUDE_DIRS = {"build", ".gradle", ".idea", ".git", "__pycache__"}

os.makedirs(OUT_DIR, exist_ok=True)

README = """# DuPlayer v3.3 — 完整源码 + 本轮全部文件

交付 APK：`DuPlayer-Android.apk`（com.duplayer.app，versionCode 3 / versionName 3.0，
**release 优化版 142.74 MB**，与旧版相同的 debug 证书签名，可直接覆盖安装）

> **接手的 Agent / 其他工作台：请先读根目录 `AGENTS.md`**，再看
> `文档/安卓APP安装说明.md` 的迭代史（内含大量「试过但无效」的坑），最后才动代码。

## 目录结构

```
DuPlayer-v3.3-源码/
├── Android/LumenPlayer/    ← 完整可编译 Android 工程（APK 的全部源码）
├── Web/                    ← 网页版播放器源码（项目前身，含 ffmpeg.wasm 依赖）
├── 文档/                   ← 安装说明 + 两份 HTML 素材（免责声明 / 表白信）
├── 验证脚本/               ← 全部模拟器回归 / 分析 / 打包脚本
└── 本轮验证截图/           ← v3.2 + v3.3 关键实测截图
```

## v3.3 本轮改动

**逻辑改动仅 3 处，全部为「音频返回后无法续播」服务：**

- `app/src/main/java/com/duplayer/app/ui/PlayerScreen.kt`
  — 读取端不再用不可靠的 MediaStore `duration` 判定片尾（MP3 常被误报成几秒），
  改为信任保存时用 VLC 真实长度判定过的进度。
- `app/src/main/java/com/duplayer/app/MainActivity.kt`
  — `len=0` 时不得用 `t >= -3000` 判定片尾，避免误清除合法进度。
- `app/src/main/java/com/duplayer/app/player/VlcEngine.kt`
  — 新增 `pendingSeekMs`：Playing 后于主线程补一次 seek（偏差 > 1.5s 才执行）；
  音频不再加 `:input-fast-seek`（视频保留）。

**其余全部为构建层 / 容器层优化，业务源码与内置文件一行未动：**

- `assembleRelease` 替代 `assembleDebug`（`debuggable=false`、排除 `ui-tooling`、内含 `baseline.prof`）。
- `optimize_apk.py`：dex 改 DEFLATED(9)、`.so` 与 `resources.arsc` 保持 STORED、
  `zipalign -p 4` 页对齐、同一 debug keystore 重签名。
- 逐条目校验：release 源包 250 个条目内容改动 = 0。
- 实测：APK 235.35→142.74 MB（-39.3%）；启动 1259→823 ms（-34.6%）；
  播放 PSS 170693→112216 KB（-34.3%）。

## 重新编译

环境要求：**JDK 17 + Gradle 8.9 + Android SDK 34**（版本钉死，别随意升）。

```bat
:: 1. 先把 local.properties.example 复制为 Android/LumenPlayer/local.properties
::    并改成你本机的 SDK 路径（ZIP 里那份是原作者路径，需替换）

:: 2. 用你本机的 Gradle（ZIP 不含 gradlew / wrapper.jar）
cd Android\\LumenPlayer
gradle assembleDebug

:: 交付版（瘦身 + 性能优化）
gradle assembleRelease
cd ..\\..
python 验证脚本/optimize_apk.py
```

`optimize_apk.py` 输出 `_opt_signed.apk`（已签名、已对齐），改名为
`DuPlayer-Android.apk` 即为交付物。
**注意**：`optimize_apk.py` 与所有 `验证脚本/*.py` 内的 SDK / ADB / keystore 路径
是原作者本机绝对路径，换机器必须修改（详见 `AGENTS.md` 第 2 节）。
用 Android Studio 打开 `Android/LumenPlayer/` 也可直接编译。

## 网页版

`Web/LUMEN-Player.html` 需用本地 HTTP 服务打开（ffmpeg.wasm Worker 不能走 file://）：

```bat
双击 Web\\启动播放器.bat
```

## 说明

- 本包只含源码、文档、HTML 素材、验证脚本与关键截图，**不含** `build/` 中间产物、
  `.gradle/` 缓存、模拟器镜像、测试用大体积音视频或全部截图。
- `local.properties` 的 `sdk.dir` 与验证脚本里的 ADB 路径是原作者本机路径，换机器必须修改；
  另附 `local.properties.example` 作为模板。
- APK 为 debug 证书签名的 release 构建，直接安装即可；上架商店需另做正式签名。
- 液态玻璃的已知限制（材质层 GPU 模糊而非实时背景采样）见 `文档/安卓APP安装说明.md`。
"""

with zipfile.ZipFile(ZIP_PATH, "w", zipfile.ZIP_DEFLATED, compresslevel=6) as zf:
    def add_tree(src, arc):
        if not os.path.isdir(src):
            return 0
        n = 0
        for dirpath, dirnames, filenames in os.walk(src):
            dirnames[:] = [d for d in dirnames if d not in EXCLUDE_DIRS]
            for fn in filenames:
                p = os.path.join(dirpath, fn)
                rel = os.path.relpath(p, src).replace("\\", "/")
                if rel == "local.properties":
                    # 绝不把原作者本机 SDK 路径交出去，避免误导接手 Agent
                    zf.writestr(arc + "/" + rel,
                                "# 请复制根目录 local.properties.example 并改成你本机的 SDK 路径\n"
                                "sdk.dir=<你的 Android SDK 绝对路径>\n".encode("utf-8"))
                else:
                    zf.write(p, arc + "/" + rel)
                n += 1
        return n

    def add_files(files, arc):
        n = 0
        for fn in files:
            p = os.path.join(ROOT, fn)
            if os.path.isfile(p):
                zf.write(p, arc + "/" + os.path.basename(fn))
                n += 1
        return n

    a = add_tree(os.path.join(ROOT, "android", "LumenPlayer"), ARC + "/Android/LumenPlayer")
    w = add_tree(os.path.join(ROOT, "vendor"), ARC + "/Web/vendor")
    web = add_files(["LUMEN-Player.html", "server.js", "启动播放器.bat"], ARC + "/Web")
    doc = add_files(["安卓APP安装说明.md", "disclaimer.html", "valentine.html"], ARC + "/文档")
    scripts = add_files([
        "uitest.py", "repro_subtitle.py", "verify_final.py", "verify_cover.py",
        "verify_regression.py", "verify_v31.py", "verify_subtitle_v32.py",
        "package_source.py",
        # v3.3 新增
        "analyze_apk.py", "analyze_gap.py", "check_elf.py", "optimize_apk.py",
        "repro_audio_resume.py", "repro_mp3_resume.py", "verify_v33.py", "bench_perf.py",
    ], ARC + "/验证脚本")
    shots = add_files([
        # v3.2
        "v32_01_first_launch.png", "v32_13_resume.png",
        "v32_91_texture_mirror_b.png", "v32_A2_fullscreen_clicked.png",
        "v32_B3_pip_12s.png", "v32_C2_settings_ON.png",
        "v32_D1_big_file_2s.png", "v32_H2_after_import.png",
        # v3.3
        "mp_03_reopen.png", "au_03_reopen.png", "v33_11_video.png",
        "v33_12_fullscreen.png", "v33_20_signature.png", "v33_50_shade.png",
        "v33_60_shade2.png", "v33_71_pip_10s.png",
    ], ARC + "/本轮验证截图")
    zf.writestr(ARC + "/README-源码说明.md", README.encode("utf-8"))
    # Agent 交接文件放在 ZIP 根目录，便于其他 harness 自动发现
    for handoff in ("AGENTS.md", "local.properties.example"):
        p = os.path.join(ROOT, handoff)
        if os.path.isfile(p):
            zf.write(p, ARC + "/" + handoff)

with zipfile.ZipFile(ZIP_PATH) as zf:
    bad = zf.testzip()
    names = zf.namelist()
    print("ZIP:", ZIP_PATH)
    print("files:", len(names), "bad:", bad)
    print("size:", os.path.getsize(ZIP_PATH))
    print("counts: android=%d web_vendor=%d web=%d doc=%d scripts=%d shots=%d"
          % (a, w, web, doc, scripts, shots))

if os.path.isfile(OLD_ZIP):
    os.remove(OLD_ZIP)
    print("old v3.2 zip removed")

shutil.copy2(APK, os.path.join(OUT_DIR, "DuPlayer-Android.apk"))
print("APK copied:", os.path.getsize(os.path.join(OUT_DIR, "DuPlayer-Android.apk")))
