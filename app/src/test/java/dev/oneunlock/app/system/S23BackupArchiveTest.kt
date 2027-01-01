package dev.oneunlock.app.system

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files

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
            val extracted = S23BackupArchive.extract(ByteArrayInputStream(out.toByteArray()), dst)
            assertEquals(S23Partitions.all.size, extracted.size)
            for (p in S23Partitions.all) {
                val a = File(src, p.fileName).readBytes()
                val b = File(dst, p.fileName).readBytes()
                assertTrue(p.name, a.contentEquals(b))
                assertEquals(info.parts[p.fileName]!!.sha256, extracted[p.fileName]!!.sha256)
            }
        } finally {
            src.deleteRecursively()
            dst.deleteRecursively()
        }
    }
}
