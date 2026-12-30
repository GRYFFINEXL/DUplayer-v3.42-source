import sys, os, time, re, wave, struct, math
sys.path.insert(0, '.')
from uitest import adb, tap, dump, shot, texts, logcat_clear, logcat_count

WAV = 'audio_resume_180s.wav'
if not os.path.exists(WAV):
    w = wave.open(WAV, 'wb'); w.setnchannels(1); w.setsampwidth(2); w.setframerate(22050)
    frames = []
    for i in range(22050 * 180):
        v = int(5000 * math.sin(2 * math.pi * 330 * i / 22050))
        frames.append(struct.pack('<h', v))
    w.writeframes(b''.join(frames)); w.close()
print('wav size', os.path.getsize(WAV))

adb('push', WAV, '/sdcard/Music/audio_resume_180s.wav')
adb('shell', 'am', 'broadcast', '-a', 'android.intent.action.MEDIA_SCANNER_SCAN_FILE',
    '-d', 'file:///sdcard/Music/audio_resume_180s.wav')

adb('shell', 'am', 'force-stop', 'com.duplayer.app'); time.sleep(0.5)
adb('shell', 'monkey', '-p', 'com.duplayer.app', '1'); time.sleep(3.0)
logcat_clear()

nodes = dump()
# 打印所有标签与文件名节点
print('TABS:', [t for t, d, b in nodes if t and ('视频' in t or '音频' in t or '全部' in t)][:8])
print('WAV NODE:', [(t, b) for t, d, b in nodes if 'audio_resume' in t])

tab = next((b for t, d, b in nodes if t.strip().startswith('音频')), None)
if tab:
    tap((tab[0] + tab[2]) // 2, (tab[1] + tab[3]) // 2, 1.2)
nodes = dump()
item = next((b for t, d, b in nodes if 'audio_resume_180s' in t), None)
print('audio tab item:', item)
if not item:
    # 全部分组里找
    item = next((b for t, d, b in dump() if 'audio_resume_180s' in t), None)
print('final item:', item)
if not item:
    print('MISS: audio file not in list', texts()[:20]); sys.exit(1)

# 清掉旧进度
adb('shell', 'run-as', 'com.duplayer.app', 'sh', '-c',
    "sed -i '/pos_/d' shared_prefs/duplayer_settings.xml")

tap((item[0] + item[2]) // 2, item[1] - 120, 1.5)
print('playing:', texts()[:12])
shot('au_01_play.png')
time.sleep(16.0)
t1 = [t for t in texts() if ':' in t]
print('after 16s:', t1[:6])
shot('au_02_16s.png')

# 返回
adb('shell', 'input', 'keyevent', '4'); time.sleep(1.3)
print('after back:', texts()[:8])
xml = adb('shell', 'run-as', 'com.duplayer.app', 'cat', 'shared_prefs/duplayer_settings.xml')
pos = re.findall(r'name="(pos_[^"]+)"\s+value="(\d+)"', xml)
print('SAVED POSITIONS:', pos)

# 再点开
nodes = dump()
item2 = next((b for t, d, b in nodes if 'audio_resume_180s' in t), None)
print('reopen item:', item2)
if item2:
    tap((item2[0] + item2[2]) // 2, item2[1] - 120, 2.0)
t2 = [t for t in texts() if ':' in t]
print('REOPEN TIME:', t2[:6])
shot('au_03_reopen.png')
time.sleep(2.0)
t3 = [t for t in texts() if ':' in t]
print('REOPEN +2s:', t3[:6])
shot('au_04_reopen_2s.png')
print('vout', logcat_count('video output creation failed'), 'fatal', logcat_count('FATAL EXCEPTION'))
