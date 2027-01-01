package dev.oneunlock.app.system

import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

object S23BackupArchive {
    private val STOCK = S23Partitions.all.map { it.fileName }
    private val OPTIONAL = listOf("param_before_latch.img", "logfs_before_latch.img")
    private val ALLOWED = (STOCK + OPTIONAL).toSet()
    private val OPTIONAL_SIZES = mapOf(
        "param_before_latch.img" to S23Partitions.byName("param")!!.blocks.toLong() * 4096L,
        "logfs_before_latch.img" to S23Partitions.byName("logfs")!!.blocks.toLong() * 4096L
    )
    private const val MAX_TOTAL_BYTES = 200L * 1024 * 1024
    private const val MAX_MANIFEST_BYTES = 64L * 1024
    private const val MAX_ENTRIES = 24
    private val SHA_RE = Regex("^[0-9a-f]{64}$")

    data class ExportInfo(val parts: Map<String, S23Store.BackupPart>, val size: Long)

    fun sha256File(file: File): String {
        if (!file.isFile) throw IOException("missing file")
        val d = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { ins ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = ins.read(buf)
                if (n < 0) break
                d.update(buf, 0, n)
            }
        }
        return hex(d.digest())
    }

    private fun hex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it.toInt() and 0xff) }

    fun writeArchive(out: OutputStream, backupDir: File, created: Long = System.currentTimeMillis()): ExportInfo {
        val parts = LinkedHashMap<String, S23Store.BackupPart>()
        for (p in S23Partitions.all) {
            val f = File(backupDir, p.fileName)
            if (!f.isFile) throw IOException("missing backup: ${p.fileName}")
            val want = p.blocks.toLong() * 4096L
            if (f.length() != want) throw IOException("bad backup size: ${p.fileName}")
        }
        for (name in OPTIONAL) {
            val f = File(backupDir, name)
            if (f.isFile) {
                val p = if (name.startsWith("param")) S23Partitions.byName("param")!! else S23Partitions.byName("logfs")!!
                if (f.length() != p.blocks.toLong() * 4096L) throw IOException("bad backup size: $name")
            }
        }
        ZipOutputStream(out).use { zip ->
            val manifest = StringBuilder()
            manifest.append("version=1\n")
            manifest.append("created=$created\n")
            for (name in STOCK + OPTIONAL) {
                val f = File(backupDir, name)
                if (!f.isFile) continue
                val digest = MessageDigest.getInstance("SHA-256")
                zip.putNextEntry(ZipEntry(name))
                var size = 0L
                f.inputStream().use { ins ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val n = ins.read(buf)
                        if (n < 0) break
                        size += n
                        digest.update(buf, 0, n)
                        zip.write(buf, 0, n)
                    }
                }
                zip.closeEntry()
                val sha = hex(digest.digest())
                val blocks = if (name == "param_before_latch.img") S23Partitions.byName("param")!!.blocks
                    else if (name == "logfs_before_latch.img") S23Partitions.byName("logfs")!!.blocks
                    else S23Partitions.byName(name.substringBeforeLast('.'))!!.blocks
                parts[name] = S23Store.BackupPart(sha, size, blocks)
                manifest.append("$name=$sha:$size\n")
            }
            zip.putNextEntry(ZipEntry("manifest.txt"))
            zip.write(manifest.toString().toByteArray(Charsets.UTF_8))
            zip.closeEntry()
        }
        return ExportInfo(parts, parts.values.sumOf { it.size })
    }

    fun extract(input: InputStream, backupDir: File): Map<String, S23Store.BackupPart> {
        backupDir.mkdirs()
        val tmp = File(backupDir, ".import")
        tmp.deleteRecursively()
        tmp.mkdirs()
        try {
            val extracted = LinkedHashMap<String, S23Store.BackupPart>()
            var manifestText: String? = null
            val seen = HashSet<String>()
            var total = 0L
            ZipInputStream(input).use { zip ->
                while (true) {
                    val e = zip.nextEntry ?: break
                    if (e.isDirectory) continue
                    val name = e.name.substringAfterLast('/')
                    if (!seen.add(name)) throw IOException("duplicate archive entry: $name")
                    if (seen.size > MAX_ENTRIES) throw IOException("too many archive entries")
                    if (name == "manifest.txt") {
                        if (e.size > MAX_MANIFEST_BYTES) throw IOException("manifest too large")
                        manifestText = zip.readBytesLimited(MAX_MANIFEST_BYTES)
                        total += manifestText.length
                        if (total > MAX_TOTAL_BYTES) throw IOException("archive too large")
                        continue
                    }
                    if (name !in ALLOWED) throw IOException("unexpected archive entry: $name")
                    val max = if (name.startsWith("logfs")) 64L * 1024 * 1024 else 32L * 1024 * 1024
                    val digest = MessageDigest.getInstance("SHA-256")
                    val outFile = File(tmp, name)
                    var size = 0L
                    outFile.outputStream().use { out ->
                        val buf = ByteArray(64 * 1024)
                        while (true) {
                            val n = zip.read(buf)
                            if (n < 0) break
                            size += n
                            total += n
                            if (size > max || total > MAX_TOTAL_BYTES) throw IOException("archive too large")
                            digest.update(buf, 0, n)
                            out.write(buf, 0, n)
                        }
                    }
                    extracted[name] = S23Store.BackupPart(hex(digest.digest()), size, (size / 4096L).toInt())
                }
            }
            val text = manifestText ?: throw IOException("archive has no manifest.txt")
            val manifest = parseManifest(text)
            for ((name, part) in extracted) {
                val m = manifest[name] ?: throw IOException("manifest is missing $name")
                if (m.sha256 != part.sha256 || m.size != part.size) throw IOException("checksum mismatch: $name")
                if (name in STOCK) {
                    val blocks = S23Partitions.byName(name.substringBeforeLast('.'))!!.blocks
                    if (part.size != blocks.toLong() * 4096L) throw IOException("bad size: $name")
                } else {
                    val want = OPTIONAL_SIZES[name] ?: throw IOException("unexpected archive entry: $name")
                    if (part.size != want) throw IOException("bad size: $name")
                }
            }
            for (name in STOCK) {
                if (name !in extracted) throw IOException("archive is missing $name")
            }
            for (name in OPTIONAL) {
                if (manifest.containsKey(name) && name !in extracted) throw IOException("archive is missing $name")
            }
            val result = LinkedHashMap<String, S23Store.BackupPart>()
            for ((name, part) in extracted) {
                val src = File(tmp, name)
                val dst = File(backupDir, name)
                val tmpDst = File(backupDir, "$name.import")
                src.copyTo(tmpDst, overwrite = true)
                if (!tmpDst.renameTo(dst)) {
                    tmpDst.copyTo(dst, overwrite = true)
                    tmpDst.delete()
                }
                result[name] = part
            }
            for (name in OPTIONAL) {
                if (!result.containsKey(name)) File(backupDir, name).delete()
            }
            return result
        } finally {
            tmp.deleteRecursively()
        }
    }

    private fun parseManifest(text: String): Map<String, S23Store.BackupPart> {
        val map = HashMap<String, String>()
        text.lineSequence().forEach { line ->
            val i = line.indexOf('=')
            if (i <= 0) return@forEach
            val k = line.substring(0, i).trim()
            val v = line.substring(i + 1).trim()
            if (k.isNotEmpty()) {
                if (map.put(k, v) != null) throw IOException("duplicate manifest key: $k")
            }
        }
        if (map["version"] != "1") throw IOException("unsupported backup version")
        val out = LinkedHashMap<String, S23Store.BackupPart>()
        for ((k, v) in map) {
            if (k == "version" || k == "created") continue
            if (k !in ALLOWED) throw IOException("unexpected manifest entry: $k")
            val parts = v.split(':')
            if (parts.size != 2) throw IOException("bad manifest entry: $k")
            val sha = parts[0].lowercase()
            val size = parts[1].toLongOrNull() ?: throw IOException("bad manifest size: $k")
            if (!SHA_RE.matches(sha) || size <= 0L) throw IOException("bad manifest entry: $k")
            out[k] = S23Store.BackupPart(sha, size, (size / 4096L).toInt())
        }
        return out
    }

    private fun ZipInputStream.readBytesLimited(max: Long): String {
        val buf = java.io.ByteArrayOutputStream()
        val chunk = ByteArray(8 * 1024)
        var total = 0L
        while (true) {
            val n = read(chunk)
            if (n < 0) break
            total += n
            if (total > max) throw IOException("entry too large")
            buf.write(chunk, 0, n)
        }
        return String(buf.toByteArray(), Charsets.UTF_8)
    }
}
