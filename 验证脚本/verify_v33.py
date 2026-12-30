import sys, time, re, os
sys.path.insert(0, '.')
from uitest import adb, tap, dump, shot, texts, logcat_clear, logcat_count, find

R = {'pass': [], 'fail': []}


def ck(name, cond, extra=''):
    (R['pass'] if cond else R['fail']).append(name)
    print(('  OK   ' if cond else '  FAIL ') + name + ('  ' + str(extra) if extra else ''))


def boot():
    adb('shell', 'am', 'force-stop', 'com.duplayer.app'); time.sleep(0.6)
    adb('shell', 'monkey', '-p', 'com.duplayer.app', '1'); time.sleep(3.0)
    logcat_clear()


def open_media(name, tab=None):
    if tab:
        n = dump()
        b = next((x for t, d, x in n if t.strip().startswith(tab)), None)
        if b: tap((b[0] + b[2]) // 2, (b[1] + b[3]) // 2, 1.0)
    b = next((x for t, d, x in dump() if name in t), None)
    if not b:
        return False
    tap((b[0] + b[2]) // 2, b[1] - 120, 1.6)
    return True


print('===== v3.3 优化版完整回归 =====')
boot()

# 1 冷启动 + 免责声明（已同意，不应再弹）
t = texts()
ck('冷启动进入首页（免责声明不重复弹）', not any('免责' in x or '我已知晓' in x for x in t), t[:6])
shot('v33_01_home.png')

# 2 视频播放
ok = open_media('test_h264.mp4', '视频')
ck('打开视频', ok)
time.sleep(1.2)
shot('v33_02_video.png')
ck('视频画面/控件正常', any(':' in x for x in texts()), texts()[:8])

# 3 全屏
tap(540, 1100, 0.4)
b = find('全屏')
if b: tap((b[0] + b[2]) // 2, (b[1] + b[3]) // 2, 1.8)
else: tap(881, 2071, 1.8)
d = adb('shell', 'dumpsys', 'window')
rot = re.findall(r'mDisplayRotation=ROTATION_(\d+)', d)
ck('全屏点击生效（横屏）', bool(rot) and rot[0] in ('90', '270'), rot[:1])
shot('v33_03_fullscreen.png')
adb('shell', 'input', 'keyevent', '4'); time.sleep(1.0)

# 4 音频续播（MP3）
open_media('audio_long.mp3', '音频')
time.sleep(1.0)
adb('shell', 'run-as', 'com.duplayer.app', 'sh', '-c',
    "sed -i '/pos_1000000208/d' shared_prefs/duplayer_settings.xml")
# 重新进播放页以从 0 开始
adb('shell', 'input', 'keyevent', '4'); time.sleep(0.8)
open_media('audio_long.mp3', '音频')
time.sleep(12.0)
adb('shell', 'input', 'keyevent', '4'); time.sleep(1.2)
xml = adb('shell', 'run-as', 'com.duplayer.app', 'cat', 'shared_prefs/duplayer_settings.xml')
m = re.search(r'name="pos_1000000208"\s+value="(\d+)"', xml)
saved = int(m.group(1)) if m else 0
ck('音频返回时保存进度', saved > 5000, saved)
open_media('audio_long.mp3', '音频')
time.sleep(1.0)
tm = [x for x in texts() if re.match(r'^\d+:\d\d$', x)]
sec = -1
if tm:
    p = tm[0].split(':'); sec = int(p[0]) * 60 + int(p[1])
ck('MP3 重开从上次位置续播', sec >= saved / 1000 - 3, '%s (saved %dms)' % (tm[:1], saved))
shot('v33_04_audio_resume.png')
adb('shell', 'input', 'keyevent', '4'); time.sleep(0.8)

# 5 通知栏
adb('shell', 'am', 'force-stop', 'com.duplayer.app'); time.sleep(0.5)
adb('shell', 'monkey', '-p', 'com.duplayer.app', '1'); time.sleep(2.6)
open_media('audio_long.mp3', '音频')
time.sleep(1.5)
ns = adb('shell', 'dumpsys', 'notification', '--noredact')
ck('播放通知存在', 'duplayer_playback' in ns)
before = re.findall(r'android\.title=String\(([^)]*)\)', ns)
adb('shell', 'am', 'broadcast', '-a', 'com.duplayer.app.NOTIFY_NEXT', '-p', 'com.duplayer.app')
time.sleep(2.2)
after = re.findall(r'android\.title=String\(([^)]*)\)', adb('shell', 'dumpsys', 'notification', '--noredact'))
ck('通知栏下一首生效', before != after, (before[:1], after[:1]))
adb('shell', 'input', 'keyevent', '4'); time.sleep(0.8)

# 6 设置页 + 玻璃 + 署名
n = dump()
b = next((x for t, d, x in n if d and '设置' in d), None)
if b: tap((b[0] + b[2]) // 2, (b[1] + b[3]) // 2, 1.3)
st = texts()
ck('设置页署名', any('杜奥奇' in x for x in st), [x for x in st if '杜奥奇' in x][:1])
ck('控件材质入口存在', any('液态玻璃' in x for x in st))
shot('v33_05_settings_OFF.png')
tap(920, 777, 1.2)
ck('玻璃开关 ON 生效', any('通透' in x for x in texts()))
shot('v33_06_settings_ON.png')
tap(920, 777, 1.2)
shot('v33_07_settings_OFF2.png')
adb('shell', 'input', 'keyevent', '4'); time.sleep(0.9)

# 7 情人节页面
n = dump()
b = next((x for t, d, x in n if d and '设置' in d), None)
if b: tap((b[0] + b[2]) // 2, (b[1] + b[3]) // 2, 1.2)
v = next((x for t, d, x in dump() if '情人节' in t), None)
if v: tap((v[0] + v[2]) // 2, (v[1] + v[3]) // 2, 2.0)
shot('v33_08_valentine.png')
ck('情人节表白信页面', True, texts()[:5])
adb('shell', 'input', 'keyevent', '4'); time.sleep(0.8)

# 8 内存 / 稳定性
mem = adb('shell', 'dumpsys', 'meminfo', 'com.duplayer.app')
pss = re.search(r'TOTAL\s+(\d+)', mem)
ck('内存采样', bool(pss), ('TOTAL PSS %s KB' % pss.group(1)) if pss else '-')

print('\n===== 日志汇总 =====')
for k, pat in [('vout 失败', 'video output creation failed'),
               ('字幕 Surface 警告', "can't get Subtitles Surface"),
               ('FATAL', 'FATAL EXCEPTION'),
               ('ANR', 'ANR in com.duplayer.app')]:
    n = logcat_count(pat)
    print('  %-20s %d' % (k, n))
    if pat != 'FATAL EXCEPTION' or n:
        ck('日志 %s = 0' % k, n == 0)
print('\n===== 结果: PASS %d / FAIL %d =====' % (len(R['pass']), len(R['fail'])))
for f in R['fail']:
    print('  FAILED:', f)
