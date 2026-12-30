package dev.oneunlock.app.core

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.util.zip.GZIPInputStream
import org.tukaani.xz.LZMAInputStream
import java.util.zip.ZipFile

enum class LoadPathStatus { VERIFIED, NO_LOAD_PATH, NO_QCOMBDS, UNVERIFIED }

data class BlInspection(
    val loadPath: LoadPathStatus,
    val detail: String,
    val ablSha256: String? = null,
    val ablSize: Int? = null,
    val uefiSha256: String? = null,
    val uefiSize: Int? = null,
    val dxeFvCount: Int = 0,
    val qcomBdsPeSha256: String? = null,
    val qcomBdsDxeFvSha256: String? = null,
    val markers: List<String> = emptyList(),
    val hasCodeXref: Boolean = false,
    val hasBootCall: Boolean = false
) {
    val loadPathOk: Boolean get() = loadPath == LoadPathStatus.VERIFIED
}

object BlPackageAnalyzer {
    private const val MAX_INPUT_BYTES = 1024L * 1024 * 1024
    private const val MAX_MEMBER_BYTES = 64 * 1024 * 1024
    private const val MAX_FV_BYTES = 16 * 1024 * 1024
    private const val MAX_GZIP_CANDIDATES = 256
    private const val TOOLS_FV_GUID = "c4be3b58-1c19-4881-b101-8d02fce6708b"
    private const val QUEST_LOG = "[QUEST] QuestLoadDebugToolsFv : MountDesiredFVFromPartition returned"
    private const val QUEST_MARKER = "QuestLoadDebugToolsFv"
    private const val QCOMBDS_DLL = "QcomBds.dll"
    private const val LZMA_SECTION_GUID = "ee4e5898-3914-4259-9d6e-dc7bd79403cf"
    private const val MARKER_TOOLS_FV = "tools.fv"
    private const val MARKER_FV_REGION = "FV_Region"
    private const val MARKER_TOOLSFV = "toolsfv"
    private const val FV_SIG = "_FVH"

    private val wantedNames = setOf(
        "abl.elf", "abl.elf.lz4", "uefi.elf", "uefi.elf.lz4", "uefi.img", "uefi.img.lz4"
    )

    fun inspect(file: File): BlInspection {
        if (!file.isFile) throw PayloadException("No such file: ${file.name}")
        if (file.length() > MAX_INPUT_BYTES) throw PayloadException("${file.name} is larger than 1 GB, so it is not a Samsung BL package.")
        val members = extractMembers(file)
        val ablRaw = members["abl.elf"] ?: members["abl.elf.lz4"]
        val abl = ablRaw?.let { unpackLz4IfNeeded(it, "abl.elf", 32 * 1024 * 1024) }
        if (abl == null) throw PayloadException("${file.name} holds no abl.elf or abl.elf.lz4.")
        if (abl.size < 4 || abl[0] != 0x7f.toByte() || abl[1] != 'E'.code.toByte() || abl[2] != 'L'.code.toByte() || abl[3] != 'F'.code.toByte()) {
            throw PayloadException("The abl.elf in ${file.name} is not an ELF file.")
        }
        val ablSha = PayloadBuilder.sha256Hex(abl)
        val uefiKey = listOf("uefi.elf", "uefi.elf.lz4", "uefi.img", "uefi.img.lz4").firstOrNull { it in members }
            ?: return BlInspection(
                loadPath = LoadPathStatus.UNVERIFIED,
                detail = "This BL package has no uefi.elf.lz4 or uefi.elf, so the QcomBds toolsfv load path cannot be verified. Use the full BL_*.tar.md5 package.",
                ablSha256 = ablSha,
                ablSize = abl.size
            )
        val uefiRaw = members.getValue(uefiKey)
        val uefiLooksElf = uefiRaw.size >= 4 && uefiRaw[0] == 0x7f.toByte() && uefiRaw[1] == 'E'.code.toByte() && uefiRaw[2] == 'L'.code.toByte() && uefiRaw[3] == 'F'.code.toByte()
        val uefiLooksLz4Frame = uefiRaw.size >= 4 && uefiRaw[0] == 0x04.toByte() && uefiRaw[1] == 0x22.toByte() && uefiRaw[2] == 0x4d.toByte() && uefiRaw[3] == 0x18.toByte()
        val uefi = if (uefiKey == "uefi.img" && !uefiLooksElf && !uefiLooksLz4Frame) {
            uefiRaw
        } else try {
            unpackLz4IfNeeded(uefiRaw, "uefi.elf", 32 * 1024 * 1024)
        } catch (e: PayloadException) {
            if (uefiKey == "uefi.img") uefiRaw else return BlInspection(
                loadPath = LoadPathStatus.UNVERIFIED,
                detail = "The uefi.elf in this BL package could not be unpacked: ${e.message}",
                ablSha256 = ablSha,
                ablSize = abl.size
            )
        }
        val uefiSha = PayloadBuilder.sha256Hex(uefi)
        return analyzeUefiImage(uefi).copy(
            ablSha256 = ablSha,
            ablSize = abl.size,
            uefiSha256 = uefiSha,
            uefiSize = uefi.size
        )
    }

