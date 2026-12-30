"""DuPlayer 模拟器 UI 回归辅助脚本（仅用于测试，不参与 APK 构建）。"""
import re, subprocess, sys, time, os

# 换机器时设置环境变量 DU_ADB / DU_ROOT 即可，无需改任何脚本：
#   Windows: set DU_ADB=C:\path\to\adb.exe && set DU_ROOT=C:\path\to\workdir
#   macOS/Linux: export DU_ADB=/path/to/adb
ADB = os.environ.get("DU_ADB") or r"C:\Users\JARED\.gradle-tools\sdk\platform-tools\adb.exe"
ROOT = os.environ.get("DU_ROOT") or r"C:\Users\JARED\WorkBuddy\2026-11-22-14-37-42"

def adb(*args, quiet=True):
    p = subprocess.run([ADB] + list(args), capture_output=True, text=True,
                       encoding="utf-8", errors="replace")
    if not quiet and p.stdout.strip():
        print(p.stdout.strip())
    return p.stdout

def dump():
    adb("shell", "uiautomator", "dump", "/sdcard/du_win.xml")
    adb("pull", "/sdcard/du_win.xml", os.path.join(ROOT, "du_win.xml"))
    with open(os.path.join(ROOT, "du_win.xml"), "r", encoding="utf-8", errors="replace") as f:
        raw = f.read()
    out = []
    for m in re.finditer(r'<node\s([^>]*?)/?>', raw):
        a = m.group(1)
        t = re.search(r'text="([^"]*)"', a)
        d = re.search(r'content-desc="([^"]*)"', a)
        b = re.search(r'bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"', a)
        if not b:
            continue
        x1, y1, x2, y2 = map(int, b.groups())
        out.append((t.group(1) if t else "", d.group(1) if d else "",
                    (x1, y1, x2, y2)))
    return out

def find(keyword, nodes=None):
    for t, d, b in nodes or dump():
        if keyword in t or keyword in d:
            return b
    return None

def tap_text(keyword, wait=0.7):
    b = find(keyword)
    if not b:
        print("  [MISS] %s" % keyword)
        return False
    tap((b[0] + b[2]) // 2, (b[1] + b[3]) // 2, wait)
    print("  [TAP ] %s @ %d,%d" % (keyword, (b[0]+b[2])//2, (b[1]+b[3])//2))
    return True

def tap(x, y, wait=0.7):
    adb("shell", "input", "tap", str(x), str(y))
    time.sleep(wait)

def shot(name):
    adb("shell", "screencap", "-p", "/sdcard/du_s.png")
    adb("pull", "/sdcard/du_s.png", os.path.join(ROOT, name))
    print("  [SHOT] " + name)

def texts():
    return [t for t, d, b in dump() if t]

def logcat_count(pattern):
    s = adb("logcat", "-d")
    return len(re.findall(pattern, s))

def logcat_tail(pattern, n=12):
    s = adb("logcat", "-d")
    return [l for l in s.splitlines() if re.search(pattern, l)][-n:]

def logcat_clear():
    adb("logcat", "-c")

if __name__ == "__main__":
    print("UI texts:", texts()[:40])
