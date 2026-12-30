import sys, time, re, statistics, os
sys.path.insert(0, '.')
from uitest import adb, tap, dump, texts, shot

PKG = 'com.duplayer.app'


def install(apk):
    r = adb('install', '-r', apk)
    print('  install:', r.strip().splitlines()[-1] if r.strip() else '?')
    time.sleep(1.0)


def launch_ms():
    adb('shell', 'am', 'force-stop', PKG)
    time.sleep(0.8)
    r = adb('shell', 'am', 'start', '-W', '-n', PKG + '/.MainActivity')
    m = re.search(r'TotalTime:\s*(\d+)', r)
    time.sleep(2.5)
    return int(m.group(1)) if m else None


def pss_kb():
    r = adb('shell', 'dumpsys', 'meminfo', PKG)
    m = re.search(r'TOTAL\s+(\d+)', r)
    return int(m.group(1)) if m else None


def play_video():
    # 冷启动后点击视频 tab 里的 test_h264.mp4
    n = dump()
    tab = next((b for t, d, b in n if t.strip().startswith('视频 ')), None)
    if tab:
        tap((tab[0] + tab[2]) // 2, (tab[1] + tab[3]) // 2, 1.0)
    n = dump()
    it = next((b for t, d, b in n if t == 'test_h264.mp4'), None)
    if it:
        tap(it[0] + 120, it[1] - 120, 1.6)
        return True
    return False


def measure(tag):
    print('\n===== %s =====' % tag)
    launches = [launch_ms() for _ in range(3)]
    launches = [x for x in launches if x]
    print('  启动 TotalTime(ms):', launches, '中位', statistics.median(launches) if launches else '-')

    # 播放同一视频稳定后采 PSS
    ok = play_video()
    time.sleep(4.0)
    vals = []
    for _ in range(4):
        v = pss_kb()
        if v:
            vals.append(v)
        time.sleep(1.2)
    print('  播放中 TOTAL PSS(KB):', vals, '中位', statistics.median(vals) if vals else '-',
          '| video opened:', ok)
    adb('shell', 'input', 'keyevent', '4')
    time.sleep(0.8)
    return (statistics.median(launches) if launches else 0,
            statistics.median(vals) if vals else 0)


if __name__ == '__main__':
    mode = sys.argv[1] if len(sys.argv) > 1 else 'both'
    ROOT = r'C:\Users\JARED\WorkBuddy\2026-11-22-14-37-42'
    OPT = os.path.join(ROOT, '_opt_signed.apk')
    DBG = os.path.join(ROOT, 'DuPlayer-Android.apk')  # 原 debug 版
    res = {}
    if mode in ('opt', 'both'):
        install(OPT)
        res['优化版 release'] = measure('优化版 release (142.7MB)')
    if mode in ('dbg', 'both'):
        install(DBG)
        res['原版 debug'] = measure('原版 debug (235.4MB)')
    if len(res) == 2:
        (l1, m1), (l2, m2) = res['优化版 release'], res['原版 debug']
        print('\n===== 对比 =====')
        print('  启动耗时: %.0f ms -> %.0f ms (%.1f%%)' % (l2, l1, 100 * (l1 - l2) / max(1, l2)))
        print('  播放 PSS: %.0f KB -> %.0f KB (%.1f%%)' % (m2, m1, 100 * (m1 - m2) / max(1, m2)))
    # 最终装回优化版
    install(OPT)
    print('\n已装回优化版 APK')
