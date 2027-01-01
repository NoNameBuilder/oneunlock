package dev.oneunlock.app.system

import android.annotation.SuppressLint
import android.content.Context
import dev.oneunlock.app.core.PayloadBuilder
import dev.oneunlock.app.core.S23Builder
import dev.oneunlock.app.core.S23Images
import dev.oneunlock.app.core.S23Profile
import dev.oneunlock.app.core.S23Latch
import org.json.JSONObject
import java.io.File

object S23Partitions {
    data class Part(val name: String, val blocks: Int, val fileName: String)

    val all: List<Part> = listOf(
        Part("uefi", 1280, "uefi.img"),
        Part("toolsfv", 512, "toolsfv.img"),
        Part("uefivarstore", 128, "uefivarstore.img"),
        Part("persistent", 128, "persistent.img"),
        Part("devinfo", 1, "devinfo.img"),
        Part("misc", 256, "misc.img"),
        Part("param", 2560, "param.img"),
        Part("abl", 1024, "abl.img"),
        Part("logfs", 16384, "logfs.img")
    )

    fun byName(name: String): Part? = all.firstOrNull { it.name == name }
}

class S23Store(context: Context) {
    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences("s23", Context.MODE_PRIVATE)
    private val root = File(appContext.filesDir, "s23")
    val outDir = File(root, "out").apply { mkdirs() }
    val backupDir = File(root, "backup").apply { mkdirs() }
    val tempDir = File(root, "tmp").apply { mkdirs() }

    data class SavedS23(
        val model: String,
        val uefiBuild: String,
        val ablBuild: String,
        val uefi5m: File,
        val toolsMin: File,
        val toolsFull: File,
        val uefi5mSha256: String,
        val toolsMinSha256: String,
        val toolsFullSha256: String,
        val time: Long
    )

    private data class CurrentCache(
        val model: String,
        val uefiPath: String,
        val minPath: String,
        val fullPath: String,
        val uefiSha: String,
        val minSha: String,
        val fullSha: String,
        val uefiLen: Long,
        val uefiMod: Long,
        val minLen: Long,
        val minMod: Long,
        val fullLen: Long,
        val fullMod: Long,
        val saved: SavedS23
    )

    @Volatile
    private var currentCache: CurrentCache? = null

    private fun moveAtomic(tmp: File, target: File) {
        if (tmp.renameTo(target)) return
        tmp.copyTo(target, overwrite = true)
        tmp.delete()
    }

    private fun writeAtomic(target: File, bytes: ByteArray) {
        target.parentFile?.mkdirs()
        val tmp = File(target.parentFile, target.name + ".tmp")
        tmp.writeBytes(bytes)
        moveAtomic(tmp, target)
    }

    @SuppressLint("ApplySharedPref")
    fun saveImages(model: String, profile: S23Profile, images: S23Images): SavedS23 {
        val oldModel = prefs.getString("model", null)
        val sameModel = oldModel != null && oldModel.equals(model, ignoreCase = true)
        if (oldModel != null && !sameModel) {
            clearBackup()
        }
        val uefiFile = File(outDir, "uefi_${profile.uefiBuild.lowercase()}_5m.img")
        val minFile = File(outDir, "toolsfv_${profile.model.lowercase()}_min.bin")
        val fullFile = File(outDir, "toolsfv_${profile.model.lowercase()}_full.bin")
        writeAtomic(uefiFile, images.uefi5m)
        writeAtomic(minFile, images.toolsMin)
        writeAtomic(fullFile, images.toolsFull)
        val uefiSha = PayloadBuilder.sha256Hex(images.uefi5m)
        val minSha = PayloadBuilder.sha256Hex(images.toolsMin)
        val fullSha = PayloadBuilder.sha256Hex(images.toolsFull)
        val now = System.currentTimeMillis()
        val editor = prefs.edit()
            .putString("model", profile.model)
            .putString("uefi_build", profile.uefiBuild)
            .putString("abl_build", profile.ablBuild)
            .putString("uefi_path", uefiFile.absolutePath)
            .putString("min_path", minFile.absolutePath)
            .putString("full_path", fullFile.absolutePath)
            .putString("uefi_sha", uefiSha)
            .putString("min_sha", minSha)
            .putString("full_sha", fullSha)
            .putLong("time", now)
        if (!sameModel) {
            editor.remove("latch_installed").remove("varstore_sha").remove("varstore_path")
        }
        editor.commit()
        val saved = SavedS23(profile.model, profile.uefiBuild, profile.ablBuild, uefiFile, minFile, fullFile, uefiSha, minSha, fullSha, now)
        currentCache = CurrentCache(
            profile.model, uefiFile.absolutePath, minFile.absolutePath, fullFile.absolutePath,
            uefiSha, minSha, fullSha,
            uefiFile.length(), uefiFile.lastModified(),
            minFile.length(), minFile.lastModified(),
            fullFile.length(), fullFile.lastModified(),
            saved
        )
        return saved
    }

