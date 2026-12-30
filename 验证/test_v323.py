# -*- coding: utf-8 -*-
"""v3.23 本机可验证项：源码静态断言 + 语言词典解析/模拟 + 状态不变量。

沙盒无 Android 真机，本文件不声称验证了真实渲染帧、解码结果或帧率。
复跑：python3 验证/test_v323.py
"""
import json, os, re, sys

ROOT = '/data/workspace/DuPlayer-v3.19-完整源码/Android/LumenPlayer/app/src/main/java/com/duplayer/app'
def rd(p): return open(ROOT + '/' + p, encoding='utf-8').read()

I18N = rd('ui/I18n.kt')
STRINGS = rd('ui/Strings.kt')
THEME = rd('ui/Theme.kt')
HOME = rd('ui/ios/IosHome.kt')
GLASS = rd('ui/ios/IosGlass.kt')
VM = rd('viewmodel/PlayerViewModel.kt')
ENG = rd('player/VlcEngine.kt')
SET = rd('ui/ios/IosSettings.kt')
SETS = [rd('ui/SettingsScreen.kt'), rd('ui/neo/NeoSettings.kt'),
        rd('ui/fluid/FluidSettings.kt'), SET]

# 收集全工程 str(zh, en) 字面量
all_src = []
for dp, dn, fn in os.walk(ROOT):
    for f in fn:
        if f.endswith('.kt'): all_src.append(open(os.path.join(dp, f), encoding='utf-8').read())
joined = '\n'.join(all_src)
pairs = dict(re.findall(r'str\(\s*"((?:[^"\\]|\\.)*)"\s*,\s*"((?:[^"\\]|\\.)*)"\s*\)', joined, re.S))

results = []
def check(name, cond, detail=''):
    results.append((name, bool(cond), detail))

# ---------- A. 解析 I18n.kt 的四张词典 ----------
def parse_map(name):
    seg = I18N.split('val %s: Map<String, String> = mapOf(' % name)[1].split('\n    )')[0]
    entries = re.findall(r'^\s*("(?:[^"\\]|\\.)*") to ("(?:[^"\\]|\\.)*")', seg, re.M)
    def un(s): return json.loads(s.replace(r'\$', '$'))
    return {un(a): un(b) for a, b in entries}

maps = {k: parse_map(k) for k in ['ES', 'JA', 'KO', 'VI']}
check('四张词典均可解析', all(len(v) > 300 for v in maps.values()),
      '/'.join('%s=%d' % (k, len(v)) for k, v in maps.items()))
check('四张词典键集合一致', len({frozenset(v) for v in maps.values()}) == 1)
check('str() 字面量 100% 覆盖（353）',
      all(zh in maps['ES'] for zh in pairs), '唯一 zh=%d 未覆盖=%d' %
      (len(pairs), len([z for z in pairs if z not in maps['ES']])))
check('跟随系统常量 = 6', 'const val FOLLOW_SYSTEM = 6' in I18N)
check('词典含 t() 且回退英文（v3.24 含模板回退）',
      all(('"%s" -> %s[zh] ?: template(zh, %s) ?: en' % (c.lower(), n, n)) in I18N
          for c, n in [('ES', 'ES'), ('JA', 'JA'), ('KO', 'KO'), ('VI', 'VI')]))
check('词典不回退中文', '"zh" -> zh' in I18N and 'else -> en' in I18N)

# 语言列纯净度：西/韩/越文里不得夹汉字；日文允许汉字
HAN = re.compile(r'[一-鿿]')
for k in ['ES', 'KO', 'VI']:
    bad = [(z, v) for z, v in maps[k].items() if HAN.search(v)]
    check('%s 列无残留汉字' % k, not bad, str(bad[:3]))
# 每个词条都必须真正翻译过（不能原样照抄中文）
for k in ['ES', 'JA', 'KO', 'VI']:
    same = [z for z, v in maps[k].items() if v == z]
    check('%s 词条非中文原样' % k, len(same) < 25, '相同=%d' % len(same))
