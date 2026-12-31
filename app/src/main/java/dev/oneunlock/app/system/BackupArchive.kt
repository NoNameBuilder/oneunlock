package dev.oneunlock.app.system

import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

object BackupArchive {
    const val MAX_TOOLS_BYTES = 4L * 1024 * 1024
    const val MAX_PERSISTENT_BYTES = 64L * 1024 * 1024
    const val MAX_TOTAL_BYTES = 96L * 1024 * 1024
    private const val MAX_MANIFEST_BYTES = 64L * 1024
    private const val MAX_ENTRIES = 32
    private const val TOOLS = "toolsfv-orig.bin"
    private const val PERSISTENT = "persistent-orig.bin"
    private const val MANIFEST = "manifest.txt"
    private const val BLOCK = 512L
    private val SHA_RE = Regex("^[0-9a-f]{64}$")

    data class Manifest(
        val version: Int,
        val sha256: String,
        val size: Long,
        val persistentSha256: String?,
        val created: Long
    )

    data class ExportInfo(
        val sha256: String,
        val size: Long,
        val persistentSha256: String?
    )

    data class Extracted(
        val manifest: Manifest,
        val toolsSha256: String,
        val toolsSize: Long,
        val persistentSha256: String?,
        val persistentSize: Long?
    )

    fun sha256File(file: File, maxBytes: Long = Long.MAX_VALUE): String {
        if (!file.isFile) throw IOException("missing file")
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { copyLimited(it, null, digest, maxBytes) }
        return hex(digest.digest())
    }

    fun writeArchive(out: OutputStream, toolsFile: File, persistentFile: File?, created: Long = System.currentTimeMillis()): ExportInfo {
        if (!toolsFile.isFile) throw IOException("no backup")
        if (toolsFile.length() <= 0L || toolsFile.length() > MAX_TOOLS_BYTES || toolsFile.length() % BLOCK != 0L) {
            throw IOException("bad backup size")
        }
        if (persistentFile != null) {
            if (!persistentFile.isFile) throw IOException("missing persistent backup")
            if (persistentFile.length() <= 0L || persistentFile.length() > MAX_PERSISTENT_BYTES || persistentFile.length() % BLOCK != 0L) {
                throw IOException("bad persistent backup size")
            }
        }
        val toolsDigest = MessageDigest.getInstance("SHA-256")
        val persistentDigest = MessageDigest.getInstance("SHA-256")
        var toolsSha = ""
        var toolsSize = 0L
        var persistentSha: String? = null
        var persistentSize: Long? = null
        ZipOutputStream(out).use { zip ->
            zip.putNextEntry(ZipEntry(TOOLS))
            toolsSize = toolsFile.inputStream().use { copyLimited(it, zip, toolsDigest, MAX_TOOLS_BYTES) }
            zip.closeEntry()
            toolsSha = hex(toolsDigest.digest())
            if (persistentFile != null) {
                zip.putNextEntry(ZipEntry(PERSISTENT))
                persistentSize = persistentFile.inputStream().use { copyLimited(it, zip, persistentDigest, MAX_PERSISTENT_BYTES) }
                zip.closeEntry()
                persistentSha = hex(persistentDigest.digest())
            }
            val manifest = buildString {
                appendLine("version=1")
                appendLine("sha256=$toolsSha")
                appendLine("size=$toolsSize")
                if (persistentSha != null) appendLine("persistent_sha256=$persistentSha")
                appendLine("created=$created")
            }.toByteArray(Charsets.UTF_8)
            zip.putNextEntry(ZipEntry(MANIFEST))
            zip.write(manifest)
            zip.closeEntry()
        }
        return ExportInfo(toolsSha, toolsSize, persistentSha)
    }

