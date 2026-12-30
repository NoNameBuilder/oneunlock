package dev.oneunlock.app

import android.content.Intent
import android.content.res.ColorStateList
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import dev.oneunlock.app.core.BuildResult
import dev.oneunlock.app.core.DeviceDb
import dev.oneunlock.app.core.DeviceInfo
import dev.oneunlock.app.core.DeviceModel
import dev.oneunlock.app.core.DonorProfile
import dev.oneunlock.app.core.PayloadBuilder
import dev.oneunlock.app.core.PayloadException
import dev.oneunlock.app.core.Verdict
import dev.oneunlock.app.core.VerdictEngine
import dev.oneunlock.app.core.VerdictLevel
import dev.oneunlock.app.databinding.ActivityMainBinding
import dev.oneunlock.app.system.DeviceDetector
import dev.oneunlock.app.system.DonorDownloader
import dev.oneunlock.app.system.PayloadStore
import dev.oneunlock.app.system.RootShell
import dev.oneunlock.app.system.UnlockOps
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale

class MainActivity : AppCompatActivity() {

    data class Gate(val label: String, val ok: Boolean, val detail: String)

    private lateinit var b: ActivityMainBinding
    private lateinit var db: DeviceDb
    private lateinit var store: PayloadStore
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private var device = DeviceInfo()
    private var verdict: Verdict? = null
    private var savedPayload: PayloadStore.SavedPayload? = null
    private var busy = false
    private val logLines = ArrayDeque<String>()

    private var preflightRaw: Map<String, String>? = null
    private var gates: List<Gate> = emptyList()
    private var acked: Boolean = false

