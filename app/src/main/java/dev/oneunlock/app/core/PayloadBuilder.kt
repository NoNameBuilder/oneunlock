package dev.oneunlock.app.core

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.security.MessageDigest
import java.util.UUID
import java.util.zip.ZipFile

class PayloadException(message: String) : Exception(message)

data class DonorProfile(
    val id: String,
    val model: String?,
    val donorBuild: String?,
    val ablSha256: String?,
    val ablSize: Int?,
    val volOffset: Int,
    val volLength: Int?,
    val volSha256: String?,
    val outputName: String,
    val outputSize: Int?,
    val outputSha256: String?,
    val freshGuid: String?,
    val verified: Boolean,
    val alignBytes: Int = 512,
    val maxPartitionBytes: Int = 2 * 1024 * 1024,
    val maxSupportedBinary: Int? = null,
    val easierDowngradeMaxBinary: Int? = null,
    val partitionSizeBytes: Long? = null
) {
    companion object {
        fun generic(model: String? = null): DonorProfile = DonorProfile(
            id = "generic",
            model = model,
            donorBuild = null,
            ablSha256 = null,
            ablSize = null,
            volOffset = 0x1000,
            volLength = null,
            volSha256 = null,
            outputName = "toolsfv-custom.bin",
            outputSize = null,
            outputSha256 = null,
            freshGuid = "5d1c3a52-7e0b-4c0e-9a41-2f6b8d93c417",
            verified = false
        )
    }
}

data class BuildResult(
    val outputName: String,
    val output: ByteArray,
    val sha256: String,
    val size: Int,
    val diffOffsets: List<Int>,
    val packedIntact: Boolean,
    val verifiedExact: Boolean,
    val sourceVolumeLength: Int,
    val outputVolumeLength: Int,
    val warnings: List<String>
)

object PayloadBuilder {
    private val LZ4_BLOCK_MAX = mapOf(4 to (1 shl 16), 5 to (1 shl 18), 6 to (1 shl 20), 7 to (1 shl 22))
    private const val BLOCK = 0x200
    private const val FV_SIG = 0x4856465f
    private const val FFS_SIG = 0x4856465f
    private const val MAX_INPUT_FILE_BYTES = 1024L * 1024 * 1024
    private const val MAX_ABL_BYTES = 32 * 1024 * 1024
    private const val MAX_ZIP_ENTRIES = 2000

    fun sha256Hex(bytes: ByteArray): String {
        val d = MessageDigest.getInstance("SHA-256").digest(bytes)
        return d.joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }

    fun buildFile(file: File, profile: DonorProfile): BuildResult {
        if (!file.isFile) throw PayloadException("No such file: ${file.name}")
        checkDonorName(file, profile)
        val abl = try {
            ablFromFile(file)
        } catch (e: PayloadException) {
            throw e
        } catch (e: Exception) {
            throw PayloadException("Stopped while reading ${file.name}: ${e.message ?: e.javaClass.simpleName}. The download may be cut off or damaged.")
        }
        return buildAbl(abl, profile)
    }

    fun donorTokens(file: File): List<String> {
        val names = ArrayList<String>()
        names.add(file.name)
        try {
            val head = ByteArray(4)
            file.inputStream().use { it.read(head) }
            if (head[0] == 'P'.code.toByte() && head[1] == 'K'.code.toByte() &&
                head[2] == 3.toByte() && head[3] == 4.toByte()
            ) {
                ZipFile(file).use { zip ->
                    zip.entries().asSequence().take(MAX_ZIP_ENTRIES).forEach { names.add(it.name) }
                }
            }
        } catch (_: Exception) {
        }
        val tokens = LinkedHashSet<String>()
        for (name in names) {
            val base = name.substringAfterLast('/')
            val idx = base.indexOf("BL_", ignoreCase = true)
            if (idx < 0) continue
            val token = base.substring(idx + 3)
                .substringBefore('_')
                .substringBefore('.')
                .trim()
                .uppercase()
            if (token.length >= 8) tokens.add(token)
        }
        return tokens.toList()
    }