    @Synchronized
    fun current(requireModel: String? = null): SavedS23? {
        val model = prefs.getString("model", null) ?: return null
        if (requireModel != null && !model.equals(requireModel, ignoreCase = true)) return null
        val profile = S23Builder.profileFor(model) ?: return null
        val uefiPath = prefs.getString("uefi_path", "") ?: ""
        val minPath = prefs.getString("min_path", "") ?: ""
        val fullPath = prefs.getString("full_path", "") ?: ""
        val uefiFile = File(uefiPath)
        val minFile = File(minPath)
        val fullFile = File(fullPath)
        if (!uefiFile.isFile || !minFile.isFile || !fullFile.isFile) return null
        val uefiLen = uefiFile.length()
        val minLen = minFile.length()
        val fullLen = fullFile.length()
        if (uefiLen != 0x500000L || minLen <= 0 || fullLen <= 0) return null
        val uefiSha = prefs.getString("uefi_sha", "") ?: ""
        val minSha = prefs.getString("min_sha", "") ?: ""
        val fullSha = prefs.getString("full_sha", "") ?: ""
        if (!uefiSha.equals(profile.uefi5mSha256, true) || !minSha.equals(profile.toolsMinSha256, true) || !fullSha.equals(profile.toolsFullSha256, true)) return null
        val uefiMod = uefiFile.lastModified()
        val minMod = minFile.lastModified()
        val fullMod = fullFile.lastModified()
        val cached = currentCache
        if (cached != null &&
            cached.model == model && cached.uefiPath == uefiPath && cached.minPath == minPath && cached.fullPath == fullPath &&
            cached.uefiSha == uefiSha && cached.minSha == minSha && cached.fullSha == fullSha &&
            cached.uefiLen == uefiLen && cached.uefiMod == uefiMod &&
            cached.minLen == minLen && cached.minMod == minMod &&
            cached.fullLen == fullLen && cached.fullMod == fullMod
        ) {
            return cached.saved
        }
        val actualUefi = try { PayloadBuilder.sha256Hex(uefiFile.readBytes()) } catch (_: Exception) { currentCache = null; return null }
        val actualMin = try { PayloadBuilder.sha256Hex(minFile.readBytes()) } catch (_: Exception) { currentCache = null; return null }
        val actualFull = try { PayloadBuilder.sha256Hex(fullFile.readBytes()) } catch (_: Exception) { currentCache = null; return null }
        if (actualUefi != uefiSha || actualMin != minSha || actualFull != fullSha) {
            currentCache = null
            return null
        }
        val saved = SavedS23(
            model = model,
            uefiBuild = prefs.getString("uefi_build", profile.uefiBuild) ?: profile.uefiBuild,
            ablBuild = prefs.getString("abl_build", profile.ablBuild) ?: profile.ablBuild,
            uefi5m = uefiFile,
            toolsMin = minFile,
            toolsFull = fullFile,
            uefi5mSha256 = uefiSha,
            toolsMinSha256 = minSha,
            toolsFullSha256 = fullSha,
            time = prefs.getLong("time", 0L)
        )
        currentCache = CurrentCache(
            model, uefiPath, minPath, fullPath, uefiSha, minSha, fullSha,
            uefiLen, uefiMod, minLen, minMod, fullLen, fullMod, saved
        )
        return saved
    }

    @SuppressLint("ApplySharedPref")
    fun clearImages() {
        prefs.edit()
            .remove("model").remove("uefi_build").remove("abl_build")
            .remove("uefi_path").remove("min_path").remove("full_path")
            .remove("uefi_sha").remove("min_sha").remove("full_sha")
            .remove("varstore_sha").remove("varstore_path")
            .remove("latch_installed")
            .commit()
        currentCache = null
        outDir.listFiles()?.forEach { it.delete() }
    }

