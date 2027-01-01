package dev.oneunlock.app.core

import org.tukaani.xz.LZMA2Options
import org.tukaani.xz.LZMAInputStream
import org.tukaani.xz.LZMAOutputStream
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.util.UUID
import java.util.zip.CRC32
import java.util.zip.ZipFile

data class S23Profile(
    val model: String,
    val uefiBuild: String,
    val uefiSha256: String,
    val uefi5mSha256: String,
    val ablBuild: String,
    val ablSha256: String,
    val innerMinSha256: String,
    val innerFullSha256: String,
    val toolsMinSha256: String,
    val toolsFullSha256: String,
    val testedBootloader: String? = null,
    val stockUefi5mSha256: String? = null,
    val experimental: Boolean = false
)

data class S23BuildResult(
    val profile: S23Profile,
    val uefi5m: ByteArray,
    val toolsMin: ByteArray,
    val toolsFull: ByteArray,
    val varstore: ByteArray
)

data class S23Images(
    val uefi5m: ByteArray,
    val toolsMin: ByteArray,
    val toolsFull: ByteArray,
    val innerMin: ByteArray,
    val innerFull: ByteArray
)

object S23Builder {
    const val MIN_DRIVER_SHA256 = "50cd033ad816b7d70324d911a328a6067f7d394d7d4b71743d331aad189027ab"
    const val FULL_DRIVER_SHA256 = "068f599fb7387982dbd186606f3637148eef6d54ab05f3335af56bd5fe574ffa"

    val profiles: Map<String, S23Profile> = linkedMapOf(
        "SM-S911B" to S23Profile(
            model = "SM-S911B",
            uefiBuild = "S911BXXS6CXGA",
            uefiSha256 = "955e8e146cefee61763ca1ea83065a1214bec45706e077fee315b8869e168812",
            uefi5mSha256 = "57702c21c364b4995f3344b81b0560b6e02c37e29d4bec1525e0ad1f86bc8215",
            ablBuild = "S911BXXS8DYI3",
            ablSha256 = "7539df7072d7aaffe7bb1d1081f72654a8a732bb1aa45a2548db320fdbe96aa6",
            innerMinSha256 = "8e72810970c494f7f86f70d60c846172e4a885823e7078e3173f7b507800e293",
            innerFullSha256 = "40e0b457029e9472eec5bfaf64810230962b13751ba5854b249ccf1ca34d65aa",
            toolsMinSha256 = "fd4eaface01c33a4ace1d26dc155e39423658963084cdd19e47b4d5deee7da00",
            toolsFullSha256 = "c28db0cebc5403cda81f49adb2bfa04e73fc298d248982c7878487bb41a332d2",
            experimental = true
        ),
        "SM-S916B" to S23Profile(
            model = "SM-S916B",
            uefiBuild = "S916BXXS3BWKC",
            uefiSha256 = "46198398f318f79f0a652893b7478509f039c1d27d7f9fa72abc8a4de3a3735d",
            uefi5mSha256 = "8e4cbffa8b7602867940111ba20cf7a478662d716767bad14deb59523fd55afe",
            ablBuild = "S916BXXS8DYI3",
            ablSha256 = "c5f15ee0bee1594c44f5135068b6c3edf2e9fb68bbf2c51263ffd1ee015df88d",
            innerMinSha256 = "d123699963aa286897908167f7c63e5139e0ac6be181ce287ac857b88710b7e8",
            innerFullSha256 = "d0f40693c61ec58091dc1af6d54986f980e6ce8d33d8ae4b70988365f6f711d8",
            toolsMinSha256 = "e3021ec32d94c829605527501106f8a7956a5674b2c2fc913cfd7c4dfb15442c",
            toolsFullSha256 = "3b3fa666a241784e37e8a6b9fed5cfe7f4fb5f3628fd08fee524810ba6a26746",
            experimental = true
        ),
        "SM-S918B" to S23Profile(
            model = "SM-S918B",
            uefiBuild = "S918BXXS6CXGA",
            uefiSha256 = "266d11183c69ba58303330b05bcab7938ec4fb6adb54ff3b1e39a1012d1d5d6e",
            uefi5mSha256 = "9f6c67fc14e2843a19bee9e46d8a2ec6e0414e871c369c16f18249a7e3b6394b",
            ablBuild = "S918BXXS8DYI3",
            ablSha256 = "fd41929a6db6fc890d5b0d72fd76ec346a907d2f64a70db42b0e9b905119e6c9",
            innerMinSha256 = "ab89e153ef53b4d5d3246574afd3c202f1430fd9dcc4860974a1ee4441a908a1",
            innerFullSha256 = "fa3e4bf9a6da4632be23dafe766f141de2f1200b8e04d93621ffac3d12594743",
            toolsMinSha256 = "b2f2ceaafeb5633cda955d1d57f9e6f4cd9830b1f125686b416de21374875cdb",
            toolsFullSha256 = "2b9dedd36f018bb287caf5dd0eefd3f8d20d2913072a5585f0c043c7e2b40f21",
            testedBootloader = "S918BXXSAFZF5",
            stockUefi5mSha256 = "69dac88a2fd78c11d2c358a456716f61314f98bf03d204cd5a072aae03e908ff"
        )
    )

    fun profileFor(model: String): S23Profile? = profiles[model.trim().uppercase()]

    fun build(profile: S23Profile, uefiFile: File, ablFile: File, varstoreOrig: ByteArray, minDriver: ByteArray, fullDriver: ByteArray): S23BuildResult {
        val images = buildImages(profile, uefiFile, ablFile, minDriver, fullDriver)
        val varstore = patchVarstore(varstoreOrig)
        return S23BuildResult(profile, images.uefi5m, images.toolsMin, images.toolsFull, varstore)
    }