    private fun checkDonorName(file: File, profile: DonorProfile) {
        val expectedModel = profile.model?.takeIf { it.isNotBlank() } ?: return
        val expectedCode = expectedModel.removePrefix("SM-").uppercase()
        val tokens = donorTokens(file)
        for (token in tokens) {
            val parsed = FirmwareParser.parse(token, expectedModel)
            if (parsed != null) {
                val donor = profile.donorBuild
                if (donor != null && !parsed.pda.equals(donor, ignoreCase = true)) {
                    throw PayloadException("This BL package is ${parsed.pda}, but $expectedModel needs $donor. Nothing was built or written.")
                }
                if (profile.id == "generic") {
                    genericDonorProblem(parsed, expectedModel)?.let { throw PayloadException(it) }
                }
                continue
            }
            if (Regex("^[A-Z]\\d{3,4}").containsMatchIn(token) && !token.startsWith(expectedCode)) {
                throw PayloadException("This BL package is $token, which is not for $expectedModel. Nothing was built or written.")
            }
        }
        if (tokens.isEmpty()) {
            throw PayloadException("Could not read a BL model/build from the file name. Pick the original BL_*.tar.md5 (or BL_*.tar.md5.zip) for $expectedModel. Nothing was built or written.")
        }
        if (profile.id == "generic" && tokens.none { FirmwareParser.parse(it, expectedModel) != null }) {
            throw PayloadException("Could not read a Samsung build number from the BL file name for $expectedModel. Import the original BL_*.tar.md5. Nothing was built or written.")
        }
    }

    internal fun genericDonorProblem(parsed: FirmwareInfo, model: String): String? {
        val code = model.removePrefix("SM-").trim().uppercase()
        val oneUi7 = when {
            code.startsWith("S931") || code.startsWith("S936") || code.startsWith("S937") || code.startsWith("S938") ->
                parsed.yearValue == 2025 && parsed.majorGeneration == 'A'
            code.startsWith("S921") || code.startsWith("S926") || code.startsWith("S928") ||
                code.startsWith("F956") || code.startsWith("F741") ->
                parsed.yearValue == 2025 && parsed.majorGeneration == 'B'
            else -> parsed.yearValue == 2025
        }
        if (oneUi7) return null
        return "This BL package is ${parsed.pda}, which is not a One UI 7 bootloader for $model. The bootloader unlock screen was removed in One UI 8, so a newer donor cannot unlock this phone. Import a One UI 7 BL package. Nothing was built or written."
    }

    fun buildBytes(input: ByteArray, profile: DonorProfile): BuildResult = buildAbl(ablFromBytes(input), profile)

