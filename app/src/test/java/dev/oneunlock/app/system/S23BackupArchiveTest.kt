package dev.oneunlock.app.system

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class S23BackupArchiveTest {
    @Test
    fun exportsAndImportsAllPartitions() {
        val src = Files.createTempDirectory("s23-archive-src").toFile()
        val dst = Files.createTempDirectory("s23-archive-dst").toFile()
        try {
            for (p in S23Partitions.all) {
                val f = File(src, p.fileName)
                val size = p.blocks * 4096
                val bytes = ByteArray(size)
                val tag = p.name.toByteArray()
                for (i in 0 until minOf(bytes.size, 4096)) bytes[i] = tag[i % tag.size]
                f.writeBytes(bytes)
            }
            val out = ByteArrayOutputStream()
            val info = S23BackupArchive.writeArchive(out, src, created = 123L)
            assertEquals(S23Partitions.all.size, info.parts.size)
            File(dst, "param_before_latch.img").writeBytes(ByteArray(16))
            File(dst, "logfs_before_latch.img").writeBytes(ByteArray(16))
            val extracted = S23BackupArchive.extract(ByteArrayInputStream(out.toByteArray()), dst)
            assertEquals(S23Partitions.all.size, extracted.size)
            for (p in S23Partitions.all) {
                val a = File(src, p.fileName).readBytes()
                val b = File(dst, p.fileName).readBytes()
                assertTrue(p.name, a.contentEquals(b))
                assertEquals(info.parts[p.fileName]!!.sha256, extracted[p.fileName]!!.sha256)
            }
            assertFalse(File(dst, "param_before_latch.img").exists())
            assertFalse(File(dst, "logfs_before_latch.img").exists())
        } finally {
            src.deleteRecursively()
            dst.deleteRecursively()
        }
    }

    @Test
    fun rejectsWrongSizedOptionalLatchBackup() {
        val dst = Files.createTempDirectory("s23-archive-dst").toFile()
        try {
            val bad = ByteArray(16) { 0x41 }
            val sha = MessageDigest.getInstance("SHA-256").digest(bad).joinToString("") { "%02x".format(it.toInt() and 0xff) }
            val zipBytes = ByteArrayOutputStream().apply {
                ZipOutputStream(this).use { zip ->
                    zip.putNextEntry(ZipEntry("param_before_latch.img"))
                    zip.write(bad)
                    zip.closeEntry()
                    zip.putNextEntry(ZipEntry("manifest.txt"))
                    zip.write("version=1\ncreated=1\nparam_before_latch.img=$sha:${bad.size}\n".toByteArray())
                    zip.closeEntry()
                }
            }.toByteArray()
            var failed = false
            try {
                S23BackupArchive.extract(ByteArrayInputStream(zipBytes), dst)
            } catch (e: IOException) {
                failed = true
                assertTrue(e.message!!, e.message!!.contains("bad size"))
            }
            assertTrue("expected wrong-sized optional backup to be rejected", failed)
            assertFalse(File(dst, "param_before_latch.img").exists())
        } finally {
            dst.deleteRecursively()
        }
    }
}
