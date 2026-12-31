package com.duplayer.app.data

import android.content.Context
import android.util.Log
import com.duplayer.app.R
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import com.duplayer.app.data.manifest.*
import org.json.JSONObject
import java.io.File
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantReadWriteLock
import java.util.zip.ZipFile
import kotlin.concurrent.read
import kotlin.concurrent.write

/**
 * v3.33：真实 yt-dlp 执行引擎（增强代理兼容 + YouTube/X/TikTok/Instagram 专项多策略容错 +
 * 最高画质 DASH 音画分离同步支持 + 图文/轮播提取兜底）。
 *
 * 通过 youtubedl-android 内置的 Python 3.12 + QuickJS（libqjs.so）+ 官方 yt-dlp zipapp（含 yt_dlp_ejs），
 * 直接以子进程执行。支持：
 *  - 自动探测 Android 系统代理或使用自定义 HTTP/HTTPS/SOCKS5 代理（自动转为 socks5h 防 DNS 污染）；
 *  - 针对 YouTube / X (Twitter) / TikTok / Instagram 在代理环境下的多阶段客户端与证书容错链；
 *  - 最高可用画质提取（4K / 2K / 1080P）：不再因存在 360p/720p 合并流而丢弃高分辨率 DASH 视频流，
 *    自动匹配最佳音轨供前端音画同步播放；
 *  - 提取 format/info 的 `cookies` 字段注入流代理请求头（修复 TikTok / IG 403 无法播放）；
 *  - 图文 / 静态图片条目自动识别为 gallery 候选。
 */
object YtDlpEngine {

    private const val TAG = "DuYtDlp"
    const val BASELINE_VERSION = "2026.12.12"
    private const val EXEC_TIMEOUT_SEC = 55L