    fun buildAbl(abl: ByteArray, profile: DonorProfile): BuildResult {
        if (abl.size < 4 || !(abl[0] == 0x7f.toByte() && abl[1] == 'E'.code.toByte() && abl[2] == 'L'.code.toByte() && abl[3] == 'F'.code.toByte())) {
            throw PayloadException("That is not an ELF file, so it holds no abl.elf.")
        }
        if (profile.ablSize != null && abl.size != profile.ablSize) {
            throw PayloadException(
                "Wrong abl.elf for ${profile.donorBuild ?: profile.id}.\nExpected ${profile.ablSize} bytes, sha256 ${profile.ablSha256}.\n" +
                    "Got ${abl.size} bytes, sha256 ${sha256Hex(abl)}."
            )
        }
        if (profile.ablSha256 != null) {
            val got = sha256Hex(abl)
            if (!got.equals(profile.ablSha256, ignoreCase = true)) {
                throw PayloadException(
                    "Wrong abl.elf for ${profile.donorBuild ?: profile.id}.\nExpected ${profile.ablSize} bytes, sha256 ${profile.ablSha256}.\n" +
                        "Got ${abl.size} bytes, sha256 $got."
                )
            }
        }

        val warnings = ArrayList<String>()
        val vol: ByteArray
        if (profile.volLength != null) {
            val end = profile.volOffset + profile.volLength
            if (profile.volOffset < 0 || end > abl.size) {
                throw PayloadException("The ABL file is shorter than the expected volume at 0x${profile.volOffset.toString(16)}.")
            }
            vol = abl.copyOfRange(profile.volOffset, end)
            if (profile.volSha256 != null) {
                val got = sha256Hex(vol)
                if (!got.equals(profile.volSha256, ignoreCase = true)) {
                    throw PayloadException("The volume at 0x${profile.volOffset.toString(16)} is not the expected one.\nExpected sha256 ${profile.volSha256}\nGot $got")
                }
            }
        } else {
            val at = locateVolume(abl, profile.volOffset)
                ?: throw PayloadException("No Samsung outer firmware volume (FV header) was found in this abl.elf.")
            val len = u64le(abl, at + 0x20)
            if (len <= 0 || len > abl.size - at || len > Int.MAX_VALUE) {
                throw PayloadException("The firmware volume at 0x${at.toString(16)} has an implausible length 0x${len.toString(16)}.")
            }
            vol = abl.copyOfRange(at, at + len.toInt())
            warnings.add("Expert mode: this donor was not verified against a known-good hash.")
        }

        val guidBytes = if (profile.freshGuid != null) uuidBytesLe(profile.freshGuid) else uuidBytesLe(UUID.randomUUID().toString())
        if (profile.alignBytes != 512 && profile.alignBytes != 4096) {
            throw PayloadException("Unsupported volume alignment: ${profile.alignBytes}")
        }
        val (out, end) = repackVolume(vol, guidBytes, profile.alignBytes)
        if (out.size > profile.maxPartitionBytes) {
            throw PayloadException(
                "The repacked volume is ${out.size} bytes, larger than the ${profile.maxPartitionBytes}-byte toolsfv partition. This ABL cannot be used."
            )
        }
        val gotSha = sha256Hex(out)
        if (profile.outputSize != null && out.size != profile.outputSize) {
            throw PayloadException(
                "The result is not the expected file.\nExpected ${profile.outputSize} bytes, sha256 ${profile.outputSha256 ?: "(any)"}.\nGot ${out.size} bytes, sha256 $gotSha. Nothing was written."
            )
        }
        if (profile.outputSha256 != null && !gotSha.equals(profile.outputSha256, ignoreCase = true)) {
            throw PayloadException(
                "The result is not the verified file.\nExpected ${profile.outputSize} bytes, sha256 ${profile.outputSha256}.\nGot ${out.size} bytes, sha256 $gotSha. Nothing was written."
            )
        }
        val diff = ArrayList<Int>()
        for (i in out.indices) {
            if (out[i] != vol[i]) diff.add(i)
        }
        val packedStart = 0x48 + 24
        val packedIntact = out.size >= end && vol.size >= end &&
            out.copyOfRange(packedStart, end).contentEquals(vol.copyOfRange(packedStart, end))
        if (!packedIntact) {
            warnings.add("The packed payload inside the volume differs from the source; do not use this image.")
        }
        val verifiedExact = profile.outputSha256 != null && gotSha.equals(profile.outputSha256, ignoreCase = true)
        return BuildResult(
            outputName = profile.outputName,
            output = out,
            sha256 = gotSha,
            size = out.size,
            diffOffsets = diff,
            packedIntact = packedIntact,
            verifiedExact = verifiedExact,
            sourceVolumeLength = vol.size,
            outputVolumeLength = out.size,
            warnings = warnings
        )
    }

    private fun locateVolume(abl: ByteArray, preferred: Int): Int? {
        fun ok(at: Int): Boolean {
            if (at < 0 || at + 0x48 > abl.size) return false
            if (u32le(abl, at + 0x28) != FV_SIG) return false
            if (u16le(abl, at + 0x30) != 0x48) return false
            val len = u64le(abl, at + 0x20)
            if (len <= 0x48 || at + len > abl.size) return false
            val blocks = u32le(abl, at + 0x38)
            val block = u32le(abl, at + 0x3c)
            return block == BLOCK && blocks.toLong() * BLOCK == len
        }
        if (ok(preferred)) return preferred
        var at = 0
        while (at + 0x48 <= abl.size) {
            if (abl[at + 0x28] == '_'.code.toByte() && abl[at + 0x29] == 'F'.code.toByte() &&
                abl[at + 0x2a] == 'V'.code.toByte() && abl[at + 0x2b] == 'H'.code.toByte() && ok(at)
            ) return at
            at += 8
        }
        return null
    }

