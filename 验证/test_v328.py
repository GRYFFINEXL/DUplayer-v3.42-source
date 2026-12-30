# -*- coding: utf-8 -*-
"""v3.28 本机可验证项（iPhone MOV / 4K60）。

沙盒没有 Android 真机、也没有 Kotlin 编译器，所以本文件只验证三类东西：
  A. 源码静态断言（改动确实落在代码里、旧的错误写法确实没了、括号平衡）；
  B. 用 ffmpeg 生成「iPhone 风格」MOV，核对容器事实：qt 品牌、4K60=Level 5.1、旋转元数据；
  C. 把 TurboCore 的解码器匹配 / 旋转换算 / 轨道选择逻辑做成等价 Python 模型，跑场景。
**不声称验证了真实解码帧、硬件解码兼容性或实际帧率** —— 这些必须上真机。

运行：python 验证/test_v328.py   （不依赖绝对路径；ffmpeg 不存在时 B 组自动跳过）
"""
import os
import re
import shutil
import struct
import subprocess
import sys
import tempfile

HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = os.path.join(HERE, '..', 'Android', 'LumenPlayer', 'app', 'src', 'main',
                    'java', 'com', 'duplayer', 'app')


def read(rel):
    with open(os.path.join(ROOT, rel), encoding='utf-8') as f:
        return f.read()


ENG = read('player/VlcEngine.kt')
TUR = read('player/turbo/TurboCore.kt')
PRB = read('player/CodecProbe.kt')
FMT = read('data/MediaFormats.kt')
FRG = read('player/turbo/FragmentedMp4.kt')

results = []


def check(name, cond, detail=''):
    results.append((name, bool(cond), detail))


def skip(name, why):
    results.append((name, None, why))


def strip_code(src):
    t = re.sub(r'/\*.*?\*/', '', src, flags=re.S)
    t = re.sub(r'//[^\n]*', '', t)
    t = re.sub(r'"(\\.|[^"\\])*"', '""', t)
    return t


def func_body(src, signature):
    """取从 signature 起到该函数结束（按花括号配平）的源码。"""
    i = src.index(signature)
    j = src.index('{', i)
    depth = 0
    for k in range(j, len(src)):
        if src[k] == '{':
            depth += 1
        elif src[k] == '}':
            depth -= 1
            if depth == 0:
                return src[i:k + 1]
    raise ValueError('unbalanced: ' + signature)


# ======================================================================
# A. 源码静态断言
# ======================================================================
want = func_body(ENG, 'private fun wantTurbo(')
check('A1 wantTurbo 不再一律拒绝 QuickTime', 'isQuickTime' not in strip_code(want))
check('A2 wantTurbo 仍受 decodeMode==2 约束', 'if (mode != 2) return false' in want)
check('A3 wantTurbo 仍受 turboFailed 约束（失败后不回环）',
      'turboFailed.contains(turboKey(it))' in want)
check('A4 音频 / 纯音频模式仍不走 Turbo', 'if (!it.isVideo || audioOnly) return false' in want)

check('A5 MOV 起播看门狗只在「确定走 libVLC」时挂载',
      re.search(r'movStage == 0 &&\s*MediaFormats\.isQuickTime\(context, item\) && !wantTurbo\(item\)',
                ENG) is not None)
check('A6 重文件看门狗时长常量存在且大于普通值',
      'MOV_OPEN_GUARD_HEAVY_MS = 7000L' in ENG and 'MOV_OPEN_GUARD_MS = 2800L' in ENG)
check('A7 看门狗按 4K / 体积选时长',
      'maxOf(item.width, item.height) >= 3000' in ENG and 'MOV_OPEN_GUARD_HEAVY_MS else' in ENG)

lab = func_body(ENG, 'fun decodeLabel()')
check('A8 decodeLabel：兼容模式排在「Turbo 不可用」之前',
      lab.index('兼容模式·软解') < lab.index('Turbo 不可用·已降级'))
check('A9 decodeLabel：Turbo 起播标签不再排除 QuickTime', 'sessionMode == 2 && currentItem?.isVideo == true ->' in lab)

check('A10 v3.22 的 movStage 0→1 单次降级链路保持原样',
      'if (movStage != 0 || !MediaFormats.isQuickTime(context, item)) return false' in ENG and
      'movStage = 1' in ENG and ':demux=avformat' in ENG)
check('A11 FragmentedMp4 仍对 QuickTime 返回 null（分片窗口隔离不变）',
      'MediaFormats.isQuickTimeUri(uri)) return null' in FRG and
      'MediaFormats.isQuickTimeBrand(brand, brandLen)) return null' in FRG)

