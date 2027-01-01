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
    val securityPatch: String = "",
    val securityPatchVendor: String = "",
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
    val persistentPath: String? = null,
    val otaPending: Boolean = false,
    val buildTags: String = "",
    val buildType: String = "",
    val fingerprint: String = "",
    val verityMode: String = ""
) {
    val isSamsung: Boolean
        get() = brand.contains("samsung", true) || manufacturer.contains("samsung", true) || model.startsWith("SM-")
    val isUnlocked: Boolean
        get() = flashLocked == "0" ||
            verifiedBootState.equals("orange", true) ||
            vbmetaDeviceState.equals("unlocked", true)
    val firmware: FirmwareInfo?
        get() = FirmwareParser.parse(build, model)
    val binaryBit: Int?
        get() = firmware?.binary
    val bootloaderMatchesBuild: Boolean
        get() {
            val b = build.trim().uppercase()
            val bl = bootloader.trim().uppercase()
            if (b.isBlank() || bl.isBlank()) return false
            val fw = firmware ?: return false
            return bl == fw.pda
        }
    val firmwareStatus: FirmwareStatus
        get() {
            if (isUnlocked) return FirmwareStatus.UNLOCKED
            val tags = buildTags.trim()
            val type = buildType.trim()
            val fp = fingerprint.trim()
            val verity = verityMode.trim()
            if (tags.isNotEmpty() && !tags.equals("release-keys", ignoreCase = true)) return FirmwareStatus.CUSTOM
            if (type.isNotEmpty() && !type.equals("user", ignoreCase = true)) return FirmwareStatus.CUSTOM
            if (fp.isNotEmpty() && !(fp.startsWith("samsung/", ignoreCase = true) && fp.contains("release-keys", ignoreCase = true))) {
                return FirmwareStatus.CUSTOM
            }
            if (verity.isNotEmpty() && !verity.equals("enforcing", ignoreCase = true)) return FirmwareStatus.CUSTOM
            if (verifiedBootState.isNotBlank() && !verifiedBootState.equals("green", ignoreCase = true)) return FirmwareStatus.CUSTOM
            if (flashLocked.isNotBlank() && flashLocked != "1") return FirmwareStatus.CUSTOM
            if (build.isBlank() || bootloader.isBlank()) return FirmwareStatus.UNKNOWN
            if (firmware == null) return FirmwareStatus.UNKNOWN
            if (!bootloaderMatchesBuild) return FirmwareStatus.MODIFIED_BOOTLOADER
            return if (flashLocked == "1" && verifiedBootState.equals("green", ignoreCase = true)) {
                FirmwareStatus.ORIGINAL
            } else {
                FirmwareStatus.UNKNOWN
            }
        }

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
    val patchProfiles: Map<String, PatchProfile>,
    val models: Map<String, DeviceModel>,
    val scannedBuilds: Map<String, ScannedBuild>
) {
    fun model(code: String): DeviceModel? = models[code]
    fun profile(id: String?): DonorProfile? = if (id == null) null else profiles[id]
    fun patchProfile(id: String?): PatchProfile? = if (id == null) null else patchProfiles[id]
    fun patchProfilesForModel(code: String): List<PatchProfile> = patchProfiles.values.filter { it.model.equals(code, ignoreCase = true) }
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
                if (profiles.put(p.id, p) != null) throw PayloadException("Duplicate donor profile: ${p.id}")
            }
            val patches = LinkedHashMap<String, PatchProfile>()
            if (root.has("patchProfiles")) {
                val patchArr = root.getJSONArray("patchProfiles")
                for (i in 0 until patchArr.length()) {
                    val p = PatchProfile.fromJson(patchArr.getJSONObject(i))
                    p.validate()
                    if (patches.put(p.id, p) != null) throw PayloadException("Duplicate patch profile: ${p.id}")
                }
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
                if (models.put(m.code, m) != null) throw PayloadException("Duplicate model: ${m.code}")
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
                patchProfiles = patches,
                models = models,
                scannedBuilds = scans
            )
        }
    }
}

