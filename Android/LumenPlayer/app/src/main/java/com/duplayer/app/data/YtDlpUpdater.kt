package com.duplayer.app.data

import android.content.Context
import android.util.Log
import org.json.JSONObject
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * v3.30：yt-dlp 真实版本同步与自动更新器。
 *
 * 改进点：
 *  - 所有 GitHub / PyPI 网络请求统一经由 NetworkProxy，代理环境下同样稳定检查与下载更新；
 *  - 支持启动后静默自动更新（默认开启、24 小时节流），发现 GitHub 新版自动下载、SHA-256 校验并原子替换；
 *  - PyPI wheel 兜底重建 zipapp 时下载版本匹配的 yt-dlp-ejs，并校验 SHA-256；
 *  - 增强 `isKnownSite` 域名主段匹配，覆盖 yt-dlp 上千个支持站点。
 */
object YtDlpUpdater {

    private const val TAG = "DuYtDlpUpdater"

    /** APK 内置的官方 yt-dlp（res/raw/ytdlp 已内置 2026.12.12）。 */
    const val BASELINE_VERSION = YtDlpEngine.BASELINE_VERSION
    private const val OWNER = "yt-dlp/yt-dlp"
    private const val UA = "DuPlayer/3.31 (Android; +https://github.com/yt-dlp/yt-dlp)"
    const val GITHUB_URL = "https://github.com/$OWNER"

    private const val API_LATEST = "https://api.github.com/repos/$OWNER/releases/latest"
    private const val WEB_LATEST = "https://github.com/$OWNER/releases/latest"
    private const val VERSION_PY =
        "https://raw.githubusercontent.com/$OWNER/master/yt_dlp/version.py"
    private const val SITES_MD =
        "https://raw.githubusercontent.com/$OWNER/master/supportedsites.md"
    private const val SITES_MD_TAG =
        "https://raw.githubusercontent.com/$OWNER/%s/supportedsites.md"
    private const val PYPI_JSON = "https://pypi.org/pypi/yt-dlp/json"
    private const val PYPI_VERSION = "https://pypi.org/pypi/yt-dlp/%s/json"
    private const val PYPI_EJS_VERSION = "https://pypi.org/pypi/yt-dlp-ejs/%s/json"
    private const val RELEASE_ASSET = "https://github.com/$OWNER/releases/download/%s/yt-dlp"
    private const val RELEASE_SHA256 = "https://github.com/$OWNER/releases/download/%s/SHA2-256SUMS"

    private const val CHECK_TTL = 10 * 60 * 1000L
    private const val AUTO_UPDATE_INTERVAL_MS = 24L * 60 * 60 * 1000

