/* Duplayer 在线视频解析播放器 — front-end player (lumen core) */
(() => {
  'use strict';

  // ------------------------------------------------------------------ constants
  const SAMPLES = {
    bilibili: 'https://www.bilibili.com/video/BV11sCRzdEA2',
    douyin: 'https://www.douyin.com/video/7604889380867588283',
    kuaishou: 'https://v.kuaishou.com/nU1EsiIy',
    hls: 'https://test-streams.mux.dev/x36xhzz/x36xhzz.m3u8',
    mp4: 'https://interactive-examples.mdn.mozilla.net/media/cc0-videos/flower.mp4',
  };
  const HISTORY_KEY = 'duplayer.history.v2';
  const THEME_KEY = 'duplayer.theme.v1';
  const PARSE_TIMEOUT_MS = 45000;
  const LOAD_TIMEOUT_MS = 18000;
  const STALL_TIMEOUT_MS = 12000;

  const KICKER = {
    idle: '待映',
    parsing: '解析中',
    loading: '接通中',
    ready: '已就绪',
    playing: '放映中',
    paused: '已暂停',
    ended: '已结束',
    embed: '放映中',
    gallery: '图集中',
    error: '无信号',
  };
  const ERROR_TITLES = {
    PARSE_TIMEOUT: '解析超时，已自动停止',
    BAD_INPUT: '这个链接看起来不对',
    UNSUPPORTED_SITE: '这个链接暂时解析不了',
    LOGIN_REQUIRED: '需要登录才能观看',
    VIDEO_UNAVAILABLE: '这个视频看不了',
    GEO_BLOCKED: '这个视频有地区限制',
    DRM_PROTECTED: '视频受 DRM 保护',
    UPSTREAM_TIMEOUT: '视频站点响应超时',
    KUAISHOU_RISK: '快手要求进行人机验证',
    BILI_RISK_CONTROL: '哔哩哔哩暂时限制了访问',
    YOUTUBE_BOT_CHECK: 'YouTube 要求人机验证',
    SITE_BLOCKED: '站点限制了当前网络访问',
    NO_MEDIA: '这个页面没有可直接播放的视频流',
    ENGINE_INIT_FAILED: 'yt-dlp 引擎还没有就绪',
    YTDLP_FAILED: 'yt-dlp 解析失败',
    PROXY_ERROR: '无法连接到代理服务器',
    NETWORK: '连接不上本地解析服务',
  };
  const THEME_COLORS = { paper: '#f2ede2', theatre: '#131410' };

  // -------------------------------------------------------------------- helpers
  const $ = (id) => document.getElementById(id);
  const clamp = (v, lo, hi) => Math.min(hi, Math.max(lo, v));

  function formatTime(sec, fallback = '00:00') {
    if (!Number.isFinite(sec) || sec < 0) return fallback;
    const total = Math.floor(sec);
    const h = Math.floor(total / 3600);
    const m = Math.floor((total % 3600) / 60);
    const s = total % 60;
    if (h > 0) return `${h}:${String(m).padStart(2, '0')}:${String(s).padStart(2, '0')}`;
    return `${String(m).padStart(2, '0')}:${String(s).padStart(2, '0')}`;
  }

  function formatSpeed(bps) {
    if (!Number.isFinite(bps) || bps <= 0) return '0 KB/s';
    if (bps >= 1048576) return `${(bps / 1048576).toFixed(1)} MB/s`;
    const kb = bps / 1024;
    if (kb >= 100) return `${Math.round(kb)} KB/s`;
    if (kb >= 10) return `${kb.toFixed(0)} KB/s`;
    return `${kb.toFixed(1)} KB/s`;
  }

  function formatSize(bytes) {
    if (!Number.isFinite(bytes) || bytes <= 0) return '';
    if (bytes >= 1073741824) return `${(bytes / 1073741824).toFixed(2)} GB`;
    if (bytes >= 1048576) return `${Math.round(bytes / 1048576)} MB`;
    return `${Math.max(1, Math.round(bytes / 1024))} KB`;
  }

  function resolutionLabel(w, h) {
    if (!w || !h) return '自动';
    const r = Math.min(w, h);
    if (r >= 2160) return '4K';
    if (r >= 1440) return '2K';
    if (r >= 1080) return '1080P';
    if (r >= 720) return '720P';
    if (r >= 480) return '480P';
    if (r >= 360) return '360P';
    return `${r}P`;
  }

  function orientationOf(w, h) {
    if (!w || !h) return 'landscape';
    if (h > w * 1.15) return 'portrait';
    if (w > h * 1.15) return 'landscape';
    return 'square';
  }

  function extractLocalUrl(text) {
    if (!text) return '';
    let raw = String(text).trim();
    if (/^(?:b23\.tv|v\.douyin\.com|v\.kuaishou\.com)\//i.test(raw)) raw = `https://${raw}`;
    const match = raw.match(/https?:\/\/[^\s<>"'，。；、）】》]+/i);
    if (!match) return '';
    return match[0].replace(/[.,;:!?)\]}"'，。；：！？）】》]+$/g, '');
  }

  function relTime(ts) {
    const diff = Date.now() - ts;
    if (diff < 60000) return '刚刚';
    if (diff < 3600000) return `${Math.floor(diff / 60000)} 分钟前`;
    if (diff < 86400000) return `${Math.floor(diff / 3600000)} 小时前`;
    if (diff < 7 * 86400000) return `${Math.floor(diff / 86400000)} 天前`;
    const d = new Date(ts);
    return `${d.getMonth() + 1} 月 ${d.getDate()} 日`;
  }

  // ------------------------------------------------------------------- elements
  const els = {
    html: document.documentElement,
    statusPill: $('statusPill'), statusText: $('statusText'), themeToggle: $('themeToggle'),
    resolveForm: $('resolveForm'), resolverBox: $('resolverBox'), urlInput: $('urlInput'),
    pasteBtn: $('pasteBtn'), inputHint: $('inputHint'), resolveBtn: $('resolveBtn'), resolveBtnText: $('resolveBtnText'),
    sampleList: $('sampleList'),
    stage: $('stage'), stageState: $('stageState'), recDot: $('recDot'), stageSource: $('stageSource'), stageQuality: $('stageQuality'),
    idleArt: $('idleArt'), stagePoster: $('stagePoster'), video: $('video'), syncAudio: $('syncAudio'),
    stageGallery: $('stageGallery'), galleryViewport: $('galleryViewport'), galleryImg: $('galleryImg'),
    galleryMotion: $('galleryMotion'), galleryLiveBtn: $('galleryLiveBtn'), galleryLiveText: $('galleryLiveText'),
    galleryPrevBtn: $('galleryPrevBtn'), galleryNextBtn: $('galleryNextBtn'), galleryCounter: $('galleryCounter'),
    galleryBgmBtn: $('galleryBgmBtn'), galleryFsBtn: $('galleryFsBtn'), galleryThumbs: $('galleryThumbs'),
    galleryBgm: $('galleryBgm'), embedFrame: $('embedFrame'),
    embedExpandBtn: $('embedExpandBtn'),
    clipHint: $('clipHint'), clipHintUrl: $('clipHintUrl'),
    clipResolveBtn: $('clipResolveBtn'), clipCloseBtn: $('clipCloseBtn'),
    stageHud: $('stageHud'), hudQuality: $('hudQuality'), hudSpeed: $('hudSpeed'), hudSpeedText: $('hudSpeedText'),
    centerPlay: $('centerPlay'), centerPlayBtn: $('centerPlayBtn'), centerLabel: $('centerLabel'),
    stageLoading: $('stageLoading'), loadingTitle: $('loadingTitle'), loadingSub: $('loadingSub'), cancelParseBtn: $('cancelParseBtn'),
    stageError: $('stageError'), errorCode: $('errorCode'), errorTitle: $('errorTitle'), errorText: $('errorText'),
    errorHint: $('errorHint'), errorRetry: $('errorRetry'), errorReparse: $('errorReparse'), errorClose: $('errorClose'),
    stageControls: $('stageControls'), seek: $('seek'), seekBuffer: $('seekBuffer'), seekFill: $('seekFill'),
    seekThumb: $('seekThumb'), seekTip: $('seekTip'), playBtn: $('playBtn'), muteBtn: $('muteBtn'),
    curTime: $('curTime'), durTime: $('durTime'), bufferRead: $('bufferRead'), fsBtn: $('fsBtn'), fsLabel: $('fsLabel'),
    embedNote: $('embedNote'), footNote: $('footNote'), footStats: $('footStats'),
    nowPlaying: $('nowPlaying'), npSource: $('npSource'), npTitle: $('npTitle'), npByline: $('npByline'),
    qualityPicker: $('qualityPicker'), partsRow: $('partsRow'), partsList: $('partsList'),
    historySection: $('historySection'), historyList: $('historyList'), clearHistory: $('clearHistory'),
    engineVersion: $('engineVersion'), engineSites: $('engineSites'),
    checkUpdateBtn: $('checkUpdateBtn'), doUpdateBtn: $('doUpdateBtn'), githubBtn: $('githubBtn'),
    proxyBadge: $('proxyBadge'), proxyToggleBtn: $('proxyToggleBtn'), proxyPanel: $('proxyPanel'),
    proxyMode: $('proxyMode'), proxyCustomRow: $('proxyCustomRow'), proxyUrlInput: $('proxyUrlInput'),
    proxyIpv4Check: $('proxyIpv4Check'), autoUpdateCheck: $('autoUpdateCheck'),
    proxyMeta: $('proxyMeta'), proxyTestBtn: $('proxyTestBtn'), proxySaveBtn: $('proxySaveBtn'),
    proxyTestReport: $('proxyTestReport'), biliLoginBtn: $('biliLoginBtn'), biliLoginBtn2: $('biliLoginBtn2'),
    biliLogoutBtn: $('biliLogoutBtn'), biliStatus: $('biliStatus'),
    cookieSiteSelect: $('cookieSiteSelect'), cookieValueInput: $('cookieValueInput'),
    cookieSaveBtn: $('cookieSaveBtn'), cookieClearBtn: $('cookieClearBtn'), cookieVaultMeta: $('cookieVaultMeta'),
    toast: $('toast'),
  };

  // ---------------------------------------------------------------------- state
  const state = {
    mode: 'idle',
    session: null,
    variant: null,
    engine: null,
    streamToken: 0,
    parseController: null,
    parseSeq: 0,
    parseTimer: null,
    parseElapsedTimer: null,
    parseStartedAt: 0,
    statsTimer: null,
    statsInFlight: false,
    speedSmooth: 0,
    bytesTotal: 0,
    bufferAhead: 0,
    raf: 0,
    loadTimeout: null,
    waitingTimer: null,
    stallTimer: null,
    seekLoadingTimer: null,
    controlsTimer: null,
    scrubbing: false,
    scrubRatio: 0,
    pendingTime: null,
    pendingAutoplay: false,
    resumeTime: 0,
    errorKind: null,
    suppressEvents: false,
    hlsRecovered: 0,
    mediaRecovered: 0,
    currentUrl: '',
    currentPart: null,
    toastTimer: null,
    healthTimer: null,
    hasSyncAudio: false,
    nativePlayer: false,
    nativePoll: null,
    nativeDuration: 0,
    nativePosition: 0,
    nativeBuffered: 0,
    nativePlaying: false,
    nativeEnded: false,
    nativeMuted: false,
    nativeStallTicks: 0,
    nativeLastPos: 0,
    failover: null,
    galleryItems: [],
    galleryIndex: 0,
    galleryLivePlaying: false,
    galleryBgmPlaying: false,
  };

  // ------------------------------------------------------------ yt-dlp 更新
  // v3.29：调用本地真实引擎状态；更新接口会从 GitHub 下载并原子替换 yt-dlp 发行包。
  function renderEngine(data) {
    if (!data) return;
    const ver = data.installed || data.yt_dlp || '3.29';
    const ready = data.engine_ready !== false;
    if (els.engineVersion) {
      els.engineVersion.textContent = ready
        ? `真实 yt-dlp ${ver}`
        : `yt-dlp ${ver} · 初始化中`;
    }
    if (els.engineSites) {
      const n = Number(data.sites || 0);
      const extra = data.has_update ? ' · 有新版本' : '';
      els.engineSites.textContent = n > 0 ? `${n} 站点${extra}` : (ready ? '引擎就绪' : '准备中');
    }
  }
  async function engineStatus() {
    try {
      const res = await fetch('/api/yt-dlp/status', { cache: 'no-store' });
      if (res.ok) renderEngine(await res.json());
    } catch (_) { /* 服务未就绪时保持占位文案 */ }
  }
  async function checkUpdate() {
    const btn = els.checkUpdateBtn;
    if (btn) btn.disabled = true;
    toast('正在向 GitHub 检测 yt-dlp 最新版本…');
    try {
      const res = await fetch('/api/yt-dlp/check', { cache: 'no-store' });
      const d = await res.json();
      renderEngine(d);
      if (d.ok === false) toast(d.message || '暂时连不上 GitHub，已沿用当前真实引擎', 4200);
      else if (d.has_update) toast(`发现 yt-dlp ${d.latest}，点「更新到最新」下载并替换引擎`, 4600);
      else toast(`已是最新 yt-dlp ${d.latest || d.installed}（GitHub 同步）`, 3400);
    } catch (_) {
      toast('检测失败，请检查网络后重试', 3000);
    } finally { if (btn) btn.disabled = false; }
  }
  async function doUpdate() {
    const btn = els.doUpdateBtn;
    if (btn) btn.disabled = true;
    toast('正在从 GitHub 下载、校验并替换 yt-dlp 真实引擎…', 18000);
    try {
      const res = await fetch('/api/yt-dlp/update', { cache: 'no-store' });
      const d = await res.json();
      renderEngine(d);
      const status = await fetch('/api/yt-dlp/status', { cache: 'no-store' }).then((r) => r.ok ? r.json() : null).catch(() => null);
      if (status) renderEngine(status);
      if (d.ok) checkHealth(false);
      toast(d.message || (d.ok ? 'yt-dlp 更新完成，新引擎已生效' : '更新未完成，请重试'), d.ok ? 5600 : 4800);
    } catch (_) {
      toast('更新失败，请检查网络后重试', 3200);
    } finally { if (btn) btn.disabled = false; }
  }


  // ------------------------------------------------------------ v3.30 代理与自动更新配置
  function renderProxy(d) {
    if (!d) return;
    if (els.proxyMode && d.mode) els.proxyMode.value = d.mode;
    if (els.proxyUrlInput && typeof d.custom_url === 'string') els.proxyUrlInput.value = d.custom_url;
    if (els.proxyIpv4Check && typeof d.force_ipv4 === 'boolean') els.proxyIpv4Check.checked = d.force_ipv4;
    if (els.autoUpdateCheck && typeof d.auto_update === 'boolean') els.autoUpdateCheck.checked = d.auto_update;
    if (els.proxyCustomRow) {
      els.proxyCustomRow.style.display = (d.mode === 'direct') ? 'none' : '';
    }
    const eff = d.effective_proxy || '';
    const vpn = !!(d.vpn_active || d.path_mode === 'TUN');
    if (els.proxyBadge) {
      if (d.mode === 'direct') {
        els.proxyBadge.textContent = '代理：直连';
        els.proxyBadge.classList.remove('active');
      } else if (eff) {
        els.proxyBadge.textContent = `代理：${eff.replace(/^https?:\/\//, '')}`;
        els.proxyBadge.classList.add('active');
      } else if (vpn) {
        els.proxyBadge.textContent = '代理：系统 VPN（TUN）';
        els.proxyBadge.classList.add('active');
      } else {
        els.proxyBadge.textContent = '代理：自动检测';
        els.proxyBadge.classList.remove('active');
      }
    }
    if (els.proxyMeta) {
      const sys = d.system_proxy
        ? `系统代理 ${d.system_proxy}`
        : (vpn ? '已识别系统 VPN / TUN 默认路由（解析自动走 VPN）' : '未检测到系统 HTTP 代理或 VPN 代理');
      const sel = d.selected_path ? ` · 本次路径 ${d.selected_path}` : '';
      els.proxyMeta.textContent = (eff ? `当前生效：${eff} · ${sys}` : sys) + sel;
    }
    renderBiliStatus(d.bilibili);
    renderCookieStatus(d.cookies_sites || [], d.cookies_disclosure);
  }

  function renderCookieStatus(sites, disclosure) {
    if (!els.cookieVaultMeta) return;
    const list = Array.isArray(sites) ? sites.filter(Boolean) : [];
    const prefix = list.length ? `已配置本机加密 Cookies：${list.join(' / ')}` : '尚未配置站点 Cookies';
    els.cookieVaultMeta.textContent = disclosure ? `${prefix} · ${disclosure}` : prefix;
  }

  async function saveSiteCookies() {
    const site = els.cookieSiteSelect ? els.cookieSiteSelect.value : 'youtube.com';
    const cookies = els.cookieValueInput ? els.cookieValueInput.value.trim() : '';
    if (!cookies) {
      toast('请先粘贴该站点的 Cookie 头，或点「清除」移除已保存凭证', 3200);
      return;
    }
    if (els.cookieSaveBtn) els.cookieSaveBtn.disabled = true;
    try {
      const res = await fetch('/api/cookies', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ site, cookies }),
      });
      const d = await res.json();
      if (!res.ok || d.ok === false) {
        toast((d.error && d.error.message) || '保存站点 Cookies 失败', 3600);
      } else {
        if (els.cookieValueInput) els.cookieValueInput.value = '';
        renderCookieStatus(d.sites || [], d.disclosure);
        toast(d.message || `已加密保存 ${site} 的 Cookies`, 3200);
      }
    } catch (_) {
      toast('保存站点 Cookies 失败，请稍后重试', 3000);
    } finally { if (els.cookieSaveBtn) els.cookieSaveBtn.disabled = false; }
  }

  async function clearSiteCookies() {
    const site = els.cookieSiteSelect ? els.cookieSiteSelect.value : '';
    if (els.cookieClearBtn) els.cookieClearBtn.disabled = true;
    try {
      const url = site ? `/api/cookies?site=${encodeURIComponent(site)}` : '/api/cookies';
      const res = await fetch(url, { method: 'DELETE', cache: 'no-store' });
      const d = await res.json();
      if (els.cookieValueInput) els.cookieValueInput.value = '';
      renderCookieStatus(d.sites || [], d.disclosure);
      toast(d.message || '已清除站点 Cookies', 3000);
    } catch (_) {
      toast('清除失败，请稍后重试', 2800);
    } finally { if (els.cookieClearBtn) els.cookieClearBtn.disabled = false; }
  }

  // v3.35：B 站登录态（本机 Keystore 加密保存，登录一次后续解析自动复用）
  function renderBiliStatus(b) {
    if (!els.biliStatus) return;
    if (!b) return;
    if (b.logged_in) {
      els.biliStatus.textContent = `已登录${b.uid ? ` · UID ${b.uid}` : ''} · 解析时自动复用（可获取网页版 1080P）`;
      if (els.biliLogoutBtn) els.biliLogoutBtn.hidden = false;
      if (els.biliLoginBtn) els.biliLoginBtn.textContent = 'B 站已登录';
    } else {
      els.biliStatus.textContent = '未登录 · 登录后可解析网页版 1080P';
      if (els.biliLogoutBtn) els.biliLogoutBtn.hidden = true;
      if (els.biliLoginBtn) els.biliLoginBtn.textContent = 'B 站登录';
    }
  }
  async function loadBiliStatus() {
    try {
      const res = await fetch('/api/bilibili/status', { cache: 'no-store' });
      if (res.ok) renderBiliStatus(await res.json());
    } catch (_) { /* ignore */ }
  }
  function openBiliLogin() {
    const b = nativeBridge();
    if (b && typeof b.openBilibiliLogin === 'function') {
      try { b.openBilibiliLogin(); return; } catch (_) { /* fall through */ }
    }
    toast('当前环境无法打开 B 站登录页，请在 App 内使用', 3200);
  }
  async function logoutBili() {
    if (els.biliLogoutBtn) els.biliLogoutBtn.disabled = true;
    try {
      const res = await fetch('/api/bilibili/cookies', { method: 'DELETE', cache: 'no-store' });
      const d = await res.json();
      renderBiliStatus(d);
      toast(d.message || (d.ok === false ? '退出登录失败' : '已退出哔哩哔哩登录并清除本机会话'), 3200);
    } catch (_) {
      toast('退出登录失败，请稍后重试', 2800);
    } finally { if (els.biliLogoutBtn) els.biliLogoutBtn.disabled = false; }
  }
  // 原生登录页检测到完整登录态并加密保存后调用
  window.__biliLoginDone = () => {
    loadBiliStatus();
    toast('哔哩哔哩登录已保存，下次解析自动复用', 3600);
  };
  async function loadProxyConfig() {
    try {
      const res = await fetch('/api/proxy', { cache: 'no-store' });
      if (res.ok) renderProxy(await res.json());
    } catch (_) { /* ignore */ }
  }
  async function saveProxyConfig() {
    const btn = els.proxySaveBtn;
    if (btn) btn.disabled = true;
    try {
      const payload = {
        mode: els.proxyMode ? els.proxyMode.value : 'auto',
        custom_url: els.proxyUrlInput ? els.proxyUrlInput.value.trim() : '',
        force_ipv4: els.proxyIpv4Check ? !!els.proxyIpv4Check.checked : false,
        auto_update: els.autoUpdateCheck ? !!els.autoUpdateCheck.checked : true,
      };
      const res = await fetch('/api/proxy', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify(payload),
      });
      const d = await res.json();
      if (!res.ok || d.ok === false) {
        toast((d.error && d.error.message) || '代理配置无效，请检查地址格式', 4200);
      } else {
        renderProxy(d);
        toast(d.message || '代理配置已保存并立即生效', 3200);
      }
    } catch (_) {
      toast('保存失败，请重试', 3000);
    } finally { if (btn) btn.disabled = false; }
  }
  async function testProxyConfig() {
    const btn = els.proxyTestBtn;
    if (btn) btn.disabled = true;
    toast('正在用与正式解析相同的 yt-dlp 自检代理路径…', 10000);
    try {
      const res = await fetch('/api/proxy/test', { method: 'POST', cache: 'no-store' });
      const d = await res.json();
      if (els.proxyTestReport) {
        const lines = [];
        lines.push(d.message || (d.ok ? '自检通过' : '自检未通过'));
        lines.push(d.ok ? `生效路径：${d.effective_proxy || '直连/TUN'}（${d.path_mode || '-'}）` : '生效路径：未确定');
        if (d.yt_dlp_version) lines.push(`yt-dlp：${d.yt_dlp_version}`);
        (d.stages || []).forEach((s) => {
          lines.push(`${s.ok ? '✓' : '✗'} [${s.name}] ${s.resolver || ''} ${s.ms != null ? `${s.ms}ms` : ''} ${s.detail || ''}`.trim());
        });
        els.proxyTestReport.textContent = lines.join('\n');
        els.proxyTestReport.hidden = false;
      }
      toast(d.message || (d.ok ? '代理连通正常' : '代理测试未通过'), 5200);
      if (d.ok) loadProxyConfig();
    } catch (_) {
      toast('连通性测试失败，请确认代理已启动', 3600);
    } finally { if (btn) btn.disabled = false; }
  }

  // ---------------------------------------------------------------------- toast
  function toast(message, duration = 2400) {
    if (!els.toast) return;
    els.toast.textContent = message;
    els.toast.classList.add('show');
    clearTimeout(state.toastTimer);
    state.toastTimer = setTimeout(() => els.toast.classList.remove('show'), duration);
  }

  // ---------------------------------------------------------------------- theme
  function applyTheme(theme) {
    const next = theme === 'theatre' ? 'theatre' : 'paper';
    els.html.dataset.theme = next;
    const meta = document.querySelector('meta[name="theme-color"]');
    if (meta) meta.setAttribute('content', THEME_COLORS[next]);
    try { localStorage.setItem(THEME_KEY, next); } catch (_) { /* private mode */ }
  }

  function initTheme() {
    let saved = 'paper';
    try { saved = localStorage.getItem(THEME_KEY) || 'paper'; } catch (_) { /* ignore */ }
    applyTheme(saved);
    els.themeToggle.addEventListener('click', () => {
      applyTheme(els.html.dataset.theme === 'theatre' ? 'paper' : 'theatre');
    });
  }

  // --------------------------------------------------------------------- health
  function setStatus(kind, text) {
    els.statusPill.dataset.state = kind;
    els.statusText.textContent = text;
  }

  async function checkHealth(showToast = false) {
    setStatus('checking', '检测中');
    const ctrl = new AbortController();
    const timer = setTimeout(() => ctrl.abort(), 5000);
    try {
      const res = await fetch('/api/health', { cache: 'no-store', signal: ctrl.signal });
      clearTimeout(timer);
      if (!res.ok) throw new Error('health');
      const data = await res.json();
      if (!data || !data.ok) throw new Error('health');
      setStatus('online', '服务在线');
      if (showToast) toast(`服务在线 · yt-dlp ${data.yt_dlp || ''}`.trim());
    } catch (_) {
      clearTimeout(timer);
      setStatus('offline', navigator.onLine === false ? '手机离线' : '服务离线');
      if (showToast) toast('连不上本地解析服务，请重新打开 Duplayer 在线视频解析播放器');
    }
  }

  // ----------------------------------------------------------------- stage state
  function setStageState(mode) {
    state.mode = mode;
    els.stage.dataset.state = mode;
    els.stageState.textContent = KICKER[mode] || '待映';
    els.recDot.classList.toggle('is-live', mode === 'playing' || mode === 'embed');
    // v3.27：嵌入播放器常驻「放大全屏」按钮，解决抖音小屏无法放大
    if (els.embedExpandBtn) els.embedExpandBtn.hidden = mode !== 'embed';
  }

  function applyOrientation(orient) {
    const next = ['landscape', 'portrait', 'square'].includes(orient) ? orient : 'landscape';
    if (els.stage.dataset.orientation !== next) els.stage.dataset.orientation = next;
    if (state.session) state.session.orientation = next;
    // 竖屏/方形/横屏切换会改变舞台尺寸，原生视频层随之重新对齐
    if (state.nativePlayer) scheduleNativeBounds(true);
  }

  function setPoster(url) {
    if (url) {
      els.stagePoster.style.backgroundImage = `url("${url}")`;
      els.stage.classList.add('has-poster');
    } else {
      els.stagePoster.style.backgroundImage = '';
      els.stage.classList.remove('has-poster');
    }
  }

  function showLoading(title, sub, cancellable = false) {
    els.loadingTitle.textContent = title;
    els.loadingSub.textContent = sub || '';
    els.cancelParseBtn.hidden = !cancellable;
    els.stageLoading.hidden = false;
  }

  function hideLoading() {
    els.stageLoading.hidden = true;
  }

  function showCenter(label) {
    if (!state.variant || !state.session || state.session.kind === 'embed') return;
    els.centerLabel.textContent = label || '点击播放';
    els.centerPlay.hidden = false;
  }

  function hideCenter() {
    els.centerPlay.hidden = true;
  }

  function showErrorOverlay(info) {
    els.errorCode.textContent = info.code || 'NO SIGNAL';
    els.errorTitle.textContent = info.title || '没有接通信号';
    els.errorText.textContent = info.text || '';
    els.errorHint.textContent = info.hint || '';
    const showRetry = info.retry !== false;
    els.errorRetry.hidden = !showRetry;
    els.errorRetry.textContent = info.retryLabel || '重试';
    els.errorRetry.className = 'btn-solid-light';
    els.errorReparse.hidden = info.reparse === false;
    els.errorReparse.className = showRetry ? 'btn-ghost-light' : 'btn-solid-light';
    els.errorClose.hidden = info.close === false;
    els.stageError.hidden = false;
  }

  function hideError() {
    els.stageError.hidden = true;
  }

  // -------------------------------------------------------------- loading timers
  function clearParseTimers() {
    clearTimeout(state.parseTimer);
    clearInterval(state.parseElapsedTimer);
    state.parseTimer = null;
    state.parseElapsedTimer = null;
  }

  function startParseLoading(url) {
    state.parseStartedAt = performance.now();
    showLoading('正在解析链接', '已用时 0.0 秒 · 超过 45 秒会自动停止', true);
    const tick = () => {
      const elapsed = (performance.now() - state.parseStartedAt) / 1000;
      if (elapsed > 8) els.loadingTitle.textContent = '站点响应较慢，仍在尝试';
      els.loadingSub.textContent = `已用时 ${elapsed.toFixed(1)} 秒 · 超过 45 秒会自动停止，可随时取消`;
    };
    tick();
    state.parseElapsedTimer = setInterval(tick, 100);
  }

  function setResolving(loading) {
    els.resolveBtn.classList.toggle('is-loading', loading);
    els.resolveBtn.disabled = loading;
    els.resolveBtnText.textContent = loading ? '解析中…' : '解析并播放';
  }

  // ------------------------------------------------------------------- history
  function loadHistory() {
    try {
      const raw = JSON.parse(localStorage.getItem(HISTORY_KEY) || '[]');
      if (!Array.isArray(raw)) return [];
      return raw.filter((item) => item && typeof item.url === 'string').slice(0, 6);
    } catch (_) {
      return [];
    }
  }

  function saveHistory(list) {
    try { localStorage.setItem(HISTORY_KEY, JSON.stringify(list.slice(0, 6))); } catch (_) { /* ignore */ }
  }

  function renderHistory() {
    const list = loadHistory();
    if (!list.length) {
      els.historySection.hidden = true;
      els.historyList.replaceChildren();
      return;
    }
    els.historySection.hidden = false;
    const frag = document.createDocumentFragment();
    list.forEach((item, index) => {
      const li = document.createElement('li');
      const btn = document.createElement('button');
      btn.type = 'button';
      btn.className = 'history-item';
      const num = document.createElement('span');
      num.className = 'hi-num';
      num.textContent = String(index + 1).padStart(2, '0');
      const body = document.createElement('span');
      body.className = 'hi-body';
      const title = document.createElement('span');
      title.className = 'hi-title';
      title.textContent = item.title || '在线视频';
      const meta = document.createElement('span');
      meta.className = 'hi-meta';
      const bits = [item.source || '视频'];
      if (item.part) bits.push(`P${item.part}`);
      bits.push(relTime(item.at || Date.now()));
      meta.textContent = bits.join(' · ');
      body.append(title, meta);
      const go = document.createElement('span');
      go.className = 'hi-go';
      go.setAttribute('aria-hidden', 'true');
      go.innerHTML = '<svg viewBox="0 0 24 24"><path d="M5 12h13M13 6l6 6-6 6"/></svg>';
      btn.append(num, body, go);
      btn.addEventListener('click', () => {
        els.urlInput.value = item.url;
        clearInputError();
        startParse(item.url, { part: item.part || null });
      });
      li.append(btn);
      frag.append(li);
    });
    els.historyList.replaceChildren(frag);
  }

  function addHistory(entry) {
    const list = loadHistory().filter((x) => !(x.url === entry.url && (x.part || null) === (entry.part || null)));
    list.unshift(entry);
    saveHistory(list);
    renderHistory();
  }

  // -------------------------------------------------------------------- teardown
  function clearPlaybackTimers() {
    clearTimeout(state.loadTimeout);
    clearTimeout(state.waitingTimer);
    clearTimeout(state.stallTimer);
    clearTimeout(state.seekLoadingTimer);
    clearTimeout(state.controlsTimer);
    cancelAnimationFrame(state.raf);
    state.loadTimeout = null;
    state.waitingTimer = null;
    state.stallTimer = null;
    state.seekLoadingTimer = null;
    state.controlsTimer = null;
    state.raf = 0;
  }

  function stopStatsPolling() {
    clearInterval(state.statsTimer);
    state.statsTimer = null;
    state.statsInFlight = false;
  }

  function destroyEngine() {
    state.streamToken += 1;
    clearPlaybackTimers();
    stopStatsPolling();
    if (state.engine) {
      try { state.engine.destroy(); } catch (_) { /* ignore */ }
      state.engine = null;
    }
    const v = els.video;
    state.suppressEvents = true;
    try {
      v.pause();
      v.removeAttribute('src');
      v.load();
    } catch (_) { /* ignore */ }
    stopSyncAudio();
    stopNativePlayer();
    state.suppressEvents = false;
    els.stage.dataset.playing = 'false';
    els.playBtn.setAttribute('aria-label', '播放');
  }

  function stopSyncAudio() {
    state.hasSyncAudio = false;
    const a = els.syncAudio;
    if (!a) return;
    try {
      a.pause();
      a.removeAttribute('src');
      a.load();
    } catch (_) { /* ignore */ }
  }

  function setupSyncAudio(audioUrl) {
    stopSyncAudio();
    const a = els.syncAudio;
    if (!a || !audioUrl) return;
    state.hasSyncAudio = true;
    a.muted = !!els.video.muted;
    a.volume = els.video.volume;
    a.playbackRate = els.video.playbackRate || 1;
    a.src = audioUrl;
    a.load();
  }

  function syncAudioTime(force = false) {
    if (!state.hasSyncAudio || !els.syncAudio) return;
    const v = els.video;
    const a = els.syncAudio;
    if (!Number.isFinite(v.currentTime)) return;
    const drift = Math.abs((a.currentTime || 0) - v.currentTime);
    if (force || drift > 0.25) {
      try { a.currentTime = v.currentTime; } catch (_) { /* ignore */ }
    }
    a.muted = !!v.muted;
    a.volume = v.volume;
    if (a.playbackRate !== v.playbackRate) {
      try { a.playbackRate = v.playbackRate; } catch (_) { /* ignore */ }
    }
  }

  // ------------------------------------------------------- v3.35 原生播放 / 故障切换
  function nativeApi() {
    try {
      return (window.LumenMedia3 && typeof window.LumenMedia3.available === 'function' && window.LumenMedia3.available())
        ? window.LumenMedia3 : null;
    } catch (_) { return null; }
  }

  function absLocalUrl(u) {
    if (!u) return '';
    if (/^https?:\/\//i.test(u)) return u;
    try { return new URL(u, location.origin).href; } catch (_) { return u; }
  }

  function currentPlaybackTime() {
    if (state.nativePlayer) return state.nativePosition || 0;
    const v = els.video;
    return Number.isFinite(v.currentTime) ? v.currentTime : 0;
  }

  function isCurrentPlaying() {
    if (state.nativePlayer) return !!state.nativePlaying && !state.nativeEnded;
    const v = els.video;
    return !v.paused && !v.ended;
  }

  // ------------------------------------------------------- v3.36 原生层几何对齐
  let nativeBoundsLast = '';
  let nativeBoundsRaf = 0;

  function markNativeStage(on) {
    try { els.stage.classList.toggle('is-native-video', !!on); } catch (_) { /* ignore */ }
  }

  function sendNativeBounds(l, t, r, b) {
    const api = nativeApi();
    if (!api) return;
    const key = `${l},${t},${r},${b}`;
    if (key === nativeBoundsLast) return;
    nativeBoundsLast = key;
    try { api.setBounds(l, t, r, b); } catch (_) { /* ignore */ }
  }

  /**
   * 把原生 PlayerView 对齐到舞台矩形（物理像素）。
   * v3.37：舞台矩形先裁剪到 WebView 当前可视视口（页面滚动后 rect.top 可为负，
   * 不裁剪会把原生层画到标题栏/状态栏上），全屏时直接铺满整个视口；
   * 比例由 Media3 RESIZE_MODE_FIT 保持原始宽高比（letterbox）。
   */
  function nativeBoundsNow(show) {
    const api = nativeApi();
    if (!api || !state.nativePlayer) return;
    try {
      if (!show) { sendNativeBounds(0, 0, 0, 0); return; }
      const dpr = window.devicePixelRatio || 1;
      const vw = window.innerWidth || document.documentElement.clientWidth || 0;
      const vh = window.innerHeight || document.documentElement.clientHeight || 0;
      const full = els.stage.classList.contains('is-native-fullscreen') ||
        !!document.fullscreenElement || !!document.webkitFullscreenElement;
      const rect = els.stage.getBoundingClientRect();
      let left, top, right, bottom;
      if (full) {
        left = 0; top = 0; right = vw; bottom = vh;
      } else {
        left = Math.max(0, rect.left);
        top = Math.max(0, rect.top);
        right = Math.min(vw, rect.right);
        bottom = Math.min(vh, rect.bottom);
      }
      const l = Math.round(left * dpr), t = Math.round(top * dpr);
      const r = Math.round(right * dpr), b = Math.round(bottom * dpr);
      if (r - l < 8 || b - t < 8) { sendNativeBounds(0, 0, 0, 0); return; }
      sendNativeBounds(l, t, r, b);
    } catch (_) { /* ignore */ }
  }

  function requestNativeBounds() {
    if (!state.nativePlayer || nativeBoundsRaf) return;
    nativeBoundsRaf = requestAnimationFrame(() => {
      nativeBoundsRaf = 0;
      nativeBoundsNow(true);
    });
  }

  /** 全屏/方向/窗口尺寸变化后连续多帧重算，覆盖 WebView 布局与系统栏动画的延迟。 */
  function scheduleNativeBounds(show) {
    if (!state.nativePlayer) return;
    [0, 60, 180, 420, 760].forEach((ms) => {
      setTimeout(() => { if (state.nativePlayer) nativeBoundsNow(show); }, ms);
    });
  }

  function stopNativePlayer() {
    if (state.nativePoll) { clearInterval(state.nativePoll); state.nativePoll = null; }
    if (state.nativePlayer) {
      const api = nativeApi();
      if (api) { try { api.release(); } catch (_) {} }
    }
    markNativeStage(false);
    nativeBoundsLast = '';
    state.nativePlayer = false;
    state.nativeDuration = 0;
    state.nativePosition = 0;
    state.nativeBuffered = 0;
    state.nativePlaying = false;
    state.nativeEnded = false;
    state.nativeStallTicks = 0;
    state.nativeLastPos = 0;
  }

  /** 读取原生播放状态：优先一次 snapshot()，失败时退回逐项读取并全部 try/catch。 */
  function readNativeSnapshot(api) {
    try {
      if (typeof api.snapshot === 'function') {
        const raw = api.snapshot();
        if (raw) {
          const s = JSON.parse(raw);
          return {
            error: String(s.error || ''),
            resolution: String(s.resolution || ''),
            position: Number(s.position) || 0,
            duration: Number(s.duration) || 0,
            buffered: Number(s.buffered) || 0,
            playing: !!s.isPlaying,
            buffering: !!s.buffering,
            ended: !!s.ended,
            ready: !!s.ready,
            has: !!s.has,
          };
        }
      }
    } catch (_) { /* 退回逐项读取 */ }
    const num = (fn) => { try { return Number(fn()) || 0; } catch (_) { return 0; } };
    const str = (fn) => { try { return String(fn() || ''); } catch (_) { return ''; } };
    const yes = (fn) => { try { return !!fn(); } catch (_) { return false; } };
    return {
      error: str(() => api.error()),
      resolution: str(() => api.resolution()),
      position: num(() => api.position()),
      duration: num(() => api.duration()),
      buffered: num(() => api.buffered()),
      playing: yes(() => api.isPlaying()),
      buffering: false,
      ended: yes(() => api.ended()),
      ready: yes(() => api.ready()),
      has: true,
    };
  }

  function startNativePolling(variant) {
    if (state.nativePoll) clearInterval(state.nativePoll);
    let ticks = 0;
    let shownFrame = false;
    let lastRes = '';
    state.nativePoll = setInterval(() => {
      if (!state.nativePlayer || state.variant !== variant) {
        clearInterval(state.nativePoll); state.nativePoll = null; return;
      }
      const api = nativeApi();
      if (!api) {
        clearInterval(state.nativePoll); state.nativePoll = null;
        markNativeStage(false);
        state.nativePlayer = false;
        return;
      }
      ticks += 1;
      const snap = readNativeSnapshot(api);
      if (snap.error) {
        clearInterval(state.nativePoll); state.nativePoll = null;
        const err = snap.error;
        const code = /DECODER|DECODE|PARSER|CONTAINER|UNSUPPORTED|MALFORMED|ERROR_CODE_DECOD/i.test(err)
          ? 'FORMAT_ERROR' : (/TIMEOUT|Connect|IOException|Source|HTTP|404|403/i.test(err) ? 'NETWORK_ERROR' : 'STREAM_ERROR');
        try { api.release(); } catch (_) {}
        markNativeStage(false);
        nativeBoundsLast = '';
        state.nativePlayer = false;
        hideLoading();
        handlePlaybackFailure(code, variant.url, err);
        return;
      }
      const ready = snap.ready;
      const res = snap.resolution;
      const playing = snap.playing;
      const ended = snap.ended;
      const posMs = snap.position;
      const durMs = snap.duration;
      const bufMs = snap.buffered;
      state.nativePosition = posMs > 0 ? posMs / 1000 : 0;
      state.nativeDuration = durMs > 0 ? durMs / 1000 : 0;
      state.nativeBuffered = bufMs > 0 ? bufMs / 1000 : 0;
      state.nativePlaying = playing;
      state.nativeEnded = ended;

      if (ready || res) {
        clearTimeout(state.loadTimeout); state.loadTimeout = null;
        if (state.mode === 'loading') { hideLoading(); setStageState('ready'); revealControls(true); }
      }
      if (playing && !ended) {
        hideLoading(); hideCenter();
        clearWaiting();
        els.stage.dataset.playing = 'true';
        els.playBtn.setAttribute('aria-label', '暂停');
        if (state.mode !== 'playing') { setStageState('playing'); startStatsPolling(); }
        if (Math.abs(state.nativePosition - state.nativeLastPos) < 0.02) state.nativeStallTicks += 1;
        else { state.nativeStallTicks = 0; state.nativeLastPos = state.nativePosition; }
        if (state.nativeStallTicks > 75) { // 约 30 秒无进展视为卡死，自动切换
          clearInterval(state.nativePoll); state.nativePoll = null;
          try { api.release(); } catch (_) {}
          markNativeStage(false);
          nativeBoundsLast = '';
          state.nativePlayer = false;
          handlePlaybackFailure('STALLED', variant.url, 'native player stalled');
          return;
        }
      } else {
        state.nativeStallTicks = 0;
        // 原生控制器暂停时同步页面状态（不误伤 loading/ready）
        if (state.mode === 'playing' && !ended) {
          stopStatsPolling();
          els.stage.dataset.playing = 'false';
          els.playBtn.setAttribute('aria-label', '播放');
          setStageState('paused');
        }
      }
      if (ended && state.mode !== 'ended') {
        clearInterval(state.nativePoll); state.nativePoll = null;
        stopStatsPolling();
        state.speedSmooth = 0;
        updateSpeed(0, false);
        els.stage.dataset.playing = 'false';
        els.playBtn.setAttribute('aria-label', '播放');
        nativeBoundsNow(false);
        markNativeStage(false);
        nativeBoundsLast = '';
        state.nativeEnded = true;
        if (state.mode !== 'error') { setStageState('ended'); showCenter('再看一遍'); }
        revealControls(true);
        updateProgress();
        return;
      }
      if (res && res !== lastRes) {
        lastRes = res;
        const [w, h] = res.split('×').map(Number);
        if (w > 0 && h > 0) {
          shownFrame = true;
          reportPlayback(w, h, 'media3-callback');
          if (state.variant) {
            const real = resolutionLabel(w, h);
            els.stageQuality.textContent = `${state.variant.short_label || state.variant.quality || ''} · 实际 ${w}×${h}`;
            const dw = Number(state.variant.width || 0), dh = Number(state.variant.height || 0);
            if (dw && dh && (dw !== w || dh !== h) && real !== state.variant.quality) {
              toast(`播放画质已按实际回调校正为 ${real}（声明 ${state.variant.quality}）`);
            }
          }
        }
      }
      const visible = (ready || shownFrame || playing) && state.mode !== 'error' && state.mode !== 'ended';
      markNativeStage(visible);
      nativeBoundsNow(visible);
      if (visible) updateProgress();
      if (!visible && ticks > 45) { // 约 18 秒仍未出画面
        clearInterval(state.nativePoll); state.nativePoll = null;
        try { api.release(); } catch (_) {}
        markNativeStage(false);
        nativeBoundsLast = '';
        state.nativePlayer = false;
        handlePlaybackFailure('LOAD_TIMEOUT', variant.url, 'native player timeout');
      }
    }, 400);
  }

  /** 播放器真实回调的宽高/证据回写本地服务，作为可追溯日志证据。 */
  function reportPlayback(w, h, evidence) {
    if (!state.session || !w || !h) return;
    const shown = `${w}×${h}`;
    if (state.lastPlaybackResolution === shown) return;
    state.lastPlaybackResolution = shown;
    els.stageQuality.textContent = `${state.variant ? state.variant.short_label || state.variant.quality : ''} · 实际 ${shown}`;
    fetch('/api/playback/report', {
      method: 'POST', headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ session_id: state.session.session_id, width: w, height: h, evidence }),
    }).catch(() => {});
  }

  function resetFailover(variant) {
    state.failover = { visited: {}, current: variant, backupsTried: 0 };
    if (variant && variant.url) state.failover.visited[variant.url] = true;
    state.lastPlaybackResolution = '';
  }

  /**
   * 失败自动切换：① 同画质备用地址 → ② 下一个兼容档位 → ③ 才报错。
   * FORMAT_ERROR / DECODE_ERROR 绝不重复同一个已损坏候选。
   */
  function handlePlaybackFailure(code, failedUrl, evidence) {
    const f = state.failover;
    const variants = (state.session && state.session.variants) || [];
    if (!f) { handleStreamError({ code, title: '播放中断', text: evidence || '', retry: true, reparse: true }); return; }
    f.visited[failedUrl] = true;
    const cur = f.current;
    // ① 同画质备用
    const sameTier = variants.find((v) => v.short_label === cur.short_label && v.url !== cur.url && !f.visited[v.url]);
    if (!sameTier && cur.backups && cur.backups.length > f.backupsTried) {
      const b = cur.backups[f.backupsTried++];
      if (b && !f.visited[b]) {
        f.visited[b] = true;
        const alt = Object.assign({}, cur, { url: b });
        toast(`同画质备用地址接管（${code}）`);
        fetch('/api/playback/report', { method: 'POST', headers: { 'Content-Type': 'application/json' },
          body: JSON.stringify({ session_id: state.session.session_id, evidence: `SAME_TIER_BACKUP ${code} ${b}` }) }).catch(() => {});
        activateVariant(alt, { autoplay: true, preserveTime: state.resumeTime || 0, keepRecovery: true });
        return;
      }
    }
    if (sameTier) {
      toast(`同画质备用线路接管（${code}）`);
      activateVariant(sameTier, { autoplay: true, preserveTime: state.resumeTime || 0, keepRecovery: true });
      fetch('/api/playback/report', { method: 'POST', headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ session_id: state.session.session_id, evidence: `SAME_TIER_BACKUP ${code} ${sameTier.url}` }) }).catch(() => {});
      return;
    }
    // ② 下一个兼容档位（统一排序顺序）
    const idx = variants.findIndex((v) => v.url === (cur.url || ''));
    for (let i = Math.max(idx + 1, 0); i < variants.length; i += 1) {
      const v = variants[i];
      if (f.visited[v.url] || v.compatibility === 'INVALID') continue;
      toast(`已自动降级到 ${v.short_label || v.quality}（${code}）`);
      fetch('/api/playback/report', { method: 'POST', headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ session_id: state.session.session_id, evidence: `NEXT_TIER ${code} ${cur.short_label}->${v.short_label}` }) }).catch(() => {});
      activateVariant(v, { autoplay: true, preserveTime: state.resumeTime || 0, keepRecovery: true });
      return;
    }
    // ③ 穷尽后报错
    handleStreamError({
      code: code === 'FORMAT_ERROR' ? 'FORMAT_ERROR' : code,
      title: code === 'FORMAT_ERROR' || code === 'DECODE_ERROR' ? '已尝试全部可用线路' : '播放中断',
      text: evidence || '已依次尝试同画质备用与所有兼容档位，仍无法播放。',
      hint: '可重新解析获取新地址，或换一个公开片源。',
      retry: false, reparse: true, failover: false,
    });
  }

  function teardownGallery() {
    releaseGalleryOnLeave();
    stopNativePlayer();
    state.galleryItems = [];
    state.galleryIndex = 0;
    state.galleryLivePlaying = false;
    state.galleryBgmPlaying = false;
    if (els.stageGallery) els.stageGallery.hidden = true;
    if (els.galleryImg) { els.galleryImg.hidden = true; els.galleryImg.removeAttribute('src'); }
    if (els.galleryMotion) {
      try { els.galleryMotion.pause(); els.galleryMotion.removeAttribute('src'); els.galleryMotion.load(); } catch (_) {}
      els.galleryMotion.hidden = true;
    }
    if (els.galleryBgm) {
      try { els.galleryBgm.pause(); els.galleryBgm.removeAttribute('src'); els.galleryBgm.load(); } catch (_) {}
    }
    if (els.galleryBgmBtn) { els.galleryBgmBtn.hidden = true; els.galleryBgmBtn.classList.remove('is-active'); }
    if (els.galleryLiveBtn) { els.galleryLiveBtn.hidden = true; els.galleryLiveBtn.classList.remove('is-playing'); }
    if (els.galleryThumbs) { els.galleryThumbs.hidden = true; els.galleryThumbs.replaceChildren(); }
  }

  function teardownPlayback() {
    exitNativeFullscreenIfNeeded();
    destroyEngine();
    teardownGallery();
    state.variant = null;
    state.scrubbing = false;
    state.speedSmooth = 0;
    state.bytesTotal = 0;
    state.bufferAhead = 0;
    state.pendingTime = null;
    state.pendingAutoplay = false;
    state.hlsRecovered = 0;
    state.mediaRecovered = 0;
    els.video.hidden = true;
    els.embedFrame.hidden = true;
    els.embedFrame.removeAttribute('src');
    els.stageControls.hidden = true;
    els.stageHud.hidden = true;
    els.centerPlay.hidden = true;
    els.stageError.hidden = true;
    els.embedNote.hidden = true;
    els.seek.classList.remove('is-scrubbing');
    els.seekTip.hidden = true;
    els.stage.dataset.controls = 'visible';
    els.stage.dataset.playing = 'false';
    els.muteBtn.classList.remove('is-muted');
  }

  function closeSession(sid) {
    if (!sid) return;
    try {
      fetch(`/api/sessions/${encodeURIComponent(sid)}`, { method: 'DELETE', keepalive: true }).catch(() => {});
    } catch (_) { /* ignore */ }
  }

  function resetStageToIdle() {
    clearParseTimers();
    teardownPlayback();
    if (state.session) closeSession(state.session.session_id);
    state.session = null;
    state.variant = null;
    state.currentUrl = '';
    state.currentPart = null;
    state.resumeTime = 0;
    state.errorKind = null;
    clearInputError();
    els.nowPlaying.hidden = true;
    els.partsRow.hidden = true;
    els.partsList.replaceChildren();
    els.qualityPicker.replaceChildren();
    setPoster(null);
    applyOrientation('landscape');
    setStageState('idle');
    els.stageState.textContent = '待映';
    els.stageSource.textContent = '—';
    els.stageQuality.textContent = '—';
    els.footNote.textContent = '在线播放 · 不提供下载';
    els.footStats.textContent = '等待片源';
    els.hudSpeed.classList.remove('is-active');
    els.hudSpeed.classList.add('is-idle');
    els.hudSpeedText.textContent = '0 KB/s';
  }

  // ---------------------------------------------------------------- parse errors
  function showParseError(err) {
    clearParseTimers();
    hideLoading();
    setResolving(false);
    teardownPlayback();
    state.errorKind = 'parse';
    state.resumeTime = 0;
    setStageState('error');
    els.stageState.textContent = '无信号';
    els.stageSource.textContent = '—';
    els.stageQuality.textContent = '—';
    els.footNote.textContent = '解析失败 · 可重试或换一个片源';
    els.footStats.textContent = '未接通';
    const code = err.code || 'NO_SIGNAL';
    showErrorOverlay({
      code,
      title: ERROR_TITLES[code] || '没有接通信号',
      text: err.message || '解析失败了，请稍后再试一次。',
      hint: err.hint || '',
      retry: true,
      reparse: false,
      retryLabel: '重试解析',
    });
    els.stageState.textContent = '无信号';
  }

  // ------------------------------------------------------------------- parsing
  function setInputError(message) {
    els.inputHint.textContent = message;
    els.inputHint.classList.add('is-error');
    els.resolverBox.classList.add('is-error');
    setTimeout(() => els.resolverBox.classList.remove('is-error'), 420);
  }

  function clearInputError() {
    els.inputHint.textContent = '支持整段分享文案，会自动提取网址';
    els.inputHint.classList.remove('is-error');
  }

  function cancelParse() {
    if (state.mode !== 'parsing') return;
    state.parseSeq += 1;
    if (state.parseController) {
      try { state.parseController.abort(); } catch (_) { /* ignore */ }
      state.parseController = null;
    }
    clearParseTimers();
    setResolving(false);
    resetStageToIdle();
    toast('已取消解析');
  }

  async function startParse(rawUrl, options = {}) {
    const url = extractLocalUrl(rawUrl) || (typeof rawUrl === 'string' ? rawUrl.trim() : '');
    if (!url) {
      setInputError('没有找到链接，请粘贴完整的视频地址');
      els.urlInput.focus();
      return;
    }
    const part = options.part || null;
    const seq = ++state.parseSeq;

    if (state.parseController) {
      try { state.parseController.abort(); } catch (_) { /* ignore */ }
    }
    clearParseTimers();
    teardownPlayback();
    if (state.session) {
      closeSession(state.session.session_id);
      state.session = null;
    }
    hideError();
    clearInputError();
    els.nowPlaying.hidden = true;
    els.partsRow.hidden = true;
    els.qualityPicker.replaceChildren();
    setPoster(null);
    applyOrientation('landscape');
    state.currentUrl = url;
    state.currentPart = part;
    state.resumeTime = 0;
    state.errorKind = null;
    els.stageSource.textContent = '—';
    els.stageQuality.textContent = '—';
    els.footNote.textContent = '在线播放 · 不提供下载';
    els.footStats.textContent = '正在解析链接…';
    els.hudSpeed.classList.remove('is-active');
    els.hudSpeedText.textContent = '0 KB/s';
    setStageState('parsing');
    setResolving(true);
    startParseLoading(url);

    const controller = new AbortController();
    state.parseController = controller;
    let timedOut = false;
    state.parseTimer = setTimeout(() => {
      timedOut = true;
      try { controller.abort(); } catch (_) { /* ignore */ }
    }, PARSE_TIMEOUT_MS);

    try {
      const parseBody = { url };
      if (part) parseBody.part = part;
      if (options.force) parseBody.force = true;
      const res = await fetch('/api/parse', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify(parseBody),
        signal: controller.signal,
        cache: 'no-store',
      });
      let data = null;
      try { data = await res.json(); } catch (_) { data = null; }
      if (seq !== state.parseSeq) return;
      clearParseTimers();
      if (!res.ok || !data || data.ok === false) {
        const error = (data && data.error) || {
          code: res.status === 504 ? 'UPSTREAM_TIMEOUT' : `HTTP_${res.status}`,
          message: res.status === 504 ? '视频站点响应超时' : `服务返回了错误（HTTP ${res.status}）`,
          hint: '稍后重试一次，或换一个片源。',
        };
        const failure = new Error(error.message || '解析失败');
        failure.lumen = error;
        throw failure;
      }
      handleParseSuccess(data, seq);
    } catch (err) {
      if (seq !== state.parseSeq) return;
      clearParseTimers();
      if (err && err.name === 'AbortError') {
        if (timedOut) {
          showParseError({
            code: 'PARSE_TIMEOUT',
            message: '等了 45 秒还没有结果，可能是站点响应太慢，或链接不是单个视频。',
            hint: '可以重试一次，或换一个片源。',
          });
        }
        return;
      }
      const lumenErr = (err && err.lumen) || {
        code: 'NETWORK',
        message: navigator.onLine === false ? '手机当前没有网络' : '连接不上本地解析服务，请确认服务已经启动',
        hint: navigator.onLine === false ? '恢复网络后再试一次。' : '检查网络后重试，或重新打开功能页。',
      };
      showParseError(lumenErr);
    } finally {
      if (seq === state.parseSeq) setResolving(false);
    }
  }

  function buildByline(data) {
    const bits = [];
    if (data.parts && data.parts.length > 1 && data.selected_part) {
      const p = data.parts.find((x) => x.index === data.selected_part);
      if (p) bits.push(`P${p.index} ${p.title}`);
    }
    if (data.kind === 'embed') {
      bits.push('官方嵌入播放器');
      bits.push('仅在线播放');
    } else if (data.kind === 'gallery' || data.kind === 'mixed') {
      const items = data.gallery || [];
      const liveCnt = items.filter((x) => x.type === 'live_photo').length;
      const vidCnt = items.filter((x) => x.type === 'video').length;
      bits.push(`共 ${items.length} 项图文`);
      if (liveCnt > 0) bits.push(`${liveCnt} 张实况图`);
      if (vidCnt > 0) bits.push(`${vidCnt} 段视频`);
      if (data.bgm_url) bits.push('含配乐');
    } else {
      if (data.engine === 'yt-dlp') bits.push('yt-dlp 真引擎');
      if (data.duration) bits.push(formatTime(data.duration));
      if (data.width && data.height) bits.push(`${data.width}×${data.height}`);
    }
    if (typeof data.parse_ms === 'number') {
      bits.push(`${data.cache_hit ? '秒开' : '解析'} ${(data.parse_ms / 1000).toFixed(2)}s${data.cache_hit ? ' · 缓存命中' : ''}`);
    }
    return bits.join(' · ');
  }

  function handleParseSuccess(data, seq) {
    if (seq !== state.parseSeq) return;
    state.session = data;
    state.currentUrl = data.url || state.currentUrl;
    state.currentPart = data.selected_part || state.currentPart;
    hideLoading();
    hideError();
    setResolving(false);
    els.urlInput.value = state.currentUrl || els.urlInput.value;
    clearInputError();

    els.stageSource.textContent = data.source_label || '视频';
    els.footNote.textContent = data.kind === 'embed' ? '官方嵌入播放器 · 在线播放' : '在线播放 · 服务端中转';
    setPoster(data.cover || null);
    applyOrientation(data.orientation || orientationOf(data.width, data.height));

    els.npSource.textContent = `${data.source_label || '视频'}${data.author ? ` · ${data.author}` : ''}`;
    els.npTitle.textContent = data.title || '在线视频';
    els.npByline.textContent = buildByline(data);
    els.nowPlaying.hidden = false;

    renderQualityPicker(data.quality_options || [], data.variants || []);
    renderParts(data);
    addHistory({
      url: state.currentUrl,
      title: data.title || '在线视频',
      source: data.source_label || '视频',
      part: data.selected_part || null,
      at: Date.now(),
    });

    if (data.kind === 'embed') {
      initEmbed(data);
      return;
    }
    if ((data.kind === 'gallery' || data.kind === 'mixed') && data.gallery && data.gallery.length > 0) {
      initGallery(data);
      return;
    }
    const first = data.variants && data.variants[0];
    if (!first) {
      showParseError({ code: 'NO_MEDIA', message: '没有找到可播放的视频线路', hint: '换一个片源试试。' });
      return;
    }
    activateVariant(first, { autoplay: true, preserveTime: null });
  }

  // ------------------------------------------------------------------ embeds
  function initEmbed(data) {
    state.variant = null;
    state.errorKind = null;
    destroyEngine();
    els.video.hidden = true;
    els.stageControls.hidden = true;
    els.stageHud.hidden = true;
    els.centerPlay.hidden = true;
    els.embedNote.hidden = false;
    els.stage.dataset.controls = 'visible';
    els.stageQuality.textContent = '官方播放器';
    els.footStats.textContent = '画面由抖音官方播放器提供';
    els.hudSpeed.classList.remove('is-active');
    els.hudSpeedText.textContent = '0 KB/s';
    hideLoading();
    hideError();
    setStageState('embed');
    els.embedFrame.hidden = false;
    els.embedFrame.src = data.embed_url;
  }

  function reloadEmbed() {
    if (!state.session || state.session.kind !== 'embed' || !state.session.embed_url) return;
    hideError();
    setStageState('embed');
    els.stageControls.hidden = true;
    els.stageHud.hidden = true;
    els.centerPlay.hidden = true;
    els.embedFrame.hidden = false;
    els.embedFrame.removeAttribute('src');
    setTimeout(() => {
      if (state.session && state.session.kind === 'embed') els.embedFrame.src = state.session.embed_url;
    }, 60);
  }

  // ----------------------------------------------------------------- gallery
  function initGallery(data) {
    state.variant = null;
    state.errorKind = null;
    destroyEngine();
    els.video.hidden = true;
    els.embedFrame.hidden = true;
    els.embedNote.hidden = true;
    els.stageControls.hidden = true;
    els.stageHud.hidden = true;
    els.centerPlay.hidden = true;
    hideLoading();
    hideError();

    const items = data.gallery || [];
    state.galleryItems = items;
    state.galleryIndex = 0;
    state.galleryLivePlaying = false;
    state.galleryBgmPlaying = false;

    const liveCount = items.filter((x) => x.type === 'live_photo').length;
    els.stageQuality.textContent = liveCount > 0 ? `图集 · ${items.length}P · 实况` : `图集 · ${items.length}P`;
    els.footNote.textContent = liveCount > 0 ? '图文与实况图在线浏览 · 点击 LIVE 播放动态' : '图文轮播在线浏览 · 左右滑动切换';
    els.footStats.textContent = `共 ${items.length} 项`;
    setStageState('gallery');

    if (els.stageGallery) els.stageGallery.hidden = false;
    bindGalleryGestures();
    if (els.galleryBgm && els.galleryBgmBtn) {
      if (data.bgm_url) {
        els.galleryBgm.src = data.bgm_url;
        els.galleryBgmBtn.hidden = false;
        els.galleryBgmBtn.textContent = '♪ 播放配乐';
        els.galleryBgmBtn.classList.remove('is-active');
      } else {
        els.galleryBgmBtn.hidden = true;
      }
    }

    if (els.galleryThumbs) {
      els.galleryThumbs.replaceChildren();
      if (items.length > 1) {
        items.forEach((it, idx) => {
          const btn = document.createElement('button');
          btn.type = 'button';
          btn.className = 'gallery-thumb';
          btn.dataset.idx = String(idx);
          const img = document.createElement('img');
          img.src = it.type === 'video' ? (data.cover || it.url) : it.url;
          img.alt = `第 ${idx + 1} 项`;
          img.loading = 'lazy';
          btn.append(img);
          if (it.type === 'live_photo' || it.type === 'video') {
            const tag = document.createElement('span');
            tag.className = 'gallery-thumb-tag';
            tag.textContent = it.type === 'live_photo' ? 'LIVE' : '▶';
            btn.append(tag);
          }
          btn.addEventListener('click', () => showGallerySlide(idx));
          els.galleryThumbs.append(btn);
        });
        els.galleryThumbs.hidden = false;
      } else {
        els.galleryThumbs.hidden = true;
      }
    }
    showGallerySlide(0);
  }

  // ------------------------------------------------ v3.34 画廊交互增强
  let galleryTouchBound = false;
  function bindGalleryGestures() {
    if (galleryTouchBound || !els.galleryViewport) return;
    galleryTouchBound = true;
    let x0 = 0, y0 = 0, t0 = 0;
    els.galleryViewport.addEventListener('touchstart', (e) => {
      if (!e.touches || !e.touches.length) return;
      x0 = e.touches[0].clientX; y0 = e.touches[0].clientY; t0 = Date.now();
    }, { passive: true });
    els.galleryViewport.addEventListener('touchend', (e) => {
      if (!x0 && !y0) return;
      const t = (e.changedTouches && e.changedTouches[0]) || null;
      if (!t) return;
      const dx = t.clientX - x0, dy = t.clientY - y0;
      x0 = 0; y0 = 0;
      if (Date.now() - t0 > 700 || Math.abs(dx) < 44 || Math.abs(dx) < Math.abs(dy) * 1.3) return;
      showGallerySlide(state.galleryIndex + (dx < 0 ? 1 : -1));
    }, { passive: true });
    // 混合视频 / 实况图点击播放与还原
    els.galleryViewport.addEventListener('click', (e) => {
      const item = (state.galleryItems || [])[state.galleryIndex];
      if (!item) return;
      if (item.type === 'live_photo') { toggleGalleryLive(); return; }
      if (item.type === 'video' && els.galleryMotion) {
        if (els.galleryMotion.paused) { try { els.galleryMotion.play().catch(() => {}); } catch (_) {} }
        else { try { els.galleryMotion.pause(); } catch (_) {} }
      }
    });
  }

  /** 相邻项预加载：只预取静图，视频/实况动态资源在切到该项时才创建，避免并发解码。 */
  function preloadGalleryAdjacent(idx) {
    const items = state.galleryItems || [];
    if (!items.length) return;
    [idx - 1, idx + 1].forEach((i) => {
      const it = items[((i % items.length) + items.length) % items.length];
      if (!it || !it.url || it.type === 'video') return;
      const im = new Image();
      im.decoding = 'async';
      im.src = it.url;
    });
  }

  function releaseGalleryOnLeave() {
    stopGalleryMotion();
    if (els.galleryBgm) { try { els.galleryBgm.pause(); } catch (_) {} }
    state.galleryBgmPlaying = false;
    if (els.galleryBgmBtn) { els.galleryBgmBtn.classList.remove('is-active'); els.galleryBgmBtn.textContent = '♪ 播放配乐'; }
  }

  function stopGalleryMotion() {
    state.galleryLivePlaying = false;
    const m = els.galleryMotion;
    if (m) {
      try { m.pause(); m.removeAttribute('src'); m.load(); } catch (_) {}
      m.hidden = true;
      m.controls = false;
    }
    if (els.galleryLiveBtn) els.galleryLiveBtn.classList.remove('is-playing');
    if (els.galleryLiveText) els.galleryLiveText.textContent = 'LIVE · 点击播放实况';
  }

  function showGallerySlide(idx) {
    const items = state.galleryItems || [];
    if (!items.length) return;
    const safeIdx = ((idx % items.length) + items.length) % items.length;
    state.galleryIndex = safeIdx;
    const item = items[safeIdx];
    stopGalleryMotion();

    if (els.galleryCounter) els.galleryCounter.textContent = `${safeIdx + 1} / ${items.length}`;
    if (els.galleryPrevBtn) els.galleryPrevBtn.hidden = items.length <= 1;
    if (els.galleryNextBtn) els.galleryNextBtn.hidden = items.length <= 1;

    if (item.width && item.height) {
      applyOrientation(orientationOf(item.width, item.height));
    }

    if (item.type === 'video') {
      if (els.galleryImg) els.galleryImg.hidden = true;
      if (els.galleryLiveBtn) els.galleryLiveBtn.hidden = true;
      if (els.galleryMotion) {
        els.galleryMotion.hidden = false;
        els.galleryMotion.controls = true;
        els.galleryMotion.loop = false;
        els.galleryMotion.muted = false;
        els.galleryMotion.src = item.motion_url || item.url;
        els.galleryMotion.load();
        // 混合视频不自动抢夺播放，点击画面开始/暂停
        try { els.galleryMotion.play().catch(() => {}); } catch (_) {}
      }
    } else {
      if (els.galleryImg) {
        els.galleryImg.hidden = false;
        els.galleryImg.src = item.url;
      }
      if (els.galleryLiveBtn) {
        els.galleryLiveBtn.hidden = !(item.type === 'live_photo' && item.motion_url);
        els.galleryLiveBtn.classList.remove('is-playing');
        if (els.galleryLiveText) els.galleryLiveText.textContent = 'LIVE · 点击播放实况';
      }
    }

    preloadGalleryAdjacent(safeIdx);
    if (els.galleryThumbs) {
      els.galleryThumbs.querySelectorAll('.gallery-thumb').forEach((btn) => {
        const active = Number(btn.dataset.idx) === safeIdx;
        btn.classList.toggle('is-active', active);
        if (active) btn.scrollIntoView({ behavior: 'auto', block: 'nearest', inline: 'center' });
      });
    }
  }

  function toggleGalleryLive() {
    const item = (state.galleryItems || [])[state.galleryIndex];
    if (!item || item.type !== 'live_photo' || !item.motion_url || !els.galleryMotion) return;
    if (state.galleryLivePlaying) {
      stopGalleryMotion();
      if (els.galleryImg) els.galleryImg.hidden = false;
      return;
    }
    state.galleryLivePlaying = true;
    els.galleryMotion.hidden = false;
    els.galleryMotion.controls = false;
    els.galleryMotion.loop = true;
    els.galleryMotion.muted = false;
    els.galleryMotion.src = item.motion_url;
    els.galleryMotion.load();
    if (els.galleryLiveBtn) els.galleryLiveBtn.classList.add('is-playing');
    if (els.galleryLiveText) els.galleryLiveText.textContent = 'LIVE 播放中 · 点击还原';
    try {
      els.galleryMotion.play().catch(() => {
        els.galleryMotion.muted = true;
        els.galleryMotion.play().catch(() => {});
      });
    } catch (_) {}
  }

  function toggleGalleryBgm() {
    const a = els.galleryBgm;
    if (!a || !a.src) return;
    if (state.galleryBgmPlaying) {
      try { a.pause(); } catch (_) {}
      state.galleryBgmPlaying = false;
      if (els.galleryBgmBtn) {
        els.galleryBgmBtn.classList.remove('is-active');
        els.galleryBgmBtn.textContent = '♪ 播放配乐';
      }
    } else {
      a.play().then(() => {
        state.galleryBgmPlaying = true;
        if (els.galleryBgmBtn) {
          els.galleryBgmBtn.classList.add('is-active');
          els.galleryBgmBtn.textContent = '♪ 暂停配乐';
        }
      }).catch(() => toast('浏览器拦截了配乐播放，请再点一次'));
    }
  }

  // ----------------------------------------------------------------- pickers
  function renderQualityPicker(options, variants) {
    els.qualityPicker.replaceChildren();
    const list = (options && options.length) ? options : (variants || []).map((v) => ({
      id: v.id, label: v.label, detail: v.description || '',
      estimated_size: v.estimated_size || v.size, auto: false,
    }));
    if (!list.length) return;
    list.forEach((o) => {
      const btn = document.createElement('button');
      btn.type = 'button';
      btn.className = 'q-btn';
      btn.dataset.id = o.id;
      btn.textContent = o.auto ? o.label : (o.label || o.resolution);
      btn.setAttribute('aria-pressed', o.auto ? 'true' : 'false');
      const bits = [o.detail, o.estimated_size ? `约 ${formatSize(o.estimated_size)}` : ''].filter(Boolean);
      if (bits.length) btn.title = bits.join(' · ');
      if (o.auto) btn.dataset.auto = 'true';
      btn.addEventListener('click', () => {
        const target = o.auto ? (variants || [])[0] : (variants || []).find((v) => v.id === o.id);
        if (target) switchVariant(target.id);
      });
      els.qualityPicker.append(btn);
    });
  }

  function renderParts(data) {
    els.partsList.replaceChildren();
    const parts = data.parts || [];
    if (parts.length <= 1) {
      els.partsRow.hidden = true;
      return;
    }
    els.partsRow.hidden = false;
    parts.forEach((p) => {
      const btn = document.createElement('button');
      btn.type = 'button';
      btn.className = 'part-btn';
      const tag = document.createElement('b');
      tag.textContent = `P${p.index}`;
      btn.append(tag, document.createTextNode(p.title || `第 ${p.index} 部分`));
      btn.title = p.title || `P${p.index}`;
      btn.setAttribute('aria-pressed', p.index === data.selected_part ? 'true' : 'false');
      btn.addEventListener('click', () => {
        if (p.index === (state.currentPart || data.selected_part)) return;
        startParse(state.currentUrl || data.url, { part: p.index });
      });
      els.partsList.append(btn);
    });
    const active = els.partsList.querySelector('[aria-pressed="true"]');
    if (active) els.partsList.scrollLeft = Math.max(0, active.offsetLeft - 24);
  }

  function updateQualityUI(variant) {
    const short = variant.quality && variant.quality !== '自动' ? variant.quality : '自动';
    els.hudQuality.textContent = short;
    els.stageQuality.textContent = variant.label || short;
    els.qualityPicker.querySelectorAll('.q-btn').forEach((btn) => {
      btn.setAttribute('aria-pressed', btn.dataset.id === variant.id ? 'true' : 'false');
    });
  }

  function switchVariant(variantId) {
    if (!state.session || state.session.kind === 'embed' || state.mode === 'parsing') return;
    const next = (state.session.variants || []).find((v) => v.id === variantId);
    if (!next) return;
    if (state.variant && state.variant.id === variantId && state.mode !== 'error') return;
    if (state.mode === 'gallery') teardownGallery();
    let current = currentPlaybackTime();
    if (state.mode === 'error') current = state.resumeTime || 0;
    const wasPlaying = state.mode === 'error' || state.mode === 'gallery'
      ? true
      : isCurrentPlaying() || state.mode === 'playing' || state.mode === 'loading';
    activateVariant(next, { autoplay: wasPlaying, preserveTime: current > 0.2 ? current : null });
    revealControls(true);
  }

  // ------------------------------------------------------------------- playback
  function updateSpeed(bps, active) {
    els.hudSpeedText.textContent = formatSpeed(bps);
    els.hudSpeed.classList.toggle('is-active', !!active);
    els.hudSpeed.classList.toggle('is-idle', !active);
  }

  function bufferInfo() {
    const v = els.video;
    const t = v.currentTime || 0;
    const b = v.buffered;
    let ahead = 0;
    let end = 0;
    let start = 0;
    if (b) {
      for (let i = 0; i < b.length; i += 1) {
        const s = b.start(i);
        const e = b.end(i);
        if (s - 0.2 <= t && t <= e + 0.2) {
          ahead = Math.max(0, e - t);
          start = s;
          end = e;
          break;
        }
      }
    }
    return { ahead, start, end };
  }

  function updateFootStats() {
    if (!state.session) return;
    if (state.session.kind === 'embed') return;
    if (state.mode === 'idle' || state.mode === 'parsing' || state.mode === 'error') return;
    let paused, ended, ahead;
    if (state.nativePlayer) {
      paused = !state.nativePlaying;
      ended = !!state.nativeEnded;
      ahead = Math.max(0, (state.nativeBuffered || 0) - (state.nativePosition || 0));
    } else {
      const info = bufferInfo();
      const v = els.video;
      paused = v.paused; ended = v.ended; ahead = info.ahead;
    }
    let text;
    if (paused || ended) {
      text = `${ended ? '已结束' : '已暂停'} · 已缓冲 ${ahead.toFixed(1)}s`;
    } else if (state.mode === 'loading') {
      text = '正在接通画面…';
    } else {
      text = `${formatSpeed(state.speedSmooth)} · 缓冲 ${ahead.toFixed(1)}s`;
    }
    if (els.footStats.textContent !== text) els.footStats.textContent = text;
  }

  function updateProgress() {
    if (!state.session || state.session.kind === 'embed') return;
    let duration, current, info;
    if (state.nativePlayer) {
      duration = state.nativeDuration || 0;
      current = state.nativePosition || 0;
      info = { ahead: Math.max(0, (state.nativeBuffered || 0) - current), end: state.nativeBuffered || 0 };
    } else {
      const v = els.video;
      duration = Number.isFinite(v.duration) && v.duration > 0 ? v.duration : 0;
      current = Number.isFinite(v.currentTime) ? v.currentTime : 0;
      info = bufferInfo();
    }
    state.bufferAhead = info.ahead;

    if (!state.scrubbing) {
      const ratio = duration > 0 ? clamp(current / duration, 0, 1) : 0;
      els.seekFill.style.width = `${ratio * 100}%`;
      els.seekThumb.style.left = `${ratio * 100}%`;
      const nowText = formatTime(current, '00:00');
      if (els.curTime.textContent !== nowText) els.curTime.textContent = nowText;
      const durText = duration > 0 ? formatTime(duration) : '--:--';
      if (els.durTime.textContent !== durText) els.durTime.textContent = durText;
      els.seek.setAttribute('aria-valuenow', String(Math.round(ratio * 100)));
      els.seek.setAttribute('aria-valuetext', `${nowText} / ${durText}`);
      els.seek.setAttribute('aria-disabled', duration > 0 ? 'false' : 'true');
    }
    const bufferRatio = duration > 0 && info.end > 0 ? clamp(info.end / duration, 0, 1) : 0;
    els.seekBuffer.style.width = `${bufferRatio * 100}%`;
    const bufferedText = `已缓冲 ${info.ahead.toFixed(1)}s`;
    if (els.bufferRead.textContent !== bufferedText) els.bufferRead.textContent = bufferedText;
    updateFootStats();
  }

  function startTick() {
    cancelAnimationFrame(state.raf);
    if (state.nativePlayer) return; // 原生播放器由 startNativePolling 驱动
    const loop = () => {
      updateProgress();
      const v = els.video;
      if (state.session && state.session.kind !== 'embed' && !v.paused && !v.ended) {
        state.raf = requestAnimationFrame(loop);
      }
    };
    state.raf = requestAnimationFrame(loop);
  }

  function startStatsPolling() {
    stopStatsPolling();
    if (!state.session || state.session.kind === 'embed') return;
    const sid = state.session.session_id;
    const poll = async () => {
      if (state.statsInFlight || !state.session || state.session.session_id !== sid) return;
      state.statsInFlight = true;
      try {
        const res = await fetch(`/api/sessions/${encodeURIComponent(sid)}/stats`, { cache: 'no-store' });
        if (!res.ok) return;
        const data = await res.json();
        if (!state.session || state.session.session_id !== sid) return;
        const playing = isCurrentPlaying() && state.mode === 'playing';
        const raw = Number(data.speed_bps) || 0;
        state.speedSmooth = playing ? (state.speedSmooth > 0 ? state.speedSmooth * 0.42 + raw * 0.58 : raw) : 0;
        state.bytesTotal = Number(data.bytes_total) || 0;
        updateSpeed(state.speedSmooth, !!data.active && playing);
        updateFootStats();
      } catch (_) {
        // Keep the last reading; the next tick retries.
      } finally {
        state.statsInFlight = false;
      }
    };
    state.statsTimer = setInterval(poll, 1000);
    setTimeout(poll, 350);
  }

  function armStall() {
    clearTimeout(state.stallTimer);
    state.stallTimer = setTimeout(() => {
      if (state.session && state.session.kind !== 'embed' && state.mode === 'playing' && !els.video.paused) {
        showBufferLoadingForStall();
        handleStreamError({
          code: 'STALLED',
          title: '播放卡住了',
          text: '已经 12 秒没有收到新的画面数据，可能是网络断开或视频源卡住。',
          hint: '点击重试会从当前位置继续播放，也可以重新解析。',
          retry: true,
          reparse: true,
        });
      }
    }, STALL_TIMEOUT_MS);
  }

  function showBufferLoadingForStall() {
    showLoading('缓冲中', '仍在等待视频数据…', false);
  }

  function armWaiting(delay = 450) {
    clearTimeout(state.waitingTimer);
    state.waitingTimer = setTimeout(() => {
      if (state.session && state.session.kind !== 'embed' && state.mode === 'playing' && !els.video.paused && !els.video.ended) {
        showLoading('缓冲中', '网络稍慢，正在补充画面…', false);
      }
    }, delay);
    armStall();
  }

  function clearWaiting() {
    clearTimeout(state.waitingTimer);
    clearTimeout(state.stallTimer);
    state.waitingTimer = null;
    state.stallTimer = null;
  }

  function revealControls(sticky = false) {
    els.stage.dataset.controls = 'visible';
    clearTimeout(state.controlsTimer);
    if (state.nativePlayer) setTimeout(() => nativeBoundsNow(true), 0);
    if (sticky) return;
    if (state.mode === 'playing' && !els.video.paused && !state.scrubbing) {
      state.controlsTimer = setTimeout(() => {
        if (state.mode === 'playing' && !els.video.paused && !state.scrubbing) {
          els.stage.dataset.controls = 'hidden';
          if (state.nativePlayer) nativeBoundsNow(true);
        }
      }, 3400);
    }
  }

  function tryPlay() {
    if (!state.session || state.session.kind === 'embed' || !state.variant) return;
    if (state.nativePlayer) {
      const api = nativeApi();
      if (!api) return;
      if (state.nativeEnded) {
        setStageState('ready');
        hideCenter();
        startNativeVariant(state.variant, 0, true);
      } else {
        api.resume();
      }
      return;
    }
    const v = els.video;
    let promise;
    try { promise = v.play(); } catch (_) { promise = null; }
    if (promise && typeof promise.catch === 'function') {
      promise.catch((err) => {
        if (err && err.name === 'NotAllowedError') {
          if (state.mode === 'loading' || state.mode === 'playing') {
            setStageState('ready');
          }
          hideLoading();
          showCenter('点击播放');
        }
        // AbortError happens when sources are switched quickly; ignore it.
      });
    }
  }

  function togglePlayback() {
    if (!state.session || state.session.kind === 'embed' || !state.variant) return;
    if (state.mode === 'error') {
      retryPlayback();
      return;
    }
    if (state.nativePlayer) {
      const api = nativeApi();
      if (!api) return;
      if (state.nativeEnded) {
        setStageState('ready');
        hideCenter();
        startNativeVariant(state.variant, 0, true);
      } else if (state.nativePlaying) {
        api.pause();
        state.nativePlaying = false;
        clearTimeout(state.waitingTimer);
        els.stage.dataset.playing = 'false';
        els.playBtn.setAttribute('aria-label', '播放');
        stopStatsPolling();
        state.speedSmooth = 0;
        updateSpeed(0, false);
        if (state.mode === 'playing') setStageState('paused');
        updateProgress();
      } else {
        hideCenter();
        api.resume();
      }
      revealControls(true);
      return;
    }
    const v = els.video;
    if (v.ended) {
      try { v.currentTime = 0; } catch (_) { /* ignore */ }
      tryPlay();
    } else if (v.paused) {
      tryPlay();
    } else {
      v.pause();
    }
    revealControls(true);
  }

  function updateMuteUI() {
    const muted = !!els.video.muted;
    els.muteBtn.classList.toggle('is-muted', muted);
    els.muteBtn.setAttribute('aria-label', muted ? '取消静音' : '静音');
  }

  // ------------------------------------------------------------------ activate
  function setupNative(url) {
    const v = els.video;
    v.preload = 'auto';
    v.src = url;
    v.load();
  }

  function setupHls(url, variant) {
    const v = els.video;
    if (window.Hls && window.Hls.isSupported()) {
      const hls = new window.Hls({
        enableWorker: true,
        lowLatencyMode: false,
        // v3.26：更大的前向缓冲 + 起步预取，配合本地代理 64KB 缓冲，
        // 抖动网络下起播更快、播放更稳，不明显增加首帧延迟。
        maxBufferLength: 60,
        maxMaxBufferLength: 120,
        backBufferLength: 30,
        maxBufferSize: 120 * 1024 * 1024,
        capLevelToPlayerSize: false,
        startFragPrefetch: true,
        abrEwmaDefaultEstimate: 3000000,
        abrBandWidthUpFactor: 0.6,
        manifestLoadingTimeOut: 15000,
        manifestLoadingMaxRetry: 3,
        levelLoadingTimeOut: 15000,
        levelLoadingMaxRetry: 3,
        fragLoadingTimeOut: 25000,
        fragLoadingMaxRetry: 3,
      });
      state.engine = hls;
      const token = state.streamToken;
      hls.on(window.Hls.Events.ERROR, (_evt, data) => {
        if (token !== state.streamToken || state.variant !== variant || !data || !data.fatal) return;
        const type = data.type;
        if (type === window.Hls.ErrorTypes.NETWORK_ERROR && state.hlsRecovered < 1) {
          state.hlsRecovered += 1;
          try { hls.startLoad(); return; } catch (_) { /* fall through */ }
        }
        if (type === window.Hls.ErrorTypes.MEDIA_ERROR && state.mediaRecovered < 1) {
          state.mediaRecovered += 1;
          try { hls.recoverMediaError(); return; } catch (_) { /* fall through */ }
        }
        const respCode = data.response && data.response.code;
        if (respCode === 403 || respCode === 404) {
          handleStreamError({
            code: 'STREAM_EXPIRED',
            title: '播放链接已过期',
            text: '视频源地址的有效期到了，重新解析一次就能继续观看。',
            hint: '',
            retry: false,
            reparse: true,
          });
        } else {
          handleStreamError({
            code: 'HLS_ERROR',
            title: '切片流接不上',
            text: 'HLS 分片加载失败，可能是源站限流或网络抖动。',
            hint: '点击重试会重新连接当前画质。',
            retry: true,
            reparse: true,
          });
        }
      });
      hls.loadSource(url);
      hls.attachMedia(v);
    } else if (v.canPlayType && v.canPlayType('application/vnd.apple.mpegurl')) {
      setupNative(url);
    } else {
      handleStreamError({
        code: 'HLS_UNSUPPORTED',
        title: '这台浏览器不支持 HLS 播放',
        text: '请更新 Chrome、Edge 或 Firefox 后再试。',
        hint: '',
        retry: false,
        reparse: false,
      });
    }
  }

  /** v3.36：启动单一 Media3 原生播放器（MP4/HLS/DASH + 可选分离音轨），地址统一转成绝对本地代理地址。 */
  function startNativeVariant(variant, startMs, autoplay) {
    const api = nativeApi();
    if (!api) return false;
    state.nativePlayer = true;
    state.nativeEnded = false;
    state.nativePlaying = false;
    state.nativePosition = Math.max(0, startMs || 0) / 1000;
    state.nativeDuration = 0;
    state.nativeBuffered = 0;
    state.nativeStallTicks = 0;
    state.nativeLastPos = 0;
    nativeBoundsLast = '';
    sendNativeBounds(0, 0, 0, 0);
    const kind = String(variant.kind || '');
    const vMime = variant.mime || (kind === 'dash' ? 'application/dash+xml'
      : (kind === 'hls' ? 'application/x-mpegURL' : 'video/mp4'));
    let aMime = variant.audio_mime || 'audio/mp4';
    if (!variant.audio_mime && variant.audio_url && /webm|opus/i.test(String(variant.acodec || ''))) aMime = 'audio/webm';
    try {
      api.setMuted(!!els.video.muted);
      api.play(
        absLocalUrl(variant.url),
        variant.audio_url ? absLocalUrl(variant.audio_url) : '',
        vMime, aMime,
        Math.round(Math.max(0, startMs || 0)), autoplay !== false
      );
      markNativeStage(true);
      scheduleNativeBounds(true);
    } catch (_) {
      state.nativePlayer = false;
      markNativeStage(false);
      return false;
    }
    startNativePolling(variant);
    return true;
  }

  function activateVariant(variant, options = {}) {
    const autoplay = options.autoplay !== false;
    const preserveTime = Number.isFinite(options.preserveTime) ? options.preserveTime : null;
    destroyEngine();
    state.errorKind = null;
    state.variant = variant;
    state.pendingTime = preserveTime;
    state.pendingAutoplay = autoplay;
    state.resumeTime = preserveTime || 0;
    if (!options.keepRecovery) {
      state.hlsRecovered = 0;
      state.mediaRecovered = 0;
    }
    state.speedSmooth = 0;
    state.bufferAhead = 0;
    hideError();
    hideCenter();
    hideLoading();
    els.video.hidden = false;
    els.embedFrame.hidden = true;
    els.embedNote.hidden = true;
    els.stageControls.hidden = false;
    els.stageHud.hidden = false;
    els.stage.dataset.controls = 'visible';
    setStageState('loading');
    showLoading(preserveTime ? '正在切换清晰度' : '正在接通画面', '准备视频流，马上开始', false);
    updateQualityUI(variant);
    els.hudSpeed.classList.remove('is-active');
    els.hudSpeedText.textContent = '0 KB/s';
    els.footStats.textContent = '正在接通画面…';

    const token = state.streamToken;
    state.loadTimeout = setTimeout(() => {
      if (token === state.streamToken && state.variant === variant && state.mode === 'loading') {
        handleStreamError({
          code: 'LOAD_TIMEOUT',
          title: '视频加载超时',
          text: '已经等了 18 秒，视频流还没有开始播放。',
          hint: '可能是网络较慢，或视频源暂时没有响应。',
          retry: true,
          reparse: true,
        });
      }
    }, LOAD_TIMEOUT_MS);

    // v3.36：所有视频候选统一交给单一 Media3 原生播放器（含 MP4 / HLS / DASH / 分离音轨），
    // 不再让 WebView 的 <video>/hls.js 成为主链路——那正是全屏小窗、比例异常、进度条拖不动的根源。
    stopSyncAudio();
    const needNative = !!nativeApi();
    if (options.keepRecovery && state.failover) {
      state.failover.current = variant;
      state.failover.visited[variant.url] = true;
    } else resetFailover(variant);
    if (needNative && startNativeVariant(variant, (preserveTime || 0) * 1000, autoplay)) {
      els.video.hidden = true;
    } else {
      state.nativePlayer = false;
      markNativeStage(false);
      if (variant.kind === 'hls') setupHls(variant.url, variant);
      else setupNative(variant.url);
    }
  }

  // ------------------------------------------------------------------ streaming
  function detectAndApplyMediaInfo() {
    const v = els.video;
    const w = v.videoWidth;
    const h = v.videoHeight;
    if (!w || !h || !state.session || state.session.kind === 'embed') return;
    const detected = orientationOf(w, h);
    const known = state.session.width && state.session.height
      ? orientationOf(state.session.width, state.session.height)
      : null;
    if (!known || known !== detected) applyOrientation(detected);

    // v3.34：始终以播放器真实回调的宽高校正显示档位，并上报为日志证据
    if (state.variant) {
      reportPlayback(w, h, 'webview-callback');
      const declaredW = Number(state.variant.width || 0);
      const declaredH = Number(state.variant.height || 0);
      if ((declaredW && declaredH) && (declaredW !== w || declaredH !== h)) {
        const real = resolutionLabel(w, h);
        if (real !== state.variant.quality) {
          toast(`播放画质已按实际回调校正为 ${real}（声明 ${state.variant.quality}）`);
          els.stageQuality.textContent = `${real} · 实际 ${w}×${h}`;
        }
      }
    }

    if (state.variant && (!state.variant.width || !state.variant.height || state.variant.quality === '自动')) {
      const previous = state.variant.quality;
      const res = resolutionLabel(w, h);
      const rank = Math.min(w, h);
      const suffix = rank >= 720 ? '高清' : '流畅';
      state.variant.width = w;
      state.variant.height = h;
      state.variant.quality = res;
      state.variant.label = `${res} ${suffix}`;
      if (previous !== res) {
        updateQualityUI(state.variant);
        const btn = els.qualityPicker.querySelector(`.q-btn[data-id="${state.variant.id}"]`);
        if (btn) {
          btn.textContent = state.variant.label;
          btn.title = `约 ${formatSize(state.variant.size || 0)}`.trim();
        }
      }
    }
  }

  function handleStreamError(info) {
    if (!state.session || state.session.kind === 'embed') return;
    // v3.34：可恢复格式/解码/网络错误先自动切换线路，穷尽后才向用户报错
    if (info.failover !== false && state.failover &&
        ['FORMAT_ERROR', 'DECODE_ERROR', 'NETWORK_ERROR', 'STREAM_EXPIRED', 'HLS_ERROR', 'LOAD_TIMEOUT', 'STREAM_UPSTREAM'].includes(info.code)) {
      handlePlaybackFailure(info.code, (state.variant && state.variant.url) || '', info.text || info.code);
      return;
    }
    const v = els.video;
    const t = currentPlaybackTime();
    if (t > 0.2) state.resumeTime = t;
    clearPlaybackTimers();
    stopStatsPolling();
    stopNativePlayer();
    if (state.engine) {
      try { state.engine.destroy(); } catch (_) { /* ignore */ }
      state.engine = null;
    }
    const oldToken = state.streamToken;
    state.streamToken += 1;
    state.suppressEvents = true;
    try {
      const wasPlaying = !v.paused && !v.ended;
      if (wasPlaying && t > 0.2) state.resumeTime = t;
      v.pause();
      v.removeAttribute('src');
      v.load();
    } catch (_) { /* ignore */ }
    state.suppressEvents = false;
    void oldToken;
    hideLoading();
    hideCenter();
    els.stage.dataset.playing = 'false';
    els.stageControls.hidden = true;
    state.mode = 'error';
    state.errorKind = 'stream';
    state.speedSmooth = 0;
    updateSpeed(0, false);
    setStageState('error');
    els.footNote.textContent = '播放中断 · 可重试或重新解析';
    els.footStats.textContent = '播放中断';
    showErrorOverlay({
      code: info.code || 'STREAM_ERROR',
      title: info.title || '播放中断了',
      text: info.text || '',
      hint: info.hint || '',
      retry: info.retry !== false,
      reparse: info.reparse !== false,
      retryLabel: '重试播放',
    });
  }

  async function diagnoseVideoError(mediaCode) {
    const variant = state.variant;
    const session = state.session;
    if (!variant || !session) return;
    let status = 0;
    try {
      const res = await fetch(variant.url, { method: 'HEAD', cache: 'no-store' });
      status = res.status;
    } catch (_) {
      status = 0;
    }
    if (state.variant !== variant || state.session !== session || state.mode === 'idle' || state.mode === 'parsing') return;
    if (status === 403 || status === 404) {
      handleStreamError({
        code: 'STREAM_EXPIRED',
        title: '播放链接已过期',
        text: '视频源地址的有效期到了，重新解析一次就能继续观看。',
        hint: '',
        retry: false,
        reparse: true,
      });
    } else if (status >= 500) {
      handleStreamError({
        code: 'STREAM_UPSTREAM',
        title: '视频源暂时没有响应',
        text: '服务器没能从视频站点取到画面，可能是源站限流或网络抖动。',
        hint: '稍等几秒后重试，或重新解析。',
        retry: true,
        reparse: true,
      });
    } else if (mediaCode === 3) {
      handleStreamError({
        code: 'DECODE_ERROR',
        title: '浏览器无法解码这个视频',
        text: '这个视频的编码格式可能不受当前浏览器或手机硬件支持。',
        hint: (session.variants || []).length > 1 ? '试试切换到其他清晰度，或重新解析。' : '换一个片源试试。',
        retry: false,
        reparse: true,
      });
    } else if (mediaCode === 4) {
      handleStreamError({
        code: 'FORMAT_ERROR',
        title: '视频格式无法播放',
        text: '视频流可能已损坏，或浏览器不支持这种封装格式。',
        hint: '重新解析或换一个片源试试。',
        retry: true,
        reparse: true,
      });
    } else {
      handleStreamError({
        code: 'NETWORK_ERROR',
        title: '网络中断，视频没有接上',
        text: '手机网络可能刚刚断开，或视频源连接被重置。',
        hint: '检查网络后点击重试。',
        retry: true,
        reparse: true,
      });
    }
  }

  function retryPlayback() {
    if (state.errorKind === 'parse' || !state.session) {
      const url = state.currentUrl || extractLocalUrl(els.urlInput.value);
      if (!url) {
        els.urlInput.focus();
        toast('请先粘贴一条视频链接');
        return;
      }
      startParse(url, { part: state.currentPart });
      return;
    }
    if (state.session.kind === 'embed') {
      reloadEmbed();
      return;
    }
    if (!state.variant) {
      const first = (state.session.variants || [])[0];
      if (first) activateVariant(first, { autoplay: true });
      return;
    }
    const resume = state.resumeTime > 0.5 ? state.resumeTime : null;
    activateVariant(state.variant, { autoplay: true, preserveTime: resume });
  }

  function reparseCurrent() {
    const url = state.currentUrl || extractLocalUrl(els.urlInput.value);
    if (!url) {
      els.urlInput.focus();
      toast('请先粘贴一条视频链接');
      return;
    }
    startParse(url, { part: state.currentPart, force: true });
  }

  // --------------------------------------------------------------- video events
  function onLoadedMetadata() {
    if (!state.session || state.session.kind === 'embed') return;
    const v = els.video;
    const duration = Number.isFinite(v.duration) && v.duration > 0 ? v.duration : 0;
    els.durTime.textContent = duration > 0 ? formatTime(duration) : '--:--';
    if (state.pendingTime != null) {
      const target = state.pendingTime;
      state.pendingTime = null;
      try {
        v.currentTime = duration > 0 ? clamp(target, 0, Math.max(0, duration - 0.15)) : target;
      } catch (_) { /* ignore */ }
    }
    detectAndApplyMediaInfo();
    updateProgress();
  }

  function onCanPlay() {
    if (!state.session || state.session.kind === 'embed' || !state.variant) return;
    clearTimeout(state.loadTimeout);
    state.loadTimeout = null;
    clearTimeout(state.waitingTimer);
    state.waitingTimer = null;
    hideLoading();
    const v = els.video;
    if (state.mode === 'loading') {
      setStageState('ready');
      revealControls(true);
    }
    if (state.pendingAutoplay && v.paused && !v.ended) {
      state.pendingAutoplay = false;
      tryPlay();
    } else if (v.paused && !v.ended && state.mode !== 'error') {
      showCenter('点击播放');
    }
    updateProgress();
  }

  function onPlaying() {
    if (!state.session || state.session.kind === 'embed' || !state.variant) return;
    clearTimeout(state.loadTimeout);
    state.loadTimeout = null;
    clearWaiting();
    clearTimeout(state.seekLoadingTimer);
    clearTimeout(state.waitingTimer);
    hideLoading();
    hideCenter();
    els.stage.dataset.playing = 'true';
    els.playBtn.setAttribute('aria-label', '暂停');
    setStageState('playing');
    if (state.hasSyncAudio && els.syncAudio) {
      syncAudioTime(true);
      try { els.syncAudio.play().catch(() => {}); } catch (_) {}
    }
    startStatsPolling();
    startTick();
    revealControls(false);
    updateProgress();
  }

  function onPause() {
    if (!state.session || state.session.kind === 'embed' || !state.variant) return;
    els.stage.dataset.playing = 'false';
    els.playBtn.setAttribute('aria-label', '播放');
    if (state.hasSyncAudio && els.syncAudio) { try { els.syncAudio.pause(); } catch (_) {} }
    stopStatsPolling();
    state.speedSmooth = 0;
    updateSpeed(0, false);
    clearTimeout(state.waitingTimer);
    clearTimeout(state.stallTimer);
    updateProgress();
    if (state.mode === 'playing') setStageState('paused');
    const v = els.video;
    if (!v.ended && v.readyState >= 2 && state.mode === 'paused') {
      hideLoading();
      showCenter('点击播放');
    }
    revealControls(true);
  }

  function onEnded() {
    if (!state.session || state.session.kind === 'embed' || !state.variant) return;
    if (state.hasSyncAudio && els.syncAudio) { try { els.syncAudio.pause(); } catch (_) {} }
    clearPlaybackTimers();
    stopStatsPolling();
    state.speedSmooth = 0;
    updateSpeed(0, false);
    els.stage.dataset.playing = 'false';
    els.playBtn.setAttribute('aria-label', '播放');
    if (state.mode !== 'error') {
      setStageState('ended');
      showCenter('再看一遍');
    }
    revealControls(true);
    updateProgress();
  }

  function onWaiting() {
    if (!state.session || state.session.kind === 'embed' || !state.variant) return;
    if (state.mode !== 'playing' || els.video.paused) return;
    if (state.hasSyncAudio && els.syncAudio) { try { els.syncAudio.pause(); } catch (_) {} }
    armWaiting(480);
  }

  function onSeeking() {
    if (!state.session || state.session.kind === 'embed' || !state.variant) return;
    clearTimeout(state.seekLoadingTimer);
    state.seekLoadingTimer = setTimeout(() => {
      if (els.video.seeking && ['playing', 'ready', 'paused'].includes(state.mode) && !state.scrubbing) {
        showLoading('定位中', '正在跳到目标位置…', false);
      }
    }, 340);
    revealControls(true);
  }

  function onSeeked() {
    if (!state.session || state.session.kind === 'embed' || !state.variant) return;
    clearTimeout(state.seekLoadingTimer);
    syncAudioTime(true);
    updateProgress();
    const v = els.video;
    if (v.paused) {
      if (state.mode === 'playing' || state.mode === 'loading') setStageState('paused');
      hideLoading();
      if (state.mode === 'paused' && v.readyState >= 2) showCenter('点击播放');
    } else if (v.readyState >= 3) {
      hideLoading();
    }
  }

  function onVideoError() {
    if (state.suppressEvents || !state.session || state.session.kind === 'embed' || !state.variant) return;
    const v = els.video;
    if (state.mode === 'idle' || state.mode === 'parsing' || state.mode === 'error') return;
    const code = v.error ? v.error.code : 0;
    if (code === 1) return; // MEDIA_ERR_ABORTED: intentional teardown
    if (state.engine) return; // hls.js owns error recovery for HLS
    if (code === 2 && state.mediaRecovered < 1) {
      const nextAttempt = state.mediaRecovered + 1;
      const t = Number.isFinite(v.currentTime) && v.currentTime > 0.2 ? v.currentTime : null;
      activateVariant(state.variant, { autoplay: true, preserveTime: t, keepRecovery: true });
      state.mediaRecovered = nextAttempt;
      return;
    }
    diagnoseVideoError(code);
  }

  function onVolumeChange() {
    updateMuteUI();
    if (state.hasSyncAudio && els.syncAudio) {
      els.syncAudio.muted = !!els.video.muted;
      els.syncAudio.volume = els.video.volume;
    }
  }

  // --------------------------------------------------------------------- seek UI
  let lastSeekAt = 0;

  function canSeek() {
    if (!state.session || state.session.kind === 'embed' || !state.variant) return false;
    if (['idle', 'parsing', 'error'].includes(state.mode)) return false;
    const d = state.nativePlayer ? (state.nativeDuration || 0) : els.video.duration;
    return Number.isFinite(d) && d > 0;
  }

  function playbackDuration() {
    if (state.nativePlayer) return state.nativeDuration || 0;
    const d = els.video.duration;
    return Number.isFinite(d) && d > 0 ? d : 0;
  }

  function ratioFromPointer(e) {
    const rect = els.seek.getBoundingClientRect();
    if (!rect.width) return 0;
    return clamp((e.clientX - rect.left) / rect.width, 0, 1);
  }

  function renderScrub(ratio) {
    state.scrubRatio = ratio;
    const duration = playbackDuration();
    const target = duration * ratio;
    els.seekFill.style.width = `${ratio * 100}%`;
    els.seekThumb.style.left = `${ratio * 100}%`;
    els.seekTip.style.left = `${clamp(ratio * 100, 6, 94)}%`;
    els.seekTip.textContent = formatTime(target);
    els.seekTip.hidden = false;
    els.curTime.textContent = formatTime(target);
    els.seek.setAttribute('aria-valuenow', String(Math.round(ratio * 100)));
    els.seek.setAttribute('aria-valuetext', `${formatTime(target)} / ${formatTime(duration)}`);
  }

  function startScrub(e) {
    if (!canSeek()) return;
    if (e.button !== undefined && e.pointerType === 'mouse' && e.button !== 0) return;
    e.preventDefault();
    try { els.seek.setPointerCapture(e.pointerId); } catch (_) { /* ignore */ }
    state.scrubbing = true;
    els.seek.classList.add('is-scrubbing');
    renderScrub(ratioFromPointer(e));
    revealControls(true);
  }

  function moveScrub(e) {
    if (!state.scrubbing) return;
    e.preventDefault();
    renderScrub(ratioFromPointer(e));
  }

  function finishScrub(e, commit) {
    if (!state.scrubbing) return;
    const ratio = e && typeof e.clientX === 'number' ? ratioFromPointer(e) : state.scrubRatio;
    state.scrubbing = false;
    els.seek.classList.remove('is-scrubbing');
    els.seekTip.hidden = true;
    try {
      if (e && els.seek.hasPointerCapture && els.seek.hasPointerCapture(e.pointerId)) els.seek.releasePointerCapture(e.pointerId);
    } catch (_) { /* ignore */ }
    if (commit && canSeek()) {
      const duration = playbackDuration();
      const target = clamp(ratio * duration, 0, Math.max(0, duration - 0.08));
      performSeek(target);
    } else {
      updateProgress();
    }
    revealControls(true);
  }

  function performSeek(target) {
    if (!Number.isFinite(target)) return;
    if (state.nativePlayer) {
      const api = nativeApi();
      if (api) { try { api.seek(Math.round(target * 1000)); } catch (_) {} }
      state.nativePosition = target;
      state.nativeLastPos = target;
      state.nativeStallTicks = 0;
      state.nativeEnded = false;
      if (state.mode === 'paused' || state.mode === 'ended' || state.mode === 'ready') {
        setStageState('playing');
        els.stage.dataset.playing = 'true';
        els.playBtn.setAttribute('aria-label', '暂停');
      }
    } else {
      const v = els.video;
      try { v.currentTime = target; } catch (_) { /* ignore */ }
    }
    els.curTime.textContent = formatTime(target);
    updateProgress();
    revealControls(true);
  }

  function onSeekKey(e) {
    if (!canSeek()) return;
    const duration = playbackDuration();
    const now = currentPlaybackTime();
    let target = null;
    if (e.key === 'ArrowLeft' || e.key === 'ArrowDown') target = now - 5;
    else if (e.key === 'ArrowRight' || e.key === 'ArrowUp') target = now + 5;
    else if (e.key === 'Home') target = 0;
    else if (e.key === 'End') target = duration - 0.1;
    else if (e.key === 'PageUp') target = now + 30;
    else if (e.key === 'PageDown') target = now - 30;
    if (target === null) return;
    e.preventDefault();
    performSeek(clamp(target, 0, Math.max(0, duration - 0.08)));
  }

  // ----------------------------------------------------------------- fullscreen
  // v3.29：统一走 CSS 固定全屏 + 原生沉浸式（隐标题栏/系统栏并横屏）。
  // 不再依赖 WebView 的 requestFullscreen / onShowCustomView：嵌入 iframe 与普通 video
  // 共用同一条路径，彻底避免抖音嵌入播放器「只能小窗、点全屏无反应」。
  function nativeBridge() { return window.DuplayerNative || null; }
  function setNativeFullscreen(on) {
    const b = nativeBridge();
    if (!b) return;
    try {
      if (typeof b.setCssFullscreen === 'function') b.setCssFullscreen(!!on);
      else if (on) b.enterFullscreen(); else b.exitFullscreen();
    } catch (_) { /* 桥不可用时仍可用 CSS 全屏 */ }
  }
  function cssFullscreen(on) {
    const next = !!on;
    els.stage.classList.toggle('is-native-fullscreen', next);
    document.body.classList.toggle('is-native-fs', next);
    setNativeFullscreen(next);
    els.fsLabel.textContent = next ? '退出' : '全屏';
    els.fsBtn.setAttribute('aria-label', next ? '退出全屏' : '全屏');
    if (els.embedNote) els.embedNote.hidden = next || !state.session || state.session.kind !== 'embed';
    // v3.36：全屏切换后原生视频层必须重新对齐到新的舞台矩形（全屏=整个视口）
    scheduleNativeBounds(true);
    if (state.nativePlayer) requestNativeBounds();
    revealControls(false);
  }
  function exitNativeFullscreenIfNeeded() {
    if (els.stage && els.stage.classList.contains('is-native-fullscreen')) cssFullscreen(false);
  }
  // 供原生返回键 / Media3 控制器全屏按钮调用
  window.DuplayerNativeExit = () => cssFullscreen(false);
  window.DuplayerToggleFullscreen = () => { toggleFullscreen(); };

  async function toggleFullscreen() {
    const fsEl = document.fullscreenElement || document.webkitFullscreenElement;
    const cssOn = els.stage.classList.contains('is-native-fullscreen');
    if (fsEl) {
      try {
        if (document.exitFullscreen) await document.exitFullscreen();
        else if (document.webkitExitFullscreen) document.webkitExitFullscreen();
      } catch (_) { /* ignore */ }
    }
    cssFullscreen(!cssOn);
  }

  function onFullscreenChange() {
    const fs = !!(document.fullscreenElement || document.webkitFullscreenElement);
    const active = fs || els.stage.classList.contains('is-native-fullscreen');
    els.fsLabel.textContent = active ? '退出' : '全屏';
    els.fsBtn.setAttribute('aria-label', active ? '退出全屏' : '全屏');
    if (!fs && !els.stage.classList.contains('is-native-fullscreen') && screen.orientation && screen.orientation.unlock) {
      try { screen.orientation.unlock(); } catch (_) { /* ignore */ }
    }
    revealControls(false);
  }

  // --------------------------------------------------------------------- wiring
  function wireEvents() {
    els.statusPill.addEventListener('click', () => checkHealth(true));
    if (els.galleryPrevBtn) els.galleryPrevBtn.addEventListener('click', () => showGallerySlide(state.galleryIndex - 1));
    if (els.galleryNextBtn) els.galleryNextBtn.addEventListener('click', () => showGallerySlide(state.galleryIndex + 1));
    if (els.galleryLiveBtn) els.galleryLiveBtn.addEventListener('click', toggleGalleryLive);
    if (els.galleryBgmBtn) els.galleryBgmBtn.addEventListener('click', toggleGalleryBgm);
    if (els.galleryFsBtn) els.galleryFsBtn.addEventListener('click', toggleFullscreen);
    if (els.galleryViewport) {
      let touchX = 0;
      els.galleryViewport.addEventListener('touchstart', (e) => {
        if (e.touches && e.touches.length === 1) touchX = e.touches[0].clientX;
      }, { passive: true });
      els.galleryViewport.addEventListener('touchend', (e) => {
        if (!touchX || !e.changedTouches || !e.changedTouches.length) return;
        const dx = e.changedTouches[0].clientX - touchX;
        touchX = 0;
        if (Math.abs(dx) > 45 && state.galleryItems.length > 1) {
          showGallerySlide(state.galleryIndex + (dx < 0 ? 1 : -1));
        }
      }, { passive: true });
    }
    if (els.checkUpdateBtn) els.checkUpdateBtn.addEventListener('click', checkUpdate);
    if (els.doUpdateBtn) els.doUpdateBtn.addEventListener('click', doUpdate);
    if (els.proxyToggleBtn && els.proxyPanel) {
      els.proxyToggleBtn.addEventListener('click', () => {
        els.proxyPanel.hidden = !els.proxyPanel.hidden;
        if (!els.proxyPanel.hidden) loadProxyConfig();
      });
    }
    if (els.proxyMode) {
      els.proxyMode.addEventListener('change', () => {
        if (els.proxyCustomRow) els.proxyCustomRow.style.display = (els.proxyMode.value === 'direct') ? 'none' : '';
      });
    }
    if (els.proxySaveBtn) els.proxySaveBtn.addEventListener('click', saveProxyConfig);
    if (els.proxyTestBtn) els.proxyTestBtn.addEventListener('click', testProxyConfig);
    if (els.biliLoginBtn) els.biliLoginBtn.addEventListener('click', openBiliLogin);
    if (els.biliLoginBtn2) els.biliLoginBtn2.addEventListener('click', openBiliLogin);
    if (els.biliLogoutBtn) els.biliLogoutBtn.addEventListener('click', logoutBili);
    if (els.cookieSaveBtn) els.cookieSaveBtn.addEventListener('click', saveSiteCookies);
    if (els.cookieClearBtn) els.cookieClearBtn.addEventListener('click', clearSiteCookies);
    if (els.githubBtn) els.githubBtn.addEventListener('click', () => {
      const b = nativeBridge();
      if (b && typeof b.openGithub === 'function') {
        try { b.openGithub(); return; } catch (_) { /* fall through */ }
      }
      try { window.open('https://github.com/yt-dlp/yt-dlp', '_blank', 'noopener'); }
      catch (_) { toast('GitHub：github.com/yt-dlp/yt-dlp', 3600); }
    });

    els.urlInput.addEventListener('input', () => {
      if (els.inputHint.classList.contains('is-error')) clearInputError();
      if (!els.clipHint || els.clipHint.hidden) return;
      const u = readClipboardLink();
      if (u && u === els.urlInput.value.trim()) hideClipHint();
    });

    els.resolveForm.addEventListener('submit', (e) => {
      e.preventDefault();
      const url = extractLocalUrl(els.urlInput.value);
      if (!url) {
        setInputError('没有找到链接，请粘贴完整的视频地址');
        els.urlInput.focus();
        return;
      }
      els.urlInput.value = url;
      startParse(url, { part: null });
    });

    els.pasteBtn.addEventListener('click', async () => {
      try {
        const text = await readClipboardAny();
        if (!text || !text.trim()) {
          toast('剪贴板是空的');
          return;
        }
        els.urlInput.value = text.trim();
        clearInputError();
        hideClipHint();
        els.urlInput.focus();
        toast('已粘贴，点击「解析并播放」');
      } catch (_) {
        els.urlInput.focus();
        toast('无法读取剪贴板，请长按输入框粘贴');
      }
    });

    els.sampleList.addEventListener('click', (e) => {
      const chip = e.target.closest('.sample-chip');
      if (!chip) return;
      const url = SAMPLES[chip.dataset.sample];
      if (!url) return;
      els.urlInput.value = url;
      clearInputError();
      startParse(url, { part: null });
    });

    els.cancelParseBtn.addEventListener('click', cancelParse);
    els.errorRetry.addEventListener('click', retryPlayback);
    els.errorReparse.addEventListener('click', reparseCurrent);
    els.errorClose.addEventListener('click', () => {
      resetStageToIdle();
      toast('播放器已关闭');
    });

    els.clearHistory.addEventListener('click', () => {
      saveHistory([]);
      renderHistory();
      toast('已清空放映记录');
    });

    // controls
    els.centerPlayBtn.addEventListener('click', () => {
      if (!state.session || state.session.kind === 'embed') return;
      const v = els.video;
      if (state.nativePlayer) {
        if (state.nativeEnded) {
          setStageState('ready');
          hideCenter();
          startNativeVariant(state.variant, 0, true);
        } else {
          hideCenter();
          const api = nativeApi();
          if (api) api.resume();
        }
        revealControls(false);
        return;
      }
      if (v.ended) {
        try { v.currentTime = 0; } catch (_) { /* ignore */ }
      }
      tryPlay();
      revealControls(false);
    });
    els.playBtn.addEventListener('click', togglePlayback);
    els.muteBtn.addEventListener('click', () => {
      const v = els.video;
      v.muted = !v.muted;
      if (!v.muted && v.volume === 0) v.volume = 1;
      if (state.nativePlayer) {
        const api = nativeApi();
        if (api) { try { api.setMuted(!!v.muted); } catch (_) {} }
      }
      updateMuteUI();
      revealControls(true);
    });
    els.fsBtn.addEventListener('click', toggleFullscreen);
    document.addEventListener('fullscreenchange', onFullscreenChange);
    document.addEventListener('webkitfullscreenchange', onFullscreenChange);

    // seek: pointer + keyboard
    els.seek.addEventListener('pointerdown', startScrub);
    els.seek.addEventListener('pointermove', moveScrub);
    els.seek.addEventListener('pointerup', (e) => finishScrub(e, true));
    els.seek.addEventListener('pointercancel', (e) => finishScrub(e, true));
    els.seek.addEventListener('lostpointercapture', () => {
      if (state.scrubbing) finishScrub(null, true);
    });
    els.seek.addEventListener('keydown', onSeekKey);

    // stage tap / pointer wake controls
    els.stage.addEventListener('pointerdown', (e) => {
      if (e.target.closest('.stage-controls, .stage-error, .stage-loading, .embed-frame, iframe, button')) return;
      if (state.mode === 'playing' || state.mode === 'paused' || state.mode === 'ready') revealControls(false);
    });
    els.stage.addEventListener('pointermove', (e) => {
      if (e.pointerType === 'mouse' && state.mode === 'playing') revealControls(false);
    });

    // video events (bound once)
    const v = els.video;
    v.addEventListener('loadedmetadata', onLoadedMetadata);
    v.addEventListener('durationchange', () => {
      if (!state.session || state.session.kind === 'embed') return;
      const d = Number.isFinite(v.duration) && v.duration > 0 ? v.duration : 0;
      els.durTime.textContent = d > 0 ? formatTime(d) : '--:--';
      updateProgress();
    });
    v.addEventListener('canplay', onCanPlay);
    v.addEventListener('playing', onPlaying);
    v.addEventListener('play', () => {
      els.stage.dataset.playing = 'true';
      els.playBtn.setAttribute('aria-label', '暂停');
      hideCenter();
      startTick();
    });
    v.addEventListener('pause', onPause);
    v.addEventListener('ended', onEnded);
    v.addEventListener('waiting', onWaiting);
    v.addEventListener('stalled', () => {
      if (state.mode === 'playing') armWaiting(1400);
    });
    v.addEventListener('seeking', onSeeking);
    v.addEventListener('seeked', onSeeked);
    v.addEventListener('timeupdate', () => {
      if (!state.scrubbing) updateProgress();
    });
    v.addEventListener('progress', () => {
      if (!state.scrubbing) updateProgress();
    });
    v.addEventListener('error', onVideoError);
    v.addEventListener('volumechange', onVolumeChange);
    v.addEventListener('click', () => {
      if (state.mode === 'playing' || state.mode === 'ready' || state.mode === 'paused') revealControls(false);
    });

    window.addEventListener('online', () => checkHealth(false));
    window.addEventListener('offline', () => setStatus('offline', '手机离线'));
    // v3.36：窗口尺寸 / 方向 / 全屏 / 滚动时持续对齐原生视频层，避免全屏后仍停留在小矩形
    window.addEventListener('resize', () => { if (state.nativePlayer) scheduleNativeBounds(true); });
    window.addEventListener('orientationchange', () => {
      if (!state.nativePlayer) return;
      scheduleNativeBounds(true);
      setTimeout(() => { if (state.nativePlayer) scheduleNativeBounds(true); }, 420);
    });
    if (window.visualViewport) {
      window.visualViewport.addEventListener('resize', () => { if (state.nativePlayer) requestNativeBounds(); });
    }
    window.addEventListener('scroll', () => { if (state.nativePlayer) requestNativeBounds(); }, { passive: true });
    document.addEventListener('fullscreenchange', () => { if (state.nativePlayer) scheduleNativeBounds(true); });
    document.addEventListener('webkitfullscreenchange', () => { if (state.nativePlayer) scheduleNativeBounds(true); });
    document.addEventListener('visibilitychange', () => {
    if (document.hidden) releaseGalleryOnLeave();
      if (!document.hidden) { updateProgress(); if (state.nativePlayer) scheduleNativeBounds(true); }
    });
    window.addEventListener('pagehide', () => {
      if (state.session) {
        try {
          fetch(`/api/sessions/${encodeURIComponent(state.session.session_id)}`, { method: 'DELETE', keepalive: true }).catch(() => {});
        } catch (_) { /* ignore */ }
      }
    });
  }

  function initUrlParam() {
    try {
      const params = new URLSearchParams(window.location.search);
      const prefill = params.get('url');
      if (prefill) {
        els.urlInput.value = prefill;
        clearInputError();
      }
    } catch (_) { /* ignore */ }
  }

  // ------------------------------------------------- v3.29 剪贴板自动检测 + 一键解析
  // 只通过原生桥在本机读取剪贴板并提取链接，不做任何网络上传。
  const clipState = { last: '', ignored: '', pending: '' };
  function readClipboardNative() {
    try {
      const b = nativeBridge();
      if (!b || typeof b.clipboardText !== 'function') return '';
      return String(b.clipboardText() || '');
    } catch (_) { return ''; }
  }
  function readClipboardLink() {
    try {
      const b = nativeBridge();
      if (b && typeof b.clipboardLink === 'function') {
        const u = String(b.clipboardLink() || '');
        if (/^https?:\/\//i.test(u)) return u;
      }
      const text = readClipboardNative();
      return text ? (extractLocalUrl(text) || '') : '';
    } catch (_) { return ''; }
  }
  async function readClipboardAny() {
    const nativeText = readClipboardNative();
    if (nativeText.trim()) return nativeText;
    if (navigator.clipboard && navigator.clipboard.readText) {
      try { return await navigator.clipboard.readText(); } catch (_) { /* WebView 可能拒绝，交给下方提示 */ }
    }
    return '';
  }
  function hideClipHint() { if (els.clipHint) els.clipHint.hidden = true; }
  function checkClipboard(force = false) {
    if (!els.clipHint || !els.clipResolveBtn || !els.clipCloseBtn || document.hidden) return;
    const u = readClipboardLink();
    if (!u) { clipState.last = ''; hideClipHint(); return; }
    // 用户点过忽略的链接不再反复打扰；除非剪贴板换成了新链接
    if (u === clipState.ignored) { hideClipHint(); return; }
    if (u === els.urlInput.value.trim()) { hideClipHint(); return; }
    if (!force && u === clipState.last && !els.clipHint.hidden) return;
    clipState.last = u;
    clipState.pending = u;
    els.clipHintUrl.textContent = u;
    els.clipHint.hidden = false;
  }
  function wireClipboard() {
    if (!els.clipHint || !els.clipResolveBtn || !els.clipCloseBtn) return;
    window.DuplayerClipboardCheck = (force) => checkClipboard(!!force);
    els.clipResolveBtn.addEventListener('click', () => {
      const u = clipState.pending || readClipboardLink();
      hideClipHint();
      if (!u) return;
      els.urlInput.value = u;
      clearInputError();
      startParse(u, { part: null });
    });
    els.clipCloseBtn.addEventListener('click', () => {
      clipState.ignored = clipState.pending || readClipboardLink();
      hideClipHint();
    });
    // Android 10+ 只允许前台 App 读剪贴板：回到前台 / 重新获得焦点 / 页面显示时立刻检测；
    // 原生 onPageFinished 与 onWindowFocusChanged 也会调用 DuplayerClipboardCheck(true)。
    const kick = (force = true) => setTimeout(() => checkClipboard(force), 180);
    document.addEventListener('visibilitychange', () => {
    if (document.hidden) releaseGalleryOnLeave(); if (!document.hidden) kick(true); });
    window.addEventListener('focus', () => kick(true));
    window.addEventListener('pageshow', () => kick(true));
    [180, 650, 1200].forEach((ms) => setTimeout(() => checkClipboard(true), ms));
    setInterval(() => { if (!document.hidden) checkClipboard(false); }, 1500);
  }

  function registerServiceWorker() {
    if (!('serviceWorker' in navigator)) return;
    const secure = window.isSecureContext || location.protocol === 'https:' || ['localhost', '127.0.0.1'].includes(location.hostname);
    if (!secure) return;
    window.addEventListener('load', () => {
      navigator.serviceWorker.register('/sw.js').catch(() => {});
    });
  }

  function init() {
    initTheme();
    wireEvents();
    wireClipboard();
    if (els.embedExpandBtn) els.embedExpandBtn.addEventListener('click', () => toggleFullscreen());
    renderHistory();
    initUrlParam();
    updateMuteUI();
    resetStageToIdle();
    engineStatus();
    loadProxyConfig();
    loadBiliStatus();
    checkHealth(false);
    state.healthTimer = setInterval(() => {
      if (!document.hidden) checkHealth(false);
    }, 45000);
    registerServiceWorker();
  }

  if (document.readyState === 'loading') document.addEventListener('DOMContentLoaded', init);
  else init();
})();
