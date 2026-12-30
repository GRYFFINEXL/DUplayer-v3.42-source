#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""DuPlayer v3.21 静态回归断言（沙盒无 Android SDK / 真机，只做源码级验证）。

用法：python3 验证脚本/verify_v321.py
"""
import os
import re
import sys

ROOT = os.path.abspath(os.path.join(os.path.dirname(__file__), ".."))
AND = os.path.join(ROOT, "Android", "LumenPlayer")
SRC = os.path.join(AND, "app", "src", "main", "java", "com", "duplayer", "app")

results = []


def check(name, cond, detail=""):
    results.append((name, bool(cond), detail))


def read(rel):
    p = os.path.join(ROOT, rel) if not rel.startswith("/") else rel
    with open(p, "r", encoding="utf-8", errors="replace") as f:
        return f.read()


def exists(rel):
    return os.path.isfile(os.path.join(ROOT, rel))


def kt_balance(text):
    """粗略括号平衡：跳过字符串 / 字符 / 注释，避免正则和中文文案误报。"""
    stack = []
    pairs = {")": "(", "]": "[", "}": "{"}
    i, n = 0, len(text)
    while i < n:
        c = text[i]
        nxt = text[i + 1] if i + 1 < n else ""
        if c == "/" and nxt == "/":
            j = text.find("\n", i)
            i = n if j < 0 else j
            continue
        if c == "/" and nxt == "*":
            j = text.find("*/", i + 2)
            i = n if j < 0 else j + 2
            continue
        if c == '"':
            if text[i:i + 3] == '"""':
                j = text.find('"""', i + 3)
                i = n if j < 0 else j + 3
            else:
                i += 1
                while i < n:
                    if text[i] == "\\":
                        i += 2
                        continue
                    if text[i] == '"':
                        i += 1
                        break
                    i += 1
            continue
        if c == "'":
            i += 1
            while i < n:
                if text[i] == "\\":
                    i += 2
                    continue
                if text[i] == "'":
                    i += 1
                    break
                i += 1
            continue
        if c in "([{":
            stack.append(c)
        elif c in ")]}":
            if not stack or stack[-1] != pairs[c]:
                return False
            stack.pop()
        i += 1
    return not stack


# ---------- 1. 新增文件 ----------
NEW_FILES = [
    "Android/LumenPlayer/app/src/main/java/com/duplayer/app/ui/FeatureLauncher.kt",
    "Android/LumenPlayer/app/src/main/java/com/duplayer/app/ui/MiniPlayerBar.kt",
    "Android/LumenPlayer/app/src/main/java/com/duplayer/app/data/PhotoRepository.kt",
    "Android/LumenPlayer/app/src/main/java/com/duplayer/app/data/OnlineResolver.kt",
    "Android/LumenPlayer/app/src/main/java/com/duplayer/app/ui/photo/PhotoScreens.kt",
    "Android/LumenPlayer/app/src/main/java/com/duplayer/app/ui/online/OnlineScreens.kt",
]
for f in NEW_FILES:
    check("新增文件 " + os.path.basename(f), exists(f))

# ---------- 2. 版本口径 ----------
gradle = read("Android/LumenPlayer/app/build.gradle.kts")
check("versionCode = 21", "versionCode = 21" in gradle)
check('versionName = "3.21"', 'versionName = "3.21"' in gradle)
main = read("Android/LumenPlayer/app/src/main/java/com/duplayer/app/MainActivity.kt")
check("关于页版本 3.21", 'versionName = "3.21"' in main)
check("无遗留 3.20 版本文本", not re.search(r'v3\.20\s*·', main + gradle))

# ---------- 3. 功能接线 ----------
check("MainActivity 接 PhotoLauncher", "PhotoLauncher.openState.collectAsState" in main)
check("MainActivity 接 OnlineLauncher", "OnlineLauncher.openState.collectAsState" in main)
check("MainActivity 挂 MiniPlayerBar", "MiniPlayerBar(" in main)
check("MainActivity 挂相册页", "PhotoBrowserScreen(" in main)
check("MainActivity 挂解析页", "OnlineVideoScreen(" in main)
check("MainActivity 有在线播放入口", "private fun playOnline(" in main)
check("返回键关闭新功能页", "photoOpen ->" in main and "onlineOpen ->" in main)

settings = {
    "经典": "Android/LumenPlayer/app/src/main/java/com/duplayer/app/ui/SettingsScreen.kt",
    "NEO": "Android/LumenPlayer/app/src/main/java/com/duplayer/app/ui/neo/NeoSettings.kt",
    "流体": "Android/LumenPlayer/app/src/main/java/com/duplayer/app/ui/fluid/FluidSettings.kt",
    "iOS": "Android/LumenPlayer/app/src/main/java/com/duplayer/app/ui/ios/IosSettings.kt",
}
for name, rel in settings.items():
    t = read(rel)
    check(name + " 设置页有相册入口", "PhotoLauncher.show()" in t)
    check(name + " 设置页有解析入口", "OnlineLauncher.show()" in t)
