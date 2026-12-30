"""v3.2 字幕 SAF 往返回归：确认本轮改动没有破坏 v3.0 的字幕修复。"""
import sys, time
sys.path.insert(0, r"C:\Users\JARED\WorkBuddy\2026-11-22-14-37-42")
from uitest import adb, tap, shot, texts, dump, find, logcat_count, logcat_clear

P = "video output creation failed"

def nodes_retry(n=4):
    for _ in range(n):
        d = dump()
        if d: return d
        time.sleep(0.4)
    return []

def center(b): return ((b[0]+b[2])//2, (b[1]+b[3])//2)

adb("shell", "am", "force-stop", "com.duplayer.app")
time.sleep(0.6)
adb("shell", "monkey", "-p", "com.duplayer.app", "1")
time.sleep(3.0)
logcat_clear()

# 视频分类
n = nodes_retry()
tab = next((b for t,d,b in n if t.startswith("视频 ")), None)
if tab: tap(*center(tab), 0.9)
n = nodes_retry()
item = next((b for t,d,b in n if t == "test_h264.mp4"), None)
print("video item:", item)
if not item: sys.exit("!! 未找到视频")
tap(item[0]+120, item[1]-120, 2.0)

# 确保控件可见并打开更多面板
more = None
for i in range(4):
    n = nodes_retry()
    more = next((b for t,d,b in n if "更多" in d or "more" in d.lower()), None)
    if more: break
    tap(540, 1100, 0.6)
print("more btn:", more)
if not more: sys.exit("!! 未找到更多按钮")
tap(*center(more), 1.3)
n = nodes_retry()
print("panel labels:", [t for t,d,_ in n if t][:22])
imp = next((b for t,d,b in n if "导入外挂字幕" in t), None)
print("import node:", imp)
if not imp: sys.exit("!! 未找到导入外挂字幕")
tap(*center(imp), 2.0)
print("picker:", texts()[:14])
shot("v32_G0_picker.png")
print("vout @ SAF open:", logcat_count(P))
time.sleep(2.0)
print("vout @ SAF 2s:", logcat_count(P))

# 选择器里找 manual_bom.srt（必要时清理筛选）
srt = None
for i in range(3):
    n = nodes_retry()
    srt = next((b for t,d,b in n if "manual_bom.srt" in t), None)
    if srt: break
    # 清掉可能残留的筛选 chip
    n2 = nodes_retry()
    chip = next((b for t,d,b in n2 if t in ("Audio", "音频", "Images", "图片")), None)
    if chip: tap(*center(chip), 0.8)
print("srt node:", srt)
if srt:
    tap(srt[0]+40, srt[1]-60, 2.5)
else:
    tap(296, 1000, 2.5)
shot("v32_G1_after_import.png")
print("after import:", texts()[:16])
print("vout @ return:", logcat_count(P))
time.sleep(2.5)
print("vout @ return+2.5s:", logcat_count(P))
print("subtitle-surface warn:", logcat_count("can't get Subtitles Surface"))
print("FATAL:", logcat_count("FATAL EXCEPTION"), "ANR:", logcat_count("ANR in com.duplayer.app"))
print("private subs:", adb("shell","run-as","com.duplayer.app","ls","-t","files/subtitles").splitlines()[:3])
shot("v32_G2_final.png")