    @Volatile private var siteCache: Set<String>? = null
    @Volatile private var lastCheck: Pair<Long, String>? = null
    @Volatile private var lastSource: String? = null
    private val autoUpdateScheduled = AtomicBoolean(false)
    private val autoExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "duplayer-ytdlp-autoupdate").apply { isDaemon = true }
    }

    private fun dir(ctx: Context): File =
        File(ctx.applicationContext.filesDir, "ytdlp").apply { mkdirs() }

    private fun stateFile(ctx: Context) = File(dir(ctx), "current.json")
    private fun sitesFile(ctx: Context) = File(dir(ctx), "supportedsites.txt")

    fun readStateVersion(ctx: Context): String? = try {
        JSONObject(stateFile(ctx).readText()).optString("version")
            .takeIf { it.isNotBlank() && Regex("""\d+\.\d+""").containsMatchIn(it) }
    } catch (_: Throwable) { null }

    private fun readState(ctx: Context): JSONObject =
        runCatching { JSONObject(stateFile(ctx).readText()) }.getOrElse { JSONObject() }

    private fun writeState(ctx: Context, state: JSONObject) {
        runCatching { stateFile(ctx).writeText(state.toString()) }
    }

    // ------------------------------------------------------------------ HTTP（经由 NetworkProxy）
    private fun get(
        ctx: Context?,
        url: String,
        follow: Boolean = true,
        bytes: Int = 512 * 1024,
        connectMs: Int = 10_000,
        readMs: Int = 16_000
    ): Pair<Int, String>? = try {
        val c = NetworkProxy.openConnection(ctx, url)
        c.connectTimeout = connectMs
        c.readTimeout = readMs
        c.instanceFollowRedirects = follow
        c.setRequestProperty("User-Agent", UA)
        c.setRequestProperty("Accept", "application/json,text/plain,text/html,*/*")
        val code = c.responseCode
        val loc = c.getHeaderField("Location")
        val stream = if (code in 200..299) c.inputStream else c.errorStream
        val buf = java.io.ByteArrayOutputStream()
        stream?.use { input ->
            val tmp = ByteArray(8192)
            var read = 0
            while (read < bytes) {
                val n = input.read(tmp, 0, minOf(tmp.size, bytes - read))
                if (n <= 0) break
                buf.write(tmp, 0, n); read += n
            }
        }
        val text = String(buf.toByteArray(), Charsets.UTF_8)
        c.disconnect()
        code to (if (!follow && !loc.isNullOrBlank()) loc else text)
    } catch (_: Throwable) { null }

    private fun download(ctx: Context?, url: String, out: File, maxBytes: Long = 24 * 1024 * 1024): Boolean {
        return try {
            var current = url
            var hops = 0
            var conn = NetworkProxy.openConnection(ctx, current)
            while (hops < 6) {
                conn.connectTimeout = 15_000
                conn.readTimeout = 45_000
                conn.instanceFollowRedirects = false
                conn.setRequestProperty("User-Agent", UA)
                conn.setRequestProperty("Accept", "application/octet-stream,*/*")
                val code = conn.responseCode
                if (code in 301..308) {
                    val loc = conn.getHeaderField("Location")
                    conn.disconnect()
                    if (loc.isNullOrBlank()) return false
                    current = LumenExtractors.absolutize(current, loc)
                    conn = NetworkProxy.openConnection(ctx, current)
                    hops++
                    continue
                }
                if (code !in 200..299) {
                    conn.disconnect()
                    return false
                }
                var total = 0L
                conn.inputStream.use { input ->
                    out.outputStream().use { o ->
                        val buf = ByteArray(64 * 1024)
                        while (total < maxBytes) {
                            val n = input.read(buf)
                            if (n <= 0) break
                            o.write(buf, 0, n); total += n
                        }
                    }
                }
                conn.disconnect()
                // 达到上限视为被截断，按失败处理
                return total >= 1024 && total < maxBytes
            }
            false
        } catch (_: Throwable) {
            runCatching { out.delete() }
            false
        }
    }

    // ------------------------------------------------------------------ 版本比较 / 探测
    private fun normTag(raw: String): String =
        raw.trim().removePrefix("v").trimEnd('/').let {
            Regex("""^\d{4}\.\d{1,2}\.\d{1,2}(?:\.\d+)*""").find(it)?.value ?: it
        }

    fun compareVersions(a: String, b: String): Int {
        val x = a.split('.').mapNotNull { it.toLongOrNull() }
        val y = b.split('.').mapNotNull { it.toLongOrNull() }
        for (i in 0 until maxOf(x.size, y.size)) {
            val p = x.getOrElse(i) { 0L }; val q = y.getOrElse(i) { 0L }
            if (p != q) return p.compareTo(q)
        }
        return 0
    }

    fun isNewer(a: String, b: String): Boolean = compareVersions(a, b) > 0

    /** @return Pair(版本号, 来源) */
    fun latestVersion(ctx: Context? = null, force: Boolean = false): Pair<String, String>? {
        if (!force) lastCheck?.let { (at, v) ->
            if (System.currentTimeMillis() - at < CHECK_TTL && v.isNotBlank()) {
                return v to (lastSource ?: "cache")
            }
        }
        val found = ArrayList<Pair<String, String>>()
        // 1) releases/latest 的 302 Location（无 API 限流，最可靠）
        get(ctx, WEB_LATEST, follow = false, bytes = 4096)?.let { (_, loc) ->
            val hit = Regex("""/releases/tag/([^/?#\s]+)""").find(loc)?.groupValues?.getOrNull(1)
            if (!hit.isNullOrBlank()) found.add(normTag(hit) to "github-release")
        }
        // 2) GitHub REST API
        if (found.isEmpty()) get(ctx, API_LATEST, bytes = 256 * 1024)?.let { (code, body) ->
            if (code in 200..299) runCatching {
                val tag = normTag(JSONObject(body).optString("tag_name"))
                if (tag.isNotBlank() && Regex("""^\d{4}\.""").containsMatchIn(tag)) {
                    found.add(tag to "github-api")
                }
            }
        }
        // 3) PyPI（可下载 wheel 兜底）
        get(ctx, PYPI_JSON, bytes = 4 * 1024 * 1024)?.let { (code, body) ->
            if (code in 200..299) runCatching {
                JSONObject(body).optJSONObject("info")?.optString("version")
                    ?.takeIf { it.isNotBlank() }?.let { found.add(normTag(it) to "pypi") }
            }
        }
        // 4) master 的 version.py（仅当前三路都不可用）
        if (found.isEmpty()) get(ctx, VERSION_PY, bytes = 64 * 1024)?.let { (code, body) ->
            if (code in 200..299) Regex("""__version__\s*=\s*['"]([^'"]+)['"]""").find(body)
                ?.groupValues?.getOrNull(1)?.let { found.add(normTag(it) to "version.py") }
        }
        val best = found.maxWithOrNull { a, b -> compareVersions(a.first, b.first) }
            ?: return null
        lastCheck = System.currentTimeMillis() to best.first
        lastSource = best.second
        return best.first to best.second
    }

    fun installedVersion(ctx: Context): String = YtDlpEngine.installedVersion(ctx)

    // ------------------------------------------------------------------ 后台自动更新
    /**
     * 启动后后台静默检查并自动更新 yt-dlp（默认开启，24 小时节流）。
     * 不阻塞 UI 与本地解析服务；下载校验通过后原子替换，下一次解析立即生效。
     */
    fun autoUpdateAsync(ctx: Context) {
        val app = ctx.applicationContext
        if (!NetworkProxy.isAutoUpdateEnabled(app)) return
        if (!autoUpdateScheduled.compareAndSet(false, true)) return
        autoExecutor.execute {
            try {
                Thread.sleep(4_000)
                if (!NetworkProxy.isAutoUpdateEnabled(app)) return@execute
                val state = readState(app)
                val lastAuto = state.optLong("auto_checked_at", 0L)
                val now = System.currentTimeMillis()
                if (now - lastAuto < AUTO_UPDATE_INTERVAL_MS) return@execute

                state.put("auto_checked_at", now)
                writeState(app, state)

                val current = installedVersion(app)
                val latest = latestVersion(app, force = true) ?: return@execute
                val updatedState = readState(app)
                updatedState.put("latest", latest.first)
                updatedState.put("checked_at", System.currentTimeMillis())
                updatedState.put("check_source", latest.second)
                writeState(app, updatedState)

                if (isNewer(latest.first, current)) {
                    Log.i(TAG, "auto-updating yt-dlp: $current -> ${latest.first}")
                    val res = update(app)
                    Log.i(TAG, "auto-update result: ok=${res.optBoolean("ok")} msg=${res.optString("message")}")
                }
            } catch (t: Throwable) {
                Log.w(TAG, "autoUpdateAsync skipped: ${t.message}")
            }
        }
    }

    // ------------------------------------------------------------------ 站点清单
    fun siteKeys(ctx: Context): Set<String> {
        siteCache?.let { return it }
        val set = LinkedHashSet<String>()
        runCatching {
            val f = sitesFile(ctx)
            if (f.isFile) f.readLines().forEach { if (it.isNotBlank()) set.add(it.trim().lowercase()) }
        }
        if (set.isEmpty()) runCatching {
            ctx.applicationContext.assets.open("lumen/static/ytdlp-sites.txt").use { input ->
                input.bufferedReader().forEachLine { if (it.isNotBlank()) set.add(it.trim().lowercase()) }
            }
        }
        siteCache = set
        return set
    }

    /** host 是否命中 yt-dlp 支持站点库（支持精确域名与主域名标签匹配）。 */
    fun isKnownSite(ctx: Context?, host: String): Boolean {
        if (host.isBlank()) return false
        val h = host.lowercase().removePrefix("www.").removePrefix("m.")
        val keys = if (ctx != null) siteKeys(ctx) else (siteCache ?: emptySet())
        if (keys.isEmpty()) return false
        if (h in keys) return true
        val labels = h.split('.').filter { it.length >= 3 }
        val baseLabel = if (labels.size >= 2) labels[labels.size - 2] else labels.firstOrNull()
        if (baseLabel != null && baseLabel in keys) return true
        for (k in keys) {
            if (h.endsWith(".$k") || (k.contains('.') && h.contains(k))) return true
        }
        return false
    }

    fun parseSiteKeys(md: String): List<String> {
        val set = LinkedHashSet<String>()
        val re = Regex("""^\s*-\s+(?:\*\*([^*]+)\*\*|([A-Za-z0-9][A-Za-z0-9._+-]*))\s*(?::|$)""")
        md.lineSequence().forEach { line ->
            val m = re.find(line) ?: return@forEach
            val n = (m.groupValues[1].ifBlank { m.groupValues[2] })
                .trim().lowercase().substringBefore(':')
            if (n.length >= 3 && Regex("""[a-z0-9][a-z0-9._+-]*""").matches(n)) set.add(n)
        }
        return set.sorted()
    }

    // ------------------------------------------------------------------ 对外 API
    /** 纯本地状态，绝不发起网络请求，避免拖慢页面加载/健康检查。 */
    fun status(ctx: Context): JSONObject {
        val installed = installedVersion(ctx)
        val st = readState(ctx)
        val latest = lastCheck?.second
            ?: st.optString("latest").takeIf { it.isNotBlank() && compareVersions(it, "2000") >= 0 }
            ?: installed
        val binaryOk = YtDlpEngine.readZipVersion(YtDlpEngine.binaryFile(ctx)) != null
        return JSONObject()
            .put("installed", installed)
            .put("latest", latest)
            .put("has_update", isNewer(latest, installed))
            .put("baseline", BASELINE_VERSION)
            .put("sites", siteKeys(ctx).size)
            .put("rules_updated_at", st.optLong("updated_at", 0L))
            .put("auto_update", NetworkProxy.isAutoUpdateEnabled(ctx))
            .put("bundle", binaryOk)
            .put("engine_ready", YtDlpEngine.isReady())
            .put("engine_error", YtDlpEngine.lastError().orEmpty())
            .put("source", st.optString("source").ifBlank { "builtin-github" })
            .put("github", GITHUB_URL)
            .put("engine", "yt-dlp/$installed · 可执行")
    }

    fun check(ctx: Context): JSONObject {
        val v = latestVersion(ctx, force = true)
        val state = readState(ctx)
        if (v != null) {
            state.put("latest", v.first)
            state.put("checked_at", System.currentTimeMillis())
            state.put("check_source", v.second)
            writeState(ctx, state)
        }
        val s = status(ctx)
        if (v != null) {
            s.put("latest", v.first)
            s.put("source", v.second)
            s.put("has_update", isNewer(v.first, s.optString("installed")))
            s.put("ok", true)
        } else {
            s.put("ok", false)
            s.put("message", "暂时连不上 GitHub / PyPI，请检查「代理设置」；已继续使用本机 yt-dlp ${s.optString("installed")}。")
        }
        return s
    }

    /** 失败即拒绝：拿不到 SHA2-256SUMS 或其中没有目标文件时，不安装。 */
    private fun verifySha256(ctx: Context, version: String, file: File): Boolean {
        val sums = get(ctx, String.format(RELEASE_SHA256, version), bytes = 32 * 1024) ?: return false
        if (sums.first !in 200..299) return false
        return YtDlpPackaging.matches(file, YtDlpPackaging.sumFor(sums.second, "yt-dlp"))
    }

    private fun pypiMeta(ctx: Context, url: String): JSONObject? {
        val r = get(ctx, url, bytes = 2 * 1024 * 1024) ?: return null
        if (r.first !in 200..299) return null
        return runCatching { JSONObject(r.second) }.getOrNull()
    }

    /** 下载 PyPI 的纯 Python wheel，并按 PyPI 公布的 SHA-256 校验。 */
    private fun downloadWheel(ctx: Context, meta: JSONObject, out: File): Boolean {
        val urls = meta.optJSONArray("urls") ?: return false
        for (i in 0 until urls.length()) {
            val u = urls.optJSONObject(i) ?: continue
            if (!u.optString("filename").endsWith("py3-none-any.whl")) continue
            if (!download(ctx, u.optString("url"), out, 16L * 1024 * 1024)) return false
            return YtDlpPackaging.matches(out, u.optJSONObject("digests")?.optString("sha256"))
        }
        return false
    }

    /** 从 PyPI 重建 zipapp；EJS 求解器优先取该 yt-dlp 版本锁定的版本，拿不到时回退 PyPI 最新版。 */
    private fun buildFromPypi(ctx: Context, version: String, out: File, cacheDir: File): Boolean {
        val meta = pypiMeta(ctx, String.format(PYPI_VERSION, version)) ?: return false
        val requires = meta.optJSONObject("info")?.optJSONArray("requires_dist")
        val ejsVersion = if (requires != null) {
            YtDlpPackaging.requiredEjs((0 until requires.length()).map { requires.optString(it) })
        } else null
        val ejsMeta = (ejsVersion?.let { pypiMeta(ctx, String.format(PYPI_EJS_VERSION, it)) })
            ?: pypiMeta(ctx, "https://pypi.org/pypi/yt-dlp-ejs/json")
            ?: return false
        val stamp = System.currentTimeMillis()
        val wheel = File(cacheDir, "ytdlp-wheel-$stamp.whl")
        val ejsWheel = File(cacheDir, "ytdlp-ejs-$stamp.whl")
        return try {
            if (!downloadWheel(ctx, meta, wheel) || !downloadWheel(ctx, ejsMeta, ejsWheel)) return false
            YtDlpPackaging.buildZipapp(wheel, ejsWheel, out)
            YtDlpEngine.readZipVersion(out) == version
        } catch (_: Throwable) {
            runCatching { out.delete() }
            false
        } finally {
            runCatching { wheel.delete() }
            runCatching { ejsWheel.delete() }
        }
    }

    private fun refreshSites(ctx: Context, version: String): Int? {
        val candidates = listOf(String.format(SITES_MD_TAG, version), SITES_MD)
        for (u in candidates) {
            val r = get(ctx, u, bytes = 1024 * 1024, readMs = 14_000) ?: continue
            if (r.first !in 200..299) continue
            val keys = parseSiteKeys(r.second)
            if (keys.size > 200) {
                runCatching { sitesFile(ctx).writeText(keys.joinToString("\n") + "\n") }
                siteCache = keys.toSet()
                return keys.size
            }
        }
        return null
    }

    /** 真正下载、校验并替换 yt-dlp 引擎；成功后的下一次解析立即使用新版本。 */
    fun update(ctx: Context): JSONObject {
        val app = ctx.applicationContext
        val old = installedVersion(app)
        val latestPair = latestVersion(app, force = true)
        val target = latestPair?.first
        val state = readState(app)
        val currentValid = YtDlpEngine.readZipVersion(YtDlpEngine.binaryFile(app))?.let { it == old } == true

        if (target == null) {
            val sites = refreshSites(app, old)
            return JSONObject()
                .put("ok", false)
                .put("installed", old).put("latest", old).put("previous", old)
                .put("has_update", false)
                .put("sites", sites ?: siteKeys(app).size)
                .put("bundle", currentValid)
                .put("message", "暂时连不上 GitHub / PyPI，请检查「代理设置」；已保留当前 yt-dlp $old 引擎。")
        }

        if (target == old && currentValid) {
            val sites = refreshSites(app, old)
            state.put("version", old).put("latest", old)
                .put("updated_at", System.currentTimeMillis())
                .put("sites", sites ?: siteKeys(app).size)
                .put("bundle", true)
                .put("source", latestPair.second)
            writeState(app, state)
            return JSONObject()
                .put("ok", true)
                .put("installed", old).put("previous", old).put("latest", old)
                .put("has_update", false)
                .put("sites", sites ?: siteKeys(app).size)
                .put("rules", sites != null)
                .put("bundle", true)
                .put("engine", "yt-dlp/$old · 可执行")
                .put("message", "已是最新 yt-dlp $old（GitHub 最新版），真实引擎已就绪")
        }

        val cache = app.cacheDir
        val staged = File(cache, "ytdlp-update-${System.currentTimeMillis()}.zip")
        var actual: String? = null
        var viaPypi = false
        if (download(app, String.format(RELEASE_ASSET, target), staged, 12L * 1024 * 1024)) {
            if (verifySha256(app, target, staged)) {
                actual = YtDlpEngine.readZipVersion(staged)
            } else {
                Log.w(TAG, "SHA-256 mismatch for yt-dlp $target, falling back to PyPI")
                runCatching { staged.delete() }
            }
        }
        if (actual == null) {
            runCatching { staged.delete() }
            if (buildFromPypi(app, target, staged, cache)) {
                actual = YtDlpEngine.readZipVersion(staged)
                viaPypi = actual != null
            }
        }
        if (actual == null) {
            runCatching { staged.delete() }
            return JSONObject()
                .put("ok", false)
                .put("installed", old).put("latest", target).put("previous", old)
                .put("has_update", isNewer(target, old))
                .put("sites", siteKeys(app).size)
                .put("bundle", currentValid)
                .put("engine", "yt-dlp/$old · 可执行")
                .put("message", "发现 yt-dlp $target，但 GitHub / PyPI 下载失败；已保留当前 $old 引擎。")
        }

        val installed = try {
            if (actual == old && currentValid) old
            else YtDlpEngine.installBinary(app, staged, expectVersion = actual)
        } catch (t: Throwable) {
            runCatching { staged.delete() }
            return JSONObject()
                .put("ok", false)
                .put("installed", old).put("latest", target).put("previous", old)
                .put("has_update", isNewer(target, old))
                .put("sites", siteKeys(app).size)
                .put("bundle", currentValid)
                .put("engine", "yt-dlp/$old · 可执行")
                .put("message", "yt-dlp 替换失败，已回滚到 $old：${t.message ?: "文件校验失败"}")
        } finally {
            runCatching { staged.delete() }
        }

        val sites = refreshSites(app, installed)
        val siteCount = sites ?: siteKeys(app).size
        val sourceName = if (viaPypi) "pypi-wheel" else latestPair.second
        state.put("version", installed)
            .put("previous", old)
            .put("latest", installed)
            .put("updated_at", System.currentTimeMillis())
            .put("sites", siteCount)
            .put("rules", sites != null)
            .put("bundle", true)
            .put("source", sourceName)
            .put("github", GITHUB_URL)
        writeState(app, state)
        val changed = installed != old
        return JSONObject()
            .put("ok", true)
            .put("installed", installed)
            .put("previous", old)
            .put("latest", installed)
            .put("has_update", false)
            .put("sites", siteCount)
            .put("rules", sites != null)
            .put("bundle", true)
            .put("source", sourceName)
            .put("engine", "yt-dlp/$installed · 可执行")
            .put("message", if (changed)
                "已从 ${if (viaPypi) "PyPI" else "GitHub"} 更新 yt-dlp：$old → $installed，新引擎已立即生效"
            else
                "已同步 yt-dlp $installed（引擎文件已校验），无需替换版本")
    }
}