    companion object {
        private const val REQ_PICK = 4101
        private const val TWO_MIB = 2L * 1024 * 1024
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = ActivityMainBinding.inflate(layoutInflater)
        setContentView(b.root)
        b.toolbarLayout.setTitle(getString(R.string.app_name))
        b.toolbarLayout.setSubtitle("toolsfv bootloader unlock")

        db = DeviceDb.parse(assets.open("device_db.json").bufferedReader().use { it.readText() })
        store = PayloadStore(this)
        savedPayload = store.current()
        acked = getSharedPreferences("unlock", MODE_PRIVATE).getBoolean("ack", false)

        setupTabs()
        bindDevicePage()
        bindPayloadPage()
        bindUnlockPage()
        buildGuideMatrix()
        renderPreflight()
        refreshDevice()
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    // ------------------------------------------------------------------ tabs

    private fun setupTabs() {
        val pages = listOf(b.pageDevice.root, b.pagePayload.root, b.pageUnlock.root, b.pageGuide.root)
        val ids = listOf(R.id.tab_device, R.id.tab_payload, R.id.tab_unlock, R.id.tab_guide)
        fun show(idx: Int) {
            pages.forEachIndexed { i, v -> v.visibility = if (i == idx) View.VISIBLE else View.GONE }
        }
        b.bottomTab.setOnMenuItemClickListener { item ->
            val idx = ids.indexOf(item.itemId)
            if (idx >= 0) {
                show(idx)
                true
            } else false
        }
        b.bottomTab.setSelectedItem(ids[0])
        show(0)
    }

    // ------------------------------------------------------------------ device page

    private fun bindDevicePage() {
        b.pageDevice.btnRefresh.setOnClickListener { refreshDevice() }
    }

    private fun refreshDevice() {
        if (busy) return
        preflightRaw = null
        gates = emptyList()
        renderPreflight()
        setBadge("CHECKING", R.color.verdict_gray)
        b.pageDevice.verdictTitle.text = "Checking device…"
        b.pageDevice.verdictSummary.text = ""
        b.pageDevice.verdictDetail.text = ""
        scope.launch {
            val info = withContext(Dispatchers.IO) { DeviceDetector.detect(this@MainActivity, checkRoot = true) }
            device = info
            verdict = VerdictEngine.evaluate(info, db)
            renderDevice()
            renderPayloadRequirement()
            renderSavedPayload()
            renderUnlockBanner()
            updateWriteButton()
        }
    }

    private fun colorFor(level: VerdictLevel): Int = when (level) {
        VerdictLevel.UNLOCKED, VerdictLevel.SUPPORTED -> R.color.verdict_green
        VerdictLevel.CANDIDATE, VerdictLevel.UNIVERSAL, VerdictLevel.DOWNGRADE_PATH -> R.color.verdict_blue
        VerdictLevel.PATCHED -> R.color.verdict_red
        VerdictLevel.NO_DONOR, VerdictLevel.UNKNOWN -> R.color.verdict_amber
        VerdictLevel.RULED_OUT, VerdictLevel.NOT_APPLICABLE, VerdictLevel.NOT_SAMSUNG -> R.color.verdict_gray
    }

    private fun setBadge(text: String, colorRes: Int) {
        val badge = b.pageDevice.verdictBadge
        badge.text = text
        badge.backgroundTintList = ColorStateList.valueOf(ContextCompat.getColor(this, colorRes))
    }

    private fun renderDevice() {
        val v = verdict ?: return
        setBadge(v.badge, colorFor(v.level))
        b.pageDevice.verdictTitle.text = v.title
        b.pageDevice.verdictSummary.text = v.summary
        b.pageDevice.verdictDetail.text = v.detail

        val rows = b.pageDevice.deviceRows
        rows.removeAllViews()
        val d = device
        addRow(rows, "Model", "${d.model.ifBlank { "?" }}  (${d.codename.ifBlank { "?" }})")
        addRow(rows, "Brand", "${d.brand.ifBlank { "?" }} · ${d.manufacturer.ifBlank { "?" }}")
        addRow(rows, "SoC", d.soc.ifBlank { d.hardware.ifBlank { "?" } })
        addRow(rows, "Software", "${d.oneUiVersion.ifBlank { "?" }} · Android ${d.androidVersion.ifBlank { "?" }}")
        addRow(rows, "Build", d.build.ifBlank { "?" })
        addRow(rows, "Binary version", d.binaryBit?.let { "bit $it" } ?: "not parsed")
        addRow(rows, "Security patch", d.securityPatch.ifBlank { "?" })
        addRow(rows, "Bootloader", d.bootloader.ifBlank { "?" })
        addRow(rows, "Lock state", "flash.locked=${d.flashLocked.ifBlank { "?" }}, state=${d.verifiedBootState.ifBlank { "?" }}, vbmeta=${d.vbmetaDeviceState.ifBlank { "?" }}")
        addRow(rows, "ulcnt / warranty", "${d.ulcnt.ifBlank { "?" }} / ${d.warrantyBit.ifBlank { "?" }}")
        addRow(rows, "OEM props", "other.locked=${d.otherLocked.ifBlank { "(unset)" }}, oem_unlock_supported=${d.oemUnlockSupported.ifBlank { "(unset)" }}")
        addRow(rows, "Root", if (d.isRooted) "available (uid=0)" else "not available")
        addRow(rows, "Battery", if (d.batteryPercent >= 0) "${d.batteryPercent}%" else "unknown")
        addRow(
            rows, "toolsfv partition",
            if (d.toolsfvExists) "${d.toolsfvPath} · ${if (d.toolsfvSizeBytes > 0) humanSize(d.toolsfvSizeBytes) else "size unknown"}"
            else "not present at ${d.toolsfvPath}"
        )
        addRow(rows, "persistent OEM byte", d.persistentOemByte?.let { "0x7FFFF = $it" } ?: "needs root")
        addRow(rows, "Pending OTA", if (d.otaPending) "present in /data/ota_package" else "none")
    }

    private fun addRow(parent: LinearLayout, label: String, value: String) {
        val row = LinearLayout(this)
        row.orientation = LinearLayout.HORIZONTAL
        row.setPadding(0, dp(7), 0, dp(7))
        val l = TextView(this)
        l.text = label
        l.setTextAppearance(R.style.OneUnlock_RowLabel)
        row.addView(l, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        val v = TextView(this)
        v.text = value
        v.setTextAppearance(R.style.OneUnlock_RowValue)
        val lp = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.55f)
        lp.gravity = Gravity.END
        row.addView(v, lp)
        parent.addView(row)
    }

    // ------------------------------------------------------------------ payload page

    private fun acceptedProfiles(): List<DonorProfile> {
        val v = verdict ?: return emptyList()
        if (!v.canBuildPayload) return emptyList()
        val list = ArrayList<DonorProfile>()
        db.profile(v.profileId)?.let { list.add(it) }
        val model = db.model(device.model)
        db.profile(model?.autoProfileId)?.let { p -> if (list.none { it.id == p.id }) list.add(p) }
        if (list.isEmpty()) list.add(DonorProfile.generic())
        return list
    }

    private fun expectedProfile(): DonorProfile? {
        val list = acceptedProfiles()
        return list.firstOrNull { it.id != "generic" } ?: list.firstOrNull()
    }

    private fun autoProfile(): DonorProfile? {
        val model = db.model(device.model) ?: return null
        val p = db.profile(model.autoProfileId) ?: return null
        return if (p.donorUrl != null) p else null
    }

    private fun bindPayloadPage() {
        b.pagePayload.btnPickFile.setOnClickListener { pickPayloadInput() }
        b.pagePayload.btnAutoBuild.setOnClickListener { startAutoBuild() }
        b.pagePayload.btnUseLast.setOnClickListener {
            savedPayload = store.current()
            preflightRaw = null
            gates = emptyList()
            renderSavedPayload()
            renderPreflight()
            updateWriteButton()
        }
    }

    private fun renderPayloadRequirement() {
        val v = verdict ?: return
        val page = b.pagePayload
        val profile = expectedProfile()
        if (profile == null) {
            page.payloadRequirement.text = "Payload building is disabled for this device."
            page.payloadProfileNote.text = "${v.title}\n${v.summary}"
            page.btnPickFile.isEnabled = false
            page.btnPickFile.alpha = 0.45f
            page.btnUseLast.visibility = View.GONE
            return
        }
        page.btnPickFile.isEnabled = true
        page.btnPickFile.alpha = 1f
        val auto = autoProfile()
        if (auto != null) {
            page.btnAutoBuild.visibility = View.VISIBLE
            page.btnAutoBuild.isEnabled = true
            page.btnAutoBuild.alpha = 1f
            page.btnAutoBuild.text = "Download ${auto.donorBuild ?: "One UI 7 donor"} & build automatically"
            page.payloadRequirement.text =
                "One tap: download Samsung's own One UI 7 ${auto.donorBuild ?: ""} abl.elf from keyarr/oems24-audit, verify it against the pinned SHA-256, and build the payload."
            page.payloadProfileNote.text =
                "${auto.note}\n\nOr pick the hardware-tested BYH2 BL package manually below (the exact file from the s24u-unlock run)."
            page.btnPickFile.text = "Pick BL package manually (BYH2, hardware-tested)"
            return
        }
        page.btnAutoBuild.visibility = View.GONE
        if (profile.id == "generic") {
            page.payloadRequirement.text =
                "Universal / expert mode: pick a One UI 7 abl.elf built for ${device.model.ifBlank { "your exact model" }} — raw abl.elf, abl.elf.lz4, BL_*.tar.md5 or the zip that holds it."
            page.payloadProfileNote.text =
                "${profile.note}\nThe output is capped at ${humanSize(profile.maxPartitionBytes.toLong())} (the toolsfv partition size)."
        } else {
            page.payloadRequirement.text =
                "Required donor: ${profile.displayName}.\nPick Samsung's BL_*.tar.md5 (or its .zip), abl.elf.lz4 or abl.elf. The file is checked against the pinned SHA-256 before anything is built."
            page.payloadProfileNote.text = profile.note
        }
    }

    private fun pickPayloadInput() {
        val v = verdict ?: return
        if (!v.canBuildPayload || busy) return
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
        }
        try {
            startActivityForResult(intent, REQ_PICK)
        } catch (e: Exception) {
            payloadLog("No file picker available: ${e.message}")
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_PICK || resultCode != RESULT_OK) return
        val uri: Uri = data?.data ?: return
        val profile = expectedProfile()
        if (profile == null) {
            payloadLog("This device cannot build a payload.")
            return
        }
        if (busy) return
        busy = true
        b.pagePayload.btnPickFile.isEnabled = false
        b.pagePayload.btnPickFile.alpha = 0.45f
        b.pagePayload.payloadLog.text = "Reading selected file…"
        scope.launch {
            try {
                val result = withContext(Dispatchers.IO) {
                    val file = copyUriToCache(uri)
                    try {
                        PayloadBuilder.buildFile(file, profile)
                    } finally {
                        file.delete()
                    }
                }
                val saved = withContext(Dispatchers.IO) { store.save(result, profile, device.model) }
                savedPayload = store.current()
                preflightRaw = null
                gates = emptyList()
                renderPayloadResult(result, profile, saved)
                renderPreflight()
            } catch (e: PayloadException) {
                renderPayloadError(e.message ?: "Payload build failed")
            } catch (e: Exception) {
                renderPayloadError("Payload build failed: ${e.message ?: e.javaClass.simpleName}")
            } finally {
                busy = false
                b.pagePayload.btnPickFile.isEnabled = true
                b.pagePayload.btnPickFile.alpha = 1f
                updateWriteButton()
            }
        }
    }

