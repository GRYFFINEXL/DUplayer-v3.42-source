# -*- coding: utf-8 -*-
"""v3.23 交付 APK 产物级验证：容器/签名/manifest/dex/R8 mapping。

沙盒无 Android 真机，本文件不声称验证了真实渲染帧或解码结果。
复跑：python3 验证/test_apk_v323.py
"""
import os, re, subprocess, sys, zipfile

APK = '/data/workspace/DuPlayer-v3.20-arm64.apk'
SDK = '/tmp/v320/android-sdk/build-tools/34.0.0'
JAVA = '/tmp/v320/jdk17/bin/java'
MAPPING = '/tmp/v320/DuPlayerBuild/app/build/outputs/mapping/release/mapping.txt'

results = []
def check(name, cond, detail=''):
    results.append((name, bool(cond), detail))

z = zipfile.ZipFile(APK)
names = z.namelist()
z.close()
check('APK 存在且 > 40MB', os.path.getsize(APK) > 40 * 1024 * 1024,
      '%.2f MB' % (os.path.getsize(APK) / 1048576))
check('ZIP CRC 全通过', zipfile.ZipFile(APK).testzip() is None)
check('单 dex', [x for x in names if x.endswith('.dex')] == ['classes.dex'])
check('仅 arm64-v8a', {x.split('/')[1] for x in names if x.startswith('lib/')} == {'arm64-v8a'})
check('含 V1 签名文件', any(x.endswith('.SF') for x in names) and
      any(x.endswith('.RSA') for x in names))

r = subprocess.run([JAVA, '-jar', SDK + '/lib/apksigner.jar', 'verify', '--print-certs', APK],
                   capture_output=True, text=True)
check('apksigner verify rc=0', r.returncode == 0)
check('同一 debug 证书（可覆盖安装）',
      'e5b2ca6c1898c2dc7891314e4ee9e32e39fc0729ab55687bc22ab0a376a166e8' in r.stdout)

r = subprocess.run([SDK + '/aapt', 'dump', 'badging', APK], capture_output=True, text=True)
check('包名 com.duplayer.app', "name='com.duplayer.app'" in r.stdout)
check('versionCode 20 / versionName 3.20',
      "versionCode='20'" in r.stdout and "versionName='3.20'" in r.stdout)
check('minSdk 31', "sdkVersion:'31'" in r.stdout)

with zipfile.ZipFile(APK) as zf:
    d = zf.read('classes.dex')
literal = {
    'I18n 词典类': b'I18n' in d,
    'Español': 'Español'.encode() in d,
    '日本語': '日本語'.encode('utf-8') in d,
    '한국어': '한국어'.encode('utf-8') in d,
    'Tiếng Việt': 'Tiếng Việt'.encode('utf-8') in d,
    'Follow system': b'Follow system' in d,
    'IosHomeUiState': b'IosHomeUiState' in d,
    'IosMediaGallery': b'IosMediaGallery' in d,
    'iosGlassLite': b'iosGlassLite' in d,
    'movStage（v3.22 链路未动）': b'movStage' in d,
    ':demux=avformat（兼容链路仍在）': b':demux=avformat' in d,
}
for k, v in literal.items():
    check('dex 含 ' + k, v)

# ensureMedia() 被 R8 内联重命名，用 mapping 文件确认编译进产物而非缺失
m = open(MAPPING, encoding='utf-8', errors='ignore').read() if os.path.exists(MAPPING) else ''
check('ensureMedia 已编译进产物',
      b'ensureMedia' in d or 'com.duplayer.app.viewmodel.PlayerViewModel.ensureMedia()' in m)
check('mapping 确认四份持久 state',
      all(k in m for k in ['IosHomeUiState.getRowState', 'IosHomeUiState.getListState',
                           'IosHomeUiState.getGridState', 'IosHomeUiState.getHeroPage']))

# v3.24 新增产物断言
v324 = {
    'publish 媒体库守护': b'publish' in d,
    'loadAny 缓存兜底': b'loadAny' in d,
    'isFilteredEmpty 筛选空判定': b'isFilteredEmpty' in d,
    'StageCompactTabs 沉浸分类栏': b'StageCompactTabs' in d,
    'immersive 沉浸状态': b'immersive' in d,
    'TEMPLATES 动态文案模板': b'TEMPLATES' in d,
    'Clear filters 清除筛选': b'Clear filters' in d,
    '西语译文 Biblioteca': b'Biblioteca' in d,
    '韩语译文 미디어': '미디어'.encode() in d,
    '日语译文 ライブラリ': 'ライブラリ'.encode() in d,
}
for k, v in v324.items():
    check('dex 含 ' + k, v)

ok = sum(1 for _, c, _ in results if c)
fail = [n for n, c, _ in results if not c]
print('产物断言总数 %d | 通过 %d | 失败 %d' % (len(results), ok, len(fail)))
for n, c, dt in results:
    print(('  PASS  ' if c else '  FAIL  ') + n + (('  [' + dt + ']') if dt else ''))
if fail:
    print('FAILED:', fail); sys.exit(1)
print('ALL_PASS')