    fun buildImages(profile: S23Profile, uefiFile: File, ablFile: File, minDriver: ByteArray, fullDriver: ByteArray): S23Images {
        if (!PayloadBuilder.sha256Hex(minDriver).equals(MIN_DRIVER_SHA256, ignoreCase = true)) throw PayloadException("The bundled S23 minimal driver is missing or damaged. Nothing was built.")
        if (!PayloadBuilder.sha256Hex(fullDriver).equals(FULL_DRIVER_SHA256, ignoreCase = true)) throw PayloadException("The bundled S23 full driver is missing or damaged. Nothing was built.")
        val uefiElf = extractUefiElf(uefiFile)
        val uefiSha = PayloadBuilder.sha256Hex(uefiElf)
        if (!uefiSha.equals(profile.uefiSha256, ignoreCase = true)) {
            throw PayloadException("This UEFI package is ${uefiSha.take(16)}…, expected ${profile.uefiBuild} (${profile.uefiSha256.take(16)}…). Nothing was built.")
        }
        if (uefiElf.size > 0x500000) throw PayloadException("The UEFI image is larger than 5 MiB.")
        val uefi5m = uefiElf + ByteArray(0x500000 - uefiElf.size) { 0xAF.toByte() }
        val uefi5mSha = PayloadBuilder.sha256Hex(uefi5m)
        if (!uefi5mSha.equals(profile.uefi5mSha256, ignoreCase = true)) {
            throw PayloadException("The 5 MiB UEFI image hash does not match ${profile.uefiBuild}. Nothing was built.")
        }
        val abl = PayloadBuilder.ablFromFile(ablFile)
        val ablSha = PayloadBuilder.sha256Hex(abl)
        if (!ablSha.equals(profile.ablSha256, ignoreCase = true)) {
            throw PayloadException("This ABL package is ${ablSha.take(16)}…, expected ${profile.ablBuild} (${profile.ablSha256.take(16)}…). Nothing was built.")
        }
        val realOuter = makeDyi3Outer(abl)
        val innerFull = makeDyi3InnerFull(realOuter)
        val innerMin = makeDyi3InnerMin(realOuter)
        val innerMinSha = PayloadBuilder.sha256Hex(innerMin)
        val innerFullSha = PayloadBuilder.sha256Hex(innerFull)
        if (!innerMinSha.equals(profile.innerMinSha256, ignoreCase = true)) {
            throw PayloadException("The built minimal inner FV hash is ${innerMinSha.take(16)}…, expected ${profile.innerMinSha256.take(16)}…. Nothing was built.")
        }
        if (!innerFullSha.equals(profile.innerFullSha256, ignoreCase = true)) {
            throw PayloadException("The built full inner FV hash is ${innerFullSha.take(16)}…, expected ${profile.innerFullSha256.take(16)}…. Nothing was built.")
        }
        val toolsMin = makeFinalToolsFv(innerMin, minDriver)
        val toolsFull = makeFinalToolsFv(innerFull, fullDriver)
        val minSha = PayloadBuilder.sha256Hex(toolsMin)
        val fullSha = PayloadBuilder.sha256Hex(toolsFull)
        if (!minSha.equals(profile.toolsMinSha256, ignoreCase = true)) {
            throw PayloadException("The built minimal toolsfv hash is ${minSha.take(16)}…, expected ${profile.toolsMinSha256.take(16)}…. Nothing was built.")
        }
        if (!fullSha.equals(profile.toolsFullSha256, ignoreCase = true)) {
            throw PayloadException("The built full toolsfv hash is ${fullSha.take(16)}…, expected ${profile.toolsFullSha256.take(16)}…. Nothing was built.")
        }
        verifyToolsFv(toolsMin, innerMin)
        verifyToolsFv(toolsFull, innerFull)
        return S23Images(uefi5m, toolsMin, toolsFull, innerMin, innerFull)
    }

    private fun verifyToolsFv(tools: ByteArray, expectedInner: ByteArray) {
        val fv = unpackToolsFv(tools)
        if (fv.size != 0x10000 + expectedInner.size) throw PayloadException("The built toolsfv has an unexpected size.")
        if (String(fv, 0x28, 4, Charsets.US_ASCII) != "_FVH" || u64(fv, 0x20) != fv.size.toLong()) throw PayloadException("The built toolsfv header is invalid.")
        var sum = 0
        for (i in 0 until 36) sum = (sum + u16(fv, i * 2)) and 0xffff
        if (sum != 0) throw PayloadException("The built toolsfv header checksum is invalid.")
        if (!fv.copyOfRange(0x60, 0x70).contentEquals(uuidBytesLe(TOOLS_FV_GUID))) throw PayloadException("The built toolsfv GUID is invalid.")
        if (!fv.copyOfRange(0x78, 0x88).contentEquals(uuidBytesLe(DRIVER_FILE_GUID)) || fv[0x78 + 18].toInt() != 0x07) throw PayloadException("The built toolsfv driver record is invalid.")
        if (!fv.copyOfRange(0x10000, fv.size).contentEquals(expectedInner)) throw PayloadException("The built toolsfv inner FV does not match the ABL.")
    }

    internal fun unpackToolsFv(tools: ByteArray): ByteArray {
        if (tools.size < 0x1000 || tools.size % 0x1000 != 0) throw PayloadException("The toolsfv image size is invalid.")
        if (String(tools, 0x28, 4, Charsets.US_ASCII) != "_FVH" || u64(tools, 0x20) != tools.size.toLong()) throw PayloadException("The toolsfv outer header is invalid.")
        var sum = 0
        for (i in 0 until 36) sum = (sum + u16(tools, i * 2)) and 0xffff
        if (sum != 0) throw PayloadException("The toolsfv outer header checksum is invalid.")
        if (tools[0x48 + 18].toInt() != 0x0B) throw PayloadException("The toolsfv outer file type is invalid.")
        val fileSize = (tools[0x48 + 20].toInt() and 0xff) or ((tools[0x48 + 21].toInt() and 0xff) shl 8) or ((tools[0x48 + 22].toInt() and 0xff) shl 16)
        if (fileSize < 24 + 24 || 0x48 + fileSize > tools.size) throw PayloadException("The toolsfv outer file is truncated.")
        val secOff = 0x48 + 24
        if (tools[secOff + 3].toInt() != 0x02) throw PayloadException("The toolsfv LZMA section type is invalid.")
        if (!tools.copyOfRange(secOff + 4, secOff + 20).contentEquals(uuidBytesLe(LZMA_GUID))) throw PayloadException("The toolsfv LZMA section GUID is invalid.")
        val secSize = (tools[secOff].toInt() and 0xff) or ((tools[secOff + 1].toInt() and 0xff) shl 8) or ((tools[secOff + 2].toInt() and 0xff) shl 16)
        if (secSize < 24 + 13 || secOff + secSize > 0x48 + fileSize) throw PayloadException("The toolsfv LZMA section is truncated.")
        val comp = tools.copyOfRange(secOff + 24, secOff + secSize)
        val stream = lzmaDecompress(comp)
        if (stream.size < 8 || stream[7] != 0x17.toByte()) throw PayloadException("The toolsfv inner section is malformed.")
        return stream.copyOfRange(8, stream.size)
    }