    private fun startAutoBuild() {
        val profile = autoProfile()
        if (profile == null) {
            payloadLog("No automatic donor URL is configured for this device.")
            return
        }
        if (busy) return
        val v = verdict
        if (v == null || !v.canBuildPayload) {
            payloadLog("Payload building is disabled for this device.")
            return
        }
        val sha = profile.ablSha256 ?: return
        busy = true
        val page = b.pagePayload
        page.btnAutoBuild.isEnabled = false
        page.btnAutoBuild.alpha = 0.45f
        page.btnPickFile.isEnabled = false
        page.btnPickFile.alpha = 0.45f
        page.payloadProgress.visibility = View.VISIBLE
        page.payloadProgress.progress = 0
        page.payloadLog.text = "Downloading donor abl.elf…"
        scope.launch {
            try {
                val result = withContext(Dispatchers.IO) {
                    val urls = listOfNotNull(profile.donorUrl, profile.donorUrlFallback)
                    val file = DonorDownloader.download(urls, sha, profile.ablSize, cacheDir) { pct ->
                        runOnUiThread {
                            if (pct >= 0) page.payloadProgress.progress = pct
                            page.payloadLog.text = if (pct >= 0) "Downloading donor abl.elf… $pct%" else "Downloading donor abl.elf…"
                        }
                    }
                    try {
                        runOnUiThread { page.payloadLog.text = "Verifying and repacking…" }
                        PayloadBuilder.buildFile(file, profile)
                    } finally {
                        file.delete()
                    }
                }
                val saved = withContext(Dispatchers.IO) { store.save(result, profile, device.model) }
                savedPayload = store.current()
                preflightRaw = null
                gates = emptyList()
                renderPayloadResult(result, profile, saved)
                renderPreflight()
            } catch (e: PayloadException) {
                renderPayloadError(e.message ?: "Automatic payload build failed")
            } catch (e: Exception) {
                renderPayloadError("Automatic payload build failed: ${e.message ?: e.javaClass.simpleName}")
            } finally {
                busy = false
                page.payloadProgress.visibility = View.GONE
                page.btnAutoBuild.isEnabled = true
                page.btnAutoBuild.alpha = 1f
                page.btnPickFile.isEnabled = true
                page.btnPickFile.alpha = 1f
                updateWriteButton()
            }
        }
    }

