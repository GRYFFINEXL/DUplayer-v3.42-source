import sys, time, re
sys.path.insert(0, '.')
from uitest import adb, tap, dump, shot, texts, logcat_clear, logcat_count

NAME = 'audio_long.mp3'
adb('shell', 'am', 'force-stop', 'com.duplayer.app'); time.sleep(0.6)
adb('shell', 'monkey', '-p', 'com.duplayer.app', '1'); time.sleep(3.0)
logcat_clear()

nodes = dump()
tab = next((b for t, d, b in nodes if t.strip().startswith('音频 ')), None)
print('audio tab:', tab)
if tab: tap((tab[0] + tab[2]) // 2, (tab[1] + tab[3]) // 2, 1.2)
nodes = dump()
item = next((b for t, d, b in nodes if NAME in t), None)
print('mp3 item:', item)
if not item:
    print('MISS', texts()[:20]); sys.exit(1)

# 清除旧进度
adb('shell', 'run-as', 'com.duplayer.app', 'sh', '-c',
    "sed -i '/pos_/d' shared_prefs/duplayer_settings.xml")

tap((item[0] + item[2]) // 2, item[1] - 120, 1.5)
print('PLAY:', texts()[:14])
shot('mp_01_play.png')
time.sleep(18.0)
print('AFTER 18s:', [t for t in texts() if ':' in t][:6])
shot('mp_02_18s.png')

adb('shell', 'input', 'keyevent', '4'); time.sleep(1.4)
print('AFTER BACK:', texts()[:10])
xml = adb('shell', 'run-as', 'com.duplayer.app', 'cat', 'shared_prefs/duplayer_settings.xml')
print('SAVED:', re.findall(r'name="(pos_[^"]+)"\s+value="(\d+)"', xml))
print('resumePlayback flag:', re.findall(r'name="resumePlayback"\s+value="(\w+)"', xml))

nodes = dump()
item2 = next((b for t, d, b in nodes if NAME in t), None)
print('reopen item:', item2)
if item2: tap((item2[0] + item2[2]) // 2, item2[1] - 120, 2.2)
print('REOPEN:', texts()[:14])
shot('mp_03_reopen.png')
time.sleep(2.5)
print('REOPEN +2.5s:', [t for t in texts() if ':' in t][:6])
shot('mp_04_reopen_2s.png')
print('fatal', logcat_count('FATAL EXCEPTION'))
