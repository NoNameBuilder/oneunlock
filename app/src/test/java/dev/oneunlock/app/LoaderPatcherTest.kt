package dev.oneunlock.app

import dev.oneunlock.app.core.BlPackageAnalyzer
import dev.oneunlock.app.core.DeviceDb
import dev.oneunlock.app.core.LoadPathStatus
import dev.oneunlock.app.core.LoaderPatcher
import dev.oneunlock.app.core.PatchOutcome
import dev.oneunlock.app.core.PatchProfile
import dev.oneunlock.app.core.PayloadBuilder
import dev.oneunlock.app.core.PayloadException
import dev.oneunlock.app.core.PayloadValidator
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.tukaani.xz.LZMAInputStream
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.GZIPOutputStream

class LoaderPatcherTest {
    private val db: DeviceDb by lazy {
        DeviceDb.parse(File("src/main/assets/device_db.json").readText())
    }

    private fun dzdp(): ByteArray {
        val s = javaClass.classLoader!!.getResourceAsStream("abl-dzdp.img")
        assumeTrue("Optional local fixture abl-dzdp.img missing", s != null)
        return s!!.use { it.readBytes() }
    }

    private fun profile(): PatchProfile = db.patchProfile("s24u_dzdp_patch")!!

    @Test
    fun patchesDzdpExactlyAndOutputRoundTrips() {
        val p = profile()
        val abl = dzdp()
        assertEquals(p.inputAblSha256, PayloadBuilder.sha256Hex(abl))
        val result = LoaderPatcher.buildAbl(abl, p)
        assertEquals(p.outputName, result.outputName)
        assertEquals(p.outputSize, result.size)
        assertEquals(p.outputSha256, result.sha256)
        assertEquals(0, result.size % 4096)
        assertTrue(result.verifiedExact)
        assertTrue(result.packedIntact)

        val out = result.output
        assertEquals("_FVH", String(out, 0x28, 4, Charsets.US_ASCII))
        assertEquals(0x48, (out[0x30].toInt() and 0xFF) or ((out[0x31].toInt() and 0xFF) shl 8))
        var fvSum = 0
        for (i in 0 until 0x48 step 2) fvSum += (out[i].toInt() and 0xFF) or ((out[i + 1].toInt() and 0xFF) shl 8)
        assertEquals(0, fvSum and 0xFFFF)
        val len = (0..7).fold(0L) { acc, i -> acc or ((out[0x20 + i].toLong() and 0xFF) shl (8 * i)) }
        assertEquals(out.size.toLong(), len)
        val blocks = (0..3).fold(0) { acc, i -> acc or ((out[0x38 + i].toInt() and 0xFF) shl (8 * i)) }
        assertEquals(out.size / 512, blocks)
        assertArrayEquals(PayloadValidator.guidToBytes(p.freshGuid), out.copyOfRange(0x48, 0x58))
        assertEquals(0x0B, out[0x48 + 18].toInt() and 0xFF)
        var ffsSum = 0
        for (i in 0 until 24) {
            if (i == 17 || i == 23) continue
            ffsSum = (ffsSum + (out[0x48 + i].toInt() and 0xFF)) and 0xFF
        }
        assertEquals(0, ffsSum)
        val ffsSize = (out[0x48 + 20].toInt() and 0xFF) or ((out[0x48 + 21].toInt() and 0xFF) shl 8) or ((out[0x48 + 22].toInt() and 0xFF) shl 16)
        assertTrue(out.copyOfRange(0x48 + ffsSize, out.size).all { it == 0xFF.toByte() })
        val secPos = 0x48 + 24
        val secSize = (out[secPos].toInt() and 0xFF) or ((out[secPos + 1].toInt() and 0xFF) shl 8) or ((out[secPos + 2].toInt() and 0xFF) shl 16)
        assertEquals(0x02, out[secPos + 3].toInt() and 0xFF)
        assertEquals(0x48 + ffsSize, secPos + secSize)
        assertArrayEquals(PayloadValidator.guidToBytes("ee4e5898-3914-4259-9d6e-dc7bd79403cf"), out.copyOfRange(secPos + 4, secPos + 20))
        val compressed = out.copyOfRange(secPos + 24, secPos + secSize)
        val inner = LZMAInputStream(ByteArrayInputStream(compressed)).use { it.readBytes() }
        assertEquals(p.innerFvSize, inner.size)
        assertEquals(p.patchedInnerFvSha256, PayloadBuilder.sha256Hex(inner))
        val expectedPatch = byteArrayOf(0x20, 0x00, 0x80.toByte(), 0x52)
        val peOff = p.peOffsetInInnerFv + p.patchOffsetInPe
        assertArrayEquals(expectedPatch, inner.copyOfRange(peOff, peOff + 4))
        val tmp = File.createTempFile("oneunlock-dzdp", ".bin")
        try {
            tmp.writeBytes(result.output)
            val vr = PayloadValidator.validate(tmp, p.toDonorProfile(), result.size)
            assertTrue(vr.reason, vr.ok)
        } finally {
            tmp.delete()
        }
    }