    private data class FvData(val data: ByteArray, val base: Int)

    fun analyzeUefiImage(image: ByteArray): BlInspection {
        val dxeFvs = ArrayList<FvData>()
        val seenHashes = HashSet<String>()
        fun addFv(data: ByteArray, base: Int): Boolean {
            if (data.size < base + 0x48) return false
            if (String(data, base + 0x28, 4, Charsets.US_ASCII) != FV_SIG) return false
            val hlen = u16le(data, base + 0x30)
            val len = u64le(data, base + 0x20)
            if (hlen < 0x38 || hlen > 0x1000 || len <= 0x48 || len > Int.MAX_VALUE || base.toLong() + len > data.size.toLong()) return false
            val h = PayloadBuilder.sha256Hex(data)
            if (!seenHashes.add(h)) return false
            dxeFvs.add(FvData(data, base))
            return true
        }
        var candidates = 0
        var i = 0
        while (i + 3 <= image.size && candidates < MAX_GZIP_CANDIDATES) {
            if ((image[i].toInt() and 0xFF) == 0x1F && (image[i + 1].toInt() and 0xFF) == 0x8B && (image[i + 2].toInt() and 0xFF) == 0x08) {
                candidates++
                val out = try {
                    gunzipBounded(image, i, MAX_FV_BYTES)
                } catch (_: Exception) {
                    null
                }
                if (out != null && out.size > 0x30 && String(out, 0x30, 4, Charsets.US_ASCII) == FV_SIG) {
                    addFv(out, 8)
                }
            }
            i++
        }
        var p = 0
        var rawCount = 0
        while (p + 0x48 <= image.size && rawCount < MAX_GZIP_CANDIDATES) {
            if (image[p + 0x28] == '_'.code.toByte() && image[p + 0x29] == 'F'.code.toByte() &&
                image[p + 0x2a] == 'V'.code.toByte() && image[p + 0x2b] == 'H'.code.toByte()
            ) {
                val len = u64le(image, p + 0x20)
                val hlen = u16le(image, p + 0x30)
                if (hlen in 0x38..0x1000 && len > 0x48 && len <= Int.MAX_VALUE && p.toLong() + len <= image.size.toLong()) {
                    rawCount++
                    val slice = image.copyOfRange(p, p + len.toInt())
                    addFv(slice, 0)
                    for (inner in extractLzmaFvs(slice, 0)) {
                        val innerBase = when {
                            inner.size >= 0x34 && String(inner, 0x30, 4, Charsets.US_ASCII) == FV_SIG -> 8
                            inner.size >= 0x2c && String(inner, 0x28, 4, Charsets.US_ASCII) == FV_SIG -> 0
                            else -> -1
                        }
                        if (innerBase >= 0) addFv(inner, innerBase)
                    }
                    p += len.toInt()
                    continue
                }
            }
            p += 4
        }
        if (dxeFvs.isEmpty()) {
            return BlInspection(
                loadPath = LoadPathStatus.UNVERIFIED,
                detail = "No Samsung DXE firmware volume was found in uefi.elf; the toolsfv load path cannot be verified."
            )
        }
        val candidatesFound = ArrayList<Candidate>()
        for (fv in dxeFvs) {
            val fvHash = PayloadBuilder.sha256Hex(fv.data)
            for (pe in extractPeModules(fv.data, fv.base)) {
                if (pe.containsAscii(QUEST_MARKER) || pe.containsAscii(QCOMBDS_DLL)) {
                    candidatesFound.add(Candidate(pe, fvHash))
                }
            }
        }
        if (candidatesFound.isEmpty()) {
            return BlInspection(
                loadPath = LoadPathStatus.NO_QCOMBDS,
                detail = "The DXE firmware volumes contain no QcomBds module; this bootloader has no toolsfv load path (S23-style).",
                dxeFvCount = dxeFvs.size
            )
        }
        var bestFailure: QcomBdsCheck? = null
        var bestCandidate: Candidate? = null
        for (c in candidatesFound) {
            val check = verifyQcomBds(c.pe)
            if (check.passed) {
                return BlInspection(
                    loadPath = LoadPathStatus.VERIFIED,
                    detail = "QcomBds toolsfv load path verified: QuestLoadDebugToolsFv calls MountDesiredFVFromPartition, with a code xref to the boot log and a boot-path call.",
                    dxeFvCount = dxeFvs.size,
                    qcomBdsPeSha256 = PayloadBuilder.sha256Hex(c.pe),
                    qcomBdsDxeFvSha256 = c.fvHash,
                    markers = check.markers,
                    hasCodeXref = check.hasXref,
                    hasBootCall = check.hasBootCall
                )
            }
            if (bestFailure == null || check.markers.size > bestFailure.markers.size) {
                bestFailure = check
                bestCandidate = c
            }
        }
        val fail = bestFailure!!
        val chosen = bestCandidate ?: candidatesFound[0]
        val missing = ArrayList<String>()
        if (!fail.hasLogString) missing.add("QuestLoadDebugToolsFv log string")
        if (!fail.hasToolsFv) missing.add("tools.fv")
        if (!fail.hasFvRegion) missing.add("FV_Region")
        if (!fail.hasToolsFvLabel) missing.add("toolsfv")
        if (!fail.hasToolsFvGuid) missing.add("QcomBds tools FV GUID")
        if (!fail.hasXref) missing.add("code reference to the QuestLoadDebugToolsFv log")
        if (!fail.hasBootCall) missing.add("call to QuestLoadDebugToolsFv from the boot path")
        return BlInspection(
            loadPath = LoadPathStatus.NO_LOAD_PATH,
            detail = "QcomBds is present but its toolsfv load path is incomplete (S23-style): missing " + missing.joinToString(", ") + ".",
            dxeFvCount = dxeFvs.size,
            qcomBdsPeSha256 = PayloadBuilder.sha256Hex(chosen.pe),
            qcomBdsDxeFvSha256 = chosen.fvHash,
            markers = fail.markers,
            hasCodeXref = fail.hasXref,
            hasBootCall = fail.hasBootCall
        )
    }

