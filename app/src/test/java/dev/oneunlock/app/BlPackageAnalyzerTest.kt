package dev.oneunlock.app

import dev.oneunlock.app.core.BlPackageAnalyzer
import dev.oneunlock.app.core.LoadPathStatus
import dev.oneunlock.app.core.PayloadBuilder
import dev.oneunlock.app.core.PayloadException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.GZIPOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class BlPackageAnalyzerTest {

    private fun dxeCore(): ByteArray {
        val s = javaClass.classLoader!!.getResourceAsStream("qcombds-dxe-core.bin")
        assumeTrue("Optional local fixture qcombds-dxe-core.bin missing", s != null)
        return s!!.use { it.readBytes() }
    }

    private fun gzip(data: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        GZIPOutputStream(out).use { it.write(data) }
        return out.toByteArray()
    }

    @Test
    fun verifiesRealQcomBdsLoadPathFromDxeFv() {
        val image = byteArrayOf(0x7f, 'E'.code.toByte(), 'L'.code.toByte(), 'F'.code.toByte()) +
            ByteArray(60) + gzip(dxeCore())
        val result = BlPackageAnalyzer.analyzeUefiImage(image)
        assertEquals(result.detail, LoadPathStatus.VERIFIED, result.loadPath)
        assertTrue(result.hasCodeXref)
        assertTrue(result.hasBootCall)
        assertEquals(1, result.dxeFvCount)
        assertNotNull(result.qcomBdsPeSha256)
        assertEquals(64, result.qcomBdsPeSha256!!.length)
        assertTrue(result.markers.any { it.contains("QuestLoadDebugToolsFv") })
        assertTrue(result.markers.any { it == "toolsfv" })
        assertTrue(result.markers.any { it == "tools.fv" })
        assertTrue(result.markers.any { it == "FV_Region" })
    }

    @Test
    fun detectsMissingQuestPathInsidePresentQcomBds() {
        val original = dxeCore()
        val needle = "QuestLoadDebugToolsFv".toByteArray(Charsets.US_ASCII)
        val at = indexOf(original, needle)
        assertTrue(at > 0)
        val modified = original.copyOf()
        modified[at] = 'X'.code.toByte()
        val image = ByteArray(64) + gzip(modified)
        val result = BlPackageAnalyzer.analyzeUefiImage(image)
        assertEquals(result.detail, LoadPathStatus.NO_LOAD_PATH, result.loadPath)
        assertFalse(result.hasCodeXref)
        assertFalse(result.hasBootCall)
        assertTrue(result.detail.contains("S23-style"))
    }

    @Test
    fun reportsNoQcomBdsWhenMarkersAreAbsent() {
        val original = dxeCore()
        val modified = original.copyOf()
        for (text in listOf("QuestLoadDebugToolsFv", "QcomBds.dll")) {
            var from = 0
            while (true) {
                val at = indexOf(modified, text.toByteArray(Charsets.US_ASCII), from)
                if (at < 0) break
                for (i in 0 until text.length) modified[at + i] = 0
                from = at + text.length
            }
        }
        val result = BlPackageAnalyzer.analyzeUefiImage(ByteArray(64) + gzip(modified))
        assertEquals(result.detail, LoadPathStatus.NO_QCOMBDS, result.loadPath)
    }

    @Test
    fun reportsUnverifiedWhenUefiImageHasNoSamsungDxeFv() {
        val result = BlPackageAnalyzer.analyzeUefiImage(ByteArray(1024) { 0x41 })
        assertEquals(LoadPathStatus.UNVERIFIED, result.loadPath)
    }

    @Test
    fun inspectsTarAndReportsMissingUefi() {
        val fakeElf = minimalElf()
        val tar = buildTar(mapOf("abl.elf" to fakeElf))
        val file = File.createTempFile("oneunlock-bl", ".tar.md5")
        try {
            file.writeBytes(tar)
            val result = BlPackageAnalyzer.inspect(file)
            assertEquals(LoadPathStatus.UNVERIFIED, result.loadPath)
            assertEquals(PayloadBuilder.sha256Hex(fakeElf), result.ablSha256)
            assertEquals(fakeElf.size, result.ablSize)
            assertTrue(result.detail.contains("uefi.elf"))
        } finally {
            file.delete()
        }
    }

    @Test
    fun inspectsZipWithFullTarAndVerifiesLoadPath() {
        val fakeElf = minimalElf()
        val uefi = byteArrayOf(0x7f, 'E'.code.toByte(), 'L'.code.toByte(), 'F'.code.toByte()) + ByteArray(60) + gzip(dxeCore())
        val innerTar = buildTar(mapOf("abl.elf" to fakeElf, "uefi.elf" to uefi))
        val zipFile = File.createTempFile("oneunlock-bl", ".zip")
        try {
            ZipOutputStream(zipFile.outputStream()).use { zip ->
                zip.putNextEntry(ZipEntry("BL_TEST_SM-S928B_TEST.tar.md5"))
                zip.write(innerTar)
                zip.closeEntry()
            }
            val result = BlPackageAnalyzer.inspect(zipFile)
            assertEquals(result.detail, LoadPathStatus.VERIFIED, result.loadPath)
            assertEquals(PayloadBuilder.sha256Hex(fakeElf), result.ablSha256)
            assertEquals(PayloadBuilder.sha256Hex(uefi), result.uefiSha256)
            assertEquals(uefi.size, result.uefiSize)
        } finally {
            zipFile.delete()
        }
    }

    @Test
    fun inspectsTarWithRawUefiImg() {
        val uefi = ByteArray(64) + gzip(dxeCore())
        val tar = buildTar(mapOf("abl.elf" to minimalElf(), "uefi.img" to uefi))
        val file = File.createTempFile("oneunlock-bl", ".tar.md5")
        try {
            file.writeBytes(tar)
            val result = BlPackageAnalyzer.inspect(file)
            assertEquals(result.detail, LoadPathStatus.VERIFIED, result.loadPath)
            assertEquals(PayloadBuilder.sha256Hex(uefi), result.uefiSha256)
        } finally {
            file.delete()
        }
    }

    @Test
    fun rejectsInputWithoutAbl() {
        val tar = buildTar(mapOf("uefi.elf" to minimalElf()))
        val file = File.createTempFile("oneunlock-bl", ".tar.md5")
        try {
            file.writeBytes(tar)
            try {
                BlPackageAnalyzer.inspect(file)
                org.junit.Assert.fail("expected missing abl to fail")
            } catch (e: PayloadException) {
                assertTrue(e.message!!.contains("abl.elf"))
            }
        } finally {
            file.delete()
        }
    }

    private fun minimalElf(): ByteArray {
        val b = ByteArray(64)
        b[0] = 0x7f; b[1] = 'E'.code.toByte(); b[2] = 'L'.code.toByte(); b[3] = 'F'.code.toByte()
        b[4] = 1
        return b
    }

    private fun buildTar(members: Map<String, ByteArray>): ByteArray {
        val out = ByteArrayOutputStream()
        for ((name, data) in members) {
            val head = ByteArray(512)
            val nameBytes = name.toByteArray(Charsets.UTF_8)
            System.arraycopy(nameBytes, 0, head, 0, nameBytes.size)
            val sizeOctal = String.format("%011o", data.size).toByteArray(Charsets.US_ASCII)
            System.arraycopy(sizeOctal, 0, head, 124, sizeOctal.size)
            head[156] = '0'.code.toByte()
            "ustar".toByteArray(Charsets.US_ASCII).let { System.arraycopy(it, 0, head, 257, it.size) }
            out.write(head)
            out.write(data)
            val pad = (512 - (data.size % 512)) % 512
            out.write(ByteArray(pad))
        }
        out.write(ByteArray(1024))
        return out.toByteArray()
    }

    private fun indexOf(data: ByteArray, needle: ByteArray, from: Int = 0): Int {
        if (needle.isEmpty() || needle.size > data.size) return -1
        var i = from
        while (i <= data.size - needle.size) {
            var j = 0
            while (j < needle.size && data[i + j] == needle[j]) j++
            if (j == needle.size) return i
            i++
        }
        return -1
    }
}