# ---- TurboCore ----
check('A12 Turbo：读取并换算旋转', 'readRotation(' in TUR and 'applyDisplayDims(' in TUR and
      'MediaFormat.KEY_ROTATION' in TUR)
drain = func_body(TUR, 'private fun drainVideo(')
check('A13 Turbo：输出格式变化走 applyDisplayDims（不再直接写 videoW/H）',
      'applyDisplayDims(w, h)' in drain and 'videoW = w' not in drain)
check('A14 Turbo：videoRotation 对外可读', 'fun videoRotation(): Int' in TUR)
check('A15 Turbo：严格匹配失败后放宽到硬件解码器',
      'private fun relaxedHardwareDecoder(' in TUR and 'info.isHardwareAccelerated' in TUR)
check('A16 Turbo：放宽匹配不放宽 profile（Main10 系互通，Main 不能充当 Main10）',
      'profileDeclared(mime, caps, profile)' in TUR and 'HEVCProfileMain10HDR10Plus' in TUR)
check('A17 Turbo：放宽匹配跳过 DRM 专用解码器',
      '.secure' in TUR and 'FEATURE_SecurePlayback' in TUR)
check('A18 Turbo：initInternal 与 createVideoCodec 都走 resolveVideoDecoderName',
      TUR.count('resolveVideoDecoderName(') >= 3)
res = func_body(TUR, 'private fun resolveVideoDecoderName(')
check('A18b Turbo：严格匹配返回软件解码器且 >1080p 时，先试放宽的硬解器',
      'strict != null && !isSoftwareCodec(strict)) return strict' in res and
      'if (strict == null || heavy)' in res and 'HEAVY_PIXELS = 2_500_000L' in TUR)
check('A19 Turbo：旧的「严格匹配为空就失败」写法已移除',
      'val declared = runCatching {\n                MediaCodecList(MediaCodecList.REGULAR_CODECS)\n                    .findDecoderForFormat(vFormat!!)' not in TUR)
check('A20 Turbo：4K60 实时提示 + 失败后去掉提示重试',
      'KEY_OPERATING_RATE' in TUR and 'KEY_PRIORITY' in TUR and 'clearRealtimeHints(format)' in TUR)
check('A21 Turbo：实时提示只在高帧率启用（>=50fps）', 'rate >= 50f' in TUR)
feed = func_body(TUR, 'private fun feedVideo(')
check('A22 Turbo：视频负时间戳钳到 0，不再丢样本',
      'clamp to 0' in feed and 'queueInputBuffer(index, 0, 0, 0, 0)' not in feed)
sel = func_body(TUR, 'private fun selectTracks(')
check('A23 Turbo：视频取分辨率最大的轨', 'area > bestArea' in sel)
check('A24 Turbo：音频优先取有解码器的轨，否则退回第一条',
      'hasDecoderFor(f)' in sel and 'aTrack = firstAudio' in sel)
check('A25 Turbo：杜比视界无 DV 解码器时按 HEVC 基础层解',
      'remapDolbyVisionIfNeeded()' in TUR and 'video/dolby-vision' in TUR and
      'removeKey(MediaFormat.KEY_PROFILE)' in TUR)
check('A26 Turbo：未改动 FragmentedMp4 / 分片窗口相关调用',
      'installFragmentExtractors(' in TUR and 'FragmentedMp4.probe(context, uri)' in TUR)

# ---- CodecProbe ----
chd = func_body(PRB, 'private fun canHardwareDecode(')
check('A27 CodecProbe：不再用帧率上限判软解', 'getSupportedFramesRatesFor' not in chd and
      'getSupportedFrameRatesFor' not in strip_code(chd))
check('A28 CodecProbe：尺寸判定与方向无关', 'isSizeSupported(w, h) || vc.isSizeSupported(h, w)' in chd)
check('A29 CodecProbe：Dolby Vision 轨按 HEVC 基础层判硬解',
      '"video/dolby-vision" && canHardwareDecode("video/hevc"' in PRB)

# ---- 括号平衡（粗校验，不能代替编译）----
for name, src in [('VlcEngine', ENG), ('TurboCore', TUR), ('CodecProbe', PRB), ('MediaFormats', FMT)]:
    t = strip_code(src)
    ok = all(t.count(a) == t.count(b) for a, b in ('{}', '()'))
    check(f'A30 括号平衡 {name}', ok, f"{{}}={t.count('{')}/{t.count('}')} ()={t.count('(')}/{t.count(')')}")

# ======================================================================
# B. 容器事实（需要 ffmpeg）
# ======================================================================
def run(cmd):
    return subprocess.run(cmd, capture_output=True, text=True)


