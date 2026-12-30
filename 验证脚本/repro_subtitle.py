"""隔离复现 v2：真正播放视频 + SAF 导入 SRT，测量 vout 失败出现在后台还是返回前台。"""
import time, sys
sys.path.insert(0, r"C:\Users\JARED\WorkBuddy\2026-11-22-14-37-42")
from uitest import adb, tap, tap_text, shot, texts, dump, find, logcat_count, logcat_tail, logcat_clear

P = r"video output creation failed"

def mark(tag):
    print("[%s] vout failures = %d" % (tag, logcat_count(P)))

def keyevent(k, wait=0.6):
    adb("shell", "input", "keyevent", str(k))
    time.sleep(wait)

# 回到应用首页
adb("shell", "am", "force-stop", "com.duplayer.app")
time.sleep(0.6)
adb("shell", "monkey", "-p", "com.duplayer.app", "1")
time.sleep(3.0)
print("launch texts:", texts()[:12])
logcat_clear()
print("== 0. 视频分类 ==")
tap(344, 588, 1.0)
print("filter texts:", texts()[:12])
b = None
for t, d, box in dump():
    if t.endswith(".mp4") or t.endswith(".mkv"):
        b = box
        print("video item:", t, box)
        break
if not b:
    print("!! 未找到视频")
    sys.exit(1)
tap((b[0] + b[2]) // 2, (b[1] + b[3]) // 2 - 160, 2.5)
print("== 1. 播放页 ==")
print(texts()[:30])
shot("h11_video.png")
mark("视频播放稳定")

print("== 2. 更多面板 ==")
tap(540, 1000, 0.5)          # 先唤出控件
tap_text("更多", 0.9)
if not find("导入外挂字幕"):
    tap(865, 222, 0.9)
print("panel:", [t for t in texts() if "字幕" in t or "音频" in t or "镜像" in t])
shot("h12_panel.png")

print("== 3. 打开 SAF ==")
tap_text("导入外挂字幕", 1.8)
shot("h13_picker.png")
mark("SAF 打开(后台)")
time.sleep(3)
mark("SAF 停留 3s")
print("picker texts:", texts()[:12])

print("== 4. 选择 SRT 卡片 ==")
b = find("manual_bom.srt")
print("srt node:", b)
cx = (b[0] + b[2]) // 2 if b else 296
tap(cx, 1000, 2.5)
shot("h14_after.png")
mark("返回前台")
time.sleep(2)
mark("返回前台 +2s")
print("== 5. 关键日志 ==")
for l in logcat_tail("video output creation failed|can't get Subtitles Surface|no frame|addSlave|subtitle", 20):
    print("   ", l[:170])
print("== 6. 界面文本 ==")
print(texts()[:30])
