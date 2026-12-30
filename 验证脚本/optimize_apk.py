"""
APK 无损瘦身 / 性能优化构建器
=============================
原则：不改动任何源码、资源、assets、Manifest，也不删除任何内置文件。
仅改变 ZIP 容器层的存储方式：
  1. dex 由 STORED 改为 DEFLATED(9)  —— 纯容器压缩，类字节码一字不变
  2. lib/*.so 与 resources.arsc 保持 STORED —— 系统可直接 mmap，不增加运行内存
  3. 消除 debug 构建遗留的 45MB 空隙（release 已无此问题）
  4. zipalign -p 页对齐原生库 → 加载更快、少一次内存拷贝
  5. 用与现版完全相同的 debug keystore 重签名 → 可直接覆盖安装
"""
import os, sys, zipfile, subprocess, hashlib, shutil

ROOT = r'C:\Users\JARED\WorkBuddy\2026-11-22-14-37-42'
SRC = os.path.join(ROOT, 'android', 'LumenPlayer', 'app', 'build', 'outputs',
                   'apk', 'release', 'app-release-unsigned.apk')
BT = os.path.join(ROOT, 'android', 'sdk', 'build-tools', '34.0.0')
JAVA = r'C:\Users\JARED\.gradle-tools\jdk17\bin\java.exe'
KS = r'C:\Users\JARED\.android\debug.keystore'
REPACKED = os.path.join(ROOT, '_opt_repacked.apk')
ALIGNED = os.path.join(ROOT, '_opt_aligned.apk')
SIGNED = os.path.join(ROOT, '_opt_signed.apk')
ZOPFLI = '--zopfli' in sys.argv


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
            method = zipfile.ZIP_STORED          # 必须未压缩，供系统直接 mmap
            stat['so'] += 1
        elif name.startswith('classes') and name.endswith('.dex'):
            method = zipfile.ZIP_DEFLATED         # 纯容器压缩，内容不变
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
    print('[%s] %s' % (desc, ' '.join(os.path.basename(str(c)) for c in cmd[:3])))
    r = subprocess.run(cmd, capture_output=True, text=True, timeout=1800)
    if r.returncode != 0:
        print('  FAILED:', (r.stdout or '')[-800:], (r.stderr or '')[-800:])
        sys.exit(1)
    if r.stdout.strip():
        print(' ', r.stdout.strip()[-400:])
    return r


def main():
    print('源 APK (release, 未签名):', mb(os.path.getsize(SRC)))
    repack()

    align = [os.path.join(BT, 'zipalign.exe'), '-p', '-f']
    if ZOPFLI:
        align.append('-z')
        print('[2] zipalign 页对齐 + Zopfli 重压缩（较慢）')
    else:
        print('[2] zipalign 页对齐')
    align += ['4', REPACKED, ALIGNED]
    run(align, '2')
    print('   对齐后:', mb(os.path.getsize(ALIGNED)))

    sign = [JAVA, '-jar', os.path.join(BT, 'lib', 'apksigner.jar'), 'sign',
            '--ks', KS, '--ks-key-alias', 'androiddebugkey',
            '--ks-pass', 'pass:android', '--key-pass', 'pass:android',
            '--v1-signing-enabled', 'true', '--v2-signing-enabled', 'true',
            '--v3-signing-enabled', 'true',
            '--out', SIGNED, ALIGNED]
    run(sign, '3')
    run([JAVA, '-jar', os.path.join(BT, 'lib', 'apksigner.jar'), 'verify',
         '--print-certs', SIGNED], '4')
    print('   签名后:', mb(os.path.getsize(SIGNED)))

    # 逐条目内容一致性校验（一字不改）
    a, b = zipfile.ZipFile(SRC), zipfile.ZipFile(SIGNED)
    na = [i.filename for i in a.infolist()]
    nb = [i.filename for i in b.infolist()]
    print('\n=== 内容一致性 ===')
    print('条目数:', len(na), '->', len(nb), '| 完全相同:', set(na) == set(nb))
    bad = []
    for n in na:
        if a.read(n) != b.read(n):
            bad.append(n)
    print('内容被改动的条目:', len(bad), bad[:5])
    print('CRC 校验:', b.testzip() or 'OK')
    print('\n=== 体积 ===')
    old = os.path.join(ROOT, 'DuPlayer-Android.apk')
    print('原 debug APK   :', mb(os.path.getsize(old)))
    print('优化后 release :', mb(os.path.getsize(SIGNED)))
    print('缩减           :', mb(os.path.getsize(old) - os.path.getsize(SIGNED)),
          '(%.1f%%)' % (100 * (1 - os.path.getsize(SIGNED) / os.path.getsize(old))))


if __name__ == '__main__':
    main()