    private fun extractUefiElf(file: File): ByteArray {
        if (!file.isFile) throw PayloadException("No such file: ${file.name}")
        if (file.length() > 1024L * 1024 * 1024) throw PayloadException("${file.name} is too large to be a BL package.")
        val head = ByteArray(4)
        file.inputStream().use { it.read(head) }
        val isZip = head[0] == 'P'.code.toByte() && head[1] == 'K'.code.toByte() && head[2] == 3.toByte() && head[3] == 4.toByte()
        val names = setOf("uefi.elf", "uefi.elf.lz4", "uefi.img", "uefi.img.lz4")
        val raw: ByteArray = if (isZip) {
            ZipFile(file).use { zip ->
                val entries = zip.entries().asSequence().take(2000).toList()
                val tarEntry = entries.firstOrNull { e ->
                    !e.isDirectory && (e.name.lowercase().endsWith(".tar.md5") || e.name.lowercase().endsWith(".tar")) &&
                        e.name.substringAfterLast('/').uppercase().startsWith("BL_")
                } ?: entries.firstOrNull { e ->
                    !e.isDirectory && (e.name.lowercase().endsWith(".tar.md5") || e.name.lowercase().endsWith(".tar"))
                }
                if (tarEntry != null) {
                    zip.getInputStream(tarEntry).use { tar ->
                        readTarMember(tar, names) ?: throw PayloadException("${tarEntry.name} holds no uefi.elf.lz4 or uefi.elf.")
                    }
                } else {
                    val direct = entries.firstOrNull { e ->
                        !e.isDirectory && e.name.substringAfterLast('/').lowercase() in names
                    } ?: throw PayloadException("${file.name} holds no BL package or uefi.elf.")
                    if (direct.size > 64L * 1024 * 1024) throw PayloadException("${direct.name} is too large.")
                    zip.getInputStream(direct).use { readBounded(it, 64 * 1024 * 1024) }
                }
            }
        } else if (isTarFile(file)) {
            file.inputStream().use { tar ->
                readTarMember(tar, names) ?: throw PayloadException("${file.name} holds no uefi.elf.lz4 or uefi.elf.")
            }
        } else {
            if (file.length() > 64L * 1024 * 1024) throw PayloadException("${file.name} is too large.")
            file.readBytes()
        }
        if (raw.size >= 4 && raw[0] == 0x7f.toByte() && raw[1] == 'E'.code.toByte() && raw[2] == 'L'.code.toByte() && raw[3] == 'F'.code.toByte()) return raw
        val unpacked = PayloadBuilder.lz4Decode(raw, 32 * 1024 * 1024)
            ?: throw PayloadException("The uefi image is neither an ELF file nor an LZ4 stream.")
        if (unpacked.size < 4 || unpacked[0] != 0x7f.toByte() || unpacked[1] != 'E'.code.toByte() || unpacked[2] != 'L'.code.toByte() || unpacked[3] != 'F'.code.toByte()) {
            throw PayloadException("The unpacked uefi image is not an ELF file.")
        }
        return unpacked
    }

    private fun readTarMember(stream: InputStream, wanted: Set<String>): ByteArray? {
        val head = ByteArray(512)
        var entries = 0
        while (entries < 5000) {
            entries++
            var got = 0
            while (got < 512) {
                val r = stream.read(head, got, 512 - got)
                if (r < 0) break
                got += r
            }
            if (got < 512) break
            if (head.all { it == 0.toByte() }) break
            var name = String(head, 0, 100, Charsets.UTF_8).substringBefore('\u0000')
            val prefix = String(head, 345, 155, Charsets.UTF_8).substringBefore('\u0000')
            if (prefix.isNotEmpty()) name = "$prefix/$name"
            val sizeField = String(head, 124, 12, Charsets.US_ASCII).substringBefore('\u0000').trim()
            val size = if (sizeField.isEmpty()) 0L else try {
                sizeField.toLong(8)
            } catch (_: NumberFormatException) {
                throw PayloadException("Bad tar entry size for $name")
            }
            if (size < 0 || size > 1024L * 1024 * 1024) throw PayloadException("Tar member $name is too large.")
            val base = name.substringAfterLast('/').lowercase()
            val padded = ((size + 511) / 512) * 512
            if (base in wanted) {
                if (size > 64L * 1024 * 1024) throw PayloadException("Tar member $name is too large.")
                val data = ByteArray(size.toInt())
                var off = 0
                while (off < data.size) {
                    val r = stream.read(data, off, data.size - off)
                    if (r < 0) throw PayloadException("Tar member $base is truncated.")
                    off += r
                }
                return data
            }
            var skip = padded
            val buf = ByteArray(64 * 1024)
            while (skip > 0) {
                val r = stream.read(buf, 0, minOf(buf.size.toLong(), skip).toInt())
                if (r < 0) break
                skip -= r
            }
        }
        return null
    }

    private fun isTarFile(file: File): Boolean {
        if (file.length() <= 262) return false
        return try {
            java.io.RandomAccessFile(file, "r").use { raf ->
                raf.seek(257)
                val b = ByteArray(5)
                raf.readFully(b)
                String(b, Charsets.US_ASCII) == "ustar"
            }
        } catch (_: Exception) {
            false
        }
    }