def is_qt_brand(b, n):
    """MediaFormats.isQuickTimeBrand 的逐字节等价实现。"""
    if n < 12:
        return False
    return b[4:8] == b'ftyp' and b[8:12] == b'qt  '


def top_boxes(path):
    d = open(path, 'rb').read()
    p, out = 0, []
    while p + 8 <= len(d):
        size, typ = struct.unpack('>I4s', d[p:p + 8])
        if size == 1:
            size = struct.unpack('>Q', d[p + 8:p + 16])[0]
        out.append(typ.decode('latin1'))
        if size < 8:
            break
        p += size
    return out


def make_mov(path, fps, rotate=None):
    cmd = ['ffmpeg', '-hide_banner', '-loglevel', 'error', '-y',
           '-f', 'lavfi', '-i', f'testsrc2=size=3840x2160:rate={fps}',
           '-f', 'lavfi', '-i', 'sine=frequency=440:sample_rate=48000',
           '-t', '1', '-c:v', 'libx265', '-preset', 'ultrafast', '-pix_fmt', 'yuv420p10le',
           '-tag:v', 'hvc1', '-x265-params',
           'log-level=error:bitrate=60000:vbv-maxrate=100000:vbv-bufsize=100000',
           '-c:a', 'aac', '-b:a', '128k', '-ac', '2', '-f', 'mov', path]
    if run(cmd).returncode != 0 or not os.path.exists(path):
        return False
    if rotate:
        # iPhone 竖拍 = 编码方向 3840×2160 + tkhd 旋转矩阵 90°。
        # -display_rotation 是「输入」选项，用无损重封装写进 tkhd。
        tmp = path + '.rot.mov'
        r = run(['ffmpeg', '-hide_banner', '-loglevel', 'error', '-y', '-display_rotation', str(rotate),
                 '-i', path, '-c', 'copy', '-f', 'mov', tmp])
        if r.returncode != 0 or not os.path.exists(tmp):
            return False
        os.replace(tmp, path)
    return True


def probe(path):
    r = run(['ffprobe', '-v', 'error', '-select_streams', 'v:0', '-show_streams', '-of', 'default=nw=1', path])
    kv = {}
    for line in r.stdout.splitlines():
        if '=' in line:
            k, v = line.split('=', 1)
            kv.setdefault(k, v)
    return kv, r.stdout


LEVELS = {}
if shutil.which('ffmpeg') and shutil.which('ffprobe'):
    tmp = tempfile.mkdtemp(prefix='v328_')
    try:
        p60 = os.path.join(tmp, 'uhd60.mov')
        p30 = os.path.join(tmp, 'uhd30.mov')
        if make_mov(p60, 60, rotate=90) and make_mov(p30, 30):
            head = open(p60, 'rb').read(12)
            check('B1 iPhone 风格 MOV 的 ftyp 品牌是 `qt  `（FragmentedMp4 据此放弃分片窗口）',
                  is_qt_brand(head, len(head)), head.hex())
            check('B2 MOV 顶层盒子含 moov / mdat', {'moov', 'mdat'} <= set(top_boxes(p60)), str(top_boxes(p60)))
            kv60, raw60 = probe(p60)
            kv30, _ = probe(p30)
            LEVELS = {'60': kv60.get('level'), '30': kv30.get('level')}
            check('B3 4K60 HEVC Main10 样本：profile=Main 10 / tag=hvc1',
                  kv60.get('profile') == 'Main 10' and kv60.get('codec_tag_string') == 'hvc1',
                  f"profile={kv60.get('profile')} tag={kv60.get('codec_tag_string')}")
            check('B4 【关键证据】4K60 码流是 Level 5.1（153），4K30 是 Level 5.0（150）',
                  kv60.get('level') == '153' and kv30.get('level') == '150', str(LEVELS))
            m = re.search(r'^rotation=(-?\d+)', raw60, flags=re.M)
            ff_rot = int(m.group(1)) if m else None
            # ffprobe 的 rotation 是「逆时针」口径（90 ↔ Android KEY_ROTATION 顺时针 270 的相反号），
            # 这里只确认 tkhd 里确实带了 90° 旋转矩阵；Android 侧口径换算由 readRotation 处理。
            check('B5 4K60 样本 tkhd 带 90° 旋转矩阵（编码方向仍是 3840×2160）',
                  ff_rot is not None and abs(ff_rot) == 90 and kv60.get('width') == '3840' and
                  kv60.get('height') == '2160', f'rotation={ff_rot} {kv60.get("width")}x{kv60.get("height")}')
        else:
            skip('B* 生成 MOV', 'ffmpeg 缺少 libx265 或生成失败')
    finally:
        shutil.rmtree(tmp, ignore_errors=True)
