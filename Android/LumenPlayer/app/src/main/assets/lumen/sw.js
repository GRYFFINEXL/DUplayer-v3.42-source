/* Duplayer 在线视频解析播放器 service worker: app shell.
 * v3.29：入口页与 app.js/app.css 改为网络优先，确保 APK 更新后立即拿到新脚本；
 * 字体/图标/hls.min.js 等大文件继续缓存优先。媒体与 API 始终直连本地服务。 */
const CACHE = 'duplayer-shell-v3.31';
const SHELL = [
  '/',
  '/static/app.css',
  '/static/app.js',
  '/static/vendor/hls.min.js',
  '/static/fonts/noto-serif-sc-900-subset.woff2',
  '/static/fonts/instrument-serif-normal.woff2',
  '/static/fonts/instrument-serif-italic.woff2',
  '/static/icons/favicon.svg',
  '/static/icons/icon-192.png',
  '/static/icons/icon-512.png',
  '/manifest.webmanifest',
];
const NETWORK_FIRST = new Set(['/', '/static/app.js', '/static/app.css']);

self.addEventListener('install', (event) => {
  event.waitUntil(
    caches.open(CACHE).then((cache) => cache.addAll(SHELL)).then(() => self.skipWaiting())
  );
});

self.addEventListener('activate', (event) => {
  event.waitUntil(
    caches.keys()
      .then((keys) => Promise.all(keys.filter((k) => k !== CACHE).map((k) => caches.delete(k))))
      .then(() => self.clients.claim())
  );
});

function store(url, res) {
  if (!res || !res.ok) return res;
  const copy = res.clone();
  caches.open(CACHE).then((cache) => cache.put(url, copy)).catch(() => {});
  return res;
}

self.addEventListener('fetch', (event) => {
  const request = event.request;
  if (request.method !== 'GET') return;
  const url = new URL(request.url);
  if (url.origin !== self.location.origin) return;
  if (url.pathname.startsWith('/api/') || url.pathname === '/sw.js') return;

  const isNav = request.mode === 'navigate' || url.pathname === '/';
  if (isNav || NETWORK_FIRST.has(url.pathname)) {
    event.respondWith(
      fetch(request).then((res) => {
        store(isNav ? '/' : url.pathname, res);
        return res;
      }).catch(async () => {
        const cached = await caches.match(isNav ? '/' : url.pathname);
        return cached || caches.match('/');
      })
    );
    return;
  }

  if (url.pathname.startsWith('/static/')) {
    event.respondWith(
      caches.match(request).then((cached) => {
        const network = fetch(request).then((res) => store(request, res)).catch(() => cached);
        return cached || network;
      })
    );
  }
});