    private fun copyUriToCache(uri: Uri): File {
        val rawName = uri.lastPathSegment?.substringAfterLast('/') ?: "input.bin"
        val safe = rawName.replace(Regex("[^A-Za-z0-9._-]"), "_")
        val out = File(cacheDir, "picked_$safe")
        contentResolver.openInputStream(uri)?.use { input ->
            out.outputStream().use { output -> input.copyTo(output) }
        } ?: throw java.io.IOException("Cannot open the selected file")
        return out
    }

    private fun renderPayloadResult(result: BuildResult, profile: DonorProfile, saved: File) {
        val page = b.pagePayload
        page.payloadResultCard.visibility = View.VISIBLE
        page.payloadResultTitle.text = if (result.verifiedExact) "Verified payload ready" else "Payload built (unverified)"
        page.payloadResultTitle.setTextColor(
            ContextCompat.getColor(this, if (result.verifiedExact) R.color.verdict_green else R.color.verdict_blue)
        )
        val diffText = result.diffOffsets.take(40).joinToString(" ") { "0x%x".format(Locale.US, it) } +
            if (result.diffOffsets.size > 40) " … (${result.diffOffsets.size} bytes)" else ""
        val body = buildString {
            append("file      ${result.outputName}\n")
            append("size      ${result.size} bytes  (${result.size / 4096} × 4096)\n")
            append("sha256    ${result.sha256}\n")
            append("profile   ${profile.displayName}\n")
            append("verified  ${if (result.verifiedExact) "YES — matches pinned hardware hash" else if (profile.verified) "size/shape only" else "NO pinned hash (expert mode)"}\n")
            append("volume    0x${result.sourceVolumeLength.toString(16)} → 0x${result.outputVolumeLength.toString(16)}\n")
            append("changed   ${result.diffOffsets.size} bytes at $diffText\n")
            append("packed    ${if (result.packedIntact) "Samsung's, byte for byte" else "CHANGED — do not use"}\n")
            append("saved     ${saved.absolutePath}")
            result.warnings.forEach { append("\nwarn      $it") }
        }
        page.payloadResultBody.text = body
        page.payloadLog.text = "Payload built successfully."
        page.btnUseLast.visibility = View.VISIBLE
        updateWriteButton()
    }

    private fun renderPayloadError(message: String) {
        val page = b.pagePayload
        page.payloadResultCard.visibility = View.VISIBLE
        page.payloadResultTitle.text = "Payload not built"
        page.payloadResultTitle.setTextColor(ContextCompat.getColor(this, R.color.verdict_red))
        page.payloadResultBody.text = message
        page.payloadLog.text = message.lineSequence().take(3).joinToString("\n")
    }

    private fun payloadMatchesDevice(saved: PayloadStore.SavedPayload): Boolean {
        if (saved.deviceModel != device.model || device.model.isBlank()) return false
        val accepted = acceptedProfiles()
        if (accepted.isEmpty()) return false
        if (accepted.none { it.id == saved.profileId }) return false
        val profile = accepted.first { it.id == saved.profileId }
        return profile.id == "generic" || saved.verified
    }

    private fun renderSavedPayload() {
        val saved = savedPayload ?: run {
            b.pagePayload.btnUseLast.visibility = View.GONE
            updateWriteButton()
            return
        }
        if (!payloadMatchesDevice(saved)) {
            b.pagePayload.btnUseLast.visibility = View.GONE
            updateWriteButton()
            return
        }
        b.pagePayload.btnUseLast.visibility = View.VISIBLE
        val page = b.pagePayload
        page.payloadResultCard.visibility = View.VISIBLE
        page.payloadResultTitle.text = if (saved.verified) "Verified payload ready" else "Saved payload (unverified)"
        page.payloadResultTitle.setTextColor(
            ContextCompat.getColor(this, if (saved.verified) R.color.verdict_green else R.color.verdict_blue)
        )
        page.payloadResultBody.text = buildString {
            append("file      ${saved.file.name}\n")
            append("size      ${saved.size} bytes  (${saved.size / 4096} × 4096)\n")
            append("sha256    ${saved.sha256}\n")
            append("profile   ${saved.displayName}\n")
            append("verified  ${if (saved.verified) "YES — matches pinned hardware hash" else "NO pinned hash (expert mode)"}\n")
            append("saved     ${saved.file.absolutePath}")
        }
        updateWriteButton()
    }

    private fun payloadLog(text: String) {
        b.pagePayload.payloadLog.text = text
    }

    // ------------------------------------------------------------------ preflight gates

    private fun bindUnlockPage() {
        val page = b.pageUnlock
        page.chkAcknowledge.isChecked = acked
        page.chkAcknowledge.setOnCheckedChangeListener { _, checked ->
            acked = checked
            getSharedPreferences("unlock", MODE_PRIVATE).edit().putBoolean("ack", checked).apply()
            recomputeGates()
        }
        page.btnPreflight.setOnClickListener { runPreflight() }
        page.btnCheckRoot.setOnClickListener {
            scope.launch {
                page.rootStateText.text = "checking…"
                val rooted = withContext(Dispatchers.IO) { RootShell.isRootAvailable() }
                page.rootStateText.text = if (rooted) "root available: uid=0" else "root NOT available (su failed or denied)"
                refreshDevice()
            }
        }
        page.btnEnableOem.setOnClickListener {
            scope.launch {
                page.oemStateText.text = "running resetprop…"
                val r = withContext(Dispatchers.IO) { UnlockOps.enableOemProps() }
                page.oemStateText.text = r.output.trim().ifBlank { "no output" }
                unlockLog("resetprop:\n" + r.output.trim())
                refreshDevice()
            }
        }
        page.btnOpenDev.setOnClickListener {
            try {
                startActivity(Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS))
            } catch (e: Exception) {
                try {
                    startActivity(Intent(Settings.ACTION_SETTINGS))
                } catch (_: Exception) {
                    unlockLog("Could not open Settings: ${e.message}")
                }
            }
        }
        page.btnVerifyOem.setOnClickListener {
            scope.launch {
                page.oemStateText.text = "checking…"
                val r = withContext(Dispatchers.IO) { UnlockOps.oemState() }
                val out = r.output.trim()
                val byte = Regex("PERSISTENT_BYTE=([0-9a-fA-F]+)").find(out)?.groupValues?.get(1)?.lowercase()
                val summary = when (byte) {
                    "01" -> "OEM unlock state: ENABLED (persistent byte 0x7FFFF = 01)"
                    null -> "Could not read persistent byte"
                    else -> "OEM unlock state: NOT ENABLED (persistent byte 0x7FFFF = $byte). Turn on “OEM unlocking” in Developer options."
                }
                page.oemStateText.text = "$summary\n\n$out"
                unlockLog("OEM state:\n$out")
                refreshDevice()
            }
        }
        page.btnBackup.setOnClickListener {
            scope.launch {
                page.backupText.text = "backing up…"
                val r = withContext(Dispatchers.IO) { UnlockOps.backup(store.backupDir) }
                val out = r.output.trim()
                page.backupText.text = if (r.ok && out.contains("toolsfv-orig.bin")) "Backup saved to ${store.backupDir}\n\n$out" else "Backup failed:\n$out"
                unlockLog("backup:\n$out")
                refreshDevice()
            }
        }
        page.btnWrite.setOnClickListener { confirmAndWrite() }
        page.btnRestore.setOnClickListener { confirmAndRestore() }
        page.btnVerifyUnlock.setOnClickListener {
            scope.launch {
                page.verifyText.text = "checking…"
                val info = withContext(Dispatchers.IO) { DeviceDetector.detect(this@MainActivity, checkRoot = false) }
                val unlocked = info.isUnlocked
                page.verifyText.text = buildString {
                    append(if (unlocked) "UNLOCKED" else "NOT UNLOCKED")
                    append("\nflash.locked=${info.flashLocked.ifBlank { "?" }}")
                    append("\nverifiedbootstate=${info.verifiedBootState.ifBlank { "?" }}")
                    append("\nvbmeta.device_state=${info.vbmetaDeviceState.ifBlank { "?" }}")
                    append("\nulcnt=${info.ulcnt.ifBlank { "?" }}")
                    append("\nbootloader=${info.bootloader.ifBlank { "?" }}")
                    append("\nwarranty_bit=${info.warrantyBit.ifBlank { "?" }}")
                }
                unlockLog("verify: " + page.verifyText.text)
                refreshDevice()
            }
        }
        updateWriteButton()
    }

