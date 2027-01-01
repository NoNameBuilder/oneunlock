package dev.oneunlock.app.core

data class PartitionPatch(
    val image: ByteArray,
    val changedBlocks: List<Int>
)

object S23Latch {
    const val BLOCK = 4096
    const val PARAM_BLOCKS = 2560
    const val LOGFS_BLOCKS = 16384
    const val PARAM_BYTES = PARAM_BLOCKS * BLOCK
    const val LOGFS_BYTES = LOGFS_BLOCKS * BLOCK
    const val QPARAM_OFF = 0x800000
    const val QPARAM_SIZE = 0x1e8
    const val KPARAM_OFF = 0x900000

    private fun u16(b: ByteArray, o: Int): Int = (b[o].toInt() and 0xff) or ((b[o + 1].toInt() and 0xff) shl 8)
    private fun u32(b: ByteArray, o: Int): Int = (b[o].toInt() and 0xff) or ((b[o + 1].toInt() and 0xff) shl 8) or
        ((b[o + 2].toInt() and 0xff) shl 16) or ((b[o + 3].toInt() and 0xff) shl 24)
    private fun putU32(b: ByteArray, o: Int, v: Int) {
        b[o] = (v and 0xff).toByte()
        b[o + 1] = ((v ushr 8) and 0xff).toByte()
        b[o + 2] = ((v ushr 16) and 0xff).toByte()
        b[o + 3] = ((v ushr 24) and 0xff).toByte()
    }

    private fun changedBlocks(before: ByteArray, after: ByteArray): List<Int> {
        val out = ArrayList<Int>()
        var block = 0
        var i = 0
        while (i < before.size) {
            val end = minOf(i + BLOCK, before.size)
            var diff = false
            for (j in i until end) if (before[j] != after[j]) { diff = true; break }
            if (diff) out.add(block)
            block++
            i += BLOCK
        }
        return out
    }

    fun patchParam(p0: ByteArray): PartitionPatch {
        if (p0.size != PARAM_BYTES) throw PayloadException("The param dump must be ${PARAM_BYTES} bytes (got ${p0.size}).")
        val q = p0.copyOfRange(QPARAM_OFF, QPARAM_OFF + QPARAM_SIZE)
        putU32(q, 0, 1)
        putU32(q, 0x28, 5)
        putU32(q, 0x2c, 0)
        putU32(q, 0x30, 0)
        putU32(q, 0x34, 0xFFFFFFFF.toInt())
        putU32(q, 0x38, 0)
        putU32(q, 0x3c, 0)
        putU32(q, 0x13c, 0)
        val p1 = p0.copyOf()
        System.arraycopy(q, 0, p1, QPARAM_OFF, QPARAM_SIZE)
        val magic = String(p1, KPARAM_OFF, 4, Charsets.US_ASCII)
        if (magic == "DLOW") {
            p1[KPARAM_OFF] = 'D'.code.toByte()
            p1[KPARAM_OFF + 1] = 'M'.code.toByte()
            p1[KPARAM_OFF + 2] = 'I'.code.toByte()
            p1[KPARAM_OFF + 3] = 'D'.code.toByte()
        } else if (magic != "DMID") {
            throw PayloadException("Kparam is not DMID or DLOW (found ${magic.replace(Regex("[^ -~]"), "?")}).")
        }
        for (i in p0.indices) {
            if (p0[i] != p1[i]) {
                val ok = (i in QPARAM_OFF until QPARAM_OFF + QPARAM_SIZE) || (i in KPARAM_OFF until KPARAM_OFF + 4)
                if (!ok) throw PayloadException("Unexpected param change at 0x${i.toString(16)}.")
            }
        }
        return PartitionPatch(p1, changedBlocks(p0, p1))
    }

