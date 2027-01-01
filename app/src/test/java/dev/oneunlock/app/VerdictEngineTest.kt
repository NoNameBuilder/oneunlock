package dev.oneunlock.app

import dev.oneunlock.app.core.DeviceDb
import dev.oneunlock.app.core.DeviceInfo
import dev.oneunlock.app.core.FirmwareParser
import dev.oneunlock.app.core.VerdictEngine
import dev.oneunlock.app.core.VerdictLevel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class VerdictEngineTest {

    private val db: DeviceDb by lazy {
        val f = File("src/main/assets/device_db.json")
        assertTrue("device_db.json must exist at ${f.absolutePath}", f.isFile)
        DeviceDb.parse(f.readText())
    }

    private fun locked(model: String, build: String, soc: String = "Snapdragon 8 Gen 3 (SM8650)") = DeviceInfo(
        rawModel = model,
        model = model,
        brand = "samsung",
        manufacturer = "samsung",
        build = build,
        soc = soc,
        flashLocked = "1",
        verifiedBootState = "green",
        vbmetaDeviceState = "locked",
        ulcnt = "0",
        warrantyBit = "0",
        toolsfvExists = true,
        toolsfvSizeBytes = 2L * 1024 * 1024
    )

    @Test
    fun databaseLoadsProfilesAndModels() {
        assertNotNull(db.model("SM-S928B"))
        assertNotNull(db.model("SM-S911B"))
        assertNotNull(db.model("SM-S931B"))
        assertNotNull(db.model("SM-S948B"))
        assertTrue(db.scannedBuilds.size >= 40)
        val s24u = db.profile("s24u_byh2")
        assertNotNull(s24u)
        assertEquals("SM-S928B", s24u!!.model)
        assertEquals("S928BXXS4BYH2", s24u.donorBuild)
        assertEquals("39f35bd87824a86d390f4e885d3895a3f2c97e05b4b441b957d58f3556a21361", s24u.outputSha256)
        assertEquals(741376, s24u.outputSize)
        assertEquals(512, s24u.alignBytes)
        assertEquals(6, s24u.maxSupportedBinary)
        assertEquals(4, s24u.easierDowngradeMaxBinary)
        assertEquals(2097152L, s24u.partitionSizeBytes)
        assertEquals("s24u_byh2", db.model("SM-S928B")!!.profileId)
        val fold6 = db.profile("fold6_bygb")!!
        assertEquals("F956BXXU2BYGB", fold6.donorBuild)
        assertEquals(827392, fold6.outputSize)
        assertEquals("dd9cb9ee1a3ded58a32494c98f6732a7c9df56c9eaca7e02129c0c163b3845ee", fold6.outputSha256)
        assertEquals("b0a7749d-2f7c-5220-a49d-247febebb820", fold6.freshGuid)
        assertEquals(4096, fold6.alignBytes)
        assertEquals(2433024, fold6.volLength)
    }

    @Test
    fun parsesSamsungPdaBuildNumbers() {
        val a = FirmwareParser.parse("S928BXXU5DZDP", "SM-S928B")!!
        assertEquals("S928BXXU5DZDP", a.pda)
        assertEquals("XX", a.region)
        assertEquals('U', a.updateType)
        assertEquals(5, a.binary)
        assertEquals('D', a.majorGeneration)
        assertEquals(2026, a.yearValue)
        assertEquals(4, a.monthValue)
        assertEquals('P', a.revision)

        val b = FirmwareParser.parse("S928BXXS4BYH2", "SM-S928B")!!
        assertEquals(4, b.binary)
        assertEquals(2025, b.yearValue)
        assertEquals(8, b.monthValue)
        assertEquals('2', b.revision)

        val c = FirmwareParser.parse("S928BXXS6EZL1", "SM-S928B")!!
        assertEquals(6, c.binary)
        assertEquals(2026, c.yearValue)
        assertEquals(12, c.monthValue)

        val us = FirmwareParser.parse("S921U1UES4BYG2", "SM-S921U1")!!
        assertEquals("UE", us.region)
        assertEquals(4, us.binary)

        val hex = FirmwareParser.parse("S928BXXSCCZH1", "SM-S928B")!!
        assertEquals(12, hex.binary)
        assertEquals("C", hex.binaryLabel)

        val prefixed = FirmwareParser.parse("BP4A.251205.006.S928BXXU5DZDP", "SM-S928B")!!
        assertEquals("S928BXXU5DZDP", prefixed.pda)
        assertEquals(5, prefixed.binary)

        assertEquals(5, DeviceInfo.parseBinaryBit("S928BXXU5DZDP", "SM-S928B"))
        assertEquals(6, DeviceInfo.parseBinaryBit("S928BXXS6DZG1", "SM-S928B"))
        assertEquals(4, DeviceInfo.parseBinaryBit("S928BXXU4BYH2", "SM-S928B"))
        assertEquals(4, DeviceInfo.parseBinaryBit("S921U1UES4BYG2", "SM-S921U1"))
        assertEquals(8, DeviceInfo.parseBinaryBit("S931BXXS8BZB5", "SM-S931B"))
        assertNull(DeviceInfo.parseBinaryBit("garbage", "SM-S928B"))
        assertNull(DeviceInfo.parseBinaryBit("S928BXXU5DZDP", "SM-S921B"))
    }

    @Test
    fun s24UltraConfirmedOnWorkingBuilds() {
        for (build in listOf("S928BXXU5DZDP", "S928BXXS6DZG1", "S928BXXS6DZI1")) {
            val v = VerdictEngine.evaluate(locked("SM-S928B", build), db)
            assertEquals("build $build", VerdictLevel.SUPPORTED, v.level)
            assertEquals("s24u_byh2", v.profileId)
            assertTrue(v.canBuildPayload)
            assertTrue(v.canWrite)
            assertFalse(v.expertMode)
        }
    }

    @Test
    fun s24UltraClosedOnNewerBinaryAndPatchedBuilds() {
        val bit7 = VerdictEngine.evaluate(locked("SM-S928B", "S928BXXS7DZAB"), db)
        assertEquals(VerdictLevel.PATCHED, bit7.level)
        assertFalse(bit7.canWrite)
        assertFalse(bit7.canBuildPayload)

        val patched = VerdictEngine.evaluate(locked("SM-S928B", "S928BXXS6EZL1"), db)
        assertEquals(VerdictLevel.PATCHED, patched.level)
        assertFalse(patched.canWrite)
    }

    @Test
    fun s24UltraBinary4GetsDowngradePath() {
        val v = VerdictEngine.evaluate(locked("SM-S928B", "S928BXXU4BYH2"), db)
        assertEquals(VerdictLevel.DOWNGRADE_PATH, v.level)
    }

    @Test
    fun s24UltraUnrecognizedBuildNeedsExpertMode() {
        val v = VerdictEngine.evaluate(locked("SM-S928B", "garbage"), db)
        assertEquals(VerdictLevel.CANDIDATE, v.level)
        assertTrue(v.expertMode)
        assertTrue(v.canBuildPayload)
        assertTrue(v.canWrite)
    }

    @Test
    fun s23BModelsUseS23Chain() {
        val s911 = VerdictEngine.evaluate(locked("SM-S911B", "S911BXXSAFZI1", "Snapdragon 8 Gen 2 (SM8550)"), db)
        assertEquals(VerdictLevel.CANDIDATE, s911.level)
        assertEquals("S23 · EXPERIMENTAL", s911.badge)
        assertTrue(s911.canWrite)
        assertTrue(s911.expertMode)
        val s916 = VerdictEngine.evaluate(locked("SM-S916B", "S916BXXS8DYG2", "Snapdragon 8 Gen 2 (SM8550)"), db)
        assertEquals(VerdictLevel.CANDIDATE, s916.level)
        assertEquals("S23 · EXPERIMENTAL", s916.badge)
        assertTrue(s916.canWrite)
        val s918f5 = VerdictEngine.evaluate(
            locked("SM-S918B", "S918BXXSAFZF5", "Snapdragon 8 Gen 2 (SM8550)").copy(bootloader = "S918BXXSAFZF5"), db
        )
        assertEquals(VerdictLevel.SUPPORTED, s918f5.level)
        assertEquals("S23 · CONFIRMED", s918f5.badge)
        assertTrue(s918f5.canWrite)
        val s918other = VerdictEngine.evaluate(
            locked("SM-S918B", "S918BXXS8DYF1", "Snapdragon 8 Gen 2 (SM8550)").copy(bootloader = "S918BXXS8DYF1"), db
        )
        assertEquals(VerdictLevel.CANDIDATE, s918other.level)
        assertEquals("S23 · UNTESTED BUILD", s918other.badge)
        assertFalse(s918other.canWrite)
        assertTrue(s918other.canBuildPayload)
    }

    @Test
    fun s918bOnPreparedDyi3IsStillWritable() {
        val v = VerdictEngine.evaluate(
            locked("SM-S918B", "S918BXXSAFZF5", "Snapdragon 8 Gen 2 (SM8550)").copy(bootloader = "S918BXXS8DYI3"), db
        )
        assertEquals(VerdictLevel.SUPPORTED, v.level)
        assertEquals("S23 · CONFIRMED", v.badge)
        assertTrue(v.canWrite)
        assertTrue(v.summary.contains("DYI3"))
    }

    @Test
    fun exynosVariantsNotApplicable() {
        for (m in listOf("SM-S921B", "SM-S926B", "SM-S942B", "SM-S946B")) {
            val v = VerdictEngine.evaluate(locked(m, "X"), db)
            assertEquals(m, VerdictLevel.NOT_APPLICABLE, v.level)
            assertFalse(v.canWrite)
        }
    }

    @Test
    fun s24SnapdragonCandidatesAndPatchedBuilds() {
        val candidate = VerdictEngine.evaluate(locked("SM-S921U1", "S921U1UES4BYG2"), db)
        assertEquals(VerdictLevel.CANDIDATE, candidate.level)
        assertTrue(candidate.canBuildPayload)
        assertTrue(candidate.canWrite)
        assertTrue(candidate.expertMode)

        val patched = VerdictEngine.evaluate(locked("SM-S921U1", "S921U1UES6EZJ1"), db)
        assertEquals(VerdictLevel.PATCHED, patched.level)
        assertFalse(patched.canWrite)

        val s24uVariant = VerdictEngine.evaluate(locked("SM-S928U1", "S928U1UES6DZH3"), db)
        assertEquals(VerdictLevel.CANDIDATE, s24uVariant.level)
        assertTrue(s24uVariant.canWrite)
    }

    @Test
    fun s25CandidatesAndPatchedBuilds() {
        val ok = VerdictEngine.evaluate(locked("SM-S931B", "S931BXXSCCZH1", "Snapdragon 8 Elite (SM8750)"), db)
        assertEquals(VerdictLevel.CANDIDATE, ok.level)
        assertTrue(ok.canWrite)

        val patched = VerdictEngine.evaluate(locked("SM-S931B", "S931BXXSDDZJ1", "Snapdragon 8 Elite (SM8750)"), db)
        assertEquals(VerdictLevel.PATCHED, patched.level)
        assertFalse(patched.canWrite)

        val unscanned = VerdictEngine.evaluate(locked("SM-S938B", "S938BXXU1AYA1", "Snapdragon 8 Elite (SM8750)"), db)
        assertEquals(VerdictLevel.CANDIDATE, unscanned.level)
        assertTrue(unscanned.expertMode)
    }

    @Test
    fun s26HasNoDonorLoader() {
        for (m in listOf("SM-S948B", "SM-S942U", "SM-S946U1")) {
            val v = VerdictEngine.evaluate(locked(m, "S948BXXS1AZC7", "Snapdragon 8 Elite Gen 5 (SM8850)"), db)
            assertEquals(m, VerdictLevel.NO_DONOR, v.level)
            assertFalse(v.canWrite)
            assertFalse(v.canBuildPayload)
        }
    }

    @Test
    fun unknownSamsungGetsUniversalMode() {
        val v = VerdictEngine.evaluate(locked("SM-G991B", "G991BXXU5FVB1"), db)
        assertEquals(VerdictLevel.UNIVERSAL, v.level)
        assertTrue(v.canBuildPayload)
        assertTrue(v.canWrite)
        assertTrue(v.expertMode)
    }

    @Test
    fun unlockedDeviceIsReportedAndLockedOut() {
        val unlocked = locked("SM-S928B", "S928BXXU5DZDP").copy(flashLocked = "0", verifiedBootState = "orange", vbmetaDeviceState = "unlocked")
        val v = VerdictEngine.evaluate(unlocked, db)
        assertEquals(VerdictLevel.UNLOCKED, v.level)
        assertFalse(v.canWrite)
        assertFalse(v.canBuildPayload)
    }

    @Test
    fun nonSamsungIsRejected() {
        val other = locked("Pixel 9", "AP4A.250105.002").copy(brand = "google", manufacturer = "Google")
        val v = VerdictEngine.evaluate(other, db)
        assertEquals(VerdictLevel.NOT_SAMSUNG, v.level)
        assertFalse(v.canWrite)
    }

    @Test
    fun fold6ProfileWorksFromScan() {
        val v = VerdictEngine.evaluate(locked("SM-F956B", "F956BXXS4DZI1"), db)
        assertEquals(VerdictLevel.SUPPORTED, v.level)
        assertEquals("fold6_bygb", v.profileId)
        assertTrue(v.canWrite)
        val patched = VerdictEngine.evaluate(locked("SM-F956B", "F956BXXS4EZL1"), db)
        assertEquals(VerdictLevel.PATCHED, patched.level)
        assertFalse(patched.canWrite)
    }

    @Test
    fun parsesBinaryLettersAboveF() {
        val old = FirmwareParser.parse("G998U1UESJHZB1", "SM-G998U1")!!
        assertEquals(19, old.binary)
        assertEquals("J", old.binaryLabel)
        assertEquals(2026, old.yearValue)
        assertEquals(2, old.monthValue)
        val flip3 = FirmwareParser.parse("F711BXXSJJZH3", "SM-F711B")!!
        assertEquals(19, flip3.binary)
        assertEquals("J", flip3.binaryLabel)
    }

    @Test
    fun unknownModelStillHonorsPatchedAndNoLoadPathScans() {
        val patched = VerdictEngine.evaluate(locked("SM-X999", "S908U1UESAGZK7", "Snapdragon 8 Gen 1 (SM8450)"), db)
        assertEquals(VerdictLevel.PATCHED, patched.level)
        assertFalse(patched.canWrite)
        val noLoad = VerdictEngine.evaluate(locked("SM-X999", "G998U1UESJHZB1", "Snapdragon 888 (SM8350)"), db)
        assertEquals(VerdictLevel.RULED_OUT, noLoad.level)
        assertFalse(noLoad.canWrite)
    }

    @Test
    fun prefixedBuildFindsScanThroughParsedPda() {
        val v = VerdictEngine.evaluate(locked("SM-S928B", "BP4A.251205.006.S928BXXS6EZL1"), db)
        assertEquals(VerdictLevel.PATCHED, v.level)
        assertFalse(v.canWrite)
    }

    @Test
    fun runtimeExynosAndMediaTekAreBlockedEvenForUnknownModels() {
        val exynos = VerdictEngine.evaluate(locked("SM-G991B", "G991BXXU5FVB1", "s5e9925"), db)
        assertEquals(VerdictLevel.NOT_APPLICABLE, exynos.level)
        assertFalse(exynos.canWrite)
        val mtk = VerdictEngine.evaluate(locked("SM-A546B", "A546BXXU7CXA1", "MT6989"), db)
        assertEquals(VerdictLevel.NOT_APPLICABLE, mtk.level)
        assertFalse(mtk.canWrite)
    }

    @Test
    fun exynosModelReportingQualcommIsNotMislabeled() {
        val v = VerdictEngine.evaluate(locked("SM-S921B", "S921BXXU6DZA1", "SM8650"), db)
        assertEquals(VerdictLevel.NOT_APPLICABLE, v.level)
        assertTrue(v.summary.contains("reports a Qualcomm SoC"))
        assertFalse(v.canWrite)
    }

    @Test
    fun fold6VariantsAndFlip6UseCandidateTier() {
        val fold6u = VerdictEngine.evaluate(locked("SM-F956U", "F956USQS4DZH5"), db)
        assertEquals(VerdictLevel.PATCHED, fold6u.level)
        val unscanned = VerdictEngine.evaluate(locked("SM-F956U", "F956U1UEU4DZA1"), db)
        assertEquals(VerdictLevel.CANDIDATE, unscanned.level)
        assertTrue(unscanned.expertMode)
        assertTrue(unscanned.canWrite)

        val flip6 = VerdictEngine.evaluate(locked("SM-F741B", "F741BXXS4DZI1"), db)
        assertEquals(VerdictLevel.CANDIDATE, flip6.level)
        assertEquals("HIGH CONFIDENCE CANDIDATE", flip6.badge)
        val flip6Patched = VerdictEngine.evaluate(locked("SM-F741B", "F741BXXS4EZJ1"), db)
        assertEquals(VerdictLevel.PATCHED, flip6Patched.level)
        assertFalse(flip6Patched.canWrite)
    }

    @Test
    fun olderFoldablesAndS22AreRuledOut() {
        for ((m, b) in listOf(
            "SM-F946B" to "F946BXXS7GZG1",
            "SM-F731B" to "F731BXXS7GZH2",
            "SM-F936B" to "F936BXXSCIZH3",
            "SM-F721B" to "F721BXXSCIZK4",
            "SM-S901U1" to "S901U1UESAGZH3",
            "SM-S906U1" to "S906U1UESAGZH3",
            "SM-S908U1" to "S908U1UESAGZK7",
            "SM-G996U1" to "G996U1UESJHZB1",
            "SM-G998U1" to "G998U1UESJHZB1"
        )) {
            val v = VerdictEngine.evaluate(locked(m, b, "Snapdragon 8 Gen 2 (SM8550)"), db)
            assertTrue("$m $b expected blocked, got ${v.level}", v.level == VerdictLevel.RULED_OUT || v.level == VerdictLevel.PATCHED)
            assertFalse(v.canWrite)
        }
    }

    @Test
    fun s24S25S26AdditionalVariantsHaveCorrectVendor() {
        for (m in listOf("SM-S921N", "SM-S926N", "SM-S721N", "SM-S7210", "SM-S731N", "SM-S7310", "SM-S942N", "SM-S942E", "SM-S946N", "SM-S946E")) {
            val v = VerdictEngine.evaluate(locked(m, "X", "s5e9945"), db)
            assertEquals(m, VerdictLevel.NOT_APPLICABLE, v.level)
            assertFalse(v.canWrite)
        }
        val s26UltraE = VerdictEngine.evaluate(locked("SM-S948E", "S948EXXS1AZC7", "SM8850"), db)
        assertEquals(VerdictLevel.NO_DONOR, s26UltraE.level)
        assertFalse(s26UltraE.canWrite)
    }

    @Test
    fun yellowOrRedVerifiedBootStateIsNotTreatedAsUnlocked() {
        val yellow = locked("SM-S928B", "S928BXXU5DZDP").copy(verifiedBootState = "yellow")
        assertFalse(yellow.isUnlocked)
        val red = locked("SM-S928B", "S928BXXU5DZDP").copy(verifiedBootState = "red")
        assertFalse(red.isUnlocked)
        val orange = locked("SM-S928B", "S928BXXU5DZDP").copy(verifiedBootState = "orange")
        assertTrue(orange.isUnlocked)
        val vbmeta = locked("SM-S928B", "S928BXXU5DZDP").copy(vbmetaDeviceState = "unlocked")
        assertTrue(vbmeta.isUnlocked)
    }

    @Test
    fun formatsOneUiVersion() {
        assertEquals("8.5", DeviceInfo.formatOneUi("80500"))
        assertEquals("7.0", DeviceInfo.formatOneUi("70000"))
        assertEquals("6.1", DeviceInfo.formatOneUi("60100"))
        assertEquals("8.5", DeviceInfo.formatOneUi("8.5"))
    }

    @Test
    fun december2026SecurityPatchIsRefusedOutright() {
        for (patch in listOf("2026-12-01", "2026-12-05", "2027-01-01", "2027-06-05", "2027-1-01", "2026-12")) {
            val v = VerdictEngine.evaluate(locked("SM-S928B", "S928BXXU5DZDP").copy(securityPatch = patch), db)
            assertEquals("patch $patch", VerdictLevel.PATCHED, v.level)
            assertEquals("December 2026 security patch or newer", v.title)
            assertFalse("patch $patch", v.canWrite)
            assertFalse("patch $patch", v.canBuildPayload)
        }
        val nov = VerdictEngine.evaluate(locked("SM-S928B", "S928BXXU5DZDP").copy(securityPatch = "2026-11-01"), db)
        assertEquals(VerdictLevel.SUPPORTED, nov.level)
        assertTrue(nov.canWrite)
        val old = VerdictEngine.evaluate(locked("SM-S928B", "S928BXXU5DZDP").copy(securityPatch = "2026-04-05"), db)
        assertEquals(VerdictLevel.SUPPORTED, old.level)
        val missing = VerdictEngine.evaluate(locked("SM-S928B", "S928BXXU5DZDP").copy(securityPatch = ""), db)
        assertEquals(VerdictLevel.SUPPORTED, missing.level)
    }

    @Test
    fun oneUi9AloneIsNotTreatedAsDecember2026() {
        val sep = VerdictEngine.evaluate(
            locked("SM-S928B", "S928BXXS6DZI1").copy(oneUiVersion = "9.0", securityPatch = "2026-09-05"), db
        )
        assertEquals(VerdictLevel.SUPPORTED, sep.level)
        assertTrue(sep.canWrite)
        val unknown = VerdictEngine.evaluate(
            locked("SM-X999", "X999BXXU1AZA1").copy(oneUiVersion = "9.0", securityPatch = "2026-09-05"), db
        )
        assertEquals(VerdictLevel.UNIVERSAL, unknown.level)
        assertTrue(unknown.canWrite)
        val decPatch = VerdictEngine.evaluate(
            locked("SM-S928B", "S928BXXU5DZDP").copy(oneUiVersion = "9.0", securityPatch = "2026-12-05"), db
        )
        assertEquals(VerdictLevel.PATCHED, decPatch.level)
        assertEquals("December 2026 security patch or newer", decPatch.title)
        assertFalse(decPatch.canWrite)
        val decBuild = VerdictEngine.evaluate(locked("SM-S928B", "S928BXXU5DZL1"), db)
        assertEquals(VerdictLevel.PATCHED, decBuild.level)
        assertEquals("December 2026 build or newer", decBuild.title)
        assertFalse(decBuild.canWrite)
    }

    @Test
    fun s23ChainBypassesDateGateButOtherS23VariantsStayRuledOut() {
        for (m in listOf("SM-S911B", "SM-S916B", "SM-S918B")) {
            val decPatch = VerdictEngine.evaluate(locked(m, "S918BXXSAFZI1").copy(securityPatch = "2026-12-05"), db)
            assertEquals("$m dec patch", VerdictLevel.CANDIDATE, decPatch.level)
            assertTrue(decPatch.canBuildPayload)
            val oneUi9 = VerdictEngine.evaluate(locked(m, "S918BXXSAFZI1").copy(oneUiVersion = "9.0"), db)
            assertEquals("$m one ui 9", VerdictLevel.CANDIDATE, oneUi9.level)
            val scanned = VerdictEngine.evaluate(locked(m, "S918BXXSAFZI1"), db)
            assertEquals("$m scanned", VerdictLevel.CANDIDATE, scanned.level)
        }
        val other = VerdictEngine.evaluate(locked("SM-S918U1", "S918U1XXSAFZI1"), db)
        assertEquals(VerdictLevel.RULED_OUT, other.level)
        assertEquals("RULED OUT", other.badge)
        assertFalse(other.canWrite)
        val exynosDec = VerdictEngine.evaluate(locked("SM-S921B", "S921BXXS6EZA1", "s5e9945").copy(securityPatch = "2026-12-05"), db)
        assertEquals(VerdictLevel.NOT_APPLICABLE, exynosDec.level)
        val s26Dec = VerdictEngine.evaluate(locked("SM-S948B", "S948BXXU1AZC7", "SM8850").copy(securityPatch = "2026-12-05"), db)
        assertEquals(VerdictLevel.NO_DONOR, s26Dec.level)
    }

    @Test
    fun fold7AndFlip7HaveNoDonorLoader() {
        for (m in listOf("SM-F966B", "SM-F966U", "SM-F966U1", "SM-F966W", "SM-F9660", "SM-F966N", "SM-F766B", "SM-F766U", "SM-F766U1", "SM-F766W", "SM-F7660", "SM-F766N")) {
            val v = VerdictEngine.evaluate(locked(m, "X", "Snapdragon 8 Elite (SM8750)"), db)
            assertEquals("$m expected NO_DONOR", VerdictLevel.NO_DONOR, v.level)
            assertEquals("NO DONOR LOADER", v.badge)
            assertFalse(v.canBuildPayload)
            assertFalse(v.canWrite)
        }
    }
}