    private fun parseKv(out: String): Map<String, String> {
        val map = HashMap<String, String>()
        out.lineSequence().forEach { line ->
            val i = line.indexOf('=')
            if (i > 0) {
                val key = line.substring(0, i).trim()
                if (key.matches(Regex("[A-Z_]+"))) map[key] = line.substring(i + 1).trim()
            }
        }
        return map
    }

    private fun runPreflight() {
        if (busy) return
        scope.launch {
            b.pageUnlock.btnPreflight.isEnabled = false
            val raw = withContext(Dispatchers.IO) {
                UnlockOps.preflight(store.backupDir, savedPayload?.file?.absolutePath ?: "/nonexistent")
            }
            b.pageUnlock.btnPreflight.isEnabled = true
            preflightRaw = parseKv(raw.output)
            unlockLog("preflight:\n${raw.output.trim()}")
            recomputeGates()
        }
    }

    private fun evaluateGates(raw: Map<String, String>, saved: PayloadStore.SavedPayload?): List<Gate> {
        val v = verdict
        val profile = if (saved != null) acceptedProfiles().firstOrNull { it.id == saved.profileId } else expectedProfile()
        val g = ArrayList<Gate>()

        // 1. Device verdict
        val deviceOk = v?.canWrite == true
        g.add(Gate("Device allows toolsfv write", deviceOk, v?.badge ?: "device not checked yet"))

        // 2. Root
        val rootOk = raw["UID"] == "0"
        g.add(Gate("Root shell (uid=0)", rootOk, "uid=${raw["UID"] ?: "?"}"))

        // 3. Battery
        val bat = device.batteryPercent
        val batOk = bat >= 50
        g.add(Gate("Battery at least 50%", batOk, if (bat < 0) "battery level unknown" else "$bat%"))

        // 4. Payload
        val payloadSha = raw["PAYLOAD_SHA"] ?: "missing"
        val payloadSize = raw["PAYLOAD_SIZE"]?.toLongOrNull() ?: 0L
        var payloadOk = saved != null && profile != null && payloadMatchesDevice(saved)
        var payloadDetail = if (saved == null) "no payload built for this device" else "${saved.file.name} · ${saved.size} bytes"
        if (payloadOk && saved != null) {
            if (payloadSha != saved.sha256) {
                payloadOk = false; payloadDetail = "file on disk does not match saved sha256"
            } else if (payloadSize != saved.size.toLong()) {
                payloadOk = false; payloadDetail = "file size changed ($payloadSize vs ${saved.size})"
            } else if (saved.size <= 0 || saved.size % 512 != 0) {
                payloadOk = false; payloadDetail = "size ${saved.size} is not a multiple of the 512-byte FV block"
            } else if (profile == null) {
                payloadOk = false; payloadDetail = "payload profile does not match this device"
            } else if (profile.id != "generic" && !saved.verified) {
                payloadOk = false; payloadDetail = "payload is not the pinned verified hash for this profile"
            } else if (profile.id == "generic" && saved.profileId != "generic") {
                payloadOk = false; payloadDetail = "payload profile does not match"
            }
        }
        g.add(Gate("Payload verified on disk", payloadOk, payloadDetail))

        // 5. toolsfv partition
        val isBlock = raw["TARGET_BLOCK"] == "1"
        val targetSize = raw["TARGET_SIZE"]?.toLongOrNull() ?: 0L
        var targetOk = isBlock && targetSize > 0 && saved != null && targetSize >= saved.size.toLong()
        var targetDetail = "block=$isBlock size=${if (targetSize > 0) humanSize(targetSize) else "unknown"}"
        if (profile?.id == "s24u_byh2" && targetSize != TWO_MIB) {
            targetOk = false
            targetDetail = "expected 2 MiB toolsfv partition, got ${humanSize(targetSize)}"
        }
        g.add(Gate("toolsfv is a block device of the right size", targetOk, targetDetail))

        // 6. OEM unlock state
        val byte = raw["PERSISTENT_BYTE"]?.lowercase()
        val pdb = raw["PDB"] ?: ""
        val pdbSaysFalse = pdb.contains("OEM unlock state:", true) && !pdb.contains("true", true)
        val oemOk = byte == "01" && !pdbSaysFalse
        val oemDetail = "persistent 0x7FFFF=${byte ?: "unreadable"}" + if (pdbSaysFalse) ", persistent_data_block says false" else ""
        g.add(Gate("OEM unlocking enabled (persistent byte 01)", oemOk, oemDetail))

        // 7. Backup
        val curSha = raw["TOOLSFV_SHA"] ?: "missing"
        val backupSha = raw["BACKUP_SHA"] ?: "missing"
        val backupSize = raw["BACKUP_SIZE"]?.toLongOrNull() ?: 0L
        val backupOk = backupSha != "missing" && backupSha == curSha && backupSize == targetSize && backupSize > 0
        val backupDetail = if (backupSha == "missing") "no backup yet" else
            if (backupSha != curSha) "backup does not match current toolsfv" else
                if (backupSize != targetSize) "backup size differs from partition" else "sha256 ${backupSha.take(16)}… matches current toolsfv"
        g.add(Gate("toolsfv backup matches the live partition", backupOk, backupDetail))

        // 8. No pending OTA
        val otaCount = raw["OTA_COUNT"]?.toIntOrNull() ?: -1
        g.add(Gate("No pending OTA package", otaCount == 0, if (otaCount < 0) "could not check /data/ota_package" else "$otaCount file(s) in /data/ota_package"))

        // 9. User acknowledgement
        g.add(Gate("Data backed up, accounts removed, screen lock None, Auto Blocker off", acked, if (acked) "confirmed by you" else "tick the checkbox in step 4"))

        // 10. Unlock not already done
        g.add(Gate("Bootloader is still locked", !device.isUnlocked, "flash.locked=${device.flashLocked.ifBlank { "?" }}"))
        return g
    }

