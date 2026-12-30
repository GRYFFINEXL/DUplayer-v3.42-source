import zipfile, struct, io, os
APK = r'C:\Users\JARED\WorkBuddy\2026-11-22-14-37-42\DuPlayer-Android.apk'
z = zipfile.ZipFile(APK)
targets = [n for n in z.namelist() if n.endswith('.so')]
print('%-38s %10s %10s %10s  %s' % ('file', 'raw(MB)', 'symtab', 'debug', 'sections'))
for n in sorted(targets):
    b = z.read(n)
    if b[:4] != b'\x7fELF':
        print(n, 'not ELF'); continue
    is64 = b[4] == 2
    # ELF header
    if is64:
        shoff = struct.unpack_from('<Q', b, 0x28)[0]
        shentsize, shnum, shstrndx = struct.unpack_from('<HHH', b, 0x3A)
    else:
        shoff = struct.unpack_from('<I', b, 0x20)[0]
        shentsize, shnum, shstrndx = struct.unpack_from('<HHH', b, 0x2E)
    names = []
    try:
        strtab_off = struct.unpack_from('<Q' if is64 else '<I', b,
                                        shoff + shstrndx * shentsize + (0x18 if is64 else 0x10))[0]
        strtab = b[strtab_off:]
        for k in range(shnum):
            off = shoff + k * shentsize + (0x00 if is64 else 0x00)
            nameoff = struct.unpack_from('<I', b, off)[0]
            nm = strtab[nameoff:strtab.find(b'\0', nameoff)].decode('ascii', 'replace')
            names.append(nm)
    except Exception as e:
        names = ['ERR:' + str(e)]
    dbg = [x for x in names if x.startswith('.debug') or x in ('.symtab', '.strtab')]
    print('%-38s %10.2f %10s %10s  %d' % (
        n, len(b) / 1048576,
        'YES' if '.symtab' in names else 'no',
        'YES' if any(x.startswith('.debug_') for x in names) else 'no',
        shnum))
