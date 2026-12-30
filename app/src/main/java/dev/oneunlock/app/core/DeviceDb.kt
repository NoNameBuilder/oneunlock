package dev.oneunlock.app.core

import org.json.JSONObject

data class DeviceInfo(
    val rawModel: String = "",
    val model: String = "",
    val codename: String = "",
    val brand: String = "",
    val manufacturer: String = "",
    val build: String = "",
    val displayId: String = "",
    val androidVersion: String = "",
    val oneUiVersion: String = "",
    val securityPatch: String = "",
    val bootloader: String = "",
    val soc: String = "",
    val hardware: String = "",
    val flashLocked: String = "",
    val verifiedBootState: String = "",
    val vbmetaDeviceState: String = "",
    val ulcnt: String = "",
    val warrantyBit: String = "",
    val otherLocked: String = "",
    val oemUnlockSupported: String = "",
    val batteryPercent: Int = -1,
    val isRooted: Boolean = false,
    val toolsfvExists: Boolean = false,
    val toolsfvPath: String = "/dev/block/by-name/toolsfv",
    val toolsfvSizeBytes: Long = -1,
    val persistentOemByte: String? = null,
    val otaPending: Boolean = false
) {
    val isSamsung: Boolean
        get() = brand.contains("samsung", true) || manufacturer.contains("samsung", true) || model.startsWith("SM-")
    val isUnlocked: Boolean
        get() = flashLocked == "0" ||
            verifiedBootState.equals("orange", true) ||
            verifiedBootState.equals("yellow", true) ||
            verifiedBootState.equals("red", true) ||
            vbmetaDeviceState.equals("unlocked", true)
    val binaryBit: Int?
        get() = parseBinaryBit(build, model)

    companion object {
        fun parseBinaryBit(build: String, model: String): Int? {
            val code = model.removePrefix("SM-")
            if (code.isEmpty() || !build.startsWith(code)) return null
            val idx = code.length + 3
            if (idx >= build.length) return null
            val c = build[idx]
            return if (c.isDigit()) c.digitToInt() else null
        }

        fun formatOneUi(raw: String): String {
            val v = raw.trim().toIntOrNull() ?: return raw.trim()
            if (v < 1000) return raw.trim()
            val major = v / 10000
            val minor = (v % 10000) / 100
            return if (minor == 0) "$major.0" else "$major.$minor"
        }
    }
}

data class DeviceModel(
    val code: String,
    val name: String,
    val series: String,
    val soc: String,
    val vendor: String,
    val tier: String,
    val profileId: String?,
    val note: String,
    val autoProfileId: String? = null
)

data class ScannedBuild(
    val build: String,
    val model: String,
    val uefi: String,
    val abl: String,
    val result: String,
    val note: String
)

class DeviceDb(
    val version: Int,
    val updated: String,
    val sources: List<String>,
    val profiles: Map<String, DonorProfile>,
    val models: Map<String, DeviceModel>,
    val scannedBuilds: Map<String, ScannedBuild>
) {
    fun model(code: String): DeviceModel? = models[code]
    fun profile(id: String?): DonorProfile? = if (id == null) null else profiles[id]
    fun scan(build: String): ScannedBuild? = scannedBuilds[build]
    fun seriesList(): List<String> = listOf("S23", "S24", "S25", "S26", "Z")

    companion object {
        fun parse(json: String): DeviceDb {
            val root = JSONObject(json)
            val profiles = LinkedHashMap<String, DonorProfile>()
            val pArr = root.getJSONArray("profiles")
            for (i in 0 until pArr.length()) {
                val o = pArr.getJSONObject(i)
                fun optStr(k: String): String? = if (o.isNull(k)) null else o.getString(k)
                fun optInt(k: String): Int? = if (o.isNull(k)) null else o.getInt(k)
                val p = DonorProfile(
                    id = o.getString("id"),
                    displayName = o.getString("displayName"),
                    model = optStr("model"),
                    donorBuild = optStr("donorBuild"),
                    ablSha256 = optStr("ablSha256"),
                    ablSize = optInt("ablSize"),
                    volOffset = o.optInt("volOffset", 0x1000),
                    volLength = optInt("volLength"),
                    volSha256 = optStr("volSha256"),
                    outputName = o.getString("outputName"),
                    outputSize = optInt("outputSize"),
                    outputSha256 = optStr("outputSha256"),
                    freshGuid = optStr("freshGuid"),
                    verified = o.optBoolean("verified", false),
                    note = o.optString("note", ""),
                    alignBytes = o.optInt("alignBytes", 512),
                    donorUrl = if (o.isNull("donorUrl")) null else o.getString("donorUrl"),
                    donorUrlFallback = if (o.isNull("donorUrlFallback")) null else o.getString("donorUrlFallback")
                )
                profiles[p.id] = p
            }
            val models = LinkedHashMap<String, DeviceModel>()
            val mArr = root.getJSONArray("models")
            for (i in 0 until mArr.length()) {
                val o = mArr.getJSONObject(i)
                val m = DeviceModel(
                    code = o.getString("code"),
                    name = o.getString("name"),
                    series = o.getString("series"),
                    soc = o.getString("soc"),
                    vendor = o.getString("vendor"),
                    tier = o.getString("tier"),
                    profileId = if (o.isNull("profileId")) null else o.getString("profileId"),
                    note = o.optString("note", ""),
                    autoProfileId = if (o.isNull("autoProfileId")) null else o.getString("autoProfileId")
                )
                models[m.code] = m
            }
            val scans = LinkedHashMap<String, ScannedBuild>()
            val sObj = root.getJSONObject("scannedBuilds")
            for (k in sObj.keys()) {
                val o = sObj.getJSONObject(k)
                scans[k] = ScannedBuild(
                    build = k,
                    model = o.optString("model", ""),
                    uefi = o.optString("uefi", ""),
                    abl = o.optString("abl", ""),
                    result = o.optString("result", ""),
                    note = o.optString("note", "")
                )
            }
            val sources = ArrayList<String>()
            val srcArr = root.optJSONArray("sources")
            if (srcArr != null) for (i in 0 until srcArr.length()) sources.add(srcArr.getString(i))
            return DeviceDb(
                version = root.optInt("version", 1),
                updated = root.optString("updated", ""),
                sources = sources,
                profiles = profiles,
                models = models,
                scannedBuilds = scans
            )
        }
    }
}