    private fun recomputeGates() {
        val raw = preflightRaw
        gates = if (raw == null) emptyList() else evaluateGates(raw, savedPayload)
        renderPreflight()
        updateWriteButton()
    }

    private fun renderPreflight() {
        val parent = b.pageUnlock.preflightRows
        parent.removeAllViews()
        if (preflightRaw == null) {
            val tv = TextView(this).apply {
                text = "Not run yet. Tap “Run all preflight checks”."
                setTextAppearance(R.style.OneUnlock_CardBody)
            }
            parent.addView(tv)
            return
        }
        for (gate in gates) {
            val tv = TextView(this).apply {
                text = (if (gate.ok) "✓  " else "✗  ") + gate.label + "\n      " + gate.detail
                setTextColor(ContextCompat.getColor(this@MainActivity, if (gate.ok) R.color.verdict_green else R.color.verdict_red))
                textSize = 13f
                setPadding(0, dp(4), 0, dp(4))
            }
            parent.addView(tv)
        }
    }

    private fun renderUnlockBanner() {
        val v = verdict ?: return
        val page = b.pageUnlock
        page.unlockBanner.text = if (v.canWrite) "${v.badge} · ${device.model}" else v.badge
        page.unlockBannerSub.text = if (v.canWrite) {
            "Follow the steps in order. Nothing is written until every preflight check passes and you confirm in step 4."
        } else {
            "${v.title}. ${v.summary}"
        }
        updateWriteButton()
    }

