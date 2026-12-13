
package com.battlesbudz.llamabrospike

import android.Manifest
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Rect
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Bundle
import android.text.InputType
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.*
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import com.suhel.llamabro.DeviceKind
import com.suhel.llamabro.conversation.Conversation
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collect
import org.json.JSONObject
import java.io.File
import java.util.Locale
import java.util.Date
import java.text.SimpleDateFormat

class MainActivity : ComponentActivity() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private lateinit var logView: TextView
    private lateinit var statusView: TextView
    private var chat: Conversation? = null
    private var selectedBrain = Models.QWEN
    private var selectedBackend = DeviceKind.Npu
    private var lastDiag: JSONObject? = null
    private var asrResult: JSONObject? = null
    @Volatile private var earsLive = false
    private lateinit var bigStatus: TextView
    private lateinit var progressBar: ProgressBar
    private lateinit var runBtn: Button
    private lateinit var stopBtn: Button
    private lateinit var sendBtn: Button
    private var testJob: Job? = null
    private lateinit var gateScroll: ScrollView
    @Volatile private var testRunning = false
    private var pendingTestAfterPerm = false
    private lateinit var gateBtn: Button
    private lateinit var licenseConfirmBtn: Button
    private lateinit var reopenLicenseBtn: Button
    private lateinit var tokenInput: EditText
    private lateinit var saveTokenBtn: Button
    private var gateState = GateState()
    private var lastClipboardFeedback: String? = null

    private val permLauncher = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { res ->
        log("Permissions: $res")
        if (pendingTestAfterPerm) { pendingTestAfterPerm = false; startTest() }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        gateState = loadGateState()
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(28, 28, 28, 28) }
        val scroll = ScrollView(this)
        gateScroll = scroll
        scroll.addView(root)
        setContentView(scroll)

        fun title(t: String) = TextView(this).apply {
            text = t; textSize = 20f; setTextColor(Color.rgb(255, 179, 0)); setPadding(0, 28, 0, 8)
        }
        fun note(t: String) = TextView(this).apply { text = t; textSize = 14f; setTextColor(Color.LTGRAY) }
        fun btn(t: String, fn: () -> Unit) = Button(this).apply {
            text = t; layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            setOnClickListener { fn() }
        }
        fun row(vararg views: android.view.View): LinearLayout = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            views.forEach { addView(it, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)) }
        }

        root.addView(TextView(this).apply { text = "Llama Bro Spike v8"; textSize = 26f; setTextColor(Color.WHITE) })
        root.addView(note("One button. It downloads everything itself, runs the test, and asks you to read one sentence. Nothing to set up."))
        bigStatus = TextView(this).apply { text = "v9 · Known-good control model first, then Qwen3.5, plain llama.cpp config. Stop test halts immediately; Send result shares a JSON file, even mid-run. Tap Run test; leave the app open on screen."; textSize = 18f; setTextColor(Color.WHITE); setPadding(0, 20, 0, 12) }
        root.addView(bigStatus)
        progressBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply { max = 100; progress = 0 }
        root.addView(progressBar)
        runBtn = Button(this).apply {
            text = "▶  Run test"; textSize = 24f
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 180)
            setOnClickListener { runTest() }
        }
        root.addView(runBtn)
        stopBtn = Button(this).apply {
            text = "■  Stop test"; textSize = 22f; isEnabled = false
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 150)
            setOnClickListener { stopTest() }
        }
        root.addView(stopBtn)
        sendBtn = Button(this).apply {
            text = "Send result (always works, even mid-run)"; textSize = 20f; isEnabled = true
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 150)
            setOnClickListener { exportJson() }
        }
        root.addView(sendBtn)
        val gateArea = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(gateArea)
        gateBtn = Button(this).apply {
            text = "Accept VoxNexus license"; textSize = 20f; visibility = android.view.View.GONE
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 150)
            setOnClickListener { gateTap() }
        }
        gateArea.addView(gateBtn)
        licenseConfirmBtn = Button(this).apply {
            text = "I accepted the license"; visibility = android.view.View.GONE
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            setOnClickListener { confirmLicense() }
        }
        gateArea.addView(licenseConfirmBtn)
        tokenInput = EditText(this).apply {
            hint = "Paste Hugging Face hf_ token"; setTextColor(Color.WHITE); setHintTextColor(Color.GRAY)
            setSingleLine(true)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            visibility = android.view.View.GONE
        }
        gateArea.addView(tokenInput)
        saveTokenBtn = Button(this).apply {
            text = "Save token"; visibility = android.view.View.GONE
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            setOnClickListener { captureToken(tokenInput.text.toString(), "paste") }
        }
        gateArea.addView(saveTokenBtn)
        reopenLicenseBtn = Button(this).apply {
            text = "Re-open license page"; visibility = android.view.View.GONE
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            setOnClickListener { openLicensePage(reopen = true) }
        }
        gateArea.addView(reopenLicenseBtn)
        statusView = note(""); root.addView(statusView)
        val secondary = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; visibility = android.view.View.GONE }
        root.addView(btn("More options (chat, ambient, Gemma) — not needed for the test") {
            secondary.visibility = if (secondary.visibility == android.view.View.GONE) android.view.View.VISIBLE else android.view.View.GONE
        })
        root.addView(secondary)

        // ---- Models (secondary) ----
        secondary.addView(title("1. Models (download once)"))
        for (spec in Models.ALL) {
            secondary.addView(btn("Download ${spec.label} (${spec.approxGb})") { downloadModel(spec) })
        }
        secondary.addView(row(
            btn("Qwen 4B primary") { selectedBrain = Models.QWEN; log("Brain = Qwen3.5-4B primary") },
            btn("Qwen 2B fallback") { selectedBrain = Models.QWEN2B; log("Brain = Qwen3.5-2B fallback") },
            btn("Qwen 4B") { selectedBrain = Models.QWEN; log("Brain = Qwen3.5-4B secondary arm") },
            btn("Gemma E2B") { selectedBrain = Models.GEMMA; log("Brain = Gemma 3n E2B") },
        ))
        val backendRow = row(
            btn("Backend: NPU") { selectedBackend = DeviceKind.Npu; log("Backend pinned NPU") },
            btn("Backend: GPU") { selectedBackend = DeviceKind.Gpu; log("Backend pinned GPU") },
            btn("Backend: CPU") { selectedBackend = DeviceKind.Cpu; log("Backend pinned CPU (labeled, never silent)") },
        ); secondary.addView(backendRow)

        // ---- Diagnostics ----
        secondary.addView(title("2. Diagnostics (kill criteria)"))
        secondary.addView(note(Diagnostics.KILL_CRITERIA.joinToString("\n") { "• $it" }))
        secondary.addView(btn("Run brain diagnostics (backends, decode, TTFT, tools)") { runDiag() })
        secondary.addView(btn("Export diagnostics JSON (share)") { exportJson() })

        // ---- Chat + tools ----
        secondary.addView(title("3. Chat + typed tools (approval demo)"))
        secondary.addView(btn("Load brain for chat (pinned backend above)") { loadChat() })
        val chatInput = EditText(this).apply {
            hint = "Try: Remind me to water the plants tonight"
            setTextColor(Color.WHITE); setHintTextColor(Color.GRAY)
        }
        secondary.addView(chatInput)
        secondary.addView(btn("Send") { sendChat(chatInput.text.toString()) })
        val approvalRow = row(
            btn("Approve tool call") { decideApproval(true) },
            btn("Deny tool call") { decideApproval(false) },
        ); secondary.addView(approvalRow)

        // ---- Ears ----
        secondary.addView(title("4. Ears — VoxNexus 24M"))
        secondary.addView(note("VoxNexus license and token setup are handled in the main Run test flow."))
        secondary.addView(note("ASR check: tap, then read this sentence aloud: \"The quick brown fox jumps over the lazy dog near the harbor.\""))
        secondary.addView(btn("Run ASR check (10 s recording)") { runAsrCheck() })
        secondary.addView(btn("Live ears on/off (streaming partials)") { toggleLiveEars() })

        // ---- Ambient + memory ----
        secondary.addView(title("5. Always-listening + memory"))
        secondary.addView(note("Mic → Silero VAD → ears → transcript text only. Audio is discarded. Persistent notification with Pause/Stop."))
        secondary.addView(row(
            btn("Start ambient") { startAmbient() },
            btn("Pause") { serviceAction(AmbientService.ACTION_PAUSE) },
            btn("Resume") { serviceAction(AmbientService.ACTION_RESUME) },
            btn("Stop") { serviceAction(AmbientService.ACTION_STOP) },
        ))
        secondary.addView(row(
            btn("Retention 7 days") { Store.setRetentionDays(this, 7); log("Retention 7 days"); refreshStatus() },
            btn("Retention 30 days") { Store.setRetentionDays(this, 30); log("Retention 30 days"); refreshStatus() },
            btn("Retention forever") { Store.setRetentionDays(this, 0); log("Retention forever"); refreshStatus() },
        ))
        secondary.addView(btn("Delete all transcripts") { Store.deleteAll(this); log("All transcripts deleted"); refreshStatus() })
        secondary.addView(btn("Show recent transcripts") {
            val segs = Store.all(this).takeLast(15)
            log(if (segs.isEmpty()) "(no transcripts yet)" else segs.joinToString("\n") { "[${it.source}] ${it.text}" })
        })
        secondary.addView(btn("Embed transcripts (batch, bge-small CPU)") {
            scope.launch {
                runCatching { Engine.embedMissing(this@MainActivity) { log(it) } }
                    .onFailure { log("Embed FAILED: ${it.message}") }
                refreshStatus()
            }
        })
        val searchInput = EditText(this).apply {
            hint = "Search memory: what did we say about…"
            setTextColor(Color.WHITE); setHintTextColor(Color.GRAY)
        }
        secondary.addView(searchInput)
        secondary.addView(btn("Search memory") {
            val q = searchInput.text.toString().trim(); if (q.isEmpty()) return@btn
            scope.launch {
                runCatching {
                    val (mode, hits) = Engine.searchMemory(this@MainActivity, q)
                    log("Search [$mode] \"$q\":\n" + if (hits.isEmpty()) "(no hits)" else hits.joinToString("\n") { "• ${it.text}" })
                }.onFailure { log("Search FAILED: ${it.message}") }
            }
        })
        secondary.addView(btn("Battery report (ambient session)") {
            log("Battery: " + Diagnostics.batteryReport(this).toString(2))
        })

        root.addView(title("Log"))
        logView = TextView(this).apply { textSize = 13f; setTextColor(Color.rgb(200, 230, 200)); setTextIsSelectable(true) }
        root.addView(logView)
        refreshStatus()
        val previousState = Breadcrumbs.readState(this)
        val previousRunCrashed = BreadcrumbLogic.previousRunDied(previousState?.first)
        if (previousRunCrashed) {
            val stage = previousState!!.second
            log(BreadcrumbLogic.formatDiedMessage(stage))
            val tail = Breadcrumbs.tail(this).joinToString("\n")
            log("Breadcrumbs:\n$tail")
            log("Native log tail:\n${NativeLog.tail(this).joinToString("\n")}")
            bigStatus.text = "Last run died at: $stage. Tap Send result to send the partial logs, or Run test to redo it."
            getSharedPreferences("spike", MODE_PRIVATE).edit().putString("lastCrashStage", stage)
                .putString("lastCrashBreadcrumbs", tail).commit()
            Breadcrumbs.setState(this, "crashed-reported", stage)
        } else {
            getSharedPreferences("spike", MODE_PRIVATE).getString("lastCrashStage", null)?.let {
                log("Previous crash on record at stage: $it (included in Send result).")
            }
        }
        val restoringGate = gateState.started && !Ears.installed(this) && savedToken() == null
        if (restoringGate) {
            renderGate("Resuming where you left off: ${gateLocation()}.")
            log("Gate restored: ${gateLocation()}.")
        }
        val saved = getSharedPreferences("spike", MODE_PRIVATE).getString("lastResultJson", null)
        if (saved != null) {
            sendBtn.isEnabled = true
            if (!restoringGate && !previousRunCrashed) bigStatus.text = "Last test result is saved. Tap Send result, or Run test to redo it."
        }
        log("Ready. Tap Run test.")
    }

    private fun log(s: String) {
        runOnUiThread {
            logView.text = (logView.text.toString() + "\n" + s).takeLast(12000)
        }
    }

    private fun refreshStatus() {
        val p = getSharedPreferences("spike", MODE_PRIVATE)
        statusView.text = buildString {
            append("Qwen 2B: ${if (Models.installed(this@MainActivity, Models.QWEN2B)) "installed" else "not downloaded"} · ")
            append("Qwen 4B: ${if (Models.installed(this@MainActivity, Models.QWEN)) "installed" else "not downloaded"} · ")
            append("Gemma: ${if (Models.installed(this@MainActivity, Models.GEMMA)) "installed" else "not downloaded"} · ")
            append("Embedder: ${if (Models.installed(this@MainActivity, Models.EMBED)) "installed" else "not downloaded"}\n")
            append("Ears: ${if (Ears.installed(this@MainActivity)) "installed" else "not installed"} · ")
            append("Ambient: ${if (p.getBoolean("ambientOn", false)) (if (p.getBoolean("ambientPaused", false)) "PAUSED" else "LISTENING") else "off"} · ")
            append("Transcripts: ${Store.all(this@MainActivity).size} · Retention: ${Store.retentionDays(this@MainActivity).let { if (it <= 0) "forever" else "$it days" }}")
            p.getString("ambientError", null)?.let { append("\nAmbient error: $it") }
        }
    }

    private fun ensurePerms(): Boolean {
        val need = mutableListOf(Manifest.permission.RECORD_AUDIO, Manifest.permission.POST_NOTIFICATIONS)
            .filter { ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED }
        if (need.isNotEmpty()) { permLauncher.launch(need.toTypedArray()); return false }
        return true
    }

    private fun downloadModel(spec: Models.Spec) {
        scope.launch {
            runCatching { ensureModel(spec, 0, 100, spec.label) }
                .onSuccess { log("${spec.label} installed and SHA-256 verified (${Models.file(this@MainActivity, spec).length()} bytes)") }
                .onFailure { log("Download/integrity FAILED ${spec.label}: ${it.message}") }
            refreshStatus()
        }
    }

    private fun setProgress(pct: Int, msg: String) {
        runOnUiThread { progressBar.progress = pct.coerceIn(0, 100); bigStatus.text = "$msg  ($pct%)" }
    }

    private suspend fun ensureModel(spec: Models.Spec, from: Int, to: Int, plain: String) {
        val f = Models.file(this, spec)
        val part = File(f.parentFile, f.name + ".part")
        if (Models.cacheVerified(this, spec, f)) { setProgress(to, "$plain already on the phone (verified)"); return }
        if (f.exists()) {
            val result = withContext(Dispatchers.IO) {
                ModelIntegrity.verify(f, spec.expectedBytes, spec.sha256) { done, total ->
                    log("Verifying ${spec.id}: ${done / 1_000_000}/${total / 1_000_000} MB")
                }
            }
            if (result.verified) {
                Models.rememberVerified(this, spec, f)
                setProgress(to, "$plain already on the phone (verified)")
                return
            }
            log("${spec.label} integrity mismatch: expected ${spec.expectedBytes} bytes / ${spec.sha256}; actual ${result.bytes} bytes / ${result.sha256}. Deleting and redownloading once.")
            f.delete(); part.delete(); Models.clearVerified(this, spec)
        }
        var finalResult: ModelIntegrity.Result? = null
        var lastFailure: Throwable? = null
        for (attempt in 0..1) {
            try {
                setProgress(from, "Downloading $plain (${spec.approxGb})…")
                val checked = Downloader.download(spec.url, f, expectedBytes = spec.expectedBytes,
                    expectedSha256 = spec.sha256,
                    onIntegrityProgress = { done, total -> log("Verifying ${spec.id}: ${done / 1_000_000}/${total / 1_000_000} MB") }) { done, total ->
                    if (testJob?.isCancelled == true) throw CancellationException("stopped by user")
                    if (total > 0) setProgress(from + ((to - from) * done / total).toInt(),
                        "Downloading $plain… ${done / 1_000_000} of ${total / 1_000_000} MB")
                }
                if (checked?.verified == true) { finalResult = checked; break }
                f.delete(); part.delete(); Models.clearVerified(this, spec)
                lastFailure = IllegalStateException("Downloader completed without an integrity result for ${spec.label}")
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                lastFailure = e
                if (attempt == 0 && part.exists() && part.length() != spec.expectedBytes) part.delete()
            }
            if (attempt == 0) log("Retrying ${spec.label} once after download/integrity failure.")
        }
        val verified = finalResult ?: throw IllegalStateException("${spec.label} failed integrity after one retry: ${lastFailure?.message ?: "unknown failure"}")
        Models.rememberVerified(this, spec, f)
        log("$plain installed: ${verified.bytes} bytes, SHA-256 ${verified.sha256} verified")
        setProgress(to, "$plain installed and verified")
    }

    private fun savedToken(): String? =
        getSharedPreferences("spike", MODE_PRIVATE).getString("hfToken", null)?.takeIf { it.isNotBlank() }

    private fun loadGateState(): GateState {
        val p = getSharedPreferences("spike", MODE_PRIVATE)
        return GateLogic.restore(
            p.getBoolean("gateStarted", false), p.getBoolean("licenseAccepted", false),
            p.getInt("gateStep", 0), p.getBoolean("awaitingToken", false),
        )
    }

    private fun persistGateState() {
        val p = getSharedPreferences("spike", MODE_PRIVATE)
        check(p.edit().putBoolean("gateStarted", gateState.started)
            .putBoolean("licenseAccepted", gateState.licenseAccepted).putInt("gateStep", GateLogic.stepCode(gateState))
            .putBoolean("awaitingToken", gateState.awaitingToken).commit()) { "Could not persist gate state" }
    }

    private fun transition(event: GateEvent) {
        gateState = GateLogic.transition(gateState, event)
        lastClipboardFeedback = null
        persistGateState()
    }

    private fun gateLocation(): String = when (gateState.step) {
        GateStep.LICENSE, GateStep.NOT_STARTED -> "license acceptance"
        GateStep.TOKEN -> "token creation"
        GateStep.COMPLETE -> "test setup complete"
    }

    private suspend fun downloadEarsSuspend(from: Int, to: Int) {
        if (Ears.installed(this)) { setProgress(to, "VoxNexus ears already on the phone"); return }
        val token = savedToken() ?: throw IllegalStateException("VoxNexus license step not done yet")
        setProgress(from, "Downloading VoxNexus ears (27 MB)…")
        val remote = withContext(Dispatchers.IO) { Ears.discoverRemote(token) }
        val n = remote.size
        remote.forEachIndexed { i, (url, name) ->
            val f = File(Store.earsDir(this), name)
            if (!(f.exists() && f.length() > 100)) {
                Downloader.download(url, f, token) { done, total ->
                    if (total > 0) setProgress(from + ((to - from) * (i + done.toDouble() / total) / n).toInt(),
                        "Downloading VoxNexus ears…")
                }
            }
        }
        Ears.markInstalled(this)
        transition(GateEvent.EarsInstalled)
        log("Ears installed: ${Ears.LABEL}")
    }

    // ---- VoxNexus gate ----
    private fun renderGate(msg: String) {
        runBtn.isEnabled = true
        gateBtn.visibility = android.view.View.VISIBLE
        licenseConfirmBtn.visibility = if (gateState.step == GateStep.LICENSE) android.view.View.VISIBLE else android.view.View.GONE
        tokenInput.visibility = if (gateState.step == GateStep.TOKEN) android.view.View.VISIBLE else android.view.View.GONE
        saveTokenBtn.visibility = if (gateState.step == GateStep.TOKEN) android.view.View.VISIBLE else android.view.View.GONE
        reopenLicenseBtn.visibility = if (gateState.step == GateStep.TOKEN) android.view.View.VISIBLE else android.view.View.GONE
        gateBtn.text = if (gateState.step == GateStep.LICENSE || gateState.step == GateStep.NOT_STARTED)
            "▶ Accept VoxNexus license" else "▶ Create token — copy it, then return"
        bigStatus.text = msg
        gateBtn.requestFocus()
        gateScroll.post { gateBtn.requestRectangleOnScreen(Rect(0, 0, gateBtn.width, gateBtn.height), true) }
    }

    private fun gateTap() {
        when (gateState.step) {
            GateStep.LICENSE, GateStep.NOT_STARTED -> openLicensePage(reopen = false)
            GateStep.TOKEN -> openTokenPage()
            GateStep.COMPLETE -> runTest()
        }
    }

    private fun openLicensePage(reopen: Boolean) {
        transition(GateEvent.LicensePageOpened)
        check(getSharedPreferences("spike", MODE_PRIVATE).edit().putBoolean("licensePageOpened", true).commit()) {
            "Could not persist license page state"
        }
        log(if (reopen) "Re-opening VoxNexus license page (401/403 recovery)." else "License page opened.")
        renderGate("Accept the VoxNexus license in the page that opens, then return here.\nIf automatic return detection misses it, tap ‘I accepted the license’.")
        startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(Ears.LICENSE_URL)))
    }

    private fun openTokenPage() {
        transition(GateEvent.TokenPageOpened)
        log("Token page opened. Copy the hf_ token, then return; paste is available below.")
        renderGate("Create a read token on the page that opens and tap Copy. Return here for automatic capture, or paste it below.")
        startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(Ears.TOKEN_URL)))
    }

    private fun confirmLicense() {
        getSharedPreferences("spike", MODE_PRIVATE).edit().remove("licensePageOpened").commit()
        transition(GateEvent.LicenseConfirmedManually)
        log("License step done — now create a token.")
        renderGate("License accepted. Tap Create token, then copy the hf_ token and return, or paste it below.")
    }

    private fun clipboardCheck(source: String) {
        if (!gateState.started || (gateState.step != GateStep.TOKEN && !gateState.awaitingToken)) return
        val clip = try {
            (getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager)
                .primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(this)?.toString()
        } catch (_: SecurityException) { null }
        if (clip.isNullOrBlank()) {
            if (source == "focus-retry") {
                val msg = "No token found on clipboard yet. Tap Create token and Copy, or paste the hf_ token below."
                showClipboardFeedback(msg)
            }
            return
        }
        when (val result = GateLogic.tokenFromText(clip)) {
            is TokenResult.Valid -> captureToken(result.token, "clipboard")
            is TokenResult.Invalid -> if (source == "focus-retry") {
                showClipboardFeedback(result.reason)
            }
        }
    }

    private fun showClipboardFeedback(msg: String) {
        bigStatus.text = msg
        if (lastClipboardFeedback != msg) log(msg)
        lastClipboardFeedback = msg
    }

    private fun captureToken(raw: String, source: String) {
        when (val result = GateLogic.tokenFromText(raw)) {
            is TokenResult.Invalid -> { bigStatus.text = result.reason; log(result.reason) }
            is TokenResult.Valid -> {
                val token = result.token
                check(getSharedPreferences("spike", MODE_PRIVATE).edit().putString("hfToken", token).commit()) {
                    "Could not save Hugging Face token"
                }
                lastClipboardFeedback = null
                transition(GateEvent.TokenCaptured)
                gateBtn.visibility = android.view.View.GONE
                licenseConfirmBtn.visibility = android.view.View.GONE
                tokenInput.visibility = android.view.View.GONE
                saveTokenBtn.visibility = android.view.View.GONE
                reopenLicenseBtn.visibility = android.view.View.GONE
                log("Token captured from $source (length ${token.length}).")
                bigStatus.text = "Token saved. Running the test…"
                runTest()
            }
        }
    }

    override fun onResume() {
        super.onResume()
        val p = getSharedPreferences("spike", MODE_PRIVATE)
        if (p.getBoolean("licensePageOpened", false)) {
            p.edit().remove("licensePageOpened").commit()
            transition(GateEvent.ReturnedFromLicense)
            log("License step done — now create a token.")
            renderGate("License accepted. Tap Create token, then copy the hf_ token and return, or paste it below.")
        }
        clipboardCheck("resume")
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus && ::gateScroll.isInitialized && ::bigStatus.isInitialized) {
            clipboardCheck("focus")
            gateScroll.postDelayed({ if (!isFinishing) clipboardCheck("focus-retry") }, 600)
        }
    }

    private fun runTest() {
        if (testRunning) { bigStatus.text = "Test already running…"; log("Run test tapped: test already running."); return }
        if (!Ears.installed(this) && savedToken() == null) {
            transition(GateEvent.RunTestPressed)
            val msg = if (gateState.step == GateStep.LICENSE || gateState.step == GateStep.NOT_STARTED)
                "Missing VoxNexus license acceptance. Tap Accept VoxNexus license to continue."
            else "Missing VoxNexus token. Tap Create token or paste the hf_ token below."
            log("Run test blocked: $msg")
            renderGate(msg)
            return
        }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            pendingTestAfterPerm = true
            bigStatus.text = "Allow the microphone — the test asks you to read one sentence near the end."
            permLauncher.launch(arrayOf(Manifest.permission.RECORD_AUDIO))
            return
        }
        startTest()
    }

    private fun startTest() {
        if (testRunning) return
        testRunning = true; diagLines = 0
        runBtn.isEnabled = false; stopBtn.isEnabled = true; sendBtn.isEnabled = true // v7: partial results always sendable
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        testJob = scope.launch {
            try {
                Breadcrumbs.setState(this@MainActivity, "running", "test:start")
                val memAvailable = runCatching { File("/proc/meminfo").readLines().firstOrNull { it.startsWith("MemAvailable:") }?.trim() }.getOrNull() ?: "unavailable"
                log("Run test start: MemAvailable=$memAvailable. Faraday/other resident apps reduce MemAvailable; closing them before Run test gives the brain more RAM (user choice).")
                if (!Ears.installed(this@MainActivity) && savedToken() == null) {
                    Breadcrumbs.setState(this@MainActivity, "done", "test:prerequisites-missing")
                    testRunning = false
                    window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    transition(GateEvent.RunTestPressed)
                    val msg = if (gateState.step == GateStep.LICENSE) "Missing VoxNexus license acceptance. Tap Accept VoxNexus license to continue."
                        else "Missing VoxNexus token. Tap Create token or paste the hf_ token below."
                    log("Test prerequisites missing: $msg")
                    renderGate(msg)
                    return@launch
                }
                // v9 decisive matrix: known-good conventional-arch control
                // (Qwen2.5-3B Q4_K_M) first, then Qwen3.5-4B, both under
                // plain-llama.cpp config (threads 6, batch 512, KV F16 by
                // omission; v6-v8 kv Q4_0 forced Flash Attention on).
                // Control fast + Qwen3.5 slow/crash = arch/backend issue.
                // Both slow/crash = harness/SDK/device issue.
                Breadcrumbs.mark(this@MainActivity, "download:control")
                ensureModel(Models.CONTROL, 0, 30, "the known-good control brain (Qwen2.5-3B)")
                Breadcrumbs.mark(this@MainActivity, "download:qwen")
                ensureModel(Models.QWEN, 30, 55, "the Qwen 4B brain")
                Breadcrumbs.mark(this@MainActivity, "download:embedder")
                ensureModel(Models.EMBED, 55, 58, "the memory helper")
                Breadcrumbs.mark(this@MainActivity, "download:ears")
                downloadEarsSuspend(58, 63)
                setProgress(63, "Testing the control brain first… leave it open")
                Breadcrumbs.mark(this@MainActivity, "brain-diagnostics")
                val diagControl = Diagnostics.runBrainChecks(this@MainActivity, Models.CONTROL, { line ->
                    log(line); setProgress(63 + 12 * diagStep(line) / 10, "Testing control brain… $line")
                }) { partial -> lastDiag = JSONObject().put("controlQwen25_3B", partial); autosavePartial() }
                setProgress(76, "Now Qwen3.5-4B, same config…")
                val diag4b = Diagnostics.runBrainChecks(this@MainActivity, Models.QWEN, { line -> log(line) }) { partial ->
                    lastDiag = JSONObject().put("controlQwen25_3B", diagControl).put("qwen35_4BPartial", partial); autosavePartial()
                }
                lastDiag = JSONObject().put("controlQwen25_3B", diagControl).put("qwen35_4B", diag4b)
                    .put("verdict", "control Qwen2.5-3B: " + diagControl.optString("verdict") + " | Qwen3.5-4B: " + diag4b.optString("verdict"))
                autosavePartial()
                setProgress(90, "Ears next — get ready to read one sentence aloud")
                Breadcrumbs.mark(this@MainActivity, "ears-asr")
                asrResult = try { withTimeoutOrNull(60_000) { doAsrCheck() } ?: throw IllegalStateException("ears stage timed out after 60000 ms (watchdog)") }
                catch (e: CancellationException) { throw e }
                catch (e: Exception) {
                    log("ASR check skipped/failed: ${e.message}")
                    JSONObject().put("status", "failed").put("error", e.message)
                        .put("earsModel", Ears.LABEL).put("voxnexusTested", true)
                }
                autosavePartial()
                setProgress(100, "Done. Tap Send result.")
                Breadcrumbs.setState(this@MainActivity, "done", "test:done")
                val verdict = lastDiag?.optString("verdict") ?: ""
                bigStatus.text = "Done. $verdict\nTap Send result."
                getSharedPreferences("spike", MODE_PRIVATE).edit()
                    .putString("lastResultJson", buildExport().toString()).apply()
                sendBtn.isEnabled = true
            } catch (e: CancellationException) {
                autosavePartial()
                Breadcrumbs.setState(this@MainActivity, "done", "test:stopped-by-user")
                log("Test stopped by Battles (Stop test). Partial results kept; Send result works.")
                bigStatus.text = "Stopped. Partial results kept — tap Send result, or Run test to start again."
            } catch (e: Exception) {
                autosavePartial()
                Breadcrumbs.setState(this@MainActivity, "done", "test:stopped")
                log("Test stopped: ${e.javaClass.simpleName}: ${e.message}")
                if ((e.message ?: "").contains("401") || (e.message ?: "").contains("403")) {
                    getSharedPreferences("spike", MODE_PRIVATE).edit().remove("hfToken").commit()
                    transition(GateEvent.TokenRefused)
                    val msg = "Hugging Face refused that token (401/403). Create another token or re-open the license page."
                    log("Token refused (401/403); license acceptance retained. Returning to token step.")
                    renderGate(msg)
                    return@launch
                }
                bigStatus.text = "Stopped: ${e.message}\nTap Run test again — downloads pick up where they left off."
            } finally {
                testRunning = false; runBtn.isEnabled = true; stopBtn.isEnabled = false; sendBtn.isEnabled = true; testJob = null
                window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                refreshStatus()
            }
        }
    }

    /** Stop test (v8): halt immediately, kill the probe, keep partials. */
    private fun stopTest() {
        if (!testRunning) { log("Stop test tapped: no test running."); return }
        log("Stop test tapped — halting run, killing probe process, keeping partial results.")
        // Kill the foreground probe first so a glacial native stage dies now,
        // not at its watchdog limit.
        runCatching { stopService(Intent(this, ProbeService::class.java)) }
        runCatching { getSystemService(android.app.ActivityManager::class.java)?.killBackgroundProcesses(packageName) }
        testJob?.cancel(CancellationException("stopped by user"))
        autosavePartial()
        Breadcrumbs.setState(this, "done", "test:stopped-by-user")
        testRunning = false; runBtn.isEnabled = true; stopBtn.isEnabled = false; sendBtn.isEnabled = true
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        bigStatus.text = "Stopped. Partial results kept — tap Send result, or Run test to start again."
    }

    private var diagLines = 0
    private fun diagStep(line: String): Int { if (line.startsWith("==")) diagLines++; return diagLines.coerceAtMost(10) }

    private fun runDiag() {
        if (!Models.installed(this, selectedBrain)) { log("Download ${selectedBrain.label} first."); return }
        scope.launch {
            Breadcrumbs.setState(this@MainActivity, "running", "diagnostics:start")
            log("Running diagnostics on ${selectedBrain.label} in probe processes (a backend crash is contained and recorded). A few minutes is normal.")
            runCatching { Diagnostics.runBrainChecks(this@MainActivity, selectedBrain, log = { log(it) }) }
                .onSuccess { lastDiag = it; Breadcrumbs.setState(this@MainActivity, "done", "diagnostics:done"); log("Diagnostics done. Export the JSON and send it back.") }
                .onFailure { Breadcrumbs.setState(this@MainActivity, "done", "diagnostics:failed"); log("Diagnostics FAILED: ${it.javaClass.simpleName}: ${it.message}") }
            refreshStatus()
        }
    }

    private fun buildExport(): JSONObject {
        val root = JSONObject()
        root.put("spike", "llama-bro-spike v9 one-button")
        root.put("exportedAtMs", System.currentTimeMillis())
        root.put("killCriteria", org.json.JSONArray(Diagnostics.KILL_CRITERIA))
        root.put("brainDiagnostics", lastDiag ?: JSONObject().put("status", "not run"))
        root.put("asrCheck", asrResult ?: JSONObject().put("status", "not run"))
        root.put("earsModel", Ears.LABEL)
        root.put("voxnexusTested", asrResult != null)
        root.put("battery", Diagnostics.batteryReport(this))
        root.put("nativeLogTail", org.json.JSONArray(NativeLog.tail(this)))
        root.put("transcriptCount", Store.all(this).size)
        root.put("breadcrumbs", org.json.JSONArray(Breadcrumbs.tail(this)))
        root.put("partial", testRunning || lastDiag == null)
        root.put("testRunning", testRunning)
        Breadcrumbs.readState(this)?.let { root.put("runState", JSONObject().put("state", it.first).put("stage", it.second).put("stageStartMs", it.third)) }
        if (::logView.isInitialized) root.put("logTail", logView.text.toString().takeLast(8000))
        val partials = JSONObject()
        filesDir.listFiles()?.filter { it.name.startsWith("probe-partial-") || it.name.startsWith("probe-evidence-") }
            ?.forEach { f -> runCatching { partials.put(f.name, JSONObject(f.readText())) } }
        root.put("partialProbeFiles", partials)
        val prefs = getSharedPreferences("spike", MODE_PRIVATE)
        prefs.getString("lastCrashStage", null)?.let { root.put("lastCrashStage", it) }
        prefs.getString("lastCrashBreadcrumbs", null)?.let { root.put("lastCrashBreadcrumbs", it) }
        return root
    }

    private fun autosavePartial() {
        runCatching {
            getSharedPreferences("spike", MODE_PRIVATE).edit()
                .putString("lastResultJson", buildExport().toString()).apply()
            val f = File(filesDir, "last-result.json"); val temp = File(filesDir, "last-result.json.tmp")
            temp.writeText(buildExport().toString(2)); if (!temp.renameTo(f)) { f.delete(); temp.renameTo(f) }
        }
    }

    private fun exportJson() {
        // v9 (Battles directive): share a JSON FILE like Faraday
        // diagnostics, never long copy-paste text. Always exports whatever
        // exists right now — mid-run, frozen stage, partials included.
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        val dir = File(cacheDir, "exports").apply { mkdirs() }
        val file = File(dir, "llama-bro-spike-v9-result-$stamp.json")
        file.writeText(buildExport().toString(2))
        val uri = androidx.core.content.FileProvider.getUriForFile(this, "$packageName.fileprovider", file)
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "application/json"
            putExtra(Intent.EXTRA_SUBJECT, "Llama Bro Spike v9 result")
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        log("Result file ready: ${file.name} (${file.length()} bytes)")
        startActivity(Intent.createChooser(send, "Send result file"))
    }

    private fun loadChat() {
        if (!Models.installed(this, selectedBrain)) { log("Download ${selectedBrain.label} first."); return }
        scope.launch {
            runCatching {
                Breadcrumbs.mark(this@MainActivity, "chat:load:$selectedBackend")
                val m = Engine.loadBrain(this@MainActivity, selectedBrain, selectedBackend)
                chat = Engine.conversation(this@MainActivity, m) { log("tool ran: $it") }
                log("Chat brain loaded: ${Engine.modelLabel} on ${Engine.backendLabel} (pinned $selectedBackend, no fallback)")
            }.onFailure { log("Load FAILED on pinned $selectedBackend (no silent fallback): ${it.message}") }
        }
    }

    private fun sendChat(text: String) {
        val c = chat; if (c == null) { log("Load the chat brain first."); return }
        if (text.isBlank()) return
        log("You: $text")
        scope.launch {
            runCatching {
                val r = Engine.streamSend(c, text) {}
                if (r.text.isNotBlank()) log("Brain: ${r.text.trim()}")
                if (r.toolCalls.isNotEmpty()) log("Tool calls: ${r.toolCalls}")
                c.pendingApproval.value?.let { p ->
                    log("APPROVAL NEEDED: ${p.name} ${p.argumentsJson}\nTap Approve or Deny.")
                }
            }.onFailure { log("Chat FAILED: ${it.message}") }
        }
    }

    private fun decideApproval(approve: Boolean) {
        val c = chat ?: return
        val p = c.pendingApproval.value
        if (p == null) { log("No tool call waiting for approval."); return }
        scope.launch {
            runCatching {
                val flow = if (approve) c.approve(p.id) else c.deny(p.id, "User denied in spike UI")
                var text = ""
                flow.collect { ev ->
                    if (ev is com.suhel.llamabro.chat.ChatEvent.ContentDelta) text += ev.delta
                }
                log("${if (approve) "Approved" else "Denied"} ${p.name}. Brain: ${text.trim()}")
                c.pendingApproval.value?.let { log("APPROVAL NEEDED: ${it.name} ${it.argumentsJson}") }
            }.onFailure { log("Approval FAILED: ${it.message}") }
        }
    }

    private fun recordPcm(seconds: Int, onChunk: (FloatArray) -> Unit): Boolean {
        val minBuf = AudioRecord.getMinBufferSize(16000, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val audio = AudioRecord(
            MediaRecorder.AudioSource.VOICE_RECOGNITION, 16000,
            AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(minBuf, 32000),
        )
        if (audio.state != AudioRecord.STATE_INITIALIZED) { audio.release(); return false }
        audio.startRecording()
        val buf = ShortArray(1600) // 100 ms
        val deadline = System.currentTimeMillis() + seconds * 1000L
        while (System.currentTimeMillis() < deadline) {
            val n = audio.read(buf, 0, buf.size)
            if (n > 0) onChunk(FloatArray(n) { buf[it] / 32768f })
        }
        audio.stop(); audio.release()
        return true
    }

    private fun runAsrCheck() {
        if (!Ears.installed(this)) { log("Ears not installed yet — Run test downloads them."); return }
        if (!ensurePerms()) { log("Grant microphone permission, then tap again."); return }
        scope.launch { runCatching { asrResult = doAsrCheck() }.onFailure { log("ASR check FAILED: ${it.message}") }; refreshStatus() }
    }

    private suspend fun doAsrCheck(): JSONObject {
        check(Ears.installed(this)) { "ears not installed" }
        val reference = "The quick brown fox jumps over the lazy dog near the harbor"
        return withContext(Dispatchers.Default) {
            val rec = Ears.recognizer(this@MainActivity)
            try {
                val stream = rec.createStream()
                runOnUiThread { bigStatus.text = "READ THIS ALOUD NOW:\n\"$reference\"" }
                log("Recording 10 s — read: \"$reference\"")
                val t0 = System.currentTimeMillis()
                var firstPartialMs = -1L
                var partial = ""
                val ok = recordPcm(10) { chunk ->
                    stream.acceptWaveform(chunk, 16000)
                    while (rec.isReady(stream)) rec.decode(stream)
                    val txt = rec.getResult(stream).text
                    if (txt.isNotBlank() && firstPartialMs < 0) firstPartialMs = System.currentTimeMillis() - t0
                    if (txt != partial) {
                        partial = txt; log("  partial: $txt")
                        val left = 10 - ((System.currentTimeMillis() - t0) / 1000).toInt()
                        runOnUiThread { bigStatus.text = "Keep reading ($left s):\n\"$reference\"\nHeard: $txt" }
                    }
                }
                check(ok) { "microphone failed to initialize" }
                stream.inputFinished()
                while (rec.isReady(stream)) rec.decode(stream)
                val finalText = rec.getResult(stream).text.trim()
                stream.release()
                val wer = Diagnostics.wer(reference, finalText)
                log("ASR final: \"$finalText\"\nWER ${(wer * 100).toInt()}% · first partial ${firstPartialMs} ms (kill line 1500 ms)")
                if (finalText.isNotBlank()) Store.add(this@MainActivity, finalText, "asr-check")
                JSONObject()
                    .put("reference", reference).put("hypothesis", finalText)
                    .put("wer", wer).put("firstPartialMs", firstPartialMs)
                    .put("passFirstWord1500ms", firstPartialMs in 0..1500)
                    .put("earsModel", Ears.LABEL).put("voxnexusTested", true)
            } finally { rec.release() }
        }
    }

    private fun toggleLiveEars() {
        if (earsLive) { earsLive = false; log("Live ears stopping…"); return }
        if (!Ears.installed(this)) { log("Install ears first."); return }
        if (!ensurePerms()) { log("Grant microphone permission, then tap again."); return }
        earsLive = true
        log("Live ears ON — speak; partials stream, endpoints save to memory. Tap again to stop.")
        scope.launch(Dispatchers.Default) {
            runCatching {
                val rec = Ears.recognizer(this@MainActivity)
                try {
                    var stream = rec.createStream()
                    var last = ""
                    while (earsLive) {
                        recordPcm(1) { chunk ->
                            if (!earsLive) return@recordPcm
                            stream.acceptWaveform(chunk, 16000)
                            while (rec.isReady(stream)) rec.decode(stream)
                            val t = rec.getResult(stream).text
                            if (t != last && t.isNotBlank()) { last = t; log("  ears: $t") }
                            if (rec.isEndpoint(stream)) {
                                val finalText = rec.getResult(stream).text.trim()
                                if (finalText.isNotBlank()) {
                                    Store.add(this@MainActivity, finalText, "live-ears")
                                    log("  saved: $finalText")
                                }
                                rec.reset(stream); last = ""
                            }
                        }
                    }
                    stream.release()
                } finally { rec.release() }
            }.onFailure { log("Live ears FAILED: ${it.message}") }
            earsLive = false
            log("Live ears OFF")
        }
    }

    private fun startAmbient() {
        if (!Ears.installed(this)) { log("Install ears first (Run test does it, or More options > Download ears)."); return }
        if (!ensurePerms()) { log("Grant microphone + notification permission, then tap Start ambient again."); return }
        ContextCompat.startForegroundService(this, Intent(this, AmbientService::class.java))
        log("Ambient starting. Notification shows listening state; Pause/Stop there or here.")
        scope.launch { delay(1500); refreshStatus() }
    }

    private fun serviceAction(action: String) {
        startService(Intent(this, AmbientService::class.java).setAction(action))
        scope.launch { delay(600); refreshStatus() }
    }
}
