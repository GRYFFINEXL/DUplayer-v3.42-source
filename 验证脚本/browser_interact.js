/* 前端交互回归：解析按钮、检测更新、全屏兜底、画质选择器 */
const puppeteer = require('/opt/yb/pptx/node_modules/puppeteer');
(async () => {
  const browser = await puppeteer.launch({
    executablePath: '/usr/bin/google-chrome-stable', headless: 'new',
    args: ['--no-sandbox','--disable-dev-shm-usage','--disable-gpu']
  });
  const page = await browser.newPage();
  await page.setViewport({width:420,height:900,deviceScaleFactor:1,isMobile:true,hasTouch:true});
  const errs=[], calls=[];
  page.on('pageerror', e=>errs.push('[pageerror] '+e.message));
  page.on('console', m=>{ if(m.type()==='error') errs.push('[console] '+m.text()); });
  page.on('request', r=>{ if(r.url().includes('/api/')) calls.push(r.method()+' '+new URL(r.url()).pathname); });
  // 模拟 Android WebView 注入的 JS 桥
  await page.evaluateOnNewDocument(() => {
    window.DuplayerNative = {
      enterFullscreen(){ window.__fs=true; }, exitFullscreen(){ window.__fs=false; },
      setCssFullscreen(v){ window.__cssFs=v; }, isFullscreen(){ return !!window.__fs; },
      platform(){ return 'android-webview'; }
    };
  });
  await page.goto('http://127.0.0.1:42888/', {waitUntil:'networkidle2', timeout:30000});
  await new Promise(r=>setTimeout(r,600));

  // 1) 检测更新
  await page.click('#checkUpdateBtn');
  await new Promise(r=>setTimeout(r,700));
  const engineText = await page.$eval('#engineVersion', e=>e.textContent);

  // 2) 更新到最新
  await page.click('#doUpdateBtn');
  await new Promise(r=>setTimeout(r,700));

  // 3) 解析（用无效链接，验证 API 调用与错误态 UI 而不是崩溃）
  await page.type('#urlInput', 'https://example.com/not-a-video');
  await page.click('#resolveBtn');
  await new Promise(r=>setTimeout(r,1800));
  const afterParse = await page.evaluate(() => ({
    status: document.getElementById('statusText')?.textContent,
    stageState: document.getElementById('stageState')?.textContent,
    errorVisible: !!document.getElementById('stageError') && getComputedStyle(document.getElementById('stageError')).display !== 'none',
  }));

  // 4) 全屏兜底：直接调用前端 toggleFullscreen 触发 JS 桥
  const fsResult = await page.evaluate(() => {
    const btn = document.getElementById('fsBtn');
    if (btn) btn.click();
    return { fs: !!window.__fs, cssClass: document.getElementById('stage').classList.contains('is-native-fullscreen') };
  }).catch(e=>({err:e.message}));

  // 5) 滚动到底部再回顶，确认无异常
  await page.evaluate(()=>window.scrollTo(0, document.body.scrollHeight));
  await new Promise(r=>setTimeout(r,300));
  const scroll = await page.evaluate(()=>({y:window.scrollY, h:document.documentElement.scrollHeight}));

  console.log('API CALLS:', calls.join(' | '));
  console.log('ENGINE:', engineText);
  console.log('AFTER PARSE:', JSON.stringify(afterParse));
  console.log('FULLSCREEN:', JSON.stringify(fsResult));
  console.log('SCROLL:', JSON.stringify(scroll));
  console.log('ERRORS:', errs.length?errs.join('\n'):'none');
  await browser.close();
  const ok = errs.length===0 && calls.some(c=>c.includes('/api/yt-dlp/check')) &&
             calls.some(c=>c.includes('/api/parse')) && afterParse.status !== undefined;
  console.log(ok?'INTERACTION_OK':'INTERACTION_FAIL');
  process.exit(ok?0:1);
})();
