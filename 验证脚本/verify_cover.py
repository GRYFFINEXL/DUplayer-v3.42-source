"""验收：音频播放页自定义封面海报 + 恢复默认。"""
import sys, time
sys.path.insert(0, r"C:\Users\JARED\WorkBuddy\2026-11-22-14-37-42")
from uitest import adb, tap, tap_text, shot, texts, find, dump, logcat_count, logcat_clear

adb("shell", "am", "force-stop", "com.duplayer.app")
time.sleep(0.5)
adb("shell", "monkey", "-p", "com.duplayer.app", "1")
time.sleep(3.0)
logcat_clear()

print("== 打开音频 ==")
b = None
for t, d, box in dump():
    if t.endswith(".mp3"):
        b = box
        print("  audio:", t, box)
        break
tap((b[0] + b[2]) // 2, (b[1] + b[3]) // 2 - 160, 2.0)
print("  player:", texts()[:18])
shot("c01_audio_default.png")

print("== 更多 → 更换封面 ==")
tap(540, 1000, 0.5)     # 唤出控件（音频页默认已隐藏）
tap_text("更多", 0.9)
if not find("更换封面"):
    tap(865, 222, 0.8)
print("  panel:", [t for t in texts() if "封面" in t])
shot("c02_panel.png")
tap_text("更换封面", 1.8)
print("  picker:", texts()[:16])
shot("c03_picker.png")
# 图片选择器：可能在 Recent / Downloads，切到 Downloads 再选
if not find("cover_test.png"):
    tap(77, 202, 0.8)          # 打开侧栏切换根目录
    tap_text("Downloads", 1.2)
    print("  after root:", texts()[:16])
b = find("cover_test.png")
print("  cover bounds:", b)
if b:
    tap((b[0] + b[2]) // 2, max(b[1] - 190, 300), 2.2)
else:
    print("  !! 图片未列出，尝试固定坐标")
    tap(296, 1000, 2.2)
print("  after pick:", texts()[:12])
shot("c04_custom_cover.png")

print("== 恢复默认封面 ==")
tap_text("更多", 0.9)
tap_text("恢复默认封面", 1.4)
shot("c05_reset_cover.png")
print("  toast/text:", texts()[:14])
print("== 稳定性 ==")
print("  vout:", logcat_count(r"video output creation failed"))
print("  fatal/anr:", logcat_count(r"FATAL EXCEPTION|ANR in com.duplayer.app"))
print("  pid:", adb("shell", "pidof", "com.duplayer.app").strip())
