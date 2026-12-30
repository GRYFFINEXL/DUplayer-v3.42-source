package com.duplayer.app.data

/** Cookie 归属站点的归一化与匹配（纯逻辑）。Cookie 只发给它所属的站点。 */
internal object CookieScope {
    private val ALIASES = mapOf(
        "youtu.be" to "youtube.com",
        "twitter.com" to "x.com",
        "instagr.am" to "instagram.com",
    )

    /** 接受域名或完整链接；无法确认是站点域名时返回 null。 */
    fun site(input: String): String? {
        val host = input.trim().lowercase()
            .substringAfter("://").substringBefore('/').substringBefore('?').substringBefore('#')
            .substringAfterLast('@').substringBefore(':')
            .removePrefix(".").removePrefix("www.").removePrefix("m.")
        if (!Regex("""[a-z0-9-]+(\.[a-z0-9-]+)+""").matches(host)) return null
        return ALIASES[host] ?: host
    }

    /** 跳转后的主机与起始主机是否同属一个站点（相同主机，或末两级域名一致的域名）。 */
    fun sameSite(a: String, b: String): Boolean {
        val x = a.lowercase()
        val y = b.lowercase()
        if (x == y) return true
        fun base(h: String) = h.split('.').takeLast(2).joinToString(".")
        val named = x.any { it.isLetter() } && y.any { it.isLetter() } && '.' in x
        return named && base(x) == base(y)
    }

    fun applies(site: String, targetHost: String): Boolean {
        val target = site(targetHost) ?: return false
        return target == site || target.endsWith(".$site")
    }
}
