package dev.oneunlock.app

import android.content.Intent
import android.content.res.ColorStateList
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.animation.DecelerateInterpolator
import android.view.animation.OvershootInterpolator
import android.view.inputmethod.EditorInfo
import android.widget.ArrayAdapter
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

    private var preflightRaw: Map<String, String>? = null
    private var gates: List<Gate> = emptyList()
    private var acked: Boolean = false
    private var currentPage = -1
    private var stepIndex = 0

    private val guideLabels = ArrayList<String>()
    private val guideModels = HashMap<String, DeviceModel>()

    companion object {
        private const val REQ_PICK = 4101
        private const val STEP_COUNT = 4
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = ActivityMainBinding.inflate(layoutInflater)
        setContentView(b.root)
        b.toolbarLayout.setTitle(getString(R.string.app_name))

        db = DeviceDb.parse(assets.open("device_db.json").bufferedReader().use { it.readText() })
        store = PayloadStore(this)
        savedPayload = store.current()
        acked = getSharedPreferences("unlock", MODE_PRIVATE).getBoolean("ack", false)

        setupTabs()
        bindDevicePage()
        bindPayloadPage()
        bindUnlockPage()
        setupGuide()
        renderPreflight()
        renderStep()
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
        val scroll = page as? ViewGroup ?: return
        val inner = scroll.getChildAt(0) as? ViewGroup ?: return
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
        renderPreflight()
        setBadge(getString(R.string.checking_badge), R.color.badge_gray, pulse = false)
        b.pageDevice.verdictSummary.text = ""
        scope.launch {
            val info = withContext(Dispatchers.IO) { DeviceDetector.detect(this@MainActivity, checkRoot = true) }
            device = info
            verdict = VerdictEngine.evaluate(info, db)
            renderDevice()
            renderPayloadRequirement()
            renderSavedPayload()
            updateWriteButton()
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
        d.marketName.ifBlank { d.model }.ifBlank { getString(R.string.state_unknown) }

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
        row(software, R.string.row_binary, d.firmware?.let { getString(R.string.value_binary, it.binaryLabel) } ?: getString(R.string.state_not_parsed))
        row(software, R.string.row_soc, d.soc)

        val status = b.pageDevice.statusRows
        status.removeAllViews()
        delay = 0
        row(status, R.string.row_boot_state, getString(if (d.isUnlocked) R.string.state_unlocked else R.string.state_locked))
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
        return db.profile(v.profileId) ?: DonorProfile.generic()
    }

    private fun profileFor(saved: PayloadStore.SavedPayload?): DonorProfile? {
        if (saved == null) return expectedProfile()
        return db.profile(saved.profileId) ?: if (saved.profileId == "generic") DonorProfile.generic() else null
    }

    private fun bindPayloadPage() {
        b.pagePayload.btnPickFile.setOnClickListener { pickPayloadInput() }
    }

    private fun renderPayloadRequirement() {
        val v = verdict ?: return
        val page = b.pagePayload
        val profile = expectedProfile()
        if (profile == null) {
            page.payloadRequirement.text = getString(R.string.payload_disabled)
            page.payloadProfileNote.text = v.summary
            page.btnPickFile.isEnabled = false
            page.btnPickFile.alpha = 0.45f
            return
        }
        page.btnPickFile.isEnabled = true
        page.btnPickFile.alpha = 1f
        if (profile.id == "generic") {
            page.payloadRequirement.text = getString(R.string.payload_universal, device.model.ifBlank { "?" })
            page.payloadProfileNote.text = getString(
                R.string.payload_universal_cap, humanSize(profile.maxPartitionBytes.toLong())
            )
        } else {
            page.payloadRequirement.text = getString(R.string.payload_required, profile.donorBuild ?: profile.id)
            page.payloadProfileNote.text = getString(R.string.payload_pinned_hint)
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
        if (requestCode != REQ_PICK || resultCode != RESULT_OK) return
        val uri: Uri = data?.data ?: return
        val profile = expectedProfile()
        if (profile == null) {
            showResultSection(getString(R.string.payload_error_title), R.color.verdict_red, getString(R.string.payload_no_builder))
            return
        }
        if (busy) return
        busy = true
        b.pagePayload.btnPickFile.isEnabled = false
        b.pagePayload.btnPickFile.alpha = 0.45f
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
                showResultSection(getString(R.string.payload_error_title), R.color.verdict_red, e.message ?: "payload build failed")
            } catch (e: Exception) {
                showResultSection(getString(R.string.payload_error_title), R.color.verdict_red, getString(R.string.payload_error_failed, e.message ?: e.javaClass.simpleName))
            } finally {
                busy = false
                b.pagePayload.btnPickFile.isEnabled = true
                b.pagePayload.btnPickFile.alpha = 1f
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

    private fun showResultSection(title: String, colorRes: Int, body: String) {
        val page = b.pagePayload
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

    private fun renderPayloadResult(result: BuildResult, profile: DonorProfile, saved: File) {
        val body = buildString {
            append(getString(R.string.payload_field_file) + ": " + result.outputName + "\n")
            append(getString(R.string.payload_field_size) + ": " + result.size + " bytes\n")
            append(getString(R.string.payload_field_sha) + ": " + result.sha256 + "\n")
            append(getString(R.string.payload_field_verified) + ": " + verifiedText(result.verifiedExact, profile.verified))
        }
        val title = getString(if (result.verifiedExact) R.string.payload_ok_title else R.string.payload_built_title)
        showResultSection(title, if (result.verifiedExact) R.color.verdict_green else R.color.verdict_blue, body)
        updateWriteButton()
    }

    private fun payloadMatchesDevice(saved: PayloadStore.SavedPayload): Boolean {
        if (saved.deviceModel != device.model || device.model.isBlank()) return false
        val profile = expectedProfile() ?: return false
        if (saved.profileId != profile.id) return false
        return profile.id == "generic" || saved.verified
    }

    private fun renderSavedPayload() {
        val saved = savedPayload
        if (saved == null || !payloadMatchesDevice(saved)) {
            b.pagePayload.payloadResultSection.visibility = View.GONE
            updateWriteButton()
            return
        }
        val body = buildString {
            append(getString(R.string.payload_field_file) + ": " + saved.file.name + "\n")
            append(getString(R.string.payload_field_size) + ": " + saved.size + " bytes\n")
            append(getString(R.string.payload_field_sha) + ": " + saved.sha256 + "\n")
            append(getString(R.string.payload_field_verified) + ": " + getString(if (saved.verified) R.string.payload_verified_yes else R.string.payload_verified_no))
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
        page.btnPrev.setOnClickListener { if (stepIndex > 0) { stepIndex--; renderStep() } }
        page.btnNext.setOnClickListener { if (stepIndex < STEP_COUNT - 1) { stepIndex++; renderStep() } }
        page.btnPreflight.setOnClickListener { runPreflight() }
        page.btnCheckRoot.setOnClickListener {
            scope.launch {
                page.rootStateText.text = getString(R.string.root_checking)
                val rooted = withContext(Dispatchers.IO) { RootShell.isRootAvailable() }
                page.rootStateText.text = getString(if (rooted) R.string.root_ok else R.string.root_missing)
                refreshDevice()
            }
        }
        page.btnEnableOem.setOnClickListener {
            scope.launch {
                page.oemStateText.text = getString(R.string.oem_running)
                val r = withContext(Dispatchers.IO) { UnlockOps.enableOemProps() }
                page.oemStateText.text = r.output.trim().ifBlank { "no output" }
                refreshDevice()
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
            scope.launch {
                page.oemStateText.text = getString(R.string.checking)
                val r = withContext(Dispatchers.IO) { UnlockOps.oemState() }
                val out = r.output.trim()
                val byte = Regex("PERSISTENT_BYTE=([0-9a-fA-F]+)").find(out)?.groupValues?.get(1)?.lowercase()
                val summary = when (byte) {
                    "01" -> getString(R.string.oem_enabled)
                    null -> getString(R.string.oem_unreadable)
                    else -> getString(R.string.oem_disabled, byte)
                }
                page.oemStateText.text = summary + "\n\n" + out
                refreshDevice()
            }
        }
        page.btnBackup.setOnClickListener {
            scope.launch {
                page.backupText.text = getString(R.string.backup_running)
                val r = withContext(Dispatchers.IO) { UnlockOps.backup(store.backupDir) }
                val out = r.output.trim()
                page.backupText.text = if (r.ok && out.contains("toolsfv-orig.bin")) {
                    getString(R.string.backup_saved, store.backupDir) + "\n\n" + out
                } else {
                    getString(R.string.backup_failed) + ":\n" + out
                }
                refreshDevice()
            }
        }
        page.btnWrite.setOnClickListener { confirmAndWrite() }
        page.btnRestore.setOnClickListener { confirmAndRestore() }
        page.btnVerifyUnlock.setOnClickListener {
            scope.launch {
                page.verifyText.text = getString(R.string.checking)
                val info = withContext(Dispatchers.IO) { DeviceDetector.detect(this@MainActivity, checkRoot = false) }
                page.verifyText.text = buildString {
                    append(getString(if (info.isUnlocked) R.string.verify_unlocked else R.string.verify_not_unlocked))
                    append("\nflash.locked=" + info.flashLocked.ifBlank { "?" })
                    append("\nverifiedbootstate=" + info.verifiedBootState.ifBlank { "?" })
                    append("\nvbmeta.device_state=" + info.vbmetaDeviceState.ifBlank { "?" })
                }
                refreshDevice()
            }
        }
        updateWriteButton()
    }

    private fun renderStep() {
        val page = b.pageUnlock
        val steps = listOf(page.stepPrepare, page.stepBackup, page.stepWrite, page.stepUnlock)
        val names = listOf(
            R.string.step_name_prepare, R.string.step_name_backup,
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
            recomputeGates()
        }
    }

    private fun evaluateGates(raw: Map<String, String>, saved: PayloadStore.SavedPayload?): List<Gate> {
        val v = verdict
        val profile = profileFor(saved)
        val g = ArrayList<Gate>()

        g.add(Gate(getString(R.string.gate_device), v?.canWrite == true, v?.badge ?: "?"))

        val rootOk = raw["UID"] == "0"
        g.add(Gate(getString(R.string.gate_root), rootOk, "uid=" + (raw["UID"] ?: "?")))

        val bat = device.batteryPercent
        g.add(Gate(getString(R.string.gate_battery), bat >= 50, if (bat < 0) getString(R.string.state_unknown) else "$bat%"))

        val payloadSha = raw["PAYLOAD_SHA"] ?: "missing"
        val payloadSize = raw["PAYLOAD_SIZE"]?.toLongOrNull() ?: 0L
        var payloadOk = saved != null && profile != null && payloadMatchesDevice(saved)
        var payloadDetail = if (saved == null) getString(R.string.gate_no_payload) else saved.file.name + " · " + saved.size + " bytes"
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
        g.add(Gate(getString(R.string.gate_payload), payloadOk, payloadDetail))

        val isBlock = raw["TARGET_BLOCK"] == "1"
        val targetSize = raw["TARGET_SIZE"]?.toLongOrNull() ?: 0L
        var targetOk = isBlock && targetSize > 0 && saved != null && targetSize >= saved.size.toLong()
        var targetDetail = "block=$isBlock size=" + (if (targetSize > 0) humanSize(targetSize) else getString(R.string.state_unknown))
        if (profile?.partitionSizeBytes != null && targetSize != profile.partitionSizeBytes) {
            targetOk = false
            targetDetail = "expected " + humanSize(profile.partitionSizeBytes) + ", got " + humanSize(targetSize)
        }
        g.add(Gate(getString(R.string.gate_target), targetOk, targetDetail))

        val byte = raw["PERSISTENT_BYTE"]?.lowercase()
        val pdb = raw["PDB"] ?: ""
        val pdbSaysFalse = pdb.contains("OEM unlock state:", true) && !pdb.contains("true", true)
        val oemOk = byte == "01" && !pdbSaysFalse
        val oemDetail = "persistent 0x7FFFF=" + (byte ?: "?") + if (pdbSaysFalse) ", persistent_data_block says false" else ""
        g.add(Gate(getString(R.string.gate_oem), oemOk, oemDetail))

        val curSha = raw["TOOLSFV_SHA"] ?: "missing"
        val backupSha = raw["BACKUP_SHA"] ?: "missing"
        val backupSize = raw["BACKUP_SIZE"]?.toLongOrNull() ?: 0L
        val backupOk = backupSha != "missing" && backupSha == curSha && backupSize == targetSize && backupSize > 0
        val backupDetail = if (backupSha == "missing") getString(R.string.gate_no_backup) else
            if (backupSha != curSha) "backup does not match current toolsfv" else
                if (backupSize != targetSize) "backup size differs from partition" else "sha256 " + backupSha.take(16) + "… matches current toolsfv"
        g.add(Gate(getString(R.string.gate_backup), backupOk, backupDetail))

        val otaCount = raw["OTA_COUNT"]?.toIntOrNull() ?: -1
        g.add(Gate(getString(R.string.gate_ota), otaCount == 0, if (otaCount < 0) "?" else "$otaCount /data/ota_package"))

        g.add(Gate(
            getString(R.string.gate_ack), acked,
            getString(if (acked) R.string.gate_ack_confirmed else R.string.gate_ack_todo)
        ))

        g.add(Gate(getString(R.string.gate_locked), !device.isUnlocked, "flash.locked=" + device.flashLocked.ifBlank { "?" }))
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
                text = "✗  " + gate.label + "\n      " + gate.detail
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
        page.btnRestore.isEnabled = v?.level != VerdictLevel.UNLOCKED && !busy
        page.btnRestore.alpha = if (page.btnRestore.isEnabled) 1f else 0.45f
        page.btnPreflight.isEnabled = !busy
    }

    private fun confirmAndWrite() {
        val v = verdict ?: return
        val saved = savedPayload
        val profile = expectedProfile()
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
        val dialog = AlertDialog.Builder(this)
            .setTitle(getString(R.string.write_dialog_title))
            .setMessage(getString(R.string.write_dialog_msg, saved.file.name, saved.size, saved.sha256))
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
            executeWrite(saved)
        }
    }

    private fun executeWrite(saved: PayloadStore.SavedPayload) {
        val page = b.pageUnlock
        pageWriteText(getString(R.string.write_writing))
        scope.launch {
            val r = withContext(Dispatchers.IO) {
                UnlockOps.write(saved.file.absolutePath, saved.sha256, saved.size.toLong(), store.backupDir)
            }
            val out = r.output.trim()
            pageWriteText(when {
                out.contains("WRITE_GOOD") -> getString(R.string.write_good)
                out.contains("WRITE_NOT_NEEDED") -> getString(R.string.write_not_needed)
                out.contains("WRITE_STOPPED") -> getString(R.string.write_stopped)
                out.contains("RESTORED") -> getString(R.string.write_restored)
                out.contains("RESTORE_FAILED") -> getString(R.string.write_restore_failed)
                else -> getString(R.string.write_no_end)
            })
            busy = false
            preflightRaw = null
            gates = emptyList()
            renderPreflight()
            updateWriteButton()
        }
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
        val page = b.pageUnlock
        busy = true
        updateWriteButton()
        page.restoreText.text = getString(R.string.restore_running)
        scope.launch {
            val r = withContext(Dispatchers.IO) { UnlockOps.restore(store.backupDir) }
            val out = r.output.trim()
            page.restoreText.text = when {
                out.contains("RESTORE_GOOD") -> getString(R.string.restore_good)
                out.contains("NO_BACKUP") -> getString(R.string.restore_no_backup)
                else -> getString(R.string.restore_failed)
            }
            busy = false
            preflightRaw = null
            gates = emptyList()
            renderPreflight()
            updateWriteButton()
        }
    }

    // ------------------------------------------------------------------ guide page

    private fun setupGuide() {
        val order = listOf("S23", "S24", "S25", "S26", "Z")
        val models = db.models.values.sortedWith(
            compareBy<DeviceModel> { m ->
                val idx = order.indexOf(m.series)
                if (idx < 0) 99 else idx
            }.thenBy { it.name }.thenBy { it.code }
        )
        guideLabels.clear()
        guideModels.clear()
        for (m in models) {
            val label = "${m.name} · ${m.code}"
            guideLabels.add(label)
            guideModels[label] = m
        }
        val adapter = ArrayAdapter(this, android.R.layout.simple_dropdown_item_1line, guideLabels)
        b.pageGuide.guideSearch.setAdapter(adapter)
        b.pageGuide.guideSearch.setOnItemClickListener { _, _, position, _ ->
            val label = guideLabels.getOrNull(position) ?: return@setOnItemClickListener
            b.pageGuide.guideSearch.setText(label)
            b.pageGuide.guideSearch.setSelection(label.length)
            renderCompatibility(guideModels[label])
        }
        b.pageGuide.guideSearch.setOnEditorActionListener { v, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH || actionId == EditorInfo.IME_ACTION_DONE) {
                val text = b.pageGuide.guideSearch.text.toString().trim()
                val match = guideLabels.firstOrNull { it.equals(text, ignoreCase = true) }
                if (match != null) renderCompatibility(guideModels[match]) else renderUnknown(text)
                true
            } else false
        }
    }

    private fun showGuideResult(title: String, colorRes: Int, body: String) {
        val page = b.pageGuide
        page.guideResult.visibility = View.VISIBLE
        page.guideResultTitle.text = title
        page.guideResultTitle.setTextColor(ContextCompat.getColor(this, colorRes))
        page.guideResultBody.text = body
        page.guideResult.alpha = 0f
        page.guideResult.translationY = dp(8).toFloat()
        page.guideResult.animate().alpha(1f).translationY(0f).setDuration(200)
            .setInterpolator(DecelerateInterpolator(1.6f)).start()
    }

    private fun renderUnknown(text: String) {
        val name = text.ifBlank { getString(R.string.state_unknown) }
        showGuideResult(
            getString(R.string.guide_not_listed_title) + " · " + name,
            R.color.verdict_amber,
            getString(R.string.guide_not_listed_body, name)
        )
    }

    private fun renderCompatibility(model: DeviceModel?) {
        if (model == null) {
            renderUnknown(b.pageGuide.guideSearch.text.toString())
            return
        }
        val profile = db.profile(model.profileId)
        val (labelRes, colorRes, reason) = when {
            model.vendor != "qualcomm" -> Triple(R.string.tier_not_applicable, R.color.verdict_gray, getString(R.string.guide_reason_not_applicable, model.soc))
            model.tier == "ruled_out" -> Triple(R.string.tier_ruled_out, R.color.verdict_gray, getString(R.string.guide_reason_ruled_out))
            model.tier == "no_donor" -> Triple(R.string.tier_no_donor, R.color.verdict_amber, getString(R.string.guide_reason_no_donor))
            model.tier == "confirmed" -> Triple(R.string.tier_confirmed, R.color.verdict_green, getString(R.string.guide_reason_confirmed))
            model.tier == "candidate_high" -> Triple(R.string.tier_candidate_high, R.color.verdict_blue, getString(R.string.guide_reason_candidate))
            model.tier == "candidate_likely" -> Triple(R.string.tier_candidate_likely, R.color.verdict_blue, getString(R.string.guide_reason_candidate))
            else -> Triple(R.string.state_unknown, R.color.verdict_gray, "")
        }
        val body = buildString {
            append(model.code)
            append(" · ")
            append(model.soc)
            if (reason.isNotBlank()) append("\n").append(reason)
            if (profile?.donorBuild != null) append("\n").append(getString(R.string.guide_result_donor, profile.donorBuild))
        }
        showGuideResult("${model.name} · ${getString(labelRes)}", colorRes, body)
    }

    // ------------------------------------------------------------------ helpers

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density + 0.5f).toInt()

    private fun humanSize(bytes: Long): String = when {
        bytes >= 1024 * 1024 -> String.format(Locale.US, "%.2f MiB", bytes / 1048576.0)
        bytes >= 1024 -> String.format(Locale.US, "%.1f KiB", bytes / 1024.0)
        else -> "$bytes bytes"
    }
}
