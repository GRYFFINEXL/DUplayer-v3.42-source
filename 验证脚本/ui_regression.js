/* DuPlayer v3.26 前端交互回归（无头 Chromium） */
const { chromium } = require('playwright');

const URL = process.argv[2] || 'http://127.0.0.1:18888/';
const PASS = [], FAIL = [];
const check = (name, cond, detail = '') => {
  (cond ? PASS : FAIL).push(name);
  console.log((cond ? '  PASS  ' : '  FAIL  ') + name + (detail ? '  | ' + detail : ''));
};
const sleep = (ms) => new Promise(r => setTimeout(r, ms));

(async () => {
  const browser = await chromium.launch({
    headless: true,
    executablePath: '/usr/bin/google-chrome',
    args: ['--no-sandbox', '--disable-dev-shm-usage', '--autoplay-policy=no-user-gesture-required'],
  });
  const ctx = await browser.newContext({ viewport: { width: 390, height: 844 }, deviceScaleFactor: 2 });
  const page = await ctx.newPage();
  const errors = [], warnings = [];
  page.on('pageerror', e => errors.push('pageerror: ' + e.message));
  page.on('console', m => {
    if (m.type() === 'error') errors.push('console.error: ' + m.text());
    if (m.type() === 'warning') warnings.push(m.text());
  });
  page.on('requestfailed', r => {
    // /api/stream 404 属预期（无 mp4 素材），其余请求失败都算异常
    if (!r.url().includes('/api/stream/')) errors.push('requestfailed: ' + r.url() + ' ' + (r.failure() || {}).errorText);
  });

  console.log('=== DuPlayer v3.26 前端回归 ===');
  await page.goto(URL, { waitUntil: 'networkidle', timeout: 30000 });
  await sleep(700);

  // ---------------------------------------------------------------- 1 首屏
  console.log('\n[1] 首屏与引擎版本栏');
  check('页面标题正确', (await page.title()).includes('Duplayer'), await page.title());
  for (const id of ['urlInput', 'resolveBtn', 'engineVersion', 'engineSites',
                    'checkUpdateBtn', 'doUpdateBtn', 'video', 'fsBtn',
                    'qualityPicker', 'stage']) {
    check('存在 #' + id, (await page.locator('#' + id).count()) === 1);
  }
  const ver = await page.locator('#engineVersion').textContent();
  check('引擎版本展示 yt-dlp 2026.12.12', ver.includes('2026.12.12'), ver);
  const sites = await page.locator('#engineSites').textContent();
  check('站点数展示 1356', sites.includes('1356'), sites);
  const health = await page.locator('#statusText').textContent();
  check('健康检测已连通', !/离线|检测中|失败/.test(health), health);

  // ---------------------------------------------------------------- 2 性能降级
  console.log('\n[2] 昂贵效果降级（WebView 卡顿根因）');
  const css = await page.evaluate(() => {
    const g = (sel, prop) => {
      const e = document.querySelector(sel);
      return e ? getComputedStyle(e)[prop] : 'NO_ELEMENT';
    };
    return {
      posterFilter: g('.stage-poster', 'filter'),
      hudBackdrop: g('.stage-hud', 'backdropFilter'),
      apertureAnim: g('.idle-aperture', 'animationName'),
      recAnim: g('.rec-dot', 'animationName'),
      videoPosition: g('#video', 'position'),
      videoFit: g('#video', 'objectFit'),
      videoW: g('#video', 'width'),
      videoH: g('#video', 'height'),
      stageAspect: g('.stage', 'aspectRatio'),
    };
  });
  check('海报无 blur', css.posterFilter === 'none', css.posterFilter);
  check('HUD 无 backdrop-filter', css.hudBackdrop === 'none', css.hudBackdrop);
  check('无限旋转动画已移除', css.apertureAnim === 'none', css.apertureAnim);
  check('呼吸灯动画已移除', css.recAnim === 'none', css.recAnim);
  check('视频层铺满容器', css.videoPosition === 'absolute' && css.videoFit === 'contain',
        `${css.videoPosition} / ${css.videoFit} / ${css.videoW} x ${css.videoH}`);
  check('横屏舞台 16:9', css.stageAspect.includes('16 / 9') || css.stageAspect.includes('1.777'), css.stageAspect);

  // ---------------------------------------------------------------- 3 更新接口
  console.log('\n[3] yt-dlp 检测更新 / 更新交互');
  await page.click('#checkUpdateBtn');
  await sleep(500);
  let toast = await page.locator('#toast').textContent();
  check('检测更新给出反馈', /最新|新版本/.test(toast), toast);
  await page.click('#doUpdateBtn');
  await sleep(600);
  toast = await page.locator('#toast').textContent();
  check('更新动作给出真实结果', /已更新|规则/.test(toast), toast);
  check('更新后版本仍展示', (await page.locator('#engineVersion').textContent()).includes('2026.12.12'));

  // ---------------------------------------------------------------- 4 解析与画质
  console.log('\n[4] 解析播放 / 多档画质切换');
  await page.fill('#urlInput', 'https://www.bilibili.com/video/BV1GJ411x7h7');
  await page.click('#resolveBtn');
  await page.waitForSelector('#nowPlaying:not([hidden])', { timeout: 12000 });
  const np = await page.locator('#npTitle').textContent();
  check('正在播放信息出现', np.includes('多档画质'), np);
  const qcount = await page.locator('.q-btn').count();
  check('画质选择器渲染 4 档', qcount === 4, String(qcount));
  const labels = await page.locator('.q-btn').allTextContents();
  check('最高档为 1080P', labels[0].includes('1080P'), labels.join(' / '));
  check('默认选中第一档', (await page.locator('.q-btn[aria-pressed="true"]').count()) === 1);
  await page.locator('.q-btn').nth(2).click();
  await sleep(400);
  const pressed = await page.locator('.q-btn[aria-pressed="true"]').textContent();
  check('可自主切换到 480P 档', pressed.includes('480P'), pressed);
  const parts = await page.locator('#partsRow').isVisible();
  check('分P 列表显示', parts);
  const partBtns = await page.locator('#partsList button, .part-btn').count();
  check('分P 有 3 个按钮', partBtns === 3, String(partBtns));
  const stageQuality = await page.locator('#stageQuality').textContent();
  check('舞台画质标签更新', stageQuality.length > 0 && stageQuality !== '—', stageQuality);

  // ---------------------------------------------------------------- 5 全屏
  console.log('\n[5] 全屏能力（CSS 兜底 + 返回键桥）');
  const stageState = await page.locator('#stage').getAttribute('data-state');
  check('视频实际进入播放态', stageState === 'playing' || stageState === 'ready', stageState);
  // 播放 3.4s 后控制条会自动隐藏，先像用户一样点一下舞台唤出
  await page.click('#stage', { position: { x: 100, y: 60 } });
  await sleep(300);
  check('控制条可唤出', await page.locator('#fsBtn').isVisible());
  await page.click('#fsBtn');
  await sleep(600);
  const fs = await page.evaluate(() => ({
    native: !!document.fullscreenElement,
    css: document.querySelector('#stage').classList.contains('is-native-fullscreen'),
  }));
  check('Fullscreen API 或 CSS 兜底进入全屏', fs.native || fs.css, JSON.stringify(fs));
  const box = await page.locator('#stage').boundingBox();
  check('全屏舞台占满视口', box.width >= 390 && box.height >= 800,
        `${Math.round(box.width)}x${Math.round(box.height)}`);
  check('全屏按钮文案切换为退出', (await page.locator('#fsLabel').textContent()).includes('退出'));
  const hasExit = await page.evaluate(() => typeof window.DuplayerNativeExit === 'function');
  check('原生返回键退出桥存在', hasExit);
  await page.click('#fsBtn');
  await sleep(500);
  check('再次点击退出全屏', await page.evaluate(() =>
    !document.fullscreenElement && !document.querySelector('#stage').classList.contains('is-native-fullscreen')));

  // 5b) 强制 Fullscreen API 不可用，验证 CSS 全屏兜底（WebView 内核不支持时的路径）
  console.log('\n[5b] Fullscreen API 不可用时的 CSS 兜底');
  const page2 = await ctx.newPage();
  const errors2 = [];
  page2.on('pageerror', e => errors2.push(e.message));
  await page2.addInitScript(() => {
    HTMLElement.prototype.requestFullscreen = () => Promise.reject(new Error('blocked for test'));
    HTMLElement.prototype.webkitRequestFullscreen = undefined;
    HTMLVideoElement.prototype.webkitEnterFullscreen = undefined;
  });
  await page2.goto(URL, { waitUntil: 'networkidle', timeout: 30000 });
  await page2.fill('#urlInput', 'https://www.bilibili.com/video/BV1GJ411x7h7');
  await page2.click('#resolveBtn');
  await page2.waitForSelector('#nowPlaying:not([hidden])', { timeout: 12000 });
  await sleep(400);
  await page2.click('#stage', { position: { x: 100, y: 60 } });
  await page2.click('#fsBtn');
  await sleep(600);
  check('CSS 全屏兜底生效', await page2.evaluate(() =>
    document.querySelector('#stage').classList.contains('is-native-fullscreen')));
  const box2 = await page2.locator('#stage').boundingBox();
  check('兜底全屏占满视口', box2.width >= 390 && box2.height >= 800,
        `${Math.round(box2.width)}x${Math.round(box2.height)}`);
  await page2.evaluate(() => window.DuplayerNativeExit());
  await sleep(400);
  check('返回键桥可退出兜底全屏', await page2.evaluate(() =>
    !document.querySelector('#stage').classList.contains('is-native-fullscreen')));
  check('兜底路径无 JS 异常', errors2.length === 0, errors2.slice(0, 3).join(' ; '));
  await page2.close();

  // ---------------------------------------------------------------- 6 滚动与错误
  console.log('\n[6] 滚动 / 运行时异常');
  await page.evaluate(() => window.scrollTo(0, document.body.scrollHeight));
  await sleep(300);
  await page.evaluate(() => window.scrollTo(0, 0));
  await sleep(300);
  const scrollY = await page.evaluate(() => window.scrollY);
  check('页面可正常滚动回顶部', scrollY === 0, String(scrollY));
  // 过滤掉无 mp4 素材导致的媒体加载报错（沙盒限制，非前端缺陷）
  const real = errors.filter(e => !/api\/stream|MEDIA_ELEMENT_ERROR|Failed to load resource: the server responded with a status of 404/i.test(e));
  check('无 JS 运行时异常', real.length === 0, real.slice(0, 4).join(' ; '));
  console.log('  INFO  媒体资源相关报错（预期，沙盒无 mp4 素材）: ' +
              errors.filter(e => !real.includes(e)).length);

  console.log('\n=== 汇总: ' + PASS.length + ' PASS / ' + FAIL.length + ' FAIL ===');
  if (FAIL.length) console.log('失败项:\n  - ' + FAIL.join('\n  - '));
  await browser.close();
  process.exit(FAIL.length ? 1 : 0);
})().catch(e => { console.error('FATAL', e); process.exit(2); });