    private data class Candidate(val pe: ByteArray, val fvHash: String)

    private data class QcomBdsCheck(
        val markers: List<String>,
        val hasLogString: Boolean,
        val hasToolsFv: Boolean,
        val hasFvRegion: Boolean,
        val hasToolsFvLabel: Boolean,
        val hasToolsFvGuid: Boolean,
        val hasXref: Boolean,
        val hasBootCall: Boolean
    ) {
        val passed: Boolean get() = hasLogString && hasToolsFv && hasFvRegion && hasToolsFvLabel && hasToolsFvGuid && hasXref && hasBootCall
    }

    private fun verifyQcomBds(pe: ByteArray): QcomBdsCheck {
        val markers = ArrayList<String>()
        val hasLogString = pe.containsAscii(QUEST_LOG)
        val hasToolsFv = pe.containsAscii(MARKER_TOOLS_FV)
        val hasFvRegion = pe.containsAscii(MARKER_FV_REGION)
        val hasToolsFvLabel = pe.containsAscii(MARKER_TOOLSFV)
        val hasToolsFvGuid = pe.containsBytes(uuidBytesLe(TOOLS_FV_GUID))
        if (hasLogString) markers.add(QUEST_LOG)
        if (hasToolsFv) markers.add(MARKER_TOOLS_FV)
        if (hasFvRegion) markers.add(MARKER_FV_REGION)
        if (hasToolsFvLabel) markers.add(MARKER_TOOLSFV)
        if (hasToolsFvGuid) markers.add(TOOLS_FV_GUID)

        var hasXref = false
        var hasBootCall = false
        try {
            val peInfo = parsePe(pe)
            if (peInfo != null) {
                val logOff = pe.indexOfAscii(QUEST_LOG)
                if (logOff >= 0) {
                    val targetRva = peInfo.fileToRva(logOff)
                    if (targetRva != null) {
                        val xrefPc = peInfo.findAdrpAddXref(targetRva)
                        if (xrefPc != null) {
                            hasXref = true
                            val functionStart = peInfo.functionStartBefore(xrefPc)
                            if (functionStart != null) hasBootCall = peInfo.hasBlTo(functionStart)
                        }
                    }
                }
            }
        } catch (_: Exception) {
        }
        return QcomBdsCheck(markers, hasLogString, hasToolsFv, hasFvRegion, hasToolsFvLabel, hasToolsFvGuid, hasXref, hasBootCall)
    }

