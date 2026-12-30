"""回归冒烟：PiP、音频模式、镜像、返回、控件隐藏。"""
import sys, time
sys.path.insert(0, r"C:\Users\JARED\WorkBuddy\2026-11-22-14-37-42")
from uitest import adb, tap, tap_text, shot, texts, find, dump, logcat_count, logcat_clear

adb("shell", "am", "force-stop", "com.duplayer.app")
time.sleep(0.5)
adb("shell", "monkey", "-p", "com.duplayer.app", "1")
time.sleep(3.0)
logcat_clear()

tap(344, 588, 0.9)   # 视频分类
b = None
for t, d, box in dump():
    if t == "test_h264.mp4":
        b = box; break
tap((b[0] + b[2]) // 2, (b[1] + b[3]) // 2 - 160, 2.5)
print("player:", texts()[:14])
shot("g01_video.png")

print("== 镜像翻转 ==")
if not find("镜像"):
    tap(540, 1000, 0.4)
tap(752, 2104, 1.0)     # 镜像按钮
print("  ", texts()[:12])
shot("g02_mirror.png")
tap(752, 2104, 1.0)     # 关镜像

print("== 音频模式 ==")
tap(540, 1000, 0.4)
tap_text("更多", 0.8)
b = find("音频模式")
if b:
    tap(965, (b[1] + b[3]) // 2, 1.0)   # 开关在右侧
print("  ", texts()[:12])
shot("g03_audio_mode.png")

print("== 关音频模式 ==")
b = find("音频模式")
if b:
    tap(965, (b[1] + b[3]) // 2, 1.0)
tap(970, 246, 0.6)

print("== 画中画 ==")
if not find("小窗"):
    tap(540, 1000, 0.4)
tap(1007, 2104, 1.6)
shot("g04_pip.png")
print("  pip texts:", texts()[:10])
print("  in pip:", adb("shell", "dumpsys", "activity", "activities").count("mState=PIP") > 0
      or "PIP" in adb("shell", "dumpsys", "activity", "activities")[:0])
# 点击小窗恢复全屏
tap(740, 1575, 1.6)
shot("g05_pip_back.png")
print("  back texts:", texts()[:14])

print("== 返回首页 ==")
tap(75, 205, 1.2)
print("  home:", texts()[:8])
shot("g06_home.png")

print("== 稳定性 ==")
print("  vout:", logcat_count(r"video output creation failed"))
print("  fatal/anr:", logcat_count(r"FATAL EXCEPTION|ANR in com.duplayer.app"))
print("  pid:", adb("shell", "pidof", "com.duplayer.app").strip())