    fun patchLogfs(d0: ByteArray, qparam: ByteArray): PartitionPatch {
        if (d0.size != LOGFS_BYTES) throw PayloadException("The logfs dump must be ${LOGFS_BYTES} bytes (got ${d0.size}).")
        if (qparam.size != QPARAM_SIZE) throw PayloadException("The quest_param image is the wrong size.")
        val bps = u16(d0, 11)
        val spc = d0[13].toInt() and 0xff
        val reserved = u16(d0, 14)
        val nfats = d0[16].toInt() and 0xff
        val rootEnts = u16(d0, 17)
        val fatsz = u16(d0, 22)
        if (bps == 0 || spc == 0 || reserved == 0 || nfats == 0 || rootEnts == 0 || fatsz == 0) {
            throw PayloadException("The logfs boot sector is invalid.")
        }
        if (bps % 512 != 0 || bps > 4096) throw PayloadException("Unsupported logfs sector size.")
        val rootOffL = (reserved.toLong() + nfats.toLong() * fatsz) * bps
        val rootSectorsL = (rootEnts.toLong() * 32 + bps - 1) / bps
        val dataOffL = (reserved.toLong() + nfats.toLong() * fatsz + rootSectorsL) * bps
        val clusterSizeL = bps.toLong() * spc
        if (rootOffL < 0 || dataOffL < 0 || clusterSizeL <= 0 || rootOffL > d0.size || dataOffL > d0.size) {
            throw PayloadException("The logfs geometry is invalid.")
        }
        val rootOff = rootOffL.toInt()
        val dataOff = dataOffL.toInt()
        val clusterSize = clusterSizeL.toInt()
        if (clusterSize < QPARAM_SIZE) throw PayloadException("The logfs cluster size is too small.")

        fun lfnChars(e: ByteArray, off: Int): String {
            val sb = StringBuilder()
            val rel = intArrayOf(1, 3, 5, 7, 9, 14, 16, 18, 20, 22, 24, 28, 30)
            for (r in rel) {
                val c = u16(e, off + r)
                if (c == 0 || c == 0xFFFF) break
                sb.append(c.toChar())
            }
            return sb.toString()
        }

        var lfn = ArrayList<Pair<Int, String>>()
        var foundOff = -1
        var foundSize = 0
        var foundCluster = -1
        for (i in 0 until rootEnts) {
            val off = rootOff + i * 32
            if (off + 32 > d0.size) break
            val first = d0[off].toInt() and 0xff
            if (first == 0) break
            if (first == 0xE5) { lfn = ArrayList(); continue }
            val attr = d0[off + 11].toInt() and 0xff
            if (attr == 0x0F) {
                lfn.add((first and 0x1F) to lfnChars(d0, off))
                continue
            }
            val base = String(d0, off, 8, Charsets.US_ASCII).trimEnd(' ', '\u0000')
            val ext = String(d0, off + 8, 3, Charsets.US_ASCII).trimEnd(' ', '\u0000')
            var short = if (ext.isEmpty()) base else "$base.$ext"
            short = short.trimEnd('.')
            val longName = if (lfn.isEmpty()) null else lfn.sortedBy { it.first }.joinToString("") { it.second }
            lfn = ArrayList()
            if ((longName != null && longName.equals("quest_param", ignoreCase = true)) || short == "QUEST_~1") {
                foundOff = off
                foundSize = u32(d0, off + 28)
                foundCluster = u16(d0, off + 26)
                break
            }
        }
        if (foundOff < 0) throw PayloadException("quest_param was not found in logfs.")
        if (foundCluster < 2) throw PayloadException("quest_param has an invalid cluster.")
        val coffL = dataOffL + (foundCluster.toLong() - 2) * clusterSizeL
        if (coffL < 0 || coffL + QPARAM_SIZE > d0.size) throw PayloadException("quest_param is outside logfs.")
        val coff = coffL.toInt()
        val d1 = d0.copyOf()
        System.arraycopy(qparam, 0, d1, coff, QPARAM_SIZE)
        putU32(d1, foundOff + 28, QPARAM_SIZE)
        for (i in d0.indices) {
            if (d0[i] != d1[i]) {
                val ok = (i in foundOff + 28 until foundOff + 32) || (i in coff until coff + QPARAM_SIZE)
                if (!ok) throw PayloadException("Unexpected logfs change at 0x${i.toString(16)}.")
            }
        }
        return PartitionPatch(d1, changedBlocks(d0, d1))
    }

    fun qparamFromPatchedParam(param: ByteArray): ByteArray {
        if (param.size != PARAM_BYTES) throw PayloadException("The param image is the wrong size.")
        return param.copyOfRange(QPARAM_OFF, QPARAM_OFF + QPARAM_SIZE)
    }

    fun isParamLatched(param: ByteArray): Boolean {
        if (param.size != PARAM_BYTES) return false
        val magic = String(param, KPARAM_OFF, 4, Charsets.US_ASCII)
        if (magic != "DMID") return false
        return u32(param, QPARAM_OFF) == 1 && u32(param, QPARAM_OFF + 0x28) == 5
    }

    fun isLogfsLatched(logfs: ByteArray, qparam: ByteArray): Boolean {
        if (logfs.size != LOGFS_BYTES || qparam.size != QPARAM_SIZE) return false
        return try {
            val patched = patchLogfs(logfs, qparam)
            patched.changedBlocks.isEmpty()
        } catch (_: PayloadException) {
            false
        }
    }
}
