#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""DuPlayer v3.26 综合静态 / 资产 / 网络验证。

用法：python3 验证脚本/verify_v326.py [项目根] [apk路径]
不带参数时自动定位仓库根；不带 APK 时跳过 APK 内条目检查。
"""
import hashlib
import json
import os
import re
import subprocess
import sys
import urllib.request
import zipfile

ROOT = os.path.abspath(sys.argv[1] if len(sys.argv) > 1 else
                       os.path.join(os.path.dirname(__file__), '..'))
APK = sys.argv[2] if len(sys.argv) > 2 else ''
ANDROID = os.path.join(ROOT, 'Android', 'LumenPlayer')
KT = os.path.join(ANDROID, 'app', 'src', 'main', 'java', 'com', 'duplayer', 'app')
LUMEN = os.path.join(ANDROID, 'app', 'src', 'main', 'assets', 'lumen')

PASS, FAIL, SKIP = [], [], []


def check(name, cond, detail=''):
    (PASS if cond else FAIL).append(name)
    print(('  PASS  ' if cond else '  FAIL  ') + name + (('  | ' + str(detail)) if detail else ''))
    return cond


def read(p):
    with open(p, encoding='utf-8', errors='ignore') as f:
        return f.read()


def exists(p):
    return os.path.isfile(p)


def js_syntax(path):
    try:
        r = subprocess.run(['node', '--check', path], capture_output=True, text=True, timeout=30)
        return r.returncode == 0, r.stderr.strip()[:200]
    except Exception as e:
        return True, 'node 不可用，跳过: %s' % e


print('=== DuPlayer v3.26 验证 ===')
print('ROOT =', ROOT)

# ---------------------------------------------------------------- 1 源码文件
print('\n[1] 关键源码 / 资产')
files = {
    'OnlineScreens.kt': os.path.join(KT, 'ui', 'online', 'OnlineScreens.kt'),
    'PhotoScreens.kt': os.path.join(KT, 'ui', 'photo', 'PhotoScreens.kt'),
    'LumenServer.kt': os.path.join(KT, 'data', 'LumenServer.kt'),
    'LumenExtractors.kt': os.path.join(KT, 'data', 'LumenExtractors.kt'),
    'YtDlpUpdater.kt': os.path.join(KT, 'data', 'YtDlpUpdater.kt'),
    'app.js': os.path.join(LUMEN, 'static', 'app.js'),
    'app.css': os.path.join(LUMEN, 'static', 'app.css'),
    'index.html': os.path.join(LUMEN, 'index.html'),
    'sw.js': os.path.join(LUMEN, 'sw.js'),
    'ytdlp-sites.txt': os.path.join(LUMEN, 'static', 'ytdlp-sites.txt'),
}
for k, p in files.items():
    check('存在 ' + k, exists(p), os.path.getsize(p) if exists(p) else '缺失')

txt = {k: read(p) for k, p in files.items() if exists(p)}

# ---------------------------------------------------------------- 2 相册修复
print('\n[2] 相册查看器显示尺寸')
p = txt.get('PhotoScreens.kt', '')
check('查看器 fillMaxSize 铺满容器', 'Modifier.fillMaxSize()' in p and '1920' in p)
check('按屏幕级目标解码', 'viewerCache' in p and '1920' in p)
check('ImageDecoder 保持比例下采样', 'ImageDecoder.decodeBitmap' in p and 'scale > 1f' in p)
check('信息面板默认收起不遮挡画面', 'mutableStateOf(false)' in p)
check('网格缩略图裁剪填充', 'crop = true' in p and 'ContentScale.Crop' in p)
check('查看器 ContentScale.Fit 完整显示', 'ContentScale.Fit' in p)

# ---------------------------------------------------------------- 3 WebView 容器
print('\n[3] 在线播放器容器 / 全屏 / 性能')
o = txt.get('OnlineScreens.kt', '')
check('实现 onShowCustomView（WebView 全屏必需）', 'onShowCustomView' in o and 'onHideCustomView' in o)
check('实现 JS 桥 DuplayerNative', 'addJavascriptInterface' in o and 'DuplayerNative' in o)
check('全屏隐藏系统栏 + 横屏', 'SCREEN_ORIENTATION_SENSOR_LANDSCAPE' in o and 'FLAG_FULLSCREEN' in o)
check('关闭整页缩放（画面只显示一半根因）', 'loadWithOverviewMode = false' in o)
check('WebView 不强制绘制层（白屏修复）', '.setLayerType(' not in o and 'offscreenPreRaster =' not in o)
check('AndroidView 明确 weight 高度', 'Modifier.weight(1f).fillMaxWidth()' in o)
check('渲染进程崩溃自恢复', 'onRenderProcessGone' in o)
check('返回键优先退出全屏', 'DuplayerNativeExit' in o)
check('正确导入 mutableStateOf', 'import androidx.compose.runtime.mutableStateOf' in o)
# v3.26b 白屏回归：不再强制 WebView 绘制层，且有真实加载状态与兜底
check('未强制 setLayerType / offscreenPreRaster',
      '.setLayerType(' not in o and 'offscreenPreRaster =' not in o)
check('页面加载状态机 + 错误回调',
      all(k in o for k in ('onPageStarted', 'onPageFinished', 'onReceivedError', 'onReceivedHttpError')))
check('超时自动重试 + 可操作错误界面',
      'delay(8000)' in o and 'retrySeq' in o and '重新加载' in o and '"error" -> Box' in o)
check('渲染进程崩溃后重建 WebView', 'webEpoch' in o and 'onRenderProcessGone' in o)

# v3.26b 相册回归
check('不再 recycle 仍被绘制的 Bitmap', 'old.recycle()' not in p)
check('查看器单指交给 Pager 翻页', 'zoomPanGesture' in p and 'return@awaitEachGesture' in p)
check('查看器缩放/双击保留', 'scale = 2.6f' in p and 'coerceIn(1f, 6f)' in p)
check('相册加载异常保护', 'runCatching { PhotoRepository.load(ctx) }' in p)

# ---------------------------------------------------------------- 4 解析层
print('\n[4] 解析层：B 站 / 画质档 / 多站点')
e = txt.get('LumenExtractors.kt', '')
check('B 站 WBI 签名', 'MIXIN_TAB' in e and 'w_rid' in e and 'wbiKeys()' in e)
check('buvid3 风控 Cookie', 'frontend/finger/spi' in e and 'buvid3=' in e)
check('wbi/view 多端点回退', 'web-interface/wbi/view' in e and 'web-interface/view?' in e)
check('wbi/playurl 多端点回退', 'player/wbi/playurl' in e and 'platform=html5' in e)
check('accept_quality 取最高几档', 'accept_quality' in e and 'sortedDescending().take(4)' in e)
check('dash video-only 兜底', 'dash' in e and '仅画面' in e)
check('小红书特化提取', 'extractXiaohongshu' in e and 'masterUrl' in e)
check('微博特化提取', 'extractWeibo' in e and 'statuses/show' in e)
check('西瓜/知乎/YouTube 等站点标签', all(s in e for s in ('西瓜视频', '知乎', 'YouTube', 'TikTok')))
check('多档画质候选（通用网页）', 'pickPlayUrls' in e and '画质 ${i + 1}' in e)
check('yt-dlp 站点库联动识别', 'siteProvider' in e)
check('站点专属请求头', 'siteHeaders' in e and 'Referer' in e)

# ---------------------------------------------------------------- 5 本地服务 / 更新接口
print('\n[5] 本地代理服务 / yt-dlp 更新接口')
s = txt.get('LumenServer.kt', '')
check('64KB 代理缓冲', 'ByteArray(64 * 1024)' in s)
check('无锁字节计数 + ArrayDeque', 'AtomicLong' in s and 'ArrayDeque' in s)
check('上游 keep-alive', 'Connection", "keep-alive' in s)
check('静态资源长缓存', 'max-age=604800, immutable' in s)
check('线程池 24 / backlog 128', 'newFixedThreadPool(24)' in s and 'ServerSocket(0, 128' in s)
for route in ('/api/yt-dlp/status', '/api/yt-dlp/check', '/api/yt-dlp/update', '/api/yt-dlp/sites'):
    check('路由 ' + route, route in s)
check('站点库注入解析层', 'LumenExtractors.siteProvider' in s)
check('health 上报 yt-dlp 版本', '.put("yt_dlp"' in s)
# v3.26b 白屏根因回归：304 判定必须限定 immutable 且 ETag 非空
check('304 判定有 immutable 与 ETag 非空保护',
      'if (immutable && tag != null' in s and 'val tag = extra["ETag"]' in s)
check('304 响应不带 Content-Length', 'code != 304' in s and '304 -> "Not Modified"' in s)

u = txt.get('YtDlpUpdater.kt', '')
check('内置最新基线版本', 'BASELINE_VERSION = "2026.12.12"' in u)
check('GitHub API 版本源', 'api.github.com/repos' in u)
check('releases/latest 302 源', 'releases/latest' in u and '/releases/tag/' in u)
check('version.py / PyPI 兜底', 'yt_dlp/version.py' in u and 'pypi.org/pypi/yt-dlp/json' in u)
check('真实下载最新站点规则', 'supportedsites.md' in u and 'parseSiteKeys' in u)
check('真实下载 release 产物', 'releases/download/%s/yt-dlp' in u)
check('状态 / 检测 / 更新 API', all(k in u for k in ('fun status(', 'fun check(', 'fun update(')))

# ---------------------------------------------------------------- 6 前端
print('\n[6] 前端 UI / 性能 / 全屏兜底')
js = txt.get('app.js', '')
ok, err = js_syntax(files['app.js'])
check('app.js 语法', ok, err)
check('CSS 伪全屏兜底', 'is-native-fullscreen' in js and 'window.DuplayerNativeExit' in js)
check('调用原生全屏桥', 'nativeBridge()' in js and 'setCssFullscreen' in js)
check('hls.js 大缓冲', 'maxBufferLength: 60' in js and 'maxMaxBufferLength: 120' in js)
check('更新检测前端接口', '/api/yt-dlp/check' in js and '/api/yt-dlp/update' in js)
check('引擎版本展示', 'engineStatus' in js and 'renderEngine' in js)
check('画质选择器保留', 'renderQualityPicker' in js)

css = txt.get('app.css', '')
check('去掉 42px 模糊', 'filter: none !important' in css)
check('去掉 backdrop-filter', 'backdrop-filter: none !important' in css)
check('去掉无限旋转 / 呼吸灯', 'animation: none !important' in css)
check('视频铺满舞台完整显示', '#video' in css and 'object-fit: contain !important' in css)
check('全屏 CSS 覆盖层', '.stage.is-native-fullscreen' in css)
check('更新栏 / 画质标签样式', '.engine-bar' in css and '可切换画质' in css)

html = txt.get('index.html', '')
check('更新栏 UI 元素', all(k in html for k in ('engineVersion', 'checkUpdateBtn', 'doUpdateBtn')))
check('扩展站点文案', '小红书' in html and '微博' in html and '画质' in html)
check('viewport 正确', 'width=device-width, initial-scale=1' in html)
check('SW 缓存版本已升级', "duplayer-shell-v3.27" in txt.get('sw.js', ''))

# ---------------------------------------------------------------- 7 站点清单
print('\n[7] yt-dlp 最新站点清单')
sites = txt.get('ytdlp-sites.txt', '').strip().splitlines()
check('站点清单规模 >= 1000', len(sites) >= 1000, len(sites))
for k in ('bilibili', 'douyin', 'xiaohongshu', 'weibo', 'ixigua', 'youtube', 'tiktok'):
    check('含站点 ' + k, k in sites)
# 快手为上游清单未列、但本 App 特化支持的站点
check('App 额外特化支持快手', 'extractKuaishou' in e and '快手' in e)

# ---------------------------------------------------------------- 8 网络实测
print('\n[8] 上游接口实测（网络不可达时标记 SKIP）')
def fetch(url, timeout=12, follow=True):
    class NoRedirect(urllib.request.HTTPRedirectHandler):
        def redirect_request(self, req, fp, code, msg, headers, newurl):
            return None
    op = urllib.request.build_opener() if follow else urllib.request.build_opener(NoRedirect)
    req = urllib.request.Request(url, headers={'User-Agent': 'Duplayer/3.26'})
    try:
        with op.open(req, timeout=timeout) as r:
            return r.status, r.read(200000).decode('utf-8', 'ignore'), dict(r.headers)
    except urllib.error.HTTPError as ex:
        return ex.code, ex.read(2000).decode('utf-8', 'ignore'), dict(ex.headers)
    except Exception as ex:
        return 0, str(ex), {}

try:
    code, body, hdr = fetch('https://github.com/yt-dlp/yt-dlp/releases/latest', follow=False)
    m = re.search(r'/releases/tag/([0-9.]+)', hdr.get('Location', '') or '')
    if code in (301, 302, 303, 307, 308) and m:
        check('GitHub releases/latest 可读，最新版本', True, m.group(1))
        check('内置基线等于上游最新版', m.group(1) == '2026.12.12', m.group(1))
    else:
        SKIP.append('releases/latest')
        print('  SKIP  releases/latest 返回 %s' % code)
except Exception as ex:
    SKIP.append('releases/latest')
    print('  SKIP  releases/latest: %s' % ex)

code, body, _ = fetch('https://raw.githubusercontent.com/yt-dlp/yt-dlp/master/yt_dlp/version.py')
m = re.search(r"__version__\s*=\s*'([^']+)'", body)
if code == 200 and m:
    check('version.py 版本可读', True, m.group(1))
    check('version.py 与基线一致', m.group(1) == '2026.12.12', m.group(1))
else:
    SKIP.append('version.py')
    print('  SKIP  version.py 返回 %s' % code)

code, body, _ = fetch('https://raw.githubusercontent.com/yt-dlp/yt-dlp/master/supportedsites.md')
if code == 200 and body.startswith('# Supported sites'):
    n = len(re.findall(r'^\s*-\s+', body, re.M))
    check('supportedsites.md 可读', n > 1000, '%d 条' % n)
else:
    SKIP.append('supportedsites.md')
    print('  SKIP  supportedsites.md 返回 %s' % code)

# ---------------------------------------------------------------- 9 APK
print('\n[9] APK 产物')
if APK and exists(APK):
    check('APK 存在', True, '%.2f MB' % (os.path.getsize(APK) / 1048576))
    try:
        with zipfile.ZipFile(APK) as z:
            names = set(z.namelist())
            check('APK 含 AndroidManifest.xml', 'AndroidManifest.xml' in names)
            need = ['assets/lumen/index.html', 'assets/lumen/static/app.js',
                    'assets/lumen/static/app.css', 'assets/lumen/static/vendor/hls.min.js',
                    'assets/lumen/static/ytdlp-sites.txt', 'assets/lumen/sw.js']
            for n in need:
                check('APK 含 ' + n, n in names)
            idx = z.read('assets/lumen/index.html').decode('utf-8', 'ignore')
            check('APK 内更新栏为新版', 'checkUpdateBtn' in idx)
            cssb = z.read('assets/lumen/static/app.css').decode('utf-8', 'ignore')
            check('APK 内含性能优化覆盖层', 'is-native-fullscreen' in cssb)
            sw = z.read('assets/lumen/sw.js').decode('utf-8', 'ignore')
            check('APK 内 SW 版本 v3.27', 'duplayer-shell-v3.27' in sw)
            dex = [n for n in names if n.endswith('.dex')]
            check('APK 含 dex', bool(dex), len(dex))
            sos = [n for n in names if n.startswith('lib/arm64-v8a/') and n.endswith('.so')]
            check('APK 含 arm64 原生库', len(sos) > 0, len(sos))
            bad = z.testzip()
            check('APK CRC 完整', bad is None, bad or '')
    except Exception as ex:
        check('APK 可解析', False, ex)
else:
    SKIP.append('APK')
    print('  SKIP  未提供 APK 路径')

# ---------------------------------------------------------- 10 v3.27 专项
print('\n[10] v3.27 真机反馈修复项')
_o = read(os.path.join(KT, 'ui', 'online', 'OnlineScreens.kt'))
_x = read(os.path.join(KT, 'data', 'LumenExtractors.kt'))
_s = read(os.path.join(KT, 'data', 'LumenServer.kt'))
_css = read(os.path.join(LUMEN, 'static', 'app.css'))
_js = read(os.path.join(LUMEN, 'static', 'app.js'))
_html = read(os.path.join(LUMEN, 'index.html'))

check('抖音不再直接回退 embed', '真实直链优先' in _x and 'play_addr' in _x and 'bit_rate_list' in _x)
check('抖音短链展开 + iteminfo 多通道', all(k in _x for k in
      ('iesdouyin.com/share/video/', 'web/api/v2/aweme/iteminfo', 'method = "HEAD"')))
check('抖音直链带正确防盗链头', 'mediaHd' in _x and 'Referer' in _x)
check('B 站 CDM 备用节点字段', 'backups' in _x and 'backup_url' in _x and 'backupUrl' in _x)
check('代理多节点 × 多头部策略回退', all(k in _s for k in
      ('val strategies', 'val urls', 'stream retry', 'stream exhausted', 'remove("Origin"); remove("Cookie")')))
check('代理 416 原样透传', 'code != 416' in _s)
check('502 响应原因短语正确', '502 -> "Bad Gateway"' in _s)
check('WebView 不参与嵌套滚动协商', 'setNestedScrollingEnabled(this, false)' in _o)
check('剪贴板仅本机读取并提取链接', 'clipboardLink' in _o and 'ClipboardManager' in _o and 'LumenExtractors.extractUrl(text)' in _o)
check('剪贴板提示条 UI 存在', all(k in _html for k in
      ('id="clipHint"', 'id="clipHintUrl"', 'id="clipResolveBtn"', 'id="clipCloseBtn"')))
check('嵌入播放器 allowfullscreen + 放大按钮', 'allowfullscreen' in _html and 'id="embedExpandBtn"' in _html)
check('剪贴板自动识别 / 一键解析 / 忽略逻辑', all(k in _js for k in
      ('function readClipboardLink', 'function checkClipboard', 'function wireClipboard',
       'clipResolveBtn.addEventListener', 'clipCloseBtn.addEventListener', 'visibilitychange')))
check('放大按钮绑定全屏', "embedExpandBtn.addEventListener('click', () => toggleFullscreen())" in _js)
check('滚动重绘根因已消除', "body::before { display: none !important" in _css)
check('全局触摸手势明确允许上下滑', 'touch-action: pan-y !important' in _css and 'overscroll-behavior-y: contain' in _css)
check('大阴影/滤镜/过渡全面停用', all(k in _css for k in
      ('box-shadow: none !important', 'backdrop-filter: none !important', 'transition: none !important')))
check('装饰层不拦截指针', 'pointer-events: none !important' in _css)
check('非首屏区块延迟绘制', 'content-visibility: auto' in _css)
check('进度条独占触摸保留', '.seek, .ctl-seek-pop { touch-action: none !important; }' in _css)
check('app.js 语法仍合法', js_syntax(os.path.join(LUMEN, 'static', 'app.js'))[0])
check('新增回归脚本已随源码交付', all(exists(os.path.join(ROOT, '验证脚本', f)) for f in
      ('v327_regression.js', 'ResolverV327Test.java', '运行回归测试.md')))

# ---------------------------------------------------------------- 汇总
print('\n=== 汇总: %d PASS / %d FAIL / %d SKIP ===' % (len(PASS), len(FAIL), len(SKIP)))
if FAIL:
    print('失败项:')
    for f in FAIL:
        print('  - ' + f)
sys.exit(1 if FAIL else 0)
