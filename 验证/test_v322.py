# -*- coding: utf-8 -*-
"""v3.22 本机可验证项：源码静态断言 + MOV 链路状态机模拟。
沙盒无 Android 真机，本文件不声称验证了真实解码帧。"""
import re, sys, os

ROOT = '/data/workspace/DuPlayer-v3.19-完整源码/Android/LumenPlayer/app/src/main/java/com/duplayer/app'
ENG = open(ROOT + '/player/VlcEngine.kt', encoding='utf-8').read()
HOME = open(ROOT + '/ui/ios/IosHome.kt', encoding='utf-8').read()
SET = open(ROOT + '/ui/ios/IosSettings.kt', encoding='utf-8').read()
PLAY = open(ROOT + '/ui/ios/IosPlayer.kt', encoding='utf-8').read()

results = []
def check(name, cond, detail=''):
    results.append((name, bool(cond), detail))

# ---------- A. 源码静态断言 ----------
check('移除无效 mux 选项 :avformat-format=mov', ':avformat-format=mov' not in ENG)
check('移除多级 advanceRoute', 'advanceRoute(' not in ENG)
check('移除 recoveryLevel / turboRecoveryTried',
      'recoveryLevel' not in ENG and 'turboRecoveryTried' not in ENG)
check('QuickTime 首播即 avformat demux', ':demux=avformat' in ENG and
      ENG.index(':demux=avformat') < ENG.index('if (movStage > 0)'))
check('声明长度 -1 时改用裸 fd', 'Media(libVLC, afd.parcelFileDescriptor.fileDescriptor)' in ENG)
check('afd 在任何档位都打开', 'if (!movRecoveryActive)' not in ENG and
      'openAssetFileDescriptor(Uri.parse(item.uri), "r")' in ENG)
check('QuickTime 永不交给 Turbo',
      'if (MediaFormats.isQuickTime(it)) return false' in ENG)
check('降级只允许一次 (movStage != 0 提前返回)',
      'if (movStage != 0 || !MediaFormats.isQuickTime(item)) return false' in ENG)
check('看门狗只在 stage 0 挂载', 'MediaFormats.isQuickTime(item) && movStage == 0' in ENG)
check('checkVideoOut 不再触发链路切换',
      'if (decoded <= 0) return' in ENG and 'advanceRoute("no-decoded-frame")' not in ENG)
check('QuickTime 缓存不被通用值覆盖', 'maxOf(1500, settings.cacheMs)' in ENG)
check('软解档最终缓存 3000 生效',
      'if (quickTime && movStage > 0) media.addOption(":file-caching=3000")' in ENG)
check('软解档参数齐全', all(x in ENG for x in
      [':avcodec-fast', ':avcodec-threads=0', ':drop-late-frames',
       ':avcodec-skiploopfilter=4', ':network-caching=3000']))

# UI 排版与经典 UI 完全不同的结构性断言
HOME_MAIN = HOME.split('private fun IosMediaActionSheet')[0]
check('首页主布局无纵向列表 / 网格', 'LazyVerticalGrid' not in HOME_MAIN and
      'LazyColumn(' not in HOME_MAIN)
check('首页为 Hero 轮播舞台', 'HorizontalPager(' in HOME and 'StageHeroCard' in HOME)
check('首页为悬浮玻璃 Dock', 'StageDockItem' in HOME and 'StageRing' in HOME)
check('首页为横向画廊', 'StageGallery(' in HOME and 'LazyRow(' in HOME)
DETAIL_START = SET.find('fillMaxHeight(0.88f)')
check('设置页无整页 insetGrouped 长列表', 'LazyColumn(' not in SET and
      DETAIL_START > 0 and SET.find('IosGroup(') > DETAIL_START)
check('设置页为 tile 控制台', 'ConsoleTile(' in SET and 'ConsoleDomain' in SET)
check('设置页为半屏详情面板', 'fillMaxHeight(0.88f)' in SET and 'AnimatedVisibility(' in SET)
check('播放页有侧边玻璃轨道', 'IosSideRail' in PLAY and 'IosRailButton' in PLAY)
check('播放页为悬浮 Deck', 'RoundedCornerShape(30.dp)' in PLAY and
      'shape = RoundedCornerShape(topStart = 24.dp' not in PLAY)
check('播放页面板居中悬浮', 'modifier = Modifier.align(Alignment.Center)' in PLAY and
      'RoundedCornerShape(topStart = 28.dp' not in PLAY)
check('入口名保持兼容 MainActivity', 'fun IosHomeScreen(' in HOME and
      'fun IosSettingsScreen(' in SET and 'fun IosPlayerScreen(' in PLAY)