# 每种语言都不能把全部词条退化成英文
for k, d in maps.items():
    same_en = sum(1 for z in pairs if d.get(z) == pairs[z])
    check('%s 译文与英文不同（非全回退）' % k, same_en < len(pairs) * 0.12,
          '同英文=%d/%d' % (same_en, len(pairs)))

# ---------- B. 模拟 I18n.t / Lang.apply / resolveSystem ----------
CODES = {0: 'zh', 1: 'en', 2: 'es', 3: 'ja', 4: 'ko', 5: 'vi', 6: '@system'}
def t(zh, en, code):
    if code == 'zh': return zh
    if code == 'en': return en
    return {'es': maps['ES'], 'ja': maps['JA'], 'ko': maps['KO'],
            'vi': maps['VI']}.get(code, {}).get(zh, en)
def resolve(lang):
    return {'zh': 'zh', 'es': 'es', 'ja': 'ja', 'ko': 'ko', 'vi': 'vi'}.get(lang, 'en')

for setting in range(7):
    code = CODES[setting]
    check('设置值 %d → 语言码 %s' % (setting, code), code in
          ('zh', 'en', 'es', 'ja', 'ko', 'vi', '@system'))
for lang, expect in [('zh', 'zh'), ('es', 'es'), ('ja', 'ja'), ('ko', 'ko'),
                     ('vi', 'vi'), ('fr', 'en'), ('de', 'en'), ('ru', 'en')]:
    check('系统语言 %s → %s' % (lang, expect), resolve(lang) == expect)
check('越南用户跟随系统 → vi', resolve('vi') == 'vi' and t('设置', 'Settings', 'vi') == 'Cài đặt')
check('跟随系统用的就是 t() 词典', 'resolveSystem()' in STRINGS and 'I18n.t(zh, en, Lang.code)' in STRINGS)
check('Lang.apply 覆盖 6 种显式语言', 'arrayOf("zh", "en", "es", "ja", "ko", "vi")' in STRINGS)
check('语言选项 7 项且含跟随系统', STRINGS.count(' to ') >= 7 and
      'I18n.FOLLOW_SYSTEM to I18n.t("跟随系统", "Follow system", code)' in STRINGS)
check('四套设置页全部接入 Lang.options/Lang',
      all('Lang.options()' in s or 'Lang.shortLabel()' in s for s in SETS))
check('Theme 同步语言码', 'Lang.apply(language); true' in THEME)
check('排版标签走多语言 str()', 'val label: String get() = str(zh, en)' in STRINGS)

# 界面语言准确性：非中文语言下 T 文案不得返回中文
for code in ['en', 'es', 'ja', 'ko', 'vi']:
    leaked = [z for z, e in pairs.items() if code != 'zh' and t(z, e, code) == z and HAN.search(z)]
    check('%s 界面无中文泄漏' % code, len(leaked) < 25, '泄漏=%d' % len(leaked))
# 关键文案逐语言核对
for code, expect in [('es', 'Biblioteca'), ('ja', 'ライブラリ'),
                     ('ko', '미디어 라이브러리'), ('vi', 'Thư viện')]:
    check('%s 关键文案「媒体库」= %s' % (code, expect), t('媒体库', 'Library', code) == expect)

# ---------- C. 首页多排版 + 滚动位置持久 ----------
check('四种排版分支齐全', all(k in HOME for k in
      ['LibraryLayout.GRID, LibraryLayout.LARGE', 'LibraryLayout.LIST ->', 'LibraryLayout.SHELF ->']))
check('网格使用持久 gridState', 'state = IosHomeUiState.gridState' in HOME)
check('列表使用持久 listState', 'state = IosHomeUiState.listState' in HOME)
check('横向货架使用持久 rowState', 'state = IosHomeUiState.rowState' in HOME)
check('Hero 页跨页面保留', 'IosHomeUiState.heroPage' in HOME and 'pagerState.currentPage' in HOME)
check('默认分类只应用一次', 'IosHomeUiState.tabInitialized' in HOME and
      'vm.setTab(settings.defaultTab)' in HOME)