check("相册页不在主 UI 首页", "PhotoLauncher" not in read(
    "Android/LumenPlayer/app/src/main/java/com/duplayer/app/ui/HomeScreen.kt"))

# ---------- 4. 权限与网络 ----------
manifest = read("Android/LumenPlayer/app/src/main/AndroidManifest.xml")
for p in ("READ_MEDIA_IMAGES", "READ_MEDIA_VISUAL_USER_SELECTED",
          "READ_MEDIA_VIDEO", "READ_MEDIA_AUDIO", "INTERNET"):
    check("Manifest 权限 " + p, p in manifest)
photo_repo = read("Android/LumenPlayer/app/src/main/java/com/duplayer/app/data/PhotoRepository.kt")
check("相册只做 MediaStore 查询", "MediaStore.Images.Media.EXTERNAL_CONTENT_URI" in photo_repo
      and "delete(" not in photo_repo and "FileOutputStream" not in photo_repo)
resolver = read("Android/LumenPlayer/app/src/main/java/com/duplayer/app/data/OnlineResolver.kt")
check("在线解析不落盘", "FileOutputStream" not in resolver
      and "DownloadManager" not in resolver and "download" not in resolver.lower().replace("download_addr", ""))
check("在线解析覆盖 B 站 playurl", "x/player/playurl" in resolver)
check("在线解析带 Referer/UA", "httpGet" in resolver and 'Referer' in resolver)
online_ui = read("Android/LumenPlayer/app/src/main/java/com/duplayer/app/ui/online/OnlineScreens.kt")
check("解析页明确不支持下载", "不支持下载" in online_ui)

# ---------- 5. 播放链路修复 ----------
engine = read("Android/LumenPlayer/app/src/main/java/com/duplayer/app/player/VlcEngine.kt")
check("引擎支持网络 Referer/UA", "var networkReferer" in engine and ":http-referrer" in engine)
check("MOV 文件头品牌探测接入", engine.count("MediaFormats.isQuickTime(context,") >= 5)
check("字幕设置即时生效", "wasSubtitle.subtitleEnabled" in engine and "scheduleRestore()" in engine)
formats = read("Android/LumenPlayer/app/src/main/java/com/duplayer/app/data/MediaFormats.kt")
check("QuickTime 品牌探测实现", "fun isQuickTime(ctx: Context" in formats and "isQuickTimeBrand" in formats)
check("PiP 长时 / 返回复检", "1800" in main and "900" in main and "reassertVideo" in main)
ios_home = read("Android/LumenPlayer/app/src/main/java/com/duplayer/app/ui/ios/IosHome.kt")
check("iOS 首页授权状态兜底", "LaunchedEffect(tab, folder, query, granted)" in ios_home)

# ---------- 6. Compose 工具链兼容 ----------
check("Compose BOM 2024.09.02", "compose-bom:2024.09.02" in gradle)
photo_ui = read("Android/LumenPlayer/app/src/main/java/com/duplayer/app/ui/photo/PhotoScreens.kt")
check("四套相册布局各自独立", all(k in photo_ui for k in
      ("ClassicGrid(", "NeoGallery(", "FluidGallery(", "IosGallery(")))
check("相册使用 Pager 滑动", "HorizontalPager" in photo_ui and "rememberPagerState" in photo_ui)
mini = read("Android/LumenPlayer/app/src/main/java/com/duplayer/app/ui/MiniPlayerBar.kt")
check("迷你条有实时进度与点击", "LinearProgressIndicator" in mini and "onClick()" in mini)

# ---------- 7. Kotlin 括号平衡 ----------
kt_files = []
for base, _, files in os.walk(SRC):
    for fn in files:
        if fn.endswith(".kt"):
            kt_files.append(os.path.join(base, fn))
bad = [p for p in kt_files if not kt_balance(open(p, encoding="utf-8", errors="replace").read())]
check("全部 Kotlin 文件括号平衡 (%d 个)" % len(kt_files), not bad,
      ", ".join(os.path.basename(x) for x in bad[:5]))

# ---------- 汇总 ----------
ok = sum(1 for _, c, _ in results if c)
for name, c, detail in results:
    print(("[PASS] " if c else "[FAIL] ") + name + (("  -> " + detail) if detail and not c else ""))
print("\n%d/%d 通过" % (ok, len(results)))
sys.exit(0 if ok == len(results) else 1)
