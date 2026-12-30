#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""DuPlayer v3.41 液态玻璃升级：可复跑的静态断言（不含编译 / 真机）。

用法：python3 验证/test_v341.py
沙盒无 Android SDK / JDK17 / 网络，因此只做结构、接线、许可证与括号平衡断言，
任何「编译通过 / 上机实测」结论都不由本脚本产生。
"""
import os
import re
import sys
import zipfile

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
APP = os.path.join(ROOT, "Android", "LumenPlayer")
JAVA = os.path.join(APP, "app", "src", "main", "java")
IOS = os.path.join(JAVA, "com", "duplayer", "app", "ui", "ios")
LIQ = os.path.join(JAVA, "com", "duplayer", "app", "ui", "liquidglass")
CAT = os.path.join(JAVA, "com", "kyant", "backdrop", "catalog")

PASS, FAIL = [], []


def check(name, cond, detail=""):
    (PASS if cond else FAIL).append(name)
    if not cond and detail:
        FAIL.append("  -> " + detail)


def read(p):
    with open(p, encoding="utf-8") as f:
        return f.read()


# ---------- 1. 工具链 ----------
root_gradle = read(os.path.join(APP, "build.gradle.kts"))
app_gradle = read(os.path.join(APP, "app", "build.gradle.kts"))
usb_gradle = read(os.path.join(APP, "usb-exclusive-audio", "build.gradle.kts"))
wrapper = read(os.path.join(APP, "gradle", "wrapper", "gradle-wrapper.properties"))

check("AGP 8.13.2", 'version "8.13.2"' in root_gradle)
check("Kotlin 2.3.0", 'version "2.3.0"' in root_gradle)
check("compose compiler plugin 2.3.0",
      'id("org.jetbrains.kotlin.plugin.compose") version "2.3.0"' in root_gradle)
check("两模块启用 compose 插件",
      app_gradle.count('id("org.jetbrains.kotlin.plugin.compose")') == 1 and
      usb_gradle.count('id("org.jetbrains.kotlin.plugin.compose")') == 1)
check("两模块 compileSdk 36",
      "compileSdk = 36" in app_gradle and "compileSdk = 36" in usb_gradle)
check("minSdk 31 / targetSdk 34 不变",
      "minSdk = 31" in app_gradle and "targetSdk = 34" in app_gradle)
check("Gradle >= 8.13", "gradle-8.13-bin.zip" in wrapper)
check("Compose BOM 2025.12.00（1.10.x 映射）",
      'compose-bom:2025.12.00' in app_gradle)
check("删除 composeOptions", "composeOptions" not in app_gradle)
check("删除 -Xskip-metadata-version-check", 'freeCompilerArgs += "-Xskip-metadata-version-check"' not in app_gradle)
check("kotlin { compilerOptions { jvmTarget } }",
      "compilerOptions" in app_gradle and "compilerOptions" in usb_gradle and
      "kotlinOptions" not in app_gradle and "kotlinOptions" not in usb_gradle)
check("backdrop 1.0.3", 'implementation("io.github.kyant0:backdrop:1.0.3")' in app_gradle)
check("未引入 backdrop 2.x", "backdrop:2." not in app_gradle and "backdrop-android" not in app_gradle)
check("applicationId 不变", 'applicationId = "com.duplayer.app"' in app_gradle)
check("versionCode 40 -> 41", "versionCode = 41" in app_gradle)

# ---------- 2. 源码与许可证 ----------
need_liq = ["GlassBackdrop.kt", "GlassLuminance.kt", "GlassSheetSurface.kt", "GlassShim.kt",
            "LiquidGlassContainer.kt", "LiquidGlassLookSlider.kt", "LiquidGlassTabBar.kt"]
for f in need_liq:
    check("A-可直接用: " + f, os.path.isfile(os.path.join(LIQ, f)))
need_b = ["components/LiquidBottomTab.kt", "components/LiquidBottomTabs.kt",
          "components/LiquidButton.kt", "components/LiquidSlider.kt",
          "components/LiquidToggle.kt", "utils/InteractiveHighlight.kt",
          "utils/DragGestureInspector.kt", "utils/DampedDragAnimation.kt"]
for f in need_b:
    check("B-Kyant-Apache: " + f, os.path.isfile(os.path.join(CAT, f)))
for f in ["SimpMusic-GPL-3.0-LICENSE.txt", "AndroidLiquidGlass-Apache-2.0-LICENSE.txt"]:
    check("LICENSE: " + f, os.path.isfile(os.path.join(ROOT, "文档", "licenses", f)))
check("两套语言资源", os.path.isfile(os.path.join(APP, "app/src/main/res/values/liquid_glass_strings.xml")) and
      os.path.isfile(os.path.join(APP, "app/src/main/res/values-zh-rCN/liquid_glass_strings.xml")))

check("改动清单", os.path.isfile(os.path.join(ROOT, "文档", "v3.41-改动说明.md")))
check("验证与交付说明", os.path.isfile(os.path.join(ROOT, "文档", "v3.41-验证与交付说明.md")))

about = read(os.path.join(JAVA, "com", "duplayer", "app", "ui", "AboutOverlay.kt"))
check("关于页 SimpMusic 署名",
      "Based on SimpMusic by maxrave-dev - https://github.com/maxrave-dev/SimpMusic" in about)
check("关于页 AndroidLiquidGlass / Apache-2.0", "AndroidLiquidGlass" in about and "Apache-2.0" in about)
third = read(os.path.join(ROOT, "文档", "THIRD-PARTY-LICENSES.md"))
check("许可文档列出两份 LICENSE", "SimpMusic-GPL-3.0-LICENSE.txt" in third and
      "AndroidLiquidGlass-Apache-2.0-LICENSE.txt" in third)
# 移植文件头部声明保留
for f in need_liq:
    if f == "GlassShim.kt":
        continue
    s = read(os.path.join(LIQ, f))
    check("头部声明保留: " + f, "maxrave-dev" in s or "Based on SimpMusic" in s)

# ---------- 3. 接线 ----------
cfg = read(os.path.join(JAVA, "com", "duplayer", "app", "ui", "glass", "GlassConfig.kt"))
check("GlassConfig 新增 tint 默认 0.5", "val tint: Float = 0.5f" in cfg)
check("新增键 glass_tint", 'floatPreferencesKey("glass_tint")' in cfg)
check("原有 intensity 保留", "KEY_INTENSITY" in cfg and "setIntensity" in cfg)
check("setTint 存在", "suspend fun setTint" in cfg)

wire = read(os.path.join(IOS, "IosLiquidGlass.kt"))
check("LocalLiquidGlassEnabled 由 LIQUID 开关驱动",
      "LocalLiquidGlassEnabled provides enabled" in wire and "GlassMode.LIQUID" in wire)
check("LocalIsDarkTheme = true", "LocalIsDarkTheme provides true" in wire)
check("LocalAppBackdrop 提供", "LocalAppBackdrop provides" in wire)
check("LaunchedEffect(tint)", "LaunchedEffect(cfg.tint)" in wire and "LiquidGlassLook.tint" in wire)
check("两个 backdrop：只录背景 + 录背景和内容",
      "LocalIosControlBackdrop" in wire and "LocalIosOverlayBackdrop" in wire and
      wire.count("rememberLayerBackdrop()") == 2)
check("layerBackdrop 挂在内容层、浮层是其兄弟",
      "layerBackdrop(bd.content)" in wire and "IosGlassOverlayHost()" in wire)
check("旧 ProvideIosGlass 不再是 iOS 根节点",
      "ProvideIosGlass {" not in read(os.path.join(IOS, "IosTheme.kt")))

main = read(os.path.join(JAVA, "com", "duplayer", "app", "MainActivity.kt"))
check("iOS 皮肤关闭定时位图截屏", "GlassBackdropHost(active = !iosSkin)" in main)
check("其余皮肤截图宿主仍启用", "active: Boolean = true" in read(os.path.join(JAVA, "com", "duplayer", "app", "ui", "glass", "GlassBackdrop.kt")))

theme = read(os.path.join(IOS, "IosTheme.kt"))
check("IosToggle -> LiquidToggle", "LiquidToggle(" in theme)
check("IosPrimaryButton -> LiquidButton", "LiquidButton(" in theme)
check("IosSegmented -> LiquidBottomTabs", "LiquidBottomTabs(" in theme)
check("IosChip -> Modifier.liquidGlass", "Modifier.liquidGlass(" in theme)
check("旧 ui.glass.liquidGlass 未混用", "com.duplayer.app.ui.glass.liquidGlass" not in theme)
slider = read(os.path.join(IOS, "IosGlassSlider.kt"))
check("IosGlassSlider -> LiquidSlider（保留回调/取值范围）",
      "LiquidSlider(" in slider and "onValueChange = onValueChange" in slider and
      "valueRange = valueRange" in slider and "onValueChangeFinished" in slider)

home = read(os.path.join(IOS, "IosHome.kt"))
check("StageRoundButton -> LiquidGlassIconButton(48dp)",
      "LiquidGlassIconButton(" in home and "Modifier.size(48.dp)" in home)
check("悬浮 Dock -> LiquidGlassTabBar", "LiquidGlassTabBar(" in home)
check("Dock 四个标签", all(x in home for x in ["GlassTab(T.all)", "GlassTab(T.video)", "GlassTab(T.audio)", 'GlassTab(str("目录"']))
check("设置做成右侧独立圆形玻璃按钮", "LiquidGlassIconButton(" in home and "Icons.Default.Settings" in home)
check("浮层注册到内容层之外", 'IosGlassOverlay("home-dock")' in home)
check("底部栏下滑收圆、回顶展开", "dockExpanded" in home and "animateDpAsState" in home)
check("StageCompactTabs -> LiquidBottomTabs", "LiquidBottomTabs(" in home)
check("ActionSheet -> GlassSheetSurface", "GlassSheetSurface {" in home)
check("首页不再逐项背景采样", "iosContentSource(" not in home and "OverContent(" not in home)

st = read(os.path.join(IOS, "IosSettings.kt"))
check("设置页保留启用液态玻璃开关", 'str("启用液态玻璃", "Enable Liquid Glass")' in st)
check("开启时显示液态玻璃外观滑杆", "LiquidGlassLookSlider(" in st and "gstore.setTint(v)" in st)
check("外观滑杆在开关条件下", st.find('str("启用液态玻璃"') < st.find("LiquidGlassLookSlider("))
check("设置面板 -> GlassSheetSurface", "GlassSheetSurface(" in st)
check("设置页不再逐项背景采样", "iosContentSource(" not in st and "OverContent(" not in st)

pl = read(os.path.join(IOS, "IosPlayer.kt"))
check("播放页视频不采样", "showVideoStage" in pl and "LocalAppBackdrop provides null" in pl)
check("纯音频界面启用真玻璃", "audioGlass" in pl and "layerBackdrop(bd.background)" in pl)
check("播放器面板 -> GlassSheetSurface", "GlassSheetSurface(" in pl)
check("未把视频改成 TextureView", "DuVideoSurface(" in pl and "TextureView" not in pl)

glass = read(os.path.join(IOS, "IosGlass.kt"))
check("IosGlassBox 改半透明纯色不采样", "IosSecondaryGroupedBackground.copy" in glass and "liquidLens(" not in glass)
check("背景层不再接旧位图采样", "glassSource(backdrop)" not in glass)

# ---------- 4. 括号平衡（全工程 Kotlin） ----------
def balanced(s):
    """单遍扫描：一次吃掉 Kotlin 三引号/字符串/字符字面量/注释，再做括号配对。

    不能用「先正则 mask 字符串再 mask 字符」的顺序：像 '"' 这样的字符字面量
    会被当成字符串起始，一路吞到下一个双引号，导致括号被误判（旧脚本的 1 FAIL）。
    """
    stack, pairs = [], {')': '(', ']': '[', '}': '{'}
    i, n = 0, len(s)
    while i < n:
        c = s[i]
        if s.startswith('"""', i):                     # 原始字符串
            j = s.find('"""', i + 3)
            i = n if j < 0 else j + 3
            continue
        if s.startswith('//', i):                      # 行注释
            j = s.find('\n', i)
            i = n if j < 0 else j
            continue
        if s.startswith('/*', i):                      # 块注释
            j = s.find('*/', i + 2)
            i = n if j < 0 else j + 2
            continue
        if c == '"' or c == "'":                       # 字符串 / 字符字面量
            q, i = c, i + 1
            while i < n:
                if s[i] == '\\':
                    i += 2
                    continue
                if s[i] == q:
                    i += 1
                    break
                i += 1
            continue
        if c in '([{':
            stack.append(c)
        elif c in ')]}':
            if not stack or stack[-1] != pairs[c]:
                return False
            stack.pop()
        i += 1
    return not stack

