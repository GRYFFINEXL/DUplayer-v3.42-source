"""最终验收：无同名字幕视频 + UTF-8 BOM / GB18030 手动导入 SRT。"""
import sys, time
sys.path.insert(0, r"C:\Users\JARED\WorkBuddy\2026-11-22-14-37-42")
from uitest import adb, tap, tap_text, shot, texts, dump, find, logcat_count, logcat_clear

def mark(tag):
    print("[%-22s] vout=%d  subtitlesSurfaceWarn=%d  ANR=%d" % (
        tag,
        logcat_count(r"video output creation failed"),
        logcat_count(r"can't get Subtitles Surface"),
        logcat_count(r"FATAL EXCEPTION|ANR in com.duplayer.app")))

def import_srt(filename, tag):
    tap(540, 1000, 0.4)          # 唤出控件
    tap_text("更多", 0.8)
    if not find("导入外挂字幕"):
        tap(865, 222, 0.8)
    tap_text("导入外挂字幕", 1.6)
    # SAF 会记住上次的分类筛选；若被过滤，先点掉选中的分类
    if find("No matches"):
        for chip in [(180, 469), (478, 469), (750, 469), (980, 469)]:
            tap(chip[0], chip[1], 0.4)
            if not find("No matches"):
                break
    shot(tag + "_picker.png")
    b = find(filename)
    if not b:
        print("  picker miss", filename, texts()[:12])
        return False
    # 文件卡片中心（Downloads 双列网格）
    cx = (b[0] + b[2]) // 2
    tap(cx, 1000, 2.2)
    shot(tag + "_after.png")
    print("  imported", filename, "->", texts()[:12])
    mark(tag)
    return True

adb("shell", "am", "force-stop", "com.duplayer.app")
time.sleep(0.5)
adb("shell", "monkey", "-p", "com.duplayer.app", "1")
time.sleep(3.0)
logcat_clear()

print("== 打开无同名字幕的 MKV ==")
tap(344, 588, 0.9)
b = None
for t, d, box in dump():
    if t == "test_mkv.mkv":
        b = box
        print("  card:", t, box)
        break
if not b:
    print("!! 未找到 test_mkv.mkv")
    sys.exit(1)
tap((b[0] + b[2]) // 2, (b[1] + b[3]) // 2 - 160, 3.0)
print("  player:", texts()[:18])
shot("w01_mkv.png")
mark("MKV 播放稳定")

print("== 导入 UTF-8 BOM SRT ==")
import_srt("manual_bom.srt", "w02_bom")
tap(970, 220, 0.7)     # 关更多面板
tap(540, 1956, 0.4)    # 暂停
tap(200, 1774, 0.6)    # 跳到 ~1s
print("  time:", texts()[:9])
shot("w03_bom_text.png")

print("== 导入 GB18030 SRT ==")
tap(540, 1000, 0.4)
import_srt("manual_gbk.srt", "w04_gbk")
tap(970, 220, 0.7)
print("== 字幕轨列表 ==")
tap(375, 2104, 1.0)
print("  ", texts()[:18])
shot("w05_tracks.png")

print("== 最终统计 ==")
mark("最终")
print("pid:", adb("shell", "pidof", "com.duplayer.app").strip())
print("subtitle private files:")
print(adb("shell", "run-as", "com.duplayer.app", "ls", "files/subtitles"))