    private fun repackVolume(vol: ByteArray, freshGuidBytes: ByteArray, align: Int = BLOCK): Pair<ByteArray, Int> {
        if (vol.size < 0x48) throw PayloadException("The volume is too small to be a firmware volume.")
        val length = u64le(vol, 0x20)
        val sig = u32le(vol, 0x28)
        val hlen = u16le(vol, 0x30)
        val blocks = u32le(vol, 0x38)
        val block = u32le(vol, 0x3c)
        if (sig != FV_SIG || hlen != 0x48 || block != BLOCK || blocks.toLong() * BLOCK != length || length != vol.size.toLong() || words(vol, 0, hlen) != 0) {
            throw PayloadException("The volume is not the shape of Samsung's outer firmware volume.")
        }
        if (hlen + 24 > vol.size) throw PayloadException("The volume header is truncated.")
        val size = (vol[hlen + 20].toInt() and 0xff) or ((vol[hlen + 21].toInt() and 0xff) shl 8) or ((vol[hlen + 22].toInt() and 0xff) shl 16)
        val end = hlen + size
        if (end > vol.size) throw PayloadException("The packed file ends past the volume (0x${end.toString(16)} > 0x${vol.size.toString(16)}).")
        if ((vol[hlen + 17].toInt() and 0xff) != 0xAA) {
            throw PayloadException("The packed file checksum marker is not 0xAA; this is not Samsung's outer volume.")
        }
        if ((vol[hlen + 18].toInt() and 0xff) != 0x0B) {
            throw PayloadException("The packed file is not a firmware volume image; this is not Samsung's outer volume.")
        }
        if ((vol[hlen + 16].toInt() and 0xff) != fileSum(vol, hlen, hlen + 24)) {
            throw PayloadException("The packed file header checksum is wrong; this is not Samsung's outer volume.")
        }
        for (i in end until vol.size) {
            if ((vol[i].toInt() and 0xff) != 0xff) throw PayloadException("The empty space after the packed file is not 0xFF as expected.")
        }
        val newLen = ((end + align - 1) / align) * align
        if (newLen < end) throw PayloadException("Could not align the volume length.")
        val out = ByteArray(newLen)
        System.arraycopy(vol, 0, out, 0, end)
        for (i in end until newLen) out[i] = 0xff.toByte()
        putU64le(out, 0x20, newLen.toLong())
        putU32le(out, 0x38, newLen / BLOCK)
        System.arraycopy(freshGuidBytes, 0, out, hlen, 16)
        out[hlen + 16] = fileSum(out, hlen, hlen + 24).toByte()
        putU16le(out, 0x32, 0)
        putU16le(out, 0x32, (-words(out, 0, hlen)) and 0xffff)
        return out to end
    }

    private fun words(b: ByteArray, from: Int, to: Int): Int {
        var sum = 0
        var i = from
        while (i + 1 < to) {
            sum += u16le(b, i)
            i += 2
        }
        if (i < to) sum += (b[i].toInt() and 0xff)
        return sum and 0xffff
    }

    private fun fileSum(b: ByteArray, from: Int, to: Int): Int {
        var sum = 0
        for (i in from until to) {
            val v = if (i - from == 16 || i - from == 17 || i - from == 23) 0 else (b[i].toInt() and 0xff)
            sum = (sum + v) and 0xff
        }
        return (-sum) and 0xff
    }

