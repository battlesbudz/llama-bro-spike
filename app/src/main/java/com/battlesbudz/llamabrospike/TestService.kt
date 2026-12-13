package com.battlesbudz.llamabrospike

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/**
 * v10 (Battles directive 2026-12-13): the test must keep running correctly
 * if he leaves the app; downloads used to fail when leaving because the run
 * lived in the activity.
 *
 * The whole run — downloads, brain matrix, ears — now lives in this
 * foreground service (dataSync + microphone types) with:
 * - an ongoing notification showing live stage + download % (tap = open app,
 *   Stop action = stop test);
 * - a partial wake lock (+ Wi-Fi lock) held for the run, so screen-off /
 *   app-switching does not stall downloads or probes;
 * - persisted TestState + test log + autosaved partial results, so returning
 *   to the app shows live progress or the finished result;
 * - START_STICKY: if the process is killed anyway, the system restarts the
 *   service and the run resumes (downloads Range-resume from .part files;
 *   brain checks restart, partials already saved). If restart is refused,
 *   the persisted state reads "interrupted" and Run test resumes downloads.
 *
 * Ears needs Battles present to read the sentence: when the brain matrix
 * finishes while he is away, the service waits (notification: "open the app
 * to read one sentence") instead of recording silence. Cap 30 min, then the
 * ears stage is recorded as skipped and the test finishes.
 */
