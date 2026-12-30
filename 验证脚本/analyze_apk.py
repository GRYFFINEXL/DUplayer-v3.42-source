import zipfile, collections, os, sys

APK = r'C:\Users\JARED\WorkBuddy\2026-11-22-14-37-42\DuPlayer-Android.apk'
z = zipfile.ZipFile(APK)
infos = z.infolist()
print('总条目:', len(infos))
tot = sum(i.file_size for i in infos)
comp = sum(i.compress_size for i in infos)
print('原始总大小: %.2f MB' % (tot / 1048576))
print('压缩后总大小: %.2f MB' % (comp / 1048576))
print('APK 实际: %.2f MB' % (os.path.getsize(APK) / 1048576))

print('\n=== 按顶层目录 ===')
g = collections.defaultdict(lambda: [0, 0, 0])
for i in infos:
    top = i.filename.split('/')[0] if '/' in i.filename else i.filename
    if i.filename.endswith('/'):
        continue
    g[top][0] += i.file_size
    g[top][1] += i.compress_size
    g[top][2] += 1
for k, v in sorted(g.items(), key=lambda x: -x[1][1]):
    print('%-24s raw=%8.2fMB  comp=%8.2fMB  n=%d' % (k, v[0] / 1048576, v[1] / 1048576, v[2]))

print('\n=== 最大的 25 个条目 ===')
for i in sorted(infos, key=lambda x: -x.compress_size)[:25]:
    print('%9.2fMB raw=%9.2fMB  ratio=%5.1f%%  method=%d  %s' % (
        i.compress_size / 1048576, i.file_size / 1048576,
        i.compress_size * 100.0 / max(1, i.file_size), i.compress_type, i.filename))

print('\n=== .so 压缩方式统计 ===')
so = [i for i in infos if i.filename.endswith('.so')]
print('so 数量:', len(so))
c = collections.Counter((i.filename.split('/')[1] if '/' in i.filename else '?', i.compress_type) for i in so)
for k, v in c.items():
    print(' ', k, v)
for abi in sorted(set(i.filename.split('/')[1] for i in so)):
    ss = [i for i in so if i.filename.split('/')[1] == abi]
    print('  %-10s raw=%7.2fMB comp=%7.2fMB n=%d' % (
        abi, sum(x.file_size for x in ss) / 1048576,
        sum(x.compress_size for x in ss) / 1048576, len(ss)))

print('\n=== 未压缩(store)但体积>1MB 的非 .so 文件 ===')
for i in infos:
    if i.compress_type == 0 and i.file_size > 1048576 and not i.filename.endswith('.so'):
        print('  %.2fMB %s' % (i.file_size / 1048576, i.filename))

print('\n=== assets / res / dex / arsc ===')
for key in ['assets/', 'res/', 'classes', 'resources.arsc', 'META-INF/', 'kotlin/']:
    ss = [i for i in infos if i.filename.startswith(key) or key in i.filename]
    print('  %-16s n=%4d raw=%7.2fMB comp=%7.2fMB' % (
        key, len(ss), sum(x.file_size for x in ss) / 1048576,
        sum(x.compress_size for x in ss) / 1048576))

print('\n=== 重复内容（同 CRC）===')
d = collections.defaultdict(list)
for i in infos:
    if i.file_size > 4096:
        d[i.CRC].append(i.filename)
dups = [(k, v) for k, v in d.items() if len(v) > 1]
print('重复组数:', len(dups), '浪费约 %.2f MB' % (
    sum(z.getinfo(v[0]).compress_size * (len(v) - 1) for _, v in dups) / 1048576))
for _, v in sorted(dups, key=lambda x: -len(x[1]))[:8]:
    print('  x%d %s' % (len(v), v[:3]))
