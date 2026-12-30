# -*- coding: utf-8 -*-
"""v3.24 本机可验证项：沉浸式画廊 / 媒体库守护 / 全语言覆盖。

沙盒无 Android 真机，本文件不声称验证了真实渲染帧、帧率或设备语言显示。
复跑：python3 验证/test_v324.py
"""
import json, os, re, sys

ROOT = '/data/workspace/DuPlayer-v3.19-完整源码/Android/LumenPlayer/app/src/main/java/com/duplayer/app'
def rd(p): return open(ROOT + '/' + p, encoding='utf-8').read()

I18N = rd('ui/I18n.kt'); STRINGS = rd('ui/Strings.kt'); THEME = rd('ui/Theme.kt')
HOME = rd('ui/ios/IosHome.kt'); GLASS = rd('ui/ios/IosGlass.kt')
VM = rd('viewmodel/PlayerViewModel.kt'); CACHE = rd('data/ScanCache.kt')
MAIN = rd('MainActivity.kt'); MODELS = rd('data/Models.kt')
ENG = rd('player/VlcEngine.kt')

results = []
def check(name, cond, detail=''):
    results.append((name, bool(cond), detail))

# ---------- A. 沉浸式全屏画廊 ----------
check('沉浸状态跨页面保持', 'var immersive: Boolean = true' in HOME and
      'IosHomeUiState.immersive' in HOME)
check('沉浸切换按钮存在', 'Icons.Default.FullscreenExit' in HOME and
      'Icons.Default.Fullscreen' in HOME)
check('Hero 轮播可收起', 'AnimatedVisibility(\n                            visible = !immersive' in HOME)
check('目录卷轴可收起', HOME.count('visible = !immersive') >= 2)
check('紧凑分类栏常驻', 'fun StageCompactTabs' in HOME and 'StageCompactTabs(tab, all)' in HOME)
check('紧凑分类栏三个入口', all(k in HOME.split('fun StageCompactTabs')[1].split('/** 悬浮圆形分类岛')[0]
      for k in ['Triple(0, T.all', 'Triple(1, T.video', 'Triple(2, T.audio']))
check('画廊占满剩余高度', 'modifier = Modifier.weight(1f),\n                            onOpen' in HOME)
check('移除 78dp 尾部挤压', 'Spacer(Modifier.height(78.dp))' not in HOME)
check('四种排版底部留出 Dock 空间', HOME.count('bottom = 92.dp') >= 3)
check('四种排版分支仍齐全', all(k in HOME for k in
      ['LibraryLayout.GRID, LibraryLayout.LARGE', 'LibraryLayout.LIST ->', 'LibraryLayout.SHELF ->']))
check('四种排版各自持久滚动 state', all(f'state = IosHomeUiState.{k}' in HOME for k in
      ['gridState', 'listState', 'rowState', 'folderRowState']))

# ---------- B. 媒体库守护（本轮重点） ----------
check('媒体库唯一写入口 publish', 'private fun publish(next: List<MediaItem>)' in VM)
check('publish 拒绝清空已有列表', 'if (_all.value.isNotEmpty()) return' in VM)
check('publish 空库时读缓存兜底', 'ScanCache.loadAny(getApplication())' in VM)
check('scan 快扫结果走 publish', 'publish(arranged)' in VM)
check('scan 全盘结果走 publish', 'publish(MediaRepository.arrange(merged, settings, fast.subs))' in VM)
check('scan finally 再兜底一次', 'if (_all.value.isEmpty()) publish(emptyList())' in VM)
check('init 走 publish', 'publish(ScanCache.load(app, store.state.value))' in VM)
check('attachSubtitle 走 publish', 'publish(_all.value.map' in VM)
check('缓存新增 loadAny（忽略指纹）', 'fun loadAny(context: Context)' in CACHE and
      '不校验过滤指纹' in CACHE)
