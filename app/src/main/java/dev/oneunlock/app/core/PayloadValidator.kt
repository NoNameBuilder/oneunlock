package dev.oneunlock.app.core

import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID

object PayloadValidator {
    private const val FV_SIGNATURE_OFFSET = 0x28
    private const val FV_HEADER_SIZE_OFFSET = 0x30
    private const val FV_HEADER_SIZE = 0x48
    private const val FFS_HEADER_OFFSET = 0x48
    private const val FFS_HEADER_SIZE = 24
    private const val BLOCK = 512

    data class Result(val ok: Boolean, val reason: String)

    fun guidToBytes(guid: String): ByteArray? {
        return try {
            val u = UUID.fromString(guid)
            val bb = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN)
            bb.putInt((u.mostSignificantBits ushr 32).toInt())
            bb.putShort((u.mostSignificantBits ushr 16).toShort())
            bb.putShort(u.mostSignificantBits.toShort())
            bb.order(ByteOrder.BIG_ENDIAN)
            bb.putLong(u.leastSignificantBits)
            bb.array()
        } catch (_: Exception) {
            null
        }
    }

    fun validate(file: File, profile: DonorProfile, expectedSize: Int): Result {
        if (!file.isFile) return Result(false, "payload file missing")
        val len = file.length()
        if (len <= 0L || len > Int.MAX_VALUE) return Result(false, "payload size invalid")
        if (expectedSize > 0 && len != expectedSize.toLong()) return Result(false, "size $len differs from saved $expectedSize")
        if (len % BLOCK != 0L) return Result(false, "size $len is not 512-byte aligned")
        profile.outputSize?.let { expected ->
            if (len != expected.toLong()) return Result(false, "size $len differs from profile output size $expected")
        }
        val max = profile.partitionSizeBytes ?: profile.maxPartitionBytes.toLong()
        if (len > max) return Result(false, "payload ($len) larger than toolsfv ($max)")

        val head = ByteArray(0x60)
        file.inputStream().use { ins ->
            var off = 0
            while (off < head.size) {
                val r = ins.read(head, off, head.size - off)
                if (r <= 0) return Result(false, "payload header truncated")
                off += r
            }
        }
        if (String(head, FV_SIGNATURE_OFFSET, 4, Charsets.US_ASCII) != "_FVH") {
            return Result(false, "missing FV header signature")
        }
        val bb = ByteBuffer.wrap(head).order(ByteOrder.LITTLE_ENDIAN)
        val hlen = bb.getShort(FV_HEADER_SIZE_OFFSET).toInt() and 0xFFFF
        if (hlen != FV_HEADER_SIZE) return Result(false, "unexpected FV header length $hlen")
        val fvLen = bb.getLong(0x20)
        if (fvLen != len) return Result(false, "FV length $fvLen differs from file size $len")
        val blocks = bb.getInt(0x38)
        if (blocks.toLong() != len / BLOCK) return Result(false, "FV block count $blocks differs from ${len / BLOCK}")
        val blockSize = bb.getInt(0x3C)
        if (blockSize != BLOCK) return Result(false, "unexpected FV block size $blockSize")
        var fvSum = 0
        for (i in 0 until hlen step 2) fvSum = (fvSum + bb.getShort(i).toInt()) and 0xFFFF
        if (fvSum != 0) return Result(false, "FV header checksum invalid")

        profile.freshGuid?.let { g ->
            val expected = guidToBytes(g) ?: return Result(false, "profile GUID is invalid")
            val actual = head.copyOfRange(FFS_HEADER_OFFSET, FFS_HEADER_OFFSET + 16)
            if (!actual.contentEquals(expected)) return Result(false, "FFS GUID does not match profile")
        }

        if ((head[FFS_HEADER_OFFSET + 17].toInt() and 0xff) != 0xAA) return Result(false, "FFS checksum marker is not 0xAA")
        if ((head[FFS_HEADER_OFFSET + 18].toInt() and 0xff) != 0x0B) return Result(false, "FFS file is not a firmware volume image")
        val fsize = (head[FFS_HEADER_OFFSET + 20].toInt() and 0xff) or
            ((head[FFS_HEADER_OFFSET + 21].toInt() and 0xff) shl 8) or
            ((head[FFS_HEADER_OFFSET + 22].toInt() and 0xff) shl 16)
        val packedEnd = FFS_HEADER_OFFSET.toLong() + fsize
        if (fsize < FFS_HEADER_SIZE || packedEnd > len) return Result(false, "packed file size invalid")
        var ffsSum = 0
        for (i in 0 until FFS_HEADER_SIZE) {
            val v = if (i == 17 || i == 23) 0 else (head[FFS_HEADER_OFFSET + i].toInt() and 0xff)
            ffsSum = (ffsSum + v) and 0xFF
        }
        if (ffsSum != 0) return Result(false, "FFS header checksum invalid")

        RandomAccessFile(file, "r").use { raf ->
            raf.seek(packedEnd)
            val buf = ByteArray(64 * 1024)
            var left = len - packedEnd
            while (left > 0) {
                val want = minOf(buf.size.toLong(), left).toInt()
                val r = raf.read(buf, 0, want)
                if (r <= 0) return Result(false, "padding after packed file is truncated")
                for (i in 0 until r) {
                    if (buf[i] != 0xff.toByte()) return Result(false, "padding after packed file is not 0xFF")
                }
                left -= r
            }
        }
        return Result(true, "FV/FFS header, checksum, GUID and 0xFF padding valid")
    }
}