    fun saveVarstorePatched(bytes: ByteArray): File {
        val file = File(outDir, "uefivarstore_linuxloader.img")
        writeAtomic(file, bytes)
        prefs.edit()
            .putString("varstore_path", file.absolutePath)
            .putString("varstore_sha", PayloadBuilder.sha256Hex(bytes))
            .apply()
        return file
    }

    fun patchedVarstore(): File? {
        val path = prefs.getString("varstore_path", null) ?: return null
        val sha = prefs.getString("varstore_sha", null) ?: return null
        val file = File(path)
        if (!file.isFile || file.length() != 0x80000L) return null
        val actual = try { PayloadBuilder.sha256Hex(file.readBytes()) } catch (_: Exception) { return null }
        return if (actual == sha) file else null
    }


    fun buildPatchedVarstoreFromBackup(): File {
        val origFile = File(backupDir, "uefivarstore.img")
        if (!origFile.isFile || origFile.length() != 0x80000L) throw java.io.IOException("S23 uefivarstore backup is missing or the wrong size.")
        val patched = dev.oneunlock.app.core.S23Builder.patchVarstore(origFile.readBytes())
        return saveVarstorePatched(patched)
    }

    fun buildKparamBlockFromBackup(): File {
        val param = File(backupDir, "param.img")
        if (!param.isFile || param.length() != S23Latch.PARAM_BYTES.toLong()) throw java.io.IOException("S23 param backup is missing or the wrong size.")
        val off = 2304 * 4096
        val block = param.readBytes().copyOfRange(off, off + 4096)
        val magic = String(block, 0, 4, Charsets.US_ASCII)
        if (magic == "DLOW") {
            block[0] = 'D'.code.toByte()
            block[1] = 'M'.code.toByte()
            block[2] = 'I'.code.toByte()
            block[3] = 'D'.code.toByte()
        } else if (magic != "DMID") {
            throw java.io.IOException("S23 Kparam magic is not DLOW or DMID.")
        }
        val file = File(outDir, "param_kparam.bin")
        writeAtomic(file, block)
        return file
    }

    fun clearPatchedVarstore() {
        val path = prefs.getString("varstore_path", null)
        if (path != null) try { File(path).delete() } catch (_: Exception) {}
        prefs.edit().remove("varstore_path").remove("varstore_sha").apply()
    }

    data class BackupPart(val sha256: String, val size: Long, val blocks: Int)

    @SuppressLint("ApplySharedPref")
    fun saveBackupManifest(parts: Map<String, BackupPart>, created: Long = System.currentTimeMillis()) {
        val obj = JSONObject()
        obj.put("version", 1)
        obj.put("created", created)
        val p = JSONObject()
        for ((name, part) in parts) {
            val o = JSONObject()
            o.put("sha256", part.sha256)
            o.put("size", part.size)
            o.put("blocks", part.blocks)
            p.put(name, o)
        }
        obj.put("parts", p)
        prefs.edit().putString("backup_manifest", obj.toString()).commit()
    }

    fun backupManifest(): Map<String, BackupPart> {
        val raw = prefs.getString("backup_manifest", null) ?: return emptyMap()
        return try {
            val obj = JSONObject(raw)
            if (obj.optInt("version", 0) != 1) return emptyMap()
            val p = obj.getJSONObject("parts")
            val out = LinkedHashMap<String, BackupPart>()
            for (key in p.keys()) {
                val o = p.getJSONObject(key)
                val sha = o.getString("sha256")
                if (!Regex("^[0-9a-f]{64}$").matches(sha)) return emptyMap()
                out[key] = BackupPart(sha, o.getLong("size"), o.getInt("blocks"))
            }
            out
        } catch (_: Exception) {
            emptyMap()
        }
    }

    @SuppressLint("ApplySharedPref")
    fun clearBackup() {
        backupDir.listFiles()?.forEach { it.deleteRecursively() }
        prefs.edit().remove("backup_manifest").remove("latch_installed").commit()
    }

    fun latchInstalled(): Boolean = prefs.getBoolean("latch_installed", false)
    @SuppressLint("ApplySharedPref")
    fun setLatchInstalled(value: Boolean) {
        prefs.edit().putBoolean("latch_installed", value).commit()
    }
}