    private val initLock = Any()
    private val rw = ReentrantReadWriteLock()
    private val initExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "duplayer-ytdlp-init").apply { isDaemon = true }
    }
    private val watchdog = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "duplayer-ytdlp-watchdog").apply { isDaemon = true }
    }

    @Volatile private var initStarted = false
    @Volatile private var ready = false
    @Volatile private var initError: String? = null
    @Volatile private var versionCache: String? = null
    @Volatile private var runtimeVerified = false
    private val verifyLock = Any()
    private val repairLock = Any()

    private val AUDIO_ONLY_EXTS = setOf("m4a", "mp3", "opus", "ogg", "aac", "flac", "wav", "weba", "wma")
    private val IMAGE_EXTS = setOf("jpg", "jpeg", "png", "webp", "avif", "heic", "heif", "gif")

    fun isReady(): Boolean = ready && runtimeVerified
    fun lastError(): String? = initError

    fun binaryFile(ctx: Context): File = File(
        ctx.applicationContext.noBackupFilesDir,
        "${YoutubeDL.baseName}/${YoutubeDL.ytdlpDirName}/${YoutubeDL.ytdlpBin}"
    )

    /** App 启动/进入服务时异步初始化，首次会解压 Python 运行时（约 1–2 秒），不阻塞主线程。 */
    fun warmUp(ctx: Context) {
        val app = ctx.applicationContext
        if (ready) return
        synchronized(initLock) {
            if (initStarted) return
            initStarted = true
        }
        initExecutor.execute {
            try {
                // 持读锁：更新器替换文件时不能同时做初始化 / 自检 / 修复
                rw.read {
                    synchronized(initLock) { initNow(app) }
                    verifyRuntime(app)
                }
            } catch (t: Throwable) {
                if (initError == null) initError = t.message ?: t.javaClass.simpleName
                synchronized(initLock) { initStarted = false }
                Log.e(TAG, "warmUp failed: ${t.message}", t)
            }
        }
    }

    /** 完整堆栈写日志和诊断文件；界面只显示阶段 + 根因。 */
    private fun recordFailure(ctx: Context, stage: String, t: Throwable) {
        var root = t
        while (root.cause != null && root.cause !== root) root = root.cause!!
        initError = "阶段「$stage」失败：${root.javaClass.simpleName}: ${root.message.orEmpty().take(160)}"
        Log.e(TAG, initError, t)
        runCatching {
            val app = ctx.applicationContext
            val pyDir = File(app.noBackupFilesDir, "${YoutubeDL.baseName}/packages/python")
            val pyZip = File(app.applicationInfo.nativeLibraryDir, "libpython.zip.so")
            File(app.noBackupFilesDir, "ytdlp-init-error.txt").writeText(
                "stage=$stage\npythonDirExists=${pyDir.exists()}\n" +
                    "libpython.zip.so=${pyZip.length()}\nytdlp=${readZipVersion(binaryFile(app))}\n\n" +
                    t.stackTraceToString()
            )
        }
    }

    private fun initNow(ctx: Context) {
        if (ready) return
        var stage = "释放 Python 运行环境"
        try {
            val app = ctx.applicationContext
            YoutubeDL.getInstance().init(app)
            stage = "检查 yt-dlp 组件"
            val file = binaryFile(app)
            var currentVer = readZipVersion(file)
            if (currentVer == null || YtDlpUpdater.compareVersions(currentVer, BASELINE_VERSION) < 0) {
                runCatching {
                    file.parentFile?.mkdirs()
                    val tmp = File(file.parentFile, "${file.name}.baseline")
                    app.resources.openRawResource(R.raw.ytdlp).use { input ->
                        tmp.outputStream().use { out -> input.copyTo(out, 64 * 1024) }
                    }
                    val bundledVer = readZipVersion(tmp)
                    if (bundledVer != null) {
                        atomicReplace(tmp, file)
                        currentVer = bundledVer
                        Log.i(TAG, "upgraded stale yt-dlp binary to bundled $bundledVer")
                    } else {
                        tmp.delete()
                    }
                }
            }
            val resolvedVer = currentVer ?: readZipVersion(file)
            if (resolvedVer == null) {
                throw IllegalStateException("yt-dlp 内置组件释放失败（请检查存储空间后重试或重装 APK）")
            }
            versionCache = resolvedVer
            ready = true
            runtimeVerified = false
            initError = null
            Log.i(TAG, "engine ready: yt-dlp $versionCache (${file.length()} bytes)")
        } catch (t: Throwable) {
            recordFailure(ctx, stage, t)
            throw t
        }
    }

    fun ensureReady(ctx: Context): Boolean {
        if (ready && runtimeVerified) return true
        synchronized(initLock) {
            if (!ready) {
                initStarted = true
                try {
                    initNow(ctx)
                } catch (t: Throwable) {
                    if (initError == null) initError = t.message ?: t.javaClass.simpleName
                    initStarted = false
                    Log.e(TAG, "ensureReady failed: ${t.message}", t)
                    return false
                }
            }
            return if (runtimeVerified) true else verifyRuntime(ctx)
        }
    }

    // ---------------------------------------------------------------- v3.36 运行时自检 / 自愈
    private enum class ProbeResult { OK, BROKEN, UNKNOWN }

    private fun looksBrokenText(low: String): Boolean {
        if (low.contains("no module named") || low.contains("modulenotfounderror") ||
            low.contains("badzipfile") || low.contains("zipimport") ||
            low.contains("not a zip file") || low.contains("syntaxerror") ||
            low.contains("indentationerror") || low.contains("importerror") ||
            low.contains("can't find '__main__'") || low.contains("invalid or corrupt")) return true
        return low.contains("yt-dlp") && (low.contains("no such file") || low.contains("can't open"))
    }

    /** 真正执行一次 `yt-dlp --version`，区分「可运行 / 明确损坏 / 无法判断」。 */
    private fun probeVersion(ctx: Context): ProbeResult {
        val id = "du-ver-${UUID.randomUUID()}"
        val killed = AtomicBoolean(false)
        val killer = watchdog.schedule({
            killed.set(true)
            runCatching { YoutubeDL.getInstance().destroyProcessById(id) }
        }, 15, TimeUnit.SECONDS)
        return try {
            val r = YoutubeDL.getInstance().execute(YoutubeDLRequest("--version"), id)
            val out = r.out.trim()
            if (!killed.get() && Regex("""\d{4}\.\d{2}\.\d{2}""").containsMatchIn(out)) ProbeResult.OK else ProbeResult.UNKNOWN
        } catch (t: Throwable) {
            if (t is InterruptedException) Thread.currentThread().interrupt()
            Log.e(TAG, "yt-dlp --version failed", t)
            val msg = ((t.message ?: "") + " " + (t.cause?.message ?: "")).lowercase()
            if (looksBrokenText(msg)) ProbeResult.BROKEN else ProbeResult.UNKNOWN
        } finally {
            killer.cancel(false)
        }
    }

    private fun atomicReplace(src: File, dst: File) {
        try {
            java.nio.file.Files.move(
                src.toPath(), dst.toPath(),
                java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                java.nio.file.StandardCopyOption.REPLACE_EXISTING
            )
        } catch (_: Throwable) {
            if (!src.renameTo(dst)) {
                src.copyTo(dst, overwrite = true)
                runCatching { src.delete() }
            }
        }
    }

    /** 用 APK 内置的 res/raw/ytdlp 原子覆盖运行时文件（修复被更新损坏的 zipapp）。 */
    private fun repairFromBundled(ctx: Context): Boolean = synchronized(repairLock) {
        try {
            val app = ctx.applicationContext
            val file = binaryFile(app)
            file.parentFile?.mkdirs()
            val tmp = File(file.parentFile, "${file.name}.repair.${System.nanoTime()}")
            runCatching { tmp.delete() }
            app.resources.openRawResource(R.raw.ytdlp).use { input ->
                tmp.outputStream().use { out -> input.copyTo(out, 64 * 1024) }
            }
            val ver = readZipVersion(tmp)
            if (ver == null) { runCatching { tmp.delete() }; return false }
            atomicReplace(tmp, file)
            versionCache = ver
            Log.w(TAG, "repaired yt-dlp runtime from bundled $ver")
            true
        } catch (t: Throwable) {
            Log.e(TAG, "repairFromBundled failed: ${t.message}", t)
            false
        }
    }

    private fun verifyRuntime(ctx: Context): Boolean {
        if (runtimeVerified) return true
        synchronized(verifyLock) {
            if (runtimeVerified) return true
            var res = probeVersion(ctx)
            if (res == ProbeResult.BROKEN) {
                Log.w(TAG, "yt-dlp runtime probe reported broken, repairing")
                if (repairFromBundled(ctx)) res = probeVersion(ctx)
            }
            if (res == ProbeResult.BROKEN) {
                // zipapp 已换回内置版仍失败：Python 环境损坏，删除后下次启动会重新释放
                File(ctx.applicationContext.noBackupFilesDir, "${YoutubeDL.baseName}/packages/python")
                    .deleteRecursively()
                initError = "Python 运行环境损坏，已清除；请彻底关闭 App 后重新打开"
                return false
            }
            // 只有真正跑出版本号才记为已验证；超时等情况允许尝试解析，但下次继续自检
            runtimeVerified = res == ProbeResult.OK
            initError = if (runtimeVerified) null else "yt-dlp 自检未确认（超时或启动失败，见日志）"
            return true
        }
    }

    fun installedVersion(ctx: Context): String {
        versionCache?.let { return it }
        val actual = readZipVersion(binaryFile(ctx))
        if (actual != null) {
            versionCache = actual
            return actual
        }
        return YtDlpUpdater.readStateVersion(ctx) ?: BASELINE_VERSION
    }

    /** 读取 zipapp 内 yt_dlp/version.py 的真实版本号；文件损坏/不是发行包时返回 null。 */
    fun readZipVersion(file: File): String? = runCatching {
        if (!file.isFile || file.length() < 4096) return null
        ZipFile(file).use { z ->
            val entry = z.getEntry("yt_dlp/version.py") ?: return null
            val text = z.getInputStream(entry).bufferedReader(Charsets.UTF_8).use {
                it.readText().take(8192)
            }
            Regex("""__version__\s*=\s*['"]([^'"]+)['"]""").find(text)?.groupValues?.getOrNull(1)
        }
    }.getOrNull()

    /** 与更新器写锁互斥的读锁封装（供解析与代理探测共用）。 */
    fun <T> withReadLock(block: () -> T): T = rw.read { block() }

    /** 复用统一守护线程调度 yt-dlp 进程超时销毁，避免每次新建线程池。 */
    fun scheduleKill(
        processId: String,
        timeoutMs: Long,
        onTimeout: (() -> Unit)? = null
    ): java.util.concurrent.ScheduledFuture<*> = watchdog.schedule({
        onTimeout?.invoke()
        runCatching { YoutubeDL.getInstance().destroyProcessById(processId) }
    }, timeoutMs.coerceAtLeast(1_000L), TimeUnit.MILLISECONDS)

    /** 更新器写锁：等所有正在运行的解析进程结束后，原子替换 yt-dlp 文件。 */
    fun <T> withWriteLock(block: () -> T): T = rw.write { block() }

    /** 把已下载并校验过的 zipapp 替换到运行时目录；验证失败自动回滚旧版本。 */
    fun installBinary(ctx: Context, staged: File, expectVersion: String? = null): String {
        val app = ctx.applicationContext
        val version = readZipVersion(staged)
            ?: throw IllegalStateException("下载的 yt-dlp 发行包无效（缺少 yt_dlp/version.py）")
        if (!expectVersion.isNullOrBlank() && version != expectVersion) {
            throw IllegalStateException("下载包版本 $version 与目标版本 $expectVersion 不一致")
        }
        if (!ensureReady(app)) {
            throw IllegalStateException("yt-dlp 运行时初始化失败：${initError ?: "未知错误"}")
        }
        return rw.write {
            val target = binaryFile(app)
            target.parentFile?.mkdirs()
            val backup = File(target.parentFile, "${target.name}.bak")
            val incoming = File(target.parentFile, "${target.name}.new")
            runCatching { backup.delete() }
            runCatching { incoming.delete() }
            if (target.isFile) target.copyTo(backup, overwrite = true)
            try {
                staged.copyTo(incoming, overwrite = true)
                // 原子替换：进程中途被杀也不会出现缺失或半写的引擎文件
                java.nio.file.Files.move(
                    incoming.toPath(), target.toPath(),
                    java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING
                )
                val actual = readZipVersion(target)
                    ?: throw IllegalStateException("替换后的 yt-dlp 文件校验失败")
                if (actual != version) throw IllegalStateException("替换后的版本号不一致：$actual")
                // v3.36：安装后真实运行一次 --version，运行不起来立即回滚，绝不留下坏引擎
                val probe = probeVersion(app)
                if (probe != ProbeResult.OK) {
                    throw IllegalStateException("新版本 yt-dlp 运行校验失败（--version 无法启动），已回滚旧版本")
                }
                versionCache = actual
                runtimeVerified = true
                runCatching { backup.delete() }
                Log.i(TAG, "installed yt-dlp $actual (probe=$probe)")
                actual
            } catch (t: Throwable) {
                runCatching { if (target.exists()) target.delete() }
                runCatching { if (backup.isFile) backup.copyTo(target, overwrite = true) }
                runCatching { incoming.delete() }
                versionCache = readZipVersion(target) ?: versionCache
                runtimeVerified = false
                throw t
            }
        }
    }

    internal fun isYoutubeHost(host: String): Boolean {
        val h = host.lowercase()
        return h.contains("youtube.com") || h.contains("youtu.be") || h.contains("youtube-nocookie.com")
    }

    internal fun isTwitterHost(host: String): Boolean {
        val h = host.lowercase()
        return h == "x.com" || h.endsWith(".x.com") || h.contains("twitter.com") ||
            h == "t.co" || h.contains("vxtwitter.com") || h.contains("fxtwitter.com")
    }

    internal fun isTikTokHost(host: String): Boolean {
        val h = host.lowercase()
        return h.contains("tiktok.com")
    }

    internal fun isInstagramHost(host: String): Boolean {
        val h = host.lowercase()
        return h.contains("instagram.com") || h == "instagr.am"
    }

    /** 仅针对 YouTube / X / TikTok / Instagram 启用专项代理容错策略，不影响其它正常站点。 */
    internal fun isProxyTargetPlatform(host: String): Boolean =
        isYoutubeHost(host) || isTwitterHost(host) || isTikTokHost(host) || isInstagramHost(host)

    /**
     * v3.34：不再为 YouTube / X / TikTok / Instagram 硬编码旧客户端组合，
     * 也不再「只要开了代理就 blanket --no-check-certificates」。
     * 首选参数一律交给当前 yt-dlp 版本的默认客户端；仅在明确出现证书错误时才在回退链里追加。
     */
    internal fun buildPrimaryOptions(host: String, proxyActive: Boolean): List<Pair<String, String?>> = emptyList()

    /**
     * 执行 yt-dlp --dump-single-json，并自动应用代理、IPv4 与 YouTube/X/TikTok/Instagram 多阶段容错重试策略。
     */
    fun extract(ctx: Context, rawUrl: String, part: Int? = null): LumenExtractors.Result {
        val target = if (part != null && part > 1) {
            val sep = if (rawUrl.contains('?')) '&' else '?'
            "$rawUrl${sep}p=$part"
        } else rawUrl
        val host = LumenExtractors.hostOf(target)
        return rw.read {
            if (!ensureReady(ctx)) {
                throw LumenExtractors.ExtractException(
                    "ENGINE_INIT_FAILED", "yt-dlp 引擎初始化失败：${initError ?: "未知原因"}",
                    "将自动尝试网页/备用解析引擎；若仍失败请重新打开 App 或重装最新 APK。", 500
                )
            }
            val cfg = NetworkProxy.loadConfig(ctx)
            val candidates = NetworkProxy.candidatePaths(ctx)
            if (cfg.mode == NetworkProxy.MODE_CUSTOM && candidates.firstOrNull()?.arg.isNullOrBlank()) {
                throw LumenExtractors.ExtractException(
                    "PROXY_ERROR", "自定义代理地址无效",
                    "请在「代理设置」中填写有效的 HTTP 或 SOCKS5 代理地址（如 http://127.0.0.1:7890）。", 400
                )
            }
            val deadline = System.currentTimeMillis() + 100_000L
            var lastErr: Throwable? = null
            var primaryErr: Throwable? = null
            for ((idx, path) in candidates.take(4).withIndex()) {
                if (System.currentTimeMillis() > deadline) break
                val proxyActive = !path.arg.isNullOrBlank()
                val primaryOpts = buildPrimaryOptions(host, proxyActive)
                try {
                    val firstOk = execOnce(
                        ctx, target, rawUrl, primaryOpts,
                        proxyArg = path.arg,
                        timeoutSec = if (idx == 0) 32L else 24L
                    )
                    NetworkProxy.markSelectedPath(ctx, path)
                    val passes = qualityPasses(ctx, target, rawUrl, host, firstOk, path.arg, deadline)
                    return@read mergePasses(ctx, firstOk, passes, path.masked)
                } catch (t: Throwable) {
                    if (primaryErr == null) primaryErr = t
                    lastErr = t
                    if (isTerminalError(t)) throw t
                    val code = (t as? LumenExtractors.ExtractException)?.code ?: ""
                    // 纯网络/代理层失败直接换下一条路径，不在坏代理上反复重试提取器
                    // SITE_BLOCKED / YTDLP_FAILED 属于提取器层失败，换客户端可能成功，需走回退链
                    val networkLevel = code == "PROXY_ERROR" || code == "UPSTREAM_TIMEOUT"
                    val chain = if (networkLevel) emptyList()
                        else buildFallbackOptionChain(host, t, proxyActive, ctx).take(2)
                    var fallbackOk: LumenExtractors.Result? = null
                    for ((fIdx, opts) in chain.withIndex()) {
                        if (System.currentTimeMillis() > deadline) break
                        try {
                            Log.i(TAG, "yt-dlp retry #${fIdx + 1} for $host via ${path.masked} (${t.message?.take(80)})")
                            fallbackOk = execOnce(
                                ctx, target, rawUrl, opts,
                                proxyArg = path.arg, timeoutSec = 20L
                            )
                            break
                        } catch (err: Throwable) {
                            lastErr = err
                            if (isTerminalError(err)) throw err
                        }
                    }
                    if (fallbackOk != null) {
                        NetworkProxy.markSelectedPath(ctx, path)
                        val passes = qualityPasses(ctx, target, rawUrl, host, fallbackOk, path.arg, deadline)
                        return@read mergePasses(ctx, fallbackOk, passes, path.masked)
                    }
                    // 自定义代理失败绝不切换其它路径
                    if (cfg.mode == NetworkProxy.MODE_CUSTOM) break
                }
            }
            val finalErr = lastErr ?: primaryErr
            if (finalErr is LumenExtractors.ExtractException) throw finalErr
            if (primaryErr is LumenExtractors.ExtractException) throw primaryErr
            throw mapFailure(finalErr?.message ?: "未知网络错误")
        }
    }

    private fun isTerminalError(t: Throwable): Boolean {
        val code = (t as? LumenExtractors.ExtractException)?.code ?: return false
        return code == "DRM_PROTECTED" || code == "LOGIN_REQUIRED" || code == "VIDEO_UNAVAILABLE" ||
            code == "NOT_SINGLE_POST" || code == "BAD_INPUT" || code == "UNSUPPORTED_SITE" ||
            code == "NO_VIDEO_IN_POST"
    }

    /** 合并多次提取 pass（不是替换），并在此完成 Range 探测校验与统一排序。 */
    private fun mergePasses(
        ctx: Context, base: LumenExtractors.Result,
        passes: List<LumenExtractors.Result>, proxyPath: String
    ): LumenExtractors.Result {
        if (passes.isEmpty()) return base
        return runCatching {
            ManifestBridge.merge(
                base, passes.mapIndexed { i, r -> "yt-dlp-pass-${i + 2}" to r }, ctx,
                resolverUsed = "yt-dlp", proxyPath = proxyPath,
                ytDlpVersion = installedVersion(ctx)
            )
        }.getOrDefault(base)
    }

    /**
     * v3.34 画质补齐：不再用 480p 当阈值，也不再「拿到 720p 就收手」。
     * 只要当前最高档位仍低于该版本 yt-dlp / 站点可能提供的顶档（4K/8K），
     * 或全部候选都缺音轨，就继续用动态客户端组合做补充提取；
     * 多次 pass 的结果在 extract() 里统一合并，绝不互相替换。
     */
    private fun qualityPasses(
        ctx: Context, target: String, rawUrl: String,
        host: String, first: LumenExtractors.Result,
        proxyArg: String?, deadline: Long
    ): List<LumenExtractors.Result> {
        if (!isYoutubeHost(host) || first.kind == "gallery") return emptyList()
        val maxShort = first.candidates.maxOfOrNull { c ->
            val w = c.width ?: 0; val h = c.height ?: 0
            if (w > 0 && h > 0) minOf(w, h) else maxOf(w, h)
        } ?: 0
        val allSilent = first.candidates.isNotEmpty() &&
            first.candidates.all { it.compatibility == "SEPARATE_AUDIO" && it.audioUrl.isNullOrBlank() }
        // 只要最高档还不到 1080P，或存在无音轨的分离流，就再做一次补充提取合并，
        // 拿到 720P 不会收手；已有 1080P 及以上不额外等待。
        val needMore = maxShort < 1080 || allSilent
        if (!needMore) return emptyList()
        val available = ManifestBridge.AndroidYtDlpRunner(ctx).supportedYoutubeClients()
        val chain = YouTubeClients.fallbackChains(available).firstOrNull() ?: return emptyList()
        if (System.currentTimeMillis() > deadline) return emptyList()
        val opts = listOf("--extractor-args" to YouTubeClients.extractorArgs(chain))
        val res = runCatching {
            execOnce(ctx, target, rawUrl, opts, proxyArg = proxyArg, timeoutSec = 20L)
        }.getOrNull() ?: return emptyList()
        return listOf(res)
    }

    internal fun buildFallbackOptions(host: String, err: Throwable): List<Pair<String, String?>>? =
        buildFallbackOptionChain(host, err, proxyActive = false).firstOrNull()

    /**
     * v3.34 动态回退链：
     *  - YouTube 客户端名从当前安装版本的 INNERTUBE_CLIENTS 实际集合生成，
     *    tv_embedded / android_sdkless 等已移除名称永远不会出现；
     *  - --no-check-certificates 只在明确检测到 SSL/证书错误时追加，不再 blanket；
     *  - 默认不 --force-ipv4，仅在显式检测到 IPv6/网络不可达失败时追加。
     */
    internal fun buildFallbackOptionChain(
        host: String,
        err: Throwable,
        proxyActive: Boolean,
        ctx: Context? = null
    ): List<List<Pair<String, String?>>> {
        val rawDetail = (err as? LumenExtractors.ExtractException)?.rawDetail.orEmpty()
        val msg = "$rawDetail ${err.message.orEmpty()}".lowercase()
        val code = (err as? LumenExtractors.ExtractException)?.code ?: ""
        if (code == "DRM_PROTECTED" || code == "UNSUPPORTED_SITE" ||
            code == "VIDEO_UNAVAILABLE" || code == "NO_VIDEO_IN_POST") return emptyList()
        val explicitSslErr = msg.contains("ssl") || msg.contains("certificate") || msg.contains("handshake")
        val explicitIpv4Err = msg.contains("network is unreachable") || msg.contains("ipv6") || msg.contains("enetunreach")
        fun cert(list: MutableList<Pair<String, String?>>) {
            if (explicitSslErr) list += ("--no-check-certificates" to null)
            if (explicitIpv4Err) list += ("--force-ipv4" to null)
        }
        return when {
            isYoutubeHost(host) -> {
                val available = ctx?.let { ManifestBridge.AndroidYtDlpRunner(it).supportedYoutubeClients() }
                    ?: emptySet()
                val chains = YouTubeClients.fallbackChains(available)
                if (chains.isEmpty()) emptyList()
                else chains.map { c -> buildList {
                    add("--extractor-args" to YouTubeClients.extractorArgs(c))
                    cert(this)
                } }
            }
            isTwitterHost(host) -> listOf(buildList {
                add("--extractor-args" to "twitter:api=syndication"); cert(this)
            }, buildList {
                add("--extractor-args" to "twitter:api=legacy"); cert(this)
                add("--user-agent" to LumenExtractors.DESKTOP_UA)
            })
            isTikTokHost(host) -> listOf(buildList {
                add("--extractor-args" to "tiktok:api_hostname=api16-normal-c-useast1a.tiktokv.com"); cert(this)
            }, buildList {
                add("--extractor-args" to "tiktok:api_hostname=api22-normal-c-alisg.tiktokv.com"); cert(this)
                add("--user-agent" to LumenExtractors.MOBILE_UA)
            })
            isInstagramHost(host) -> listOf(buildList {
                add("--user-agent" to LumenExtractors.MOBILE_UA)
                add("--add-header" to "X-IG-App-ID:936619743392459")
                add("--add-header" to "Referer:https://www.instagram.com/")
                cert(this)
            })
            explicitSslErr || explicitIpv4Err -> listOf(buildList { cert(this) })
            else -> emptyList()
        }
    }

    internal fun isYoutubeSingleVideoUrl(url: String, host: String): Boolean {
        if (!isYoutubeHost(host)) return false
        return FallbackExtractors.youtubeVideoId(url) != null
    }

    private fun writeCookieFile(ctx: Context, host: String): File? {
        val (site, cookie) = try {
            if (host.removePrefix("www.").let { it == "bilibili.com" || it.endsWith(".bilibili.com") }) {
                "bilibili.com" to BiliAuth.cookieHeader(ctx)
            } else CookieVault.readFor(ctx, host) ?: return null
        } catch (_: Throwable) { return null }
        if (cookie.isBlank()) return null
        val domain = ".$site"
        return try {
            val f = File(ctx.applicationContext.cacheDir, "cookies-${UUID.randomUUID()}.txt")
            val sb = StringBuilder("# Netscape HTTP Cookie File\n")
            cookie.split(';').forEach { part ->
                val idx = part.indexOf('=')
                if (idx > 0) {
                    val k = part.substring(0, idx).trim()
                    val v = part.substring(idx + 1).trim()
                    if (k.isNotEmpty() && v.isNotEmpty() && !k.contains('\n') && !k.contains('\t')) {
                        sb.append(domain).append("\tTRUE\t/\t").append(if (domain.startsWith(".")) "TRUE" else "FALSE")
                            .append("\t2147483647\t").append(k).append('\t')
                            .append(v.replace("\n", "").replace("\r", "")).append('\n')
                    }
                }
            }
            f.writeText(sb.toString())
            f
        } catch (_: Throwable) { null }
    }

    private fun execOnce(
        ctx: Context,
        target: String,
        rawUrl: String,
        extraOptions: List<Pair<String, String?>>,
        proxyArg: String?,
        timeoutSec: Long = EXEC_TIMEOUT_SEC,
        allowRepair: Boolean = true
    ): LumenExtractors.Result {
        val proxyActive = !proxyArg.isNullOrBlank()
        val proxyIsIpv6 = proxyArg?.contains("[") == true
        // 默认不强制 IPv4；仅用户在配置中显式开启且代理本身不是 IPv6 时才追加
        val forceIpv4 = NetworkProxy.isForceIpv4(ctx) && !proxyIsIpv6
        val host = LumenExtractors.hostOf(target)
        val cookieFile = writeCookieFile(ctx, host)
        val singleYoutubeVideo = isYoutubeSingleVideoUrl(target, host)
        val request = YoutubeDLRequest(target).apply {
            addOption("--dump-single-json")
            // YouTube 单视频链接常附带 &list=...，必须加 --no-playlist 避免误拉整张播放列表；
            // 其它平台保留多图/轮播 entries（最多 30 条）。
            if (singleYoutubeVideo) addOption("--no-playlist")
            else addOption("--playlist-end", "30")
            addOption("--no-progress")
            addOption("--skip-download")
            addOption("--geo-bypass")
            addOption("--socket-timeout", if (proxyActive) "25" else "20")
            addOption("--retries", "3")
            addOption("--extractor-retries", "2")
            addOption("--fragment-retries", "2")
            if (forceIpv4) addOption("--force-ipv4")
            // 直连/TUN 显式传 --proxy ""，防止继承残留 HTTP_PROXY/ALL_PROXY 环境变量
            addOption("--proxy", proxyArg ?: "")
            if (cookieFile != null) addOption("--cookies", cookieFile.absolutePath)
            extraOptions.forEach { (k, v) ->
                if (v == null) addOption(k) else addOption(k, v)
            }
        }
        val processId = "du-player-${UUID.randomUUID()}"
        val killed = AtomicBoolean(false)
        val killer = watchdog.schedule({
            killed.set(true)
            runCatching { YoutubeDL.getInstance().destroyProcessById(processId) }
        }, timeoutSec, TimeUnit.SECONDS)
        val started = System.currentTimeMillis()
        try {
            val response = YoutubeDL.getInstance().execute(request, processId)
            val raw = response.out.trim()
            val errText = response.err.trim()
            if (errText.isNotBlank()) {
                Log.d(TAG, "yt-dlp stderr (${host}): ${cleanError(errText).take(400)}")
            }
            val json = extractJsonObject(raw)
                ?: throw mapFailure(errText.ifBlank { "yt-dlp 没有返回可解析的视频信息" })
            val result = parseInfo(json, rawUrl)
            Log.i(TAG, "extract ok in ${System.currentTimeMillis() - started}ms (proxy=$proxyActive): ${result.sourceLabel} / ${result.title.take(40)}")
            return result
        } catch (e: LumenExtractors.ExtractException) {
            throw e
        } catch (t: Throwable) {
            if (allowRepair) {
                val msg = ((t.message ?: "") + " " + (t.cause?.message ?: "")).lowercase()
                if (looksBrokenText(msg)) {
                    Log.w(TAG, "yt-dlp runtime looks broken during extract, repairing from bundled")
                    if (repairFromBundled(ctx)) {
                        runtimeVerified = true
                        return execOnce(ctx, target, rawUrl, extraOptions, proxyArg, timeoutSec, allowRepair = false)
                    }
                }
            }
            if (killed.get()) {
                throw LumenExtractors.ExtractException(
                    "UPSTREAM_TIMEOUT",
                    "yt-dlp 解析超时（${timeoutSec} 秒）",
                    "站点或代理响应太慢；请在「代理设置」测试连通性后重试。",
                    504,
                    rawDetail = "timeout after ${timeoutSec}s"
                )
            }
            if (t is InterruptedException) Thread.currentThread().interrupt()
            throw mapFailure(t.message ?: t.javaClass.simpleName)
        } finally {
            killer.cancel(false)
            runCatching { cookieFile?.delete() }
        }
    }

    private fun extractJsonObject(raw: String): JSONObject? {
        if (raw.isBlank()) return null
        runCatching { return JSONObject(raw) }.getOrNull()
        val start = raw.indexOf('{')
        val end = raw.lastIndexOf('}')
        if (start < 0 || end <= start) return null
        return runCatching { JSONObject(raw.substring(start, end + 1)) }.getOrNull()
    }

    private data class AudioTrack(
        val url: String,
        val headers: Map<String, String>,
        val mime: String,
        val isM4a: Boolean,
        val abr: Int
    )

    /**
     * v3.34 parseInfo：递归展开全部 entries、保留图片/视频/混合项的原始顺序，
     * 再交给统一清单编译器做合并去重、探测校验与统一排序。
     * 旧实现「外层只扫一次 + 遇到第一个可播项就停 + 无视频才返回 gallery」已整体废弃。
     */
    internal fun parseInfo(root: JSONObject, rawUrl: String): LumenExtractors.Result {
        val guard = YtDlpJson.singlePostGuard(root, rawUrl)
        if (guard != null) {
            throw LumenExtractors.ExtractException(
                "NOT_SINGLE_POST", guard,
                "仅支持单条公开帖子；请粘贴视频/图文详情页链接，不要粘贴主页或合集。", 422
            )
        }
        val collected = YtDlpJson.collect(root, rawUrl)
        if (collected.refused != null) {
            throw LumenExtractors.ExtractException("NOT_SINGLE_POST", collected.refused!!,
                "仅支持单条公开帖子链接。", 422)
        }
        val ctx = LumenExtractors.appContext
        val version = ctx?.let { installedVersion(it) } ?: BASELINE_VERSION
        // 单次 pass 不做探测（收集阶段）；真正的 Range 探测在 merge/completeAndMerge 阶段统一执行
        val m = ManifestCompiler.compile(listOf(collected), null,
            resolverUsed = "yt-dlp", proxyPath = ctx?.let {
                NetworkProxy.effectiveYtDlpProxy(it)?.let { p -> NetworkProxy.parseProxyUrl(p)?.maskedUrl() ?: p }
            } ?: "", ytDlpVersion = version)
        if (m.isEmpty) {
            throw LumenExtractors.ExtractException(
                "NO_MEDIA", "yt-dlp 没有找到可直接播放的媒体",
                "该内容可能需要登录、受 DRM 保护，或只提供需合并的分离音轨。", 422
            )
        }
        val host = LumenExtractors.hostOf(
            root.optString("webpage_url").ifBlank { rawUrl }
        ).ifBlank { LumenExtractors.hostOf(rawUrl) }
        val key = root.optString("extractor_key").lowercase()
        val label = when {
            key.contains("youtube") -> "YouTube"
            key.contains("twitter") -> "X"
            key.contains("instagram") -> "Instagram"
            key.contains("bilibili") -> "哔哩哔哩"
            key.contains("douyin") -> "抖音"
            key.contains("tiktok") -> "TikTok"
            key.contains("vimeo") -> "Vimeo"
            key.contains("facebook") -> "Facebook"
            key.contains("twitch") -> "Twitch"
            key.contains("reddit") -> "Reddit"
            key.contains("dailymotion") -> "Dailymotion"
            key.contains("nicovideo") -> "NicoNico"
            key.contains("soundcloud") -> "SoundCloud"
            key.contains("pinterest") -> "Pinterest"
            key.contains("threads") -> "Threads"
            else -> LumenExtractors.sourceLabel(host)
        }
        val coverHeaders = buildMap {
            put("User-Agent", LumenExtractors.MOBILE_UA)
            if (host.isNotBlank()) put("Referer", "https://$host/")
        }
        val base = LumenExtractors.Result(
            source = "yt-dlp", sourceLabel = label,
            title = m.title.ifBlank { label }, author = m.author,
            duration = m.durationSec, coverUrl = m.coverUrl, coverHeaders = coverHeaders,
            kind = "video", engine = "yt-dlp"
        )
        return ManifestBridge.applyManifest(base, m)
    }

    private fun normalizeFormatUrl(u: String): String? {
        val raw = u.trim()
        if (raw.isEmpty()) return null
        val abs = when {
            raw.startsWith("//") -> "https:$raw"
            raw.startsWith("http://") || raw.startsWith("https://") -> raw
            else -> return null
        }
        return abs.replace("\\u0026", "&").replace("&amp;", "&")
    }

    private fun parseDimensions(f: JSONObject): Pair<Int, Int> {
        var w = f.optInt("width", 0)
        var h = f.optInt("height", 0)
        if (w <= 0 || h <= 0) {
            val res = f.optString("resolution")
            Regex("""(\d{2,5})\s*x\s*(\d{2,5})""").find(res)?.let {
                if (w <= 0) w = it.groupValues[1].toIntOrNull() ?: 0
                if (h <= 0) h = it.groupValues[2].toIntOrNull() ?: 0
            }
        }
        return w to h
    }

    private fun qualityLabel(shortSide: Int): String = when {
        shortSide >= 4320 -> "8K"
        shortSide >= 2160 -> "4K"
        shortSide >= 1440 -> "2K"
        shortSide >= 1080 -> "1080P"
        shortSide >= 720 -> "720P"
        shortSide >= 480 -> "480P"
        shortSide >= 360 -> "360P"
        shortSide > 0 -> "${shortSide}P"
        else -> "自动"
    }

    private fun imageMimeOfExt(ext: String): String = when (ext) {
        "png" -> "image/png"
        "webp" -> "image/webp"
        "gif" -> "image/gif"
        "avif" -> "image/avif"
        "heic", "heif" -> "image/heic"
        else -> "image/jpeg"
    }

    private fun mimeOfExt(ext: String, hls: Boolean): String {
        if (hls) return "application/vnd.apple.mpegurl"
        return when (ext) {
            "mp4", "m4v" -> "video/mp4"
            "webm" -> "video/webm"
            "mov" -> "video/quicktime"
            "mkv" -> "video/x-matroska"
            "flv" -> "video/x-flv"
            "3gp" -> "video/3gpp"
            "ts" -> "video/mp2t"
            else -> "video/$ext".takeIf { ext.isNotBlank() } ?: "video/mp4"
        }
    }

    private fun toHeaders(obj: JSONObject?): Map<String, String> {
        if (obj == null) return emptyMap()
        val out = LinkedHashMap<String, String>()
        val keys = obj.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            if (k.isBlank()) continue
            if (k.equals("Content-Length", true) || k.equals("Host", true)) continue
            val v = obj.optString(k)
            if (v.isNotBlank()) out[k] = v
        }
        return out
    }

    private fun bestThumbnail(info: JSONObject): String? {
        val arr = info.optJSONArray("thumbnails") ?: return null
        var bestUrl: String? = null
        var bestWidth = -1
        for (i in 0 until arr.length()) {
            val t = arr.optJSONObject(i) ?: continue
            val u = t.optString("url")
            if (!u.startsWith("http")) continue
            val w = t.optInt("width", 0)
            if (w >= bestWidth) {
                bestWidth = w
                bestUrl = u
            }
        }
        return bestUrl
    }

    internal fun cleanError(raw: String): String = raw
        .replace(Regex("\u001B\\[[;\\d]*[ -/]*[@-~]"), "")
        .replace(Regex("""(?i)(?:https?|socks[45]h?)://\S+"""), "<link>")
        .replace(Regex("""\s+"""), " ")
        .trim()

    internal fun mapFailure(raw: String): LumenExtractors.ExtractException {
        val text = cleanError(raw)
        val low = text.lowercase()
        val detail = text.take(500)
        runCatching { Log.w(TAG, "yt-dlp raw error: ${text.take(1500)}") }
        val firstError = text.lines().firstOrNull { it.contains("error", true) }?.trim()
            ?.removePrefix("ERROR:")?.trim()
            ?: text.take(160)
        return when {
            looksBrokenText(low) ->
                LumenExtractors.ExtractException(
                    "ENGINE_BROKEN",
                    "yt-dlp 运行组件异常",
                    "已尝试自动用内置版本修复；若仍失败请重新安装最新 APK。",
                    500, detail
                )
            low.contains("proxy") && (low.contains("unable to connect") || low.contains("refused") ||
                low.contains("cannot connect") || low.contains("failed") || low.contains("tunnel")) ->
                LumenExtractors.ExtractException(
                    "PROXY_ERROR",
                    "无法连接到代理服务器",
                    "请检查「代理设置」中的地址与端口，确认代理软件已开启并点击「测试连通性」。",
                    502, detail
                )
            (low.contains("sign in to confirm") && !low.contains("your age")) ||
                low.contains("not a bot") ->
                LumenExtractors.ExtractException(
                    "YOUTUBE_BOT_CHECK",
                    "YouTube 要求先完成人机验证",
                    "当前代理节点 IP 被 YouTube 触发风控。请切换其他地区/住宅代理节点，或在代理设置中配置可选站点 Cookies 后重试。",
                    403, detail
                )
            low.contains("login required") || low.contains("sign in") ||
                low.contains("private video") || low.contains("you need to log in") ||
                (low.contains("cookies") && low.contains("authentication")) ->
                LumenExtractors.ExtractException(
                    "LOGIN_REQUIRED",
                    "该内容需要登录后才能查看",
                    "仅支持公开内容或你本人账号有权访问的内容；可在「代理设置」配置可选站点 Cookies，或换一个公开链接。",
                    403, detail
                )
            low.contains("drm") ->
                LumenExtractors.ExtractException(
                    "DRM_PROTECTED",
                    "视频受 DRM 保护，无法在线播放",
                    "换一个没有 DRM 限制的公开片源。",
                    403, detail
                )
            low.contains("not available in your country") || low.contains("geo restricted") ||
                low.contains("geo-restricted") ->
                LumenExtractors.ExtractException(
                    "GEO_BLOCKED",
                    "该内容有地区限制",
                    "当前网络/代理所在地区无法访问，请切换代理地区或换一个片源。",
                    403, detail
                )
            low.contains("unsupported url") ->
                LumenExtractors.ExtractException(
                    "UNSUPPORTED_SITE",
                    "yt-dlp 暂不支持这个页面",
                    "确认链接是单条视频或图文帖子页面，而不是主页或搜索页。",
                    422, detail
                )
            low.contains("there is no video in this post") || low.contains("no video could be found in this tweet") ->
                LumenExtractors.ExtractException(
                    "NO_VIDEO_IN_POST",
                    "该帖子不含视频（可能是纯图文）",
                    "正在自动尝试图文轮播提取。",
                    422, detail
                )
            low.contains("http error 412") || low.contains("precondition failed") ||
                low.contains("http error 403") || low.contains("http error 429") ||
                low.contains("forbidden") || low.contains("too many requests") ->
                LumenExtractors.ExtractException(
                    "SITE_BLOCKED",
                    "站点限制了当前网络访问（${
                        Regex("""(?i)http error (\d{3})""").find(text)?.groupValues?.getOrNull(1) ?: "风控"
                    }）",
                    "可切换代理节点或稍后重试；也可点「更新到最新」同步 GitHub 最新 yt-dlp。",
                    502, detail
                )
            low.contains("timed out") || low.contains("timeout") || low.contains("ssl") ||
                low.contains("connection") || low.contains("network is unreachable") ||
                low.contains("failed to resolve") ->
                LumenExtractors.ExtractException(
                    "UPSTREAM_TIMEOUT",
                    "连接站点超时或失败",
                    "请打开「代理设置」核对系统代理或填入自定义代理（如 http://127.0.0.1:7890）后重试。",
                    504, detail
                )
            low.contains("video unavailable") || low.contains("this video is unavailable") ||
                low.contains("has been removed") || low.contains("does not exist") ||
                low.contains("http error 404") || low.contains("404 not found") ->
                LumenExtractors.ExtractException(
                    "VIDEO_UNAVAILABLE",
                    "内容不存在、已删除或不可查看",
                    "确认链接能在浏览器打开，或换一个公开链接。",
                    404, detail
                )
            low.contains("no video formats found") || low.contains("requested format is not available") ->
                LumenExtractors.ExtractException(
                    "NO_MEDIA",
                    "该页面没有可直接播放的视频流",
                    "可能是图文内容、需要登录，或只提供需要合并的分离音轨。",
                    422, detail
                )
            else -> LumenExtractors.ExtractException(
                "YTDLP_FAILED",
                "yt-dlp 解析失败：" + firstError.take(120).ifBlank { "未知错误" },
                "可点「更新到最新」同步 GitHub 上的 yt-dlp 提取器，或在「代理设置」测试连通性后重试。",
                502, detail
            )
        }
    }
}