    private fun uuidBytesLe(text: String): ByteArray {
        val hex = text.replace("-", "")
        if (hex.length != 32 || !Regex("^[0-9a-fA-F]{32}$").matches(hex)) throw PayloadException("Bad GUID: $text")
        val be = ByteArray(16) { hex.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
        val out = ByteArray(16)
        for (i in 0..3) out[i] = be[3 - i]
        out[4] = be[5]; out[5] = be[4]
        out[6] = be[7]; out[7] = be[6]
        System.arraycopy(be, 8, out, 8, 8)
        return out
    }

    // ------------------------------------------------------------------ input handling

    fun ablFromFile(file: File): ByteArray {
        if (file.length() > MAX_INPUT_FILE_BYTES) {
            throw PayloadException("${file.name} is larger than 1 GB, so it is not a Samsung BL package.")
        }
        val head = ByteArray(4)
        file.inputStream().use { it.read(head) }
        if (head[0] == 'P'.code.toByte() && head[1] == 'K'.code.toByte() && head[2] == 3.toByte() && head[3] == 4.toByte()) {
            ZipFile(file).use { zip ->
                val names = zip.entries().asSequence().take(MAX_ZIP_ENTRIES).map { it.name }.toList()
                var candidates = names.filter { n ->
                    val lower = n.lowercase()
                    (lower.endsWith(".tar.md5") || lower.endsWith(".tar")) &&
                        File(n).name.uppercase().startsWith("BL_")
                }
                if (candidates.isEmpty()) candidates = names.filter { it.lowercase().endsWith(".tar.md5") || it.lowercase().endsWith(".tar") }
                if (candidates.isEmpty()) {
                    val direct = names.firstOrNull { it.lowercase().endsWith("abl.elf.lz4") || it.lowercase().endsWith("abl.elf") }
                        ?: throw PayloadException("${file.name} holds no BL package (BL_*.tar.md5) or abl.elf.")
                    val entry = zip.getEntry(direct)
                    if (entry.size > MAX_ABL_BYTES) throw PayloadException("${file.name}: $direct is too large to be an abl image.")
                    return zip.getInputStream(entry).use { decodeStreamToAbl(it) }
                }
                if (candidates.size > 1) throw PayloadException("${file.name} holds more than one BL package: ${candidates.sorted().joinToString(", ")}")
                val entry = zip.getEntry(candidates[0])
                return zip.getInputStream(entry).use { tarInputStream ->
                    val member = readTarMember(tarInputStream, setOf("abl.elf.lz4", "abl.elf"))
                        ?: throw PayloadException("${candidates[0]} holds no member abl.elf.lz4")
                    ensureElf(member, file.name)
                }
            }
        }
        if (isTarFile(file)) {
            file.inputStream().use { stream ->
                val member = readTarMember(stream, setOf("abl.elf.lz4", "abl.elf"))
                    ?: throw PayloadException("${file.name} holds no member abl.elf.lz4")
                return ensureElf(member, file.name)
            }
        }
        if (file.length() > MAX_ABL_BYTES) {
            throw PayloadException("${file.name} is too large to be an abl.elf or abl.elf.lz4.")
        }
        val data = file.readBytes()
        return ablFromBytes(data, file.name)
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

    fun ablFromBytes(data: ByteArray, name: String = "input"): ByteArray {
        if (data.size > MAX_INPUT_FILE_BYTES) throw PayloadException("$name is too large.")
        if (data.size >= 4 && data[0] == 0x7f.toByte() && data[1] == 'E'.code.toByte() && data[2] == 'L'.code.toByte() && data[3] == 'F'.code.toByte()) {
            if (data.size > MAX_ABL_BYTES) throw PayloadException("$name is larger than ${MAX_ABL_BYTES / (1024 * 1024)} MiB; refusing it.")
            return data
        }
        if (data.size > 262 && String(data, 257, 5, Charsets.US_ASCII) == "ustar" && firstTarName(data).isNotEmpty()) {
            val member = readTarMember(ByteArrayInputStream(data), setOf("abl.elf.lz4", "abl.elf"))
                ?: throw PayloadException("$name holds no member abl.elf.lz4")
            return ensureElf(member, name)
        }
        val out = lz4Decode(data) ?: throw PayloadException("$name is not an ELF file, an lz4 file, a tar or a zip")
        return ensureElf(out, name)
    }

    private fun decodeStreamToAbl(stream: InputStream): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(64 * 1024)
        var total = 0L
        while (true) {
            val r = stream.read(buf)
            if (r < 0) break
            total += r
            if (total > MAX_ABL_BYTES) throw PayloadException("The packed abl file is larger than ${MAX_ABL_BYTES / (1024 * 1024)} MiB; refusing it.")
            out.write(buf, 0, r)
        }
        return ablFromBytes(out.toByteArray(), "zip entry")
    }

    private fun ensureElf(abl: ByteArray, where: String): ByteArray {
        if (abl.size >= 4 && abl[0] == 0x7f.toByte() && abl[1] == 'E'.code.toByte() && abl[2] == 'L'.code.toByte() && abl[3] == 'F'.code.toByte()) return abl
        return lz4Decode(abl) ?: throw PayloadException("$where: the unpacked data is not an ELF file, so it holds no abl.elf.")
    }

    private fun firstTarName(data: ByteArray): String = String(data, 0, 100, Charsets.UTF_8).substringBefore('\u0000')

    private fun readTarMember(stream: InputStream, wanted: Set<String>): ByteArray? {
        val head = ByteArray(512)
        while (true) {
            var got = 0
            while (got < 512) {
                val r = stream.read(head, got, 512 - got)
                if (r < 0) break
                got += r
            }
            if (got < 512) return null
            if (head.all { it == 0.toByte() }) return null
            val name = String(head, 0, 100, Charsets.UTF_8).substringBefore('\u0000')
            val sizeField = String(head, 124, 12, Charsets.US_ASCII).substringBefore('\u0000').trim()
            val size = if (sizeField.isEmpty()) 0L else try {
                sizeField.toLong(8)
            } catch (_: NumberFormatException) {
                throw PayloadException("Bad tar entry size for $name")
            }
            if (size < 0 || size > MAX_INPUT_FILE_BYTES) throw PayloadException("Tar member $name is too large ($size bytes).")
            val padded = ((size + 511) / 512) * 512
            val base = name.substringAfterLast('/')
            if (base in wanted) {
                if (size > MAX_ABL_BYTES) throw PayloadException("Tar member $name is too large ($size bytes).")
                val out = ByteArrayOutputStream()
                var left = size
                val buf = ByteArray(64 * 1024)
                while (left > 0) {
                    val r = stream.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
                    if (r < 0) throw PayloadException("Tar member $name is truncated.")
                    out.write(buf, 0, r)
                    left -= r
                }
                return out.toByteArray()
            }
            var skip = padded
            val buf = ByteArray(64 * 1024)
            while (skip > 0) {
                val r = stream.read(buf, 0, minOf(buf.size.toLong(), skip).toInt())
                if (r < 0) break
                skip -= r
            }
        }
    }

    // ------------------------------------------------------------------ LZ4 (port of make-file.py)

    private fun lz4BlockDecode(src: ByteArray, maxOut: Int = MAX_ABL_BYTES, dict: ByteArray? = null): ByteArray {
        if (maxOut <= 0) throw PayloadException("LZ4: output limit is zero")
        val history = when {
            dict == null -> null
            dict.size > 65536 -> dict.copyOfRange(dict.size - 65536, dict.size)
            else -> dict
        }
        val prefix = history?.size ?: 0
        val initialExtra = minOf(maxOut, 64 * 1024)
        var out = ByteArray(prefix + initialExtra)
        if (prefix > 0) System.arraycopy(history!!, 0, out, 0, prefix)
        var outSize = prefix
        fun ensure(extra: Int) {
            val needLong = outSize.toLong() + extra.toLong()
            if (needLong > Int.MAX_VALUE) throw PayloadException("LZ4: output too large")
            if (needLong - prefix > maxOut.toLong()) throw PayloadException("LZ4: output exceeds limit")
            val need = needLong.toInt()
            if (need > out.size) {
                var cap = out.size
                while (cap < need) {
                    if (cap > (1 shl 30)) {
                        cap = need
                        break
                    }
                    cap = cap shl 1
                }
                val limitCap = (prefix.toLong() + maxOut.toLong()).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
                if (cap > limitCap) cap = limitCap
                if (cap < need) cap = need
                out = out.copyOf(cap)
            }
        }
        var s = 0
        val n = src.size
        while (s < n && outSize - prefix < maxOut) {
            val tok = src[s].toInt() and 0xff
            s++
            var lit = tok ushr 4
            if (lit == 15) {
                while (true) {
                    if (s >= n) throw PayloadException("LZ4: block ends inside a literal length")
                    val b = src[s].toInt() and 0xff
                    s++
                    lit += b
                    if (lit > maxOut) throw PayloadException("LZ4: literal length too large")
                    if (b != 255) break
                }
            }
            if (lit < 0 || lit > n - s) throw PayloadException("LZ4: block ends inside its literals")
            ensure(lit)
            System.arraycopy(src, s, out, outSize, lit)
            outSize += lit
            s += lit
            if (s >= n) break
            if (s + 2 > n) throw PayloadException("LZ4: block ends inside an offset")
            val off = (src[s].toInt() and 0xff) or ((src[s + 1].toInt() and 0xff) shl 8)
            s += 2
            var m = tok and 15
            if (m == 15) {
                while (true) {
                    if (s >= n) throw PayloadException("LZ4: block ends inside a match length")
                    val b = src[s].toInt() and 0xff
                    s++
                    m += b
                    if (m > maxOut) throw PayloadException("LZ4: match length too large")
                    if (b != 255) break
                }
            }
            m += 4
            if (m < 0) throw PayloadException("LZ4: match length overflow")
            if (off == 0 || off > outSize) throw PayloadException("LZ4: match points before the start of the block")
            ensure(m)
            var from = outSize - off
            for (i in 0 until m) {
                out[outSize++] = out[from++]
            }
        }
        if (s < n) throw PayloadException("LZ4: output exceeds limit")
        return out.copyOfRange(prefix, outSize)
    }

    private fun lz4FrameDecode(data: ByteArray, start: Int, maxOut: Int): Pair<ByteArray, Int>? {
        val n = data.size
        if (start < 0 || start + 7 > n || u32le(data, start) != 0x184D2204) return null
        val flg = data[start + 4].toInt() and 0xff
        val bd = data[start + 5].toInt() and 0xff
        if (((flg ushr 6) and 3) != 1 || (flg and 0x02) != 0) return null
        val blockMax = LZ4_BLOCK_MAX[(bd ushr 4) and 0xf] ?: return null
        var p = start + 6
        var contentSize: Long? = null
        if ((flg and 0x08) != 0) {
            if (p + 8 > n) return null
            val cs = u64le(data, p)
            if (cs < 0 || cs > maxOut.toLong()) return null
            contentSize = cs
            p += 8
        }
        if ((flg and 0x01) != 0) {
            if (p + 4 > n) return null
            p += 4
        }
        if (p + 1 > n) return null
        p += 1
        val hasBlockChecksum = (flg and 0x10) != 0
        val hasContentChecksum = (flg and 0x04) != 0
        val independent = (flg and 0x20) != 0
        val out = ByteArrayOutputStream()
        var dict: ByteArray? = null
        while (true) {
            if (p + 4 > n) return null
            val raw = u32le(data, p)
            p += 4
            if (raw == 0) break
            val uncompressed = (raw and 0x80000000.toInt()) != 0
            val size = raw and 0x7FFFFFFF
            if (size <= 0 || size > n - p) return null
            val remaining = maxOut - out.size()
            if (remaining <= 0) return null
            val block = if (uncompressed) {
                if (size > blockMax || size > remaining) return null
                data.copyOfRange(p, p + size)
            } else {
                try {
                    lz4BlockDecode(data.copyOfRange(p, p + size), minOf(blockMax, remaining), if (independent) null else dict)
                } catch (_: PayloadException) {
                    return null
                }
            }
            if (block.size > remaining) return null
            out.write(block)
            p += size
            if (hasBlockChecksum) {
                if (p + 4 > n) return null
                p += 4
            }
            if (!independent) {
                val prev = dict
                val combined = if (prev == null) block else prev + block
                dict = if (combined.size > 65536) combined.copyOfRange(combined.size - 65536, combined.size) else combined
            }
        }
        if (hasContentChecksum) {
            if (p + 4 > n) return null
            p += 4
        }
        val result = out.toByteArray()
        if (contentSize != null && result.size.toLong() != contentSize) return null
        return result to p
    }

    private fun lz4LegacyDecode(data: ByteArray, start: Int, maxOut: Int): Pair<ByteArray, Int>? {
        val n = data.size
        if (start < 0 || start + 4 > n || u32le(data, start) != 0x184C2102) return null
        var p = start + 4
        val out = ByteArrayOutputStream()
        while (p < n) {
            if (p + 4 > n) return null
            val raw = u32le(data, p)
            p += 4
            if (raw == 0) break
            val uncompressed = (raw and 0x80000000.toInt()) != 0
            val size = raw and 0x7FFFFFFF
            if (size <= 0 || size > n - p) return null
            val remaining = maxOut - out.size()
            if (remaining <= 0) return null
            val block = if (uncompressed) {
                if (size > 8 * 1024 * 1024 || size > remaining) return null
                data.copyOfRange(p, p + size)
            } else {
                try {
                    lz4BlockDecode(data.copyOfRange(p, p + size), minOf(8 * 1024 * 1024, remaining), null)
                } catch (_: PayloadException) {
                    return null
                }
            }
            if (block.size > remaining) return null
            out.write(block)
            p += size
        }
        return out.toByteArray() to p
    }

    private fun isLz4SkippableMagic(magic: Int): Boolean =
        (magic and 0xFFFFFFF0.toInt()) == 0x184D2A50

    fun isLz4Stream(data: ByteArray): Boolean {
        if (data.size < 4) return false
        val magic = u32le(data, 0)
        return magic == 0x184D2204 || magic == 0x184C2102 || isLz4SkippableMagic(magic)
    }

    fun lz4Decode(data: ByteArray, maxOut: Int = MAX_ABL_BYTES): ByteArray? {
        if (data.isEmpty() || maxOut <= 0) return null
        val firstMagic = if (data.size >= 4) u32le(data, 0) else 0
        if (firstMagic == 0x184D2204 || firstMagic == 0x184C2102 || isLz4SkippableMagic(firstMagic)) {
            val out = ByteArrayOutputStream()
            var p = 0
            while (p < data.size) {
                if (p + 4 > data.size) return null
                val magic = u32le(data, p)
                val remaining = maxOut - out.size()
                if (remaining <= 0) return null
                when {
                    magic == 0x184D2204 -> {
                        val res = lz4FrameDecode(data, p, remaining) ?: return null
                        if (res.first.isNotEmpty()) out.write(res.first)
                        p = res.second
                    }
                    magic == 0x184C2102 -> {
                        val res = lz4LegacyDecode(data, p, remaining) ?: return null
                        if (res.first.isNotEmpty()) out.write(res.first)
                        p = res.second
                    }
                    isLz4SkippableMagic(magic) -> {
                        if (p + 8 > data.size) return null
                        val skip = u32le(data, p + 4).toLong() and 0xFFFFFFFFL
                        if (skip > data.size - p - 8) return null
                        p += 8 + skip.toInt()
                    }
                    else -> return null
                }
            }
            val result = out.toByteArray()
            return if (result.isNotEmpty()) result else null
        }
        return try {
            lz4BlockDecode(data, maxOut, null)
        } catch (_: PayloadException) {
            null
        }
    }

    private fun u16le(b: ByteArray, o: Int): Int = (b[o].toInt() and 0xff) or ((b[o + 1].toInt() and 0xff) shl 8)
    private fun u32le(b: ByteArray, o: Int): Int = (b[o].toInt() and 0xff) or ((b[o + 1].toInt() and 0xff) shl 8) or
        ((b[o + 2].toInt() and 0xff) shl 16) or ((b[o + 3].toInt() and 0xff) shl 24)
    private fun u64le(b: ByteArray, o: Int): Long {
        var v = 0L
        for (i in 7 downTo 0) v = (v shl 8) or (b[o + i].toLong() and 0xff)
        return v
    }
    private fun putU16le(b: ByteArray, o: Int, v: Int) {
        b[o] = (v and 0xff).toByte()
        b[o + 1] = ((v ushr 8) and 0xff).toByte()
    }
    private fun putU32le(b: ByteArray, o: Int, v: Int) {
        b[o] = (v and 0xff).toByte()
        b[o + 1] = ((v ushr 8) and 0xff).toByte()
        b[o + 2] = ((v ushr 16) and 0xff).toByte()
        b[o + 3] = ((v ushr 24) and 0xff).toByte()
    }
    private fun putU64le(b: ByteArray, o: Int, v: Long) {
        for (i in 0..7) b[o + i] = ((v ushr (8 * i)) and 0xff).toByte()
    }
}
