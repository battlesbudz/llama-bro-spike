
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
    @Volatile private var earsLive = false
    private lateinit var bigStatus: TextView
    private lateinit var progressBar: ProgressBar
    private lateinit var runBtn: Button
    private lateinit var stopBtn: Button
    private lateinit var sendBtn: Button
    private var lastStateSignature = ""
    private var lastLogLength = -1L
    @Volatile private var stopRequested = false
    private lateinit var gateScroll: ScrollView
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
        if (pendingTestAfterPerm) { pendingTestAfterPerm = false; startTestService() }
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

        root.addView(TextView(this).apply { text = "Llama Bro Spike v11"; textSize = 26f; setTextColor(Color.WHITE) })
        root.addView(note("One button. It downloads everything itself, runs the test, and asks you to read one sentence. Nothing to set up."))
        bigStatus = TextView(this).apply { text = "v11 · Known-good control model first, then Qwen3.5, plain llama.cpp config. The test runs in the background — you can leave the app; the notification shows progress. Come back when it asks you to read one sentence. Send result saves a JSON file to Downloads, even mid-run — attach it in chat like Faraday diagnostics."; textSize = 18f; setTextColor(Color.WHITE); setPadding(0, 20, 0, 12) }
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
        secondary.addView(btn("Export diagnostics JSON (save to Downloads)") { exportJson() })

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
        logView.text = TestLog.tail(this)
        lastLogLength = TestLog.length(this)
        val testState = TestState.read(this)
        val testLive = testState.running && (TestService.isRunningInProcess ||
            !TestStateLogic.isStale(testState, System.currentTimeMillis()))
        val previousState = Breadcrumbs.readState(this)
        val previousRunCrashed = BreadcrumbLogic.previousRunDied(previousState?.first) && !testLive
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
        if (saved != null) sendBtn.isEnabled = true
        if (testLive) {
            log("Test is running in the background at ${testState.pct}% — ${testState.detail}")
        } else if (testState.running) {
            // Persisted running but heartbeat dead: process was killed.
            log("Previous test was interrupted at stage ${testState.stage} (${testState.pct}%). Downloads resume from partial files.")
            if (!restoringGate) bigStatus.text = "Last test was interrupted at ${testState.pct}% (${testState.stage}). Tap Run test — downloads resume where they left off. Partial results: Send result."
        } else if (!restoringGate && !previousRunCrashed && saved != null) {
            bigStatus.text = if (testState.outcome == "done" && testState.detail.isNotBlank()) testState.detail
                else "Last test result is saved. Tap Send result, or Run test to redo it."
        }
        refreshTestUi(force = testLive)
        // Live progress while this screen is open; the run itself is in
        // TestService and does not depend on this activity existing.
        scope.launch {
            while (true) { delay(700); refreshTestUi() }
        }
        log("Ready. Tap Run test.")
    }

    private fun log(s: String) {
        TestLog.append(this, s)
        runOnUiThread {
            if (::logView.isInitialized) {
                logView.text = (logView.text.toString() + "\n" + s).takeLast(12000)
                lastLogLength = TestLog.length(this)
            }
        }
    }

    /** Render persisted test state (live progress / result / interrupted). */
    private fun refreshTestUi(force: Boolean = false) {
        if (!::bigStatus.isInitialized) return
        val state = TestState.read(this)
        val now = System.currentTimeMillis()
        val live = state.running && (TestService.isRunningInProcess || !TestStateLogic.isStale(state, now))
        val interrupted = state.running && !live
        val signature = "${state.running}|${state.awaitingEars}|${state.stage}|${state.pct}|${state.detail}|${state.outcome}|$live"
        runBtn.isEnabled = !live
        stopBtn.isEnabled = live
        sendBtn.isEnabled = true
        if (::logView.isInitialized && TestLog.length(this) != lastLogLength) {
            lastLogLength = TestLog.length(this)
            logView.text = TestLog.tail(this)
        }
        if (!force && signature == lastStateSignature) return
        if (!force && lastStateSignature.isEmpty() && !state.running) { lastStateSignature = signature; return }
        lastStateSignature = signature
        if (stopRequested && live) return // Stop tapped; service is winding down
        when {
            live -> {
                progressBar.progress = state.pct
                bigStatus.text = "${state.detail}  (${state.pct}%)" +
                    if (state.awaitingEars) "" else "\nYou can leave the app — it keeps running; progress is in the notification."
                if (state.awaitingEars && TestService.activityForeground) TestService.earsReady(this)
            }
            interrupted -> {
                progressBar.progress = state.pct
                bigStatus.text = "Test interrupted at ${state.pct}% (${state.stage}) — the app process was killed. Tap Run test: downloads resume where they left off. Partial results: Send result."
            }
            state.outcome.isNotBlank() && state.detail.isNotBlank() -> {
                progressBar.progress = state.pct
                bigStatus.text = state.detail
                stopRequested = false
                refreshStatus()
            }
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
        // v10: even manual downloads run in the foreground service, so
        // leaving the app does not kill them; progress is in the notification.
        if (TestState.read(this).running && TestService.isRunningInProcess) {
            log("A test/download is already running — watch the notification, or Stop it first."); return
        }
        log("Downloading ${spec.label} in the background service — you can leave the app.")
        TestService.downloadModel(this, spec)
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
        TestService.activityForeground = true
        // Returning for the ears sentence releases the waiting service.
        if (TestState.read(this).awaitingEars) TestService.earsReady(this)
        if (::bigStatus.isInitialized) refreshTestUi(force = TestState.read(this).running)
        val p = getSharedPreferences("spike", MODE_PRIVATE)
        if (p.getBoolean("licensePageOpened", false)) {
            p.edit().remove("licensePageOpened").commit()
            transition(GateEvent.ReturnedFromLicense)
            log("License step done — now create a token.")
            renderGate("License accepted. Tap Create token, then copy the hf_ token and return, or paste it below.")
        }
        clipboardCheck("resume")
    }

    override fun onDestroy() {
        // The test run lives in TestService; only this screen's poll/UI work dies.
        scope.cancel()
        super.onDestroy()
    }

    override fun onPause() {
        TestService.activityForeground = false
        super.onPause()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus && ::gateScroll.isInitialized && ::bigStatus.isInitialized) {
            clipboardCheck("focus")
            gateScroll.postDelayed({ if (!isFinishing) clipboardCheck("focus-retry") }, 600)
        }
    }

    private fun runTest() {
        val state = TestState.read(this)
        val live = state.running && (TestService.isRunningInProcess ||
            !TestStateLogic.isStale(state, System.currentTimeMillis()))
        if (live) {
            bigStatus.text = "Test already running (${state.pct}%) — ${state.detail}\nYou can leave the app; progress is in the notification."
            log("Run test tapped: test already running in foreground service at ${state.pct}%.")
            return
        }
        if (!Ears.installed(this) && savedToken() == null) {
            transition(GateEvent.RunTestPressed)
            val msg = if (gateState.step == GateStep.LICENSE || gateState.step == GateStep.NOT_STARTED)
                "Missing VoxNexus license acceptance. Tap Accept VoxNexus license to continue."
            else "Missing VoxNexus token. Tap Create token or paste the hf_ token below."
            log("Run test blocked: $msg")
            renderGate(msg)
            return
        }
        val need = listOf(Manifest.permission.RECORD_AUDIO, Manifest.permission.POST_NOTIFICATIONS)
            .filter { ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED }
        if (need.isNotEmpty()) {
            pendingTestAfterPerm = true
            bigStatus.text = "Allow the microphone (one sentence near the end) and notifications (live progress while you are out of the app)."
            permLauncher.launch(need.toTypedArray())
            return
        }
        startTestService()
    }

    private fun startTestService() {
        stopRequested = false
        lastStateSignature = ""
        log("Starting test in foreground service. You can leave the app — downloads and testing continue, progress is in the notification. Come back when it asks you to read one sentence.")
        bigStatus.text = "Test starting… You can leave the app; progress is in the notification."
        runBtn.isEnabled = false; stopBtn.isEnabled = true; sendBtn.isEnabled = true
        TestService.start(this)
    }

    /** Stop test: service halts, probe is killed, partials + partial downloads kept. */
    private fun stopTest() {
        val state = TestState.read(this)
        if (!state.running) { log("Stop test tapped: no test running."); return }
        log("Stop test tapped — halting service run, killing probe process, keeping partial results and partial downloads.")
        stopRequested = true
        TestService.stop(this)
        runBtn.isEnabled = true; stopBtn.isEnabled = false; sendBtn.isEnabled = true
        bigStatus.text = "Stopping… Partial results kept — tap Send result, or Run test to start again (downloads resume)."
    }

    private fun runDiag() {
        if (!Models.installed(this, selectedBrain)) { log("Download ${selectedBrain.label} first."); return }
        scope.launch {
            Breadcrumbs.setState(this@MainActivity, "running", "diagnostics:start")
            log("Running diagnostics on ${selectedBrain.label} in probe processes (a backend crash is contained and recorded). A few minutes is normal.")
            runCatching { Diagnostics.runBrainChecks(this@MainActivity, selectedBrain, log = { log(it) }) }
                .onSuccess { ResultExport.saveDiag(this@MainActivity, it); ResultExport.autosave(this@MainActivity); Breadcrumbs.setState(this@MainActivity, "done", "diagnostics:done"); log("Diagnostics done. Export the JSON and send it back.") }
                .onFailure { Breadcrumbs.setState(this@MainActivity, "done", "diagnostics:failed"); log("Diagnostics FAILED: ${it.javaClass.simpleName}: ${it.message}") }
            refreshStatus()
        }
    }

    private fun buildExport(): JSONObject = ResultExport.build(this)

    private fun exportJson() {
        // v11 (Battles directive): save the JSON file to Downloads via
        // MediaStore, exactly like Faraday diagnostics — NO share sheet
        // (chat is not a share target). Reads the persisted saved result
        // (lastDiagJson/lastAsrJson/last-result.json from the previous run),
        // so a finished run exports without re-running the test.
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        val name = "llama-bro-spike-v11-result-$stamp.json"
        val json = buildExport().toString(2)
        runCatching {
            val values = android.content.ContentValues().apply {
                put(android.provider.MediaStore.Downloads.DISPLAY_NAME, name)
                put(android.provider.MediaStore.Downloads.MIME_TYPE, "application/json")
                put(android.provider.MediaStore.Downloads.RELATIVE_PATH, android.os.Environment.DIRECTORY_DOWNLOADS)
                put(android.provider.MediaStore.Downloads.IS_PENDING, 1)
            }
            val resolver = contentResolver
            val uri = resolver.insert(android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: error("MediaStore insert returned null")
            resolver.openOutputStream(uri)?.use { it.write(json.toByteArray(Charsets.UTF_8)) }
                ?: error("openOutputStream returned null")
            values.clear(); values.put(android.provider.MediaStore.Downloads.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
            name
        }.onSuccess {
            bigStatus.text = "Saved to Downloads: $it\nAttach that file in chat (same as Faraday diagnostics)."
            log("Result saved to Downloads: $it (${json.length} bytes). Attach it in chat.")
            Toast.makeText(this, "Saved to Downloads: $it", Toast.LENGTH_LONG).show()
        }.onFailure {
            bigStatus.text = "Save to Downloads FAILED: ${it.message}"
            log("Save to Downloads FAILED: ${it.javaClass.simpleName}: ${it.message}")
            Toast.makeText(this, "Save FAILED: ${it.message}", Toast.LENGTH_LONG).show()
        }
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
        scope.launch {
            runCatching {
                val r = TestRunner.asrCheck(this@MainActivity, ::log) { detail, _ ->
                    runOnUiThread { bigStatus.text = detail }
                }
                ResultExport.saveAsr(this@MainActivity, r); ResultExport.autosave(this@MainActivity)
            }.onFailure { log("ASR check FAILED: ${it.message}") }
            refreshStatus()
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
