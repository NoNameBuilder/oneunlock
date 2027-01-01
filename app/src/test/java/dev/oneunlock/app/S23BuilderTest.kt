package dev.oneunlock.app

import dev.oneunlock.app.core.PayloadBuilder
import dev.oneunlock.app.core.PayloadException
import dev.oneunlock.app.core.S23Builder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.util.UUID
import java.util.zip.CRC32

class S23BuilderTest {
    private fun put32(b: ByteArray, o: Int, v: Int) {
        b[o] = (v and 255).toByte(); b[o + 1] = ((v ushr 8) and 255).toByte()
        b[o + 2] = ((v ushr 16) and 255).toByte(); b[o + 3] = ((v ushr 24) and 255).toByte()
    }
    private fun put16(b: ByteArray, o: Int, v: Int) {
        b[o] = (v and 255).toByte(); b[o + 1] = ((v ushr 8) and 255).toByte()
    }
    private fun u32(b: ByteArray, o: Int) = (b[o].toInt() and 255) or ((b[o + 1].toInt() and 255) shl 8) or
        ((b[o + 2].toInt() and 255) shl 16) or ((b[o + 3].toInt() and 255) shl 24)
    private fun crc(b: ByteArray, o: Int, n: Int) = CRC32().apply { update(b, o, n) }.value.toInt()
    private fun align4(x: Int) = (x + 3) and 3.inv()
    private fun uuidLe(s: String): ByteArray {
        val u = UUID.fromString(s)
        val be = ByteArray(16)
        var m = u.mostSignificantBits
        var l = u.leastSignificantBits
        for (i in 0 until 8) be[i] = (m ushr (56 - 8 * i)).toByte()
        for (i in 0 until 8) be[8 + i] = (l ushr (56 - 8 * i)).toByte()
        val o = ByteArray(16)
        for (i in 0..3) o[i] = be[3 - i]
        o[4] = be[5]; o[5] = be[4]; o[6] = be[7]; o[7] = be[6]
        System.arraycopy(be, 8, o, 8, 8)
        return o
    }
    private fun sub(name: String, data: ByteArray): ByteArray {
        val nb = name.toByteArray(Charsets.UTF_16LE)
        val ns = nb.size
        val dOff = align4(18 + ns)
        val size = align4(dOff + data.size)
        val o = ByteArray(size)
        put32(o, 0, size)
        put32(o, 12, data.size)
        put16(o, 16, ns)
        System.arraycopy(nb, 0, o, 18, ns)
        System.arraycopy(data, 0, o, dOff, data.size)
        return o
    }
    private fun store(active: Boolean): ByteArray {
        val total = 0x4000
        val s = ByteArray(total)
        "VAR2".toByteArray().copyInto(s, 0)
        val guid = if (active) uuidLe("882f8c2b-9646-435f-8de5-f208ff80c1bd") else uuidLe("8be4df61-93ca-11d2-aa0d-00e098032b8c")
        val subs = if (active) sub("DefaultBDSBootApp\u0000", "QuestUSB\u0000".toByteArray(Charsets.UTF_16LE))
        else sub("SomeVar\u0000", byteArrayOf(1, 2, 3, 4))
        val psize = 0x14 + subs.size
        val used = 0x14 + psize
        put32(s, 8, used); put32(s, 12, total); put32(s, 0x14, psize)
        System.arraycopy(guid, 0, s, 0x18, 16)
        System.arraycopy(subs, 0, s, 0x28, subs.size)
        return s
    }
    private fun dstr(oldCrc: Int): ByteArray {
        val b = ByteArray(0x30)
        "DStr".toByteArray().copyInto(b, 0)
        put32(b, 0x14, oldCrc)
        put32(b, 0x28, crc(b, 0, 0x28))
        return b
    }
    private fun syntheticVarstore(): ByteArray {
        val d = ByteArray(0x80000)
        val bases = intArrayOf(0x2000, 0x19000, 0x67000, 0x6E000, 0x7A000)
        val active = setOf(0x2000, 0x19000)
        for (b in bases) {
            val s = store(b in active)
            System.arraycopy(s, 0, d, b, s.size)
            val dsOff = when (b) {
                0x2000 -> 0x1000
                0x19000 -> 0x18000
                0x67000 -> 0x66000
                0x6E000 -> 0x6D000
                else -> 0x79000
            }
            val ds = dstr(crc(s, 0, u32(s, 8)))
            System.arraycopy(ds, 0, d, dsOff, ds.size)
        }
        return d
    }

    @Test
    fun profilesCoverThreeS23BModels() {
        for (m in listOf("SM-S911B", "SM-S916B", "SM-S918B")) {
            val p = S23Builder.profileFor(m)
            assertNotNull(m, p)
            assertEquals(m, p!!.model)
            assertTrue(p.uefiSha256.length == 64 && p.ablSha256.length == 64)
            assertTrue(p.toolsMinSha256.length == 64 && p.toolsFullSha256.length == 64)
        }
        assertTrue(S23Builder.profileFor("SM-S911B")!!.experimental)
        assertTrue(S23Builder.profileFor("SM-S916B")!!.experimental)
        val s918 = S23Builder.profileFor("SM-S918B")!!
        assertEquals("S918BXXSAFZF5", s918.testedBootloader)
        assertEquals("S918BXXS6CXGA", s918.uefiBuild)
        assertEquals("S918BXXS8DYI3", s918.ablBuild)
    }

    @Test
    fun patchesVarstoreLikeReferencePython() {
        val orig = syntheticVarstore()
        val out = S23Builder.patchVarstore(orig)
        assertEquals(0x80000, out.size)
        assertEquals("95d9af2f4511debd7d912a019072df2bf2134a87027b3f1f123aea9114a22783", PayloadBuilder.sha256Hex(out))
        for (base in intArrayOf(0x2000, 0x19000)) {
            val used = u32(out, base + 8)
            assertTrue(used > u32(orig, base + 8))
            assertEquals("VAR2", String(out, base, 4, Charsets.US_ASCII))
            val dsOff = if (base == 0x2000) 0x1000 else 0x18000
            assertEquals(crc(out, dsOff, 0x28), u32(out, dsOff + 0x28))
        }
    }

    @Test
    fun rejectsVarstoreWithoutAllStores() {
        val orig = syntheticVarstore()
        orig[0x7A000] = 0
        try {
            S23Builder.patchVarstore(orig)
            fail("expected PayloadException")
        } catch (e: PayloadException) {
            assertTrue(e.message!!.contains("VAR2") || e.message!!.contains("missing"))
        }
    }

    @Test
    fun rejectsWrongVarstoreSize() {
        try {
            S23Builder.patchVarstore(ByteArray(100))
            fail("expected PayloadException")
        } catch (e: PayloadException) {
            assertTrue(e.message!!.contains("512 KiB"))
        }
    }
}
