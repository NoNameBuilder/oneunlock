package dev.oneunlock.app.system

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import dev.oneunlock.app.core.BlInspection
import dev.oneunlock.app.core.BlPackageAnalyzer
import dev.oneunlock.app.core.DeviceInfo
import dev.oneunlock.app.core.PayloadBuilder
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

        val toolsfvCandidates = listOf(
            "/dev/block/by-name/toolsfv",
            "/dev/block/bootdevice/by-name/toolsfv",
            "/dev/block/platform/soc/1d84000.ufshc/by-name/toolsfv",
            "/dev/block/platform/soc/1da4000.ufshc/by-name/toolsfv"
        )
        var toolsfvPath = toolsfvCandidates.first()
        var toolsfvExists = false
        var toolsfvSize = -1L
        try {
            val toolsfvFile = toolsfvCandidates.map { File(it) }.firstOrNull { it.exists() }
            if (toolsfvFile != null) {
                toolsfvPath = toolsfvFile.path
                toolsfvExists = true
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
        var persistentPath: String? = null
        var otaPending = false
        if (rooted) {
            val toolsfvScript = """
                D=/dev/block/by-name/toolsfv
                for C in /dev/block/by-name/toolsfv /dev/block/bootdevice/by-name/toolsfv /dev/block/platform/*/*/by-name/toolsfv /dev/block/platform/*/by-name/toolsfv; do
                  [ -b "${'$'}C" ] || continue
                  D="${'$'}C"; break
                done
                echo TOOLSFV_PATH=${'$'}D
                echo TOOLSFV_SIZE=${'$'}(blockdev --getsize64 "${'$'}D" 2>/dev/null || echo -1)
            """.trimIndent()
            val ts = RootShell.run(toolsfvScript, 10)
            val tsLines = ts.output.lines()
            tsLines.firstOrNull { it.startsWith("TOOLSFV_PATH=") }?.substringAfter("=")?.trim()?.takeIf { it.isNotEmpty() }?.let { toolsfvPath = it }
            tsLines.firstOrNull { it.startsWith("TOOLSFV_SIZE=") }?.substringAfter("=")?.trim()?.toLongOrNull()?.let { if (it > 0) { toolsfvSize = it; toolsfvExists = true } }
            val pbScript = """
                PERS=""
                PST=${'$'}(getprop ro.frp.pst 2>/dev/null | tr -d '\r')
                if [ -n "${'$'}PST" ] && [ -b "${'$'}PST" ]; then PERS="${'$'}PST"; fi
                if [ -z "${'$'}PERS" ]; then
                  MODEL=${'$'}(getprop ro.product.model 2>/dev/null | tr -d '\r\n' | cut -d/ -f1 | tr '[:lower:]' '[:upper:]')
                  case "${'$'}MODEL" in
                    SM-S93*)
                      for C in /dev/block/bootdevice/by-name/frp /dev/block/by-name/frp /dev/block/platform/*/*/by-name/frp /dev/block/platform/*/by-name/frp /dev/block/bootdevice/by-name/persistent /dev/block/by-name/persistent /dev/block/platform/*/*/by-name/persistent /dev/block/platform/*/by-name/persistent /dev/block/persistent; do
                        if [ -b "${'$'}C" ]; then PERS="${'$'}C"; break; fi
                      done
                      ;;
                    *)
                      for C in /dev/block/bootdevice/by-name/persistent /dev/block/by-name/persistent /dev/block/platform/*/*/by-name/persistent /dev/block/platform/*/by-name/persistent /dev/block/persistent /dev/block/bootdevice/by-name/frp /dev/block/by-name/frp /dev/block/platform/*/*/by-name/frp /dev/block/platform/*/by-name/frp; do
                        if [ -b "${'$'}C" ]; then PERS="${'$'}C"; break; fi
                      done
                      ;;
                  esac
                fi
                echo PERSISTENT_PATH=${'$'}PERS
                echo PERSISTENT_BYTE=${'$'}(if [ -n "${'$'}PERS" ]; then tail -c 1 "${'$'}PERS" 2>/dev/null | od -An -tx1 | tr -d ' \n'; fi)
            """.trimIndent()
            val pb = RootShell.run(pbScript, 15)
            val pbLines = pb.output.lines()
            persistentPath = pbLines.firstOrNull { it.startsWith("PERSISTENT_PATH=") }
                ?.substringAfter("=")?.trim()?.takeIf { it.isNotEmpty() }
            persistentByte = pbLines.firstOrNull { it.startsWith("PERSISTENT_BYTE=") }
                ?.substringAfter("=")?.trim()?.lowercase()?.takeIf { Regex("^[0-9a-f]{2}$").matches(it) }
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
            toolsfvPath = toolsfvPath,
            toolsfvSizeBytes = toolsfvSize,
            persistentOemByte = persistentByte,
            persistentPath = persistentPath,
            otaPending = otaPending,
            buildTags = props["ro.build.tags"].orEmpty(),
            buildType = props["ro.build.type"].orEmpty(),
            fingerprint = props["ro.build.fingerprint"].orEmpty(),
            verityMode = props["ro.boot.veritymode"].orEmpty()
        )
    }

    fun scanLiveBootloader(context: Context): Pair<BlInspection?, String?> {
        val out = File(context.cacheDir, "live-uefi.img")
        try {
            out.delete()
            val path = out.absolutePath.replace("'", "'\\''")
            val cmd = """
                D=""
                for C in /dev/block/by-name/uefi /dev/block/bootdevice/by-name/uefi /dev/block/platform/*/*/by-name/uefi /dev/block/platform/*/by-name/uefi; do
                  [ -b "${'$'}C" ] || continue
                  D="${'$'}C"; break
                done
                [ -n "${'$'}D" ] || { echo LIVE_UEFI_MISSING; exit 1; }
                echo LIVE_UEFI_PATH=${'$'}D
                echo LIVE_UEFI_SIZE=${'$'}(blockdev --getsize64 "${'$'}D" 2>/dev/null || echo -1)
                dd if="${'$'}D" of='$path' bs=4096 2>/dev/null || { echo LIVE_UEFI_DD_FAILED; exit 1; }
                chmod 644 '$path' 2>/dev/null || true
                echo LIVE_UEFI_DONE
            """.trimIndent()
            val r = RootShell.run(cmd, 30)
            if (!r.output.contains("LIVE_UEFI_DONE") || !out.isFile || out.length() <= 0L) {
                val note = r.output.lines().filter { it.startsWith("LIVE_UEFI") }.joinToString(" ").ifBlank { "live uefi dump failed" }
                out.delete()
                return null to note
            }
            val raw = out.readBytes()
            out.delete()
            val bytes = if (PayloadBuilder.isLz4Stream(raw)) PayloadBuilder.lz4Decode(raw) ?: raw else raw
            return BlPackageAnalyzer.analyzeUefiImage(bytes) to null
        } catch (e: Exception) {
            out.delete()
            return null to ("live uefi scan failed: ${e.message ?: e.javaClass.simpleName}")
        }
    }
}
