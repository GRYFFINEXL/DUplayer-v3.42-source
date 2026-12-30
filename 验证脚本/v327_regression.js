/* DuPlayer v3.27 专项回归：剪贴板一键解析 / 滚动流畅度 / 嵌入播放器全屏 */
const { chromium } = require('playwright');
const URL = process.argv[2] || 'http://127.0.0.1:18890/';
const PASS = [], FAIL = [];
const check = (name, cond, detail = '') => {
  (cond ? PASS : FAIL).push(name);
  console.log((cond ? '  PASS  ' : '  FAIL  ') + name + (detail ? '  | ' + detail : ''));
};
const sleep = ms => new Promise(r => setTimeout(r, ms));

(async () => {
  const browser = await chromium.launch({
    headless: true, executablePath: '/usr/bin/google-chrome',
    args: ['--no-sandbox', '--disable-dev-shm-usage', '--autoplay-policy=no-user-gesture-required'],
  });
  const ctx = await browser.newContext({
    viewport: { width: 390, height: 844 }, deviceScaleFactor: 2, hasTouch: true, isMobile: true,
  });
  await ctx.addInitScript(() => {
    window.__CLIP__ = '';
    window.DuplayerNative = {
      clipboardLink: () => window.__CLIP__ || '',
      enterFullscreen() {}, exitFullscreen() {},
      setCssFullscreen(on) { window.__CSS_FS__ = on; },
      isFullscreen() { return !!window.__CSS_FS__; },
      platform() { return 'android-webview'; },
    };
  });
  const page = await ctx.newPage();
  const errors = [];
  page.on('pageerror', e => errors.push(e.message));
  page.on('console', m => { if (m.type() === 'error' && !/api\/stream|404/i.test(m.text())) errors.push(m.text()); });

  console.log('=== DuPlayer v3.27 专项回归 ===');
  await page.goto(URL, { waitUntil: 'networkidle', timeout: 30000 });
  await sleep(900);

  // ---------------------------------------------------------- 1 滚动流畅度
  console.log('\n[1] 卡顿根因消除 / 触摸区域');
  const perf = await page.evaluate(() => {
    const before = getComputedStyle(document.body, '::before');
    const h = getComputedStyle(document.documentElement), b = getComputedStyle(document.body);
    const stage = getComputedStyle(document.querySelector('#stage'));
    return {
      beforeDisplay: before.display, beforePosition: before.position,
      htmlTouch: h.touchAction, bodyTouch: b.touchAction,
      overscroll: h.overscrollBehaviorY, scrollBehavior: h.scrollBehavior,
      bodyTransition: b.transitionDuration,
      stageShadow: stage.boxShadow, stageFilter: stage.filter,
      stageTransition: stage.transitionDuration,
    };
  });
  check('全屏 fixed 渐变装饰层已停用（滚动重绘根因）', perf.beforeDisplay === 'none', perf.beforeDisplay);
  check('html/body 明确允许垂直手势滚动', perf.htmlTouch === 'pan-y' && perf.bodyTouch === 'pan-y',
        `${perf.htmlTouch} / ${perf.bodyTouch}`);
  check('overscroll 收敛', perf.overscroll === 'contain', perf.overscroll);
  check('滚动无平滑动画干扰', perf.scrollBehavior === 'auto', perf.scrollBehavior);
  check('body 无颜色过渡重绘', /^(0s|0\.001s|none)/.test(perf.bodyTransition), perf.bodyTransition);
  check('舞台无大模糊阴影', perf.stageShadow === 'none', perf.stageShadow);
  check('舞台无滤镜', perf.stageFilter === 'none', perf.stageFilter);
  check('舞台无过渡重绘', /^(0s|0\.001s|none)/.test(perf.stageTransition), perf.stageTransition);

  const points = await page.evaluate(() => {
    const probe = x => {
      const el = document.elementFromPoint(x, 500);
      if (!el) return 'none';
      const cs = getComputedStyle(el);
      return `${el.tagName.toLowerCase()}${el.className ? '.' + String(el.className).split(' ')[0] : ''}/${cs.pointerEvents}`;
    };
    return { left: probe(8), center: probe(195), right: probe(382) };
  });
  check('左右边缘无透明拦截层',
    !/stage-poster|idle-art|stage-hud|stage-loading/.test(points.left + points.right),
    JSON.stringify(points));

  // 真实触摸滑动：左 / 中 / 右三条竖线各滑一次，验证都能滚动
  const cdp = await ctx.newCDPSession(page);
  async function swipe(x) {
    await page.evaluate(() => window.scrollTo(0, 0));
    await sleep(150);
    await cdp.send('Input.dispatchTouchEvent', { type: 'touchStart', touchPoints: [{ x, y: 700 }] });
    for (let i = 1; i <= 8; i++) {
      await cdp.send('Input.dispatchTouchEvent', {
        type: 'touchMove', touchPoints: [{ x, y: 700 - i * 45 }],
      });
      await sleep(16);
    }
    await cdp.send('Input.dispatchTouchEvent', { type: 'touchEnd', touchPoints: [] });
    await sleep(450);
    return page.evaluate(() => window.scrollY);
  }
  const yl = await swipe(12), yc = await swipe(195), yr = await swipe(378);
  check('左侧边缘可上下滑动', yl > 20, `scrollY=${yl}`);
  check('中间区域可上下滑动', yc > 20, `scrollY=${yc}`);
  check('右侧边缘可上下滑动', yr > 20, `scrollY=${yr}`);
  check('三处滑动幅度一致（无区域被吞）',
    Math.abs(yl - yr) < Math.max(60, yc * 0.5), `${yl}/${yc}/${yr}`);

  // ---------------------------------------------------------- 2 剪贴板
  console.log('\n[2] 剪贴板链接自动识别 / 一键解析');
  await page.evaluate(() => window.scrollTo(0, 0));
  check('初始无提示条', await page.locator('#clipHint').isHidden());
  await page.evaluate(() => { window.__CLIP__ = 'https://v.douyin.com/7FgFabc/'; window.dispatchEvent(new Event('focus')); });
  await page.waitForSelector('#clipHint:not([hidden])', { timeout: 6000 });
  check('自动识别并弹出提示', await page.locator('#clipHint').isVisible());
  const shown = await page.locator('#clipHintUrl').textContent();
  check('提示展示完整链接', shown.includes('v.douyin.com/7FgFabc'), shown);
  await page.click('#clipResolveBtn');
  await sleep(600);
  const input = await page.locator('#urlInput').inputValue();
  check('一键填入输入框', input.includes('7FgFabc'), input);
  check('提示条使用后收起', await page.locator('#clipHint').isHidden());
  await page.waitForSelector('#nowPlaying:not([hidden])', { timeout: 12000 });
  check('自动发起解析并播放', (await page.locator('#npTitle').textContent()).length > 0);

  // 忽略：换一条链接，点关闭后不再反复弹出
  await page.evaluate(() => { window.__CLIP__ = 'https://b23.tv/ignored01'; window.dispatchEvent(new Event('focus')); });
  await page.waitForSelector('#clipHint:not([hidden])', { timeout: 6000 });
  await page.click('#clipCloseBtn');
  await sleep(300);
  check('可忽略提示', await page.locator('#clipHint').isHidden());
  await page.evaluate(() => window.dispatchEvent(new Event('focus')));
  await sleep(500);
  check('忽略后不再骚扰', await page.locator('#clipHint').isHidden());

  // ---------------------------------------------------------- 3 嵌入播放器全屏
  console.log('\n[3] 嵌入播放器放大全屏（抖音小屏兜底）');
  await page.fill('#urlInput', 'https://v.douyin.com/embedtest');
  await page.click('#resolveBtn');
  await page.waitForSelector('#embedFrame:not([hidden])', { timeout: 12000 });
  check('嵌入帧显示', await page.locator('#embedFrame').isVisible());
  check('放大全屏按钮出现', await page.locator('#embedExpandBtn').isVisible());
  const allow = await page.locator('#embedFrame').getAttribute('allowfullscreen');
  check('iframe 声明 allowfullscreen', allow !== null);
  await page.click('#embedExpandBtn');
  await sleep(600);
  const fs = await page.evaluate(() => ({
    native: !!document.fullscreenElement,
    css: document.querySelector('#stage').classList.contains('is-native-fullscreen'),
  }));
  check('点击放大进入全屏', fs.native || fs.css, JSON.stringify(fs));
  const box = await page.locator('#embedFrame').boundingBox();
  check('全屏时嵌入播放器铺满视口', box.width >= 380 && box.height >= 800,
        `${Math.round(box.width)}x${Math.round(box.height)}`);
  await page.evaluate(() => { if (document.fullscreenElement) document.exitFullscreen(); window.DuplayerNativeExit && window.DuplayerNativeExit(); });
  await sleep(400);

  check('无 JS 运行时异常', errors.length === 0, errors.slice(0, 3).join(' ; '));

  console.log('\n=== 汇总: ' + PASS.length + ' PASS / ' + FAIL.length + ' FAIL ===');
  if (FAIL.length) console.log('失败项:\n  - ' + FAIL.join('\n  - '));
  await browser.close();
  process.exit(FAIL.length ? 1 : 0);
})().catch(e => { console.error('FATAL', e); process.exit(2); });