enum class FirmwareStatus { ORIGINAL, UNLOCKED, MODIFIED_BOOTLOADER, CUSTOM, UNKNOWN }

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

    private enum class SocKind { QUALCOMM, EXYNOS, MEDIATEK, UNKNOWN }

    private val exynosId = Regex("^s5e\\d+")
    private val mediatekId = Regex("^mt\\d{4}")
    private val qualcommId = Regex("^sm\\d{4}")

    private fun socKind(soc: String): SocKind {
        val s = soc.trim().lowercase()
        if (s.isEmpty()) return SocKind.UNKNOWN
        if (s.contains("exynos") || exynosId.containsMatchIn(s)) return SocKind.EXYNOS
        if (s.contains("mediatek") || mediatekId.containsMatchIn(s)) return SocKind.MEDIATEK
        if (s.contains("snapdragon") || s.contains("qualcomm") || qualcommId.containsMatchIn(s)) return SocKind.QUALCOMM
        return SocKind.UNKNOWN
    }

    private fun modelScans(db: DeviceDb, code: String): List<ScannedBuild> =
        db.scannedBuilds.values.filter { it.model.equals(code, ignoreCase = true) }

    private fun isDecember2026OrNewer(patch: String): Boolean {
        val m = Regex("^(\\d{4})-(\\d{1,2})(?:-|$)").find(patch.trim()) ?: return false
        val year = m.groupValues[1].toIntOrNull() ?: return false
        val month = m.groupValues[2].toIntOrNull() ?: return false
        return year > 2026 || (year == 2026 && month >= 12)
    }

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
        val name = model?.name ?: device.model.ifBlank { "Unknown model" }
        val kind = socKind(device.soc)

        if (kind == SocKind.EXYNOS || kind == SocKind.MEDIATEK) {
            val chip = if (kind == SocKind.EXYNOS) "Exynos" else "MediaTek"
            return Verdict(
                VerdictLevel.NOT_APPLICABLE, "NOT APPLICABLE",
                "$name · not supported",
                "Uses ${device.soc.ifBlank { chip }}. $chip phones have no Qualcomm toolsfv boot stage.",
                null, false, false, false
            )
        }

        val s23 = S23Builder.profileFor(device.model)
        if (s23 != null) {
            val s23Name = model?.name ?: device.model
            val onTested = s23.testedBootloader != null && device.bootloader.contains(s23.testedBootloader, ignoreCase = true)
            val onPrepared = device.bootloader.contains(s23.ablBuild, ignoreCase = true)
            if (s23.testedBootloader != null && !onTested && !onPrepared) {
                return Verdict(
                    VerdictLevel.CANDIDATE, "S23 · UNTESTED BUILD",
                    "$s23Name · S23 chain",
                    "The S23 chain was only hardware-confirmed on ${s23.testedBootloader}. This build is untested and is blocked before any write; the app can still build and inspect the images.",
                    null, true, false, true
                )
            }
            if (s23.experimental) {
                return Verdict(
                    VerdictLevel.CANDIDATE, "S23 · EXPERIMENTAL",
                    "$s23Name · S23 chain",
                    "S23 chain port for ${s23.model}: ${s23.uefiBuild} UEFI + ${s23.ablBuild} ABL. Experimental — not hardware-tested. The app backs up every partition before writing.",
                    null, true, true, true
                )
            }
            val summary = if (onPrepared && !onTested) {
                "DYI3 LinuxLoader detected. Continue the S23 unlock step, then restore the full toolsfv after unlock."
            } else {
                "S23 toolsfv chain hardware-confirmed on one ${s23.testedBootloader} → ${s23.ablBuild} phone. Import the ${s23.uefiBuild} UEFI BL package and the ${s23.ablBuild} ABL BL package."
            }
            return Verdict(
                VerdictLevel.SUPPORTED, "S23 · CONFIRMED",
                "$s23Name · S23 chain",
                summary,
                null, true, true, false
            )
        }

        if (model != null) {
            if (model.vendor != "qualcomm" || model.tier == "not_applicable") {
                val detail = if (kind == SocKind.QUALCOMM) {
                    "The database lists ${model.name} as ${model.soc}, but this phone reports a Qualcomm SoC (${device.soc}). No verified route exists for this variant."
                } else {
                    "Uses ${model.soc}. Exynos phones have no Qualcomm toolsfv boot stage."
                }
                return Verdict(
                    VerdictLevel.NOT_APPLICABLE, "NOT APPLICABLE",
                    "${model.name} · not supported",
                    detail,
                    null, false, false, false
                )
            }
            if (model.tier == "ruled_out") {
                return Verdict(
                    VerdictLevel.RULED_OUT, "RULED OUT",
                    "${model.name} · ruled out",
                    "The stock bootloader of ${model.name} has no toolsfv load path. This model is not compatible, regardless of build or patch.",
                    null, false, false, false
                )
            }
            if (model.tier == "no_donor") {
                return Verdict(
                    VerdictLevel.NO_DONOR, "NO DONOR LOADER",
                    "${model.name} · no One UI 7 bootloader",
                    "Shipped with One UI 8 or newer, so no older bootloader with the unlock screen exists.",
                    null, false, false, false
                )
            }
            if (model.profileId != null && db.profile(model.profileId) == null) {
                return Verdict(
                    VerdictLevel.UNKNOWN, "UNSUPPORTED",
                    "${model.name} · profile missing",
                    "The pinned profile for ${model.code} is missing from the database; refusing to build or write.",
                    null, false, false, false
                )
            }
        }

        val fw = device.firmware
        val buildTooNew = fw != null && (fw.yearValue > 2026 || (fw.yearValue == 2026 && fw.monthValue >= 12))
        val patchTooNew = isDecember2026OrNewer(device.securityPatch)
        if (patchTooNew || buildTooNew) {
            val title = if (patchTooNew) "December 2026 security patch or newer" else "December 2026 build or newer"
            val why = if (patchTooNew) {
                "Security patch ${device.securityPatch.ifBlank { "(unknown)" }}"
            } else {
                "Build ${device.build.ifBlank { "(unknown)" }}"
            }
            val dateNote = if (patchTooNew) "is from December 2026 or newer" else "is dated December 2026 or newer"
            return Verdict(
                VerdictLevel.PATCHED, "PATCHED",
                title,
                "$why $dateNote and closes CVE-2026-25302. Refusing to build or write anything.",
                null, false, false, false
            )
        }

        val scan = db.scan(device.build) ?: device.firmware?.pda?.let { db.scan(it) }
        if (scan?.result == "PATCHED" || scan?.result == "PATCHED-ONLY-STRING") {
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
                "$name · ruled out",
                "The stock bootloader of ${device.build} has no toolsfv load path.",
                null, false, false, false
            )
        }

        if (model == null) {
            return Verdict(
                VerdictLevel.UNIVERSAL, "UNIVERSAL MODE",
                name,
                "Not in the compatibility database. Universal mode can build from a One UI 7 BL package for this exact model, at your own risk.",
                null, true, true, true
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
                val scans = modelScans(db, model.code)
                val anyUnpatched = scans.any { it.result == "UNPATCHED" }
                val anyPatched = scans.any { it.result == "PATCHED" || it.result == "PATCHED-ONLY-STRING" }
                val summary = when {
                    scan?.result == "UNPATCHED" -> "Your build ${device.build} scanned UNPATCHED. Expert mode."
                    anyUnpatched -> "Some builds scanned UNPATCHED; newer builds may be patched. Expert mode."
                    anyPatched -> "Scanned builds for this model are PATCHED; ${device.build.ifBlank { "your build" }} was not scanned. Expert mode."
                    else -> "No stock bootloader scan exists for this model yet. Expert mode."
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
