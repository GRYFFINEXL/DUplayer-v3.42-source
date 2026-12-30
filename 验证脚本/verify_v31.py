"""v3.1 回归：bug 修复 + 新增功能 + 液态玻璃开关。"""
import sys, time
sys.path.insert(0, r"C:\Users\JARED\WorkBuddy\2026-11-22-14-37-42")
from uitest import adb, tap, tap_text, shot, texts, find, dump, logcat_count, logcat_clear

def mark(tag):
    print("[%-20s] vout=%d fatal=%d anr=%d" % (
        tag, logcat_count("video output creation failed"),
        logcat_count("FATAL EXCEPTION"),
        logcat_count("ANR in com.duplayer.app")))

adb("shell", "am", "force-stop", "com.duplayer.app")
time.sleep(0.5)
adb("shell", "monkey", "-p", "com.duplayer.app", "1")
time.sleep(3.0)
logcat_clear()
print("== 首页 ==")
print(texts()[:10])
shot("v31_01_home.png")

print("== 视频分类 + 播放 ==")
tap(344, 588, 0.9)
b = [box for t, d, box in dump() if t == "test_h264.mp4"]
if not b:
    print("!! no video"); sys.exit(1)
b = b[0]
tap((b[0]+b[2])//2, (b[1]+b[3])//2 - 160, 2.5)
print(texts()[:14])
shot("v31_02_play.png")
mark("播放")

print("== 镜像 ==")
mir = find("镜像")
print("镜像 node", mir)
if mir:
    tap((mir[0]+mir[2])//2, (mir[1]+mir[3])//2, 1.0)
shot("v31_03_mirror.png")
mark("镜像")

print("== 全屏 ==")
fs = find("全屏")
print("全屏 node", fs)
if fs:
    tap((fs[0]+fs[2])//2, (fs[1]+fs[3])//2, 1.2)
shot("v31_04_fullscreen.png")
print("bars hidden:", "1.0×" not in texts())
mark("全屏")

print("== 通知栏 ==")
adb("shell", "cmd", "notification", "poll", "--noredact")
print("notif:", texts()[:5])

print("== 返回 + 再进（续播） ==")
tap(75, 205, 1.0)
print("home:", texts()[:6])
tap(344, 588, 0.8)
b = [box for t, d, box in dump() if t == "test_h264.mp4"]
tap((b[0][0]+b[0][2])//2, (b[0][1]+b[0][3])//2-160, 2.0)
print("resume texts:", texts()[:10])
shot("v31_05_resume.png")
mark("续播")

print("== 设置页 ==")
tap(75, 205, 0.8)
s = find("设置")
if s: tap((s[0]+s[2])//2, (s[1]+s[3])//2, 1.0)
print("settings:", texts()[:20])
shot("v31_06_settings.png")

print("== 情人节入口 ==")
v = find("情人节皮肤")
print("valentine node", v)
if v:
    tap((v[0]+v[2])//2, (v[1]+v[3])//2, 2.0)
    print("after valentine:", texts()[:10])
    shot("v31_07_valentine.png")

print("== 回主页 + 设置液态玻璃 ==")
tap(75, 205, 1.0)
s = find("设置")
if s: tap((s[0]+s[2])//2, (s[1]+s[3])//2, 1.0)
g = find("iOS 27 液态玻璃")
print("glass node", g)
if g:
    tap((g[0]+g[2])//2, (g[1]+g[3])//2, 1.2)
    shot("v31_08_glass_on.png")
print("glass texts:", [t for t in texts() if "通透" in t or "液态" in t or "控件材质" in t])
mark("最终")
print("pid:", adb("shell", "pidof", "com.duplayer.app").strip())
