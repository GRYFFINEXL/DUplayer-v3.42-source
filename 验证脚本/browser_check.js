/* 用无头 Chrome 加载模拟解析服务，抓 console error / pageerror / 请求失败并截图 */
const puppeteer = require('/opt/yb/pptx/node_modules/puppeteer');
(async () => {
  const url = process.argv[2] || 'http://127.0.0.1:42888/';
  const shot = process.argv[3] || '/data/workspace/browser_check.png';
  const browser = await puppeteer.launch({
    executablePath: '/usr/bin/google-chrome-stable',
    headless: 'new',
    args: ['--no-sandbox','--disable-dev-shm-usage','--disable-gpu']
  });
  const page = await browser.newPage();
  await page.setViewport({width: 420, height: 900, deviceScaleFactor: 2, isMobile: true, hasTouch: true});
  const errors = [], failed = [];
  page.on('console', m => { if (m.type() === 'error' || m.type() === 'warning') errors.push(`[${m.type()}] ${m.text()}`); });
  page.on('pageerror', e => errors.push('[pageerror] ' + e.message + '\n' + (e.stack||'').split('\n').slice(0,4).join('\n')));
  page.on('requestfailed', r => failed.push(r.url() + ' :: ' + (r.failure()||{}).errorText));
  const resp = await page.goto(url, {waitUntil: 'networkidle2', timeout: 30000}).catch(e => { errors.push('[goto] '+e.message); return null; });
  await new Promise(r => setTimeout(r, 1200));
  const info = await page.evaluate(() => ({
    title: document.title,
    readyState: document.readyState,
    bodyText: (document.body.innerText||'').slice(0, 400),
    childCount: document.body.children.length,
    heroVisible: !!document.querySelector('.hero') && getComputedStyle(document.querySelector('.hero')).display !== 'none',
    appHeight: document.querySelector('.app') ? document.querySelector('.app').getBoundingClientRect().height : -1,
    bg: getComputedStyle(document.body).backgroundColor,
    htmlScrollH: document.documentElement.scrollHeight,
    hasStatusPill: !!document.getElementById('statusPill'),
    hasResolveForm: !!document.getElementById('resolveForm'),
    hasEngineBar: !!document.getElementById('engineBar'),
    hlsLoaded: typeof window.Hls !== 'undefined',
    nativeBridge: typeof window.DuplayerNative !== 'undefined',
  }));
  console.log('HTTP:', resp && resp.status());
  console.log('PAGE:', JSON.stringify(info, null, 2));
  console.log('ERRORS:', errors.length ? errors.join('\n') : 'none');
  console.log('FAILED:', failed.length ? failed.join('\n') : 'none');
  await page.screenshot({path: shot, fullPage: false});
  await browser.close();
  process.exit(errors.length || failed.length || !info.hasResolveForm ? 1 : 0);
})();