    fun extract(input: InputStream, toolsTemp: File, persistentTemp: File): Extracted {
        toolsTemp.parentFile?.mkdirs()
        persistentTemp.parentFile?.mkdirs()
        toolsTemp.delete()
        persistentTemp.delete()
        var toolsSha: String? = null
        var toolsSize: Long? = null
        var persistentSha: String? = null
        var persistentSize: Long? = null
        var manifestText: String? = null
        val seen = HashSet<String>()
        var total = 0L
        try {
            ZipInputStream(input).use { zip ->
                while (true) {
                    val entry = zip.nextEntry ?: break
                    if (entry.isDirectory) continue
                    val name = entry.name.substringAfterLast('/')
                    if (!seen.add(name)) throw IOException("duplicate archive entry: $name")
                    if (seen.size > MAX_ENTRIES) throw IOException("too many archive entries")
                    val remaining = MAX_TOTAL_BYTES - total
                    if (entry.size > 0 && entry.size > remaining) throw IOException("archive too large")
                    when (name) {
                        MANIFEST -> {
                            if (entry.size > MAX_MANIFEST_BYTES) throw IOException("manifest too large")
                            val bytes = readLimited(zip, minOf(MAX_MANIFEST_BYTES, remaining))
                            total += bytes.size
                            if (total > MAX_TOTAL_BYTES) throw IOException("archive too large")
                            manifestText = String(bytes, Charsets.UTF_8)
                        }
                        TOOLS -> {
                            val digest = MessageDigest.getInstance("SHA-256")
                            val size = toolsTemp.outputStream().use { out ->
                                copyLimited(zip, out, digest, minOf(MAX_TOOLS_BYTES, remaining))
                            }
                            total += size
                            if (total > MAX_TOTAL_BYTES) throw IOException("archive too large")
                            toolsSha = hex(digest.digest())
                            toolsSize = size
                        }
                        PERSISTENT -> {
                            val digest = MessageDigest.getInstance("SHA-256")
                            val size = persistentTemp.outputStream().use { out ->
                                copyLimited(zip, out, digest, minOf(MAX_PERSISTENT_BYTES, remaining))
                            }
                            total += size
                            if (total > MAX_TOTAL_BYTES) throw IOException("archive too large")
                            persistentSha = hex(digest.digest())
                            persistentSize = size
                        }
                        else -> {
                            val skipped = copyLimited(zip, null, null, remaining)
                            total += skipped
                        }
                    }
                }
            }
            val text = manifestText ?: throw IOException("archive has no manifest.txt")
            val manifest = parseManifest(text)
            val sha = toolsSha ?: throw IOException("archive has no toolsfv-orig.bin")
            val size = toolsSize ?: throw IOException("archive has no toolsfv-orig.bin")
            if (size <= 0L || size % BLOCK != 0L) throw IOException("backup size is not 512-byte aligned")
            if (manifest.sha256 != sha) throw IOException("checksum mismatch")
            if (manifest.size != size) throw IOException("size mismatch")
            if (persistentSize != null) {
                if (persistentSize <= 0L || persistentSize % BLOCK != 0L) throw IOException("bad persistent backup size")
                val expected = manifest.persistentSha256 ?: throw IOException("manifest persistent checksum missing")
                if (expected != persistentSha) throw IOException("persistent checksum mismatch")
            } else if (manifest.persistentSha256 != null) {
                throw IOException("archive has no persistent-orig.bin")
            }
            return Extracted(manifest, sha, size, persistentSha, persistentSize)
        } catch (e: Exception) {
            toolsTemp.delete()
            persistentTemp.delete()
            throw e
        }
    }

    fun parseManifest(text: String): Manifest {
        val map = HashMap<String, String>()
        text.lineSequence().forEach { line ->
            val i = line.indexOf('=')
            if (i > 0) {
                val key = line.substring(0, i).trim()
                val value = line.substring(i + 1).trim()
                if (key.isNotEmpty() && map.put(key, value) != null) throw IOException("duplicate manifest key: $key")
            }
        }
        val version = map["version"]?.toIntOrNull() ?: throw IOException("manifest version missing")
        if (version != 1) throw IOException("unsupported backup version $version")
        val sha = map["sha256"]?.lowercase() ?: throw IOException("manifest checksum missing")
        if (!SHA_RE.matches(sha)) throw IOException("manifest checksum invalid")
        val size = map["size"]?.toLongOrNull() ?: throw IOException("manifest size missing")
        if (size <= 0L) throw IOException("manifest size invalid")
        val persistentSha = map["persistent_sha256"]?.lowercase()?.takeIf { it.isNotEmpty() }
        if (persistentSha != null && !SHA_RE.matches(persistentSha)) throw IOException("manifest persistent checksum invalid")
        val created = map["created"]?.let { raw ->
            raw.toLongOrNull()?.takeIf { it >= 0L } ?: throw IOException("manifest created invalid")
        } ?: 0L
        return Manifest(version, sha, size, persistentSha, created)
    }

    private fun readLimited(input: InputStream, max: Long): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(8 * 1024)
        var total = 0L
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            total += n
            if (total > max) throw IOException("entry too large")
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }

    private fun copyLimited(input: InputStream, out: OutputStream?, digest: MessageDigest?, max: Long): Long {
        val buf = ByteArray(64 * 1024)
        var total = 0L
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            total += n
            if (total > max) throw IOException("entry too large")
            digest?.update(buf, 0, n)
            out?.write(buf, 0, n)
        }
        return total
    }

    private fun hex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it.toInt() and 0xff) }
}
