package com.duplayer.app.data

/** Cookie 归属站点的归一化与匹配（纯逻辑）。Cookie 只发给它所属的站点。 */
internal object CookieScope {
    private val ALIASES = mapOf(
        "youtu.be" to "youtube.com",
        "twitter.com" to "x.com",
        "instagr.am" to "instagram.com",
    )

    private val TWO_LEVEL_PUBLIC_SUFFIXES = setOf(
        "co.uk", "org.uk", "ac.uk", "gov.uk", "me.uk",
        "com.cn", "net.cn", "org.cn", "gov.cn", "edu.cn",
        "com.au", "net.au", "org.au",
        "co.jp", "ne.jp", "or.jp", "ac.jp", "go.jp",
        "co.kr", "or.kr", "ne.kr",
        "com.tw", "org.tw", "net.tw",
        "com.hk", "org.hk", "net.hk",
        "com.sg", "com.my", "com.br", "com.mx", "com.tr", "com.vn",
        "co.nz", "co.in", "co.id", "co.th", "co.za"
    )

    /** 接受域名或完整链接；无法确认是站点域名时返回 null。 */
    fun site(input: String): String? {
        val host = input.trim().lowercase()
            .substringAfter("://").substringBefore('/').substringBefore('?').substringBefore('#')
            .substringAfterLast('@').substringBefore(':')
            .removePrefix(".").removePrefix("www.").removePrefix("m.").removePrefix("mobile.")
        if (!Regex("""[a-z0-9-]+(\.[a-z0-9-]+)+""").matches(host)) return null
        return ALIASES[host] ?: host
    }

    /** 跳转后的主机与起始主机是否同属一个可注册站点（兼容常见双段公共后缀，如 .co.uk / .com.cn）。 */
    fun sameSite(a: String, b: String): Boolean {
        val x = a.trim().lowercase().trimEnd('.')
        val y = b.trim().lowercase().trimEnd('.')
        if (x == y) return true
        val named = x.any { it.isLetter() } && y.any { it.isLetter() } && '.' in x && '.' in y
        if (!named) return false
        return registrableDomain(x) == registrableDomain(y)
    }

    private fun registrableDomain(host: String): String {
        val labels = host.split('.').filter { it.isNotEmpty() }
        if (labels.size <= 2) return labels.joinToString(".")
        val lastTwo = "${labels[labels.size - 2]}.${labels[labels.size - 1]}"
        return if (lastTwo in TWO_LEVEL_PUBLIC_SUFFIXES && labels.size >= 3) {
            labels.takeLast(3).joinToString(".")
        } else {
            lastTwo
        }
    }

    fun applies(site: String, targetHost: String): Boolean {
        val normSite = site(site) ?: site.trim().lowercase()
        val target = site(targetHost) ?: return false
        return target == normSite || target.endsWith(".$normSite")
    }
}
