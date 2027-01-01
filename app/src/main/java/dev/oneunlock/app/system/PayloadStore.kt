package dev.oneunlock.app.system

import android.annotation.SuppressLint
import android.content.Context
import dev.oneunlock.app.core.BuildResult
import dev.oneunlock.app.core.DonorProfile
import dev.oneunlock.app.core.FirmwareParser
import dev.oneunlock.app.core.PayloadBuilder
import java.io.File

class PayloadStore(context: Context) {
    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences("payload", Context.MODE_PRIVATE)
    private val dir = File(appContext.filesDir, "payloads").apply { mkdirs() }
    private val backupRoot = File(appContext.filesDir, "backup").apply { mkdirs() }

    init {
        migrateLegacyBackup()
    }

    data class SavedPayload(
        val file: File,
        val sha256: String,
        val size: Int,
        val profileId: String,
        val deviceModel: String,
        val donorBuild: String,
        val verified: Boolean,
        val loadPathVerified: Boolean,
        val loadPathDetail: String,
        val time: Long
    )

    val backupDir: String
        get() = backupRoot.absolutePath

    @SuppressLint("ApplySharedPref")
    fun saveBackupSha(sha: String) {
        prefs.edit().putString("backup_sha", sha.lowercase()).commit()
    }

    @SuppressLint("ApplySharedPref")
    fun saveBackupMeta(sha: String, size: Long, time: Long = System.currentTimeMillis()) {
        prefs.edit()
            .putString("backup_sha", sha.lowercase())
            .putLong("backup_size", size)
            .putLong("backup_time", time)
            .commit()
    }

    fun backupSha(): String = prefs.getString("backup_sha", "")?.lowercase().orEmpty()
    fun backupSize(): Long = prefs.getLong("backup_size", -1L)
    fun backupTime(): Long = prefs.getLong("backup_time", 0L)

    private fun migrateLegacyBackup() {
        val legacy = appContext.getExternalFilesDir(null)?.let { File(it, "backup") } ?: return
        if (!legacy.isDirectory) return
        for (name in listOf("toolsfv-orig.bin", "persistent-orig.bin")) {
            val src = File(legacy, name)
            val dst = File(backupRoot, name)
            if (src.isFile && !dst.exists()) {
                try {
                    src.copyTo(dst, overwrite = false)
                    if (dst.isFile && dst.length() == src.length()) src.delete()
                } catch (_: Exception) {
                }
            }
        }
    }

    fun save(
        result: BuildResult,
        profile: DonorProfile,
        deviceModel: String,
        loadPathVerified: Boolean,
        loadPathDetail: String,
        donorBuild: String?
    ): File {
        val safeName = result.outputName.replace(Regex("[^A-Za-z0-9._-]"), "_").ifBlank { "toolsfv-custom.bin" }
        val file = File(dir, safeName)
        val tmp = File(dir, "$safeName.tmp")
        tmp.writeBytes(result.output)
        if (!tmp.renameTo(file)) {
            tmp.copyTo(file, overwrite = true)
            tmp.delete()
        }
        prefs.edit()
            .putString("path", file.absolutePath)
            .putString("sha", result.sha256)
            .putInt("size", result.size)
            .putString("profileId", profile.id)
            .putString("deviceModel", deviceModel)
            .putString("donorBuild", donorBuild.orEmpty())
            .putBoolean("verified", result.verifiedExact)
            .putBoolean("loadPathVerified", loadPathVerified)
            .putString("loadPathDetail", loadPathDetail)
            .putLong("time", System.currentTimeMillis())
            .apply()
        return file
    }

    fun current(): SavedPayload? {
        val path = prefs.getString("path", null) ?: return null
        val file = File(path)
        if (!file.isFile) return null
        val root = try {
            dir.canonicalFile
        } catch (_: Exception) {
            return null
        }
        val canonical = try {
            file.canonicalFile
        } catch (_: Exception) {
            return null
        }
        if (!canonical.path.startsWith(root.path + File.separator)) return null
        if (file.length() !in 1..(4L * 1024 * 1024)) return null
        val sha = prefs.getString("sha", null) ?: return null
        val actual = try {
            PayloadBuilder.sha256Hex(file.readBytes())
        } catch (_: Exception) {
            return null
        }
        if (actual != sha) return null
        val storedSize = prefs.getInt("size", -1)
        if (storedSize != file.length().toInt()) return null
        val profileId = prefs.getString("profileId", "") ?: ""
        val deviceModel = prefs.getString("deviceModel", "") ?: ""
        val donorBuild = prefs.getString("donorBuild", "") ?: ""
        if (profileId == "generic") {
            if (donorBuild.isBlank()) return null
            val parsed = FirmwareParser.parse(donorBuild, deviceModel) ?: return null
            if (PayloadBuilder.genericDonorProblem(parsed, deviceModel) != null) return null
        }
        return SavedPayload(
            file = file,
            sha256 = sha,
            size = storedSize,
            profileId = profileId,
            deviceModel = deviceModel,
            donorBuild = donorBuild,
            verified = prefs.getBoolean("verified", false),
            loadPathVerified = prefs.getBoolean("loadPathVerified", false),
            loadPathDetail = prefs.getString("loadPathDetail", "") ?: "",
            time = prefs.getLong("time", 0L)
        )
    }

    fun clear() {
        prefs.edit().clear().apply()
    }
}
