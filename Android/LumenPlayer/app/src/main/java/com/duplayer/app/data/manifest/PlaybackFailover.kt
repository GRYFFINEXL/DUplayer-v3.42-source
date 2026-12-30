package com.duplayer.app.data.manifest

/**
 * 播放失败自动故障切换：同画质备用地址 → 下一个兼容档位 → 才报错。
 *
 * 显式约束：
 *  - 同一个已失败候选绝不重复尝试（FORMAT_ERROR / DECODE_ERROR 不再无限重试损坏地址）；
 *  - 每次自动降级都产生可展示、可写日志的证据；
 *  - 不做手工 <audio> 同步：需要分离音轨的候选只能交给单一播放器（Media3/MSE）。
 */
data class FailoverAttempt(
    val candidate: VideoCandidate,
    val url: String,
    val tier: String,
    val step: FailoverStep,
    val downgraded: Boolean,
    val message: String,
    val evidence: String,
    val attemptIndex: Int
)

enum class FailoverStep { PRIMARY, SAME_TIER_BACKUP, NEXT_TIER, EXHAUSTED }

class PlaybackFailover(private val manifest: MediaManifest) {

    private val candidates = manifest.videoCandidates.filter { it.compatibility != CompatibilityTier.INVALID }
    private val visited = LinkedHashSet<String>()
    private var index = 0
    private var attempts = 0
    val history = ArrayList<String>()

    private fun key(c: VideoCandidate, url: String) = "${c.formatId.orEmpty()}|${MediaIdentity.canonical(url)}"

    fun current(): FailoverAttempt? {
        val c = candidates.getOrNull(index) ?: return null
        attempts++
        val k = key(c, c.url)
        visited += k
        val ev = "attempt=$attempts step=PRIMARY tier=${c.tierLabel} url=${MediaIdentity.canonical(c.url)} " +
            "compat=${c.compatibility} probe=${c.probe?.headerKind ?: "none"}"
        history += ev
        return FailoverAttempt(c, c.url, c.tierLabel, FailoverStep.PRIMARY, false,
            "正在播放 ${c.tierLabel}", ev, attempts)
    }

    /** 返回下一次尝试；null 表示已穷尽、应向用户报错。 */
    fun onFailure(code: String, failedUrl: String): FailoverAttempt? {
        val cur = candidates.getOrNull(index)
        history += "failure=$code url=${MediaIdentity.canonical(failedUrl)}"
        if (cur == null) return exhausted(code)

        // ① 同画质备用：先同档位的其他候选，再当前候选自身的 backups
        val sameTier = candidates.withIndex().filter { (i, c) ->
            i > index && c.tierLabel == cur.tierLabel &&
                key(c, c.url) !in visited && c.compatibility.rank <= cur.compatibility.rank + 1
        }
        for ((i, c) in sameTier) {
            val k = key(c, c.url)
            if (k in visited) continue
            visited += k
            index = i
            attempts++
            val ev = "attempt=$attempts step=SAME_TIER_BACKUP tier=${c.tierLabel} " +
                "url=${MediaIdentity.canonical(c.url)} compat=${c.compatibility} after=$code"
            history += ev
            return FailoverAttempt(c, c.url, c.tierLabel, FailoverStep.SAME_TIER_BACKUP, false,
                "同画质备用地址接管（原地址 $code）", ev, attempts)
        }
        for (b in cur.backups) {
            val k = key(cur, b)
            if (k in visited || b == failedUrl) continue
            visited += k
            attempts++
            val ev = "attempt=$attempts step=SAME_TIER_BACKUP tier=${cur.tierLabel} " +
                "url=${MediaIdentity.canonical(b)} backupOf=${MediaIdentity.canonical(cur.url)} after=$code"
            history += ev
            return FailoverAttempt(cur.copy(url = b), b, cur.tierLabel, FailoverStep.SAME_TIER_BACKUP, false,
                "同画质备用地址接管（原地址 $code）", ev, attempts)
        }

        // ② 下一个兼容档位（按统一排序顺序，跳过已访问与不兼容层级）
        for (i in index + 1 until candidates.size) {
            val c = candidates[i]
            val k = key(c, c.url)
            if (k in visited) continue
            if (c.compatibility == CompatibilityTier.INVALID) continue
            visited += k
            index = i
            attempts++
            val ev = "attempt=$attempts step=NEXT_TIER from=${cur.tierLabel} to=${c.tierLabel} " +
                "url=${MediaIdentity.canonical(c.url)} compat=${c.compatibility} after=$code"
            history += ev
            return FailoverAttempt(c, c.url, c.tierLabel, FailoverStep.NEXT_TIER, true,
                "已自动降级到 ${c.tierLabel}（原画质 $code，播放中画质以播放器回调为准）", ev, attempts)
        }
        return exhausted(code)
    }

    private fun exhausted(code: String): FailoverAttempt? {
        history += "exhausted=$code attempts=$attempts candidates=${candidates.size}"
        return null
    }

    /** 供 UI/HUD 与日志证据输出。 */
    fun evidenceReport(): String = history.joinToString("\n")
}
