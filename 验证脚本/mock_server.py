#!/usr/bin/env python3
"""模拟 DuPlayer 本地解析服务，用于前端无头浏览器回归。"""
import json
import os
import re
import sys
import time
from http.server import ThreadingHTTPServer, SimpleHTTPRequestHandler

SITE = os.path.join(os.path.dirname(os.path.abspath(__file__)), 'site')
PORT = int(sys.argv[1]) if len(sys.argv) > 1 else 18888
SESSION = 'testsess12345678'


class H(SimpleHTTPRequestHandler):
    def __init__(self, *a, **kw):
        super().__init__(*a, directory=SITE, **kw)

    def log_message(self, fmt, *args):
        pass

    def send_json(self, obj, code=200):
        b = json.dumps(obj, ensure_ascii=False).encode()
        self.send_response(code)
        self.send_header('Content-Type', 'application/json; charset=utf-8')
        self.send_header('Content-Length', str(len(b)))
        self.send_header('Cache-Control', 'no-store')
        self.end_headers()
        self.wfile.write(b)

    def do_GET(self):
        p = self.path.split('?')[0]
        if p == '/api/health':
            return self.send_json({'ok': True, 'version': '3.26-duplayer',
                                   'yt_dlp': '2026.12.12', 'sites': 1356,
                                   'sessions': 1, 'cache_entries': 1,
                                   'time': int(time.time())})
        if p == '/api/yt-dlp/status':
            return self.send_json({'ok': True, 'installed': '2026.12.12',
                                   'latest': '2026.12.12', 'has_update': False,
                                   'baseline': '2026.12.12', 'sites': 1356,
                                   'engine': 'yt-dlp/2026.12.12 + native'})
        if p == '/api/yt-dlp/check':
            return self.send_json({'ok': True, 'installed': '2026.12.12',
                                   'latest': '2026.12.12', 'has_update': False,
                                   'sites': 1356, 'source': 'github-release'})
        if p == '/api/yt-dlp/update':
            return self.send_json({'ok': True, 'installed': '2026.12.12',
                                   'previous': '2026.12.12', 'latest': '2026.12.12',
                                   'sites': 1356, 'rules': True, 'bundle': True,
                                   'has_update': False,
                                   'message': '已更新到 yt-dlp 2026.12.12：站点规则与发行包均已落地'})
        if p == '/api/yt-dlp/sites':
            return self.send_json({'ok': True, 'count': 1356, 'sites': []})
        if re.match(r'^/api/sessions/[^/]+/stats$', p):
            return self.send_json({'bytes_total': 1048576, 'speed_bps': 2359296,
                                   'active': True, 'expires_in': 7200})
        if p.startswith('/api/stream/'):
            # 让 <video> 拿到一个合法的短 mp4，保证播放链路能真实跑通
            self.path = '/sample.mp4'
            return super().do_GET()
        if p.startswith('/share/video/'):
            base = 'http://127.0.0.1:%d' % PORT
            html = ('<html><head><title>抖音分享页测试</title>'
                    '<meta property="og:title" content="抖音分享页测试视频"></head><body>'
                    '<script>window._ROUTER_DATA={"loaderData":{"video_(id)/page":{"videoInfoRes":'
                    '{"item_list":[{"video":{"play_addr":{"url_list":["' + base + '/v1080.mp4","'
                    + base + '/v1080b.mp4"]}},"bit_rate_list":['
                    '{"play_addr":{"url_list":["' + base + '/v720.mp4"]}},'
                    '{"play_addr":{"url_list":["' + base + '/v480.mp4"]}}]}}}}]}}}};</script>'
                    '</body></html>')
            b = html.encode()
            self.send_response(200)
            self.send_header('Content-Type', 'text/html; charset=utf-8')
            self.send_header('Content-Length', str(len(b)))
            self.end_headers()
            self.wfile.write(b)
            return
        if p == '/embedpage':
            b = b'<html><body style="background:#111;color:#fff">MOCK EMBED PLAYER</body></html>'
            self.send_response(200)
            self.send_header('Content-Type', 'text/html; charset=utf-8')
            self.send_header('Content-Length', str(len(b)))
            self.end_headers()
            self.wfile.write(b)
            return
        if p == '/testpage':
            base = f'http://127.0.0.1:{PORT}'
            html = ('<html><head><title>JVM 解析测试页</title>'
                    '<meta property="og:title" content="JVM 解析测试页">'
                    f'<meta property="og:image" content="{base}/cover.jpg"></head><body>'
                    f'<video src="{base}/v1080.mp4"></video>'
                    f'<script>window.__STATE__={{"play_addr":"{base}/v720.mp4",'
                    f'"video_url":"{base}/v480.mp4",'
                    f'"m3u8":"{base}/live.m3u8"}};</script></body></html>')
            b = html.encode()
            self.send_response(200)
            self.send_header('Content-Type', 'text/html; charset=utf-8')
            self.send_header('Content-Length', str(len(b)))
            self.end_headers()
            self.wfile.write(b)
            return
        return super().do_GET()

    def do_HEAD(self):
        p = self.path.split('?')[0]
        if p.startswith('/api/stream/') or p == '/sample.mp4':
            self.send_response(200)
            self.send_header('Content-Type', 'video/mp4')
            self.send_header('Content-Length', '48025')
            self.send_header('Accept-Ranges', 'bytes')
            self.end_headers()
        else:
            self.send_response(404)
            self.end_headers()

    def do_POST(self):
        p = self.path.split('?')[0]
        if p != '/api/parse':
            return self.send_json({'ok': False, 'code': 'NOT_FOUND'}, 404)
        n = int(self.headers.get('Content-Length', 0))
        body = json.loads(self.rfile.read(n) or b'{}')
        url = body.get('url', '')
        if not url.startswith('http'):
            return self.send_json({'ok': False, 'code': 'BAD_INPUT',
                                   'title': '这个链接看起来不对', 'text': '检查链接后重试'}, 400)
        if 'embed' in url:
            return self.send_json({
                'ok': True, 'session_id': SESSION, 'url': url,
                'source': 'douyin', 'source_label': '抖音',
                'title': '嵌入播放器回归测试', 'author': '', 'cover': None,
                'duration': 0, 'width': 1080, 'height': 1920,
                'orientation': 'portrait', 'kind': 'embed', 'engine': 'embed',
                'variants': [], 'embed_url': 'http://127.0.0.1:%d/embedpage' % PORT,
                'parts': [], 'selected_part': None, 'expires_in': 7200,
                'parse_ms': 80, 'cache_hit': False, 'hud': False,
            })
        variants = [
            {'id': 'v1', 'label': '1080P 高清', 'quality': '1080P 高清',
             'width': 1920, 'height': 1080, 'mime': 'video/mp4', 'kind': 'binary',
             'size': 104857600, 'bitrate': 0, 'url': '/api/stream/t1'},
            {'id': 'v2', 'label': '720P 高清', 'quality': '720P 高清',
             'width': 1280, 'height': 720, 'mime': 'video/mp4', 'kind': 'binary',
             'size': 52428800, 'bitrate': 0, 'url': '/api/stream/t2'},
            {'id': 'v3', 'label': '480P 清晰', 'quality': '480P 清晰',
             'width': 852, 'height': 480, 'mime': 'video/mp4', 'kind': 'binary',
             'size': 26214400, 'bitrate': 0, 'url': '/api/stream/t3'},
            {'id': 'v4', 'label': '360P 流畅', 'quality': '360P 流畅',
             'width': 640, 'height': 360, 'mime': 'video/mp4', 'kind': 'binary',
             'size': 13107200, 'bitrate': 0, 'url': '/api/stream/t4'},
        ]
        return self.send_json({
            'ok': True, 'session_id': SESSION, 'url': url,
            'source': 'bilibili', 'source_label': '哔哩哔哩',
            'title': '前端回归测试视频 · 多档画质', 'author': 'Duplayer QA',
            'cover': None, 'duration': 3600, 'width': 1920, 'height': 1080,
            'orientation': 'landscape', 'kind': 'video', 'engine': 'native',
            'variants': variants, 'embed_url': None,
            'parts': [{'index': i, 'title': f'P{i}'} for i in (1, 2, 3)],
            'selected_part': 1, 'expires_in': 7200, 'parse_ms': 120,
            'cache_hit': False, 'hud': True,
        })

    def do_DELETE(self):
        self.send_response(204)
        self.end_headers()


if __name__ == '__main__':
    ThreadingHTTPServer(('127.0.0.1', PORT), H).serve_forever()
