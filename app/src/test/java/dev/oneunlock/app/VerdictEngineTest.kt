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
        assertNotNull(db.profile("fold6_bygb"))
        assertEquals("F956BXXU2BYGB", db.profile("fold6_bygb")!!.donorBuild)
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
    fun s23FamilyRuledOut() {
        for (m in listOf("SM-S911B" to "S911BXXSAFZI1", "SM-S916B" to "S916BXXS8DYG2", "SM-S918B" to "S918BXXS8DYF1")) {
            val v = VerdictEngine.evaluate(locked(m.first, m.second, "Snapdragon 8 Gen 2 (SM8550)"), db)
            assertEquals(m.first, VerdictLevel.RULED_OUT, v.level)
            assertFalse(v.canWrite)
        }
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
}
