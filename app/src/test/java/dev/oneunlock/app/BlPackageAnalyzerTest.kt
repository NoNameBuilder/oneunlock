package dev.oneunlock.app

import dev.oneunlock.app.core.BlPackageAnalyzer
import dev.oneunlock.app.core.LoadPathStatus
import dev.oneunlock.app.core.PayloadBuilder
import dev.oneunlock.app.core.PayloadException
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.util.zip.GZIPOutputStream
import org.tukaani.xz.LZMA2Options
import org.tukaani.xz.LZMAOutputStream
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
    fun inspectsTarWithLz4UefiFrameUsingBlockChecksum() {
        val uefi = byteArrayOf(0x7f, 'E'.code.toByte(), 'L'.code.toByte(), 'F'.code.toByte()) + ByteArray(60) + gzip(dxeCore())
        fun le32(v: Int) = byteArrayOf(
            (v and 0xff).toByte(), ((v ushr 8) and 0xff).toByte(),
            ((v ushr 16) and 0xff).toByte(), ((v ushr 24) and 0xff).toByte()
        )
        val frame = ByteArrayOutputStream().apply {
            write(byteArrayOf(0x04, 0x22, 0x4d, 0x18))
            write(0x7c)
            write(0x70)
            val n = uefi.size.toLong()
            for (i in 0 until 8) write(((n ushr (8 * i)) and 0xff).toInt())
            write(0x00)
            write(le32(0x80000000.toInt() or uefi.size))
            write(uefi)
            write(le32(0x12345678))
            write(le32(0))
            write(le32(0x9abcdef0.toInt()))
        }.toByteArray()
        val tar = buildTar(mapOf("abl.elf" to minimalElf(), "uefi.elf.lz4" to frame))
        val file = File.createTempFile("oneunlock-bl", ".tar.md5")
        try {
            file.writeBytes(tar)
            val result = BlPackageAnalyzer.inspect(file)
            assertEquals(result.detail, LoadPathStatus.VERIFIED, result.loadPath)
            assertEquals(PayloadBuilder.sha256Hex(uefi), result.uefiSha256)
            assertEquals(uefi.size, result.uefiSize)
        } finally {
            file.delete()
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
    fun inspectsTarWithLegacyLz4UefiImg() {
        val uefi = byteArrayOf(0x7f, 'E'.code.toByte(), 'L'.code.toByte(), 'F'.code.toByte()) + ByteArray(60) + gzip(dxeCore())
        fun le32(v: Int) = byteArrayOf(
            (v and 0xff).toByte(), ((v ushr 8) and 0xff).toByte(),
            ((v ushr 16) and 0xff).toByte(), ((v ushr 24) and 0xff).toByte()
        )
        val legacy = ByteArrayOutputStream().apply {
            write(byteArrayOf(0x02, 0x21, 0x4c, 0x18))
            write(le32(0x80000000.toInt() or uefi.size))
            write(uefi)
        }.toByteArray()
        val tar = buildTar(mapOf("abl.elf" to minimalElf(), "uefi.img" to legacy))
        val file = File.createTempFile("oneunlock-bl", ".tar.md5")
        try {
            file.writeBytes(tar)
            val result = BlPackageAnalyzer.inspect(file)
            assertEquals(result.detail, LoadPathStatus.VERIFIED, result.loadPath)
            assertEquals(PayloadBuilder.sha256Hex(uefi), result.uefiSha256)
            assertEquals(uefi.size, result.uefiSize)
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

    @Test
    fun inspectsTarWithOversizedUnrelatedMember() {
        val fakeElf = minimalElf()
        val uefi = byteArrayOf(0x7f, 'E'.code.toByte(), 'L'.code.toByte(), 'F'.code.toByte()) + ByteArray(60) + gzip(dxeCore())
        val file = File.createTempFile("oneunlock-bl", ".tar.md5")
        try {
            val hugeSize = 65L * 1024 * 1024
            val head = tarHeader("NON-HLOS.bin.lz4", hugeSize)
            val padded = ((hugeSize + 511) / 512) * 512
            RandomAccessFile(file, "rw").use { raf ->
                raf.setLength(0)
                raf.write(head)
                raf.setLength(512 + padded)
                raf.seek(512 + padded)
                raf.write(buildTar(mapOf("abl.elf" to fakeElf, "uefi.elf" to uefi)))
            }
            val result = BlPackageAnalyzer.inspect(file)
            assertEquals(result.detail, LoadPathStatus.VERIFIED, result.loadPath)
            assertEquals(PayloadBuilder.sha256Hex(fakeElf), result.ablSha256)
            assertArrayEquals(fakeElf, PayloadBuilder.ablFromFile(file))
        } finally {
            file.delete()
        }
    }

    @Test
    fun verifiesRawFvWithLzmaInnerQcomBds() {
        val inner = dxeCore()
        val opts = LZMA2Options()
        opts.setDictSize(1 shl 24)
        opts.setLcLp(3, 0)
        opts.setPb(2)
        opts.setMode(LZMA2Options.MODE_NORMAL)
        opts.setNiceLen(64)
        opts.setMatchFinder(LZMA2Options.MF_BT4)
        opts.setDepthLimit(0)
        val compressed = ByteArrayOutputStream()
        LZMAOutputStream(compressed, opts, inner.size.toLong()).use { it.write(inner) }
        val comp = compressed.toByteArray()
        val secSize = 24 + comp.size
        val ffsSize = 24 + secSize
        val fvLen = ((0x48 + ffsSize + 511) / 512) * 512
        val fv = ByteArray(fvLen)
        fun put32(at: Int, v: Int) {
            fv[at] = (v and 0xff).toByte()
            fv[at + 1] = ((v ushr 8) and 0xff).toByte()
            fv[at + 2] = ((v ushr 16) and 0xff).toByte()
            fv[at + 3] = ((v ushr 24) and 0xff).toByte()
        }
        fun put64(at: Int, v: Long) {
            for (i in 0..7) fv[at + i] = ((v ushr (8 * i)) and 0xff).toByte()
        }
        put64(0x20, fvLen.toLong())
        "_FVH".toByteArray(Charsets.US_ASCII).let { System.arraycopy(it, 0, fv, 0x28, 4) }
        fv[0x30] = 0x48
        put32(0x38, fvLen / 512)
        put32(0x3c, 512)
        val ffs = 0x48
        fv[ffs + 18] = 0x0b
        fv[ffs + 20] = (ffsSize and 0xff).toByte()
        fv[ffs + 21] = ((ffsSize ushr 8) and 0xff).toByte()
        fv[ffs + 22] = ((ffsSize ushr 16) and 0xff).toByte()
        val sec = ffs + 24
        fv[sec] = (secSize and 0xff).toByte()
        fv[sec + 1] = ((secSize ushr 8) and 0xff).toByte()
        fv[sec + 2] = ((secSize ushr 16) and 0xff).toByte()
        fv[sec + 3] = 0x02
        val lzmaGuid = "ee4e5898-3914-4259-9d6e-dc7bd79403cf"
        val hex = lzmaGuid.replace("-", "")
        val be = ByteArray(16) { hex.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
        val guid = ByteArray(16)
        for (i in 0..3) guid[i] = be[3 - i]
        guid[4] = be[5]; guid[5] = be[4]; guid[6] = be[7]; guid[7] = be[6]
        System.arraycopy(be, 8, guid, 8, 8)
        System.arraycopy(guid, 0, fv, sec + 4, 16)
        fv[sec + 20] = 24
        fv[sec + 22] = 1
        System.arraycopy(comp, 0, fv, sec + 24, comp.size)
        val result = BlPackageAnalyzer.analyzeUefiImage(fv)
        assertEquals(result.detail, LoadPathStatus.VERIFIED, result.loadPath)
        assertTrue(result.hasCodeXref)
        assertTrue(result.hasBootCall)
        assertTrue(result.markers.any { it.contains("QuestLoadDebugToolsFv") })
    }

    private fun minimalElf(): ByteArray {
        val b = ByteArray(64)
        b[0] = 0x7f; b[1] = 'E'.code.toByte(); b[2] = 'L'.code.toByte(); b[3] = 'F'.code.toByte()
        b[4] = 1
        return b
    }

    private fun tarHeader(name: String, size: Long): ByteArray {
        val head = ByteArray(512)
        val nameBytes = name.toByteArray(Charsets.UTF_8)
        System.arraycopy(nameBytes, 0, head, 0, nameBytes.size)
        val sizeOctal = String.format("%011o", size).toByteArray(Charsets.US_ASCII)
        System.arraycopy(sizeOctal, 0, head, 124, sizeOctal.size)
        head[156] = '0'.code.toByte()
        "ustar".toByteArray(Charsets.US_ASCII).let { System.arraycopy(it, 0, head, 257, it.size) }
        return head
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