enum class VerdictLevel {
    UNLOCKED, SUPPORTED, CANDIDATE, UNIVERSAL, DOWNGRADE_PATH, PATCHED, RULED_OUT, NOT_APPLICABLE, NO_DONOR, UNKNOWN, NOT_SAMSUNG
}

data class Verdict(
    val level: VerdictLevel,
    val badge: String,
    val title: String,
    val summary: String,
    val detail: String,
    val profileId: String?,
    val canBuildPayload: Boolean,
    val canWrite: Boolean,
    val expertMode: Boolean
)

object VerdictEngine {

    fun evaluate(device: DeviceInfo, db: DeviceDb): Verdict {
        if (!device.isSamsung) {
            return Verdict(
                VerdictLevel.NOT_SAMSUNG, "NOT SAMSUNG",
                "This is not a Samsung phone",
                "The toolsfv boot-chain route only exists on Qualcomm Samsung devices.",
                "Detected ${device.manufacturer.ifBlank { "unknown" }} ${device.rawModel}.",
                null, false, false, false
            )
        }
        if (device.isUnlocked) {
            val detail = buildString {
                append("flash.locked=${device.flashLocked.ifBlank { "?" }}, verifiedbootstate=${device.verifiedBootState.ifBlank { "?" }}, ")
                append("vbmeta.device_state=${device.vbmetaDeviceState.ifBlank { "?" }}, ulcnt=${device.ulcnt.ifBlank { "?" }}")
                if (device.bootloader.isNotBlank()) append(", loader=${device.bootloader}")
            }
            return Verdict(
                VerdictLevel.UNLOCKED, "UNLOCKED",
                "Bootloader is already unlocked",
                "No unlock is needed. Keep the toolsfv partition untouched and never flash a Samsung BL file.",
                detail, null, false, false, false
            )
        }
        val model = db.model(device.model)
            ?: return Verdict(
                VerdictLevel.UNIVERSAL, "UNIVERSAL MODE",
                "Model ${device.model.ifBlank { "(unknown)" }} is not in the database",
                "Universal mode: if this Qualcomm Samsung has the toolsfv boot path, you can build a payload from a One UI 7 abl.elf for this exact model and write it at your own risk.",
                buildString {
                    append("Model: ${device.model}\nBuild: ${device.build}\nSoC: ${device.soc}\n")
                    append("No offline scan exists for this model. Confirm the stock bootloader has the QuestLoadDebugToolsFv path before writing.")
                },
                null, true, true, true
            )

        if (model.vendor != "qualcomm") {
            return Verdict(
                VerdictLevel.NOT_APPLICABLE, "NOT APPLICABLE",
                "${model.name} (${model.code}) has no toolsfv path",
                "This variant uses ${model.soc}. Exynos/MediaTek phones have no Qualcomm QcomBds / toolsfv boot stage, so this method cannot work on it.",
                model.note, null, false, false, false
            )
        }

        val scan = db.scan(device.build)

        // Confirmed SM-S928B profile: use the documented binary-version gate.
        if (model.profileId == "s24u_byh2") {
            if (scan != null && scan.result == "PATCHED") {
                return patchedVerdict(device, scan)
            }
            val bit = device.binaryBit
            if (bit != null && bit >= 7) {
                return Verdict(
                    VerdictLevel.PATCHED, "CLOSED · BIT $bit",
                    "Binary $bit: the toolsfv route is closed on this build",
                    "The s24u-unlock guide marks binary 7 and newer as closed: the stock boot code refuses the non-ELF firmware volume.",
                    "Build: ${device.build} (binary $bit). Do not write anything; no OTA or downgrade has been shown to reopen it.",
                    null, false, false, false
                )
            }
            if (bit != null && bit <= 4) {
                return Verdict(
                    VerdictLevel.DOWNGRADE_PATH, "EASIER PATH",
                    "Binary $bit can still go down to One UI 7",
                    "You do not need the toolsfv route. Flash a One UI 7 firmware with Odin/odin4 and unlock Samsung's own way (OEM unlocking in Developer options).",
                    "Build: ${device.build} (binary $bit).\nThe toolsfv method still works in principle, but the normal One UI 7 unlock is simpler.",
                    model.profileId, true, true, false
                )
            }
            return Verdict(
                VerdictLevel.SUPPORTED, "CONFIRMED",
                "${model.name} (${model.code}) · supported",
                "Confirmed on hardware with the One UI 7 S928BXXS4BYH2 bootloader in toolsfv. Binary ${bit ?: "5/6"} is in the working range.",
                buildString {
                    append(model.note)
                    if (scan != null && scan.note.isNotBlank()) append("\nScan: ${scan.note}")
                    append("\nDonor required: S928BXXS4BYH2 abl.elf (from Samsung's BL_S928BXXS4BYH2 package).")
                },
                model.profileId, true, true, false
            )
        }

        // Other confirmed profiles (Fold 6) and candidate models rely on scan data.
        if (scan != null) {
            when (scan.result) {
                "PATCHED" -> return patchedVerdict(device, scan)
                "NO-LOAD-PATH" -> return Verdict(
                    VerdictLevel.RULED_OUT, "RULED OUT",
                    "No toolsfv load path on ${device.build}",
                    "The stock uefi.elf of this build has no QuestLoadDebugToolsFv path. This route is closed.",
                    scan.note.ifBlank { "Offline scan: uefi.elf=${scan.uefi}, abl.elf=${scan.abl}." },
                    null, false, false, false
                )
            }
        }

        when (model.tier) {
            "ruled_out" -> return Verdict(
                VerdictLevel.RULED_OUT, "RULED OUT",
                "${model.name} (${model.code}) cannot use this route",
                "Offline scans of the S23 family's stock bootloader return NO-LOAD-PATH: there is no toolsfv debug-FV load path to abuse.",
                model.note, null, false, false, false
            )
            "no_donor" -> return Verdict(
                VerdictLevel.NO_DONOR, "NO DONOR LOADER",
                "${model.name} (${model.code}) has no One UI 7 bootloader",
                "The S26 series shipped on One UI 8.5. The method needs an older Samsung bootloader that still has the unlock screen; none ever existed for this model.",
                model.note, null, false, false, false
            )
            "confirmed" -> {
                if (scan != null && scan.result == "UNPATCHED") {
                    val profile = db.profile(model.profileId)
                    return Verdict(
                        VerdictLevel.SUPPORTED, "CONFIRMED",
                        "${model.name} (${model.code}) · supported",
                        "Confirmed on hardware. This build is UNPATCHED with the debug-FV load path present.",
                        buildString {
                            append(model.note)
                            if (scan.note.isNotBlank()) append("\nScan: ${scan.note}")
                            if (profile != null) append("\nDonor required: ${profile.donorBuild ?: "One UI 7 ABL"} (${profile.displayName}).")
                        },
                        model.profileId, true, true, false
                    )
                }
                return Verdict(
                    VerdictLevel.CANDIDATE, "UNVERIFIED BUILD",
                    "${model.name} (${model.code}) · build not in scan table",
                    "This model is confirmed on hardware on other builds, but ${device.build.ifBlank { "your build" }} has not been scanned. Expert mode only.",
                    model.note, model.profileId, true, true, true
                )
            }
            "candidate_high", "candidate_likely" -> {
                val label = if (model.tier == "candidate_high") "HIGH CONFIDENCE CANDIDATE" else "LIKELY CANDIDATE"
                val scanText = if (scan != null && scan.result == "UNPATCHED")
                    "Your exact build ${device.build} scanned UNPATCHED with the debug-FV path present."
                else
                    "Your build ${device.build.ifBlank { "(unknown)" }} has not been scanned; older builds of this model are UNPATCHED, late-2026 builds are PATCHED."
                return Verdict(
                    VerdictLevel.CANDIDATE, label,
                    "${model.name} (${model.code}) · not confirmed on hardware",
                    "$scanText Expert mode lets you build and write a payload from a One UI 7 ABL for this exact model, at your own risk.",
                    model.note, null, true, true, true
                )
            }
        }
        return Verdict(
            VerdictLevel.UNKNOWN, "UNSUPPORTED",
            "${model.name} (${model.code}) is not supported",
            "No route is known for this model and firmware.",
            model.note, null, false, false, false
        )
    }

    private fun patchedVerdict(device: DeviceInfo, scan: ScannedBuild): Verdict = Verdict(
        VerdictLevel.PATCHED, "PATCHED",
        "${device.build} is patched",
        "This build's boot code refuses the non-ELF toolsfv firmware volume (CVE-2026-25302 is closed). Do not write anything.",
        scan.note.ifBlank { "Offline scan: uefi.elf=${scan.uefi}, abl.elf=${scan.abl}." },
        null, false, false, false
    )
}
