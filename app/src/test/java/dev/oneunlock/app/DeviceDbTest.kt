package dev.oneunlock.app

import dev.oneunlock.app.core.DeviceDb
import dev.oneunlock.app.core.FirmwareParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class DeviceDbTest {

    private val db: DeviceDb by lazy {
        val f = File("src/main/assets/device_db.json")
        assertTrue("device_db.json must exist at ${f.absolutePath}", f.isFile)
        DeviceDb.parse(f.readText())
    }

    @Test
    fun databaseInvariantsHold() {
        val tiers = setOf("confirmed", "candidate_high", "candidate_likely", "ruled_out", "not_applicable", "no_donor", "experimental")
        val results = setOf("UNPATCHED", "PATCHED", "PATCHED-ONLY-STRING", "NO-LOAD-PATH", "NOT_SCANNED")
        for (m in db.models.values) {
            assertTrue("empty code", m.code.isNotBlank())
            assertTrue("empty name for ${m.code}", m.name.isNotBlank())
            assertTrue("bad tier ${m.tier} for ${m.code}", m.tier in tiers)
            assertTrue("bad vendor ${m.vendor} for ${m.code}", m.vendor in setOf("qualcomm", "exynos"))
            if (m.vendor == "exynos") assertEquals("Exynos model must be not_applicable: ${m.code}", "not_applicable", m.tier)
            if (m.tier == "confirmed") assertNotNull("confirmed model needs a profile: ${m.code}", m.profileId)
            m.profileId?.let { pid ->
                val p = db.profile(pid)
                assertNotNull("missing profile $pid for ${m.code}", p)
                assertEquals("profile model mismatch for ${m.code}", m.code, p!!.model)
            }
        }
        for (p in db.profiles.values) {
            assertNotNull("profile model missing for ${p.id}", p.model?.let { db.model(it) })
            assertEquals("model profileId mismatch for ${p.id}", p.id, db.model(p.model!!)!!.profileId)
            assertTrue("bad output size for ${p.id}", (p.outputSize ?: 0) > 0)
            assertEquals("output size must be 512-aligned for ${p.id}", 0, p.outputSize!! % 512)
            if (p.verified) {
                assertNotNull("verified profile needs output sha: ${p.id}", p.outputSha256)
                assertTrue("bad output sha for ${p.id}", p.outputSha256!!.matches(Regex("[0-9a-f]{64}")))
                assertNotNull("verified profile needs fresh GUID: ${p.id}", p.freshGuid)
                java.util.UUID.fromString(p.freshGuid)
            }
        }
        for (s in db.scannedBuilds.values) {
            assertTrue("bad scan result ${s.result} for ${s.build}", s.result in results)
            assertNotNull("scan model missing: ${s.model}", db.model(s.model))
            val fw = FirmwareParser.parse(s.build, s.model)
            assertNotNull("scan build unparseable: ${s.build} for ${s.model}", fw)
            assertEquals("scan PDA mismatch for ${s.build}", s.build, fw!!.pda)
        }
    }

    @Test
    fun fold6ProfileIsPinnedToVerifiedPayload() {
        val p = db.profile("fold6_bygb")!!
        assertEquals("SM-F956B", p.model)
        assertEquals("F956BXXU2BYGB", p.donorBuild)
        assertEquals(827392, p.outputSize)
        assertEquals("dd9cb9ee1a3ded58a32494c98f6732a7c9df56c9eaca7e02129c0c163b3845ee", p.outputSha256)
        assertEquals("b0a7749d-2f7c-5220-a49d-247febebb820", p.freshGuid)
        assertEquals(4096, p.alignBytes)
        assertEquals(4096, p.volOffset)
        assertEquals(2433024, p.volLength)
        assertTrue(p.verified)
        assertEquals(2097152L, p.partitionSizeBytes)
    }

    @Test
    fun missingVariantsAndFamiliesArePresent() {
        val codes = listOf(
            "SM-F956B", "SM-F956U", "SM-F956U1", "SM-F956W", "SM-F9560", "SM-F956N",
            "SM-F741B", "SM-F741U", "SM-F741U1", "SM-F741W", "SM-F7410", "SM-F741N",
            "SM-F946B", "SM-F731B", "SM-F936B", "SM-F721B", "SM-F926B", "SM-F711B",
            "SM-S901U1", "SM-S906U1", "SM-S908U1", "SM-G996U1", "SM-G998U1",
            "SM-S921N", "SM-S926N", "SM-S942N", "SM-S942E", "SM-S946N", "SM-S946E", "SM-S948E",
            "SM-S7210", "SM-S721N", "SM-S731N", "SM-S7310", "SM-S711N",
            "SM-F966B", "SM-F966U", "SM-F966U1", "SM-F966W", "SM-F9660", "SM-F966N",
            "SM-F766B", "SM-F766U", "SM-F766U1", "SM-F766W", "SM-F7660", "SM-F766N"
        )
        for (code in codes) assertNotNull("missing model $code", db.model(code))
    }
}