class TestService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var job: Job? = null
    private var heartbeatJob: Job? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var lastNotifMs = 0L
    private var lastNotifText = ""

    companion object {
        const val ACTION_START = "com.battlesbudz.llamabrospike.TEST_START"
        const val ACTION_STOP = "com.battlesbudz.llamabrospike.TEST_STOP"
        const val ACTION_EARS_READY = "com.battlesbudz.llamabrospike.TEST_EARS_READY"
        const val ACTION_DOWNLOAD_MODEL = "com.battlesbudz.llamabrospike.DOWNLOAD_MODEL"
        const val EXTRA_SPEC_ID = "specId"
        private const val NOTIF_ID = 44
        private const val ALERT_ID = 45
        private const val CHANNEL = "test-progress"
        private const val ALERT_CHANNEL = "test-alerts"

        /** True while this process hosts a live run; activity uses it with the heartbeat. */
        @Volatile var isRunningInProcess: Boolean = false
            private set
        /** Set by MainActivity onResume/onPause so ears never records an empty room. */
        @Volatile var activityForeground: Boolean = false
        private val earsReady = AtomicBoolean(false)

        fun start(ctx: Context) {
            ContextCompat.startForegroundService(ctx, Intent(ctx, TestService::class.java).setAction(ACTION_START))
        }
        fun stop(ctx: Context) {
            runCatching { ctx.startService(Intent(ctx, TestService::class.java).setAction(ACTION_STOP)) }
        }
        fun earsReady(ctx: Context) {
            earsReady.set(true)
            runCatching { ctx.startService(Intent(ctx, TestService::class.java).setAction(ACTION_EARS_READY)) }
        }
        fun downloadModel(ctx: Context, spec: Models.Spec) {
            ContextCompat.startForegroundService(ctx, Intent(ctx, TestService::class.java)
                .setAction(ACTION_DOWNLOAD_MODEL).putExtra(EXTRA_SPEC_ID, spec.id))
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> { stopRun("stopped by Battles (Stop test)"); return START_NOT_STICKY }
            ACTION_EARS_READY -> { earsReady.set(true); return START_STICKY }
            ACTION_DOWNLOAD_MODEL -> {
                val spec = Models.ALL.firstOrNull { it.id == intent.getStringExtra(EXTRA_SPEC_ID) }
                if (spec != null && job?.isActive != true) startDownloadOnly(spec)
                return START_STICKY
            }
            ACTION_START -> if (job?.isActive != true) startRun(resumed = false)
            else -> {
                // START_STICKY restart after process death (null intent):
                // resume the persisted run instead of losing it.
                val state = TestState.read(this)
                if (state.running && job?.isActive != true) {
                    log("Service restarted by the system after process death; resuming test at stage ${state.stage}. Downloads resume from partial files.")
                    startRun(resumed = true)
                } else {
                    stopSelf()
                }
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        scope.cancel()
        releaseLocks()
        isRunningInProcess = false
        super.onDestroy()
    }

    // ---- run lifecycle ----

    private fun startRun(resumed: Boolean) {
        if (!enterForeground("Starting test…", 0)) {
            // Foreground start refused (background restart restrictions):
            // leave an honest interrupted state; Run test resumes downloads.
            val cur = TestState.read(this)
            TestState.write(this, cur.copy(running = false, awaitingEars = false,
                outcome = "interrupted", finishedMs = System.currentTimeMillis(),
                detail = "Test was interrupted (app process killed). Tap Run test — downloads resume where they left off."))
            Breadcrumbs.setState(this, "done", "test:interrupted")
            ResultExport.autosave(this)
            stopSelf()
            return
        }
        acquireLocks()
        isRunningInProcess = true
        earsReady.set(false)
        val now = System.currentTimeMillis()
        if (!resumed) {
            TestLog.clear(this)
            ResultExport.clearRunResults(this)
            TestState.write(this, TestRunState(running = true, stage = "test:start",
                detail = "Starting test…", pct = 0, startedMs = now, updatedMs = now))
        } else {
            TestState.heartbeat(this)
        }
        startHeartbeat()
        job = scope.launch { runTest(resumed) }
    }

    private fun startDownloadOnly(spec: Models.Spec) {
        if (!enterForeground("Downloading ${spec.label}…", 0)) { stopSelf(); return }
        acquireLocks()
        isRunningInProcess = true
        val now = System.currentTimeMillis()
        TestState.write(this, TestRunState(running = true, stage = "download:${spec.id}",
            detail = "Downloading ${spec.label}…", pct = 0, startedMs = now, updatedMs = now))
        startHeartbeat()
        job = scope.launch {
            try {
                Breadcrumbs.mark(this@TestService, "download:${spec.id}")
                TestRunner.ensureModel(this@TestService, spec, 0, 100, spec.label, ::log) { pct, detail ->
                    progress("download:${spec.id}", detail, pct)
                }
                log("${spec.label} installed and SHA-256 verified (${Models.file(this@TestService, spec).length()} bytes)")
                finishRun("done", "${spec.label} installed and verified.", 100)
            } catch (e: CancellationException) {
                finishRun("stopped", "Download stopped. Partial file kept — it resumes next time.", TestState.read(this@TestService).pct)
            } catch (e: Exception) {
                log("Download/integrity FAILED ${spec.label}: ${e.message}")
                finishRun("failed", "Download failed: ${e.message} Partial file kept for resume.", TestState.read(this@TestService).pct)
            }
        }
    }

    private suspend fun runTest(resumed: Boolean) {
        val ctx = this
        try {
            Breadcrumbs.setState(ctx, "running", if (resumed) "test:resumed" else "test:start")
            val memAvailable = runCatching {
                File("/proc/meminfo").readLines().firstOrNull { it.startsWith("MemAvailable:") }?.trim()
            }.getOrNull() ?: "unavailable"
            log("Run test ${if (resumed) "resumed" else "start"} in foreground service: MemAvailable=$memAvailable. " +
                "You can leave the app — downloads and testing continue; the notification shows progress. " +
                "Faraday/other resident apps reduce MemAvailable; closing them before Run test gives the brain more RAM (user choice).")
            if (!Ears.installed(ctx) && savedToken() == null) {
                finishRun("failed", "Missing VoxNexus license/token. Open the app and tap Run test to finish setup.", 0)
                Breadcrumbs.setState(ctx, "done", "test:prerequisites-missing")
                return
            }
            // v9 decisive matrix, unchanged in v10: known-good conventional-arch
            // control (Qwen2.5-3B Q4_K_M) first, then Qwen3.5-4B, both plain
            // llama.cpp config (threads 6, batch 512, KV F16 by omission).
            Breadcrumbs.mark(ctx, "download:control")
            TestRunner.ensureModel(ctx, Models.CONTROL, 0, 30, "the known-good control brain (Qwen2.5-3B)", ::log) { pct, detail ->
                progress("download:control", detail, pct)
            }
            Breadcrumbs.mark(ctx, "download:qwen")
            TestRunner.ensureModel(ctx, Models.QWEN, 30, 55, "the Qwen 4B brain", ::log) { pct, detail ->
                progress("download:qwen", detail, pct)
            }
            Breadcrumbs.mark(ctx, "download:embedder")
            TestRunner.ensureModel(ctx, Models.EMBED, 55, 58, "the memory helper", ::log) { pct, detail ->
                progress("download:embedder", detail, pct)
            }
            Breadcrumbs.mark(ctx, "download:ears")
            TestRunner.downloadEars(ctx, 58, 63, ::log) { pct, detail -> progress("download:ears", detail, pct) }
            progress("brain-diagnostics", "Testing the control brain first… you can leave the app; progress is in the notification.", 63)
            Breadcrumbs.mark(ctx, "brain-diagnostics")
            var diagLines = 0
            val diagControl = Diagnostics.runBrainChecks(ctx, Models.CONTROL, { line ->
                log(line)
                if (line.startsWith("==")) diagLines++
                progress("brain:control", "Testing control brain… $line", 63 + 12 * diagLines.coerceAtMost(10) / 10)
            }) { partial ->
                ResultExport.saveDiag(ctx, JSONObject().put("controlQwen25_3B", partial))
                ResultExport.autosave(ctx)
            }
            progress("brain:qwen", "Now Qwen3.5-4B, same config…", 76)
            val diag4b = Diagnostics.runBrainChecks(ctx, Models.QWEN, { line ->
                log(line); progress("brain:qwen", "Testing Qwen3.5-4B… $line", 82)
            }) { partial ->
                ResultExport.saveDiag(ctx, JSONObject().put("controlQwen25_3B", diagControl).put("qwen35_4BPartial", partial))
                ResultExport.autosave(ctx)
            }
            val diag = JSONObject().put("controlQwen25_3B", diagControl).put("qwen35_4B", diag4b)
                .put("verdict", "control Qwen2.5-3B: " + diagControl.optString("verdict") + " | Qwen3.5-4B: " + diag4b.optString("verdict"))
            ResultExport.saveDiag(ctx, diag)
            ResultExport.autosave(ctx)
            // Ears: only record when Battles is actually in the app to read.
            progress("ears-asr", "Ears next — get ready to read one sentence aloud", 90)
            Breadcrumbs.mark(ctx, "ears-asr")
            val asr = awaitAndRunEars()
            ResultExport.saveAsr(ctx, asr)
            ResultExport.autosave(ctx)
            Breadcrumbs.setState(ctx, "done", "test:done")
            finishRun("done", "Done. ${diag.optString("verdict")}\nTap Send result.", 100, alert = true)
        } catch (e: CancellationException) {
            ResultExport.autosave(ctx)
            Breadcrumbs.setState(ctx, "done", "test:stopped-by-user")
            log("Test stopped by Battles (Stop test). Partial results kept; downloads resume next run; Send result works.")
            finishRun("stopped", "Stopped. Partial results kept — tap Send result, or Run test to start again (downloads resume).",
                TestState.read(ctx).pct)
        } catch (e: Exception) {
            ResultExport.autosave(ctx)
            Breadcrumbs.setState(ctx, "done", "test:stopped")
            log("Test stopped: ${e.javaClass.simpleName}: ${e.message}")
            if ((e.message ?: "").contains("401") || (e.message ?: "").contains("403")) {
                getSharedPreferences("spike", MODE_PRIVATE).edit().remove("hfToken")
                    .putInt("gateStep", GateLogic.stepCode(GateState(step = GateStep.TOKEN)))
                    .putBoolean("awaitingToken", false).commit()
                log("Token refused (401/403); license acceptance retained. Returning to token step.")
                finishRun("failed", "Hugging Face refused that token (401/403). Open the app to create another token.", TestState.read(ctx).pct, alert = true)
                return
            }
            finishRun("failed", "Stopped: ${e.message}\nTap Run test again — downloads pick up where they left off.",
                TestState.read(ctx).pct, alert = true)
        }
    }

    /** Wait (max 30 min) until the app is in front, then record the sentence. */
    private suspend fun awaitAndRunEars(): JSONObject {
        val deadline = System.currentTimeMillis() + 30 * 60_000L
        var announced = false
        while (!activityForeground && !earsReady.get()) {
            if (System.currentTimeMillis() > deadline) {
                log("Ears skipped: app not reopened within 30 minutes after the brain matrix. Brain results are complete; Send result works.")
                return JSONObject().put("status", "skipped-user-away")
                    .put("earsModel", Ears.LABEL).put("voxnexusTested", false)
            }
            if (!announced) {
                announced = true
                progress("ears-asr", "Brain done. Open the app to read one sentence for the ears check.", 90, awaitingEars = true)
                alert("Brain test done — ears next", "Open Llama Bro Spike to read one sentence aloud.")
                log("Waiting for Battles to open the app for the ears sentence (brain results already saved).")
            }
            delay(500)
        }
        progress("ears-asr", "READ THIS ALOUD NOW:\n\"The quick brown fox jumps over the lazy dog near the harbor\"", 92)
        return try {
            withTimeoutOrNull(60_000) {
                TestRunner.asrCheck(this@TestService, ::log) { detail, pct -> progress("ears-asr", detail, pct) }
            }
                ?: throw IllegalStateException("ears stage timed out after 60000 ms (watchdog)")
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) {
            log("ASR check skipped/failed: ${e.message}")
            JSONObject().put("status", "failed").put("error", e.message)
                .put("earsModel", Ears.LABEL).put("voxnexusTested", true)
        }
    }

    private fun stopRun(why: String) {
        log("Stop test — halting run ($why), killing probe process, keeping partial results and partial downloads.")
        runCatching { stopService(Intent(this, ProbeService::class.java)) }
        runCatching { getSystemService(android.app.ActivityManager::class.java)?.killBackgroundProcesses(packageName) }
        val j = job
        if (j?.isActive == true) {
            j.cancel(CancellationException("stopped by user")) // runTest finishRun("stopped") handles state
        } else {
            finishRun("stopped", "Stopped. Partial results kept — tap Send result, or Run test to start again (downloads resume).",
                TestState.read(this).pct)
        }
    }

    private fun finishRun(outcome: String, detail: String, pct: Int, alert: Boolean = false) {
        val cur = TestState.read(this)
        TestState.write(this, cur.copy(running = false, awaitingEars = false, stage = "test:$outcome",
            detail = detail, pct = pct, updatedMs = System.currentTimeMillis(),
            finishedMs = System.currentTimeMillis(), outcome = outcome))
        ResultExport.autosave(this)
        heartbeatJob?.cancel()
        releaseLocks()
        isRunningInProcess = false
        if (alert) alert("Llama Bro test $outcome", detail.lineSequence().firstOrNull() ?: detail)
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    // ---- foreground / notification / locks ----

    private fun enterForeground(detail: String, pct: Int): Boolean {
        return try {
            val nm = getSystemService(NotificationManager::class.java)
            nm?.createNotificationChannel(NotificationChannel(CHANNEL, "Test progress", NotificationManager.IMPORTANCE_LOW))
            nm?.createNotificationChannel(NotificationChannel(ALERT_CHANNEL, "Test alerts", NotificationManager.IMPORTANCE_DEFAULT))
            val notif = buildNotification(detail, pct)
            if (Build.VERSION.SDK_INT >= 34) {
                try {
                    startForeground(NOTIF_ID, notif,
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
                } catch (e: Exception) {
                    // Microphone type refused (permission not granted): the
                    // downloads/brain matrix must still run; ears will fail
                    // honestly and be recorded if the mic is unavailable.
                    log("Foreground microphone type refused (${e.message}); continuing as dataSync only.")
                    startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
                }
            } else {
                startForeground(NOTIF_ID, notif)
            }
            true
        } catch (e: Exception) {
            log("Could not enter foreground service: ${e.javaClass.simpleName}: ${e.message}")
            false
        }
    }

    private fun buildNotification(detail: String, pct: Int): Notification {
        val open = PendingIntent.getActivity(this, 0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(this, 1,
            Intent(this, TestService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, CHANNEL)
            .setContentTitle("Llama Bro test running — $pct%")
            .setContentText(detail.lineSequence().firstOrNull() ?: detail)
            .setStyle(Notification.BigTextStyle().bigText(detail))
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setOngoing(true).setOnlyAlertOnce(true)
            .setProgress(100, pct.coerceIn(0, 100), false)
            .setContentIntent(open)
            .addAction(Notification.Action.Builder(null, "Stop test", stop).build())
            .build()
    }

    private fun alert(title: String, text: String) {
        runCatching {
            val nm = getSystemService(NotificationManager::class.java)
            nm?.createNotificationChannel(NotificationChannel(ALERT_CHANNEL, "Test alerts", NotificationManager.IMPORTANCE_DEFAULT))
            val open = PendingIntent.getActivity(this, 2,
                Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            nm?.notify(ALERT_ID, Notification.Builder(this, ALERT_CHANNEL)
                .setContentTitle(title).setContentText(text)
                .setStyle(Notification.BigTextStyle().bigText(text))
                .setSmallIcon(android.R.drawable.stat_sys_download)
                .setAutoCancel(true).setContentIntent(open).build())
        }
    }

    /** Persist progress and refresh the ongoing notification (throttled). */
    fun progress(stage: String, detail: String, pct: Int, awaitingEars: Boolean = false) {
        TestState.progress(this, stage, detail, pct, awaitingEars)
        val now = System.currentTimeMillis()
        val text = "$pct|$detail"
        if (text != lastNotifText && now - lastNotifMs >= 1_000) {
            lastNotifMs = now; lastNotifText = text
            runCatching {
                getSystemService(NotificationManager::class.java)?.notify(NOTIF_ID, buildNotification(detail, pct))
            }
        }
    }

    private fun startHeartbeat() {
        heartbeatJob?.cancel()
        heartbeatJob = scope.launch {
            while (isActive) { delay(5_000); TestState.heartbeat(this@TestService) }
        }
    }

    private fun acquireLocks() {
        runCatching {
            val pm = getSystemService(PowerManager::class.java)
            wakeLock = pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "llamabrospike:test")?.apply {
                setReferenceCounted(false)
                acquire(4 * 60 * 60 * 1000L) // 4 h cap; released on finish/stop
            }
            log("Wake lock held for the test run (screen can turn off; downloads/probes keep going).")
        }.onFailure { log("Wake lock unavailable: ${it.message}") }
        runCatching {
            val wm = applicationContext.getSystemService(WifiManager::class.java)
            @Suppress("DEPRECATION")
            wifiLock = wm?.createWifiLock(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "llamabrospike:test")?.apply {
                setReferenceCounted(false); acquire()
            }
        } // best-effort only; mobile-data downloads do not need it
    }

    private fun releaseLocks() {
        runCatching { if (wakeLock?.isHeld == true) wakeLock?.release() }
        runCatching { if (wifiLock?.isHeld == true) wifiLock?.release() }
        wakeLock = null; wifiLock = null
    }

    private fun log(s: String) = TestLog.append(this, s)

    private fun savedToken(): String? =
        getSharedPreferences("spike", MODE_PRIVATE).getString("hfToken", null)?.takeIf { it.isNotBlank() }
}

/** Download/install steps shared by the test run and More-options downloads. */
object TestRunner {
    suspend fun ensureModel(ctx: Context, spec: Models.Spec, from: Int, to: Int, plain: String,
                            log: (String) -> Unit, progress: (Int, String) -> Unit) {
        val f = Models.file(ctx, spec)
        val part = File(f.parentFile, f.name + ".part")
        if (Models.cacheVerified(ctx, spec, f)) { progress(to, "$plain already on the phone (verified)"); return }
        if (f.exists()) {
            val result = withContext(Dispatchers.IO) {
                ModelIntegrity.verify(f, spec.expectedBytes, spec.sha256) { done, total ->
                    log("Verifying ${spec.id}: ${done / 1_000_000}/${total / 1_000_000} MB")
                }
            }
            if (result.verified) {
                Models.rememberVerified(ctx, spec, f)
                progress(to, "$plain already on the phone (verified)")
                return
            }
            log("${spec.label} integrity mismatch: expected ${spec.expectedBytes} bytes / ${spec.sha256}; actual ${result.bytes} bytes / ${result.sha256}. Deleting and redownloading.")
            f.delete(); part.delete(); Models.clearVerified(ctx, spec)
        }
        var finalResult: ModelIntegrity.Result? = null
        var lastFailure: Throwable? = null
        // v10: three attempts, and the .part file is kept between them so a
        // network drop resumes instead of restarting a multi-GB download.
        for (attempt in 0..2) {
            try {
                val resumeMb = if (part.exists()) part.length() / 1_000_000 else 0
                progress(from, if (resumeMb > 0) "Resuming $plain download at $resumeMb MB (${spec.approxGb} total)…"
                               else "Downloading $plain (${spec.approxGb})…")
                val checked = Downloader.download(spec.url, f, expectedBytes = spec.expectedBytes,
                    expectedSha256 = spec.sha256,
                    onIntegrityProgress = { done, total ->
                        progress(to, "Verifying $plain… ${TestStateLogic.downloadPct(done, total)}% (${done / 1_000_000} of ${total / 1_000_000} MB)")
                    }) { done, total ->
                    if (total > 0) progress(TestStateLogic.overallPct(from, to, done, total),
                        "Downloading $plain… ${TestStateLogic.downloadPct(done, total)}% (${done / 1_000_000} of ${total / 1_000_000} MB)")
                }
                if (checked?.verified == true) { finalResult = checked; break }
                f.delete(); Models.clearVerified(ctx, spec)
                lastFailure = IllegalStateException("Downloader completed without an integrity result for ${spec.label}")
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                lastFailure = e
                log("${spec.label} download attempt ${attempt + 1} failed: ${e.message}" +
                    if (part.exists()) " Partial file kept at ${part.length() / 1_000_000} MB for resume." else "")
            }
            if (attempt < 2) {
                val waitMs = if (attempt == 0) 3_000L else 8_000L
                log("Retrying ${spec.label} in ${waitMs / 1000} s (resumes from partial file).")
                delay(waitMs)
            }
        }
        val verified = finalResult ?: throw IllegalStateException(
            "${spec.label} download failed after retries: ${lastFailure?.message ?: "unknown failure"}. " +
            "Partial file kept; Run test resumes it.")
        Models.rememberVerified(ctx, spec, f)
        log("$plain installed: ${verified.bytes} bytes, SHA-256 ${verified.sha256} verified")
        progress(to, "$plain installed and verified")
    }

    suspend fun downloadEars(ctx: Context, from: Int, to: Int,
                             log: (String) -> Unit, progress: (Int, String) -> Unit) {
        if (Ears.installed(ctx)) { progress(to, "VoxNexus ears already on the phone"); return }
        val token = ctx.getSharedPreferences("spike", Context.MODE_PRIVATE)
            .getString("hfToken", null)?.takeIf { it.isNotBlank() }
            ?: throw IllegalStateException("VoxNexus license step not done yet")
        progress(from, "Downloading VoxNexus ears (27 MB)…")
        val remote = withContext(Dispatchers.IO) { Ears.discoverRemote(token) }
        val n = remote.size
        remote.forEachIndexed { i, (url, name) ->
            val f = File(Store.earsDir(ctx), name)
            if (!(f.exists() && f.length() > 100)) {
                Downloader.download(url, f, token) { done, total ->
                    if (total > 0) progress(from + ((to - from) * (i + done.toDouble() / total) / n).toInt(),
                        "Downloading VoxNexus ears… ${TestStateLogic.downloadPct(done, total)}%")
                }
            }
        }
        Ears.markInstalled(ctx)
        // Gate complete (same transition the activity used to persist).
        val p = ctx.getSharedPreferences("spike", Context.MODE_PRIVATE)
        val gate = GateLogic.restore(p.getBoolean("gateStarted", false), p.getBoolean("licenseAccepted", false),
            p.getInt("gateStep", 0), p.getBoolean("awaitingToken", false))
        val next = GateLogic.transition(gate, GateEvent.EarsInstalled)
        p.edit().putBoolean("gateStarted", next.started).putBoolean("licenseAccepted", next.licenseAccepted)
            .putInt("gateStep", GateLogic.stepCode(next)).putBoolean("awaitingToken", next.awaitingToken).commit()
        log("Ears installed: ${Ears.LABEL}")
    }

    /** Ears sentence check; progress(detail, pct) drives notification + UI. */
    suspend fun asrCheck(ctx: Context, log: (String) -> Unit,
                         progress: (String, Int) -> Unit): JSONObject {
        check(Ears.installed(ctx)) { "ears not installed" }
        val reference = "The quick brown fox jumps over the lazy dog near the harbor"
        return withContext(Dispatchers.Default) {
            val rec = Ears.recognizer(ctx)
            try {
                val stream = rec.createStream()
                progress("READ THIS ALOUD NOW:\n\"$reference\"", 92)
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
                        progress("Keep reading ($left s):\n\"$reference\"\nHeard: $txt", 95)
                    }
                }
                check(ok) { "microphone failed to initialize" }
                stream.inputFinished()
                while (rec.isReady(stream)) rec.decode(stream)
                val finalText = rec.getResult(stream).text.trim()
                stream.release()
                val wer = Diagnostics.wer(reference, finalText)
                log("ASR final: \"$finalText\"\nWER ${(wer * 100).toInt()}% · first partial ${firstPartialMs} ms (kill line 1500 ms)")
                if (finalText.isNotBlank()) Store.add(ctx, finalText, "asr-check")
                JSONObject()
                    .put("reference", reference).put("hypothesis", finalText)
                    .put("wer", wer).put("firstPartialMs", firstPartialMs)
                    .put("passFirstWord1500ms", firstPartialMs in 0..1500)
                    .put("earsModel", Ears.LABEL).put("voxnexusTested", true)
            } finally { rec.release() }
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
}
