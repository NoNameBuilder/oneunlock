package dev.oneunlock.app.core

import org.tukaani.xz.LZMA2Options
import org.tukaani.xz.LZMAInputStream
import org.tukaani.xz.LZMAOutputStream
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID

private fun hexBytes(text: String): ByteArray {
    val clean = text.trim()
    if (clean.length % 2 != 0 || !Regex("^[0-9a-fA-F]*$").matches(clean)) throw PayloadException("Invalid hex bytes.")
    return ByteArray(clean.length / 2) { clean.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
}

data class PatchProfile(
    val id: String,
    val model: String,
    val sourceBuild: String,
    val inputAblSha256: String,
    val inputAblSize: Int,
    val outerFvOffset: Int,
    val outerFvLength: Int,
    val innerFvSha256: String,
    val innerFvSize: Int,
    val peSha256: String,
    val peSize: Int,
    val peOffsetInInnerFv: Int,
    val patchOffsetInPe: Int,
    val originalHex: String,
    val patchHex: String,
    val patchedPeSha256: String,
    val patchedInnerFvSha256: String,
    val freshGuid: String,
    val outputName: String,
    val outputSize: Int,
    val outputSha256: String,
    val alignBytes: Int = 4096,
    val partitionSizeBytes: Long = 2L * 1024 * 1024
) {
    fun validate() {
        fun requireHash(name: String, value: String) {
            if (!Regex("^[0-9a-fA-F]{64}$").matches(value)) throw PayloadException("Patch profile ${this.id}: $name is not a SHA-256 hash.")
        }
        if (id.isBlank() || model.isBlank() || sourceBuild.isBlank() || outputName.isBlank()) {
            throw PayloadException("Patch profile ${this.id}: required fields are blank.")
        }
        requireHash("inputAblSha256", inputAblSha256)
        requireHash("innerFvSha256", innerFvSha256)
        requireHash("peSha256", peSha256)
        requireHash("patchedPeSha256", patchedPeSha256)
        requireHash("patchedInnerFvSha256", patchedInnerFvSha256)
        requireHash("outputSha256", outputSha256)
        if (inputAblSize <= 0 || outerFvOffset < 0 || outerFvLength <= 0 || outerFvOffset.toLong() + outerFvLength > inputAblSize.toLong()) {
            throw PayloadException("Patch profile ${this.id}: invalid ABL/FV size.")
        }
        if (innerFvSize <= 0 || peSize <= 0 || peOffsetInInnerFv < 0 || peOffsetInInnerFv.toLong() + peSize > innerFvSize.toLong()) {
            throw PayloadException("Patch profile ${this.id}: invalid inner FV/PE size.")
        }
        if (patchOffsetInPe < 0 || patchOffsetInPe % 4 != 0) {
            throw PayloadException("Patch profile ${this.id}: patch offset is not 4-byte aligned.")
        }
        val original = try {
            hexBytes(originalHex)
        } catch (e: Exception) {
            throw PayloadException("Patch profile ${this.id}: invalid original bytes.")
        }
        val patch = try {
            hexBytes(patchHex)
        } catch (e: Exception) {
            throw PayloadException("Patch profile ${this.id}: invalid patch bytes.")
        }
        if (original.isEmpty() || original.size != patch.size || original.size % 4 != 0) {
            throw PayloadException("Patch profile ${this.id}: patch must be a non-empty whole number of instructions.")
        }
        if (original.contentEquals(patch)) throw PayloadException("Patch profile ${this.id}: patch does not change any bytes.")
        if (patchOffsetInPe.toLong() + original.size > peSize.toLong()) throw PayloadException("Patch profile ${this.id}: patch lies outside the PE image.")
        if (alignBytes != 512 && alignBytes != 4096) throw PayloadException("Patch profile ${this.id}: unsupported alignment $alignBytes.")
        if (outputSize <= 0 || outputSize % alignBytes != 0 || outputSize > partitionSizeBytes) {
            throw PayloadException("Patch profile ${this.id}: invalid output size.")
        }
        if (!Regex("^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$").matches(freshGuid)) {
            throw PayloadException("Patch profile ${this.id}: invalid fresh GUID.")
        }
        try {
            UUID.fromString(freshGuid)
        } catch (e: Exception) {
            throw PayloadException("Patch profile ${this.id}: invalid fresh GUID.")
        }
    }

    fun toDonorProfile(): DonorProfile = DonorProfile(
        id = id,
        model = model,
        donorBuild = sourceBuild,
        ablSha256 = inputAblSha256,
        ablSize = inputAblSize,
        volOffset = outerFvOffset,
        volLength = null,
        volSha256 = null,
        outputName = outputName,
        outputSize = outputSize,
        outputSha256 = outputSha256,
        freshGuid = freshGuid,
        verified = true,
        alignBytes = alignBytes,
        maxPartitionBytes = partitionSizeBytes.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
        partitionSizeBytes = partitionSizeBytes
    )

    companion object {
        fun fromJson(o: org.json.JSONObject): PatchProfile = PatchProfile(
            id = o.getString("id"),
            model = o.getString("model"),
            sourceBuild = o.getString("sourceBuild"),
            inputAblSha256 = o.getString("inputAblSha256"),
            inputAblSize = o.getInt("inputAblSize"),
            outerFvOffset = o.optInt("outerFvOffset", 0x1000),
            outerFvLength = o.getInt("outerFvLength"),
            innerFvSha256 = o.getString("innerFvSha256"),
            innerFvSize = o.getInt("innerFvSize"),
            peSha256 = o.getString("peSha256"),
            peSize = o.getInt("peSize"),
            peOffsetInInnerFv = o.getInt("peOffsetInInnerFv"),
            patchOffsetInPe = o.getInt("patchOffsetInPe"),
            originalHex = o.getString("originalHex"),
            patchHex = o.getString("patchHex"),
            patchedPeSha256 = o.getString("patchedPeSha256"),
            patchedInnerFvSha256 = o.getString("patchedInnerFvSha256"),
            freshGuid = o.getString("freshGuid"),
            outputName = o.getString("outputName"),
            outputSize = o.getInt("outputSize"),
            outputSha256 = o.getString("outputSha256"),
            alignBytes = o.optInt("alignBytes", 4096),
            partitionSizeBytes = o.optLong("partitionSizeBytes", 2L * 1024 * 1024)
        )
    }
}

sealed class PatchOutcome {
    data class NoMatch(val ablSha256: String, val ablSize: Int) : PatchOutcome()
    data class Built(val result: BuildResult, val profile: PatchProfile) : PatchOutcome()
}

object LoaderPatcher {
    private const val ORIGINAL_OUTER_GUID = "9e21fd93-9c72-4c15-8c4b-e77f1db2d792"
    private const val LZMA_SECTION_GUID = "ee4e5898-3914-4259-9d6e-dc7bd79403cf"
    private const val LINUXLOADER_GUID = "f536d559-459f-48fa-8bbc-43b554ecae8d"
    private const val FV_NAME_GUID = "046fae99-cf2e-49ed-a6a8-a1488b7e80d3"
    private const val FV_SIG = "_FVH"
    private const val FV_HEADER_LEN = 0x48
    private const val BLOCK = 512
    private const val MAX_OUTPUT_BYTES = 2 * 1024 * 1024

    private data class OuterParts(
        val fv: ByteArray,
        val hlen: Int,
        val ffsPos: Int,
        val secPos: Int,
        val compressed: ByteArray
    )

    fun tryBuild(file: File, profiles: List<PatchProfile>): PatchOutcome {
        val abl = PayloadBuilder.ablFromFile(file)
        val sha = PayloadBuilder.sha256Hex(abl)
        val profile = profiles.firstOrNull {
            it.inputAblSize == abl.size && it.inputAblSha256.equals(sha, ignoreCase = true)
        } ?: return PatchOutcome.NoMatch(sha, abl.size)
        return PatchOutcome.Built(buildAbl(abl, profile), profile)
    }

    fun buildFile(file: File, profile: PatchProfile): BuildResult {
        profile.validate()
        val abl = try {
            PayloadBuilder.ablFromFile(file)
        } catch (e: PayloadException) {
            throw e
        } catch (e: Exception) {
            throw PayloadException("Stopped while reading ${file.name}: ${e.message ?: e.javaClass.simpleName}")
        }
        return buildAbl(abl, profile)
    }

    fun buildAbl(abl: ByteArray, profile: PatchProfile): BuildResult {
        profile.validate()
        if (abl.size != profile.inputAblSize || !PayloadBuilder.sha256Hex(abl).equals(profile.inputAblSha256, ignoreCase = true)) {
            throw PayloadException(
                "Wrong abl.elf for ${profile.sourceBuild}.\nExpected ${profile.inputAblSize} bytes, sha256 ${profile.inputAblSha256}.\n" +
                    "Got ${abl.size} bytes, sha256 ${PayloadBuilder.sha256Hex(abl)}."
            )
        }
        verifyElfLoadSegment(abl, profile)
        val originalFv = abl.copyOfRange(profile.outerFvOffset, profile.outerFvOffset + profile.outerFvLength)
        val outer = parseOuterFv(originalFv, ORIGINAL_OUTER_GUID)
        if (outer.fv.size != profile.outerFvLength) throw PayloadException("The outer FV length does not match the patch profile.")

        val inner = decompressInner(outer.compressed, profile.innerFvSize)
        if (!PayloadBuilder.sha256Hex(inner).equals(profile.innerFvSha256, ignoreCase = true)) {
            throw PayloadException(
                "The inner FV does not match the patch profile.\nExpected ${profile.innerFvSha256}\nGot ${PayloadBuilder.sha256Hex(inner)}"
            )
        }
        val originalPe = verifyInnerFv(inner, profile, profile.peSha256)
        if (originalPe.size != profile.peSize) throw PayloadException("The LinuxLoader PE size does not match the patch profile.")

        val originalBytes = hexBytes(profile.originalHex)
        val patchBytes = hexBytes(profile.patchHex)
        if (!originalPe.copyOfRange(profile.patchOffsetInPe, profile.patchOffsetInPe + originalBytes.size).contentEquals(originalBytes)) {
            throw PayloadException("The bytes at the patch offset are not the expected original instruction.")
        }
        verifyPeForPatch(originalPe, profile)

        val patchedPe = originalPe.copyOf()
        System.arraycopy(patchBytes, 0, patchedPe, profile.patchOffsetInPe, patchBytes.size)
        if (!PayloadBuilder.sha256Hex(patchedPe).equals(profile.patchedPeSha256, ignoreCase = true)) {
            throw PayloadException(
                "The patched LinuxLoader PE does not match the patch profile.\nExpected ${profile.patchedPeSha256}\nGot ${PayloadBuilder.sha256Hex(patchedPe)}"
            )
        }

        val patchedInner = inner.copyOf()
        System.arraycopy(patchedPe, 0, patchedInner, profile.peOffsetInInnerFv, patchedPe.size)
        if (!PayloadBuilder.sha256Hex(patchedInner).equals(profile.patchedInnerFvSha256, ignoreCase = true)) {
            throw PayloadException(
                "The patched inner FV does not match the patch profile.\nExpected ${profile.patchedInnerFvSha256}\nGot ${PayloadBuilder.sha256Hex(patchedInner)}"
            )
        }
        val verifiedPatchedPe = verifyInnerFv(patchedInner, profile, profile.patchedPeSha256)
        if (!verifiedPatchedPe.contentEquals(patchedPe)) throw PayloadException("The patched PE changed while re-reading the inner FV.")

        val compressed = compressInner(patchedInner)
        val newSecSize = 24 + compressed.size
        val newFfsSize = 24 + newSecSize
        if (newSecSize > 0xFFFFFF || newFfsSize > 0xFFFFFF) {
            throw PayloadException("The patched compressed payload is too large for the FV section size field.")
        }
        val newLen = alignUp(outer.ffsPos + newFfsSize, profile.alignBytes)
        if (newLen < outer.ffsPos + newFfsSize || newLen > profile.partitionSizeBytes || newLen > profile.outerFvLength || newLen > MAX_OUTPUT_BYTES) {
            throw PayloadException("The patched FV would be $newLen bytes; it does not fit the toolsfv limits.")
        }

        val out = ByteArray(newLen) { 0xFF.toByte() }
        System.arraycopy(outer.fv, 0, out, 0, outer.secPos + 24)
        System.arraycopy(compressed, 0, out, outer.secPos + 24, compressed.size)
        put24le(out, outer.secPos, newSecSize)
        out[outer.secPos + 3] = 0x02
        val guidBytes = uuidBytesLe(profile.freshGuid)
        System.arraycopy(guidBytes, 0, out, outer.ffsPos, 16)
        put24le(out, outer.ffsPos + 20, newFfsSize)
        out[outer.ffsPos + 16] = ffsHeaderChecksum(out, outer.ffsPos).toByte()
        if (ffsHeaderSum(out, outer.ffsPos) != 0) throw PayloadException("The new FFS header checksum did not verify.")
        putU64le(out, 0x20, newLen.toLong())
        putU32le(out, 0x38, newLen / BLOCK)
        putU16le(out, 0x32, 0)
        putU16le(out, 0x32, (-words(out, 0, outer.hlen)) and 0xFFFF)
        if (words(out, 0, outer.hlen) != 0) throw PayloadException("The new FV header checksum did not verify.")
        for (i in outer.ffsPos + newFfsSize until newLen) {
            if ((out[i].toInt() and 0xFF) != 0xFF) throw PayloadException("The new FV padding is not erased.")
        }

        val outSha = PayloadBuilder.sha256Hex(out)
        if (out.size != profile.outputSize) {
            throw PayloadException(
                "The patched output is not the expected file.\nExpected ${profile.outputSize} bytes, sha256 ${profile.outputSha256}.\nGot ${out.size} bytes, sha256 $outSha. Nothing was written."
            )
        }
        if (!outSha.equals(profile.outputSha256, ignoreCase = true)) {
            throw PayloadException(
                "The patched output is not the verified file.\nExpected ${profile.outputSize} bytes, sha256 ${profile.outputSha256}.\nGot ${out.size} bytes, sha256 $outSha. Nothing was written."
            )
        }

        val reparsed = parseOuterFv(out, profile.freshGuid)
        val outInner = decompressInner(reparsed.compressed, profile.innerFvSize)
        if (!outInner.contentEquals(patchedInner)) throw PayloadException("The output FV did not decompress back to the patched inner FV.")
        if (!PayloadBuilder.sha256Hex(outInner).equals(profile.patchedInnerFvSha256, ignoreCase = true)) {
            throw PayloadException("The output inner FV hash does not match the patch profile.")
        }
        val outPe = verifyInnerFv(outInner, profile, profile.patchedPeSha256)
        if (!outPe.copyOfRange(profile.patchOffsetInPe, profile.patchOffsetInPe + patchBytes.size).contentEquals(patchBytes)) {
            throw PayloadException("The patched instruction did not survive the output round-trip.")
        }

        return BuildResult(
            outputName = profile.outputName,
            output = out,
            sha256 = outSha,
            size = out.size,
            diffOffsets = emptyList(),
            packedIntact = true,
            verifiedExact = true,
            sourceVolumeLength = originalFv.size,
            outputVolumeLength = out.size,
            warnings = listOf("Patched LinuxLoader verified against pinned profile ${profile.id}.")
        )
    }

    private fun verifyElfLoadSegment(abl: ByteArray, profile: PatchProfile) {
        if (abl.size < 52 || abl[0] != 0x7f.toByte() || abl[1] != 'E'.code.toByte() || abl[2] != 'L'.code.toByte() || abl[3] != 'F'.code.toByte()) {
            throw PayloadException("The input is not an ELF abl image.")
        }
        val cls = abl[4].toInt() and 0xFF
        val phoff: Long
        val phentsize: Int
        val phnum: Int
        if (cls == 1) {
            if (abl.size < 52) throw PayloadException("The ELF header is truncated.")
            phoff = u32le(abl, 28).toLong() and 0xFFFFFFFFL
            phentsize = u16le(abl, 42)
            phnum = u16le(abl, 44)
        } else if (cls == 2) {
            if (abl.size < 64) throw PayloadException("The ELF header is truncated.")
            phoff = u64le(abl, 32)
            phentsize = u16le(abl, 54)
            phnum = u16le(abl, 56)
        } else {
            throw PayloadException("Unsupported ELF class $cls.")
        }
        if (phentsize < 32 || phnum <= 0 || phnum > 64) throw PayloadException("The ELF program header table is invalid.")
        var found = 0
        for (i in 0 until phnum) {
            val pos = phoff + i.toLong() * phentsize
            if (pos < 0 || pos + phentsize > abl.size) throw PayloadException("The ELF program header table is truncated.")
            val p = pos.toInt()
            val pType = u32le(abl, p)
            if (pType != 1) continue
            val pOffset: Long
            val pFilesz: Long
            if (cls == 1) {
                pOffset = u32le(abl, p + 4).toLong() and 0xFFFFFFFFL
                pFilesz = u32le(abl, p + 16).toLong() and 0xFFFFFFFFL
            } else {
                pOffset = u64le(abl, p + 8)
                pFilesz = u64le(abl, p + 32)
            }
            if (pOffset == profile.outerFvOffset.toLong() && pFilesz == profile.outerFvLength.toLong()) found++
        }
        if (found != 1) throw PayloadException("The ABL ELF does not have exactly one load segment for the expected outer FV.")
    }

    private fun parseOuterFv(fv: ByteArray, expectedFfsGuid: String): OuterParts {
        if (fv.size < FV_HEADER_LEN || String(fv, 0x28, 4, Charsets.US_ASCII) != FV_SIG) {
            throw PayloadException("The outer FV signature is missing.")
        }
        val hlen = u16le(fv, 0x30)
        if (hlen != FV_HEADER_LEN) throw PayloadException("The outer FV header length is not 0x48.")
        val length = u64le(fv, 0x20)
        if (length != fv.size.toLong()) throw PayloadException("The outer FV length field does not match its size.")
        val blocks = u32le(fv, 0x38)
        val blockSize = u32le(fv, 0x3c)
        if (blockSize != BLOCK || blocks.toLong() * BLOCK != length) throw PayloadException("The outer FV block map is invalid.")
        if (words(fv, 0, hlen) != 0) throw PayloadException("The outer FV header checksum is invalid.")
        val ffsPos = alignUp(hlen, 8)
        if (ffsPos + 24 > fv.size) throw PayloadException("The outer FV FFS header is truncated.")
        if (!fv.copyOfRange(ffsPos, ffsPos + 16).contentEquals(uuidBytesLe(expectedFfsGuid))) {
            throw PayloadException("The outer FFS GUID is not the expected one.")
        }
        if ((fv[ffsPos + 17].toInt() and 0xFF) != 0xAA) throw PayloadException("The outer FFS data checksum marker is not 0xAA.")
        if (fv[ffsPos + 18].toInt() != 0x0B) throw PayloadException("The outer FFS is not a firmware volume image.")
        if (ffsHeaderSum(fv, ffsPos) != 0) throw PayloadException("The outer FFS header checksum is invalid.")
        val ffsSize = u24le(fv, ffsPos + 20)
        val ffsEnd = ffsPos + ffsSize
        if (ffsSize < 48 || ffsEnd > fv.size) throw PayloadException("The outer FFS size is invalid.")
        val secPos = ffsPos + 24
        val secSize = u24le(fv, secPos)
        if (secSize < 24 || secPos + secSize != ffsEnd) throw PayloadException("The outer guided section size is invalid.")
        if (fv[secPos + 3].toInt() != 0x02) throw PayloadException("The outer FFS does not hold a GUID-defined section.")
        if (!fv.copyOfRange(secPos + 4, secPos + 20).contentEquals(uuidBytesLe(LZMA_SECTION_GUID))) {
            throw PayloadException("The outer guided section is not the LZMA GUID.")
        }
        if (u16le(fv, secPos + 20) != 24 || u16le(fv, secPos + 22) != 1) {
            throw PayloadException("The outer guided section header is not the expected shape.")
        }
        val compressed = fv.copyOfRange(secPos + 24, secPos + secSize)
        if (compressed.isEmpty()) throw PayloadException("The outer guided section has no compressed payload.")
        for (i in ffsEnd until fv.size) {
            if ((fv[i].toInt() and 0xFF) != 0xFF) throw PayloadException("The outer FV tail is not erased to 0xFF.")
        }
        return OuterParts(fv, hlen, ffsPos, secPos, compressed)
    }

    private fun decompressInner(compressed: ByteArray, expectedSize: Int): ByteArray {
        try {
            LZMAInputStream(ByteArrayInputStream(compressed)).use { ins ->
                val out = ByteArrayOutputStream(expectedSize)
                val buf = ByteArray(64 * 1024)
                var total = 0
                while (true) {
                    val r = ins.read(buf)
                    if (r < 0) break
                    total += r
                    if (total > expectedSize) throw PayloadException("The inner FV decompresses past its expected size.")
                    out.write(buf, 0, r)
                }
                val result = out.toByteArray()
                if (result.size != expectedSize) {
                    throw PayloadException("The inner FV decompressed to ${result.size} bytes; expected $expectedSize.")
                }
                return result
            }
        } catch (e: PayloadException) {
            throw e
        } catch (e: Exception) {
            throw PayloadException("The inner FV LZMA stream could not be decoded: ${e.message ?: e.javaClass.simpleName}")
        }
    }

    private fun verifyInnerFv(inner: ByteArray, profile: PatchProfile, expectedPeSha: String): ByteArray {
        if (inner.size != profile.innerFvSize) throw PayloadException("The inner FV size does not match the patch profile.")
        if (inner.size < 16 || (inner[0].toInt() and 0xFF) != 0x04 || inner[1].toInt() != 0 || inner[2].toInt() != 0 || (inner[3].toInt() and 0xFF) != 0x19) {
            throw PayloadException("The inner FV does not start with the Samsung raw section header.")
        }
        val fvBase = 8
        val fvTopSize = u24le(inner, 4)
        if (fvTopSize != inner.size - 4 || inner[7].toInt() != 0x17) {
            throw PayloadException("The inner FV is not wrapped in the expected FV image section.")
        }
        if (String(inner, fvBase + 0x28, 4, Charsets.US_ASCII) != FV_SIG) throw PayloadException("The inner FV signature is missing.")
        val hlen = u16le(inner, fvBase + 0x30)
        if (hlen != FV_HEADER_LEN) throw PayloadException("The inner FV header length is not 0x48.")
        val fvLength = u64le(inner, fvBase + 0x20)
        if (fvLength != (inner.size - fvBase).toLong()) throw PayloadException("The inner FV length field does not match its size.")
        if (words(inner, fvBase, fvBase + hlen) != 0) throw PayloadException("The inner FV header checksum is invalid.")
        val blocks = u32le(inner, fvBase + 0x38)
        val blockSize = u32le(inner, fvBase + 0x3c)
        if (blockSize == 0 || blocks.toLong() * blockSize != fvLength) throw PayloadException("The inner FV block map is invalid.")
        val extOffset = u16le(inner, fvBase + 0x34)
        if (extOffset == 0) throw PayloadException("The inner FV has no extension header.")
        val extPos = fvBase + extOffset
        if (extPos + 20 > inner.size) throw PayloadException("The inner FV extension header is truncated.")
        if (!inner.copyOfRange(extPos, extPos + 16).contentEquals(uuidBytesLe(FV_NAME_GUID))) {
            throw PayloadException("The inner FV extension header GUID is not the expected one.")
        }
        val extSize = u32le(inner, extPos + 16)
        if (extSize != 20) throw PayloadException("The inner FV extension header size is not 20.")

        val fvEnd = fvBase + fvLength.toInt()
        var cursor = alignUp(fvBase + hlen, 8)
        var linuxLoaderPe: ByteArray? = null
        var sawPadWithExt = false
        var sawFreeSpace = false
        while (cursor + 24 <= fvEnd) {
            if ((0 until 24).all { (inner[cursor + it].toInt() and 0xFF) == 0xFF }) {
                for (i in cursor until fvEnd) {
                    if ((inner[i].toInt() and 0xFF) != 0xFF) throw PayloadException("The inner FV free space is not erased to 0xFF.")
                }
                sawFreeSpace = true
                break
            }
            val guid = inner.copyOfRange(cursor, cursor + 16)
            val fileChecksum = inner[cursor + 17].toInt() and 0xFF
            val fileType = inner[cursor + 18].toInt() and 0xFF
            val attrs = inner[cursor + 19].toInt() and 0xFF
            var size = u24le(inner, cursor + 20)
            var headerSize = 24
            if (size == 0xFFFFFF) {
                if ((attrs and 0x01) == 0 || cursor + 32 > fvEnd) throw PayloadException("The inner FV large-file header is invalid.")
                val large = u64le(inner, cursor + 24)
                if (large <= 0 || large > Int.MAX_VALUE) throw PayloadException("The inner FV large-file size is invalid.")
                size = large.toInt()
                headerSize = 32
            }
            if (size < headerSize || cursor + size > fvEnd) throw PayloadException("The inner FV FFS file size is invalid.")
            if (ffsHeaderSum(inner, cursor, headerSize) != 0) throw PayloadException("An inner FV FFS header checksum is invalid.")
            if ((attrs and 0x40) != 0) {
                if ((sumBytes(inner, cursor, cursor + size) and 0xFF) != 0) throw PayloadException("An inner FV FFS data checksum is invalid.")
            } else if (fileChecksum != 0xAA) {
                throw PayloadException("An inner FV FFS file checksum marker is not 0xAA.")
            }
            if (fileType == 0xF0) {
                if (!(extPos >= cursor + headerSize && extPos + extSize <= cursor + size)) {
                    throw PayloadException("The inner FV extension header is not inside the padding file.")
                }
                sawPadWithExt = true
            } else {
                var sp = cursor + headerSize
                var uiName: String? = null
                var peOffset = -1
                var peSize = 0
                while (sp + 4 <= cursor + size) {
                    var secSize = u24le(inner, sp)
                    var secHeader = 4
                    if (secSize == 0xFFFFFF) {
                        if (sp + 8 > cursor + size) throw PayloadException("An inner FV extended section header is truncated.")
                        val large = u32le(inner, sp + 4).toLong() and 0xFFFFFFFFL
                        if (large <= 0 || large > Int.MAX_VALUE) throw PayloadException("An inner FV extended section size is invalid.")
                        secSize = large.toInt()
                        secHeader = 8
                    }
                    if (secSize < secHeader || sp + secSize > cursor + size) throw PayloadException("An inner FV section size is invalid.")
                    val secType = inner[sp + 3].toInt() and 0xFF
                    if (secType == 0x15) {
                        val raw = inner.copyOfRange(sp + secHeader, sp + secSize)
                        if (raw.size % 2 != 0) throw PayloadException("An inner FV UI section has an odd byte length.")
                        uiName = String(raw, Charsets.UTF_16LE).trimEnd('\u0000')
                    } else if (secType == 0x10) {
                        if (peOffset >= 0) throw PayloadException("An inner FV file has more than one PE32 section.")
                        peOffset = sp + secHeader
                        peSize = secSize - secHeader
                    }
                    val next = alignUp(sp + secSize, 4)
                    if (next <= sp) throw PayloadException("An inner FV section cursor did not advance.")
                    sp = next
                }
                if (sp != cursor + size) throw PayloadException("An inner FV file section layout does not end at the file boundary.")
                if (guid.contentEquals(uuidBytesLe(LINUXLOADER_GUID))) {
                    if (linuxLoaderPe != null) throw PayloadException("The inner FV has more than one LinuxLoader file.")
                    if (uiName != "LinuxLoader") throw PayloadException("The LinuxLoader file has an unexpected UI name.")
                    if (peOffset != profile.peOffsetInInnerFv || peSize != profile.peSize) {
                        throw PayloadException("The LinuxLoader PE offset or size does not match the patch profile.")
                    }
                    linuxLoaderPe = inner.copyOfRange(peOffset, peOffset + peSize)
                }
            }
            cursor = alignUp(cursor + size, 8)
        }
        if (!sawFreeSpace) throw PayloadException("The inner FV has no erased free space after its files.")
        if (!sawPadWithExt) throw PayloadException("The inner FV extension header padding file was not found.")
        val pe = linuxLoaderPe ?: throw PayloadException("The inner FV has no LinuxLoader file.")
        if (!PayloadBuilder.sha256Hex(pe).equals(expectedPeSha, ignoreCase = true)) {
            throw PayloadException(
                "The LinuxLoader PE does not match the patch profile.\nExpected $expectedPeSha\nGot ${PayloadBuilder.sha256Hex(pe)}"
            )
        }
        return pe
    }

    private fun verifyPeForPatch(pe: ByteArray, profile: PatchProfile) {
        if (pe.size < 0x40 || pe[0] != 'M'.code.toByte() || pe[1] != 'Z'.code.toByte()) throw PayloadException("The LinuxLoader payload is not a PE image.")
        val peOff = u32le(pe, 0x3c)
        if (peOff < 0 || peOff.toLong() + 24 > pe.size.toLong()) throw PayloadException("The PE header offset is invalid.")
        if (String(pe, peOff, 4, Charsets.US_ASCII) != "PE\u0000\u0000") throw PayloadException("The PE signature is missing.")
        val machine = u16le(pe, peOff + 4)
        if (machine != 0xAA64) throw PayloadException("The LinuxLoader PE is not AArch64.")
        val optSize = u16le(pe, peOff + 20)
        val opt = peOff + 24
        if (optSize < 112 || opt.toLong() + optSize > pe.size.toLong()) throw PayloadException("The PE optional header is invalid.")
        if (u16le(pe, opt) != 0x20B) throw PayloadException("The LinuxLoader PE is not PE32+.")
        val peChecksum = u32le(pe, opt + 64)
        if (peChecksum != 0) throw PayloadException("The LinuxLoader PE has a nonzero checksum; this patch profile does not recompute it.")
        val sectionCount = u16le(pe, peOff + 6)
        val sectionTable = opt + optSize
        if (sectionCount <= 0 || sectionTable.toLong() + sectionCount.toLong() * 40 > pe.size.toLong()) throw PayloadException("The PE section table is invalid.")
        var textFound = false
        var patchInsideText = false
        for (i in 0 until sectionCount) {
            val s = sectionTable + i * 40
            val name = String(pe, s, 8, Charsets.US_ASCII).trimEnd('\u0000')
            val rawSize = u32le(pe, s + 16).toLong() and 0xFFFFFFFFL
            val rawOffset = u32le(pe, s + 20).toLong() and 0xFFFFFFFFL
            if (rawOffset + rawSize > pe.size) throw PayloadException("A PE section lies outside the image.")
            if (name == ".text") {
                if (textFound) throw PayloadException("The PE has more than one .text section.")
                textFound = true
                val off = profile.patchOffsetInPe.toLong()
                if (off >= rawOffset && off + profile.originalHex.length / 2 <= rawOffset + rawSize) patchInsideText = true
            }
        }
        if (!textFound) throw PayloadException("The PE has no .text section.")
        if (!patchInsideText) throw PayloadException("The patch offset is outside the PE .text section.")
    }

    private fun compressInner(inner: ByteArray): ByteArray {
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
            LZMAOutputStream(out, opts, inner.size.toLong()).use { lz ->
                lz.write(inner)
            }
        } catch (e: Exception) {
            throw PayloadException("Could not compress the patched inner FV: ${e.message ?: e.javaClass.simpleName}")
        }
        val compressed = out.toByteArray()
        if (compressed.size < 13) throw PayloadException("The compressed inner FV is truncated.")
        if ((compressed[0].toInt() and 0xFF) != 0x5D) throw PayloadException("The compressed inner FV is not LZMA1 with the expected properties.")
        val dict = u32le(compressed, 1)
        if (dict != (1 shl 24)) throw PayloadException("The compressed inner FV dictionary size is not 16 MiB.")
        val declared = u64le(compressed, 5)
        if (declared != inner.size.toLong()) throw PayloadException("The compressed inner FV does not declare its uncompressed size.")
        val roundTrip = decompressInner(compressed, inner.size)
        if (!roundTrip.contentEquals(inner)) throw PayloadException("The compressed inner FV did not round-trip byte-for-byte.")
        return compressed
    }

    private fun ffsHeaderChecksum(b: ByteArray, at: Int): Int {
        var sum = 0
        for (i in 0 until 24) {
            if (i == 16 || i == 17 || i == 23) continue
            sum = (sum + (b[at + i].toInt() and 0xFF)) and 0xFF
        }
        return (-sum) and 0xFF
    }

    private fun ffsHeaderSum(b: ByteArray, at: Int, headerSize: Int = 24): Int {
        var sum = 0
        for (i in 0 until headerSize) {
            if (i == 17 || i == 23) continue
            sum = (sum + (b[at + i].toInt() and 0xFF)) and 0xFF
        }
        return sum and 0xFF
    }

    private fun sumBytes(b: ByteArray, from: Int, to: Int): Int {
        var sum = 0
        for (i in from until to) sum = (sum + (b[i].toInt() and 0xFF)) and 0xFF
        return sum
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

    private fun alignUp(v: Int, align: Int): Int = ((v + align - 1) / align) * align

    private fun u16le(b: ByteArray, o: Int): Int = (b[o].toInt() and 0xFF) or ((b[o + 1].toInt() and 0xFF) shl 8)
    private fun u24le(b: ByteArray, o: Int): Int = (b[o].toInt() and 0xFF) or ((b[o + 1].toInt() and 0xFF) shl 8) or ((b[o + 2].toInt() and 0xFF) shl 16)
    private fun u32le(b: ByteArray, o: Int): Int = (b[o].toInt() and 0xFF) or ((b[o + 1].toInt() and 0xFF) shl 8) or
        ((b[o + 2].toInt() and 0xFF) shl 16) or ((b[o + 3].toInt() and 0xFF) shl 24)
    private fun u64le(b: ByteArray, o: Int): Long {
        var v = 0L
        for (i in 7 downTo 0) v = (v shl 8) or (b[o + i].toLong() and 0xFF)
        return v
    }
    private fun putU16le(b: ByteArray, o: Int, v: Int) {
        b[o] = (v and 0xFF).toByte()
        b[o + 1] = ((v ushr 8) and 0xFF).toByte()
    }
    private fun putU32le(b: ByteArray, o: Int, v: Int) {
        b[o] = (v and 0xFF).toByte()
        b[o + 1] = ((v ushr 8) and 0xFF).toByte()
        b[o + 2] = ((v ushr 16) and 0xFF).toByte()
        b[o + 3] = ((v ushr 24) and 0xFF).toByte()
    }
    private fun put24le(b: ByteArray, o: Int, v: Int) {
        b[o] = (v and 0xFF).toByte()
        b[o + 1] = ((v ushr 8) and 0xFF).toByte()
        b[o + 2] = ((v ushr 16) and 0xFF).toByte()
    }
    private fun putU64le(b: ByteArray, o: Int, v: Long) {
        for (i in 0..7) b[o + i] = ((v ushr (8 * i)) and 0xFF).toByte()
    }
    private fun words(b: ByteArray, from: Int, to: Int): Int {
        var sum = 0
        var i = from
        while (i + 1 < to) {
            sum += u16le(b, i)
            i += 2
        }
        if (i < to) sum += (b[i].toInt() and 0xFF)
        return sum and 0xFFFF
    }
}
