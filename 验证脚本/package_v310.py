"""
DuPlayer v3.10 打包脚本
======================
1) 对 release 产物做容器级无损重打包：dex DEFLATE、lib/*.so 与 resources.arsc 保持 STORED
2) zipalign -p 页对齐
3) 用与 v3.4 / v3.5 完全相同的 debug keystore 签名（可直接覆盖安装）
"""
import os, sys, zipfile, subprocess

ROOT = r'C:\Users\JARED\WorkBuddy\2026-11-25-00-03-42'
SRC = os.path.join(ROOT, r'src\DuPlayer-v3.7-完整源码\Android\LumenPlayer\app\build\outputs\apk\release\app-release-unsigned.apk')
BT = r'C:\Users\JARED\.gradle-tools\sdk\build-tools\34.0.0'
JAVA = r'C:\Users\JARED\.gradle-tools\jdk17\bin\java.exe'
KS = r'C:\Users\JARED\.android\debug.keystore'
REPACKED = os.path.join(ROOT, 'build_tmp_repacked.apk')
ALIGNED = os.path.join(ROOT, 'build_tmp_aligned.apk')
SIGNED = os.path.join(ROOT, 'DuPlayer-v3.10-arm64.apk')


def mb(n):
    return '%.2f MB' % (n / 1048576)


def repack():
    zin = zipfile.ZipFile(SRC)
    zout = zipfile.ZipFile(REPACKED, 'w', allowZip64=True)
    stat = {'dex': 0, 'so': 0, 'other': 0}
    for it in zin.infolist():
        name = it.filename
        data = zin.read(name)
        if name.endswith('/'):
            method = zipfile.ZIP_STORED
        elif name.endswith('.so') or name == 'resources.arsc':
            # v3.9：原生库走压缩（-PcompressNative=true 时 AGP 已按 DEFLATED 打包），
            # 这里必须沿用源包的压缩方式，否则重打包会把 26MB 顶回 53MB。
            method = it.compress_type
            stat['so'] += 1
        elif name.startswith('classes') and name.endswith('.dex'):
            method = zipfile.ZIP_DEFLATED
            stat['dex'] += 1
        else:
            method = it.compress_type
            stat['other'] += 1
        zi = zipfile.ZipInfo(name, date_time=it.date_time)
        zi.compress_type = method
        zi.external_attr = it.external_attr
        zi.create_system = it.create_system
        zi.internal_attr = it.internal_attr
        zi.comment = it.comment
        if method == zipfile.ZIP_DEFLATED:
            zout.writestr(zi, data, compress_type=method, compresslevel=9)
        else:
            zout.writestr(zi, data, compress_type=method)
    zout.comment = zin.comment
    zout.close()
    zin.close()
    print('[1] 重打包:', stat, '->', mb(os.path.getsize(REPACKED)))


def run(cmd, desc):
    print('[%s] %s' % (desc, os.path.basename(str(cmd[0]))))
    r = subprocess.run(cmd, capture_output=True, text=True, timeout=1800)
    if r.returncode != 0:
        print('  FAILED:', (r.stdout or '')[-800:], (r.stderr or '')[-800:])
        sys.exit(1)
    if r.stdout.strip():
        print(' ', r.stdout.strip()[-500:])
    return r


def main():
    if not os.path.exists(SRC):
        print('缺少未签名 release 产物:', SRC)
        sys.exit(1)
    print('源 APK (release, 未签名):', mb(os.path.getsize(SRC)))
    repack()

    run([os.path.join(BT, 'zipalign.exe'), '-p', '-f', '4', REPACKED, ALIGNED], '2 zipalign')
    print('   对齐后:', mb(os.path.getsize(ALIGNED)))

    run([JAVA, '-jar', os.path.join(BT, 'lib', 'apksigner.jar'), 'sign',
         '--ks', KS, '--ks-key-alias', 'androiddebugkey',
         '--ks-pass', 'pass:android', '--key-pass', 'pass:android',
         '--v1-signing-enabled', 'true', '--v2-signing-enabled', 'true',
         '--v3-signing-enabled', 'true',
         '--out', SIGNED, ALIGNED], '3 apksigner')
    run([JAVA, '-jar', os.path.join(BT, 'lib', 'apksigner.jar'), 'verify',
         '--print-certs', SIGNED], '4 verify')
    print('   签名后:', mb(os.path.getsize(SIGNED)))

    a, b = zipfile.ZipFile(SRC), zipfile.ZipFile(SIGNED)
    na = [i.filename for i in a.infolist()]
    nb = [i.filename for i in b.infolist()]
    print('\n=== 内容一致性 ===')
    print('条目数:', len(na), '->', len(nb), '| 条目一致:', set(na) == set(nb))
    bad = [n for n in na if a.read(n) != b.read(n)]
    print('内容被改动的条目:', len(bad), bad[:5])
    print('CRC 校验:', b.testzip() or 'OK')
    print('\n产物:', SIGNED, mb(os.path.getsize(SIGNED)))
    for f in (REPACKED, ALIGNED):
        try: os.remove(f)
        except OSError: pass


if __name__ == '__main__':
    main()
