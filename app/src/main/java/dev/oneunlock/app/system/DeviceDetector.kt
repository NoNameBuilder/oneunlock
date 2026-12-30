package dev.oneunlock.app.system

import android.content.Context
import android.os.BatteryManager
import dev.oneunlock.app.core.DeviceInfo
import java.io.File

object DeviceDetector {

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
        val rawModel = props["ro.product.model"].orEmpty()
        val model = rawModel.substringBefore("/").trim().uppercase()
        val brand = props["ro.product.brand"].orEmpty()
        val manufacturer = props["ro.product.manufacturer"].orEmpty()
        val build = props["ro.build.version.incremental"].orEmpty()
        val oneUiRaw = props["ro.build.version.oneui"] ?: props["ro.build.version.sem"] ?: props["ro.build.version.oneui.int"] ?: ""
        val battery = context.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager
        val batteryPct = battery?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: -1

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

        return DeviceInfo(
            rawModel = rawModel,
            model = model,
            codename = props["ro.product.device"].orEmpty(),
            brand = brand,
            manufacturer = manufacturer,
            build = build,
            displayId = props["ro.build.display.id"].orEmpty(),
            csc = (props["ro.csc.sales_code"].orEmpty().ifBlank { props["persist.sys.omc_sales_code"].orEmpty() }).trim().uppercase(),
            androidVersion = props["ro.build.version.release"].orEmpty(),
            oneUiVersion = DeviceInfo.formatOneUi(oneUiRaw),
            securityPatch = props["ro.build.version.security_patch"].orEmpty(),
            bootloader = props["ro.boot.bootloader"].orEmpty(),
            soc = props["ro.soc.model"].orEmpty().ifBlank { props["ro.board.platform"].orEmpty() },
            hardware = props["ro.hardware"].orEmpty().ifBlank { props["ro.boot.hardware"].orEmpty() },
            flashLocked = props["ro.boot.flash.locked"].orEmpty(),
            verifiedBootState = props["ro.boot.verifiedbootstate"].orEmpty(),
            vbmetaDeviceState = props["ro.boot.vbmeta.device_state"].orEmpty(),
            ulcnt = props["ro.boot.ulcnt"].orEmpty(),
            warrantyBit = props["ro.boot.warranty_bit"].orEmpty(),
            otherLocked = props["ro.boot.other.locked"].orEmpty(),
            oemUnlockSupported = props["ro.oem_unlock_supported"].orEmpty(),
            batteryPercent = batteryPct,
            isRooted = rooted,
            toolsfvExists = toolsfvExists,
            toolsfvSizeBytes = toolsfvSize,
            persistentOemByte = persistentByte,
            otaPending = otaPending
        )
    }
}
