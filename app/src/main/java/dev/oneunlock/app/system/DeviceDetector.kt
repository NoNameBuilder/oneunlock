package dev.oneunlock.app.system

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import dev.oneunlock.app.core.DeviceInfo
import java.io.File

object DeviceDetector {

    private val PATCH_KEYS = listOf(
        "ro.build.version.security_patch",
        "ro.system.build.version.security_patch",
        "ro.vendor.build.security_patch",
        "ro.boot.security_patch"
    )
    private val PATCH_DATE = Regex("^\\d{4}-\\d{2}-\\d{2}$")

    internal fun validPatchDate(value: String?): String? {
        val v = value?.trim().orEmpty()
        return v.takeIf { PATCH_DATE.matches(it) }
    }

    internal fun resolveSecurityPatch(props: Map<String, String>, buildPatch: String? = null): String {
        for (key in PATCH_KEYS) validPatchDate(props[key])?.let { return it }
        validPatchDate(buildPatch)?.let { return it }
        return props["ro.build.version.security_patch"]?.trim().orEmpty()
    }

    fun readProps(): Map<String, String> {
        val map = HashMap<String, String>()
        val r = RootShell.runShell("getprop")
        r.output.lineSequence().forEach { line ->
            val trimmed = line.trim()
            if (!trimmed.startsWith("[")) return@forEach
            val close = trimmed.indexOf("]: [")
            if (close <= 1) return@forEach
            val key = trimmed.substring(1, close)
            val value = trimmed.substring(close + 4).removeSuffix("]")
            map[key] = value
        }
        return map
    }

    fun detect(context: Context, checkRoot: Boolean = true): DeviceInfo {
        val props = readProps()
        val rawModel = listOf(
            "ro.product.model",
            "ro.product.vendor.model",
            "ro.product.odm.model",
            "ro.product.system.model"
        ).firstNotNullOfOrNull { props[it]?.takeIf { v -> v.isNotBlank() } }.orEmpty()
        val model = rawModel.substringBefore("/").trim().uppercase()
        val brand = props["ro.product.brand"].orEmpty()
        val manufacturer = props["ro.product.manufacturer"].orEmpty()
        val build = props["ro.build.version.incremental"].orEmpty()
        val oneUiRaw = props["ro.build.version.oneui"] ?: props["ro.build.version.sem"] ?: props["ro.build.version.oneui.int"] ?: ""
        val battery = context.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager
        var batteryPct = try {
            battery?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: -1
        } catch (_: Exception) {
            -1
        }
        var batteryTempC = -1
        var charging = false
        try {
            val sticky = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            if (sticky != null) {
                val rawTemp = sticky.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE)
                if (rawTemp != Int.MIN_VALUE) batteryTempC = Math.round(rawTemp / 10f)
                val status = sticky.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
                charging = status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL
                if (batteryPct !in 0..100) {
                    val level = sticky.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
                    val scale = sticky.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
                    if (level >= 0 && scale > 0) batteryPct = (level * 100 / scale)
                }
            }
        } catch (_: Exception) {
        }

        val toolsfvFile = File("/dev/block/by-name/toolsfv")
        var toolsfvExists = false
        var toolsfvSize = -1L
        try {
            toolsfvExists = toolsfvFile.exists()
            if (toolsfvExists) {
                val real = toolsfvFile.canonicalPath
                val name = File(real).name
                val sysSize = File("/sys/class/block/$name/size")
                if (sysSize.canRead()) {
                    toolsfvSize = (sysSize.readText().trim().toLongOrNull() ?: 0L) * 512L
                }
            }
        } catch (_: Exception) {
        }

        val rooted = if (checkRoot) RootShell.isRootAvailable() else false
        var persistentByte: String? = null
        var otaPending = false
        if (rooted) {
            if (toolsfvSize <= 0) {
                val sz = RootShell.run("blockdev --getsize64 /dev/block/by-name/toolsfv 2>/dev/null", 10)
                toolsfvSize = sz.output.trim().toLongOrNull() ?: -1L
            }
            val pb = RootShell.run("dd if=/dev/block/by-name/persistent bs=1 skip=524287 count=1 2>/dev/null | od -An -tx1 | tr -d ' \\n'", 10)
            persistentByte = pb.output.trim().lowercase().takeIf { it.isNotEmpty() }
            val ota = RootShell.run("ls /data/ota_package 2>/dev/null | head -5", 10)
            otaPending = ota.output.trim().isNotEmpty()
        }

        val marketName = listOf(
            "ro.product.marketname",
            "ro.product.odm.marketname",
            "ro.product.vendor.marketname",
            "ro.product.system.marketname"
        ).firstNotNullOfOrNull { props[it]?.takeIf { v -> v.isNotBlank() } }.orEmpty()
        val buildSecurityPatch = try {
            Build.VERSION.SECURITY_PATCH
        } catch (_: Throwable) {
            null
        }

        return DeviceInfo(
            rawModel = rawModel,
            model = model,
            marketName = marketName,
            brand = brand,
            manufacturer = manufacturer,
            build = build,
            androidVersion = props["ro.build.version.release"].orEmpty(),
            oneUiVersion = DeviceInfo.formatOneUi(oneUiRaw),
            securityPatch = resolveSecurityPatch(props, buildSecurityPatch),
            securityPatchVendor = validPatchDate(props["ro.vendor.build.security_patch"]).orEmpty(),
            bootloader = props["ro.boot.bootloader"].orEmpty(),
            soc = props["ro.soc.model"].orEmpty()
                .ifBlank { props["ro.board.platform"].orEmpty() }
                .ifBlank { props["ro.hardware"].orEmpty() }
                .ifBlank { props["ro.boot.hardware"].orEmpty() },
            flashLocked = props["ro.boot.flash.locked"].orEmpty(),
            verifiedBootState = props["ro.boot.verifiedbootstate"].orEmpty(),
            vbmetaDeviceState = props["ro.boot.vbmeta.device_state"].orEmpty(),
            ulcnt = props["ro.boot.ulcnt"].orEmpty(),
            warrantyBit = props["ro.boot.warranty_bit"].orEmpty(),
            batteryPercent = batteryPct,
            batteryTempC = batteryTempC,
            charging = charging,
            isRooted = rooted,
            toolsfvExists = toolsfvExists,
            toolsfvSizeBytes = toolsfvSize,
            persistentOemByte = persistentByte,
            otaPending = otaPending,
            buildTags = props["ro.build.tags"].orEmpty(),
            buildType = props["ro.build.type"].orEmpty(),
            fingerprint = props["ro.build.fingerprint"].orEmpty(),
            verityMode = props["ro.boot.veritymode"].orEmpty()
        )
    }
}
