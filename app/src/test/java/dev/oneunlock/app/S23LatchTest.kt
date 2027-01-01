package dev.oneunlock.app

import dev.oneunlock.app.core.PayloadException
import dev.oneunlock.app.core.S23Latch
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.util.zip.CRC32

class S23LatchTest {
    private fun put32(b: ByteArray, o: Int, v: Int) {
        b[o] = (v and 255).toByte(); b[o + 1] = ((v ushr 8) and 255).toByte()
        b[o + 2] = ((v ushr 16) and 255).toByte(); b[o + 3] = ((v ushr 24) and 255).toByte()
    }
    private fun put16(b: ByteArray, o: Int, v: Int) {
        b[o] = (v and 255).toByte(); b[o + 1] = ((v ushr 8) and 255).toByte()
    }
    private fun u32(b: ByteArray, o: Int) = (b[o].toInt() and 255) or ((b[o + 1].toInt() and 255) shl 8) or
        ((b[o + 2].toInt() and 255) shl 16) or ((b[o + 3].toInt() and 255) shl 24)

    private fun param(kparam: String = "DMID"): ByteArray {
        val p = ByteArray(S23Latch.PARAM_BYTES)
        System.arraycopy(kparam.toByteArray(Charsets.US_ASCII), 0, p, S23Latch.KPARAM_OFF, 4)
        return p
    }

    private fun logfs(): ByteArray {
        val d = ByteArray(S23Latch.LOGFS_BYTES)
        put16(d, 11, 512)
        d[13] = 1
        put16(d, 14, 1)
        d[16] = 2
        put16(d, 17, 512)
        put16(d, 22, 1)
        val rootOff = (1 + 2 * 1) * 512
        val lfn = ByteArray(32)
        lfn[0] = 1
        lfn[11] = 0x0F
        val name = "quest_param"
        val offs = intArrayOf(1, 3, 5, 7, 9, 14, 16, 18, 20, 22, 24, 28, 30)
        for (i in offs.indices) {
            val c = if (i < name.length) name[i].code else 0
            lfn[offs[i]] = (c and 255).toByte()
            lfn[offs[i] + 1] = ((c ushr 8) and 255).toByte()
        }
        System.arraycopy(lfn, 0, d, rootOff, 32)
        val short = ByteArray(32)
        val base = "QUEST_~1".toByteArray(Charsets.US_ASCII)
        System.arraycopy(base, 0, short, 0, base.size)
        for (i in 8..10) short[i] = ' '.code.toByte()
        short[11] = 0x20
        put16(short, 26, 5)
        put32(short, 28, 0x100)
        System.arraycopy(short, 0, d, rootOff + 32, 32)
        return d
    }

    @Test
    fun patchesParamAndLogfsAndDetectsLatch() {
        val p0 = param("DMID")
        val pp = S23Latch.patchParam(p0)
        assertEquals(listOf(2048), pp.changedBlocks)
        assertEquals(1, u32(pp.image, S23Latch.QPARAM_OFF))
        assertEquals(5, u32(pp.image, S23Latch.QPARAM_OFF + 0x28))
        assertEquals(0, u32(pp.image, S23Latch.QPARAM_OFF + 0x2c))
        assertEquals(0, u32(pp.image, S23Latch.QPARAM_OFF + 0x30))
        assertEquals(-1, u32(pp.image, S23Latch.QPARAM_OFF + 0x34))
        assertEquals(0, u32(pp.image, S23Latch.QPARAM_OFF + 0x38))
        assertEquals(0, u32(pp.image, S23Latch.QPARAM_OFF + 0x3c))
        assertEquals(0, u32(pp.image, S23Latch.QPARAM_OFF + 0x13c))
        assertFalse(S23Latch.isParamLatched(p0))
        assertTrue(S23Latch.isParamLatched(pp.image))

        val q = S23Latch.qparamFromPatchedParam(pp.image)
        val d0 = logfs()
        assertFalse(S23Latch.isLogfsLatched(d0, q))
        val lp = S23Latch.patchLogfs(d0, q)
        assertEquals(listOf(0, 4), lp.changedBlocks)
        val clusterOff = (1 + 2 + 32) * 512 + (5 - 2) * 512
        assertArrayEquals(q, lp.image.copyOfRange(clusterOff, clusterOff + S23Latch.QPARAM_SIZE))
        assertEquals(S23Latch.QPARAM_SIZE, u32(lp.image, (1 + 2) * 512 + 32 + 28))
        assertTrue(S23Latch.isLogfsLatched(lp.image, q))
        assertTrue(S23Latch.patchLogfs(lp.image, q).changedBlocks.isEmpty())
    }

    @Test
    fun convertsDlowKparamToDmid() {
        val pp = S23Latch.patchParam(param("DLOW"))
        assertEquals("DMID", String(pp.image, S23Latch.KPARAM_OFF, 4, Charsets.US_ASCII))
        assertEquals(listOf(2048, 2304), pp.changedBlocks)
        assertTrue(S23Latch.isParamLatched(pp.image))
    }

    @Test
    fun rejectsBadInputs() {
        try {
            S23Latch.patchParam(ByteArray(100))
            fail("expected PayloadException")
        } catch (e: PayloadException) {
            assertTrue(e.message!!.contains("param dump"))
        }
        try {
            S23Latch.patchParam(param("XXXX"))
            fail("expected PayloadException")
        } catch (e: PayloadException) {
            assertTrue(e.message!!.contains("Kparam"))
        }
        try {
            S23Latch.patchLogfs(ByteArray(S23Latch.LOGFS_BYTES), ByteArray(S23Latch.QPARAM_SIZE))
            fail("expected PayloadException")
        } catch (e: PayloadException) {
            assertTrue(e.message!!.contains("boot sector"))
        }
    }
}