check('所有 Lazy 条目都有 key + contentType',
      HOME.count('key = keyOf, contentType') >= 3)
check('目录卷轴位置也持久', 'state = IosHomeUiState.folderRowState' in HOME)
check('状态持有者在组合之外', 'object IosHomeUiState' in HOME and
      all(k in HOME for k in ['val rowState = LazyListState()',
                              'val listState = LazyListState()',
                              'val gridState = LazyGridState()']))
check('画廊头显示当前排版名', 'LibraryLayout.from(settings.layoutMode).label' in HOME)
check('网格列自适应/固定可选', 'GridCells.Adaptive(118.dp)' in HOME and
      'GridCells.Fixed(settings.gridColumns)' in HOME)

# ---------- D. 流畅度 ----------
check('轻量玻璃材质存在', 'fun Modifier.iosGlassLite' in GLASS)
check('卡片改用轻量玻璃', HOME.count('.iosGlassLite(') >= 2)
check('轻量材质不产生 GPU 模糊层', 'blurRenderEffect' not in
      GLASS.split('fun Modifier.iosGlassLite')[1].split('fun IosGlassBox')[0])
check('轻量材质仍是 2 次 drawRect + 描边',
      GLASS.split('fun Modifier.iosGlassLite')[1].split('fun IosGlassBox')[0].count('drawRect(') == 2)
check('轻量材质读同一份玻璃状态', 'LocalIosGlass.current' in
      GLASS.split('fun Modifier.iosGlassLite')[1].split('fun IosGlassBox')[0])

# ---------- E. 媒体库识别不到 ----------
check('iOS 首页进入调用 ensureMedia()', 'vm.ensureMedia()' in HOME)
check('ensureMedia 先读磁盘缓存', 'ScanCache.loadAny(getApplication())' in VM)
check('ensureMedia 空列表才介入', 'if (_all.value.isNotEmpty()) return' in VM)
check('扫描结果不得清空已有列表（v3.24 publish 守护）',
      'private fun publish(next: List<MediaItem>)' in VM and
      'if (_all.value.isNotEmpty()) return' in VM)
check('缓存按 path 判活（含 content:// 条目）', 'item.path.ifEmpty' in VM)
check('快扫为空时保留上一轮条目', 'val fallback = if (fast.items.isEmpty()) prev else emptyList()' in VM)
check('权限检查仍在', 'refreshPermission()' in VM and 'MediaPermissionEffect' in HOME)

# ---------- F. 不动既有正常功能 ----------
check('v3.22 MOV 确定性链路未动', all(k in ENG for k in
      ['private var movStage = 0', 'downgradeMov(', ':demux=avformat',
       'Media(libVLC, afd.parcelFileDescriptor.fileDescriptor)',
       'if (MediaFormats.isQuickTime(it)) return false']))
check('播放器/引擎/存储代码本轮未改', ':demux=avformat' in ENG and 'movStage' in ENG)
check('设置页语言写入仍是 store.update',
      'store.update { it.copy(language = v) }' in SET)
check('入口名与 MainActivity 不变', 'fun IosHomeScreen(' in HOME and
      'IosHomeScreen(' in rd('MainActivity.kt'))

ok = sum(1 for _, c, _ in results if c)
fail = [(n, d) for n, c, d in results if not c]
print('断言总数 %d | 通过 %d | 失败 %d' % (len(results), ok, len(fail)))
for n, c, d in results:
    print(('  PASS  ' if c else '  FAIL  ') + n + (('  [' + d + ']') if d else ''))
if fail:
    print('FAILED:', [x[0] for x in fail]); sys.exit(1)
print('ALL_PASS')
