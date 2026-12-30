package com.duplayer.app.data

import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

class YtDlpPackagingTest {
    private fun zip(vararg names: String): File {
        val f = File.createTempFile("whl", ".whl").apply { deleteOnExit() }
        ZipOutputStream(f.outputStream()).use { z ->
            names.forEach { z.putNextEntry(ZipEntry(it)); z.write(1); z.closeEntry() }
        }
        return f
    }

    @Test fun missingOrWrongHashIsRejected() {
        val f = File.createTempFile("hash", null).apply { writeText("abc"); deleteOnExit() }
        assertFalse(YtDlpPackaging.matches(f, null))
        assertFalse(YtDlpPackaging.matches(f, "0".repeat(64)))
        assertTrue(YtDlpPackaging.matches(f, YtDlpPackaging.sha256(f)))
    }

    @Test fun sumsLookupUsesExactName() {
        val sums = "aaa  yt-dlp.exe\nbbb  yt-dlp\n"
        assertEquals("bbb", YtDlpPackaging.sumFor(sums, "yt-dlp"))
        assertNull(YtDlpPackaging.sumFor(sums, "yt-dlp_linux"))
    }

    @Test fun readsPinnedEjsVersion() {
        assertEquals("0.9.0", YtDlpPackaging.requiredEjs(listOf("brotli", "yt-dlp-ejs==0.9.0; extra == \"default\"")))
        assertNull(YtDlpPackaging.requiredEjs(listOf("brotli")))
    }

    @Test fun zipappHoldsBothPackagesAndEntryPoint() {
        val out = File.createTempFile("zip", ".zip").apply { deleteOnExit() }
        YtDlpPackaging.buildZipapp(zip("yt_dlp/version.py"), zip("yt_dlp_ejs/__init__.py"), out)
        ZipFile(out).use { z ->
            listOf("yt_dlp/version.py", "yt_dlp_ejs/__init__.py", "__main__.py").forEach { assertNotNull(z.getEntry(it)) }
        }
    }

    @Test(expected = IllegalArgumentException::class) fun emptyEjsWheelFails() {
        val out = File.createTempFile("zip", ".zip").apply { deleteOnExit() }
        YtDlpPackaging.buildZipapp(zip("yt_dlp/version.py"), zip("other/x"), out)
    }
}