    private data class PeSection(val name: String, val va: Int, val rawOffset: Int, val rawSize: Int)

    private class PeInfo(private val text: ByteArray, private val textRva: Int, private val sections: List<PeSection>) {
        fun fileToRva(offset: Int): Int? {
            for (s in sections) {
                if (offset >= s.rawOffset && offset < s.rawOffset + s.rawSize) return s.va + (offset - s.rawOffset)
            }
            return null
        }

        fun findAdrpAddXref(targetRva: Int): Int? {
            val pages = IntArray(32) { Int.MIN_VALUE }
            val pcs = IntArray(32) { Int.MIN_VALUE }
            var i = 0
            while (i + 4 <= text.size) {
                val pc = textRva + i
                val w = u32le(text, i)
                if ((w and 0x9F000000.toInt()) == 0x90000000.toInt()) {
                    val rd = w and 0x1F
                    val immlo = (w ushr 29) and 0x3
                    val immhi = (w ushr 5) and 0x7FFFF
                    val raw = (immhi shl 2) or immlo
                    val signed = if ((raw and (1 shl 20)) != 0) raw - (1 shl 21) else raw
                    pages[rd] = (pc and 0xFFFFF000.toInt()) + (signed shl 12)
                    pcs[rd] = pc
                } else if ((w and 0xFF800000.toInt()) == 0x91000000.toInt()) {
                    val rn = (w ushr 5) and 0x1F
                    val rd = w and 0x1F
                    if (rd == rn && pages[rd] != Int.MIN_VALUE && pc - pcs[rd] <= 8) {
                        var imm = (w ushr 10) and 0xFFF
                        if (((w ushr 22) and 1) != 0) imm = imm shl 12
                        val target = pages[rd] + imm
                        if (target == targetRva) return pc
                    }
                }
                i += 4
            }
            return null
        }

