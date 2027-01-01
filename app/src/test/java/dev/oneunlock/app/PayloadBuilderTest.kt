package dev.oneunlock.app

import dev.oneunlock.app.core.DonorProfile
import dev.oneunlock.app.core.FirmwareParser
import dev.oneunlock.app.core.PayloadBuilder
import dev.oneunlock.app.core.PayloadException
import dev.oneunlock.app.core.PayloadValidator
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class PayloadBuilderTest {

    private val bydaSha = "1d466d64d9952629b4570770294b1f52bb53cd8faacdba76cd4e91a168bade2f"
    private val bydaVolSha = "5e999a1495996e6a3c64faa3be7f3b1ebd670fbd7b651327395fef1750882a34"
    private val freshGuid = "5d1c3a52-7e0b-4c0e-9a41-2f6b8d93c417"

    private fun byda(): ByteArray {
        val s = javaClass.classLoader!!.getResourceAsStream("abl-byda.elf")
        assumeTrue(
            "Optional fixture abl-byda.elf missing: copy partitions/abl-oneui7.elf from keyarr/oems24-audit to app/src/test/resources/abl-byda.elf",
            s != null
        )
        return s!!.use { it.readBytes() }
    }

    private fun bydaProfile() = DonorProfile(
        id = "byda_test",
        model = "SM-S928B",
        donorBuild = "S928BXXU4BYDA",
        ablSha256 = bydaSha,
        ablSize = 2441528,
        volOffset = 0x1000,
        volLength = 0x252000,
        volSha256 = bydaVolSha,
        outputName = "toolsfv-byda.bin",
        outputSize = 740864,
        outputSha256 = "70810cab22b47d43f49b3047026f6178651bbbe262b6f1173e2ada18d31a57c0",
        freshGuid = freshGuid,
        verified = true,
    )

    @Test
    fun repacksBydaExactlyLikeMakeFilePy() {
        val abl = byda()
        assertEquals(bydaSha, PayloadBuilder.sha256Hex(abl))
        val result = PayloadBuilder.buildAbl(abl, bydaProfile())
        assertEquals(740864, result.size)
        assertEquals("70810cab22b47d43f49b3047026f6178651bbbe262b6f1173e2ada18d31a57c0", result.sha256)
        assertEquals(22, result.diffOffsets.size)
        assertTrue(result.packedIntact)
        assertTrue(result.verifiedExact)
        assertEquals(0x252000, result.sourceVolumeLength)
        assertEquals(740864, result.outputVolumeLength)
        // only the packaging bytes differ: FvLength(0x20-0x27), header csum(0x32-0x33), block count(0x38-0x3b),
        // FFS GUID(0x48-0x57), FFS checksum(0x58)
        val expectedOffsets = listOf(0x21, 0x22, 0x32, 0x33, 0x38, 0x39, 0x48, 0x49, 0x4a, 0x4b, 0x4c, 0x4d, 0x4e, 0x50, 0x51, 0x52, 0x53, 0x54, 0x55, 0x56, 0x57, 0x58)
        assertEquals(expectedOffsets, result.diffOffsets)
    }

    @Test
    fun bydaWith4096AlignmentMatchesOems24AuditPinnedHash() {
        val profile = DonorProfile(
            id = "s24u_byda",
            model = "SM-S928B",
            donorBuild = "S928BXXU4BYDA",
            ablSha256 = bydaSha,
            ablSize = 2441528,
            volOffset = 0x1000,
            volLength = 0x252000,
            volSha256 = bydaVolSha,
            outputName = "toolsfv-byda.bin",
            outputSize = 741376,
            outputSha256 = "85aed2f2d4b8ccf977e23f0666c87516e384862e824ff3ad946ba2ea61cea49f",
            freshGuid = "f4685549-03e1-5a1c-af1c-56354101d731",
            verified = true,
            alignBytes = 4096
        )
        val result = PayloadBuilder.buildAbl(byda(), profile)
        assertEquals(741376, result.size)
        assertEquals("85aed2f2d4b8ccf977e23f0666c87516e384862e824ff3ad946ba2ea61cea49f", result.sha256)
        assertTrue(result.diffOffsets.size in 20..32)
        assertTrue(result.packedIntact)
        assertTrue(result.verifiedExact)
        assertEquals(0, result.size % 4096)
    }

    @Test
    fun outputVolumeHeaderIsValid() {
        val result = PayloadBuilder.buildAbl(byda(), bydaProfile())
        val out = result.output
        // FV header checksum: sum of u16 over first 0x48 bytes == 0
        var sum = 0
        for (i in 0 until 0x48 step 2) sum += (out[i].toInt() and 0xff) or ((out[i + 1].toInt() and 0xff) shl 8)
        assertEquals(0, sum and 0xffff)
        // length == file size, block count * 512 == length
        val len = (0x20..0x27).fold(0L) { acc, i -> acc or ((out[i].toLong() and 0xff) shl (8 * (i - 0x20))) }
        assertEquals(out.size.toLong(), len)
        val blocks = (0x38..0x3b).fold(0) { acc, i -> acc or ((out[i].toInt() and 0xff) shl (8 * (i - 0x38))) }
        assertEquals(out.size / 512, blocks)
        // 0xFF padding after the packed file
        val fsize = (out[0x48 + 20].toInt() and 0xff) or ((out[0x48 + 21].toInt() and 0xff) shl 8) or ((out[0x48 + 22].toInt() and 0xff) shl 16)
        val packedEnd = 0x48 + fsize
        assertTrue(out.size > packedEnd)
        assertTrue(out.copyOfRange(packedEnd, out.size).all { it == 0xff.toByte() })
        // FFS checksum byte at 0x58: sum of 24-byte header with bytes 16,17,23 zeroed == 0
        var fsum = 0
        for (i in 0 until 24) {
            val v = if (i == 17 || i == 23) 0 else (out[0x48 + i].toInt() and 0xff)
            fsum = (fsum + v) and 0xff
        }
        assertEquals(0, fsum)
    }

    @Test
    fun genericProfileProducesValidFreshGuidImage() {
        val result = PayloadBuilder.buildAbl(byda(), DonorProfile.generic())
        assertEquals(740864, result.size)
        assertTrue(result.size <= 2 * 1024 * 1024)
        assertEquals(0, result.size % 512)
        assertTrue(result.packedIntact)
        assertFalse(result.verifiedExact)
        assertTrue(result.warnings.any { it.contains("Expert mode") })
        assertEquals(freshGuid, DonorProfile.generic().freshGuid)
        assertArrayEquals(PayloadValidator.guidToBytes(freshGuid), result.output.copyOfRange(0x48, 0x58))
        val second = PayloadBuilder.buildAbl(byda(), DonorProfile.generic())
        assertArrayEquals(result.output, second.output)
    }

    @Test
    fun genericDonorMustBeOneUi7() {
        fun problem(build: String, model: String): String? {
            val fw = FirmwareParser.parse(build, model) ?: error("fixture did not parse: $build")
            return PayloadBuilder.genericDonorProblem(fw, model)
        }
        assertNull(problem("S938BXXS4AYF2", "SM-S938B"))
        assertNull(problem("S938BXXS5AYG4", "SM-S938B"))
        assertNotNull(problem("S938BXXU5BYI3", "SM-S938B"))
        assertNotNull(problem("S938BXXSCCZH1", "SM-S938B"))
        assertNotNull(problem("S938BXXSDDZJ1", "SM-S938B"))
        assertNull(problem("S928BXXS4BYH2", "SM-S928B"))
        assertNotNull(problem("S928BXXU5DZDP", "SM-S928B"))
        assertNull(problem("F956BXXU2BYGB", "SM-F956B"))
    }

    @Test
    fun rejectsWrongAblForPinnedProfile() {
        val s24u = DonorProfile(
            id = "s24u_byh2",
            model = "SM-S928B",
            donorBuild = "S928BXXS4BYH2",
            ablSha256 = "b9084659255cd7a3fc5f2fe423fd49984e43ae9c5d87254998f53fc9bbe04428",
            ablSize = 2441528,
            volOffset = 4096,
            volLength = 2433024,
            volSha256 = "2ed16f5ba2bfb6bfa32688ea00c8fc30171f985161458ce13e02c95e754ab58c",
            outputName = "toolsfv-BYH2.bin",
            outputSize = 741376,
            outputSha256 = "39f35bd87824a86d390f4e885d3895a3f2c97e05b4b441b957d58f3556a21361",
            freshGuid = freshGuid,
            verified = true,
        )
        try {
            PayloadBuilder.buildAbl(byda(), s24u)
            fail("expected PayloadException")
        } catch (e: PayloadException) {
            assertTrue(e.message!!.contains("Wrong abl.elf"))
        }
    }

    @Test
    fun rejectsNonElfAndTruncatedInput() {
        try {
            PayloadBuilder.buildAbl(ByteArray(64) { 0x41 }, DonorProfile.generic())
            fail("expected PayloadException")
        } catch (e: PayloadException) {
            assertTrue(e.message!!.contains("not an ELF"))
        }
        val truncated = byda().copyOfRange(0, 0x2000)
        try {
            PayloadBuilder.buildAbl(truncated, DonorProfile.generic())
            fail("expected PayloadException")
        } catch (e: PayloadException) {
            assertNotNull(e.message)
        }
    }

    @Test
    fun decodesLz4FrameAndBareBlock() {
        // literal-only LZ4 block: token 0x40 (4 literals), then 4 bytes
        val literals = byteArrayOf(0x7f, 0x45, 0x4c, 0x46)
        val block = ByteArrayOutputStream().apply {
            write(0x40)
            write(literals)
        }.toByteArray()
        // bare block
        assertArrayEquals(literals, PayloadBuilder.lz4Decode(block))
        // frame: magic, FLG (version 01, independent blocks), BD (64KB), HC, block size, block, end mark
        val frame = ByteArrayOutputStream().apply {
            write(byteArrayOf(0x04, 0x22, 0x4d, 0x18))
            write(0x60)
            write(0x40)
            write(0x00)
            write(block.size and 0xff); write(0); write(0); write(0)
            write(block)
            write(byteArrayOf(0, 0, 0, 0))
        }.toByteArray()
        assertArrayEquals(literals, PayloadBuilder.lz4Decode(frame))
    }

    @Test
    fun decodesLz4FrameWithContentSizeAndUncompressedBlock() {
        val data = ByteArray(200) { (it and 0xff).toByte() }
        val out = ByteArrayOutputStream()
        out.write(byteArrayOf(0x04, 0x22, 0x4d, 0x18))
        out.write(0x6c) // version 01, independent blocks, content size, content checksum
        out.write(0x60) // 64 KiB block max
        val n = data.size.toLong()
        for (i in 0 until 8) out.write(((n ushr (8 * i)) and 0xff).toInt())
        out.write(0x00) // header checksum
        val raw = 0x80000000.toInt() or data.size
        out.write(byteArrayOf((raw and 0xff).toByte(), ((raw ushr 8) and 0xff).toByte(), ((raw ushr 16) and 0xff).toByte(), ((raw ushr 24) and 0xff).toByte()))
        out.write(data)
        out.write(byteArrayOf(0, 0, 0, 0))
        out.write(byteArrayOf(0, 0, 0, 0)) // content checksum
        assertArrayEquals(data, PayloadBuilder.lz4Decode(out.toByteArray()))
    }

    @Test
    fun decodesLz4FrameWithBlockChecksum() {
        val data = byteArrayOf(1, 2, 3, 4)
        fun le32(v: Int) = byteArrayOf(
            (v and 0xff).toByte(), ((v ushr 8) and 0xff).toByte(),
            ((v ushr 16) and 0xff).toByte(), ((v ushr 24) and 0xff).toByte()
        )
        val out = ByteArrayOutputStream()
        out.write(byteArrayOf(0x04, 0x22, 0x4d, 0x18))
        out.write(0x74)
        out.write(0x40)
        out.write(0x00)
        out.write(le32(0x80000000.toInt() or data.size))
        out.write(data)
        out.write(le32(0x12345678))
        out.write(le32(0))
        out.write(le32(0x9abcdef0.toInt()))
        assertArrayEquals(data, PayloadBuilder.lz4Decode(out.toByteArray()))
    }

    @Test
    fun decodesLinkedLz4Blocks() {
        fun le32(v: Int) = byteArrayOf(
            (v and 0xff).toByte(), ((v ushr 8) and 0xff).toByte(),
            ((v ushr 16) and 0xff).toByte(), ((v ushr 24) and 0xff).toByte()
        )
        val first = byteArrayOf(0x40, 'A'.code.toByte(), 'B'.code.toByte(), 'C'.code.toByte(), 'D'.code.toByte())
        val second = byteArrayOf(0x00, 0x04, 0x00)
        val out = ByteArrayOutputStream()
        out.write(byteArrayOf(0x04, 0x22, 0x4d, 0x18))
        out.write(0x40)
        out.write(0x40)
        out.write(0x00)
        out.write(le32(first.size)); out.write(first)
        out.write(le32(second.size)); out.write(second)
        out.write(le32(0))
        assertEquals("ABCDABCD", String(PayloadBuilder.lz4Decode(out.toByteArray())!!, Charsets.US_ASCII))
    }

    @Test
    fun decodesSkippableAndConcatenatedLz4Frames() {
        fun le32(v: Int) = byteArrayOf(
            (v and 0xff).toByte(), ((v ushr 8) and 0xff).toByte(),
            ((v ushr 16) and 0xff).toByte(), ((v ushr 24) and 0xff).toByte()
        )
        fun frame(text: String): ByteArray {
            val data = text.toByteArray(Charsets.US_ASCII)
            val block = ByteArrayOutputStream().apply {
                write(0x40)
                write(data)
            }.toByteArray()
            return ByteArrayOutputStream().apply {
                write(byteArrayOf(0x04, 0x22, 0x4d, 0x18))
                write(0x60)
                write(0x40)
                write(0x00)
                write(le32(block.size))
                write(block)
                write(le32(0))
            }.toByteArray()
        }
        val out = ByteArrayOutputStream()
        out.write(byteArrayOf(0x50, 0x2a, 0x4d, 0x18))
        out.write(le32(4))
        out.write(byteArrayOf(1, 2, 3, 4))
        out.write(frame("ABCD"))
        out.write(frame("EFGH"))
        assertEquals("ABCDEFGH", String(PayloadBuilder.lz4Decode(out.toByteArray())!!, Charsets.US_ASCII))
    }

    @Test
    fun decodesLegacyLz4Frame() {
        fun le32(v: Int) = byteArrayOf(
            (v and 0xff).toByte(), ((v ushr 8) and 0xff).toByte(),
            ((v ushr 16) and 0xff).toByte(), ((v ushr 24) and 0xff).toByte()
        )
        val block = byteArrayOf(0x40, 'A'.code.toByte(), 'B'.code.toByte(), 'C'.code.toByte(), 'D'.code.toByte())
        val out = ByteArrayOutputStream()
        out.write(byteArrayOf(0x02, 0x21, 0x4c, 0x18))
        out.write(le32(block.size))
        out.write(block)
        assertEquals("ABCD", String(PayloadBuilder.lz4Decode(out.toByteArray())!!, Charsets.US_ASCII))
    }

    @Test
    fun extractsAblFromTar() {
        val elf = byda()
        val tar = buildTar(mapOf("abl.elf" to elf))
        val extracted = PayloadBuilder.ablFromBytes(tar, "test.tar")
        assertArrayEquals(elf, extracted)
    }

    @Test
    fun extractsAblFromLz4MemberInsideTar() {
        // tiny fake ELF wrapped in an LZ4 literal block inside a tar member named abl.elf.lz4
        val fakeElf = ByteArray(200) { (it and 0xff).toByte() }
        fakeElf[0] = 0x7f; fakeElf[1] = 'E'.code.toByte(); fakeElf[2] = 'L'.code.toByte(); fakeElf[3] = 'F'.code.toByte()
        val lz4 = encodeLiteralsOnly(fakeElf)
        val tar = buildTar(mapOf("abl.elf.lz4" to lz4))
        val extracted = PayloadBuilder.ablFromBytes(tar, "BL_TEST.tar.md5")
        assertArrayEquals(fakeElf, extracted)
    }

    private fun encodeLiteralsOnly(data: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        if (data.size < 15) {
            out.write(data.size shl 4)
        } else {
            out.write(0xF0)
            var rem = data.size - 15
            while (rem >= 255) { out.write(255); rem -= 255 }
            out.write(rem)
        }
        out.write(data)
        return out.toByteArray()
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
    @Test
    fun validatorAcceptsBuiltPayloadAndRejectsTampering() {
        val profile = bydaProfile()
        val result = PayloadBuilder.buildAbl(byda(), profile)
        val f = File.createTempFile("oneunlock-payload", ".bin")
        try {
            f.writeBytes(result.output)
            val ok = PayloadValidator.validate(f, profile, result.size)
            assertTrue(ok.reason, ok.ok)
            assertArrayEquals(PayloadValidator.guidToBytes(freshGuid), result.output.copyOfRange(0x48, 0x58))

            val wrongGuid = profile.copy(freshGuid = "00000000-0000-0000-0000-000000000000")
            assertFalse(PayloadValidator.validate(f, wrongGuid, result.size).ok)

            val badMarker = result.output.copyOf()
            badMarker[0x48 + 17] = 0
            f.writeBytes(badMarker)
            assertFalse(PayloadValidator.validate(f, profile, result.size).ok)

            val badType = result.output.copyOf()
            badType[0x48 + 18] = 0
            f.writeBytes(badType)
            assertFalse(PayloadValidator.validate(f, profile, result.size).ok)

            assertFalse(PayloadValidator.validate(f, profile, result.size + 512).ok)

            val badTail = result.output.copyOf()
            badTail[badTail.size - 1] = 0
            f.writeBytes(badTail)
            assertFalse(PayloadValidator.validate(f, profile, result.size).ok)

            val badHeader = result.output.copyOf()
            badHeader[0x28] = 0
            f.writeBytes(badHeader)
            assertFalse(PayloadValidator.validate(f, profile, result.size).ok)

            f.writeBytes(result.output.copyOfRange(0, 64))
            assertFalse(PayloadValidator.validate(f, profile, result.size).ok)
        } finally {
            f.delete()
        }
    }


    @Test
    fun rejectsBlPackageNamedForAnotherModel() {
        val f = File.createTempFile("BL_S931BXXS8BZB5_", ".tar.md5")
        try {
            f.writeBytes(byteArrayOf(1, 2, 3, 4))
            try {
                PayloadBuilder.buildFile(f, DonorProfile.generic("SM-S926B"))
                fail("expected PayloadException")
            } catch (e: PayloadException) {
                assertTrue(e.message!!.contains("not for SM-S926B"))
            }
        } finally {
            f.delete()
        }
    }

    @Test
    fun rejectsWrongDonorBuildForPinnedProfile() {
        val f = File.createTempFile("BL_S928BXXU5DZDP_", ".tar.md5")
        try {
            f.writeBytes(byteArrayOf(1, 2, 3, 4))
            val profile = DonorProfile(
                id = "s24u_byh2",
                model = "SM-S928B",
                donorBuild = "S928BXXS4BYH2",
                ablSha256 = null,
                ablSize = null,
                volOffset = 4096,
                volLength = 2433024,
                volSha256 = null,
                outputName = "toolsfv-BYH2.bin",
                outputSize = 741376,
                outputSha256 = "39f35bd87824a86d390f4e885d3895a3f2c97e05b4b441b957d58f3556a21361",
                freshGuid = "5d1c3a52-7e0b-4c0e-9a41-2f6b8d93c417",
                verified = true
            )
            try {
                PayloadBuilder.buildFile(f, profile)
                fail("expected PayloadException")
            } catch (e: PayloadException) {
                assertTrue(e.message!!.contains("S928BXXU5DZDP"))
                assertTrue(e.message!!.contains("S928BXXS4BYH2"))
            }
        } finally {
            f.delete()
        }
    }

    @Test
    fun acceptsExpectedDonorBuildName() {
        val f = File.createTempFile("BL_S928BXXS4BYH2_", ".tar.md5")
        try {
            f.writeBytes(byteArrayOf(1, 2, 3, 4))
            try {
                PayloadBuilder.buildFile(f, DonorProfile.generic("SM-S928B"))
                fail("expected non-ELF PayloadException")
            } catch (e: PayloadException) {
                assertFalse(e.message!!.contains("not for SM-S928B"))
                assertFalse(e.message!!.contains("needs S928BXXS4BYH2"))
            }
        } finally {
            f.delete()
        }
    }

    @Test
    fun donorTokensReadsFileNameAndZipEntryNames() {
        val tar = File.createTempFile("BL_S928BXXU5DZDP_", ".tar.md5")
        try {
            tar.writeBytes(byteArrayOf(1, 2, 3, 4))
            assertEquals(listOf("S928BXXU5DZDP"), PayloadBuilder.donorTokens(tar))
        } finally {
            tar.delete()
        }
        val zip = File.createTempFile("BL_S931BXXU1AYA1_", ".zip")
        try {
            ZipOutputStream(zip.outputStream()).use { z ->
                z.putNextEntry(ZipEntry("BL_S931BXXU1AYA1_S931BXXU1AYA1_MQB90839337_REV00_user_low_ship_MULTI_CERT.tar.md5"))
                z.write(byteArrayOf(1, 2, 3, 4))
                z.closeEntry()
            }
            assertTrue(PayloadBuilder.donorTokens(zip).contains("S931BXXU1AYA1"))
        } finally {
            zip.delete()
        }
    }

    @Test
    fun rejectsUnnamedGenericBlPackage() {
        val f = File.createTempFile("firmware_", ".tar.md5")
        try {
            f.writeBytes(byteArrayOf(1, 2, 3, 4))
            try {
                PayloadBuilder.buildFile(f, DonorProfile.generic("SM-S928B"))
                fail("expected missing BL model/build name to fail")
            } catch (e: PayloadException) {
                assertTrue(e.message!!.contains("Could not read a BL model/build"))
            }
            try {
                PayloadBuilder.buildFile(f, DonorProfile.generic("SM-F966B"))
                fail("expected missing BL model/build name to fail")
            } catch (e: PayloadException) {
                assertTrue(e.message!!.contains("Could not read a BL model/build"))
            }
        } finally {
            f.delete()
        }
    }

    @Test
    fun lz4DecodeRejectsOutputPastLimit() {
        val literals = byteArrayOf(0x7f, 0x45, 0x4c, 0x46)
        val block = ByteArrayOutputStream().apply {
            write(0x40)
            write(literals)
        }.toByteArray()
        assertNull(PayloadBuilder.lz4Decode(block, maxOut = 3))
        assertArrayEquals(literals, PayloadBuilder.lz4Decode(block, maxOut = 4))
    }

    @Test
    fun rejectsTarMemberWithHugeDeclaredSize() {
        val head = ByteArray(512)
        val name = "abl.elf.lz4".toByteArray()
        System.arraycopy(name, 0, head, 0, name.size)
        val size = "77777777777".toByteArray()
        System.arraycopy(size, 0, head, 124, size.size)
        head[156] = '0'.code.toByte()
        System.arraycopy("ustar".toByteArray(), 0, head, 257, 5)
        val huge = "77777777777\u0000".toByteArray()
        System.arraycopy(huge, 0, head, 124, huge.size)
        try {
            PayloadBuilder.ablFromBytes(head, "evil.tar")
            fail("expected PayloadException")
        } catch (e: PayloadException) {
            assertTrue(e.message!!.contains("too large") || e.message!!.contains("Bad tar"))
        }
    }
}