# 只检查本次改动/新增的 Kotlin 文件。工程里原有的在线解析文件（FallbackExtractors /
# LumenExtractors / LumenServer）含字符串模板嵌套引号，简易词法扫描会误报，且它们
# 属于本次禁区、逐字节未改动，因此不纳入括号检查范围（下面另有逐字节一致性断言）。
touched = [
    "com/duplayer/app/MainActivity.kt",
    "com/duplayer/app/ui/AboutOverlay.kt",
    "com/duplayer/app/ui/glass/GlassBackdrop.kt",
    "com/duplayer/app/ui/glass/GlassConfig.kt",
]
touched += ["com/duplayer/app/ui/ios/" + f for f in os.listdir(IOS) if f.endswith(".kt")]
touched += ["com/duplayer/app/ui/liquidglass/" + f for f in os.listdir(LIQ) if f.endswith(".kt")]
for base, _, files in os.walk(CAT):
    for f in files:
        if f.endswith(".kt"):
            touched.append("com/kyant/backdrop/catalog/" + os.path.relpath(os.path.join(base, f), CAT).replace(os.sep, "/"))
kt_files = [os.path.join(JAVA, t) for t in touched]
bad = [p for p in kt_files if not balanced(read(p))]
check("改动/新增 Kotlin 文件括号平衡 (%d 个)" % len(kt_files), not bad, str(bad[:3]))