    @Test
    fun rejectsWrongAblHashAndWrongExpectedOutputHash() {
        val p = profile()
        val abl = dzdp()
        val wrong = abl.copyOf()
        wrong[0x2000] = (wrong[0x2000].toInt() xor 1).toByte()
        try {
            LoaderPatcher.buildAbl(wrong, p)
            fail("expected wrong ABL hash to fail")
        } catch (e: PayloadException) {
            assertTrue(e.message!!.contains("Wrong abl.elf"))
        }
        val badOutput = p.copy(outputSha256 = "0".repeat(64))
        try {
            LoaderPatcher.buildAbl(abl, badOutput)
            fail("expected wrong output hash to fail")
        } catch (e: PayloadException) {
            assertTrue(e.message!!.contains("not the verified file"))
        }
    }

    @Test
    fun rejectsTamperedProfileHashesAndInstructions() {
        val p = profile()
        val abl = dzdp()
        val badPe = p.copy(patchedPeSha256 = "1".repeat(64))
        try {
            LoaderPatcher.buildAbl(abl, badPe)
            fail("expected patched PE hash mismatch")
        } catch (e: PayloadException) {
            assertTrue(e.message!!.contains("patched LinuxLoader PE"))
        }
        val badInner = p.copy(patchedInnerFvSha256 = "2".repeat(64))
        try {
            LoaderPatcher.buildAbl(abl, badInner)
            fail("expected patched inner FV hash mismatch")
        } catch (e: PayloadException) {
            assertTrue(e.message!!.contains("patched inner FV"))
        }
        val badInstruction = p.copy(originalHex = "1f2003d5", patchHex = "20008052")
        try {
            LoaderPatcher.buildAbl(abl, badInstruction)
            fail("expected wrong original instruction to fail")
        } catch (e: PayloadException) {
            assertTrue(e.message!!.contains("not the expected original instruction"))
        }
        try {
            p.copy(originalHex = "e0031f2a", patchHex = "e0031f2a").validate()
            fail("expected no-op patch to fail validation")
        } catch (e: PayloadException) {
            assertTrue(e.message!!.contains("does not change"))
        }
    }

    @Test
    fun fullBlPackageInspectionAndPatchBuild() {
        val dxe = javaClass.classLoader!!.getResourceAsStream("qcombds-dxe-core.bin")
        assumeTrue("Optional local fixture qcombds-dxe-core.bin missing", dxe != null)
        val dxeBytes = dxe!!.use { it.readBytes() }
        val gz = ByteArrayOutputStream().also { out -> GZIPOutputStream(out).use { it.write(dxeBytes) } }.toByteArray()
        val uefi = byteArrayOf(0x7f, 'E'.code.toByte(), 'L'.code.toByte(), 'F'.code.toByte()) + ByteArray(60) + gz
        val tar = buildTar(mapOf("abl.elf" to dzdp(), "uefi.elf" to uefi))
        val file = File.createTempFile("BL_S928BXXU5DZDP_", ".tar.md5")
        try {
            file.writeBytes(tar)
            val inspection = BlPackageAnalyzer.inspect(file)
            assertEquals(inspection.detail, LoadPathStatus.VERIFIED, inspection.loadPath)
            assertEquals(profile().inputAblSha256, inspection.ablSha256)
            val result = LoaderPatcher.buildFile(file, profile())
            assertEquals(profile().outputSize, result.size)
            assertEquals(profile().outputSha256, result.sha256)
            assertTrue(result.verifiedExact)
        } finally {
            file.delete()
        }
    }

    @Test
    fun tryBuildReturnsNoMatchWhenNoProfileFits() {
        val abl = dzdp()
        val outcome = LoaderPatcher.tryBuild(File(javaClass.classLoader!!.getResource("abl-dzdp.img")!!.toURI()), emptyList())
        assertTrue(outcome is PatchOutcome.NoMatch)
        assertEquals(PayloadBuilder.sha256Hex(abl), (outcome as PatchOutcome.NoMatch).ablSha256)
        val built = LoaderPatcher.tryBuild(File(javaClass.classLoader!!.getResource("abl-dzdp.img")!!.toURI()), listOf(profile()))
        assertTrue(built is PatchOutcome.Built)
        assertEquals(profile().outputSha256, (built as PatchOutcome.Built).result.sha256)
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
            out.write(ByteArray((512 - (data.size % 512)) % 512))
        }
        out.write(ByteArray(1024))
        return out.toByteArray()
    }
}