else:
    skip('B* 容器事实', '没有 ffmpeg / ffprobe')

# ======================================================================
# C. 判定逻辑模型（与 TurboCore 同一套规则的 Python 等价实现）
# ======================================================================
HEVC_MAIN, HEVC_MAIN10, HEVC_MAIN10_HDR10, HEVC_MAIN10_HDR10PLUS = 1, 2, 4096, 8192
MAIN10_FAMILY = {HEVC_MAIN10, HEVC_MAIN10_HDR10, HEVC_MAIN10_HDR10PLUS}


class Dec:
    def __init__(self, name, hw, profiles, max_level, max_fps_4k, secure=False, max_w=4096, max_h=4096):
        self.name, self.hw, self.profiles = name, hw, set(profiles)
        self.max_level, self.max_fps_4k, self.secure = max_level, max_fps_4k, secure
        self.max_w, self.max_h = max_w, max_h


def size_ok(d, w, h):
    return w <= d.max_w and h <= d.max_h


def strict_match(decs, s):
    """平台 findDecoderForFormat：profile / level / 帧率 / 尺寸全部按「声明值」比对。"""
    for d in decs:
        if d.secure:
            continue
        if s['profile'] in d.profiles and s['level'] <= d.max_level and \
                s['fps'] <= d.max_fps_4k and size_ok(d, s['w'], s['h']):
            return d.name
    return None


def relaxed_match(decs, s):
    for d in decs:
        if not d.hw or d.secure or d.name.endswith('.secure'):
            continue
        if not size_ok(d, s['w'], s['h']):
            continue
        acceptable = MAIN10_FAMILY if s['profile'] in MAIN10_FAMILY else {s['profile']}
        if not (d.profiles & acceptable):
            continue
        return d.name
    return None


def is_soft(d):
    return not d.hw


HEAVY_PIXELS = 2_500_000


def resolve_old(decs, s):
    """v3.27：只有严格匹配（可能返回软件解码器）。"""
    return strict_match(decs, s)


def resolve(decs, s):
    """v3.28 resolveVideoDecoderName 的等价实现。"""
    by_name = {d.name: d for d in decs}
    strict = strict_match(decs, s)
    if strict is not None and not is_soft(by_name[strict]):
        return strict
    heavy = s['w'] * s['h'] >= HEAVY_PIXELS
    if strict is None or heavy:
        relaxed = relaxed_match(decs, s)
        if relaxed is not None:
            return relaxed
    return strict


def display_dims(w, h, rot):
    return (h, w) if rot in (90, 270) else (w, h)


def pick_video(tracks):
    best, best_area = None, -1
    for i, t in enumerate(tracks):
        if not t['mime'].startswith('video/'):
            continue
        area = t['w'] * t['h']
        if best is None or area > best_area:
            best, best_area = i, area
    return best


def pick_audio(tracks, has_decoder):
    first, pick = None, None
    for i, t in enumerate(tracks):
        if not t['mime'].startswith('audio/'):
            continue
        if first is None:
            first = i
        if pick is None and has_decoder(t):
            pick = i
    return pick if pick is not None else first


s60 = dict(profile=HEVC_MAIN10, level=153, fps=60, w=3840, h=2160)       # iPhone 4K60 HDR（Main10）
s30 = dict(profile=HEVC_MAIN10, level=150, fps=30, w=3840, h=2160)
s60_8bit = dict(profile=HEVC_MAIN, level=153, fps=60, w=3840, h=2160)     # iPhone 关闭 HDR 的 4K60
s1080 = dict(profile=HEVC_MAIN, level=123, fps=60, w=1920, h=1080)
# 模型：声明保守的 HEVC 硬解（只到 Level 5.0、4K 帧率上限 30）—— 现实里很常见
conservative = Dec('c2.vendor.hevc.decoder', True, {HEVC_MAIN, HEVC_MAIN10}, 150, 30)
only8bit = Dec('c2.vendor.hevc.decoder', True, {HEVC_MAIN}, 153, 60)
# AOSP 的软件 HEVC 解码器：声明很宽（含 4K60），但只有 8bit Main（libhevc 不支持 10bit）
soft = Dec('c2.android.hevc.decoder', False, {HEVC_MAIN}, 186, 120)
drm = Dec('c2.vendor.hevc.decoder.secure', True, {HEVC_MAIN, HEVC_MAIN10}, 186, 120, secure=True)
by = lambda *ds: list(ds)