        fun functionStartBefore(pcRva: Int): Int? {
            val idx = (pcRva - textRva) / 4
            if (idx < 0 || idx * 4 >= text.size) return null
            var j = idx
            while (j >= 0) {
                val w = u32le(text, j * 4)
                if (w == 0xD65F03C0.toInt() || w == 0xD65F0BFF.toInt() || w == 0xD65F0FFF.toInt()) {
                    var start = j + 1
                    while (start < idx) {
                        val sw = u32le(text, start * 4)
                        if (sw == 0 || sw == 0xD503201F.toInt()) start++ else break
                    }
                    if (start <= idx) return textRva + start * 4
                    return null
                }
                j--
            }
            return textRva
        }

        fun hasBlTo(targetRva: Int): Boolean {
            var i = 0
            while (i + 4 <= text.size) {
                val w = u32le(text, i)
                if ((w and 0xFC000000.toInt()) == 0x94000000.toInt()) {
                    var imm = w and 0x03FFFFFF
                    if ((imm and 0x02000000) != 0) imm = imm or 0xFC000000.toInt()
                    val pc = textRva + i
                    if (pc + (imm shl 2) == targetRva) return true
                }
                i += 4
            }
            return false
        }
    }

    private fun parsePe(pe: ByteArray): PeInfo? {
        if (pe.size < 0x40 || pe[0] != 'M'.code.toByte() || pe[1] != 'Z'.code.toByte()) return null
        val peOff = u32le(pe, 0x3c)
        if (peOff < 0 || peOff.toLong() + 24 > pe.size.toLong()) return null
        if (String(pe, peOff, 4, Charsets.US_ASCII) != "PE\u0000\u0000") return null
        if (u16le(pe, peOff + 4) != 0xAA64) return null
        val optSize = u16le(pe, peOff + 20)
        val opt = peOff + 24
        if (optSize < 112 || opt.toLong() + optSize > pe.size.toLong()) return null
        if (u16le(pe, opt) != 0x20B) return null
        val sectionCount = u16le(pe, peOff + 6)
        val table = opt + optSize
        if (sectionCount <= 0 || sectionCount > 64 || table.toLong() + sectionCount.toLong() * 40 > pe.size.toLong()) return null
        val sections = ArrayList<PeSection>()
        var text: ByteArray? = null
        var textRva = 0
        for (i in 0 until sectionCount) {
            val s = table + i * 40
            val name = String(pe, s, 8, Charsets.US_ASCII).trimEnd('\u0000')
            val va = u32le(pe, s + 12)
            val rawSize = u32le(pe, s + 16)
            val rawOffset = u32le(pe, s + 20)
            if (rawSize < 0 || rawOffset < 0 || rawOffset.toLong() + rawSize.toLong() > pe.size.toLong()) return null
            sections.add(PeSection(name, va, rawOffset, rawSize))
            if (name == ".text") {
                if (text != null) return null
                text = pe.copyOfRange(rawOffset, rawOffset + rawSize)
                textRva = va
            }
        }
        if (text == null) return null
        return PeInfo(text, textRva, sections)
    }

