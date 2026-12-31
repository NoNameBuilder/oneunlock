package dev.oneunlock.app.system

import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class BackupArchiveTest {
    private lateinit var dir: File

    @Before
    fun setUp() {
        dir = File(System.getProperty("java.io.tmpdir"), "oneunlock-backup-" + UUID.randomUUID())
        dir.mkdirs()
    }

    @After
    fun tearDown() {
        dir.deleteRecursively()
    }

    private fun file(name: String, bytes: ByteArray): File = File(dir, name).apply { writeBytes(bytes) }

    private fun zip(vararg entries: Pair<String, ByteArray>): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { z ->
            for ((name, bytes) in entries) {
                z.putNextEntry(ZipEntry(name))
                z.write(bytes)
                z.closeEntry()
            }
        }
        return out.toByteArray()
    }

    private fun manifest(sha: String, size: Long, persistentSha: String? = null, version: Int = 1): ByteArray = buildString {
        appendLine("version=$version")
        appendLine("sha256=$sha")
        appendLine("size=$size")
        if (persistentSha != null) appendLine("persistent_sha256=$persistentSha")
        appendLine("created=123456789")
    }.toByteArray()

    private fun expectFailure(block: () -> Unit): IOException {
        try {
            block()
        } catch (e: IOException) {
            return e
        }
        throw AssertionError("expected IOException")
    }

    @Test
    fun roundTripsToolsAndPersistentWithManifest() {
        val tools = ByteArray(1024) { (it * 7).toByte() }
        val persistent = ByteArray(2048) { (it * 3).toByte() }
        val toolsFile = file("tools.bin", tools)
        val persistentFile = file("persistent.bin", persistent)
        val out = ByteArrayOutputStream()
        val info = BackupArchive.writeArchive(out, toolsFile, persistentFile, 42L)
        assertEquals(1024L, info.size)
        assertEquals(PayloadBuilderSha.of(tools), info.sha256)
        assertEquals(PayloadBuilderSha.of(persistent), info.persistentSha256)

        val toolsTemp = File(dir, "tools.import")
        val persistentTemp = File(dir, "persistent.import")
        val extracted = BackupArchive.extract(ByteArrayInputStream(out.toByteArray()), toolsTemp, persistentTemp)
        assertEquals(1, extracted.manifest.version)
        assertEquals(info.sha256, extracted.manifest.sha256)
        assertEquals(1024L, extracted.manifest.size)
        assertEquals(info.persistentSha256, extracted.manifest.persistentSha256)
        assertEquals(42L, extracted.manifest.created)
        assertEquals(1024L, extracted.toolsSize)
        assertEquals(2048L, extracted.persistentSize)
        assertArrayEquals(tools, toolsTemp.readBytes())
        assertArrayEquals(persistent, persistentTemp.readBytes())
    }

    @Test
    fun roundTripsWithoutPersistent() {
        val tools = ByteArray(512) { it.toByte() }
        val toolsFile = file("tools.bin", tools)
        val out = ByteArrayOutputStream()
        val info = BackupArchive.writeArchive(out, toolsFile, null, 7L)
        assertNull(info.persistentSha256)
        val extracted = BackupArchive.extract(
            ByteArrayInputStream(out.toByteArray()),
            File(dir, "tools.import"),
            File(dir, "persistent.import")
        )
        assertNull(extracted.persistentSha256)
        assertNull(extracted.persistentSize)
        assertEquals(info.sha256, extracted.toolsSha256)
    }

    @Test
    fun rejectsTamperedToolsChecksum() {
        val tools = ByteArray(512) { it.toByte() }
        val data = zip(
            "toolsfv-orig.bin" to tools,
            "manifest.txt" to manifest("0".repeat(64), 512)
        )
        val e = expectFailure {
            BackupArchive.extract(ByteArrayInputStream(data), File(dir, "t"), File(dir, "p"))
        }
        assertTrue(e.message!!.contains("checksum"))
        assertFalse(File(dir, "t").exists())
    }

    @Test
    fun rejectsMissingManifest() {
        val data = zip("toolsfv-orig.bin" to ByteArray(512))
        val e = expectFailure {
            BackupArchive.extract(ByteArrayInputStream(data), File(dir, "t"), File(dir, "p"))
        }
        assertTrue(e.message!!.contains("manifest"))
    }

    @Test
    fun rejectsManifestDeclaringMissingPersistent() {
        val tools = ByteArray(512) { it.toByte() }
        val data = zip(
            "toolsfv-orig.bin" to tools,
            "manifest.txt" to manifest(PayloadBuilderSha.of(tools), 512, PayloadBuilderSha.of(ByteArray(512)))
        )
        val e = expectFailure {
            BackupArchive.extract(ByteArrayInputStream(data), File(dir, "t"), File(dir, "p"))
        }
        assertTrue(e.message!!.contains("persistent-orig.bin"))
    }

    @Test
    fun rejectsWrongPersistentChecksum() {
        val tools = ByteArray(512) { it.toByte() }
        val persistent = ByteArray(512) { 9 }
        val data = zip(
            "toolsfv-orig.bin" to tools,
            "persistent-orig.bin" to persistent,
            "manifest.txt" to manifest(PayloadBuilderSha.of(tools), 512, "1".repeat(64))
        )
        val e = expectFailure {
            BackupArchive.extract(ByteArrayInputStream(data), File(dir, "t"), File(dir, "p"))
        }
        assertTrue(e.message!!.contains("persistent checksum"))
    }

    @Test
    fun rejectsDuplicateEntries() {
        val tools = ByteArray(512) { it.toByte() }
        val data = zip(
            "toolsfv-orig.bin" to tools,
            "nested/toolsfv-orig.bin" to tools,
            "manifest.txt" to manifest(PayloadBuilderSha.of(tools), 512)
        )
        val e = expectFailure {
            BackupArchive.extract(ByteArrayInputStream(data), File(dir, "t"), File(dir, "p"))
        }
        assertTrue(e.message!!.contains("duplicate"))
    }

    @Test
    fun rejectsUnalignedTools() {
        val tools = ByteArray(513) { it.toByte() }
        val data = zip(
            "toolsfv-orig.bin" to tools,
            "manifest.txt" to manifest(PayloadBuilderSha.of(tools), 513)
        )
        val e = expectFailure {
            BackupArchive.extract(ByteArrayInputStream(data), File(dir, "t"), File(dir, "p"))
        }
        assertTrue(e.message!!.contains("512"))
    }

    @Test
    fun rejectsUnsupportedManifestVersionAndBadHash() {
        val tools = ByteArray(512) { it.toByte() }
        val v2 = zip(
            "toolsfv-orig.bin" to tools,
            "manifest.txt" to manifest(PayloadBuilderSha.of(tools), 512, version = 2)
        )
        val e1 = expectFailure {
            BackupArchive.extract(ByteArrayInputStream(v2), File(dir, "t"), File(dir, "p"))
        }
        assertTrue(e1.message!!.contains("version"))
        val badHash = zip(
            "toolsfv-orig.bin" to tools,
            "manifest.txt" to manifest("not-a-sha", 512)
        )
        val e2 = expectFailure {
            BackupArchive.extract(ByteArrayInputStream(badHash), File(dir, "t"), File(dir, "p"))
        }
        assertTrue(e2.message!!.contains("checksum"))
    }

    @Test
    fun refusesMissingOrUnalignedExportInput() {
        val missing = File(dir, "missing.bin")
        expectFailure { BackupArchive.writeArchive(ByteArrayOutputStream(), missing, null) }
        val odd = file("odd.bin", ByteArray(513))
        expectFailure { BackupArchive.writeArchive(ByteArrayOutputStream(), odd, null) }
        expectFailure { BackupArchive.sha256File(missing) }
    }

    private object PayloadBuilderSha {
        fun of(bytes: ByteArray): String {
            val digest = java.security.MessageDigest.getInstance("SHA-256").digest(bytes)
            return digest.joinToString("") { "%02x".format(it.toInt() and 0xff) }
        }
    }
}