check('C1 旧逻辑：保守声明的硬解器对 4K60 Main10(L5.1) 严格匹配为空 → Turbo 放弃 → libVLC',
      resolve_old(by(conservative, soft), s60) is None)
check('C2 旧逻辑：同一台机器 4K30(L5.0) 严格匹配通过（解释「4K30 能播、4K60 不能」）',
      resolve_old(by(conservative, soft), s30) == conservative.name)
check('C3 【回归发现】旧逻辑：8bit 4K60 严格匹配返回的是「软件解码器」→ 4K60 软解跑不动',
      resolve_old(by(conservative, soft), s60_8bit) == soft.name)
check('C4 新逻辑：4K60 Main10 放宽后命中该硬解器',
      resolve(by(conservative, soft), s60) == conservative.name)
check('C5 新逻辑：8bit 4K60 优先放宽的硬解器，不再停在软件解码器',
      resolve(by(conservative, soft), s60_8bit) == conservative.name)
check('C6 新逻辑：1080p 保持旧行为（严格结果是软件解码器时不去放宽）',
      resolve(by(conservative, soft), s1080) == resolve_old(by(conservative, soft), s1080))
check('C7 新逻辑：只会 8bit 的硬解器不会被拿去解 Main10',
      resolve(by(only8bit, soft), s60) is None)
check('C8 新逻辑：软件解码器不会被「放宽匹配」选中（软解仍走原有显式降级）',
      relaxed_match(by(soft), s60_8bit) is None)
check('C9 新逻辑：DRM 专用解码器不会被选中', relaxed_match(by(drm), s60) is None)
check('C10 新逻辑：HDR10 档位的硬解器可解 Main10（Main10 系互通）',
      relaxed_match(by(Dec('hdr', True, {HEVC_MAIN10_HDR10}, 150, 30)), s60) == 'hdr')
check('C11 新逻辑：严格匹配得到硬件解码器时仍取严格结果，不被放宽逻辑改写',
      resolve(by(Dec('a', True, {HEVC_MAIN10}, 186, 120), conservative), s60) == 'a')
check('C12 新逻辑：8K 超出硬解尺寸范围时不会硬选（尺寸不在范围内）',
      resolve(by(conservative), dict(profile=HEVC_MAIN10, level=186, fps=30, w=7680, h=4320)) is None)

check('C13 旋转换算：iPhone 竖拍 3840×2160 + 90° → 显示 2160×3840', display_dims(3840, 2160, 90) == (2160, 3840))
check('C14 旋转换算：270° 同样交换', display_dims(3840, 2160, 270) == (2160, 3840))
check('C15 旋转换算：0° / 180° 不交换',
      display_dims(3840, 2160, 0) == (3840, 2160) and display_dims(3840, 2160, 180) == (3840, 2160))
check('C16 旋转角归一：-90 → 270', ((-90 % 360) + 360) % 360 == 270)

tracks = [
    dict(mime='video/hevc', w=3840, h=2160),
    dict(mime='video/hevc', w=1920, h=1080),      # 景深 / 副视频轨
    dict(mime='audio/apac', w=0, h=0),            # 平台没有的空间音频
    dict(mime='audio/mp4a-latm', w=0, h=0),
    dict(mime='application/x-quicktime-timed-metadata', w=0, h=0),
]
check('C17 轨道选择：取分辨率最大的视频轨', pick_video(tracks) == 0)
check('C18 轨道选择：跳过平台无解码器的音频轨，选 AAC',
      pick_audio(tracks, lambda t: t['mime'] != 'audio/apac') == 3)
check('C19 轨道选择：没有任何可解音频轨时退回第一条（与旧行为一致）',
      pick_audio(tracks, lambda t: False) == 2)
check('C20 轨道选择：并列分辨率取先出现的', pick_video([dict(mime='video/avc', w=100, h=100),
                                                  dict(mime='video/hevc', w=100, h=100)]) == 0)

# ======================================================================
ok = sum(1 for _, r, _ in results if r is True)
bad = [(n, d) for n, r, d in results if r is False]
sk = [(n, d) for n, r, d in results if r is None]
for n, r, d in results:
    tag = 'PASS' if r is True else ('SKIP' if r is None else 'FAIL')
    print(f'[{tag}] {n}' + (f'   ({d})' if d and r is not True else ''))
print(f'\n{ok} PASS / {len(bad)} FAIL / {len(sk)} SKIP')
if LEVELS:
    print(f'4K60 level={LEVELS.get("60")}  4K30 level={LEVELS.get("30")}')
print('注意：沙盒无 Android 真机，以上不包含真实解码帧 / 硬件兼容性 / 实际帧率验证。')
sys.exit(1 if bad else 0)