    private fun updateWriteButton() {
        val page = b.pageUnlock
        val v = verdict
        val saved = savedPayload
        val hasUsable = saved != null && payloadMatchesDevice(saved)
        val allGatesPass = gates.isNotEmpty() && gates.all { it.ok }
        val enabled = v?.canWrite == true && hasUsable && preflightRaw != null && allGatesPass && !busy
        page.btnWrite.isEnabled = enabled
        page.btnWrite.alpha = if (enabled) 1f else 0.45f
        page.btnRestore.isEnabled = v?.level != VerdictLevel.UNLOCKED && !busy
        page.btnRestore.alpha = if (page.btnRestore.isEnabled) 1f else 0.45f
        page.btnPreflight.isEnabled = !busy
    }

    private fun confirmAndWrite() {
        val v = verdict ?: return
        val saved = savedPayload
        val profile = expectedProfile()
        if (!v.canWrite || saved == null || profile == null || busy || preflightRaw == null || gates.isEmpty() || gates.any { !it.ok }) {
            unlockLog("Write blocked: run all preflight checks and clear every red item first.")
            return
        }
        val input = EditText(this).apply {
            hint = "Type WRITE"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            setSingleLine()
        }
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(8), dp(24), 0)
            addView(input)
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle("Write to toolsfv?")
            .setMessage(
                "This writes ${saved.file.name} (${saved.size} bytes) to /dev/block/by-name/toolsfv.\n\n" +
                    "sha256 ${saved.sha256}\n\n" +
                    "A bad write can leave the phone without Android or Download mode. " +
                    "Do not restart or power off while it runs. The app re-runs every safety check again right before writing.\n\n" +
                    "Type WRITE to continue."
            )
            .setView(container)
            .setPositiveButton("Write", null)
            .setNegativeButton("Cancel", null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                if (input.text.toString().trim() != "WRITE") {
                    input.error = "Type WRITE exactly"
                    return@setOnClickListener
                }
                dialog.dismiss()
                recheckThenWrite()
            }
        }
        dialog.show()
    }

    private fun recheckThenWrite() {
        if (busy) return
        busy = true
        updateWriteButton()
        b.pageUnlock.writeText.text = "Re-running all safety checks…"
        scope.launch {
            val info = withContext(Dispatchers.IO) { DeviceDetector.detect(this@MainActivity, checkRoot = true) }
            device = info
            verdict = VerdictEngine.evaluate(info, db)
            val saved = savedPayload
            val raw = withContext(Dispatchers.IO) {
                UnlockOps.preflight(store.backupDir, saved?.file?.absolutePath ?: "/nonexistent")
            }
            preflightRaw = parseKv(raw.output)
            gates = evaluateGates(preflightRaw!!, saved)
            renderPreflight()
            renderDevice()
            renderUnlockBanner()
            if (gates.isEmpty() || gates.any { !it.ok }) {
                busy = false
                updateWriteButton()
                b.pageUnlock.writeText.text = "WRITE BLOCKED — a safety check failed on re-check. Nothing was written. See the red items above."
                unlockLog("re-check blocked write:\n${raw.output.trim()}")
                return@launch
            }
            if (saved == null) {
                busy = false
                updateWriteButton()
                return@launch
            }
            executeWrite(saved)
        }
    }

    private fun executeWrite(saved: PayloadStore.SavedPayload) {
        val page = b.pageUnlock
        page.writeText.text = "WRITING… do not restart or power off"
        unlockLog("write: starting ${saved.file.name} (${saved.size} bytes)")
        scope.launch {
            val r = withContext(Dispatchers.IO) {
                UnlockOps.write(saved.file.absolutePath, saved.sha256, saved.size.toLong(), store.backupDir)
            }
            val out = r.output.trim()
            unlockLog("write output:\n$out")
            page.writeText.text = when {
                out.contains("WRITE_GOOD") -> "WRITE GOOD — payload verified in toolsfv, untouched tail verified.\nCopy the backup off the phone if you can, then go to step 5."
                out.contains("WRITE_NOT_NEEDED") -> "WRITE NOT NEEDED — the payload is already in toolsfv and matches its SHA-256."
                out.contains("WRITE_STOPPED") -> "WRITE STOPPED — nothing was written. See the log for the failed safety check."
                out.contains("RESTORED") -> "WRITE DIFFERS — the original toolsfv was restored from backup and verified. Do not restart until you read the log."
                out.contains("RESTORE_FAILED") -> "WRITE DIFFERS and RESTORE FAILED — do NOT restart or power off. Run Restore again, keep the phone charging."
                else -> "NO END SEEN — do not restart or power off. Wait a minute, check the log, then run Restore."
            }
            busy = false
            preflightRaw = null
            gates = emptyList()
            renderPreflight()
            updateWriteButton()
            if (out.contains("WRITE_GOOD") || out.contains("WRITE_NOT_NEEDED")) {
                unlockLog("Next: step 5 — Download mode unlock key sequence.")
            }
        }
    }

    private fun confirmAndRestore() {
        if (busy) return
        AlertDialog.Builder(this)
            .setTitle("Restore original toolsfv?")
            .setMessage("Writes the backed-up toolsfv back over /dev/block/by-name/toolsfv and verifies its SHA-256. Use this only before the bootloader unlock; after unlock do not touch toolsfv.")
            .setPositiveButton("Restore") { _, _ -> executeRestore() }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun executeRestore() {
        val page = b.pageUnlock
        busy = true
        updateWriteButton()
        page.restoreText.text = "restoring…"
        scope.launch {
            val r = withContext(Dispatchers.IO) { UnlockOps.restore(store.backupDir) }
            val out = r.output.trim()
            unlockLog("restore output:\n$out")
            page.restoreText.text = when {
                out.contains("RESTORE_GOOD") -> "RESTORE GOOD — toolsfv matches the saved backup."
                out.contains("NO_BACKUP") -> "No backup found. Run step 3 first."
                else -> "RESTORE FAILED — do not restart or power off; run Restore again."
            }
            busy = false
            preflightRaw = null
            gates = emptyList()
            renderPreflight()
            updateWriteButton()
        }
    }

    private fun unlockLog(line: String) {
        logLines.addLast(line)
        while (logLines.size > 25) logLines.removeFirst()
        b.pageUnlock.unlockLog.text = logLines.joinToString("\n\n")
    }

    // ------------------------------------------------------------------ guide page

    private fun buildGuideMatrix() {
        val parent = b.pageGuide.guideMatrix
        parent.removeAllViews()
        val grouped = LinkedHashMap<String, MutableList<DeviceModel>>()
        for (m in db.models.values) {
            val key = "${m.series}|${m.name}"
            grouped.getOrPut(key) { ArrayList() }.add(m)
        }
        val order = listOf("S23", "S24", "S25", "S26", "Z")
        val entries = grouped.entries.sortedBy { e ->
            val series = e.key.substringBefore("|")
            val idx = order.indexOf(series).let { if (it < 0) 99 else it }
            idx * 10 + if (e.value.first().name.contains("Ultra")) 3 else if (e.value.first().name.contains("+")) 2 else if (e.value.first().name.contains("Edge")) 4 else 1
        }
        for ((key, models) in entries) {
            val series = key.substringBefore("|")
            val first = models.first()
            val codes = models.map { it.code.removePrefix("SM-") }.joinToString(" · ")
            val (label, colorRes) = when (first.tier) {
                "confirmed" -> "CONFIRMED" to R.color.verdict_green
                "candidate_high" -> "CANDIDATE (HIGH)" to R.color.verdict_blue
                "candidate_likely" -> "CANDIDATE (LIKELY)" to R.color.verdict_blue
                "no_donor" -> "NO DONOR LOADER" to R.color.verdict_amber
                "not_applicable" -> "NOT APPLICABLE" to R.color.verdict_gray
                "ruled_out" -> "RULED OUT" to R.color.verdict_gray
                else -> first.tier.uppercase(Locale.US) to R.color.verdict_gray
            }
            val title = TextView(this).apply {
                text = "${first.name}  ·  $series"
                setTextAppearance(R.style.OneUnlock_CardTitle)
                setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 15f)
                setPadding(0, dp(10), 0, 0)
            }
            val status = TextView(this).apply {
                text = label
                setTextColor(ContextCompat.getColor(this@MainActivity, colorRes))
                textSize = 12f
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                setPadding(0, dp(3), 0, 0)
            }
            val details = TextView(this).apply {
                text = "$codes\n${first.soc}\n${first.note}"
                setTextAppearance(R.style.OneUnlock_CardBody)
                setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 12.5f)
                setPadding(0, dp(3), 0, dp(4))
            }
            parent.addView(title)
            parent.addView(status)
            parent.addView(details)
        }
    }

    // ------------------------------------------------------------------ helpers

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density + 0.5f).toInt()

    private fun humanSize(bytes: Long): String = when {
        bytes >= 1024 * 1024 -> String.format(Locale.US, "%.2f MiB (%d bytes)", bytes / 1048576.0, bytes)
        bytes >= 1024 -> String.format(Locale.US, "%.1f KiB (%d bytes)", bytes / 1024.0, bytes)
        else -> "$bytes bytes"
    }
}
