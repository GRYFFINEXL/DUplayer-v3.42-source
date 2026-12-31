package com.duplayer.app.data

import java.io.File
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

/** yt-dlp 更新包的校验与组装（纯 JVM 逻辑，可单元测试）。 */
internal object YtDlpPackaging {

    fun sha256(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    /** 期望值缺失或格式不对一律视为不通过。 */
    fun matches(file: File, expected: String?): Boolean =
        expected != null && expected.length == 64 && sha256(file).equals(expected, ignoreCase = true)

    /** 在 SHA2-256SUMS 中按完整文件名查找。 */
    fun sumFor(sums: String, name: String): String? = sums.lineSequence()
        .map { it.trim().split(Regex("\\s+")) }
        .firstOrNull { it.size == 2 && it[1].removePrefix("*") == name }
        ?.get(0)

    /** 从 PyPI requires_dist 中读取该 yt-dlp 版本锁定的 EJS 版本（兼容 == / ~= / >= PEP 508 约束）。 */
    fun requiredEjs(requiresDist: List<String>): String? = requiresDist.firstNotNullOfOrNull {
        Regex("""^yt-dlp-ejs\s*(?:==|~=|>=)\s*([0-9][0-9A-Za-z._-]*)""").find(it.trim())?.groupValues?.get(1)
    }

    /** yt-dlp wheel + 版本匹配的 EJS wheel → 可直接执行的 zipapp。 */
    fun buildZipapp(ytWheel: File, ejsWheel: File, out: File) {
        ZipOutputStream(out.outputStream().buffered()).use { zos ->
            val written = HashSet<String>()
            fun put(name: String, bytes: ByteArray) {
                if (!written.add(name)) return
                zos.putNextEntry(ZipEntry(name).apply { time = 0L })
                zos.write(bytes)
                zos.closeEntry()
            }
            for ((wheel, pkg) in listOf(ytWheel to "yt_dlp/", ejsWheel to "yt_dlp_ejs/")) {
                ZipFile(wheel).use { zip ->
                    for (e in zip.entries()) {
                        if (e.isDirectory || !e.name.startsWith(pkg)) continue
                        put(e.name, zip.getInputStream(e).use { it.readBytes() })
                    }
                }
                require(written.any { it.startsWith(pkg) }) { "wheel 缺少 $pkg" }
            }
            put("__main__.py", "from yt_dlp import main\nif __name__ == '__main__':\n    main()\n".toByteArray())
        }
    }
}
