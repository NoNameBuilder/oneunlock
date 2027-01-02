package dev.oneunlock.app

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.provider.Settings
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.animation.DecelerateInterpolator
import android.view.animation.OvershootInterpolator
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import dev.oneunlock.app.core.BlInspection
import dev.oneunlock.app.core.BlPackageAnalyzer
import dev.oneunlock.app.core.BuildResult
import dev.oneunlock.app.core.DeviceDb
import dev.oneunlock.app.core.DeviceInfo
import dev.oneunlock.app.core.FirmwareParser
import dev.oneunlock.app.core.FirmwareStatus
import dev.oneunlock.app.core.DonorProfile
import dev.oneunlock.app.core.LoadPathStatus
import dev.oneunlock.app.core.LoaderPatcher
import dev.oneunlock.app.core.PatchProfile
import dev.oneunlock.app.core.PayloadBuilder
import dev.oneunlock.app.core.PayloadException
import dev.oneunlock.app.core.PayloadValidator
import dev.oneunlock.app.core.S23Builder
import dev.oneunlock.app.core.S23Latch
import dev.oneunlock.app.core.S23Profile
import dev.oneunlock.app.core.Verdict
import dev.oneunlock.app.core.VerdictEngine
import dev.oneunlock.app.core.VerdictLevel
import dev.oneunlock.app.databinding.ActivityMainBinding
import dev.oneunlock.app.system.BackupArchive
import dev.oneunlock.app.system.CrashReporter
import dev.oneunlock.app.system.DeviceDetector
import dev.oneunlock.app.system.PayloadStore
import dev.oneunlock.app.system.RootShell
import dev.oneunlock.app.system.S23BackupArchive
import dev.oneunlock.app.system.S23Ops
import dev.oneunlock.app.system.S23Partitions
import dev.oneunlock.app.system.S23Store
import dev.oneunlock.app.system.UnlockOps
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : AppCompatActivity() {

    data class Gate(val label: String, val ok: Boolean, val detail: String, val hint: String = "")

    private data class PickResult(
        val result: BuildResult,
        val profile: DonorProfile,
        val inspection: BlInspection,
        val currentBuildDonor: String? = null
    )

    private lateinit var b: ActivityMainBinding
    private lateinit var db: DeviceDb
    private lateinit var store: PayloadStore
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private var device = DeviceInfo()
    private var verdict: Verdict? = null
    private var savedPayload: PayloadStore.SavedPayload? = null
    private var lastInspection: BlInspection? = null
    private var lastDonorWarning: String? = null
    private var busy = false
    private var refreshJob: Job? = null

    private var preflightRaw: Map<String, String>? = null
    private var gates: List<Gate> = emptyList()
    private var acked: Boolean = false
    private var writeCompleted = false
    private var lastWriteOutput: String = ""
    private var liveBootloader: BlInspection? = null
    private var liveBootloaderNote: String? = null
    private var liveBootloaderBuild: String = ""
    private var currentPage = -1
    private var stepIndex = 0
    private lateinit var s23Store: S23Store
    private var s23Saved: S23Store.SavedS23? = null
    private var s23Profile: S23Profile? = null
    private var s23Raw: Map<String, String>? = null
    private var s23Gates: List<Gate> = emptyList()
    private var s23Acked = false
    private var s23PreflightJob: Job? = null
    private var s23PatchedVarstoreCacheSha: String? = null

    companion object {
        private const val REQ_PICK = 4101
        private const val REQ_EXPORT_BACKUP = 4102
        private const val REQ_IMPORT_BACKUP = 4103
        private const val REQ_S23_PICK_UEFI = 4104
        private const val REQ_S23_PICK_ABL = 4105
        private const val REQ_S23_EXPORT_BACKUP = 4106
        private const val REQ_S23_IMPORT_BACKUP = 4107
        private const val STEP_COUNT = 5
        private const val MAX_PICK_BYTES = 512L * 1024 * 1024
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = ActivityMainBinding.inflate(layoutInflater)
        setContentView(b.root)
        b.toolbarLayout.setTitle(getString(R.string.app_name))

        db = DeviceDb.parse(assets.open("device_db.json").bufferedReader().use { it.readText() })
        store = PayloadStore(this)
        s23Store = S23Store(this)
        savedPayload = store.current()
        s23Saved = s23Store.current()
        acked = getSharedPreferences("unlock", MODE_PRIVATE).getBoolean("ack", false)
        s23Acked = getSharedPreferences("unlock", MODE_PRIVATE).getBoolean("s23_ack", false)

        setupTabs()
        bindDevicePage()
        bindPayloadPage()
        bindUnlockPage()
        bindS23Panel()
        renderPreflight()
        renderStep()
        refreshDevice()
        showPendingCrashIfAny()
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    // ------------------------------------------------------------------ tabs

    private fun setupTabs() {
        val pages = listOf(b.pageDevice.root, b.pageUnlock.root)
        val ids = listOf(R.id.tab_device, R.id.tab_unlock)
        b.bottomTab.setOnMenuItemClickListener { item ->
            val idx = ids.indexOf(item.itemId)
            if (idx >= 0) {
                showPage(pages, idx)
                true
            } else false
        }
        b.bottomTab.setSelectedItem(ids[0])
        showPage(pages, 0)
    }

    private fun showPage(pages: List<View>, idx: Int) {
        if (idx == currentPage) return
        currentPage = idx
        pages.forEachIndexed { i, v ->
            v.animate().cancel()
            if (i != idx) {
                v.visibility = View.GONE
                v.alpha = 1f
                v.translationY = 0f
            }
        }
        val target = pages[idx]
        target.visibility = View.VISIBLE
        target.alpha = 0f
        target.translationY = dp(10).toFloat()
        target.animate()
            .alpha(1f)
            .translationY(0f)
            .setDuration(200)
            .setInterpolator(DecelerateInterpolator(1.5f))
            .start()
        animateCardsIn(target)
    }

    private fun animateCardsIn(page: View) {
        val inner = page as? ViewGroup ?: return
        for (i in 0 until inner.childCount) {
            val child = inner.getChildAt(i)
            child.animate().cancel()
            child.alpha = 0f
            child.translationY = dp(16).toFloat()
            child.animate()
                .alpha(1f)
                .translationY(0f)
                .setDuration(240)
                .setStartDelay((i * 40).toLong())
                .setInterpolator(DecelerateInterpolator(1.8f))
                .start()
        }
    }

    // ------------------------------------------------------------------ device page

    private fun bindDevicePage() {
    }

    private fun refreshDevice() {
        if (busy) return
        preflightRaw = null
        gates = emptyList()
        s23PreflightJob?.cancel()
        s23Raw = null
        s23Gates = emptyList()
        renderPreflight()
        renderS23()
        updateWriteButton()
        setBadge(getString(R.string.checking_badge), R.color.badge_gray, pulse = false)
        b.pageDevice.verdictSummary.text = ""
        refreshJob?.cancel()
        refreshJob = scope.launch {
            val info = try {
                withContext(Dispatchers.IO) { DeviceDetector.detect(this@MainActivity, checkRoot = true) }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Throwable) {
                DeviceInfo()
            }
            val scannedBuild = liveBootloaderBuild
            val live = try {
                withContext(Dispatchers.IO) {
                    if (info.isRooted && info.build.isNotBlank() && info.build != scannedBuild) {
                        DeviceDetector.scanLiveBootloader(this@MainActivity)
                    } else null
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Throwable) {
                null to ("live uefi scan failed: ${e.message ?: e.javaClass.simpleName}")
            }
            if (live != null) {
                liveBootloader = live.first
                liveBootloaderNote = live.second
                liveBootloaderBuild = info.build
            }
            device = info
            verdict = VerdictEngine.evaluate(info, db)
            renderDevice()
            renderPayloadRequirement()
            renderSavedPayload()
            renderS23()
            updateWriteButton()
            if (S23Builder.profileFor(device.model) != null && !busy) runS23Preflight(showBusy = false)
        }
    }

    private fun badgeColorFor(level: VerdictLevel): Int = when (level) {
        VerdictLevel.UNLOCKED, VerdictLevel.SUPPORTED -> R.color.badge_green
        VerdictLevel.CANDIDATE, VerdictLevel.UNIVERSAL, VerdictLevel.DOWNGRADE_PATH -> R.color.badge_blue
        VerdictLevel.PATCHED -> R.color.badge_red
        VerdictLevel.NO_DONOR, VerdictLevel.UNKNOWN -> R.color.badge_amber
        VerdictLevel.RULED_OUT, VerdictLevel.NOT_APPLICABLE, VerdictLevel.NOT_SAMSUNG -> R.color.badge_gray
    }

    private fun setBadge(text: String, colorRes: Int, pulse: Boolean = true) {
        val badge = b.pageDevice.verdictBadge
        badge.text = text
        badge.backgroundTintList = ColorStateList.valueOf(ContextCompat.getColor(this, colorRes))
        if (pulse) {
            badge.scaleX = 0.88f
            badge.scaleY = 0.88f
            badge.animate().scaleX(1f).scaleY(1f).setDuration(240)
                .setInterpolator(OvershootInterpolator(1.6f)).start()
        }
    }

    private fun displayName(d: DeviceInfo): String =
        d.marketName.ifBlank { db.model(d.model)?.name.orEmpty() }
            .ifBlank { d.model }
            .ifBlank { getString(R.string.state_unknown) }

    private fun renderDevice() {
        val v = verdict ?: return
        val d = device
        val unknown = getString(R.string.state_unknown)
        setBadge(v.badge, badgeColorFor(v.level))
        b.pageDevice.verdictTitle.text = displayName(d)
        b.pageDevice.verdictSummary.text = v.summary

        var delay = 0L
        fun row(parent: LinearLayout, labelRes: Int, value: String, mono: Boolean = false) {
            addRow(parent, getString(labelRes), value.ifBlank { unknown }, mono, delay)
            delay += 16
        }

        val hero = b.pageDevice.heroRows
        hero.removeAllViews()
        delay = 0
        row(hero, R.string.row_product, d.marketName.ifBlank { displayName(d) })
        row(hero, R.string.row_model, d.rawModel.ifBlank { d.model })

        val software = b.pageDevice.softwareRows
        software.removeAllViews()
        delay = 0
        val softwareText = listOfNotNull(
            d.oneUiVersion.takeIf { it.isNotBlank() }?.let { "One UI $it" },
            d.androidVersion.takeIf { it.isNotBlank() }?.let { "Android $it" }
        ).joinToString(" · ")
        row(software, R.string.row_software, softwareText)
        row(software, R.string.row_build, d.build)
        val sp = d.securityPatch.ifBlank { unknown }
        val spVendor = d.securityPatchVendor.takeIf { it.isNotBlank() && it != d.securityPatch }
        row(software, R.string.row_security_patch, if (spVendor != null) "$sp · vendor $spVendor" else sp)
        row(software, R.string.row_binary, d.firmware?.let { getString(R.string.value_binary, it.binaryLabel) } ?: getString(R.string.state_not_parsed))
        row(software, R.string.row_soc, d.soc)

        val status = b.pageDevice.statusRows
        status.removeAllViews()
        delay = 0
        val fwValue = when (d.firmwareStatus) {
            FirmwareStatus.ORIGINAL -> getString(R.string.fw_original)
            FirmwareStatus.UNLOCKED -> getString(R.string.fw_unlocked)
            FirmwareStatus.MODIFIED_BOOTLOADER -> getString(R.string.fw_modified_loader)
            FirmwareStatus.CUSTOM -> getString(R.string.fw_custom)
            FirmwareStatus.UNKNOWN -> getString(if (d.isUnlocked) R.string.state_unlocked else R.string.fw_unknown)
        }
        row(status, R.string.row_boot_state, fwValue)
        row(
            status, R.string.row_oem_unlock,
            when (d.persistentOemByte?.lowercase()) {
                "01" -> getString(R.string.state_oem_enabled)
                "00" -> getString(R.string.state_oem_disabled)
                null -> getString(R.string.state_oem_root)
                else -> getString(R.string.state_oem_unknown)
            }
        )
        row(status, R.string.row_root, getString(if (d.isRooted) R.string.state_root_short_ok else R.string.state_root_short_no))
        row(status, R.string.row_battery, if (d.batteryPercent >= 0) "${d.batteryPercent}%" else unknown)
        b.pageDevice.devicePostUnlockWarning.visibility = if (v.level == VerdictLevel.UNLOCKED) View.VISIBLE else View.GONE
    }

    private fun addRow(parent: LinearLayout, label: String, value: String, mono: Boolean = false, delay: Long = 0) {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(5), 0, dp(5))
        }
        val l = TextView(this).apply {
            text = label
            setTextAppearance(R.style.OneUnlock_RowLabel)
        }
        row.addView(l, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        val v = TextView(this).apply {
            text = value
            if (mono) {
                setTextAppearance(R.style.OneUnlock_Mono)
                gravity = Gravity.END
            } else {
                setTextAppearance(R.style.OneUnlock_RowValue)
            }
        }
        val lp = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, if (mono) 1.7f else 1.4f)
        lp.gravity = Gravity.END
        row.addView(v, lp)
        row.alpha = 0f
        row.translationY = dp(6).toFloat()
        row.animate().alpha(1f).translationY(0f).setDuration(200).setStartDelay(delay)
            .setInterpolator(DecelerateInterpolator()).start()
        parent.addView(row)
    }

    // ------------------------------------------------------------------ payload page

    private fun expectedProfile(): DonorProfile? {
        val v = verdict ?: return null
        if (!v.canBuildPayload) return null
        return db.profile(v.profileId) ?: DonorProfile.generic(device.model)
    }

    private fun applicablePatchProfiles(): List<PatchProfile> {
        val v = verdict ?: return emptyList()
        if (!v.canBuildPayload || device.model.isBlank()) return emptyList()
        val build = device.build.trim().uppercase()
        val pda = device.firmware?.pda?.trim()?.uppercase()
        return db.patchProfilesForModel(device.model).filter {
            it.sourceBuild.equals(build, ignoreCase = true) || it.sourceBuild.equals(pda, ignoreCase = true)
        }
    }

    private fun profileFor(saved: PayloadStore.SavedPayload?): DonorProfile? {
        if (saved == null) return expectedProfile()
        db.profile(saved.profileId)?.let { return it }
        db.patchProfile(saved.profileId)?.let { return it.toDonorProfile() }
        return if (saved.profileId == "generic") {
            DonorProfile.generic(device.model)
        } else null
    }

    private fun bindPayloadPage() {
        b.pageUnlock.btnPickFile.setOnClickListener { pickPayloadInput() }
    }

    private fun renderPayloadRequirement() {
        val v = verdict ?: return
        val page = b.pageUnlock
        val profile = expectedProfile()
        val patches = applicablePatchProfiles()
        if (profile == null && patches.isEmpty()) {
            page.payloadRequirement.text = getString(R.string.payload_disabled)
            page.payloadProfileNote.text = v.summary
            page.btnPickFile.isEnabled = false
            page.btnPickFile.alpha = 0.45f
            return
        }
        page.btnPickFile.isEnabled = true
        page.btnPickFile.alpha = 1f
        if (profile == null) {
            page.payloadRequirement.text = getString(R.string.payload_patch_required, patches.first().sourceBuild)
            page.payloadProfileNote.text = getString(R.string.payload_patch_hint)
        } else if (profile.id == "generic") {
            page.payloadRequirement.text = getString(R.string.payload_universal, device.model.ifBlank { "?" })
            page.payloadProfileNote.text = getString(
                R.string.payload_universal_cap, humanSize(profile.maxPartitionBytes.toLong())
            ) + "\n\n" + getString(R.string.payload_generic_warning)
        } else {
            page.payloadRequirement.text = getString(R.string.payload_required, profile.donorBuild ?: profile.id)
            page.payloadProfileNote.text = if (patches.isNotEmpty()) {
                getString(R.string.payload_pinned_or_patch_hint, profile.donorBuild ?: profile.id, patches.joinToString(", ") { it.sourceBuild })
            } else {
                getString(R.string.payload_pinned_hint)
            }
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
            showResultSection(getString(R.string.payload_error_title), R.color.verdict_red, getString(R.string.payload_error_failed, e.message ?: "no file picker"))
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (resultCode != RESULT_OK) return
        val uri: Uri = data?.data ?: return
        when (requestCode) {
            REQ_S23_PICK_UEFI -> { handleS23Pick(uri, true); return }
            REQ_S23_PICK_ABL -> { handleS23Pick(uri, false); return }
            REQ_S23_EXPORT_BACKUP -> { exportS23BackupTo(uri); return }
            REQ_S23_IMPORT_BACKUP -> { importS23BackupFrom(uri); return }
            REQ_EXPORT_BACKUP -> { exportBackupTo(uri); return }
            REQ_IMPORT_BACKUP -> { importBackupFrom(uri); return }
            REQ_PICK -> {}
            else -> return
        }
        val profile = expectedProfile()
        val patches = applicablePatchProfiles()
        if (profile == null && patches.isEmpty()) {
            showResultSection(getString(R.string.payload_error_title), R.color.verdict_red, getString(R.string.payload_no_builder))
            return
        }
        if (busy) return
        busy = true
        preflightRaw = null
        gates = emptyList()
        renderPreflight()
        updateWriteButton()
        b.pageUnlock.btnPickFile.isEnabled = false
        b.pageUnlock.btnPickFile.alpha = 0.45f
        scope.launch {
            try {
                val pick = withContext(Dispatchers.IO) {
                    val file = copyUriToCache(uri)
                    try {
                        val inspection = BlPackageAnalyzer.inspect(file)
                        if (inspection.loadPath != LoadPathStatus.VERIFIED) {
                            throw PayloadException(inspection.detail)
                        }
                        val patch = patches.firstOrNull {
                            it.inputAblSize == inspection.ablSize && it.inputAblSha256.equals(inspection.ablSha256, ignoreCase = true)
                        }
                        val result: BuildResult
                        val effective: DonorProfile
                        if (patch != null) {
                            result = LoaderPatcher.buildFile(file, patch)
                            effective = patch.toDonorProfile()
                        } else if (profile != null) {
                            result = PayloadBuilder.buildFile(file, profile)
                            effective = profile
                        } else {
                            throw PayloadException(
                                "This BL package does not match the patch profile for ${device.model} (${patches.joinToString(", ") { it.sourceBuild }}). Nothing was built."
                            )
                        }
                        val parsedDonors = PayloadBuilder.donorTokens(file)
                            .mapNotNull { FirmwareParser.parse(it, device.model) }
                        val donorBuild = effective.donorBuild ?: parsedDonors.firstOrNull()?.pda
                        store.save(result, effective, device.model, true, inspection.detail, donorBuild)
                        val currentBuildDonor = if (effective.id == "generic") {
                            val current = listOfNotNull(
                                device.firmware?.pda?.trim()?.uppercase(),
                                device.build.trim().uppercase()
                            ).filter { it.isNotBlank() }
                            parsedDonors
                                .map { it.pda }
                                .firstOrNull { pda -> current.any { it == pda.uppercase() } }
                        } else null
                        PickResult(result, effective, inspection, currentBuildDonor)
                    } finally {
                        file.delete()
                    }
                }
                lastInspection = pick.inspection
                lastDonorWarning = if (pick.profile.id == "generic" && pick.currentBuildDonor != null) {
                    getString(R.string.generic_current_build_warning, pick.currentBuildDonor)
                } else null
                savedPayload = store.current()
                writeCompleted = false
                lastWriteOutput = ""
                preflightRaw = null
                gates = emptyList()
                renderPayloadResult(pick.result, pick.profile, savedPayload?.file ?: File(""), savedPayload?.donorBuild)
                renderPreflight()
            } catch (e: PayloadException) {
                showResultSection(getString(R.string.payload_error_title), R.color.verdict_red, e.message ?: "payload build failed")
            } catch (e: Exception) {
                showResultSection(getString(R.string.payload_error_title), R.color.verdict_red, getString(R.string.payload_error_failed, e.message ?: e.javaClass.simpleName))
            } finally {
                busy = false
                renderPayloadRequirement()
                updateWriteButton()
            }
        }
    }

    private fun copyUriToCache(uri: Uri): File {
        val displayName = try {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            }
        } catch (_: Exception) {
            null
        }
        val rawName = displayName?.substringAfterLast('/')?.takeIf { it.isNotBlank() }
            ?: uri.lastPathSegment?.substringAfterLast('/')?.takeIf { it.isNotBlank() }
            ?: "input.bin"
        val safe = rawName.replace(Regex("[^A-Za-z0-9._-]"), "_").ifBlank { "input.bin" }
        val out = File(cacheDir, "picked_$safe")
        try {
            val input = contentResolver.openInputStream(uri)
                ?: throw java.io.IOException("Cannot open the selected file")
            input.use { ins ->
                val usable = cacheDir.usableSpace
                out.outputStream().use { os ->
                    val buf = ByteArray(64 * 1024)
                    var total = 0L
                    while (true) {
                        val r = ins.read(buf)
                        if (r < 0) break
                        total += r
                        if (total > MAX_PICK_BYTES) {
                            throw PayloadException("Selected file is larger than 512 MiB; pick the BL package for your model.")
                        }
                        if (usable > 0 && total > usable) {
                            throw PayloadException("Not enough free storage to stage the selected file.")
                        }
                        os.write(buf, 0, r)
                    }
                }
            }
            return out
        } catch (e: Throwable) {
            try {
                out.delete()
            } catch (_: Exception) {
            }
            throw e
        }
    }

    private fun exportBackup() {
        if (busy) return
        val primary = File(store.backupDir, "toolsfv-orig.bin")
        if (!primary.isFile) {
            Toast.makeText(this, R.string.not_backed_up, Toast.LENGTH_SHORT).show()
            return
        }
        val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "application/zip"
            putExtra(Intent.EXTRA_TITLE, "oneunlock-backup.zip")
        }
        try {
            startActivityForResult(intent, REQ_EXPORT_BACKUP)
        } catch (e: Exception) {
            Toast.makeText(this, getString(R.string.backup_export_failed, e.message ?: e.javaClass.simpleName), Toast.LENGTH_LONG).show()
        }
    }

    private fun exportBackupTo(uri: Uri) {
        if (busy) return
        busy = true
        updateWriteButton()
        scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    val primary = File(store.backupDir, "toolsfv-orig.bin")
                    if (!primary.isFile) throw IOException("no backup")
                    val actualSha = BackupArchive.sha256File(primary, BackupArchive.MAX_TOOLS_BYTES)
                    val storedSha = store.backupSha()
                    if (storedSha.isNotEmpty() && storedSha != actualSha) throw IOException("backup checksum mismatch")
                    val storedSize = store.backupSize()
                    if (storedSize >= 0L && storedSize != primary.length()) throw IOException("backup size mismatch")
                    val persistent = File(store.backupDir, "persistent-orig.bin")
                    val os = contentResolver.openOutputStream(uri) ?: throw IOException("cannot open output")
                    os.use { out ->
                        BackupArchive.writeArchive(out, primary, persistent.takeIf { it.isFile })
                    }
                }
                renderBackupStatus()
                Toast.makeText(this@MainActivity, R.string.backup_exported, Toast.LENGTH_LONG).show()
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Throwable) {
                Toast.makeText(this@MainActivity, getString(R.string.backup_export_failed, e.message ?: e.javaClass.simpleName), Toast.LENGTH_LONG).show()
            } finally {
                busy = false
                updateWriteButton()
            }
        }
    }

    private fun importBackup() {
        if (busy) return
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
        }
        try {
            startActivityForResult(intent, REQ_IMPORT_BACKUP)
        } catch (e: Exception) {
            Toast.makeText(this, getString(R.string.backup_import_failed, e.message ?: e.javaClass.simpleName), Toast.LENGTH_LONG).show()
        }
    }

    private fun moveFileAtomic(tmp: File, target: File) {
        if (tmp.renameTo(target)) return
        tmp.copyTo(target, overwrite = true)
        tmp.delete()
    }

    private fun importBackupFrom(uri: Uri) {
        if (busy) return
        busy = true
        updateWriteButton()
        val dir = File(store.backupDir)
        val toolsTmp = File(dir, "toolsfv-orig.bin.import")
        val persistentTmp = File(dir, "persistent-orig.bin.import")
        scope.launch {
            try {
                var secondaryOk = false
                withContext(Dispatchers.IO) {
                    dir.mkdirs()
                    val input = contentResolver.openInputStream(uri) ?: throw IOException("cannot open input")
                    val extracted = input.use { BackupArchive.extract(it, toolsTmp, persistentTmp) }
                    val profileSize = expectedProfile()?.partitionSizeBytes?.takeIf { it > 0L }
                    val deviceSize = device.toolsfvSizeBytes.takeIf { it > 0L }
                    if (profileSize != null && extracted.toolsSize != profileSize) throw IOException("backup size does not match toolsfv")
                    if (deviceSize != null && extracted.toolsSize != deviceSize) throw IOException("backup size does not match toolsfv")
                    val storedSha = store.backupSha()
                    if (storedSha.isNotEmpty() && storedSha != extracted.toolsSha256) throw IOException("does not match existing backup checksum")
                    moveFileAtomic(toolsTmp, File(dir, "toolsfv-orig.bin"))
                    if (extracted.persistentSize != null) {
                        moveFileAtomic(persistentTmp, File(dir, "persistent-orig.bin"))
                    } else {
                        File(dir, "persistent-orig.bin").delete()
                    }
                    val created = if (extracted.manifest.created > 0L) extracted.manifest.created else System.currentTimeMillis()
                    store.saveBackupMeta(extracted.toolsSha256, extracted.toolsSize, created)
                    val sync = UnlockOps.syncSecondary(store.backupDir)
                    secondaryOk = sync.ok && sync.output.contains("SYNC_OK")
                }
                renderBackupStatus()
                preflightRaw = null
                gates = emptyList()
                renderPreflight()
                updateWriteButton()
                Toast.makeText(
                    this@MainActivity,
                    if (secondaryOk) R.string.backup_imported else R.string.backup_imported_secondary_failed,
                    Toast.LENGTH_LONG
                ).show()
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Throwable) {
                Toast.makeText(this@MainActivity, getString(R.string.backup_import_failed, e.message ?: e.javaClass.simpleName), Toast.LENGTH_LONG).show()
            } finally {
                toolsTmp.delete()
                persistentTmp.delete()
                busy = false
                updateWriteButton()
            }
        }
    }

    private fun renderBackupStatus() {
        val page = b.pageUnlock
        val f = File(store.backupDir, "toolsfv-orig.bin")
        val sha = store.backupSha()
        val storedSize = store.backupSize()
        val sizeMatches = f.isFile && (storedSize < 0L || f.length() == storedSize)
        val size = if (f.isFile) f.length() else storedSize
        val time = store.backupTime()
        page.backupText.text = when {
            !f.isFile -> getString(R.string.not_backed_up)
            sha.isEmpty() || !sizeMatches -> getString(R.string.backup_present_unverified)
            else -> {
                val stamp = if (time > 0) SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(Date(time)) else getString(R.string.state_unknown)
                getString(R.string.backup_verified_summary, sha, size, stamp)
            }
        }
        page.btnCopyBackupSha.visibility = if (sha.isNotEmpty() && f.isFile && sizeMatches) View.VISIBLE else View.GONE
    }

    private fun copyBackupSha() {
        val sha = store.backupSha()
        if (sha.isEmpty()) return
        try {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("OneUnlock backup sha256", sha))
            Toast.makeText(this, R.string.backup_sha_copied, Toast.LENGTH_SHORT).show()
        } catch (_: Exception) {
        }
    }

    private fun openSettings(intent: Intent) {
        try {
            startActivity(intent)
        } catch (_: Exception) {
            try {
                startActivity(Intent(Settings.ACTION_SETTINGS))
            } catch (_: Exception) {
            }
        }
    }

    private fun showResultSection(title: String, colorRes: Int, body: String) {
        val page = b.pageUnlock
        page.payloadResultSection.visibility = View.VISIBLE
        page.payloadResultTitle.text = title
        page.payloadResultTitle.setTextColor(ContextCompat.getColor(this, colorRes))
        page.payloadResultBody.text = body
        page.payloadResultSection.alpha = 0f
        page.payloadResultSection.translationY = dp(8).toFloat()
        page.payloadResultSection.animate().alpha(1f).translationY(0f)
            .setDuration(200).setInterpolator(DecelerateInterpolator(1.6f)).start()
    }

    private fun verifiedText(verifiedExact: Boolean, profileVerified: Boolean): String = when {
        verifiedExact -> getString(R.string.payload_verified_yes)
        profileVerified -> getString(R.string.payload_verified_shape)
        else -> getString(R.string.payload_verified_no)
    }

    private fun renderPayloadResult(result: BuildResult, profile: DonorProfile, saved: File, donorBuild: String?) {
        val body = buildString {
            append(getString(R.string.payload_field_file) + ": " + result.outputName + "\n")
            append(getString(R.string.payload_field_size) + ": " + result.size + " bytes\n")
            append(getString(R.string.payload_field_sha) + ": " + result.sha256 + "\n")
            donorBuild?.takeIf { it.isNotBlank() }?.let {
                append(getString(R.string.payload_field_donor) + ": " + it + "\n")
            }
            append(getString(R.string.payload_field_verified) + ": " + verifiedText(result.verifiedExact, profile.verified))
            append("\n" + getString(R.string.gate_load_path) + ": " + getString(R.string.load_path_verified_short))
            if (profile.id == "generic") append("\n\n" + getString(R.string.payload_generic_warning))
            lastDonorWarning?.let { append("\n\n" + it) }
        }
        val title = getString(if (result.verifiedExact) R.string.payload_ok_title else R.string.payload_built_title)
        showResultSection(title, if (result.verifiedExact) R.color.verdict_green else R.color.verdict_blue, body)
        updateWriteButton()
    }

    private fun payloadMatchesDevice(saved: PayloadStore.SavedPayload): Boolean {
        if (saved.deviceModel != device.model || device.model.isBlank()) return false
        if (!saved.loadPathVerified) return false
        val profile = expectedProfile()
        if (profile != null && saved.profileId == profile.id) {
            if (profile.id == "generic") {
                val parsed = FirmwareParser.parse(saved.donorBuild, device.model) ?: return false
                if (PayloadBuilder.genericDonorProblem(parsed, device.model) != null) return false
                return saved.size in 1..profile.maxPartitionBytes && saved.size % 512 == 0
            }
            val pinned = profile.outputSha256 ?: return false
            val size = profile.outputSize ?: return false
            return saved.verified && saved.size == size && saved.sha256.equals(pinned, ignoreCase = true)
        }
        val patch = db.patchProfile(saved.profileId) ?: return false
        if (!saved.sha256.equals(patch.outputSha256, ignoreCase = true) || saved.size != patch.outputSize) return false
        return saved.verified && applicablePatchProfiles().any { it.id == patch.id }
    }

    private fun renderSavedPayload() {
        val saved = savedPayload
        if (saved == null || !payloadMatchesDevice(saved)) {
            b.pageUnlock.payloadResultSection.visibility = View.GONE
            updateWriteButton()
            return
        }
        val body = buildString {
            append(getString(R.string.payload_field_file) + ": " + saved.file.name + "\n")
            append(getString(R.string.payload_field_size) + ": " + saved.size + " bytes\n")
            append(getString(R.string.payload_field_sha) + ": " + saved.sha256 + "\n")
            saved.donorBuild.takeIf { it.isNotBlank() }?.let {
                append(getString(R.string.payload_field_donor) + ": " + it + "\n")
            }
            append(getString(R.string.payload_field_verified) + ": " + getString(if (saved.verified) R.string.payload_verified_yes else R.string.payload_verified_no))
            append("\n" + getString(R.string.gate_load_path) + ": " + getString(if (saved.loadPathVerified) R.string.load_path_verified_short else R.string.load_path_unverified_short))
            db.patchProfile(saved.profileId)?.let { patch ->
                append("\n" + getString(R.string.payload_patched_loader, patch.sourceBuild))
            }
            if (saved.profileId == "generic") append("\n\n" + getString(R.string.payload_generic_warning))
        }
        val title = getString(if (saved.verified) R.string.payload_ok_title else R.string.payload_saved_title)
        showResultSection(title, if (saved.verified) R.color.verdict_green else R.color.verdict_blue, body)
        updateWriteButton()
    }

    // ------------------------------------------------------------------ unlock steps

    private fun bindUnlockPage() {
        val page = b.pageUnlock
        page.chkAcknowledge.isChecked = acked
        page.chkAcknowledge.setOnCheckedChangeListener { _, checked ->
            acked = checked
            getSharedPreferences("unlock", MODE_PRIVATE).edit().putBoolean("ack", checked).apply()
            recomputeGates()
        }
        page.btnPrev.setOnClickListener { if (!busy && stepIndex > 0) { stepIndex--; renderStep() } }
        page.btnNext.setOnClickListener {
            if (!busy && stepIndex < STEP_COUNT - 1 && currentStepCompleted()) {
                stepIndex++
                renderStep()
            }
        }
        page.btnPreflight.setOnClickListener { runPreflight() }
        page.btnDryRun.setOnClickListener { runDryRun() }
        page.btnDiagnostics.setOnClickListener { shareDiagnostics() }
        page.btnRelock.setOnClickListener { confirmRelock() }
        page.btnCheckRoot.setOnClickListener {
            if (busy) return@setOnClickListener
            busy = true
            updateWriteButton()
            scope.launch {
                try {
                    page.rootStateText.text = getString(R.string.root_checking)
                    val rooted = withContext(Dispatchers.IO) { RootShell.isRootAvailable() }
                    page.rootStateText.text = getString(if (rooted) R.string.root_ok else R.string.root_missing)
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (_: Throwable) {
                    page.rootStateText.text = getString(R.string.root_missing)
                } finally {
                    busy = false
                    updateWriteButton()
                    refreshDevice()
                }
            }
        }
        page.btnEnableOem.setOnClickListener {
            if (busy) return@setOnClickListener
            busy = true
            updateWriteButton()
            scope.launch {
                try {
                    page.oemStateText.text = getString(R.string.oem_running)
                    val r = withContext(Dispatchers.IO) { UnlockOps.enableOemProps() }
                    page.oemStateText.text = r.output.trim().ifBlank { "no output" }
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    page.oemStateText.text = getString(R.string.action_failed, e.message ?: e.javaClass.simpleName)
                } finally {
                    busy = false
                    updateWriteButton()
                    refreshDevice()
                }
            }
        }
        page.btnOpenDev.setOnClickListener {
            try {
                startActivity(Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS))
            } catch (_: Exception) {
                try {
                    startActivity(Intent(Settings.ACTION_SETTINGS))
                } catch (_: Exception) {
                }
            }
        }
        page.btnVerifyOem.setOnClickListener {
            if (busy) return@setOnClickListener
            busy = true
            updateWriteButton()
            scope.launch {
                try {
                    page.oemStateText.text = getString(R.string.checking)
                    val r = withContext(Dispatchers.IO) { UnlockOps.oemState() }
                    val out = r.output.trim()
                    val byte = Regex("(?m)^PERSISTENT_BYTE=([0-9a-fA-F]+)\\s*$").find(out)?.groupValues?.get(1)?.lowercase()
                    val summary = when (byte) {
                        "01" -> getString(R.string.oem_enabled)
                        null -> getString(R.string.oem_unreadable)
                        else -> getString(R.string.oem_disabled, byte)
                    }
                    page.oemStateText.text = summary + "\n\n" + out
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    page.oemStateText.text = getString(R.string.action_failed, e.message ?: e.javaClass.simpleName)
                } finally {
                    busy = false
                    updateWriteButton()
                    refreshDevice()
                }
            }
        }
        page.btnBackup.setOnClickListener {
            if (busy) return@setOnClickListener
            if (verdict?.level == VerdictLevel.UNLOCKED) {
                page.backupText.text = getString(R.string.write_not_needed)
                return@setOnClickListener
            }
            busy = true
            updateWriteButton()
            scope.launch {
                page.backupText.text = getString(R.string.backup_running)
                try {
                    val r = withContext(Dispatchers.IO) { UnlockOps.backup(store.backupDir) }
                    val out = r.output.trim()
                    val backupSha = UnlockOps.parseBackupSha(out)
                    if (r.ok && out.contains("toolsfv-orig.bin") && out.contains("BACKUP_VERIFIED=1") && backupSha != null) {
                        val backupFile = File(store.backupDir, "toolsfv-orig.bin")
                        store.saveBackupMeta(backupSha, backupFile.length())
                        renderBackupStatus()
                    } else {
                        page.backupText.text = getString(R.string.backup_failed) + ":\n" + out
                    }
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (_: Throwable) {
                    page.backupText.text = getString(R.string.backup_failed)
                } finally {
                    busy = false
                    updateWriteButton()
                    refreshDevice()
                }
            }
        }
        page.btnExportBackup.setOnClickListener { exportBackup() }
        page.btnImportBackup.setOnClickListener { importBackup() }
        page.btnCopyBackupSha.setOnClickListener { copyBackupSha() }
        page.btnSecuritySettings.setOnClickListener { openSettings(Intent(Settings.ACTION_SECURITY_SETTINGS)) }
        page.btnSoftwareUpdate.setOnClickListener { openSettings(Intent("android.settings.SYSTEM_UPDATE_SETTINGS")) }
        page.btnWrite.setOnClickListener { confirmAndWrite() }
        page.btnRestore.setOnClickListener { confirmAndRestore() }
        page.btnVerifyUnlock.setOnClickListener {
            if (busy) return@setOnClickListener
            busy = true
            updateWriteButton()
            scope.launch {
                try {
                    page.verifyText.text = getString(R.string.checking)
                    val info = try {
                        withContext(Dispatchers.IO) { DeviceDetector.detect(this@MainActivity, checkRoot = false) }
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (_: Throwable) {
                        DeviceInfo()
                    }
                    page.verifyText.text = buildString {
                        append(getString(if (info.isUnlocked) R.string.verify_unlocked else R.string.verify_not_unlocked))
                        append("\nflash.locked=" + info.flashLocked.ifBlank { "?" })
                        append("\nverifiedbootstate=" + info.verifiedBootState.ifBlank { "?" })
                        append("\nvbmeta.device_state=" + info.vbmetaDeviceState.ifBlank { "?" })
                        append("\nwarranty_bit=" + info.warrantyBit.ifBlank { "?" })
                        append("\nbootloader=" + info.bootloader.ifBlank { "?" })
                        append("\nfirmware=" + info.firmwareStatus)
                    }
                } finally {
                    busy = false
                    updateWriteButton()
                    refreshDevice()
                }
            }
        }
        renderBackupStatus()
        updateWriteButton()
    }

    private fun renderStep() {
        val page = b.pageUnlock
        val steps = listOf(page.stepPayload, page.stepPrepare, page.stepBackup, page.stepWrite, page.stepUnlock)
        val names = listOf(
            R.string.step_name_payload, R.string.step_name_prepare, R.string.step_name_backup,
            R.string.step_name_write, R.string.step_name_unlock
        )
        page.stepTitle.text = getString(R.string.step_pager_title, stepIndex + 1, STEP_COUNT, getString(names[stepIndex]))
        steps.forEachIndexed { i, v ->
            v.animate().cancel()
            if (i != stepIndex) {
                v.visibility = View.GONE
                v.alpha = 1f
                v.translationY = 0f
            }
        }
        val active = steps[stepIndex]
        active.visibility = View.VISIBLE
        active.alpha = 0f
        active.translationY = dp(8).toFloat()
        active.animate().alpha(1f).translationY(0f).setDuration(180)
            .setInterpolator(DecelerateInterpolator(1.5f)).start()
        page.btnPrev.isEnabled = stepIndex > 0
        page.btnPrev.alpha = if (page.btnPrev.isEnabled) 1f else 0.35f
        page.btnNext.visibility = if (stepIndex < STEP_COUNT - 1) View.VISIBLE else View.INVISIBLE
        if (stepIndex == 2) renderBackupStatus()
        updateWriteButton()
    }

    private fun parseKv(out: String): Map<String, String> {
        val map = HashMap<String, String>()
        out.lineSequence().forEach { line ->
            val i = line.indexOf('=')
            if (i > 0) {
                val key = line.substring(0, i).trim()
                if (key.matches(Regex("[A-Z0-9_]+"))) map[key] = line.substring(i + 1).trim()
            }
        }
        return map
    }

    private fun runPreflight() {
        if (busy) return
        busy = true
        preflightRaw = null
        gates = emptyList()
        renderPreflight()
        updateWriteButton()
        scope.launch {
            try {
                val info = withContext(Dispatchers.IO) { DeviceDetector.detect(this@MainActivity, checkRoot = true) }
                device = info
                verdict = VerdictEngine.evaluate(info, db)
                savedPayload = store.current()
                val saved = savedPayload
                val raw = withContext(Dispatchers.IO) {
                    UnlockOps.preflight(store.backupDir, saved?.file?.absolutePath ?: "/nonexistent")
                }
                preflightRaw = parseKv(raw.output)
                renderDevice()
                renderPayloadRequirement()
                renderSavedPayload()
                recomputeGates()
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Throwable) {
                Toast.makeText(
                    this@MainActivity,
                    getString(R.string.action_failed, e.message ?: e.javaClass.simpleName),
                    Toast.LENGTH_LONG
                ).show()
            } finally {
                busy = false
                updateWriteButton()
            }
        }
    }

    private fun evaluateGates(raw: Map<String, String>, saved: PayloadStore.SavedPayload?): List<Gate> {
        val v = verdict
        val profile = profileFor(saved)
        val g = ArrayList<Gate>()

        g.add(Gate(getString(R.string.gate_device), v?.canWrite == true, v?.badge ?: "?", getString(R.string.hint_device)))

        val rootOk = raw["UID"] == "0"
        g.add(Gate(getString(R.string.gate_root), rootOk, "uid=" + (raw["UID"] ?: "?"), getString(R.string.hint_root)))

        val toolsOk = raw["TOOLS_OK"] == "1"
        val missingTools = raw["TOOLS_MISSING"].orEmpty().trim()
        g.add(Gate(
            getString(R.string.gate_tools), toolsOk,
            if (toolsOk) "dd, blockdev, sha256sum, od, sync, readlink, stat, cut, tr, wc, awk, df, mv, mkdir, head, cat, ls, tail, id, getprop, cmd"
            else getString(R.string.gate_tools_missing, missingTools),
            getString(R.string.hint_tools)
        ))

        val batRaw = raw["BAT_CAP"]?.toIntOrNull() ?: -1
        val bat = if (batRaw in 0..100) batRaw else -1
        val charge = getString(if (device.charging) R.string.hint_charging else R.string.hint_not_charging)
        g.add(Gate(getString(R.string.gate_battery), bat >= 20, if (bat < 0) getString(R.string.state_unknown) else "$bat%", getString(R.string.hint_battery, charge)))

        val payloadSha = raw["PAYLOAD_SHA"] ?: "missing"
        val payloadSize = raw["PAYLOAD_SIZE"]?.toLongOrNull() ?: 0L
        var payloadOk = saved != null && profile != null && payloadMatchesDevice(saved)
        var payloadDetail = if (saved == null) getString(R.string.gate_no_payload) else saved.file.name + " · " + saved.size + " bytes"
        if (payloadOk && saved != null) {
            if (payloadSha != saved.sha256) {
                payloadOk = false; payloadDetail = getString(R.string.gate_payload_sha_changed)
            } else if (payloadSize != saved.size.toLong()) {
                payloadOk = false; payloadDetail = getString(R.string.gate_payload_size_changed, payloadSize, saved.size.toLong())
            } else if (saved.size <= 0 || saved.size % 512 != 0) {
                payloadOk = false; payloadDetail = getString(R.string.gate_payload_unaligned, saved.size)
            } else if (profile == null) {
                payloadOk = false; payloadDetail = getString(R.string.gate_payload_profile_mismatch)
            } else if (profile.id != "generic" && !saved.verified) {
                payloadOk = false; payloadDetail = getString(R.string.gate_payload_unverified)
            } else if (profile.id == "generic" && saved.profileId != "generic") {
                payloadOk = false; payloadDetail = getString(R.string.gate_payload_profile_mismatch2)
            }
        }
        g.add(Gate(getString(R.string.gate_payload), payloadOk, payloadDetail, getString(R.string.hint_payload)))

        var structOk = false
        var structDetail = getString(R.string.gate_no_payload)
        if (saved != null && profile != null && payloadMatchesDevice(saved)) {
            val vr = PayloadValidator.validate(saved.file, profile, saved.size)
            structOk = vr.ok
            structDetail = vr.reason
        }
        g.add(Gate(getString(R.string.gate_structure), structOk, structDetail, getString(R.string.hint_payload)))

        val loadOk = saved?.loadPathVerified == true
        val loadDetail = when {
            saved == null -> getString(R.string.gate_no_payload)
            loadOk -> saved.loadPathDetail.ifBlank { getString(R.string.load_path_verified_short) }
            else -> saved.loadPathDetail.ifBlank { getString(R.string.load_path_unverified_short) }
        }
        g.add(Gate(getString(R.string.gate_load_path), loadOk, loadDetail, getString(R.string.hint_payload)))

        val isBlock = raw["TARGET_BLOCK"] == "1"
        val targetSize = raw["TARGET_SIZE"]?.toLongOrNull() ?: 0L
        val targetPartName = raw["TARGET_PARTNAME"].orEmpty()
        val targetRo = raw["TARGET_RO"].orEmpty()
        val targetSectors = raw["TARGET_SECTORS"]?.toLongOrNull() ?: -1L
        var targetOk = isBlock && targetSize > 0 && saved != null && targetSize >= saved.size.toLong() &&
            targetPartName == "toolsfv" && targetRo == "0" && targetSectors > 0 && targetSectors * 512L == targetSize
        val targetSizeText = if (targetSize > 0) humanSize(targetSize) else getString(R.string.state_unknown)
        var targetDetail = getString(
            R.string.gate_target_detail,
            isBlock.toString(), targetPartName.ifBlank { "?" }, targetRo.ifBlank { "?" }, targetSizeText, targetSectors
        )
        if (profile?.partitionSizeBytes != null && targetSize != profile.partitionSizeBytes) {
            targetOk = false
            targetDetail = getString(R.string.gate_target_expected, humanSize(profile.partitionSizeBytes), humanSize(targetSize))
        }
        g.add(Gate(getString(R.string.gate_target), targetOk, targetDetail, getString(R.string.hint_target)))

        val distinctOk = raw["TARGET_DISTINCT"] == "1"
        val conflict = raw["CONFLICT_PART"]
        val distinctDetail = "real=" + (raw["TARGET_REAL"] ?: "?") + " majmin=" + (raw["TARGET_MAJMIN"] ?: "?") + if (conflict != null) " conflict=$conflict" else ""
        g.add(Gate(getString(R.string.gate_distinct), distinctOk, distinctDetail, getString(R.string.hint_target)))

        val byte = raw["PERSISTENT_BYTE"]?.lowercase()
        val pdb = raw["PDB"] ?: ""
        val pdbState = Regex("OEM unlock state:\\s*(true|false)", RegexOption.IGNORE_CASE)
            .find(pdb)?.groupValues?.get(1)?.lowercase()
        val pdbSaysFalse = pdbState == "false"
        val oemOk = byte == "01" && !pdbSaysFalse
        val pdbPath = raw["PERSISTENT_PATH"]?.takeIf { it.isNotBlank() } ?: "ro.frp.pst"
        val oemDetail = pdbPath + " last byte=" + (byte ?: "?") + if (pdbSaysFalse) ", persistent_data_block says false" else ""
        g.add(Gate(getString(R.string.gate_oem), oemOk, oemDetail, getString(R.string.hint_oem)))

        val curSha = raw["TOOLSFV_SHA"] ?: "missing"
        val backupSha = raw["BACKUP_SHA"] ?: "missing"
        val backupSize = raw["BACKUP_SIZE"]?.toLongOrNull() ?: 0L
        val storedBackupSha = store.backupSha()
        val backupOk = backupSha != "missing" && backupSha == curSha && backupSize == targetSize && backupSize > 0 &&
            storedBackupSha == backupSha
        val backupDetail = if (backupSha == "missing") getString(R.string.gate_no_backup) else
            if (backupSha != curSha) getString(R.string.gate_backup_mismatch) else
                if (backupSize != targetSize) getString(R.string.gate_backup_size) else
                    if (storedBackupSha != backupSha) getString(R.string.gate_backup_not_stored) else
                        getString(R.string.gate_backup_match, backupSha.take(16))
        val backupHint = if (backupSha != "missing" && backupSha == curSha && storedBackupSha != backupSha) {
            getString(R.string.hint_backup_reverify)
        } else getString(R.string.hint_backup)
        g.add(Gate(getString(R.string.gate_backup), backupOk, backupDetail, backupHint))

        val backup2Sha = raw["BACKUP2_SHA"] ?: "missing"
        val backup2Size = raw["BACKUP2_SIZE"]?.toLongOrNull() ?: 0L
        val backup2Ok = backup2Sha != "missing" && backup2Sha == curSha && backup2Size == targetSize && backup2Size > 0
        val backup2Detail = if (backup2Sha == "missing") getString(R.string.gate_backup2_none) else
            if (backup2Sha != curSha) getString(R.string.gate_backup2_mismatch) else
                if (backup2Size != targetSize) getString(R.string.gate_backup2_size) else getString(R.string.gate_backup2_match, backup2Sha.take(16))
        g.add(Gate(getString(R.string.gate_backup2), backup2Ok, backup2Detail, getString(R.string.hint_backup)))

        val freeKb = raw["DF_FREE_KB"]?.toLongOrNull() ?: 0L
        val freeBytes = freeKb * 1024L
        val needBytes = maxOf(64L * 1024 * 1024, targetSize * 2)
        g.add(Gate(getString(R.string.gate_space), freeBytes >= needBytes, "free=" + humanSize(freeBytes) + " · need=" + humanSize(needBytes), getString(R.string.hint_space)))

        g.add(Gate(
            getString(R.string.gate_ack), acked,
            getString(if (acked) R.string.gate_ack_confirmed else R.string.gate_ack_todo),
            getString(R.string.hint_ack)
        ))

        val lockedOk = device.flashLocked == "1" && !device.isUnlocked
        g.add(Gate(
            getString(R.string.gate_locked), lockedOk,
            getString(R.string.gate_locked_detail, device.flashLocked.ifBlank { "?" }, device.isUnlocked.toString()),
            getString(R.string.hint_locked)
        ))
        val fwStatus = device.firmwareStatus
        val fwLabel = when (fwStatus) {
            FirmwareStatus.ORIGINAL -> getString(R.string.fw_original)
            FirmwareStatus.UNLOCKED -> getString(R.string.fw_unlocked)
            FirmwareStatus.MODIFIED_BOOTLOADER -> getString(R.string.fw_modified_loader)
            FirmwareStatus.CUSTOM -> getString(R.string.fw_custom)
            FirmwareStatus.UNKNOWN -> getString(R.string.fw_unknown)
        }
        g.add(Gate(
            getString(R.string.gate_firmware), fwStatus == FirmwareStatus.ORIGINAL,
            getString(R.string.gate_firmware_detail, fwLabel, device.build.ifBlank { "?" }, device.bootloader.ifBlank { "?" }),
            getString(R.string.hint_firmware)
        ))
        return g
    }

    private fun recomputeGates() {
        val raw = preflightRaw
        gates = if (raw == null) emptyList() else evaluateGates(raw, savedPayload)
        renderPreflight()
        updateWriteButton()
    }

    private fun renderPreflight() {
        val page = b.pageUnlock
        val parent = page.preflightRows
        parent.removeAllViews()
        if (preflightRaw == null) {
            page.preflightSummary.text = getString(R.string.preflight_not_run)
            page.preflightSummary.setTextColor(ContextCompat.getColor(this, R.color.oneunlock_text_secondary))
            return
        }
        val total = gates.size
        val failed = gates.filter { !it.ok }
        if (failed.isEmpty()) {
            page.preflightSummary.text = getString(R.string.preflight_all_ok, total)
            page.preflightSummary.setTextColor(ContextCompat.getColor(this, R.color.verdict_green))
            return
        }
        page.preflightSummary.text = getString(R.string.preflight_fail_count, failed.size, total)
        page.preflightSummary.setTextColor(ContextCompat.getColor(this, R.color.verdict_red))
        failed.forEachIndexed { i, gate ->
            val tv = TextView(this).apply {
                val hintLine = if (gate.hint.isNotBlank()) "\n      → " + gate.hint else ""
                text = "✗  " + gate.label + "\n      " + gate.detail + hintLine
                setTextColor(ContextCompat.getColor(this@MainActivity, R.color.verdict_red))
                textSize = 12f
                setPadding(0, dp(3), 0, dp(3))
                alpha = 0f
                translationX = -dp(8).toFloat()
                animate().alpha(1f).translationX(0f).setDuration(180).setStartDelay((i * 24).toLong())
                    .setInterpolator(DecelerateInterpolator()).start()
            }
            parent.addView(tv)
        }
    }

    private fun backupDone(): Boolean {
        val f = File(store.backupDir, "toolsfv-orig.bin")
        val storedSize = store.backupSize()
        return f.isFile && f.length() > 0 && store.backupSha().isNotEmpty() &&
            (storedSize < 0L || f.length() == storedSize)
    }

    private fun currentStepCompleted(): Boolean {
        val v = verdict ?: return false
        if (v.level == VerdictLevel.UNLOCKED) return true
        return when (stepIndex) {
            0 -> savedPayload?.let { payloadMatchesDevice(it) } == true
            1 -> device.isRooted && device.persistentOemByte?.lowercase() == "01"
            2 -> backupDone()
            3 -> writeCompleted && savedPayload?.let { payloadMatchesDevice(it) } == true
            else -> true
        }
    }

    private fun updateWriteButton() {
        val page = b.pageUnlock
        val v = verdict
        val saved = savedPayload
        val hasUsable = saved != null && payloadMatchesDevice(saved)
        val allGatesPass = gates.isNotEmpty() && gates.all { it.ok }
        val enabled = v?.canWrite == true && hasUsable && preflightRaw != null && allGatesPass && !busy
        val wasEnabled = page.btnWrite.isEnabled
        page.btnWrite.isEnabled = enabled
        page.btnWrite.alpha = if (enabled) 1f else 0.45f
        if (enabled && !wasEnabled) {
            page.btnWrite.scaleX = 0.94f
            page.btnWrite.scaleY = 0.94f
            page.btnWrite.animate().scaleX(1f).scaleY(1f).setDuration(240)
                .setInterpolator(OvershootInterpolator(1.4f)).start()
        }
        val notUnlocked = v?.level != VerdictLevel.UNLOCKED
        page.btnRestore.isEnabled = notUnlocked && !busy
        page.btnRestore.alpha = if (page.btnRestore.isEnabled) 1f else 0.45f
        page.btnBackup.isEnabled = notUnlocked && !busy
        page.btnBackup.alpha = if (page.btnBackup.isEnabled) 1f else 0.45f
        val backupFileExists = File(store.backupDir, "toolsfv-orig.bin").isFile
        page.btnExportBackup.isEnabled = backupFileExists && !busy
        page.btnExportBackup.alpha = if (page.btnExportBackup.isEnabled) 1f else 0.45f
        page.btnImportBackup.isEnabled = !busy
        page.btnImportBackup.alpha = if (page.btnImportBackup.isEnabled) 1f else 0.45f
        page.btnCopyBackupSha.isEnabled = store.backupSha().isNotEmpty() && backupFileExists && !busy
        page.btnSecuritySettings.isEnabled = !busy
        page.btnSoftwareUpdate.isEnabled = !busy
        page.btnCheckRoot.isEnabled = !busy
        page.btnEnableOem.isEnabled = !busy
        page.btnVerifyOem.isEnabled = !busy
        page.btnVerifyUnlock.isEnabled = !busy
        val unlocked = v?.level == VerdictLevel.UNLOCKED
        page.postUnlockWarning.visibility = if (unlocked) View.VISIBLE else View.GONE
        b.pageDevice.devicePostUnlockWarning.visibility = if (unlocked) View.VISIBLE else View.GONE
        page.btnRelock.visibility = if (unlocked) View.VISIBLE else View.GONE
        page.btnRelock.isEnabled = unlocked && !busy
        page.btnRelock.alpha = if (page.btnRelock.isEnabled) 1f else 0.45f
        page.btnPreflight.isEnabled = !busy
        page.btnDryRun.isEnabled = !busy
        page.btnDryRun.alpha = if (busy) 0.45f else 1f
        page.btnPrev.isEnabled = !busy && stepIndex > 0
        page.btnPrev.alpha = if (page.btnPrev.isEnabled) 1f else 0.35f
        page.btnNext.isEnabled = !busy && stepIndex < STEP_COUNT - 1 && currentStepCompleted()
        page.btnNext.alpha = if (page.btnNext.isEnabled) 1f else 0.35f
        updateS23Buttons()
    }

    private fun runDryRun() {
        if (busy) return
        busy = true
        preflightRaw = null
        gates = emptyList()
        renderPreflight()
        updateWriteButton()
        val page = b.pageUnlock
        scope.launch {
            try {
                val info = withContext(Dispatchers.IO) { DeviceDetector.detect(this@MainActivity, checkRoot = true) }
                device = info
                verdict = VerdictEngine.evaluate(info, db)
                savedPayload = store.current()
                val saved = savedPayload
                val res = withContext(Dispatchers.IO) {
                    UnlockOps.preflight(store.backupDir, saved?.file?.absolutePath ?: "/nonexistent")
                }
                val raw = parseKv(res.output)
                preflightRaw = raw
                renderDevice()
                renderPayloadRequirement()
                renderSavedPayload()
                recomputeGates()
                AlertDialog.Builder(this@MainActivity)
                    .setTitle(getString(R.string.dry_run_title))
                    .setMessage(buildDryRunPlan(raw))
                    .setPositiveButton(getString(R.string.btn_close), null)
                    .show()
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Throwable) {
                Toast.makeText(
                    this@MainActivity,
                    getString(R.string.dry_run_failed, e.message ?: e.javaClass.simpleName),
                    Toast.LENGTH_LONG
                ).show()
            } finally {
                busy = false
                updateWriteButton()
            }
        }
    }

    private fun buildDryRunPlan(raw: Map<String, String>): String {
        val saved = savedPayload
        val profile = profileFor(saved)
        val bytes = saved?.size?.toLong() ?: 0L
        val blocks = (bytes + 4095L) / 4096L
        val targetReal = raw["TARGET_REAL"]?.ifBlank { null } ?: "/dev/block/by-name/toolsfv"
        val targetSize = raw["TARGET_SIZE"]?.toLongOrNull()?.let { humanSize(it) } ?: "?"
        val payloadPath = saved?.file?.absolutePath ?: "?"
        val cmd = "dd if=$payloadPath of=$targetReal bs=4096 count=$blocks conv=notrunc,fsync"
        val missing = getString(R.string.dry_run_missing)
        val backup = raw["BACKUP_SHA"]?.takeIf { it != "missing" }?.let { "sha256 " + it.take(16) + "…" } ?: missing
        val backup2 = raw["BACKUP2_SHA"]?.takeIf { it != "missing" }?.let { "sha256 " + it.take(16) + "…" } ?: missing
        val failed = gates.filter { !it.ok }
        return buildString {
            appendLine(getString(R.string.dry_run_target, targetReal, targetSize))
            if (saved != null && profile != null) {
                appendLine(getString(R.string.dry_run_payload, saved.file.name, saved.size, saved.sha256))
                appendLine(getString(R.string.dry_run_command, cmd))
                appendLine(getString(R.string.dry_run_plan, blocks, bytes, targetReal))
            } else {
                appendLine(getString(R.string.gate_no_payload))
            }
            appendLine(getString(R.string.dry_run_backups, backup, backup2))
            appendLine()
            if (failed.isEmpty()) {
                appendLine(getString(R.string.preflight_all_ok, gates.size))
            } else {
                appendLine(getString(R.string.preflight_fail_count, failed.size, gates.size))
                failed.forEach {
                    appendLine("✗  " + it.label + ": " + it.detail)
                    if (it.hint.isNotBlank()) appendLine("   → " + it.hint)
                }
            }
            appendLine()
            append(getString(R.string.dry_run_footer))
        }
    }

    private fun showPendingCrashIfAny() {
        val crash = CrashReporter.read(this) ?: return
        AlertDialog.Builder(this)
            .setTitle(getString(R.string.crash_dialog_title))
            .setMessage(getString(R.string.crash_dialog_msg, crash.take(2000)))
            .setPositiveButton(getString(R.string.crash_dialog_share)) { _, _ ->
                CrashReporter.clear(this)
                shareText(getString(R.string.diagnostics_subject), crash)
            }
            .setNegativeButton(getString(R.string.btn_close)) { _, _ -> CrashReporter.clear(this) }
            .setOnDismissListener { CrashReporter.clear(this) }
            .show()
    }

    private fun shareDiagnostics() {
        val report = buildDiagnostics()
        try {
            val dir = File(cacheDir, "diagnostics")
            dir.mkdirs()
            File(dir, "oneunlock-diagnostics.txt").writeText(report)
        } catch (_: Exception) {
        }
        shareText(getString(R.string.diagnostics_subject), report)
    }

    private fun shareText(subject: String, text: String) {
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, subject)
            putExtra(Intent.EXTRA_TEXT, text)
        }
        try {
            startActivity(Intent.createChooser(send, subject))
        } catch (_: Exception) {
            try {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText(subject, text))
                Toast.makeText(this, R.string.diagnostics_copied, Toast.LENGTH_LONG).show()
            } catch (_: Exception) {
            }
        }
    }

    private fun buildDiagnostics(): String {
        val v = verdict
        val d = device
        return buildString {
            appendLine("OneUnlock diagnostics")
            appendLine("Generated: " + SimpleDateFormat("yyyy-MM-dd HH:mm:ss Z", Locale.US).format(Date()))
            appendLine("App: ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})")
            appendLine()
            appendLine("[device]")
            appendLine("rawModel=${d.rawModel}")
            appendLine("model=${d.model}")
            appendLine("marketName=${d.marketName}")
            appendLine("brand=${d.brand}")
            appendLine("manufacturer=${d.manufacturer}")
            appendLine("build=${d.build}")
            appendLine("android=${d.androidVersion}")
            appendLine("oneUi=${d.oneUiVersion}")
            appendLine("securityPatch=${d.securityPatch}")
            appendLine("securityPatchVendor=${d.securityPatchVendor}")
            appendLine("bootloader=${d.bootloader}")
            appendLine("soc=${d.soc}")
            appendLine("flashLocked=${d.flashLocked}")
            appendLine("verifiedBootState=${d.verifiedBootState}")
            appendLine("vbmetaDeviceState=${d.vbmetaDeviceState}")
            appendLine("ulcnt=${d.ulcnt}")
            appendLine("warrantyBit=${d.warrantyBit}")
            appendLine("buildTags=${d.buildTags}")
            appendLine("buildType=${d.buildType}")
            appendLine("fingerprint=${d.fingerprint}")
            appendLine("verityMode=${d.verityMode}")
            appendLine("firmwareStatus=${d.firmwareStatus}")
            appendLine("bootloaderMatchesBuild=${d.bootloaderMatchesBuild}")
            appendLine("batteryPercent=${d.batteryPercent}")
            appendLine("batteryTempC=${d.batteryTempC}")
            appendLine("charging=${d.charging}")
            appendLine("rooted=${d.isRooted}")
            appendLine("toolsfvExists=${d.toolsfvExists}")
            appendLine("toolsfvPath=${d.toolsfvPath}")
            appendLine("toolsfvSizeBytes=${d.toolsfvSizeBytes}")
            appendLine("persistentOemByte=${d.persistentOemByte}")
            appendLine("persistentPath=${d.persistentPath}")
            appendLine("otaPending=${d.otaPending}")
            appendLine("binaryBit=${d.binaryBit}")
            appendLine()
            appendLine("[verdict]")
            if (v == null) {
                appendLine("not evaluated")
            } else {
                appendLine("level=${v.level}")
                appendLine("badge=${v.badge}")
                appendLine("title=${v.title}")
                appendLine("summary=${v.summary}")
                appendLine("profileId=${v.profileId}")
                appendLine("canBuildPayload=${v.canBuildPayload}")
                appendLine("canWrite=${v.canWrite}")
                appendLine("expertMode=${v.expertMode}")
            }
            appendLine()
            appendLine("[payload]")
            val saved = savedPayload
            if (saved == null) {
                appendLine("none")
            } else {
                appendLine("file=${saved.file.name}")
                appendLine("size=${saved.size}")
                appendLine("sha256=${saved.sha256}")
                appendLine("profileId=${saved.profileId}")
                appendLine("deviceModel=${saved.deviceModel}")
                appendLine("donorBuild=${saved.donorBuild}")
                appendLine("verified=${saved.verified}")
                appendLine("loadPathVerified=${saved.loadPathVerified}")
                appendLine("loadPathDetail=${saved.loadPathDetail}")
            }
            appendLine()
            appendLine("[bl inspection]")
            val insp = lastInspection
            if (insp == null) {
                appendLine("none")
            } else {
                appendLine("loadPath=${insp.loadPath}")
                appendLine("detail=${insp.detail}")
                appendLine("ablSha256=${insp.ablSha256}")
                appendLine("ablSize=${insp.ablSize}")
                appendLine("uefiSha256=${insp.uefiSha256}")
                appendLine("uefiSize=${insp.uefiSize}")
                appendLine("dxeFvCount=${insp.dxeFvCount}")
                appendLine("qcomBdsPeSha256=${insp.qcomBdsPeSha256}")
                appendLine("qcomBdsDxeFvSha256=${insp.qcomBdsDxeFvSha256}")
                appendLine("hasCodeXref=${insp.hasCodeXref}")
                appendLine("hasBootCall=${insp.hasBootCall}")
                appendLine("markers=${insp.markers.joinToString(" | ")}")
            }
            appendLine()
            appendLine("[live bootloader]")
            val live = liveBootloader
            if (live == null) {
                appendLine("scan=" + (liveBootloaderNote ?: "not run"))
            } else {
                appendLine("loadPath=${live.loadPath}")
                appendLine("detail=${live.detail}")
                appendLine("dxeFvCount=${live.dxeFvCount}")
                appendLine("qcomBdsPeSha256=${live.qcomBdsPeSha256}")
                appendLine("qcomBdsDxeFvSha256=${live.qcomBdsDxeFvSha256}")
                appendLine("hasCodeXref=${live.hasCodeXref}")
                appendLine("hasBootCall=${live.hasBootCall}")
                appendLine("markers=${live.markers.joinToString(" | ")}")
            }
            appendLine()
            appendLine("[write]")
            if (lastWriteOutput.isBlank()) {
                appendLine("lastOutput=none")
            } else {
                appendLine("lastOutput=")
                lastWriteOutput.lineSequence().forEach { appendLine(it) }
            }
            appendLine()
            appendLine("[backup]")
            val backupFile = File(store.backupDir, "toolsfv-orig.bin")
            appendLine("fileExists=${backupFile.isFile}")
            appendLine("fileSize=${if (backupFile.isFile) backupFile.length() else -1L}")
            appendLine("storedSha256=${store.backupSha()}")
            appendLine("storedSize=${store.backupSize()}")
            appendLine("storedTime=${store.backupTime()}")
            appendLine()
            appendLine("[preflight]")
            val raw = preflightRaw
            if (raw == null) {
                appendLine("not run")
            } else {
                raw.toSortedMap().forEach { (key, value) -> appendLine("$key=$value") }
            }
            appendLine()
            appendLine("[gates]")
            if (gates.isEmpty()) {
                appendLine("not evaluated")
            } else {
                gates.forEach { g -> appendLine((if (g.ok) "OK   " else "FAIL ") + g.label + ": " + g.detail) }
            }
            appendLine()
            appendLine("[firmware]")
            val fw = d.firmware
            if (fw == null) {
                appendLine("not parsed")
            } else {
                appendLine("pda=${fw.pda}")
                appendLine("region=${fw.region}")
                appendLine("binary=${fw.binary} (${fw.binaryLabel})")
                appendLine("generation=${fw.majorGeneration}")
                appendLine("year=${fw.yearValue}")
                appendLine("month=${fw.monthValue}")
                appendLine("revision=${fw.revision}")
            }
        }
    }

    private fun confirmAndWrite() {
        val v = verdict ?: return
        val saved = savedPayload
        val profile = profileFor(saved)
        if (!v.canWrite || saved == null || profile == null || busy || preflightRaw == null || gates.isEmpty() || gates.any { !it.ok }) {
            pageWriteText(getString(R.string.write_blocked_log))
            return
        }
        val input = EditText(this).apply {
            hint = getString(R.string.write_dialog_hint)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            setSingleLine()
        }
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(8), dp(24), 0)
            addView(input)
        }
        val targetReal = preflightRaw?.get("TARGET_REAL").orEmpty().ifBlank { "/dev/block/by-name/toolsfv" }
        val targetSize = preflightRaw?.get("TARGET_SIZE")?.toLongOrNull()?.let { humanSize(it) } ?: "?"
        val targetLine = getString(R.string.dry_run_target, targetReal, targetSize)
        val dialog = AlertDialog.Builder(this)
            .setTitle(getString(R.string.write_dialog_title))
            .setMessage(getString(R.string.write_dialog_msg, saved.file.name, saved.size, saved.sha256) + "\n\n" + targetLine + "\n\n" + getString(R.string.brick_warning))
            .setView(container)
            .setPositiveButton(getString(R.string.write_dialog_positive), null)
            .setNegativeButton(getString(R.string.cancel), null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                if (input.text.toString().trim() != "WRITE") {
                    input.error = getString(R.string.write_dialog_error)
                    return@setOnClickListener
                }
                dialog.dismiss()
                recheckThenWrite()
            }
        }
        dialog.show()
    }

    private fun pageWriteText(text: String) {
        b.pageUnlock.writeText.text = text
    }

    private fun recheckThenWrite() {
        if (busy) return
        busy = true
        updateWriteButton()
        pageWriteText(getString(R.string.write_recheck))
        scope.launch {
            try {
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
                if (gates.isEmpty() || gates.any { !it.ok }) {
                    busy = false
                    updateWriteButton()
                    pageWriteText(getString(R.string.write_blocked_recheck))
                    return@launch
                }
                if (saved == null) {
                    busy = false
                    updateWriteButton()
                    return@launch
                }
                val targetReal = preflightRaw?.get("TARGET_REAL").orEmpty()
                val targetSize = preflightRaw?.get("TARGET_SIZE")?.toLongOrNull() ?: 0L
                if (!targetReal.startsWith("/dev/block/") || targetSize <= 0) {
                    busy = false
                    updateWriteButton()
                    pageWriteText(getString(R.string.write_blocked_recheck))
                    return@launch
                }
                executeWrite(saved, targetReal, targetSize)
            } catch (e: kotlinx.coroutines.CancellationException) {
                busy = false
                throw e
            } catch (_: Throwable) {
                busy = false
                updateWriteButton()
                pageWriteText(getString(R.string.write_no_end))
            }
        }
    }

    private fun executeWrite(saved: PayloadStore.SavedPayload, targetReal: String, targetSize: Long) {
        val page = b.pageUnlock
        pageWriteText(getString(R.string.write_writing))
        scope.launch {
            try {
                val r = withContext(Dispatchers.IO) {
                    UnlockOps.write(saved.file.absolutePath, saved.sha256, saved.size.toLong(), store.backupDir, targetReal, targetSize, store.backupSha())
                }
                val out = r.output.trim()
                lastWriteOutput = out
                if (out.contains("WRITE_GOOD") || out.contains("WRITE_NOT_NEEDED")) writeCompleted = true
                val stoppedLine = out.lineSequence().map { it.trim() }.firstOrNull { it.startsWith("WRITE_STOPPED") }.orEmpty()
                pageWriteText(when {
                    out.contains("WRITE_GOOD") -> getString(R.string.write_good)
                    out.contains("WRITE_NOT_NEEDED") -> getString(R.string.write_not_needed)
                    out.contains("WRITE_STOPPED") -> getString(R.string.write_stopped) + if (stoppedLine.isNotBlank()) "\n$stoppedLine" else ""
                    out.contains("RESTORED") -> getString(R.string.write_restored)
                    out.contains("RESTORE_FAILED") -> getString(R.string.write_restore_failed)
                    else -> getString(R.string.write_no_end)
                })
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Throwable) {
                pageWriteText(getString(R.string.write_no_end))
            } finally {
                busy = false
                preflightRaw = null
                gates = emptyList()
                renderPreflight()
                updateWriteButton()
            }
        }
    }

    private fun confirmRelock() {
        if (busy) return
        if (verdict?.level != VerdictLevel.UNLOCKED) {
            Toast.makeText(this, R.string.relock_not_unlocked, Toast.LENGTH_SHORT).show()
            return
        }
        val input = EditText(this).apply {
            hint = getString(R.string.relock_dialog_hint)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            setSingleLine()
        }
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(8), dp(24), 0)
            addView(input)
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle(getString(R.string.relock_dialog_title))
            .setMessage(getString(R.string.relock_dialog_msg) + "\n\n" + getString(R.string.brick_warning))
            .setView(container)
            .setPositiveButton(getString(R.string.btn_relock), null)
            .setNegativeButton(getString(R.string.cancel), null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                if (input.text.toString().trim() != "RELOCK") {
                    input.error = getString(R.string.relock_dialog_error)
                    return@setOnClickListener
                }
                dialog.dismiss()
                executeRelock()
            }
        }
        dialog.show()
    }

    private fun executeRelock() {
        if (busy) return
        busy = true
        updateWriteButton()
        val page = b.pageUnlock
        page.verifyText.text = getString(R.string.relock_running)
        scope.launch {
            try {
                val info = try {
                    withContext(Dispatchers.IO) { DeviceDetector.detect(this@MainActivity, checkRoot = false) }
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (_: Throwable) {
                    DeviceInfo()
                }
                if (!info.isUnlocked) {
                    page.verifyText.text = getString(R.string.relock_not_unlocked)
                    return@launch
                }
                val r = withContext(Dispatchers.IO) { UnlockOps.restore(store.backupDir, expectUnlocked = true, expectedBackupSha = store.backupSha()) }
                val out = r.output.trim()
                when {
                    out.contains("RESTORE_GOOD") -> {
                        page.verifyText.text = getString(R.string.relock_done)
                        showRelockRebootDialog()
                    }
                    out.contains("NO_BACKUP") -> {
                        page.verifyText.text = getString(R.string.relock_no_backup)
                    }
                    else -> {
                        page.verifyText.text = getString(R.string.relock_failed, out.ifBlank { "restore failed" }.take(300))
                    }
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Throwable) {
                page.verifyText.text = getString(R.string.relock_failed, e.message ?: e.javaClass.simpleName)
            } finally {
                busy = false
                updateWriteButton()
                refreshDevice()
            }
        }
    }

    private fun showRelockRebootDialog() {
        AlertDialog.Builder(this)
            .setTitle(getString(R.string.relock_reboot_title))
            .setMessage(getString(R.string.relock_reboot_msg))
            .setPositiveButton(getString(R.string.relock_reboot_now)) { _, _ ->
                scope.launch {
                    withContext(Dispatchers.IO) { UnlockOps.reboot() }
                }
            }
            .setNegativeButton(getString(R.string.btn_close), null)
            .show()
    }

    private fun confirmAndRestore() {
        if (busy) return
        AlertDialog.Builder(this)
            .setTitle(getString(R.string.restore_dialog_title))
            .setMessage(getString(R.string.restore_dialog_msg))
            .setPositiveButton(getString(R.string.restore_dialog_positive)) { _, _ -> executeRestore() }
            .setNegativeButton(getString(R.string.cancel), null)
            .show()
    }

    private fun executeRestore() {
        if (busy) return
        val page = b.pageUnlock
        busy = true
        updateWriteButton()
        page.restoreText.text = getString(R.string.restore_running)
        scope.launch {
            try {
                val r = withContext(Dispatchers.IO) { UnlockOps.restore(store.backupDir, expectUnlocked = false, expectedBackupSha = store.backupSha()) }
                val out = r.output.trim()
                page.restoreText.text = when {
                    out.contains("RESTORE_GOOD") -> getString(R.string.restore_good)
                    out.contains("NO_BACKUP") -> getString(R.string.restore_no_backup)
                    else -> getString(R.string.restore_failed)
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Throwable) {
                page.restoreText.text = getString(R.string.restore_failed)
            } finally {
                busy = false
                preflightRaw = null
                gates = emptyList()
                renderPreflight()
                updateWriteButton()
            }
        }
    }

    // ------------------------------------------------------------------ S23 chain

    private class S23OpException(val output: String, message: String) : Exception(message)

    private fun s23Log(text: String) {
        b.pageUnlock.s23LogText.text = text
    }

    private fun s23FailLine(out: String, prefixes: List<String>): String {
        val line = out.lineSequence().map { it.trim() }.firstOrNull { l -> prefixes.any { l.startsWith(it) } }
        return line ?: out.trim().takeLast(300).ifBlank { "unknown error" }
    }

    private fun s23CancelPreflight() {
        s23PreflightJob?.cancel()
        s23PreflightJob = null
    }

    private fun bindS23Panel() {
        val page = b.pageUnlock
        page.chkS23Ack.isChecked = s23Acked
        page.chkS23Ack.setOnCheckedChangeListener { _, checked ->
            s23Acked = checked
            getSharedPreferences("unlock", MODE_PRIVATE).edit().putBoolean("s23_ack", checked).apply()
            recomputeS23Gates()
        }
        page.btnS23PickUefi.setOnClickListener { pickS23Input(true) }
        page.btnS23PickAbl.setOnClickListener { pickS23Input(false) }
        page.btnS23Preflight.setOnClickListener { runS23Preflight(showBusy = true) }
        page.btnS23Backup.setOnClickListener { runS23Backup() }
        page.btnS23Prepare.setOnClickListener { confirmS23Prepare() }
        page.btnS23Unlock.setOnClickListener { confirmS23Unlock() }
        page.btnS23RestoreFull.setOnClickListener { confirmS23RestoreFull() }
        page.btnS23Verify.setOnClickListener { runS23Verify() }
        page.btnS23ExportBackup.setOnClickListener { exportS23Backup() }
        page.btnS23ImportBackup.setOnClickListener { importS23Backup() }
        renderS23()
    }

    private fun s23Stage(raw: Map<String, String>, saved: S23Store.SavedS23?, profile: S23Profile): String {
        val unlocked = device.isUnlocked || raw["FLASH_LOCKED"] == "0" || raw["VB_STATE"].equals("unlocked", ignoreCase = true)
        val bootloader = raw["BOOTLOADER"].orEmpty().ifBlank { device.bootloader }
        val onDyi3 = bootloader.contains(profile.ablBuild, ignoreCase = true)
        val liveUefi = raw["UEFI_SHA"].orEmpty()
        val liveFull = raw["TOOLSFV_FULL_SHA"].orEmpty()
        val preparedDyi3 = saved != null && onDyi3 && liveUefi == saved.uefi5mSha256
        return when {
            saved == null -> "NO_IMAGES"
            unlocked -> if (liveFull == saved.toolsFullSha256) "DONE" else "UNLOCKED"
            profile.testedBootloader != null && !bootloader.contains(profile.testedBootloader, ignoreCase = true) && !preparedDyi3 -> "BLOCKED"
            preparedDyi3 -> if (s23Store.latchInstalled()) "WAIT_MODE" else "UNLOCK"
            else -> "PREPARE"
        }
    }

    private fun renderS23() {
        val page = b.pageUnlock
        val profile = S23Builder.profileFor(device.model)
        s23Profile = profile
        val isS23 = profile != null
        page.s23Panel.visibility = if (isS23) View.VISIBLE else View.GONE
        page.s24Flow.visibility = if (isS23) View.GONE else View.VISIBLE
        if (!isS23) return
        val saved = s23Store.current(device.model)
        s23Saved = saved
        val raw = s23Raw
        val stage = if (raw != null) s23Stage(raw, saved, profile) else when {
            saved == null -> "NO_IMAGES"
            device.isUnlocked -> "UNLOCKED"
            else -> "PREPARE"
        }
        val stageText = when (stage) {
            "NO_IMAGES" -> if (device.isUnlocked) getString(R.string.s23_stage_unlocked_need_images) else getString(R.string.s23_stage_need_images)
            "BLOCKED" -> getString(R.string.s23_stage_blocked)
            "PREPARE" -> getString(R.string.s23_stage_prepare)
            "UNLOCK" -> getString(R.string.s23_stage_unlock)
            "WAIT_MODE" -> getString(R.string.s23_stage_wait_mode)
            "UNLOCKED" -> getString(R.string.s23_stage_unlocked)
            "DONE" -> getString(R.string.s23_stage_done)
            else -> ""
        }
        page.s23StatusText.text = stageText + "\n\n" + getString(R.string.s23_profile_line, profile.model, profile.uefiBuild, profile.ablBuild)
        page.s23BuildText.text = if (saved == null) getString(R.string.s23_no_images) else {
            getString(
                R.string.s23_build_ready, saved.model, saved.uefi5mSha256.take(12),
                saved.toolsMinSha256.take(12), saved.toolsFullSha256.take(12)
            ) + "\n" + saved.uefi5m.name + " · " + saved.toolsMin.name + " · " + saved.toolsFull.name
        }
        val warn = buildString {
            append(getString(R.string.s23_warning))
            if (profile.experimental) append("\n\n" + getString(R.string.s23_experimental_note))
            if (verdict?.canWrite == false && !device.isUnlocked) append("\n\n" + (verdict?.summary ?: ""))
        }
        page.s23Warning.text = warn
        if (page.chkS23Ack.isChecked != s23Acked) page.chkS23Ack.isChecked = s23Acked
        if (raw != null) {
            s23Gates = evaluateS23Gates(raw, saved, profile)
            renderS23Preflight()
        } else {
            page.s23PreflightSummary.text = getString(R.string.preflight_not_run)
            page.s23PreflightSummary.setTextColor(ContextCompat.getColor(this, R.color.oneunlock_text_secondary))
            page.s23PreflightRows.removeAllViews()
        }
        updateS23Buttons(stage)
    }

    private fun renderS23Preflight() {
        val page = b.pageUnlock
        val parent = page.s23PreflightRows
        parent.removeAllViews()
        if (s23Gates.isEmpty()) {
            page.s23PreflightSummary.text = getString(R.string.preflight_not_run)
            page.s23PreflightSummary.setTextColor(ContextCompat.getColor(this, R.color.oneunlock_text_secondary))
            return
        }
        val total = s23Gates.size
        val failed = s23Gates.filter { !it.ok }
        if (failed.isEmpty()) {
            page.s23PreflightSummary.text = getString(R.string.preflight_all_ok, total)
            page.s23PreflightSummary.setTextColor(ContextCompat.getColor(this, R.color.verdict_green))
            return
        }
        page.s23PreflightSummary.text = getString(R.string.preflight_fail_count, failed.size, total)
        page.s23PreflightSummary.setTextColor(ContextCompat.getColor(this, R.color.verdict_red))
        failed.forEachIndexed { i, gate ->
            val tv = TextView(this).apply {
                val hintLine = if (gate.hint.isNotBlank()) "\n      → " + gate.hint else ""
                text = "✗  " + gate.label + "\n      " + gate.detail + hintLine
                setTextColor(ContextCompat.getColor(this@MainActivity, R.color.verdict_red))
                textSize = 12f
                setPadding(0, dp(3), 0, dp(3))
                alpha = 0f
                translationX = -dp(8).toFloat()
                animate().alpha(1f).translationX(0f).setDuration(180).setStartDelay((i * 24).toLong())
                    .setInterpolator(DecelerateInterpolator()).start()
            }
            parent.addView(tv)
        }
    }

    private fun recomputeS23Gates() {
        val raw = s23Raw ?: return
        val profile = s23Profile ?: return
        s23Gates = evaluateS23Gates(raw, s23Saved, profile)
        renderS23Preflight()
        updateS23Buttons()
    }

    private fun updateS23Buttons(stageArg: String? = null) {
        val page = b.pageUnlock
        val profile = s23Profile ?: return
        val saved = s23Saved
        val raw = s23Raw
        val stage = stageArg ?: if (raw != null) s23Stage(raw, saved, profile) else "NO_IMAGES"
        val gatesOk = s23Gates.isNotEmpty() && s23Gates.all { it.ok }
        val locked = !device.isUnlocked
        val backupFiles = S23Partitions.all.all { File(s23Store.backupDir, it.fileName).isFile }
        val backupVerified = raw != null && s23BackupState(raw).first
        fun set(v: View, en: Boolean) {
            v.isEnabled = en
            v.alpha = if (en) 1f else 0.45f
        }
        set(page.btnS23PickUefi, !busy)
        set(page.btnS23PickAbl, !busy)
        set(page.btnS23Preflight, !busy)
        set(page.btnS23Backup, !busy && saved != null && locked && raw != null && stage == "PREPARE" && !backupVerified)
        set(page.btnS23Prepare, !busy && saved != null && locked && stage == "PREPARE" && gatesOk && s23Acked && verdict?.canWrite == true)
        set(page.btnS23Unlock, !busy && saved != null && locked && (stage == "UNLOCK" || stage == "WAIT_MODE") && gatesOk && s23Acked && verdict?.canWrite == true)
        set(page.btnS23RestoreFull, !busy && saved != null && !locked && stage == "UNLOCKED" && gatesOk && s23Acked)
        set(page.btnS23Verify, !busy)
        set(page.btnS23ExportBackup, !busy && backupFiles)
        set(page.btnS23ImportBackup, !busy)
        page.chkS23Ack.isEnabled = !busy
    }

    private fun s23PatchedVarstoreSha(): String? {
        s23PatchedVarstoreCacheSha?.let { return it }
        val f = File(s23Store.backupDir, "uefivarstore.img")
        if (!f.isFile || f.length() != 0x80000L) return null
        return try {
            val sha = PayloadBuilder.sha256Hex(S23Builder.patchVarstore(f.readBytes()))
            s23PatchedVarstoreCacheSha = sha
            sha
        } catch (_: Exception) {
            null
        }
    }

    private fun s23BackupState(raw: Map<String, String>): Pair<Boolean, String> {
        val manifest = s23Store.backupManifest()
        if (manifest.size != S23Partitions.all.size) return false to getString(R.string.s23_gate_no_backup)
        for (p in S23Partitions.all) {
            val m = manifest[p.name] ?: return false to getString(R.string.s23_gate_no_backup)
            val sha = raw["BACKUP_${p.name.uppercase()}_SHA"].orEmpty()
            val size = raw["BACKUP_${p.name.uppercase()}_SIZE"]?.toLongOrNull() ?: 0L
            if (sha != m.sha256 || size != m.size || size != p.blocks.toLong() * 4096L) {
                return false to getString(R.string.s23_gate_backup_stale)
            }
        }
        return true to getString(R.string.s23_gate_backup_match, manifest.size)
    }

    private fun evaluateS23Gates(raw: Map<String, String>, saved: S23Store.SavedS23?, profile: S23Profile): List<Gate> {
        val g = ArrayList<Gate>()
        val unlocked = device.isUnlocked || raw["FLASH_LOCKED"] == "0" || raw["VB_STATE"].equals("unlocked", ignoreCase = true)
        val bootloader = raw["BOOTLOADER"].orEmpty().ifBlank { device.bootloader }
        val onDyi3 = bootloader.contains(profile.ablBuild, ignoreCase = true)
        val stage = s23Stage(raw, saved, profile)
        val liveUefi = raw["UEFI_SHA"].orEmpty()
        val liveMin = raw["TOOLSFV_MIN_SHA"].orEmpty()
        val liveFull = raw["TOOLSFV_FULL_SHA"].orEmpty()
        val backupState = s23BackupState(raw)
        val backupComplete = backupState.first

        val deviceOk = if (unlocked) true else verdict?.canWrite == true
        g.add(Gate(getString(R.string.s23_gate_model), deviceOk, getString(R.string.s23_profile_line, profile.model, profile.uefiBuild, profile.ablBuild), ""))

        val rootOk = raw["UID"] == "0"
        g.add(Gate(getString(R.string.s23_gate_root), rootOk, "uid=" + (raw["UID"] ?: "?"), getString(R.string.hint_root)))

        val toolsOk = raw["TOOLS_OK"] == "1"
        g.add(Gate(
            getString(R.string.s23_gate_tools), toolsOk,
            if (toolsOk) "required root tools present" else getString(R.string.gate_tools_missing, raw["TOOLS_MISSING"].orEmpty().trim()),
            getString(R.string.hint_tools)
        ))

        val batRaw = raw["BAT_CAP"]?.toIntOrNull() ?: -1
        val bat = if (batRaw in 0..100) batRaw else -1
        val charge = getString(if (device.charging) R.string.hint_charging else R.string.hint_not_charging)
        g.add(Gate(getString(R.string.s23_gate_battery), bat >= 50, if (bat < 0) getString(R.string.state_unknown) else "$bat%", getString(R.string.hint_battery, charge)))

        val partFail = raw["PART_FAIL"]
        val missingParts = S23Partitions.all.filter { p ->
            val sz = raw["PART_${p.name.uppercase()}_SIZE"]?.toLongOrNull() ?: 0L
            sz < p.blocks.toLong() * 4096L
        }.map { it.name }
        val partOk = partFail == null && missingParts.isEmpty()
        val partDetail = when {
            partFail != null -> partFail
            missingParts.isNotEmpty() -> getString(R.string.s23_gate_missing_partition, missingParts.joinToString(", "))
            else -> "${S23Partitions.all.size} partitions checked"
        }
        g.add(Gate(getString(R.string.s23_gate_partitions), partOk, partDetail, getString(R.string.hint_target)))

        val matchingImages = saved?.takeIf { it.model.equals(profile.model, ignoreCase = true) }
        val imagesOk = matchingImages != null
        val imagesDetail = matchingImages?.let { "${it.uefiBuild} + ${it.ablBuild} · ${it.uefi5mSha256.take(12)}…" } ?: getString(R.string.s23_no_images)
        g.add(Gate(getString(R.string.s23_gate_images), imagesOk, imagesDetail, getString(R.string.hint_payload)))

        if (stage == "PREPARE" || stage == "BLOCKED" || stage == "UNLOCK" || stage == "WAIT_MODE") {
            val tested = profile.testedBootloader
            val blOk = when (stage) {
                "UNLOCK", "WAIT_MODE" -> onDyi3
                else -> if (tested != null) bootloader.contains(tested, ignoreCase = true) else true
            }
            val blDetail = if (tested != null && !blOk) "$bootloader (requires $tested)" else bootloader.ifBlank { "?" }
            g.add(Gate(getString(R.string.s23_gate_bootloader), blOk, blDetail, ""))
        }
        if (stage == "PREPARE" || stage == "UNLOCK" || stage == "WAIT_MODE") {
            val lockedOk = !unlocked && raw["FLASH_LOCKED"] == "1" &&
                raw["VB_STATE"].equals("locked", ignoreCase = true) &&
                !raw["VERIFIED_BOOT"].equals("orange", ignoreCase = true)
            g.add(Gate(
                getString(R.string.s23_gate_locked), lockedOk,
                "flash.locked=${raw["FLASH_LOCKED"] ?: "?"} vbmeta=${raw["VB_STATE"] ?: "?"} verified=${raw["VERIFIED_BOOT"] ?: "?"}",
                getString(R.string.hint_locked)
            ))
        }
        if (stage == "UNLOCK" || stage == "WAIT_MODE") {
            g.add(Gate(getString(R.string.s23_gate_dyi3), onDyi3, bootloader.ifBlank { "?" }, ""))
            val uefiOk = saved != null && liveUefi == saved.uefi5mSha256
            g.add(Gate(getString(R.string.s23_gate_uefi_ready), uefiOk, "live=" + liveUefi.take(16) + "…", ""))
            val kparamOk = raw["KPARAM_HEX"] == "444d4944" && raw["SQT"] == "true"
            g.add(Gate(getString(R.string.s23_gate_param), kparamOk, "Kparam=${raw["KPARAM_HEX"] ?: "?"} sqt=${raw["SQT"] ?: "?"}", ""))
        }
        if (stage == "UNLOCKED" || stage == "DONE") {
            val unlockedOk = raw["FLASH_LOCKED"] == "0" && raw["VB_STATE"].equals("unlocked", ignoreCase = true)
            g.add(Gate(getString(R.string.s23_gate_unlocked), unlockedOk, "flash.locked=${raw["FLASH_LOCKED"] ?: "?"} vbmeta=${raw["VB_STATE"] ?: "?"}", ""))
            val bootingOk = raw["PARAM_BOOTINGNOW"] == "0"
            g.add(Gate(getString(R.string.s23_gate_booting), bootingOk, "bootingNow=${raw["PARAM_BOOTINGNOW"] ?: "?"}", ""))
            if (stage == "DONE") g.add(Gate(getString(R.string.s23_gate_full), true, "full toolsfv matches " + liveFull.take(16) + "…", ""))
        }
        if (stage == "PREPARE" || stage == "UNLOCK" || stage == "WAIT_MODE") {
            var backupOk = backupComplete
            var backupDetail = backupState.second
            if (stage == "PREPARE" && backupComplete && saved != null) {
                if (liveUefi != saved.uefi5mSha256 && raw["BACKUP_UEFI_SHA"] != liveUefi) {
                    backupOk = false; backupDetail = getString(R.string.s23_gate_backup_stale) + " (uefi)"
                } else if (liveMin != saved.toolsMinSha256 && raw["BACKUP_TOOLSFV_SHA"] != raw["TOOLSFV_SHA"]) {
                    backupOk = false; backupDetail = getString(R.string.s23_gate_backup_stale) + " (toolsfv)"
                } else if (raw["KPARAM_HEX"] == "444c4f57" && raw["BACKUP_PARAM_SHA"] != raw["PARAM_SHA"]) {
                    backupOk = false; backupDetail = getString(R.string.s23_gate_backup_stale) + " (param)"
                } else if (raw["BACKUP_UEFIVARSTORE_SHA"] != raw["UEFIVARSTORE_SHA"] && raw["UEFIVARSTORE_SHA"] != s23PatchedVarstoreSha()) {
                    backupOk = false; backupDetail = getString(R.string.s23_gate_backup_stale) + " (uefivarstore)"
                }
            }
            g.add(Gate(getString(R.string.s23_gate_backup), backupOk, backupDetail, getString(R.string.hint_backup)))
        }
        val freeKb = raw["DF_FREE_KB"]?.toLongOrNull() ?: 0L
        val needKb = when {
            stage == "PREPARE" || stage == "UNLOCK" || stage == "WAIT_MODE" -> if (backupComplete) 160000L else 230000L
            else -> 10000L
        }
        g.add(Gate(getString(R.string.s23_gate_space), freeKb >= needKb, "free=${humanSize(freeKb * 1024L)} · need=${humanSize(needKb * 1024L)}", getString(R.string.hint_space)))
        g.add(Gate(getString(R.string.s23_gate_ack), s23Acked, getString(if (s23Acked) R.string.s23_gate_ack_ok else R.string.s23_gate_ack_todo), getString(R.string.hint_ack)))
        return g
    }

    private fun runS23Preflight(showBusy: Boolean = true) {
        val profile = S23Builder.profileFor(device.model) ?: return
        if (busy) return
        if (showBusy) {
            busy = true
            updateWriteButton()
            updateS23Buttons()
        }
        s23PreflightJob?.cancel()
        val job = scope.launch {
            try {
                val (saved, raw) = withContext(Dispatchers.IO) {
                    val s = s23Store.current(device.model)
                    val minBytes = s?.toolsMin?.length() ?: 0L
                    val fullBytes = s?.toolsFull?.length() ?: 0L
                    val res = S23Ops.preflight(s23Store.backupDir.absolutePath, minBytes, fullBytes)
                    s to parseKv(res.output)
                }
                s23Saved = saved
                s23Raw = raw
                s23Gates = evaluateS23Gates(raw, saved, profile)
                renderS23()
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Throwable) {
                if (showBusy) s23Log(getString(R.string.action_failed, e.message ?: e.javaClass.simpleName))
            } finally {
                if (showBusy) {
                    busy = false
                    updateWriteButton()
                    updateS23Buttons()
                }
            }
        }
        s23PreflightJob = job
    }

    private fun pickS23Input(isUefi: Boolean) {
        if (busy) return
        if (S23Builder.profileFor(device.model) == null) return
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
        }
        try {
            startActivityForResult(intent, if (isUefi) REQ_S23_PICK_UEFI else REQ_S23_PICK_ABL)
        } catch (e: Exception) {
            s23Log(getString(R.string.action_failed, e.message ?: e.javaClass.simpleName))
        }
    }

    private fun handleS23Pick(uri: Uri, isUefi: Boolean) {
        if (busy) return
        val profile = S23Builder.profileFor(device.model) ?: return
        s23CancelPreflight()
        busy = true
        updateWriteButton()
        updateS23Buttons()
        s23Log(getString(R.string.s23_copying))
        var built: S23Store.SavedS23? = null
        scope.launch {
            var cacheFile: File? = null
            try {
                built = withContext(Dispatchers.IO) {
                    val file = copyUriToCache(uri)
                    cacheFile = file
                    val expected = if (isUefi) profile.uefiBuild else profile.ablBuild
                    val tokens = PayloadBuilder.donorTokens(file)
                    if (tokens.isNotEmpty() && tokens.none { it.equals(expected, ignoreCase = true) }) {
                        throw PayloadException("This BL package is ${tokens.joinToString(", ")}; expected $expected for ${profile.model}.")
                    }
                    val pendingName = if (isUefi) "uefi_pending.bl" else "abl_pending.bl"
                    val pending = File(s23Store.tempDir, pendingName)
                    moveFileAtomic(file, pending)
                    cacheFile = null
                    val uefiPending = File(s23Store.tempDir, "uefi_pending.bl")
                    val ablPending = File(s23Store.tempDir, "abl_pending.bl")
                    if (!uefiPending.isFile || !ablPending.isFile) {
                        null
                    } else {
                        val minDriver = assets.open("s23_unlock_helper.efi").use { it.readBytes() }
                        val fullDriver = assets.open("s23_unlock_helper_full.efi").use { it.readBytes() }
                        val images = S23Builder.buildImages(profile, uefiPending, ablPending, minDriver, fullDriver)
                        val stored = s23Store.saveImages(profile.model, profile, images)
                        uefiPending.delete()
                        ablPending.delete()
                        stored
                    }
                }
                val saved = built
                if (saved == null) {
                    s23Log(getString(if (isUefi) R.string.s23_staged_uefi else R.string.s23_staged_abl))
                } else {
                    s23Saved = saved
                    s23Raw = null
                    s23Gates = emptyList()
                    s23PatchedVarstoreCacheSha = null
                    s23Log(getString(R.string.s23_build_ok, saved.model, saved.uefiBuild, saved.ablBuild))
                }
            } catch (e: PayloadException) {
                s23Log(getString(R.string.payload_error_failed, e.message ?: "S23 build failed"))
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Throwable) {
                s23Log(getString(R.string.action_failed, e.message ?: e.javaClass.simpleName))
            } finally {
                cacheFile?.delete()
                busy = false
                updateWriteButton()
                renderS23()
                if (built != null) runS23Preflight(showBusy = false)
            }
        }
    }

    private fun runS23Backup() {
        if (busy) return
        val profile = s23Profile ?: return
        val saved = s23Saved ?: return
        if (saved.model != profile.model) return
        s23CancelPreflight()
        busy = true
        updateWriteButton()
        updateS23Buttons()
        s23Log(getString(R.string.s23_backup_running))
        scope.launch {
            try {
                val out = withContext(Dispatchers.IO) {
                    val r = S23Ops.backup(s23Store.backupDir.absolutePath)
                    r.output.trim()
                }
                if (!out.contains("BACKUP_GOOD")) {
                    val fail = s23FailLine(out, listOf("BACKUP_STOPPED", "PART_FAIL"))
                    s23Log(getString(R.string.s23_backup_failed, fail))
                } else {
                    val kv = parseKv(out)
                    val parts = LinkedHashMap<String, S23Store.BackupPart>()
                    for (p in S23Partitions.all) {
                        val sha = kv["PART_${p.name.uppercase()}_SHA"].orEmpty()
                        val size = kv["PART_${p.name.uppercase()}_SIZE"]?.toLongOrNull() ?: 0L
                        if (Regex("^[0-9a-f]{64}$").matches(sha) && size == p.blocks.toLong() * 4096L) {
                            parts[p.name] = S23Store.BackupPart(sha, size, p.blocks)
                        }
                    }
                    if (parts.size != S23Partitions.all.size) throw IOException("backup output incomplete")
                    s23Store.saveBackupManifest(parts)
                    s23Store.clearPatchedVarstore()
                    s23Store.setLatchInstalled(false)
                    s23PatchedVarstoreCacheSha = null
                    s23Log(getString(R.string.s23_backup_ok, parts.size))
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Throwable) {
                s23Log(getString(R.string.s23_backup_failed, e.message ?: e.javaClass.simpleName))
            } finally {
                busy = false
                updateWriteButton()
                renderS23()
                runS23Preflight(showBusy = false)
            }
        }
    }

    private fun s23ConfirmWord(word: String, titleRes: Int, msgRes: Int, hintRes: Int, errorRes: Int, onOk: () -> Unit) {
        val input = EditText(this).apply {
            hint = getString(hintRes)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            setSingleLine()
        }
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(8), dp(24), 0)
            addView(input)
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle(titleRes)
            .setMessage(getString(msgRes) + "\n\n" + getString(R.string.brick_warning))
            .setView(container)
            .setPositiveButton(getString(android.R.string.ok), null)
            .setNegativeButton(getString(R.string.cancel), null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                if (input.text.toString().trim() != word) {
                    input.error = getString(errorRes)
                    return@setOnClickListener
                }
                dialog.dismiss()
                onOk()
            }
        }
        dialog.show()
    }

    private fun confirmS23Prepare() {
        if (busy) return
        val saved = s23Saved ?: return
        val raw = s23Raw ?: return
        val profile = s23Profile ?: return
        val stage = s23Stage(raw, s23Saved, profile)
        if (stage != "PREPARE" || s23Gates.isEmpty() || s23Gates.any { !it.ok } || !s23Acked || verdict?.canWrite != true) {
            s23Log(getString(R.string.s23_prepare_failed, "checks are not all green"))
            return
        }
        s23ConfirmWord("PREPARE", R.string.s23_prepare_dialog_title, R.string.s23_prepare_dialog_msg, R.string.s23_prepare_dialog_hint, R.string.s23_prepare_dialog_error) {
            executeS23Prepare(saved, profile)
        }
    }

    private fun executeS23Prepare(saved: S23Store.SavedS23, profile: S23Profile) {
        if (busy) return
        s23CancelPreflight()
        busy = true
        updateWriteButton()
        updateS23Buttons()
        s23Log(getString(R.string.s23_prepare_running))
        var ok = false
        scope.launch {
            try {
                val out = withContext(Dispatchers.IO) {
                    val varstore = s23Store.buildPatchedVarstoreFromBackup()
                    val kparam = s23Store.buildKparamBlockFromBackup()
                    val varSha = PayloadBuilder.sha256Hex(varstore.readBytes())
                    val kSha = PayloadBuilder.sha256Hex(kparam.readBytes())
                    val r = S23Ops.prepare(
                        s23Store.backupDir.absolutePath,
                        saved.uefi5m.absolutePath,
                        saved.toolsMin.absolutePath,
                        varstore.absolutePath,
                        kparam.absolutePath,
                        saved.uefi5mSha256,
                        saved.toolsMinSha256,
                        varSha,
                        kSha,
                        saved.toolsMin.length(),
                        profile.model,
                        profile
                    )
                    val text = r.output.trim()
                    if (!text.contains("PREPARE_GOOD")) {
                        throw S23OpException(text, s23FailLine(text, listOf("PREPARE_STOPPED", "PREPARE_RESTORE_FAILED")))
                    }
                    text
                }
                ok = true
                s23Log(getString(R.string.s23_prepare_ok))
            } catch (e: S23OpException) {
                s23Log(getString(R.string.s23_prepare_failed, e.message ?: "failed") + "\n\n" + e.output.takeLast(600))
            } catch (e: PayloadException) {
                s23Log(getString(R.string.s23_prepare_failed, e.message ?: "build failed"))
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Throwable) {
                s23Log(getString(R.string.s23_prepare_failed, e.message ?: e.javaClass.simpleName))
            } finally {
                busy = false
                updateWriteButton()
                renderS23()
                runS23Preflight(showBusy = false)
                if (ok) showS23RebootDialog(userQuefi = true)
            }
        }
    }

    private fun confirmS23Unlock() {
        if (busy) return
        val raw = s23Raw ?: return
        val profile = s23Profile ?: return
        val stage = s23Stage(raw, s23Saved, profile)
        if ((stage != "UNLOCK" && stage != "WAIT_MODE") || s23Gates.isEmpty() || s23Gates.any { !it.ok } || !s23Acked || verdict?.canWrite != true) {
            s23Log(getString(R.string.s23_unlock_failed, "checks are not all green"))
            return
        }
        s23ConfirmWord("UNLOCK", R.string.s23_unlock_dialog_title, R.string.s23_unlock_dialog_msg, R.string.s23_unlock_dialog_hint, R.string.s23_unlock_dialog_error) {
            executeS23Unlock()
        }
    }

    private fun copyFileAtomic(src: File, dst: File) {
        val tmp = File(dst.parentFile, dst.name + ".tmp")
        src.inputStream().use { ins -> tmp.outputStream().use { out -> ins.copyTo(out, 64 * 1024) } }
        moveFileAtomic(tmp, dst)
    }

    private fun executeS23Unlock() {
        if (busy) return
        val saved = s23Saved ?: return
        val profile = s23Profile ?: return
        s23CancelPreflight()
        busy = true
        updateWriteButton()
        updateS23Buttons()
        s23Log(getString(R.string.s23_unlock_running))
        var ok = false
        var already = false
        scope.launch {
            try {
                already = withContext(Dispatchers.IO) {
                    val r1 = S23Ops.unlockToolsfv(
                        s23Store.backupDir.absolutePath,
                        saved.toolsMin.absolutePath,
                        saved.toolsMinSha256,
                        saved.uefi5mSha256,
                        saved.toolsMin.length(),
                        profile.model,
                        profile
                    )
                    val out1 = r1.output.trim()
                    if (!out1.contains("UNLOCK_GOOD")) {
                        throw S23OpException(out1, s23FailLine(out1, listOf("UNLOCK_STOPPED", "UNLOCK_RESTORE_FAILED")))
                    }
                    val paramFile = File(s23Store.backupDir, "param_latch_live.img")
                    val logfsFile = File(s23Store.backupDir, "logfs_latch_live.img")
                    try {
                        val r2 = S23Ops.dumpForLatch(s23Store.backupDir.absolutePath, profile.model, profile)
                        val out2 = r2.output.trim()
                        if (!out2.contains("LATCH_DUMP_GOOD")) {
                            throw S23OpException(out2, s23FailLine(out2, listOf("LATCH_STOPPED")))
                        }
                        val paramLive = paramFile.readBytes()
                        val logfsLive = logfsFile.readBytes()
                        val pp = S23Latch.patchParam(paramLive)
                        val q = S23Latch.qparamFromPatchedParam(pp.image)
                        val lp = S23Latch.patchLogfs(logfsLive, q)
                        val anyChange = pp.changedBlocks.isNotEmpty() || lp.changedBlocks.isNotEmpty()
                        if (anyChange) {
                            val paramBefore = File(s23Store.backupDir, "param_before_latch.img")
                            val logfsBefore = File(s23Store.backupDir, "logfs_before_latch.img")
                            if (pp.changedBlocks.isNotEmpty()) {
                                if (!paramBefore.isFile) copyFileAtomic(paramFile, paramBefore)
                                else if (S23BackupArchive.sha256File(paramBefore) != S23BackupArchive.sha256File(paramFile)) {
                                    throw S23OpException("", "Existing param_before_latch.img differs from live param; refusing to overwrite.")
                                }
                            }
                            if (lp.changedBlocks.isNotEmpty()) {
                                if (!logfsBefore.isFile) copyFileAtomic(logfsFile, logfsBefore)
                                else if (S23BackupArchive.sha256File(logfsBefore) != S23BackupArchive.sha256File(logfsFile)) {
                                    throw S23OpException("", "Existing logfs_before_latch.img differs from live logfs; refusing to overwrite.")
                                }
                            }
                            val paramBlocks = pp.changedBlocks.map { idx ->
                                val f = File(s23Store.tempDir, "param_blk_$idx.bin")
                                f.writeBytes(pp.image.copyOfRange(idx * 4096, (idx + 1) * 4096))
                                idx to f
                            }
                            val logfsBlocks = lp.changedBlocks.map { idx ->
                                val f = File(s23Store.tempDir, "logfs_blk_$idx.bin")
                                f.writeBytes(lp.image.copyOfRange(idx * 4096, (idx + 1) * 4096))
                                idx to f
                            }
                            try {
                                val r3 = S23Ops.writeLatchBlocks(s23Store.backupDir.absolutePath, paramBlocks, logfsBlocks, profile.model, profile)
                                val out3 = r3.output.trim()
                                if (!out3.contains("LATCH_GOOD")) {
                                    throw S23OpException(out3, s23FailLine(out3, listOf("LATCH_STOPPED", "LATCH_RESTORE_FAILED")))
                                }
                            } finally {
                                paramBlocks.forEach { it.second.delete() }
                                logfsBlocks.forEach { it.second.delete() }
                            }
                        }
                        !anyChange
                    } finally {
                        paramFile.delete()
                        logfsFile.delete()
                    }
                }
                ok = true
                s23Store.setLatchInstalled(true)
                s23Log(getString(if (already) R.string.s23_unlock_ok else R.string.s23_latch_ok))
            } catch (e: S23OpException) {
                s23Log(getString(R.string.s23_unlock_failed, e.message ?: "failed") + if (e.output.isNotBlank()) "\n\n" + e.output.takeLast(600) else "")
            } catch (e: PayloadException) {
                s23Log(getString(R.string.s23_unlock_failed, e.message ?: "patch failed"))
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Throwable) {
                s23Log(getString(R.string.s23_unlock_failed, e.message ?: e.javaClass.simpleName))
            } finally {
                busy = false
                updateWriteButton()
                renderS23()
                runS23Preflight(showBusy = false)
                if (ok) showS23RebootDialog(userQuefi = false)
            }
        }
    }

    private fun confirmS23RestoreFull() {
        if (busy) return
        val raw = s23Raw ?: return
        val profile = s23Profile ?: return
        val stage = s23Stage(raw, s23Saved, profile)
        if (stage != "UNLOCKED" || s23Gates.isEmpty() || s23Gates.any { !it.ok } || !s23Acked) {
            s23Log(getString(R.string.s23_full_failed, "checks are not all green"))
            return
        }
        s23ConfirmWord("RESTORE", R.string.s23_restore_dialog_title, R.string.s23_restore_dialog_msg, R.string.s23_restore_dialog_hint, R.string.s23_restore_dialog_error) {
            executeS23RestoreFull()
        }
    }

    private fun executeS23RestoreFull() {
        if (busy) return
        val saved = s23Saved ?: return
        val profile = s23Profile ?: return
        s23CancelPreflight()
        busy = true
        updateWriteButton()
        updateS23Buttons()
        s23Log(getString(R.string.s23_full_running))
        var ok = false
        scope.launch {
            try {
                val out = withContext(Dispatchers.IO) {
                    val r = S23Ops.restoreFull(
                        s23Store.backupDir.absolutePath,
                        saved.toolsFull.absolutePath,
                        saved.toolsFullSha256,
                        saved.toolsFull.length(),
                        profile.model
                    )
                    r.output.trim()
                }
                if (!out.contains("FULL_GOOD")) {
                    throw S23OpException(out, s23FailLine(out, listOf("FULL_STOPPED", "FULL_RESTORE_FAILED")))
                }
                ok = true
                s23Log(getString(R.string.s23_full_ok))
            } catch (e: S23OpException) {
                s23Log(getString(R.string.s23_full_failed, e.message ?: "failed") + "\n\n" + e.output.takeLast(600))
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Throwable) {
                s23Log(getString(R.string.s23_full_failed, e.message ?: e.javaClass.simpleName))
            } finally {
                busy = false
                updateWriteButton()
                renderS23()
                runS23Preflight(showBusy = false)
                if (ok) showS23FullRebootDialog()
            }
        }
    }

    private fun showS23RebootDialog(userQuefi: Boolean) {
        AlertDialog.Builder(this)
            .setTitle(R.string.s23_reboot_title)
            .setMessage(if (userQuefi) R.string.s23_reboot_msg else R.string.s23_unlock_reboot_msg)
            .setPositiveButton(R.string.s23_reboot_now) { _, _ ->
                scope.launch {
                    withContext(Dispatchers.IO) {
                        if (userQuefi) S23Ops.rebootUserQuefiQuest() else S23Ops.rebootNormal()
                    }
                }
            }
            .setNegativeButton(R.string.s23_reboot_later, null)
            .show()
    }

    private fun showS23FullRebootDialog() {
        AlertDialog.Builder(this)
            .setTitle(R.string.s23_full_reboot_title)
            .setMessage(R.string.s23_full_reboot_msg)
            .setPositiveButton(R.string.s23_reboot_now) { _, _ ->
                scope.launch { withContext(Dispatchers.IO) { S23Ops.rebootNormal() } }
            }
            .setNegativeButton(R.string.btn_close, null)
            .show()
    }

    private fun runS23Verify() {
        if (busy) return
        s23CancelPreflight()
        busy = true
        updateWriteButton()
        updateS23Buttons()
        s23Log(getString(R.string.checking))
        scope.launch {
            try {
                val info = try {
                    withContext(Dispatchers.IO) { DeviceDetector.detect(this@MainActivity, checkRoot = false) }
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (_: Throwable) {
                    DeviceInfo()
                }
                device = info
                verdict = VerdictEngine.evaluate(info, db)
                renderDevice()
                s23Log(if (info.isUnlocked) getString(R.string.s23_verify_ok) else getString(R.string.s23_verify_failed, info.flashLocked.ifBlank { "?" }, info.vbmetaDeviceState.ifBlank { "?" }))
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Throwable) {
                s23Log(getString(R.string.action_failed, e.message ?: e.javaClass.simpleName))
            } finally {
                busy = false
                updateWriteButton()
                renderS23()
                runS23Preflight(showBusy = false)
            }
        }
    }

    private fun exportS23Backup() {
        if (busy) return
        val missing = S23Partitions.all.filter { !File(s23Store.backupDir, it.fileName).isFile }
        if (missing.isNotEmpty()) {
            s23Log(getString(R.string.s23_export_failed, "backup incomplete"))
            return
        }
        val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "application/zip"
            putExtra(Intent.EXTRA_TITLE, "oneunlock-s23-backup.zip")
        }
        try {
            startActivityForResult(intent, REQ_S23_EXPORT_BACKUP)
        } catch (e: Exception) {
            s23Log(getString(R.string.s23_export_failed, e.message ?: e.javaClass.simpleName))
        }
    }

    private fun exportS23BackupTo(uri: Uri) {
        if (busy) return
        busy = true
        updateWriteButton()
        updateS23Buttons()
        s23Log(getString(R.string.s23_export_running))
        scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    val out = contentResolver.openOutputStream(uri) ?: throw IOException("cannot open output")
                    out.use { S23BackupArchive.writeArchive(it, s23Store.backupDir) }
                }
                s23Log(getString(R.string.s23_export_ok))
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Throwable) {
                s23Log(getString(R.string.s23_export_failed, e.message ?: e.javaClass.simpleName))
            } finally {
                busy = false
                updateWriteButton()
                renderS23()
            }
        }
    }

    private fun importS23Backup() {
        if (busy) return
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
        }
        try {
            startActivityForResult(intent, REQ_S23_IMPORT_BACKUP)
        } catch (e: Exception) {
            s23Log(getString(R.string.s23_import_failed, e.message ?: e.javaClass.simpleName))
        }
    }

    private fun importS23BackupFrom(uri: Uri) {
        if (busy) return
        s23CancelPreflight()
        busy = true
        updateWriteButton()
        updateS23Buttons()
        s23Log(getString(R.string.s23_import_running))
        var refreshAfter = false
        scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    val input = contentResolver.openInputStream(uri) ?: throw IOException("cannot open input")
                    val parts = input.use { S23BackupArchive.extract(it, s23Store.backupDir) }
                    val stock = LinkedHashMap<String, S23Store.BackupPart>()
                    for (p in S23Partitions.all) {
                        val part = parts[p.fileName] ?: throw IOException("archive is missing ${p.fileName}")
                        stock[p.name] = part
                    }
                    s23Store.saveBackupManifest(stock)
                    s23Store.clearPatchedVarstore()
                    s23Store.setLatchInstalled(false)
                    s23PatchedVarstoreCacheSha = null
                }
                s23Log(getString(R.string.s23_import_ok))
                refreshAfter = true
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Throwable) {
                s23Log(getString(R.string.s23_import_failed, e.message ?: e.javaClass.simpleName))
            } finally {
                busy = false
                updateWriteButton()
                renderS23()
                if (refreshAfter) runS23Preflight(showBusy = false)
            }
        }
    }


    // ------------------------------------------------------------------ helpers

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density + 0.5f).toInt()

    private fun humanSize(bytes: Long): String = when {
        bytes >= 1024 * 1024 -> String.format(Locale.US, "%.2f MiB", bytes / 1048576.0)
        bytes >= 1024 -> String.format(Locale.US, "%.1f KiB", bytes / 1024.0)
        else -> "$bytes bytes"
    }
}
