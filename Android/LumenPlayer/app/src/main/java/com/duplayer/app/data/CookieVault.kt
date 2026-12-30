package com.duplayer.app.data

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * v3.34：Cookies 只是「用户可选的身份验证输入」，不是绕过访问权限的手段。
 *
 * 明确披露：用户自行粘贴的 Cookie 会被加密保存在应用私有目录，仅用于访问用户本人
 * 有权访问的公开/自有内容；不用于绕过登录墙、付费墙或 DRM，也不随日志、诊断 JSON 或
 * 前端会话明文外发。可随时清除。
 */
object CookieVault {
    const val DISCLOSURE =
        "Cookies 为可选的用户自有身份验证输入，使用 Android Keystore 加密保存在应用私有目录；" +
            "仅用于访问你本人有权访问的内容，不用于绕过登录墙、付费墙或 DRM，可随时清除。"

    private const val KEYSTORE = "AndroidKeyStore"
    private const val ALIAS = "duplayer_cookie_v1"
    private const val FILE = "cookie_vault.bin"
    private const val IV_LEN = 12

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

    /** 保存用户显式提供的 Cookie 及其所属站点；返回是否成功。 */
    fun save(ctx: Context, site: String, cookies: String): Boolean {
        val k = key() ?: return false
        return try {
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            c.init(Cipher.ENCRYPT_MODE, k)
            val iv = c.iv
            val body = c.doFinal("$site\n$cookies".toByteArray(Charsets.UTF_8))
            file(ctx).writeBytes(iv + body)
            true
        } catch (_: Throwable) { false }
    }

    /** 读取仅在内存中使用的明文 Cookie；不存在或解密失败返回 null。 */
    fun read(ctx: Context): String? {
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
     * 返回 (站点, Cookie)，仅当目标主机属于该站点；否则返回 null。
     * 旧版保存的数据没有站点信息，一律不发送，需重新保存。
     */
    fun readFor(ctx: Context, host: String): Pair<String, String>? {
        val text = read(ctx) ?: return null
        if ('\n' !in text) return null
        val site = text.substringBefore('\n')
        val cookies = text.substringAfter('\n')
        return if (cookies.isNotBlank() && CookieScope.applies(site, host)) site to cookies else null
    }

    fun has(ctx: Context): Boolean = file(ctx).isFile

    fun clear(ctx: Context): Boolean = runCatching {
        if (file(ctx).exists()) file(ctx).delete() else true
    }.getOrDefault(false)
}