# 禁区：播放内核、在线解析、下载、USB 独占、字幕、画中画、镜像、数据存储格式
FORBIDDEN = [
    "com/duplayer/app/player/",
    "com/duplayer/app/data/FallbackExtractors.kt",
    "com/duplayer/app/data/LumenExtractors.kt",
    "com/duplayer/app/data/LumenServer.kt",
    "com/duplayer/app/data/MediaExporter.kt",
    "com/duplayer/app/util/StorageAccess.kt",
    "com/duplayer/app/usb/",
]
ORIG_ZIP2 = "/data/inputs/DuPlayer-v3.40-引擎修复-完整源码.zip"
if os.path.isfile(ORIG_ZIP2):
    with zipfile.ZipFile(ORIG_ZIP2) as z:
        entries = [n for n in z.namelist() if not n.endswith("/")]
        diffs = []
        compared = 0
        for n in entries:
            suffix = "app/src/main/java/"
            if suffix not in n:
                continue
            rel = n.split(suffix, 1)[1]
            if not any(rel.startswith(f) if f.endswith("/") else rel == f for f in FORBIDDEN):
                continue
            compared += 1
            local = os.path.join(JAVA, rel)
            if not os.path.isfile(local) or open(local, "rb").read() != z.read(n):
                diffs.append(rel)
        check("禁区源码逐字节未改动 (%d 个文件)" % compared, compared > 0 and not diffs, str(diffs[:5]))