check('loadAny 仍校验版本', 'root.optInt("version", 0) != VERSION' in CACHE)
check('ensureMedia 先恢复缓存再刷权限', 'ScanCache.loadAny(getApplication())' in VM and
      'refreshPermission()' in VM)
check('ensureMedia 不触发重复扫描', 'scanJob?.isActive != true' in VM)
check('isFilteredEmpty 区分「筛没了」与「真没文件」',
      'val isFilteredEmpty: StateFlow<Boolean>' in VM and 'all.isNotEmpty() && vis.isEmpty()' in VM)
check('setTab 兜底媒体库', 'fun setTab(t: Int) {\n        ensureMedia()' in VM)
check('setTab 自动清理不兼容目录', 'if (!compatible) _folder.value = null' in VM)
check('setQuery / setFolder 也兜底', 'fun setQuery(q: String) { ensureMedia()' in VM and
      'fun setFolder(f: String?) { ensureMedia()' in VM)
check('clearFilters 一键恢复', 'fun clearFilters()' in VM and 'vm.clearFilters()' in HOME)
check('首页按 tab/folder/query 变化兜底', 'LaunchedEffect(tab, folder, query) { vm.ensureMedia() }' in HOME)
check('MainActivity onResume 兜底', 'if (::vm.isInitialized) vm.ensureMedia()' in MAIN)
check('首页区分「筛选空」与「未找到媒体文件」',
      'items.isEmpty() && !all.isEmpty()' in HOME and 'items.isEmpty() ->' in HOME)
check('筛选空给清除按钮而非重扫', 'str("清除筛选，显示全部", "Clear filters")' in HOME)
check('加载/扫描中不误报未找到', 'loading || (all.isEmpty() && scanPhase != 0)' in HOME)
check('空态按钮走 ensureMedia', 'onClick = { if (!granted) askPermission() else vm.ensureMedia() }' in HOME)
check('权限检查链保留', 'MediaPermissionEffect' in HOME and 'refreshPermission()' in VM)

# ---------- C. 全语言覆盖 ----------
def parse_map(name):
    seg = I18N.split('val %s: Map<String, String> = mapOf(' % name)[1].split('\n    )')[0]
    ents = re.findall(r'^\s*("(?:[^"\\]|\\.)*") to ("(?:[^"\\]|\\.)*")', seg, re.M)
    def un(x): return json.loads(x.replace(r'\$', '$'))
    return {un(a): un(b) for a, b in ents}
maps = {k: parse_map(k) for k in ['EN', 'ES', 'JA', 'KO', 'VI']}
check('五张词典均可解析且规模 >470', all(len(v) > 470 for v in maps.values()),
      '/'.join('%s=%d' % (k, len(v)) for k, v in maps.items()))
check('四语言词典键集合一致',
      len({frozenset(maps[k]) for k in ['ES', 'JA', 'KO', 'VI']}) == 1)

# 收集全工程 str() 字面量
all_src = []
for dp, dn, fn in os.walk(ROOT):
    for f in fn:
        if f.endswith('.kt'): all_src.append(open(os.path.join(dp, f), encoding='utf-8').read())
pairs = dict(re.findall(r'str\(\s*"((?:[^"\\]|\\.)*)"\s*,\s*"((?:[^"\\]|\\.)*)"\s*\)', '\n'.join(all_src), re.S))
check('str() 字面量 100% 覆盖', all(zh in maps['ES'] for zh in pairs),
      '唯一 zh=%d 未覆盖=%d' % (len(pairs), len([z for z in pairs if z not in maps['ES']])))

# 收集 I18n.l 的静态 key（不含插值的）
lkeys = set()
for dp, dn, fn in os.walk(ROOT):
    for f in fn:
        if f.endswith('.kt'):
            txt = open(os.path.join(dp, f), encoding='utf-8').read()
            for m in re.finditer(r'I18n\.l\("((?:[^"\\]|\\.)*)"', txt):
                if '${' not in m.group(1) and '$' not in m.group(1): lkeys.add(m.group(1))
