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
 * v3.43：Cookies 只是「用户可选的身份验证输入」，支持多站点分别加密保存，不是绕过访问权限的手段。
 *
 * 明确披露：用户自行粘贴的 Cookie 会被加密保存在应用私有目录，仅用于访问用户本人
 * 有权访问的公开/自有内容；不用于绕过登录墙、付费墙或 DRM，也不随日志、诊断 JSON 或
 * 前端会话明文外发。可按站点或全部随时清除。
 */
object CookieVault {
    const val DISCLOSURE =
        "Cookies 为可选的用户自有身份验证输入，使用 Android Keystore 加密保存在应用私有目录；" +
            "仅用于访问你本人有权访问的内容，不用于绕过登录墙、付费墙或 DRM，可随时清除。"

    private const val KEYSTORE = "AndroidKeyStore"
    private const val ALIAS = "duplayer_cookie_v1"
    private const val FILE = "cookie_vault.bin"
    private const val IV_LEN = 12
    private val vaultLock = Any()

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

    private fun readMapLocked(ctx: Context): LinkedHashMap<String, String> {
        val out = LinkedHashMap<String, String>()
        val raw = readRawLocked(ctx) ?: return out
        val trimmed = raw.trim()
        if (trimmed.startsWith("{")) {
            val parsed = runCatching {
                val root = JSONObject(trimmed)
                val sites = root.optJSONObject("sites") ?: root
                val keys = sites.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    val v = sites.optString(k).trim()
                    val norm = CookieScope.site(k) ?: k.trim().lowercase()
                    if (norm.isNotBlank() && v.isNotBlank()) out[norm] = v
                }
                true
            }.getOrDefault(false)
            if (parsed) return out
        }
        // Backward-compatible legacy single-site format: "<site>\n<cookies>"
        if ('\n' in raw) {
            val site = CookieScope.site(raw.substringBefore('\n')) ?: raw.substringBefore('\n').trim().lowercase()
            val cookies = raw.substringAfter('\n').trim()
            if (site.isNotBlank() && cookies.isNotBlank()) out[site] = cookies
        }
        return out
    }

    private fun writeMapLocked(ctx: Context, map: Map<String, String>): Boolean {
        if (map.isEmpty()) {
            return runCatching {
                val f = file(ctx)
                if (f.exists()) f.delete() else true
            }.getOrDefault(false)
        }
        val k = key() ?: return false
        return try {
            val sitesObj = JSONObject()
            map.forEach { (site, cookies) ->
                if (site.isNotBlank() && cookies.isNotBlank()) sitesObj.put(site, cookies)
            }
            val payload = JSONObject().put("v", 2).put("sites", sitesObj).toString()
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            c.init(Cipher.ENCRYPT_MODE, k)
            val iv = c.iv
            val body = c.doFinal(payload.toByteArray(Charsets.UTF_8))
            val target = file(ctx)
            val tmp = File(target.parentFile, "$FILE.tmp")
            tmp.writeBytes(iv + body)
            if (!tmp.renameTo(target)) {
                tmp.copyTo(target, overwrite = true)
                runCatching { tmp.delete() }
            }
            true
        } catch (_: Throwable) { false }
    }

    /** 保存用户显式提供的 Cookie 及其所属站点（保留其他已保存站点）；返回是否成功。 */
    fun save(ctx: Context, site: String, cookies: String): Boolean = synchronized(vaultLock) {
        val normSite = CookieScope.site(site) ?: return false
        val cleanCookies = cookies.trim().removePrefix("Cookie:").removePrefix("cookie:").trim()
        val map = readMapLocked(ctx)
        if (cleanCookies.isBlank()) map.remove(normSite) else map[normSite] = cleanCookies
        writeMapLocked(ctx, map)
    }

    /** 读取仅在内存中使用的明文原文；不存在或解密失败返回 null。 */
    fun read(ctx: Context): String? = synchronized(vaultLock) { readRawLocked(ctx) }

    private fun readRawLocked(ctx: Context): String? {
        val k = key() ?: return null
        val bytes = file(ctx).takeIf { it.isFile }?.readBytes() ?: return null
        if (bytes.size <= IV_LEN) return null
        return try {
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            c.init(Cipher.DECRYPT_MODE, k, GCMParameterSpec(128, bytes.copyOf(IV_LEN)))
            String(c.doFinal(bytes.copyOfRange(IV_LEN, bytes.size)), Charsets.UTF_8).takeIf { it.isNotBlank() }
        } catch (_: Throwable) { null }
    }

    /**
     * 返回 (站点, Cookie)，仅当目标主机属于已配置站点；优先匹配最精确域名，否则返回 null。
     */
    fun readFor(ctx: Context, host: String): Pair<String, String>? = synchronized(vaultLock) {
        val map = readMapLocked(ctx)
        map.entries
            .filter { (site, cookies) -> cookies.isNotBlank() && CookieScope.applies(site, host) }
            .maxByOrNull { it.key.length }
            ?.let { it.key to it.value }
    }

    /** 返回已配置 Cookie 的站点域名列表（绝不返回 Cookie 明文）。 */
    fun configuredSites(ctx: Context): List<String> = synchronized(vaultLock) {
        readMapLocked(ctx).keys.sorted()
    }

    fun has(ctx: Context): Boolean = synchronized(vaultLock) {
        readMapLocked(ctx).isNotEmpty()
    }

    fun clearSite(ctx: Context, site: String): Boolean = synchronized(vaultLock) {
        val normSite = CookieScope.site(site) ?: site.trim().lowercase()
        val map = readMapLocked(ctx)
        map.remove(normSite)
        writeMapLocked(ctx, map)
    }

    fun clear(ctx: Context): Boolean = synchronized(vaultLock) {
        runCatching {
            val f = file(ctx)
            if (f.exists()) f.delete() else true
        }.getOrDefault(false)
    }
}