    private fun extractLzmaFvs(fvData: ByteArray, base: Int): List<ByteArray> {
        val out = ArrayList<ByteArray>()
        if (fvData.size < base + 0x48) return out
        if (String(fvData, base + 0x28, 4, Charsets.US_ASCII) != FV_SIG) return out
        val hlen = u16le(fvData, base + 0x30)
        if (hlen < 0x38 || hlen > 0x1000) return out
        val fvLenLong = u64le(fvData, base + 0x20)
        if (fvLenLong <= 0 || fvLenLong > Int.MAX_VALUE) return out
        val fvLen = fvLenLong.toInt()
        if (base.toLong() + fvLen > fvData.size.toLong() || hlen > fvLen) return out
        val fvEnd = base + fvLen
        var cursor = alignUp(base + hlen, 8)
        var files = 0
        while (cursor + 24 <= fvEnd && files < 4096) {
            val hdr = fvData.copyOfRange(cursor, cursor + 24)
            if (hdr.all { (it.toInt() and 0xFF) == 0xFF }) break
            val fileType = fvData[cursor + 18].toInt() and 0xFF
            val attrs = fvData[cursor + 19].toInt() and 0xFF
            var size = u24le(fvData, cursor + 20)
            var headerSize = 24
            if (size == 0xFFFFFF) {
                if ((attrs and 0x01) == 0 || cursor + 32 > fvEnd) break
                val large = u64le(fvData, cursor + 24)
                if (large <= 0 || large > Int.MAX_VALUE) break
                size = large.toInt()
                headerSize = 32
            }
            if (size < headerSize || cursor.toLong() + size > fvEnd.toLong()) break
            if (fileType != 0xF0) {
                var sp = cursor + headerSize
                var guard = 0
                while (sp + 4 <= cursor + size && guard < 512) {
                    guard++
                    var secSize = u24le(fvData, sp)
                    var secHeader = 4
                    if (secSize == 0xFFFFFF) {
                        if (sp + 8 > cursor + size) break
                        val large = u32le(fvData, sp + 4).toLong() and 0xFFFFFFFFL
                        if (large <= 0 || large > Int.MAX_VALUE) break
                        secSize = large.toInt()
                        secHeader = 8
                    }
                    if (secSize < secHeader || sp.toLong() + secSize > cursor.toLong() + size) break
                    val secType = fvData[sp + 3].toInt() and 0xFF
                    if (secType == 0x02 && secSize >= 24) {
                        val guid = fvData.copyOfRange(sp + 4, sp + 20)
                        if (guid.contentEquals(uuidBytesLe(LZMA_SECTION_GUID))) {
                            val dataOff = u16le(fvData, sp + 20)
                            val secAttrs = u16le(fvData, sp + 22)
                            if (dataOff >= 24 && dataOff < secSize && (secAttrs and 1) != 0) {
                                val inner = lzmaDecompressBounded(fvData.copyOfRange(sp + dataOff, sp + secSize), MAX_FV_BYTES)
                                if (inner != null && inner.isNotEmpty()) out.add(inner)
                            }
                        }
                    }
                    val next = alignUp(sp + secSize, 4)
                    if (next <= sp) break
                    sp = next
                }
            }
            val next = alignUp(cursor + size, 8)
            if (next <= cursor) break
            cursor = next
            files++
        }
        return out
    }

