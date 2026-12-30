package dev.oneunlock.app.system

import dev.oneunlock.app.core.PayloadBuilder
import dev.oneunlock.app.core.PayloadException
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

object DonorDownloader {
    private const val MAX_BYTES = 64L * 1024 * 1024

    fun download(
        urls: List<String>,
        expectedSha256: String,
        expectedSize: Int?,
        destDir: File,
        onProgress: (Int) -> Unit
    ): File {
        if (urls.isEmpty()) throw PayloadException("No donor URL is configured for this profile.")
        var lastError = "no URL tried"
        for (url in urls) {
            val out = File(destDir, "donor_download.elf")
            try {
                val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 15_000
                    readTimeout = 30_000
                    instanceFollowRedirects = true
                    setRequestProperty("User-Agent", "OneUnlock/1.0")
                    setRequestProperty("Accept", "application/octet-stream, */*")
                }
                if (conn.responseCode != 200) {
                    lastError = "HTTP ${conn.responseCode} from $url"
                    conn.disconnect()
                    out.delete()
                    continue
                }
                val total = conn.contentLengthLong
                var read = 0L
                var lastPct = -1
                conn.inputStream.use { input ->
                    out.outputStream().use { output ->
                        val buf = ByteArray(64 * 1024)
                        while (true) {
                            val n = input.read(buf)
                            if (n < 0) break
                            output.write(buf, 0, n)
                            read += n
                            if (read > MAX_BYTES) throw PayloadException("Download exceeded 64 MiB; refusing.")
                            val pct = if (total > 0) ((read * 100) / total).toInt().coerceIn(0, 100) else -1
                            if (pct != lastPct) {
                                lastPct = pct
                                onProgress(pct)
                            }
                        }
                    }
                }
                conn.disconnect()
                if (expectedSize != null && out.length() != expectedSize.toLong()) {
                    lastError = "size ${out.length()} bytes does not match pinned $expectedSize from $url"
                    out.delete()
                    continue
                }
                val sha = PayloadBuilder.sha256Hex(out.readBytes())
                if (!sha.equals(expectedSha256, ignoreCase = true)) {
                    lastError = "sha256 $sha does not match pinned $expectedSha256 from $url"
                    out.delete()
                    continue
                }
                onProgress(100)
                return out
            } catch (e: Exception) {
                lastError = "${e.message ?: e.javaClass.simpleName} from $url"
                out.delete()
            }
        }
        throw PayloadException("Could not download the donor abl.elf.\n$lastError")
    }
}