# ---------- B. MOV 链路状态机模拟 ----------
class Sim:
    """按 openMedia / doPlay / downgradeMov / guard / wantTurbo 的实际条件复刻。"""
    def __init__(self, item):
        self.item = item
        self.stage = 0
        self.restarts = 0
        self.turbo = False
        self.guard_armed = False

    def media_source(self):
        i = self.item
        quick = i['quick']
        afd = i['afd']
        path = i['path']
        if quick and path: return 'path'
        if afd is not None:
            return 'afd' if afd >= 0 else 'fd'
        if path: return 'path'
        return 'uri'   # 只有非 QuickTime 才可能落到这里

    def options(self):
        i = self.item
        if not i['quick']: return set()
        o = {':demux=avformat', ':no-input-fast-seek', ':clock-jitter=0',
             ':clock-synchro=0', ':file-caching=1500'}
        if self.stage > 0:
            o |= {':avcodec-hw=none', ':avcodec-fast', ':avcodec-threads=0',
                  ':file-caching=3000', ':network-caching=3000',
                  ':drop-late-frames', ':avcodec-skiploopfilter=4'}
        return o

    def do_play(self, same_item):
        if not same_item: self.stage = 0
        self.guard_armed = self.item['quick'] and self.stage == 0

    def want_turbo(self):
        return (not self.item['quick']) and self.item['mode'] == 2

    def trigger(self, reason):
        """返回是否发生了链路切换（重启一次）。"""
        if self.stage != 0 or not self.item['quick']: return False
        self.stage = 1
        self.restarts += 1
        self.guard_armed = False
        self.do_play(same_item=True)
        return True

MOV_PATH = dict(quick=True, path=True, afd=None, mode=2)
MOV_AFD  = dict(quick=True, path=False, afd=123456, mode=2)
MOV_FD   = dict(quick=True, path=False, afd=-1, mode=2)
MOV_URI  = dict(quick=True, path=False, afd=None, mode=2)
MP4      = dict(quick=False, path=True, afd=None, mode=2)

for name, item, expect in [('MOV+真实路径', MOV_PATH, 'path'),
                           ('MOV+afd(declared)', MOV_AFD, 'afd'),
                           ('MOV+afd(-1)', MOV_FD, 'fd'),
                           ('MOV+仅content://(兜底)', MOV_URI, 'uri')]:
    sim = Sim(item); sim.do_play(False)
    check(f'{name} → 可 seek 数据源 {expect}', sim.media_source() == expect,
          '实际=' + sim.media_source())
    check(f'{name} → 首播 avformat + 无无效选项',
          ':demux=avformat' in sim.options() and ':avformat-format=mov' not in sim.options())
    check(f'{name} → 不进 Turbo', not sim.want_turbo())

# 真实设备上 content:// 无 path/afd 的情况：VLC 不支持该协议，交给 afd 兜底失败后
# 唯一一次降级也不改 Uri；断言 at least 不会产生循环。
sim = Sim(MOV_URI); sim.do_play(False)
n = sum(1 for _ in range(10) if sim.trigger('timeout/error/no-frame'))
check('连续 10 次失败只降级一次', n == 1 and sim.stage == 1 and sim.restarts == 1,
      f'切换次数={n} stage={sim.stage}')
check('降级后看门狗永久取消', not sim.guard_armed)
check('降级后仍不进 Turbo', not sim.want_turbo())
sim.do_play(same_item=False)
check('换条目后档位归零', sim.stage == 0)

s = Sim(MOV_FD); s.do_play(False); s.trigger('mov-error')
o = s.options()
check('软解档含全部高码率参数', {':avcodec-hw=none', ':avcodec-fast',
      ':avcodec-threads=0', ':file-caching=3000', ':drop-late-frames',
      ':avcodec-skiploopfilter=4'}.issubset(o), '实际=' + ','.join(sorted(o)))

m = Sim(MP4); m.do_play(False)
check('非 MOV 正常片完全不受影响',
      ':demux=avformat' not in m.options() and m.want_turbo() and not m.trigger('error'))

# ---------- 输出 ----------
ok = sum(1 for _, c, _ in results if c)
fail = [(n, d) for n, c, d in results if not c]
print(f'断言总数 {len(results)} | 通过 {ok} | 失败 {len(fail)}')
for n, c, d in results:
    print(('  PASS  ' if c else '  FAIL  ') + n + (('  [' + d + ']') if d else ''))
if fail:
    print('FAILED:', [x[0] for x in fail]); sys.exit(1)
print('ALL_PASS')
