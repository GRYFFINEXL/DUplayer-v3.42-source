package com.duplayer.app.data

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import org.json.JSONObject
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * 哔哩哔哩登录态：用户在应用内官方登录页完成登录后，只保存站点下发的会话 Cookie，
 * 用 Android Keystore AES-GCM 加密写入应用私有目录；下次解析 B 站视频自动复用。
 *
 * 只用于用户本人账号有权访问的内容（网页端允许的画质由 B 站接口实际返回决定），
 * 不绕过登录墙、大会员限制或 DRM，也不上传、不写入日志。
 */
object BiliCookies {
    private val REQUIRED = listOf("SESSDATA", "DedeUserID")

    /** 允许持久化的 B 站 Cookie 名（白名单，避免保存无关追踪/第三方 Cookie）。 */
    private val ALLOWED = setOf(
        "SESSDATA", "bili_jct", "DedeUserID", "DedeUserID__ckMd5", "sid",
        "buvid3", "buvid4", "buvid_fp", "buvid_fp_plain", "b_nut", "b_lsid",
        "CURRENT_FNVAL", "CURRENT_QUALITY", "rpdid", "blackside_state",
        "fingerprint", "fingerprint3", "home_feed_column", "browser_resolution"
    )

    fun sanitize(raw: String): String {
        val text = raw.trim().removePrefix("Cookie:").removePrefix("cookie:").trim()
        if (text.isEmpty()) return ""
        val out = LinkedHashMap<String, String>()
        text.split(';').forEach { part ->
            val i = part.indexOf('=')
            if (i <= 0) return@forEach
            val k = part.substring(0, i).trim()
            val v = part.substring(i + 1).trim()
            if (k.isNotEmpty() && v.isNotEmpty() && (k in ALLOWED || k.startsWith("buvid"))) {
                out[k] = v
            }
        }
        return out.entries.joinToString("; ") { "${it.key}=${it.value}" }
    }

    fun isLoggedIn(cookie: String): Boolean {
        if (cookie.isBlank()) return false
        val map = parse(cookie)
        return REQUIRED.all { !map[it].isNullOrBlank() }
    }

    /** 合并用户 Cookie 与匿名 buvid；同名时以用户会话为准，不重复拼接。 */
    fun merge(userCookie: String, autoBuvid: String?): String {
        val map = LinkedHashMap<String, String>()
        parse(userCookie).forEach { (k, v) -> map[k] = v }
        parse(autoBuvid.orEmpty()).forEach { (k, v) -> if (map[k].isNullOrBlank()) map[k] = v }
        return map.entries.joinToString("; ") { "${it.key}=${it.value}" }
    }

    private fun parse(cookie: String): Map<String, String> {
        val map = LinkedHashMap<String, String>()
        cookie.split(';').forEach { part ->
            val i = part.indexOf('=')
            if (i > 0) {
                val k = part.substring(0, i).trim()
                val v = part.substring(i + 1).trim()
                if (k.isNotEmpty() && v.isNotEmpty()) map[k] = v
            }
        }
        return map
    }
}

object BiliAuth {
    const val DISCLOSURE =
        "登录态仅保存哔哩哔哩官方页面下发的会话 Cookie（Android Keystore 加密、仅本机私有目录），" +
            "用于你本人账号可访问的内容；画质以网页接口实际返回为准，不绕过大会员或付费限制。"

    private const val KEYSTORE = "AndroidKeyStore"
    private const val ALIAS = "duplayer_bili_v1"
    private const val FILE = "bili_auth.bin"
    private const val IV_LEN = 12

    @Volatile private var cache: String? = null
    @Volatile private var loaded = false

    private fun key(): SecretKey? = try {
        val ks = KeyStore.getInstance(KEYSTORE).apply { load(null) }
        (ks.getEntry(ALIAS, null) as? KeyStore.SecretKeyEntry)?.secretKey ?: run {
            val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE)
            gen.init(
                KeyGenParameterSpec.Builder(
                    ALIAS,
                    KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
                )
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .build()
            )
            gen.generateKey()
        }
    } catch (_: Throwable) { null }

    private fun file(ctx: Context): File =
        File(ctx.applicationContext.noBackupFilesDir, FILE)

    @Synchronized
    fun cookieHeader(ctx: Context?): String {
        ctx ?: return ""
        if (!loaded) {
            cache = readDisk(ctx)
            loaded = true
        }
        return cache.orEmpty()
    }

    private fun readDisk(ctx: Context): String? {
        val bytes = file(ctx).takeIf { it.isFile }?.readBytes() ?: return null
        if (bytes.size <= IV_LEN) return null
        return try {
            val k = key() ?: return null
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            c.init(Cipher.DECRYPT_MODE, k, GCMParameterSpec(128, bytes.copyOf(IV_LEN)))
            val text = String(c.doFinal(bytes.copyOfRange(IV_LEN, bytes.size)), Charsets.UTF_8)
            text.takeIf { it.isNotBlank() }
        } catch (_: Throwable) { null }
    }

    /** 保存官方登录页产生的 Cookie；未包含 SESSDATA/DedeUserID 时不覆盖旧值。 */
    @Synchronized
    fun save(ctx: Context, rawCookie: String): Boolean {
        val clean = BiliCookies.sanitize(rawCookie)
        // 不完整登录态不落盘、不覆盖已有的有效会话
        if (!BiliCookies.isLoggedIn(clean)) return false
        val k = key() ?: return false
        return try {
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            c.init(Cipher.ENCRYPT_MODE, k)
            val iv = c.iv
            val body = c.doFinal(clean.toByteArray(Charsets.UTF_8))
            file(ctx).writeBytes(iv + body)
            cache = clean
            loaded = true
            true
        } catch (_: Throwable) { false }
    }

    @Synchronized
    fun clear(ctx: Context) {
        runCatching { file(ctx).delete() }
        cache = ""
        loaded = true
    }

    fun isLoggedIn(ctx: Context?): Boolean = BiliCookies.isLoggedIn(cookieHeader(ctx))

    fun statusJson(ctx: Context): JSONObject {
        val cookie = cookieHeader(ctx)
        val loggedIn = BiliCookies.isLoggedIn(cookie)
        val uid = Regex("""(?:^|;\s*)DedeUserID=([^;]+)""").find(cookie)?.groupValues?.getOrNull(1)
        return JSONObject()
            .put("ok", true)
            .put("configured", cookie.isNotBlank())
            .put("logged_in", loggedIn)
            .put("uid", uid ?: JSONObject.NULL)
            .put("disclosure", DISCLOSURE)
    }
}
