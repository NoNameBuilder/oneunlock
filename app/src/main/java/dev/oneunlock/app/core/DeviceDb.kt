package dev.oneunlock.app.core

import org.json.JSONObject

data class DeviceInfo(
    val rawModel: String = "",
    val model: String = "",
    val marketName: String = "",
    val brand: String = "",
    val manufacturer: String = "",
    val build: String = "",
    val androidVersion: String = "",
    val oneUiVersion: String = "",
    val bootloader: String = "",
    val soc: String = "",
    val flashLocked: String = "",
    val verifiedBootState: String = "",
    val vbmetaDeviceState: String = "",
    val ulcnt: String = "",
    val warrantyBit: String = "",
    val batteryPercent: Int = -1,
    val batteryTempC: Int = -1,
    val charging: Boolean = false,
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
    val firmware: FirmwareInfo?
        get() = FirmwareParser.parse(build, model)
    val binaryBit: Int?
        get() = firmware?.binary

    companion object {
        fun parseBinaryBit(build: String, model: String): Int? = FirmwareParser.parse(build, model)?.binary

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
    val profileId: String?
)

data class ScannedBuild(
    val build: String,
    val model: String,
    val result: String
)

class DeviceDb(
    val version: Int,
    val profiles: Map<String, DonorProfile>,
    val models: Map<String, DeviceModel>,
    val scannedBuilds: Map<String, ScannedBuild>
) {
    fun model(code: String): DeviceModel? = models[code]
    fun profile(id: String?): DonorProfile? = if (id == null) null else profiles[id]
    fun scan(build: String): ScannedBuild? = scannedBuilds[build.trim().uppercase()]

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
                    alignBytes = o.optInt("alignBytes", 512),
                    maxSupportedBinary = optInt("maxSupportedBinary"),
                    easierDowngradeMaxBinary = optInt("easierDowngradeMaxBinary"),
                    partitionSizeBytes = if (o.isNull("partitionSizeBytes")) null else o.getLong("partitionSizeBytes")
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
                    profileId = if (o.isNull("profileId")) null else o.getString("profileId")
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
                    result = o.optString("result", "")
                )
            }
            return DeviceDb(
                version = root.optInt("version", 2),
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
                "Not a Samsung phone",
                "This unlock only works on Qualcomm Samsung Galaxy phones.",
                null, false, false, false
            )
        }
        if (device.isUnlocked) {
            return Verdict(
                VerdictLevel.UNLOCKED, "UNLOCKED",
                "Bootloader already unlocked",
                "No unlock needed. Leave toolsfv untouched and never flash a Samsung BL file.",
                null, false, false, false
            )
        }
        val model = db.model(device.model)
            ?: return Verdict(
                VerdictLevel.UNIVERSAL, "UNIVERSAL MODE",
                device.model.ifBlank { "Unknown model" },
                "Not in the compatibility database. Universal mode can build from a One UI 7 BL package for this exact model, at your own risk.",
                null, true, true, true
            )

        if (model.vendor != "qualcomm") {
            return Verdict(
                VerdictLevel.NOT_APPLICABLE, "NOT APPLICABLE",
                "${model.name} · not supported",
                "Uses ${model.soc}. Exynos phones have no Qualcomm toolsfv boot stage.",
                null, false, false, false
            )
        }

        val scan = db.scan(device.build)
        if (scan?.result == "PATCHED") {
            return Verdict(
                VerdictLevel.PATCHED, "PATCHED",
                "This build is patched",
                "${device.build} closes CVE-2026-25302. Do not write anything.",
                null, false, false, false
            )
        }
        if (scan?.result == "NO-LOAD-PATH") {
            return Verdict(
                VerdictLevel.RULED_OUT, "RULED OUT",
                "${model.name} · ruled out",
                "The stock bootloader of ${device.build} has no toolsfv load path.",
                null, false, false, false
            )
        }

        val profile = db.profile(model.profileId)
        val bit = device.binaryBit
        if (profile?.maxSupportedBinary != null) {
            val bitLabel = device.firmware?.binaryLabel ?: bit?.toString() ?: "?"
            if (bit != null && bit > profile.maxSupportedBinary) {
                return Verdict(
                    VerdictLevel.PATCHED, "PATCHED",
                    "Binary $bitLabel is closed",
                    "Newer bootloader binaries refuse the toolsfv firmware volume.",
                    null, false, false, false
                )
            }
            if (bit == null) {
                return Verdict(
                    VerdictLevel.CANDIDATE, "UNKNOWN BUILD",
                    "${model.name} · build not recognized",
                    "Could not read a binary version from ${device.build.ifBlank { "the build number" }}. Expert mode.",
                    profile.id, true, true, true
                )
            }
            if (profile.easierDowngradeMaxBinary != null && bit <= profile.easierDowngradeMaxBinary) {
                return Verdict(
                    VerdictLevel.DOWNGRADE_PATH, "EASIER PATH",
                    "Binary $bitLabel can unlock the normal way",
                    "Flash a One UI 7 firmware and unlock with OEM unlocking instead.",
                    profile.id, true, true, false
                )
            }
            return Verdict(
                VerdictLevel.SUPPORTED, "CONFIRMED",
                "${model.name} · supported",
                "Confirmed on hardware. Donor required: ${profile.donorBuild ?: "One UI 7 ABL"}.",
                profile.id, true, true, false
            )
        }

        return when (model.tier) {
            "ruled_out" -> Verdict(
                VerdictLevel.RULED_OUT, "RULED OUT",
                "${model.name} · ruled out",
                "The stock bootloader has no toolsfv load path.",
                null, false, false, false
            )
            "no_donor" -> Verdict(
                VerdictLevel.NO_DONOR, "NO DONOR LOADER",
                "${model.name} · no One UI 7 bootloader",
                "Shipped on One UI 8.5, so no older bootloader with the unlock screen exists.",
                null, false, false, false
            )
            "confirmed" -> {
                if (scan?.result == "UNPATCHED") {
                    return Verdict(
                        VerdictLevel.SUPPORTED, "CONFIRMED",
                        "${model.name} · supported",
                        "Confirmed on hardware. Donor required: ${profile?.donorBuild ?: "One UI 7 ABL"}.",
                        model.profileId, true, true, false
                    )
                }
                Verdict(
                    VerdictLevel.CANDIDATE, "UNVERIFIED BUILD",
                    "${model.name} · build not scanned",
                    "Confirmed on other builds; ${device.build.ifBlank { "your build" }} has not been scanned. Expert mode.",
                    model.profileId, true, true, true
                )
            }
            "candidate_high", "candidate_likely" -> {
                val label = if (model.tier == "candidate_high") "HIGH CONFIDENCE CANDIDATE" else "LIKELY CANDIDATE"
                val summary = if (scan?.result == "UNPATCHED") {
                    "Your build ${device.build} scanned UNPATCHED. Expert mode."
                } else {
                    "Older builds scanned UNPATCHED; newer builds may be patched. Expert mode."
                }
                Verdict(
                    VerdictLevel.CANDIDATE, label,
                    "${model.name} · not confirmed on hardware",
                    summary,
                    null, true, true, true
                )
            }
            else -> Verdict(
                VerdictLevel.UNKNOWN, "UNSUPPORTED",
                "${model.name} · unsupported",
                "No route is known for this model.",
                null, false, false, false
            )
        }
    }
}