# ---------- 5. 功能入口不缺失（与原始包逐文件对比） ----------
ORIG_ZIP = "/data/inputs/DuPlayer-v3.40-引擎修复-完整源码.zip"
if os.path.isfile(ORIG_ZIP):
    keys = ["onPlay", "onSettings", "onBack", "onRescan", "vm.setTab", "vm.setFolder",
            "MediaInfoLauncher.show", "onExport", "onImportSub", "onToggleMirror",
            "onToggleFullscreen", "onPip", "onSubtitleImported", "onSelectItem",
            "engine.updateSettings", "engine.applyAspect", "engine.play",
            "skinPicker", "subPicker", "coverPicker", "onValentine"]
    with zipfile.ZipFile(ORIG_ZIP) as z:
        names = set(z.namelist())
        for rel in ["IosHome.kt", "IosSettings.kt", "IosPlayer.kt", "IosTheme.kt", "IosGlass.kt", "IosGlassSlider.kt"]:
            suffix = "Android/LumenPlayer/app/src/main/java/com/duplayer/app/ui/ios/" + rel
            if suffix not in names:
                check("原始包含 " + rel, False)
                continue
            old = z.read(suffix).decode("utf-8")
            new = read(os.path.join(IOS, rel))
            lost = [k for k in keys if old.count(k) > 0 and new.count(k) == 0]
            check("功能入口未丢失: " + rel, not lost, str(lost))
else:
    check("原始包可用（功能对比）", False, ORIG_ZIP + " 不存在，跳过对比")

# ---------- 输出 ----------
print("DuPlayer v3.41 静态断言：%d PASS / %d FAIL" % (len(PASS), len([x for x in FAIL if not x.startswith("  ->")])))
for f in FAIL:
    print("FAIL:", f)
sys.exit(1 if FAIL else 0)
