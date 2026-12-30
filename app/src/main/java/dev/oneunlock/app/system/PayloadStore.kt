package dev.oneunlock.app.system

import android.content.Context
import dev.oneunlock.app.core.BuildResult
import dev.oneunlock.app.core.DonorProfile
import dev.oneunlock.app.core.PayloadBuilder
import java.io.File

class PayloadStore(context: Context) {
    private val prefs = context.getSharedPreferences("payload", Context.MODE_PRIVATE)
    private val dir = File(context.filesDir, "payloads").apply { mkdirs() }
    private val backupRoot = File(context.getExternalFilesDir(null) ?: context.filesDir, "backup").apply { mkdirs() }

    data class SavedPayload(
        val file: File,
        val sha256: String,
        val size: Int,
        val profileId: String,
        val displayName: String,
        val deviceModel: String,
        val verified: Boolean,
        val time: Long
    )

    val backupDir: String
        get() = backupRoot.absolutePath

    fun save(result: BuildResult, profile: DonorProfile, deviceModel: String): File {
        val file = File(dir, result.outputName)
        file.writeBytes(result.output)
        prefs.edit()
            .putString("path", file.absolutePath)
            .putString("sha", result.sha256)
            .putInt("size", result.size)
            .putString("profileId", profile.id)
            .putString("displayName", profile.displayName)
            .putString("deviceModel", deviceModel)
            .putBoolean("verified", result.verifiedExact)
            .putLong("time", System.currentTimeMillis())
            .apply()
        return file
    }

    fun current(): SavedPayload? {
        val path = prefs.getString("path", null) ?: return null
        val file = File(path)
        if (!file.isFile) return null
        val sha = prefs.getString("sha", null) ?: return null
        val actual = try {
            PayloadBuilder.sha256Hex(file.readBytes())
        } catch (_: Exception) {
            return null
        }
        if (actual != sha) return null
        return SavedPayload(
            file = file,
            sha256 = sha,
            size = prefs.getInt("size", file.length().toInt()),
            profileId = prefs.getString("profileId", "") ?: "",
            displayName = prefs.getString("displayName", "") ?: "",
            deviceModel = prefs.getString("deviceModel", "") ?: "",
            verified = prefs.getBoolean("verified", false),
            time = prefs.getLong("time", 0L)
        )
    }

    fun clear() {
        prefs.edit().clear().apply()
    }
}