    private fun readBounded(ins: InputStream, max: Int): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(64 * 1024)
        while (true) {
            val r = ins.read(buf)
            if (r < 0) break
            if (out.size() + r > max) throw PayloadException("Entry is too large to inspect.")
            out.write(buf, 0, r)
        }
        return out.toByteArray()
    }

    private val FS_GUID = UUID.fromString("8c8ce578-8a3d-4f1c-9935-896185c32dd3")
    private val LZMA_GUID = UUID.fromString("ee4e5898-3914-4259-9d6e-dc7bd79403cf")
    private val TOOLS_FV_GUID = UUID.fromString("c4be3b58-1c19-4881-b101-8d02fce6708b")
    private val BOOTVOL_GUID = UUID.fromString("046fae99-cf2e-49ed-a6a8-a1488b7e80d3")
    private val REAL_FILE_GUID = UUID.fromString("5d1c3a52-7e0b-4c0e-9a41-2f6b8d93c417")
    private val DUMMY_FILE_GUID = UUID.fromString("d28b4d11-0ec5-5bda-8c6b-7805014c0e10")
    private val DRIVER_FILE_GUID = UUID.nameUUIDFromBytes("https://notawhoree.example/s23u/toolsfv/unlock-helper-driver".toByteArray(Charsets.UTF_8))
    private val LINUXLOADER_GUID = UUID.fromString("f536d559-459f-48fa-8bbc-43b554ecae8d")
    private const val HDRLEN = 0x48
    private const val DYI3_FULL_LEN = 0x3b7000

    private fun uuidBytesLe(uuid: UUID): ByteArray {
        val be = ByteArray(16)
        val msb = uuid.mostSignificantBits
        val lsb = uuid.leastSignificantBits
        for (i in 0 until 8) be[i] = (msb ushr (56 - 8 * i)).toByte()
        for (i in 0 until 8) be[8 + i] = (lsb ushr (56 - 8 * i)).toByte()
        val out = ByteArray(16)
        for (i in 0..3) out[i] = be[3 - i]
        out[4] = be[5]; out[5] = be[4]
        out[6] = be[7]; out[7] = be[6]
        System.arraycopy(be, 8, out, 8, 8)
        return out
    }

    private fun uuidName(bytes: ByteArray, off: Int): UUID {
        val be = ByteArray(16)
        for (i in 0..3) be[3 - i] = bytes[off + i]
        be[4] = bytes[off + 5]; be[5] = bytes[off + 4]
        be[6] = bytes[off + 7]; be[7] = bytes[off + 6]
        System.arraycopy(bytes, off + 8, be, 8, 8)
        var msb = 0L; var lsb = 0L
        for (i in 0 until 8) msb = (msb shl 8) or (be[i].toLong() and 0xff)
        for (i in 0 until 8) lsb = (lsb shl 8) or (be[8 + i].toLong() and 0xff)
        return UUID(msb, lsb)
    }

    private fun u16(b: ByteArray, o: Int): Int = (b[o].toInt() and 0xff) or ((b[o + 1].toInt() and 0xff) shl 8)
    private fun u32(b: ByteArray, o: Int): Int = (b[o].toInt() and 0xff) or ((b[o + 1].toInt() and 0xff) shl 8) or
        ((b[o + 2].toInt() and 0xff) shl 16) or ((b[o + 3].toInt() and 0xff) shl 24)
    private fun u64(b: ByteArray, o: Int): Long {
        var v = 0L
        for (i in 7 downTo 0) v = (v shl 8) or (b[o + i].toLong() and 0xff)
        return v
    }
    private fun putU16(b: ByteArray, o: Int, v: Int) { b[o] = (v and 0xff).toByte(); b[o + 1] = ((v ushr 8) and 0xff).toByte() }
    private fun putU32(b: ByteArray, o: Int, v: Int) {
        b[o] = (v and 0xff).toByte(); b[o + 1] = ((v ushr 8) and 0xff).toByte()
        b[o + 2] = ((v ushr 16) and 0xff).toByte(); b[o + 3] = ((v ushr 24) and 0xff).toByte()
    }
    private fun putU64(b: ByteArray, o: Int, v: Long) { for (i in 0..7) b[o + i] = ((v ushr (8 * i)) and 0xff).toByte() }
    private fun alignUp(x: Int, a: Int): Int = ((x + a - 1) / a) * a
    private fun align4(x: Int): Int = (x + 3) and 3.inv()

    private fun fvHeader(length: Int, blockSize: Int, extOffset: Int = 0): ByteArray {
        require(length % blockSize == 0)
        val h = ByteArray(HDRLEN)
        System.arraycopy(uuidBytesLe(FS_GUID), 0, h, 0x10, 16)
        putU64(h, 0x20, length.toLong())
        h[0x28] = '_'.code.toByte(); h[0x29] = 'F'.code.toByte(); h[0x2a] = 'V'.code.toByte(); h[0x2b] = 'H'.code.toByte()
        putU32(h, 0x2c, 0x0003FEFF)
        putU16(h, 0x30, HDRLEN)
        putU16(h, 0x32, 0)
        putU16(h, 0x34, extOffset)
        h[0x37] = 2
        putU32(h, 0x38, length / blockSize)
        putU32(h, 0x3c, blockSize)
        putU32(h, 0x40, 0); putU32(h, 0x44, 0)
        var sum = 0
        for (i in 0 until 36) sum = (sum + u16(h, i * 2)) and 0xffff
        putU16(h, 0x32, (-sum) and 0xffff)
        return h
    }

    private fun ffsHeader(guid: UUID, ftype: Int, bodyLen: Int): ByteArray {
        val total = 24 + bodyLen
        val h = ByteArray(24)
        System.arraycopy(uuidBytesLe(guid), 0, h, 0, 16)
        h[16] = 0
        h[17] = 0xAA.toByte()
        h[18] = ftype.toByte()
        h[19] = 0
        h[20] = (total and 0xff).toByte(); h[21] = ((total ushr 8) and 0xff).toByte(); h[22] = ((total ushr 16) and 0xff).toByte()
        h[23] = 0xF8.toByte()
        var sum = 0
        for (i in 0..15) sum += h[i].toInt() and 0xff
        for (i in 18..22) sum += h[i].toInt() and 0xff
        h[16] = (-sum and 0xff).toByte()
        return h
    }

    private fun section(stype: Int, payload: ByteArray): ByteArray {
        val total = 4 + payload.size
        val out = ByteArray(align4(total))
        out[0] = (total and 0xff).toByte(); out[1] = ((total ushr 8) and 0xff).toByte(); out[2] = ((total ushr 16) and 0xff).toByte()
        out[3] = stype.toByte()
        System.arraycopy(payload, 0, out, 4, payload.size)
        return out
    }

    private fun lzmaCompress(stream: ByteArray): ByteArray {
        val opts = LZMA2Options()
        opts.setDictSize(1 shl 24)
        opts.setLcLp(3, 0)
        opts.setPb(2)
        opts.setMode(LZMA2Options.MODE_NORMAL)
        opts.setNiceLen(64)
        opts.setMatchFinder(LZMA2Options.MF_BT4)
        opts.setDepthLimit(0)
        val out = ByteArrayOutputStream()
        try {
            LZMAOutputStream(out, opts, stream.size.toLong()).use { lz -> lz.write(stream) }
        } catch (e: Exception) {
            throw PayloadException("Could not compress the S23 firmware volume: ${e.message ?: e.javaClass.simpleName}")
        }
        val comp = out.toByteArray()
        if (comp.size < 13 || (comp[0].toInt() and 0xff) != 0x5D) throw PayloadException("The LZMA stream has unexpected properties.")
        return comp
    }

    private fun lzmaDecompress(comp: ByteArray): ByteArray {
        try {
            LZMAInputStream(ByteArrayInputStream(comp)).use { ins ->
                val out = ByteArrayOutputStream()
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val r = ins.read(buf)
                    if (r < 0) break
                    if (out.size() + r > 16 * 1024 * 1024) throw PayloadException("The S23 inner FV is too large.")
                    out.write(buf, 0, r)
                }
                return out.toByteArray()
            }
        } catch (e: PayloadException) {
            throw e
        } catch (e: Exception) {
            throw PayloadException("Could not decode the S23 inner FV: ${e.message ?: e.javaClass.simpleName}")
        }
    }

    private fun makeGuidSection(fv: ByteArray): ByteArray {
        val stream = ByteArrayOutputStream().apply {
            write(byteArrayOf(0x04, 0x00, 0x00, 0x19))
            val n = fv.size + 4
            write(byteArrayOf((n and 0xff).toByte(), ((n ushr 8) and 0xff).toByte(), ((n ushr 16) and 0xff).toByte()))
            write(0x17)
            write(fv)
        }.toByteArray()
        val comp = lzmaCompress(stream)
        val hdr = ByteArray(24)
        val size = 24 + comp.size
        hdr[0] = (size and 0xff).toByte(); hdr[1] = ((size ushr 8) and 0xff).toByte(); hdr[2] = ((size ushr 16) and 0xff).toByte()
        hdr[3] = 0x02
        System.arraycopy(uuidBytesLe(LZMA_GUID), 0, hdr, 4, 16)
        putU16(hdr, 20, 0x18)
        putU16(hdr, 22, 1)
        return hdr + comp
    }

    private fun makeDyi3Outer(abl: ByteArray): ByteArray {
        if (abl.size != 0x400000 || abl[0] != 0x7f.toByte() || abl[1] != 'E'.code.toByte() || abl[2] != 'L'.code.toByte() || abl[3] != 'F'.code.toByte()) {
            throw PayloadException("The ABL package is not the expected 4 MiB ELF.")
        }
        val vol = abl.copyOfRange(0x1000, 0x1000 + 0x252000)
        if (String(vol, 0x28, 4, Charsets.US_ASCII) != "_FVH") throw PayloadException("The ABL has no Samsung outer FV at 0x1000.")
        val size = (vol[HDRLEN + 20].toInt() and 0xff) or ((vol[HDRLEN + 21].toInt() and 0xff) shl 8) or ((vol[HDRLEN + 22].toInt() and 0xff) shl 16)
        val end = HDRLEN + size
        if (end > vol.size) throw PayloadException("The ABL outer FV is truncated.")
        val newLen = alignUp(end, 0x1000)
        val out = ByteArray(newLen) { 0xFF.toByte() }
        System.arraycopy(vol, 0, out, 0, end)
        putU64(out, 0x20, newLen.toLong())
        putU32(out, 0x38, newLen / 0x200)
        System.arraycopy(uuidBytesLe(REAL_FILE_GUID), 0, out, HDRLEN, 16)
        val hdr = out.copyOfRange(HDRLEN, HDRLEN + 24)
        hdr[16] = 0; hdr[17] = 0; hdr[23] = 0
        var sum = 0
        for (i in hdr.indices) sum += hdr[i].toInt() and 0xff
        out[HDRLEN + 16] = (-sum and 0xff).toByte()
        putU16(out, 0x32, 0)
        var fvSum = 0
        for (i in 0 until 36) fvSum = (fvSum + u16(out, i * 2)) and 0xffff
        putU16(out, 0x32, (-fvSum) and 0xffff)
        return out
    }

    private fun extractInnerFv(realOuter: ByteArray): ByteArray {
        val realSize = (realOuter[0x48 + 20].toInt() and 0xff) or ((realOuter[0x48 + 21].toInt() and 0xff) shl 8) or ((realOuter[0x48 + 22].toInt() and 0xff) shl 16)
        val realFile = realOuter.copyOfRange(0x48, 0x48 + realSize)
        val sec = realFile.copyOfRange(24, realFile.size)
        val doff = u16(sec, 20)
        val stream = lzmaDecompress(sec.copyOfRange(doff, sec.size))
        if (stream.size < 8 || stream[7] != 0x17.toByte()) throw PayloadException("The ABL inner FV section is malformed.")
        val fv = stream.copyOfRange(8, stream.size)
        if (String(fv, 0x28, 4, Charsets.US_ASCII) != "_FVH") throw PayloadException("The ABL inner FV is malformed.")
        return fv
    }

    private fun makeDyi3InnerFull(realOuter: ByteArray): ByteArray {
        val oldFv = extractInnerFv(realOuter)
        if (oldFv.size > DYI3_FULL_LEN) throw PayloadException("The ABL inner FV is larger than the driver supports.")
        val newFv = ByteArray(DYI3_FULL_LEN) { 0xFF.toByte() }
        System.arraycopy(oldFv, 0, newFv, 0, oldFv.size)
        putU64(newFv, 0x20, DYI3_FULL_LEN.toLong())
        putU32(newFv, 0x38, DYI3_FULL_LEN / 0x1000)
        putU32(newFv, 0x3c, 0x1000)
        putU32(newFv, 0x40, 0); putU32(newFv, 0x44, 0)
        putU16(newFv, 0x32, 0)
        var sum = 0
        for (i in 0 until 36) sum = (sum + u16(newFv, i * 2)) and 0xffff
        putU16(newFv, 0x32, (-sum) and 0xffff)
        return newFv
    }

    private fun makeDyi3InnerMin(realOuter: ByteArray): ByteArray {
        val oldFv = extractInnerFv(realOuter)
        var pos = HDRLEN
        var llPos = -1
        var llSize = 0
        while (pos + 24 <= oldFv.size) {
            val g = uuidName(oldFv, pos)
            val sz = (oldFv[pos + 20].toInt() and 0xff) or ((oldFv[pos + 21].toInt() and 0xff) shl 8) or ((oldFv[pos + 22].toInt() and 0xff) shl 16)
            if (sz < 24 || pos + sz > oldFv.size) break
            if (g == LINUXLOADER_GUID) { llPos = pos; llSize = sz; break }
            pos = alignUp(pos + sz, 8)
        }
        if (llPos < 0) throw PayloadException("The ABL inner FV has no LinuxLoader record.")
        val newLen = 0x1e0000
        val nfv = ByteArray(newLen) { 0xFF.toByte() }
        System.arraycopy(fvHeader(newLen, 0x1000, 0x60), 0, nfv, 0, HDRLEN)
        val padEnd = alignUp(0x48 + 0x2c, 8)
        if (!oldFv.copyOfRange(0x60, 0x70).contentEquals(uuidBytesLe(BOOTVOL_GUID))) {
            throw PayloadException("The ABL inner FV name GUID is not the expected one.")
        }
        System.arraycopy(oldFv, 0x48, nfv, 0x48, padEnd - 0x48)
        System.arraycopy(oldFv, llPos, nfv, 0x78, llSize)
        if (!nfv.copyOfRange(0x60, 0x70).contentEquals(uuidBytesLe(BOOTVOL_GUID))) throw PayloadException("Minimal FV name GUID mismatch.")
        if (!nfv.copyOfRange(0x78, 0x88).contentEquals(uuidBytesLe(LINUXLOADER_GUID))) throw PayloadException("Minimal FV LinuxLoader record mismatch.")
        return nfv
    }

    private fun makePadArea(): ByteArray {
        val h = ByteArray(24)
        for (i in 0..15) h[i] = 0xFF.toByte()
        h[16] = 0; h[17] = 0xAA.toByte(); h[18] = 0xF0.toByte(); h[19] = 0
        h[20] = 0x2C; h[21] = 0; h[22] = 0; h[23] = 0xF8.toByte()
        var sum = 0
        for (i in 0..15) sum += 0xff
        for (i in 18..22) sum += h[i].toInt() and 0xff
        h[16] = (-sum and 0xff).toByte()
        return h + uuidBytesLe(TOOLS_FV_GUID) + byteArrayOf(0x14, 0, 0, 0, 0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte())
    }

    private fun makeFinalToolsFv(dyi3Inner: ByteArray, driverPe: ByteArray): ByteArray {
        val fvLen = 0x10000 + dyi3Inner.size
        val fv = ByteArray(fvLen) { 0xFF.toByte() }
        System.arraycopy(fvHeader(fvLen, 0x1000, 0x60), 0, fv, 0, HDRLEN)
        System.arraycopy(makePadArea(), 0, fv, 0x48, 0x30)
        val depex = section(0x13, byteArrayOf(0x06, 0x08))
        val peSec = section(0x10, driverPe)
        val driverFfs = ffsHeader(DRIVER_FILE_GUID, 0x07, depex.size + peSec.size) + depex + peSec
        if (0x78 + driverFfs.size > 0x10000) throw PayloadException("The S23 driver does not fit its FV slot.")
        System.arraycopy(driverFfs, 0, fv, 0x78, driverFfs.size)
        System.arraycopy(dyi3Inner, 0, fv, 0x10000, dyi3Inner.size)
        if (!fv.copyOfRange(0x60, 0x70).contentEquals(uuidBytesLe(TOOLS_FV_GUID))) throw PayloadException("Tools FV name GUID mismatch.")
        val outerSec = makeGuidSection(fv)
        val outerFile = ffsHeader(DUMMY_FILE_GUID, 0x0B, outerSec.size) + outerSec
        val flen = alignUp(HDRLEN + outerFile.size, 0x1000)
        val out = ByteArray(flen) { 0xFF.toByte() }
        System.arraycopy(fvHeader(flen, 0x200, 0), 0, out, 0, HDRLEN)
        System.arraycopy(outerFile, 0, out, 0x48, outerFile.size)
        return out
    }

    // ---------------------------------------------------------------- varstore patcher

    private val OLD_APP = "QuestUSB\u0000".toByteArray(Charsets.UTF_16LE)
    private val NEW_APP = "LinuxLoader\u0000".toByteArray(Charsets.UTF_16LE)
    private val APP_NAME = "DefaultBDSBootApp\u0000".toByteArray(Charsets.UTF_16LE)
    private val LOADAUTO_NAME = "LoadAutoImageInPILFlag\u0000".toByteArray(Charsets.UTF_16LE)
    private val LOADAUTO_DATA = byteArrayOf(1, 0, 0, 0)
    private val VAR2_BASES = intArrayOf(0x2000, 0x19000, 0x67000, 0x6E000, 0x7A000)
    private val ACTIVE_BASES = setOf(0x2000, 0x19000)
    private val SAMSUNG_GUID = uuidBytesLe(UUID.fromString("882f8c2b-9646-435f-8de5-f208ff80c1bd"))
    private val EFI_GLOBAL_GUID = uuidBytesLe(UUID.fromString("8be4df61-93ca-11d2-aa0d-00e098032b8c"))

    private data class SubRec(val off: Int, val size: Int, val name: ByteArray, val dataSize: Int, val nameSize: Int)
    private data class ParentRec(val off: Int, val size: Int, val guid: ByteArray, val subs: List<SubRec>)
    private data class StoreInfo(val base: Int, val used: Int, val total: Int, val parents: List<ParentRec>)
    private data class PatchStoreResult(val oldCrc: Int, val midCrc: Int, val base: Int, val midUsed: Int)

    private fun indexOfBytes(hay: ByteArray, needle: ByteArray, from: Int = 0, to: Int = hay.size): Int {
        if (needle.isEmpty()) return from
        val end = to - needle.size
        var i = from
        while (i <= end) {
            var ok = true
            for (j in needle.indices) if (hay[i + j] != needle[j]) { ok = false; break }
            if (ok) return i
            i++
        }
        return -1
    }

    private fun crc32(b: ByteArray, off: Int, len: Int): Int = CRC32().apply { update(b, off, len) }.value.toInt()

    private fun parseStore(d: ByteArray, base: Int): StoreInfo {
        if (String(d, base, 4, Charsets.US_ASCII) != "VAR2") throw PayloadException("No VAR2 store at 0x${base.toString(16)}.")
        val used = u32(d, base + 8)
        val total = u32(d, base + 12)
        if (used < 0x14 || total < used || base + total > d.size) throw PayloadException("Bad VAR2 store at 0x${base.toString(16)}.")
        val parents = ArrayList<ParentRec>()
        var po = base + 0x14
        val end = base + used
        while (po < end) {
            val psz = u32(d, po)
            if (psz < 0x14 || po + psz > end) throw PayloadException("Bad VAR2 parent at 0x${po.toString(16)}.")
            val subs = ArrayList<SubRec>()
            var so = po + 0x14
            val pend = po + psz
            while (so < pend) {
                val ss = u32(d, so)
                if (ss < 0x18 || so + ss > pend) throw PayloadException("Bad VAR2 subrecord at 0x${so.toString(16)}.")
                val dsz = u32(d, so + 12)
                val nsz = u16(d, so + 16)
                if (nsz < 0 || 18 + nsz > ss) throw PayloadException("Bad VAR2 subrecord name at 0x${so.toString(16)}.")
                val name = d.copyOfRange(so + 18, so + 18 + nsz)
                subs.add(SubRec(so, ss, name, dsz, nsz))
                so += ss
            }
            if (so != pend) throw PayloadException("VAR2 subrecords do not fill parent at 0x${po.toString(16)}.")
            parents.add(ParentRec(po, psz, d.copyOfRange(po + 4, po + 20), subs))
            po += psz
        }
        if (po != end) throw PayloadException("VAR2 parents do not fill store at 0x${base.toString(16)}.")
        return StoreInfo(base, used, total, parents)
    }

    private fun makeSubrecord(name: ByteArray, data: ByteArray): ByteArray {
        val nameSize = name.size
        val dataOff = align4(18 + nameSize)
        val size = align4(dataOff + data.size)
        val out = ByteArray(size)
        putU32(out, 0, size)
        putU32(out, 4, 0); putU32(out, 8, 0)
        putU32(out, 12, data.size)
        putU16(out, 16, nameSize)
        System.arraycopy(name, 0, out, 18, nameSize)
        System.arraycopy(data, 0, out, dataOff, data.size)
        return out
    }

    private fun patchStore(d: ByteArray, base: Int): PatchStoreResult? {
        val st = parseStore(d, base)
        if (st.used <= 0x14) return null
        val hits = ArrayList<Pair<ParentRec, SubRec>>()
        for (p in st.parents) for (s in p.subs) if (s.name.contentEquals(APP_NAME)) hits.add(p to s)
        if (hits.size > 1) throw PayloadException("Multiple DefaultBDSBootApp records in 0x${base.toString(16)}.")
        val oldUsed = st.used
        val oldEnd = base + oldUsed
        val oldCrc = crc32(d, base, oldUsed)
        if (hits.size == 1) {
            val (p, sub) = hits[0]
            val recOff = sub.off
            val size = sub.size
            val rec = d.copyOfRange(recOff, recOff + size)
            val dataRel = indexOfBytes(rec, OLD_APP, 18 + sub.nameSize)
            if (dataRel < 0) {
                if (indexOfBytes(rec, NEW_APP, 18 + sub.nameSize) >= 0) return PatchStoreResult(oldCrc, oldCrc, base, oldUsed)
                throw PayloadException("No QuestUSB in DefaultBDSBootApp at 0x${recOff.toString(16)}.")
            }
            if (sub.dataSize != OLD_APP.size) throw PayloadException("Unexpected DefaultBDSBootApp size at 0x${recOff.toString(16)}.")
            val newRecordSize = align4(dataRel + NEW_APP.size)
            if (dataRel + NEW_APP.size <= size) {
                val out = d.copyOfRange(recOff, recOff + size)
                putU32(out, 12, NEW_APP.size)
                System.arraycopy(NEW_APP, 0, out, dataRel, NEW_APP.size)
                System.arraycopy(out, 0, d, recOff, size)
            } else {
                val delta = newRecordSize - size
                if (oldEnd + delta > base + st.total) throw PayloadException("New VAR2 does not fit at 0x${base.toString(16)}.")
                val out = ByteArray(newRecordSize)
                val keep = minOf(dataRel, size)
                System.arraycopy(d, recOff, out, 0, keep)
                putU32(out, 0, newRecordSize)
                putU32(out, 12, NEW_APP.size)
                System.arraycopy(NEW_APP, 0, out, dataRel, NEW_APP.size)
                val after = d.copyOfRange(recOff + size, oldEnd)
                System.arraycopy(out, 0, d, recOff, newRecordSize)
                System.arraycopy(after, 0, d, recOff + newRecordSize, after.size)
                putU32(d, base + 8, oldUsed + delta)
                putU32(d, p.off, p.size + delta)
            }
            // verify
            val st2 = parseStore(d, base)
            val targets = st2.parents.flatMap { it.subs }.filter { it.name.contentEquals(APP_NAME) }
            if (targets.size != 1) throw PayloadException("DefaultBDSBootApp count mismatch after patch.")
            val s2 = targets[0]
            val rec2 = d.copyOfRange(s2.off, s2.off + s2.size)
            if (s2.dataSize != NEW_APP.size || indexOfBytes(rec2, NEW_APP, 18 + s2.nameSize) < 0) throw PayloadException("DefaultBDSBootApp data mismatch after patch.")
            val newUsed = oldUsed + if (dataRel + NEW_APP.size <= size) 0 else newRecordSize - size
            return PatchStoreResult(oldCrc, crc32(d, base, newUsed), base, newUsed)
        } else {
            val wantGuid = if (base in ACTIVE_BASES) SAMSUNG_GUID else EFI_GLOBAL_GUID
            var parent = st.parents.firstOrNull { it.guid.contentEquals(wantGuid) }
            if (parent == null && st.parents.size == 1) parent = st.parents[0]
            if (parent == null) throw PayloadException("No suitable parent for DefaultBDSBootApp in 0x${base.toString(16)}.")
            val rec = makeSubrecord(APP_NAME, NEW_APP)
            if (oldEnd + rec.size > base + st.total) throw PayloadException("No space for DefaultBDSBootApp in 0x${base.toString(16)}.")
            val insertAt = parent.off + parent.size
            val after = d.copyOfRange(insertAt, oldEnd)
            System.arraycopy(rec, 0, d, insertAt, rec.size)
            System.arraycopy(after, 0, d, insertAt + rec.size, after.size)
            putU32(d, base + 8, oldUsed + rec.size)
            putU32(d, parent.off, parent.size + rec.size)
            val st2 = parseStore(d, base)
            val targets = st2.parents.flatMap { it.subs }.filter { it.name.contentEquals(APP_NAME) }
            if (targets.size != 1) throw PayloadException("DefaultBDSBootApp count mismatch after insert.")
            val s2 = targets[0]
            val rec2 = d.copyOfRange(s2.off, s2.off + s2.size)
            if (s2.dataSize != NEW_APP.size || indexOfBytes(rec2, NEW_APP, 18 + s2.nameSize) < 0) throw PayloadException("DefaultBDSBootApp data mismatch after insert.")
            val newUsed = oldUsed + rec.size
            return PatchStoreResult(oldCrc, crc32(d, base, newUsed), base, newUsed)
        }
    }

    private fun addLoadAutoActive(d: ByteArray, base: Int): PatchStoreResult {
        val st = parseStore(d, base)
        val p = st.parents[0]
        val oldUsed = st.used
        val oldCrc = crc32(d, base, oldUsed)
        val rec = makeSubrecord(LOADAUTO_NAME, LOADAUTO_DATA)
        val end = base + oldUsed
        if (end + rec.size > base + st.total) throw PayloadException("No space for LoadAuto in 0x${base.toString(16)}.")
        System.arraycopy(rec, 0, d, end, rec.size)
        putU32(d, base + 8, oldUsed + rec.size)
        putU32(d, p.off, p.size + rec.size)
        val newUsed = oldUsed + rec.size
        return PatchStoreResult(oldCrc, crc32(d, base, newUsed), base, newUsed)
    }

    private fun addLoadAutoEfiGlobal(d: ByteArray, base: Int): PatchStoreResult {
        val st = parseStore(d, base)
        val oldUsed = st.used
        val oldCrc = crc32(d, base, oldUsed)
        val sub = makeSubrecord(LOADAUTO_NAME, LOADAUTO_DATA)
        val parent = ByteArray(0x14 + sub.size)
        putU32(parent, 0, 0x14 + sub.size)
        System.arraycopy(EFI_GLOBAL_GUID, 0, parent, 4, 16)
        System.arraycopy(sub, 0, parent, 0x14, sub.size)
        val end = base + oldUsed
        if (end + parent.size > base + st.total) throw PayloadException("No space for EFI_GLOBAL in 0x${base.toString(16)}.")
        System.arraycopy(parent, 0, d, end, parent.size)
        val newUsed = oldUsed + parent.size
        putU32(d, base + 8, newUsed)
        return PatchStoreResult(oldCrc, crc32(d, base, newUsed), base, newUsed)
    }

    private fun updateDstrCrcs(d: ByteArray, mapping: Map<Int, Int>) {
        var updated = 0
        var pos = 0
        val needle = "DStr".toByteArray(Charsets.US_ASCII)
        while (true) {
            val at = indexOfBytes(d, needle, pos)
            if (at < 0) break
            if (at + 0x2C <= d.size) {
                val old = u32(d, at + 0x14)
                val newCrc = mapping[old]
                if (newCrc != null) {
                    putU32(d, at + 0x14, newCrc)
                    putU32(d, at + 0x28, crc32(d, at, 0x28))
                    updated++
                }
            }
            pos = at + 1
        }
        if (updated == 0) throw PayloadException("No DStr records updated in the varstore.")
    }

    fun patchVarstore(orig: ByteArray): ByteArray {
        if (orig.size != 0x80000) throw PayloadException("The uefivarstore dump must be 512 KiB (got ${orig.size} bytes).")
        val d = orig.copyOf()
        val mapping = HashMap<Int, Int>()
        val ranges = ArrayList<Pair<Int, Int>>()
        val seen = HashSet<Int>()
        for (base in VAR2_BASES) {
            if (String(orig, base, 4, Charsets.US_ASCII) != "VAR2") continue
            val res = patchStore(d, base)
            if (res == null) {
                if (base in ACTIVE_BASES) throw PayloadException("Active VAR2 store at 0x${base.toString(16)} is empty.")
                seen.add(base)
                continue
            }
            var midUsed = res.midUsed
            var b = res.base
            if (base in ACTIVE_BASES) {
                val r1 = addLoadAutoActive(d, base)
                midUsed = r1.midUsed
                val r2 = addLoadAutoEfiGlobal(d, base)
                midUsed = r2.midUsed
                val oldOrigUsed = u32(orig, base + 8)
                val oldOrigCrc = crc32(orig, base, oldOrigUsed)
                val finalCrc = crc32(d, base, midUsed)
                mapping[oldOrigCrc] = finalCrc
            } else {
                mapping[res.oldCrc] = res.midCrc
            }
            ranges.add(b to b + midUsed)
            seen.add(base)
        }
        if (seen.size != VAR2_BASES.size) throw PayloadException("The uefivarstore dump is missing one or more VAR2 stores.")
        updateDstrCrcs(d, mapping)
        val needle = "DStr".toByteArray(Charsets.US_ASCII)
        for (off in 0 until d.size - 0x30 step 0x1000) {
            if (d.copyOfRange(off, off + 4).contentEquals(needle)) {
                if (crc32(d, off, 0x28) != u32(d, off + 0x28)) throw PayloadException("Bad DStr CRC at 0x${off.toString(16)}.")
            }
        }
        val allowed = ArrayList(ranges)
        for (off in 0 until orig.size - 0x30 step 0x1000) {
            if (orig.copyOfRange(off, off + 4).contentEquals(needle)) allowed.add((off + 0x14) to (off + 0x2C))
        }
        for (i in orig.indices) {
            if (orig[i] != d[i]) {
                var ok = false
                for ((lo, hi) in allowed) if (i >= lo && i < hi) { ok = true; break }
                if (!ok) throw PayloadException("Unexpected varstore change at 0x${i.toString(16)}.")
            }
        }
        return d
    }
}