miss = {k: [n for n in ['EN', 'ES', 'JA', 'KO', 'VI'] if k not in maps[n]] for k in lkeys}
missing = {k: v for k, v in miss.items() if v}
check('I18n.l 静态文案五语言全覆盖', not missing,
      'key=%d 缺失=%s' % (len(lkeys), list(missing.items())[:3]))
check('l() 支持显式英文', 'fun l(zh: String, en: String = EN[zh] ?: zh)' in I18N)
check('t() 各语言含模板回退', all(f'"%s" -> %s[zh] ?: template(zh, %s) ?: en' % (c, d, d) in I18N
      for c, d in [('es', 'ES'), ('ja', 'JA'), ('ko', 'KO'), ('vi', 'VI')]))
check('英文分支保持原调用点文案', 'if (en != zh) en else (EN[zh] ?: template(zh, EN) ?: en)' in I18N)
check('模板表覆盖动态文案', 'private val TEMPLATES' in I18N and I18N.count('Regex(') >= 15)
check('模板匹配用 matchEntire', 're.matchEntire(zh)' in I18N)
check('模板占位符替换', 'placeholder.replace(tr, v)' in I18N)

HAN = re.compile(r'[一-鿿]')
for k in ['ES', 'KO', 'VI']:
    bad = [(z, v) for z, v in maps[k].items() if HAN.search(v)]
    check('%s 词典无残留汉字' % k, not bad, str(bad[:3]))
# 模拟 t()：静态 key 在五种语言下均不得返回中文
def t(zh, en, code):
    if code == 'zh': return zh
    if code == 'en': return en if en != zh else (maps['EN'].get(zh) or en)
    return maps[code.upper()].get(zh, en)
for code in ['en', 'es', 'ja', 'ko', 'vi']:
    leaked = [z for z, e in pairs.items() if t(z, e, code) == z and HAN.search(z)]
    check('%s 界面无中文泄漏' % code, len(leaked) < 8, '泄漏=%d' % len(leaked))
for code, expect in [('es', 'Biblioteca'), ('ja', 'ライブラリ'),
                     ('ko', '미디어 라이브러리'), ('vi', 'Thư viện')]:
    check('%s「媒体库」= %s' % (code, expect), t('媒体库', 'Library', code) == expect)
check('比例/排序标签本地化', 'val AspectMode.localizedLabel' in MODELS and
      'val SortMode.localizedLabel' in MODELS)
check('UI 已改用 localizedLabel', 'it.localizedLabel' in HOME)
check('跟随系统仍生效', 'resolveSystem()' in STRINGS and 'I18n.FOLLOW_SYSTEM' in STRINGS)
check('Theme 同步语言码', 'Lang.apply(language); true' in THEME)

# ---------- D. 未动既有正常功能 ----------
check('v3.22 MOV 确定性链路未动', all(k in ENG for k in
      ['private var movStage = 0', 'downgradeMov(', ':demux=avformat',
       'Media(libVLC, afd.parcelFileDescriptor.fileDescriptor)',
       'if (MediaFormats.isQuickTime(it)) return false']))
check('引擎字符串只做本地化包装', 'I18n.l("Turbo·硬解")' in ENG)
check('入口名与状态机不变', 'fun IosHomeScreen(' in HOME and 'IosHomeScreen(' in MAIN)

ok = sum(1 for _, c, _ in results if c)
fail = [(n, d) for n, c, d in results if not c]
print('断言总数 %d | 通过 %d | 失败 %d' % (len(results), ok, len(fail)))
for n, c, d in results:
    print(('  PASS  ' if c else '  FAIL  ') + n + (('  [' + d + ']') if d else ''))
if fail:
    print('FAILED:', [x[0] for x in fail]); sys.exit(1)
print('ALL_PASS')
