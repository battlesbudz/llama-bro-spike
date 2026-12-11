
package com.battlesbudz.llamabrospike

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.text.InputType
import android.view.ViewGroup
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

    private val permLauncher = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { res ->
        log("Permissions: $res")
    }
    private val importLauncher = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isEmpty()) return@registerForActivityResult
        scope.launch(Dispatchers.IO) {
            var copied = 0
            for (uri in uris) {
                val name = displayName(uri) ?: continue
                if (name in Ears.FILES || name == "silero_vad.onnx") {
                    contentResolver.openInputStream(uri)?.use { input ->
                        File(Store.earsDir(this@MainActivity), name).outputStream().use { input.copyTo(it) }
                    }
                    copied++
                }
            }
            withContext(Dispatchers.Main) { log("Imported $copied ear files. Ears installed: ${Ears.installed(this@MainActivity)}"); refreshStatus() }
        }
    }

    private fun displayName(uri: Uri): String? {
        contentResolver.query(uri, null, null, null, null)?.use { c ->
            val i = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (i >= 0 && c.moveToFirst()) return c.getString(i)
        }
        return uri.lastPathSegment?.substringAfterLast('/')
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(28, 28, 28, 28) }
        val scroll = ScrollView(this)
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

        root.addView(TextView(this).apply { text = "Llama Bro Spike"; textSize = 26f; setTextColor(Color.WHITE) })
        root.addView(note("Standalone spike — not Faraday. Pinned backends, no silent fallback. Transcript-only ambient, nothing leaves the phone."))
        statusView = note(""); root.addView(statusView)

        // ---- Models ----
        root.addView(title("1. Models (download once, Wi-Fi)"))
        for (spec in Models.ALL) {
            root.addView(btn("Download ${spec.label} (${spec.approxGb})") { downloadModel(spec) })
        }
        val brainRow = row(
            btn("Brain: Qwen (primary)") { selectedBrain = Models.QWEN; log("Brain = Qwen3.5-4B") },
            btn("Brain: Gemma E2B") { selectedBrain = Models.GEMMA; log("Brain = Gemma 3n E2B") },
        ); root.addView(brainRow)
        val backendRow = row(
            btn("Backend: NPU") { selectedBackend = DeviceKind.Npu; log("Backend pinned NPU") },
            btn("Backend: GPU") { selectedBackend = DeviceKind.Gpu; log("Backend pinned GPU") },
            btn("Backend: CPU") { selectedBackend = DeviceKind.Cpu; log("Backend pinned CPU (labeled, never silent)") },
        ); root.addView(backendRow)

        // ---- Diagnostics ----
        root.addView(title("2. Diagnostics (kill criteria)"))
        root.addView(note(Diagnostics.KILL_CRITERIA.joinToString("\n") { "• $it" }))
        root.addView(btn("Run brain diagnostics (backends, decode, TTFT, tools)") { runDiag() })
        root.addView(btn("Export diagnostics JSON (share)") { exportJson() })

        // ---- Chat + tools ----
        root.addView(title("3. Chat + typed tools (approval demo)"))
        root.addView(btn("Load brain for chat (pinned backend above)") { loadChat() })
        val chatInput = EditText(this).apply {
            hint = "Try: Remind me to water the plants tonight"
            setTextColor(Color.WHITE); setHintTextColor(Color.GRAY)
        }
        root.addView(chatInput)
        root.addView(btn("Send") { sendChat(chatInput.text.toString()) })
        val approvalRow = row(
            btn("Approve tool call") { decideApproval(true) },
            btn("Deny tool call") { decideApproval(false) },
        ); root.addView(approvalRow)

        // ---- Ears ----
        root.addView(title("4. Ears — VoxNexus 24M (gated download)"))
        root.addView(note("Weights are gated: accept the VoxNexus license on Hugging Face (free, evaluation/personal), create a read token, paste it here. Or import the 4 int8 files + silero_vad.onnx. Token stays on this phone."))
        val tokenInput = EditText(this).apply {
            hint = "Hugging Face read token (hf_…)"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            setTextColor(Color.WHITE); setHintTextColor(Color.GRAY)
            setText(getSharedPreferences("spike", MODE_PRIVATE).getString("hfToken", ""))
        }
        root.addView(tokenInput)
        root.addView(btn("Open VoxNexus license page") {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://huggingface.co/voxnexusai/VoxNexus-ASR-en-24M-v1")))
        })
        root.addView(btn("Download ears with token (+ Silero VAD)") {
            val tok = tokenInput.text.toString().trim()
            getSharedPreferences("spike", MODE_PRIVATE).edit().putString("hfToken", tok).apply()
            downloadEars(tok)
        })
        root.addView(btn("Import ear files instead") { importLauncher.launch(arrayOf("*/*")) })
        root.addView(note("ASR check: tap, then read this sentence aloud: \"The quick brown fox jumps over the lazy dog near the harbor.\""))
        root.addView(btn("Run ASR check (10 s recording)") { runAsrCheck() })
        root.addView(btn("Live ears on/off (streaming partials)") { toggleLiveEars() })

        // ---- Ambient + memory ----
        root.addView(title("5. Always-listening + memory"))
        root.addView(note("Mic → Silero VAD → VoxNexus → transcript text only. Audio is discarded. Persistent notification with Pause/Stop."))
        root.addView(row(
            btn("Start ambient") { startAmbient() },
            btn("Pause") { serviceAction(AmbientService.ACTION_PAUSE) },
            btn("Resume") { serviceAction(AmbientService.ACTION_RESUME) },
            btn("Stop") { serviceAction(AmbientService.ACTION_STOP) },
        ))
        root.addView(row(
            btn("Retention 7 days") { Store.setRetentionDays(this, 7); log("Retention 7 days"); refreshStatus() },
            btn("Retention 30 days") { Store.setRetentionDays(this, 30); log("Retention 30 days"); refreshStatus() },
            btn("Retention forever") { Store.setRetentionDays(this, 0); log("Retention forever"); refreshStatus() },
        ))
        root.addView(btn("Delete all transcripts") { Store.deleteAll(this); log("All transcripts deleted"); refreshStatus() })
        root.addView(btn("Show recent transcripts") {
            val segs = Store.all(this).takeLast(15)
            log(if (segs.isEmpty()) "(no transcripts yet)" else segs.joinToString("\n") { "[${it.source}] ${it.text}" })
        })
        root.addView(btn("Embed transcripts (batch, bge-small CPU)") {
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
        root.addView(searchInput)
        root.addView(btn("Search memory") {
            val q = searchInput.text.toString().trim(); if (q.isEmpty()) return@btn
            scope.launch {
                runCatching {
                    val (mode, hits) = Engine.searchMemory(this@MainActivity, q)
                    log("Search [$mode] \"$q\":\n" + if (hits.isEmpty()) "(no hits)" else hits.joinToString("\n") { "• ${it.text}" })
                }.onFailure { log("Search FAILED: ${it.message}") }
            }
        })
        root.addView(btn("Battery report (ambient session)") {
            log("Battery: " + Diagnostics.batteryReport(this).toString(2))
        })

        root.addView(title("Log"))
        logView = TextView(this).apply { textSize = 13f; setTextColor(Color.rgb(200, 230, 200)); setTextIsSelectable(true) }
        root.addView(logView)
        refreshStatus()
        log("Ready. Step 1: download Qwen + embedder. Step 2: run diagnostics. Then ears + ambient.")
    }

    private fun log(s: String) {
        runOnUiThread {
            logView.text = (logView.text.toString() + "\n" + s).takeLast(12000)
        }
    }

    private fun refreshStatus() {
        val p = getSharedPreferences("spike", MODE_PRIVATE)
        statusView.text = buildString {
            append("Qwen: ${if (Models.installed(this@MainActivity, Models.QWEN)) "installed" else "not downloaded"} · ")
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
            log("Downloading ${spec.label} (${spec.approxGb})…")
            runCatching {
                Downloader.download(spec.url, Models.file(this@MainActivity, spec)) { done, total ->
                    if (total > 0) log("  ${spec.id}: ${done * 100 / total}% (${done / 1_000_000} MB)")
                }
            }.onSuccess { log("${spec.label} installed (${Models.file(this@MainActivity, spec).length() / 1_000_000} MB)") }
                .onFailure { log("Download FAILED ${spec.label}: ${it.message}") }
            refreshStatus()
        }
    }

    private fun downloadEars(token: String) {
        scope.launch {
            val base = "https://huggingface.co/voxnexusai/VoxNexus-ASR-en-24M-v1/resolve/main/int8/"
            for (f in Ears.FILES) {
                log("Downloading ears/$f…")
                val r = runCatching {
                    Downloader.download(base + f, File(Store.earsDir(this@MainActivity), f), token) { d, t ->
                        if (t > 0) log("  $f ${d * 100 / t}%")
                    }
                }
                if (r.isFailure) { log("Ears download FAILED $f: ${r.exceptionOrNull()?.message}"); refreshStatus(); return@launch }
            }
            log("Downloading silero_vad.onnx…")
            runCatching {
                Downloader.download(
                    "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/silero_vad.onnx",
                    File(Store.earsDir(this@MainActivity), "silero_vad.onnx"),
                ) { _, _ -> }
            }.onFailure { log("Silero download FAILED: ${it.message}") }
            log("Ears installed: ${Ears.installed(this@MainActivity)}")
            refreshStatus()
        }
    }

    private fun runDiag() {
        if (!Models.installed(this, selectedBrain)) { log("Download ${selectedBrain.label} first."); return }
        scope.launch {
            log("Running diagnostics on ${selectedBrain.label}. This loads the brain 4 times; a few minutes is normal.")
            runCatching { Diagnostics.runBrainChecks(this@MainActivity, selectedBrain) { log(it) } }
                .onSuccess { lastDiag = it; log("Diagnostics done. Export the JSON and send it back.") }
                .onFailure { log("Diagnostics FAILED: ${it.javaClass.simpleName}: ${it.message}") }
            refreshStatus()
        }
    }

    private fun exportJson() {
        val root = JSONObject()
        root.put("spike", "llama-bro-spike v1")
        root.put("exportedAtMs", System.currentTimeMillis())
        root.put("killCriteria", org.json.JSONArray(Diagnostics.KILL_CRITERIA))
        root.put("brainDiagnostics", lastDiag ?: JSONObject().put("status", "not run"))
        root.put("asrCheck", asrResult ?: JSONObject().put("status", "not run"))
        root.put("battery", Diagnostics.batteryReport(this))
        root.put("transcriptCount", Store.all(this).size)
        val text = root.toString(2)
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, "Llama Bro Spike diagnostics")
            putExtra(Intent.EXTRA_TEXT, text)
        }
        startActivity(Intent.createChooser(send, "Send diagnostics JSON"))
    }

    private fun loadChat() {
        if (!Models.installed(this, selectedBrain)) { log("Download ${selectedBrain.label} first."); return }
        scope.launch {
            runCatching {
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
        if (!Ears.installed(this)) { log("Install ears first (token download or import)."); return }
        if (!ensurePerms()) { log("Grant microphone permission, then tap again."); return }
        val reference = "The quick brown fox jumps over the lazy dog near the harbor"
        log("Recording 10 s — read: \"$reference\"")
        scope.launch(Dispatchers.Default) {
            runCatching {
                val rec = Ears.recognizer(this@MainActivity)
                try {
                    val stream = rec.createStream()
                    val t0 = System.currentTimeMillis()
                    var firstPartialMs = -1L
                    var partial = ""
                    val ok = recordPcm(10) { chunk ->
                        stream.acceptWaveform(chunk, 16000)
                        while (rec.isReady(stream)) rec.decode(stream)
                        val t = rec.getResult(stream).text
                        if (t.isNotBlank() && firstPartialMs < 0) firstPartialMs = System.currentTimeMillis() - t0
                        if (t != partial) { partial = t; log("  partial: $t") }
                    }
                    check(ok) { "microphone failed to initialize" }
                    stream.inputFinished()
                    while (rec.isReady(stream)) rec.decode(stream)
                    val finalText = rec.getResult(stream).text.trim()
                    stream.release()
                    val wer = Diagnostics.wer(reference, finalText)
                    asrResult = JSONObject()
                        .put("reference", reference).put("hypothesis", finalText)
                        .put("wer", wer).put("firstPartialMs", firstPartialMs)
                        .put("passFirstWord1500ms", firstPartialMs in 0..1500)
                    log("ASR final: \"$finalText\"\nWER ${(wer * 100).toInt()}% · first partial ${firstPartialMs} ms (kill line 1500 ms)")
                    if (finalText.isNotBlank()) Store.add(this@MainActivity, finalText, "asr-check")
                } finally { rec.release() }
            }.onFailure { log("ASR check FAILED: ${it.message}") }
            withContext(Dispatchers.Main) { refreshStatus() }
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
        if (!Ears.installed(this)) { log("Install ears first — ambient needs VoxNexus + Silero."); return }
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
