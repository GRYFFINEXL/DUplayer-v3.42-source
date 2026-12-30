import zipfile, struct, os
APK = r'C:\Users\JARED\WorkBuddy\2026-11-22-14-37-42\DuPlayer-Android.apk'
size = os.path.getsize(APK)
z = zipfile.ZipFile(APK)
infos = [i for i in z.infolist() if not i.is_dir()]
# 按 local header 偏移排序，找间隙
infos.sort(key=lambda x: x.header_offset)
print('APK size: %d bytes (%.2f MB)' % (size, size / 1048576))
total_gap = 0
gaps = []
for idx, i in enumerate(infos):
    with open(APK, 'rb') as f:
        f.seek(i.header_offset)
        h = f.read(30)
    if h[:4] != b'PK\x03\x04':
        print('BAD header at', i.header_offset, i.filename)
        continue
    nlen, elen = struct.unpack('<HH', h[26:30])
    data_start = i.header_offset + 30 + nlen + elen
    data_end = data_start + i.compress_size
    # next header or central dir
    if idx + 1 < len(infos):
        nxt = infos[idx + 1].header_offset
    else:
        nxt = z.start_dir
    gap = nxt - data_end
    if gap > 0:
        total_gap += gap
        gaps.append((gap, i.filename, elen))
print('条目数:', len(infos), '| 尾部/间隙总和: %.2f MB' % (total_gap / 1048576))
print('\n=== 最大 15 个间隙 ===')
for g, name, elen in sorted(gaps, reverse=True)[:15]:
    print('  %8.2f MB  extra=%6d  %s' % (g / 1048576, elen, name))
print('\n中央目录起始:', z.start_dir, '(%.2f MB)' % (z.start_dir / 1048576))
print('尾部大小: %.2f MB' % ((size - z.start_dir) / 1048576))
# 检查是否有 APK Signing Block
with open(APK, 'rb') as f:
    f.seek(z.start_dir - 24)
    tail = f.read(24)
print('中央目录前 24 字节:', tail.hex())