    private fun lzmaDecompressBounded(compressed: ByteArray, maxOut: Int): ByteArray? {
        return try {
            LZMAInputStream(ByteArrayInputStream(compressed)).use { ins ->
                val out = ByteArrayOutputStream()
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val r = ins.read(buf)
                    if (r < 0) break
                    if (out.size() + r > maxOut) return null
                    out.write(buf, 0, r)
                }
                out.toByteArray()
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun extractPeModules(fvData: ByteArray, base: Int = 8): List<ByteArray> {
        val out = ArrayList<ByteArray>()
        if (fvData.size < base + 0x48) return out
        if (String(fvData, base + 0x28, 4, Charsets.US_ASCII) != FV_SIG) return out
        val hlen = u16le(fvData, base + 0x30)
        if (hlen < 0x38 || hlen > 0x1000) return out
        val fvLenLong = u64le(fvData, base + 0x20)
        if (fvLenLong <= 0 || fvLenLong > Int.MAX_VALUE) return out
        val fvLen = fvLenLong.toInt()
        if (base + fvLen > fvData.size || hlen > fvLen) return out
        val fvEnd = base + fvLen
        var cursor = alignUp(base + hlen, 8)
        var files = 0
        while (cursor + 24 <= fvEnd && files < 4096) {
            val hdr = fvData.copyOfRange(cursor, cursor + 24)
            if (hdr.all { (it.toInt() and 0xFF) == 0xFF }) break
            val fileType = fvData[cursor + 18].toInt() and 0xFF
            val attrs = fvData[cursor + 19].toInt() and 0xFF
            var size = u24le(fvData, cursor + 20)
            var headerSize = 24
            if (size == 0xFFFFFF) {
                if ((attrs and 0x01) == 0 || cursor + 32 > fvEnd) break
                val large = u64le(fvData, cursor + 24)
                if (large <= 0 || large > Int.MAX_VALUE) break
                size = large.toInt()
                headerSize = 32
            }
            if (size < headerSize || cursor + size > fvEnd) break
            if (fileType != 0xF0) {
                var sp = cursor + headerSize
                var guard = 0
                while (sp + 4 <= cursor + size && guard < 512) {
                    guard++
                    var secSize = u24le(fvData, sp)
                    var secHeader = 4
                    if (secSize == 0xFFFFFF) {
                        if (sp + 8 > cursor + size) break
                        val large = u32le(fvData, sp + 4).toLong() and 0xFFFFFFFFL
                        if (large <= 0 || large > Int.MAX_VALUE) break
                        secSize = large.toInt()
                        secHeader = 8
                    }
                    if (secSize < secHeader || sp + secSize > cursor + size) break
                    val secType = fvData[sp + 3].toInt() and 0xFF
                    if (secType == 0x10 || secType == 0x11 || secType == 0x12) {
                        val pe = fvData.copyOfRange(sp + secHeader, sp + secSize)
                        if (pe.size >= 2 && pe[0] == 'M'.code.toByte() && pe[1] == 'Z'.code.toByte()) out.add(pe)
                    }
                    val next = alignUp(sp + secSize, 4)
                    if (next <= sp) break
                    sp = next
                }
            }
            val next = alignUp(cursor + size, 8)
            if (next <= cursor) break
            cursor = next
            files++
        }
        return out
    }

    private fun extractMembers(file: File): Map<String, ByteArray> {
        val head = ByteArray(4)
        file.inputStream().use { it.read(head) }
        val isZip = head[0] == 'P'.code.toByte() && head[1] == 'K'.code.toByte() && head[2] == 3.toByte() && head[3] == 4.toByte()
        if (isZip) {
            ZipFile(file).use { zip ->
                val entries = zip.entries().asSequence().take(2000).toList()
                val tarEntries = entries.filter { e ->
                    val n = e.name.lowercase()
                    !e.isDirectory && (n.endsWith(".tar.md5") || n.endsWith(".tar"))
                }
                val blTars = tarEntries.filter { it.name.substringAfterLast('/').lowercase().startsWith("bl_") }
                val tarEntry = when {
                    blTars.size == 1 -> blTars[0]
                    blTars.size > 1 -> throw PayloadException("The zip holds more than one BL package.")
                    tarEntries.size == 1 -> tarEntries[0]
                    tarEntries.size > 1 -> throw PayloadException("The zip holds more than one tar package.")
                    else -> null
                }
                if (tarEntry != null) {
                    return zip.getInputStream(tarEntry).use { readTarWanted(it, wantedNames) }
                }
                val result = LinkedHashMap<String, ByteArray>()
                for (e in entries) {
                    if (e.isDirectory) continue
                    val base = e.name.substringAfterLast('/').lowercase()
                    if (base in wantedNames && !result.containsKey(base)) {
                        if (e.size > MAX_MEMBER_BYTES) throw PayloadException("${e.name} is too large to inspect.")
                        result[base] = readBounded(zip.getInputStream(e), MAX_MEMBER_BYTES, e.name)
                    }
                }
                if (result.isNotEmpty()) return result
            }
            throw PayloadException("The zip holds no BL tar or abl/uefi members.")
        }
        if (isTarFile(file)) {
            file.inputStream().use { return readTarWanted(it, wantedNames) }
        }
        val base = file.name.lowercase()
        if (base in wantedNames || base.endsWith(".lz4")) {
            if (file.length() > MAX_MEMBER_BYTES) throw PayloadException("${file.name} is too large to inspect.")
            val key = if (base in wantedNames) base else if (base.startsWith("uefi")) "uefi.elf.lz4" else "abl.elf.lz4"
            return mapOf(key to file.readBytes())
        }
        throw PayloadException("${file.name} is not a BL zip, BL tar.md5, abl.elf or uefi.elf.")
    }

    private fun readTarWanted(stream: InputStream, wanted: Set<String>): Map<String, ByteArray> {
        val result = LinkedHashMap<String, ByteArray>()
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
            if (size < 0 || size > MAX_INPUT_BYTES) throw PayloadException("Tar member $name is too large ($size bytes).")
            val base = name.substringAfterLast('/').lowercase()
            val padded = ((size + 511) / 512) * 512
            if (base in wanted && !result.containsKey(base)) {
                if (size > MAX_MEMBER_BYTES) throw PayloadException("Tar member $name is too large ($size bytes).")
                val data = ByteArray(size.toInt())
                var off = 0
                while (off < data.size) {
                    val r = stream.read(data, off, data.size - off)
                    if (r < 0) throw PayloadException("Tar member $base is truncated.")
                    off += r
                }
                result[base] = data
                var skip = padded - size
                while (skip > 0) {
                    val r = stream.read(head, 0, minOf(512L, skip).toInt())
                    if (r < 0) break
                    skip -= r
                }
            } else {
                var skip = padded
                val buf = ByteArray(64 * 1024)
                while (skip > 0) {
                    val r = stream.read(buf, 0, minOf(buf.size.toLong(), skip).toInt())
                    if (r < 0) break
                    skip -= r
                }
            }
        }
        if (result.isEmpty()) throw PayloadException("The tar holds no abl.elf or uefi.elf members.")
        return result
    }

    private fun unpackLz4IfNeeded(data: ByteArray, name: String, maxOut: Int): ByteArray {
        if (data.size >= 4 && data[0] == 0x7f.toByte() && data[1] == 'E'.code.toByte() && data[2] == 'L'.code.toByte() && data[3] == 'F'.code.toByte()) return data
        val out = PayloadBuilder.lz4Decode(data, maxOut)
            ?: throw PayloadException("$name is neither an ELF file nor an LZ4 stream.")
        if (out.isEmpty()) throw PayloadException("$name decompressed to an empty file.")
        return out
    }

    private fun gunzipBounded(image: ByteArray, offset: Int, maxOut: Int): ByteArray? {
        GZIPInputStream(ByteArrayInputStream(image, offset, image.size - offset)).use { gz ->
            val out = ByteArrayOutputStream()
            val buf = ByteArray(64 * 1024)
            while (true) {
                val r = gz.read(buf)
                if (r < 0) break
                if (out.size() + r > maxOut) return null
                out.write(buf, 0, r)
            }
            return out.toByteArray()
        }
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

    private fun readBounded(stream: InputStream, max: Int, name: String): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(64 * 1024)
        var total = 0
        stream.use { ins ->
            while (true) {
                val r = ins.read(buf)
                if (r < 0) break
                total += r
                if (total > max) throw PayloadException("$name is larger than the inspection limit.")
                out.write(buf, 0, r)
            }
        }
        return out.toByteArray()
    }

    private fun ByteArray.containsAscii(text: String): Boolean = indexOfAscii(text) >= 0

    private fun ByteArray.indexOfAscii(text: String): Int {
        val needle = text.toByteArray(Charsets.US_ASCII)
        if (needle.isEmpty() || needle.size > size) return -1
        var i = 0
        val limit = size - needle.size
        while (i <= limit) {
            var j = 0
            while (j < needle.size && this[i + j] == needle[j]) j++
            if (j == needle.size) return i
            i++
        }
        return -1
    }

    private fun ByteArray.containsBytes(needle: ByteArray): Boolean {
        if (needle.isEmpty() || needle.size > size) return false
        var i = 0
        val limit = size - needle.size
        while (i <= limit) {
            var j = 0
            while (j < needle.size && this[i + j] == needle[j]) j++
            if (j == needle.size) return true
            i++
        }
        return false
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
}
