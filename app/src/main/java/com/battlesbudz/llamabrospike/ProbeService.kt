package com.battlesbudz.llamabrospike

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.pm.ServiceInfo
import android.os.Build
import android.content.Intent
import android.os.Binder
import android.os.IBinder
import android.os.Parcel
import android.os.Process
import com.suhel.llamabro.DeviceKind
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream

class ProbeService : Service() {
    override fun onCreate() {
        super.onCreate()
        // Foreground service: top-app LMK priority instead of background :probe.
        runCatching {
            val nm = getSystemService(NotificationManager::class.java)
            nm?.createNotificationChannel(NotificationChannel("probe", "Brain probe", NotificationManager.IMPORTANCE_LOW))
            val notif = Notification.Builder(this, "probe")
                .setContentTitle("Llama Bro brain probe running")
                .setContentText("Testing the brain on this phone's chips")
                .setSmallIcon(android.R.drawable.stat_sys_download)
                .setOngoing(true).build()
            if (Build.VERSION.SDK_INT >= 34) startForeground(42, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
            else startForeground(42, notif)
        }
    }
    override fun onBind(intent: Intent?): IBinder = ProbeBinder()
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_NOT_STICKY

    private inner class ProbeBinder : Binder() {
        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            if (code != 1) return super.onTransact(code, data, reply, flags)
            val phase = data.readString() ?: return false
            val backend = data.readString() ?: return false
            val specId = data.readString() ?: return false
            val resultName = data.readString() ?: return false
            val logName = data.readString() ?: return false
            val contextTokens = if (data.dataAvail() >= 4) data.readInt() else 4096
            CoroutineScope(Dispatchers.Default).launch { runProbe(phase, backend, specId, resultName, logName, contextTokens) }
            return true
        }
    }

    private suspend fun runProbe(phase: String, backendName: String, specId: String, resultName: String, logName: String, contextTokens: Int) {
        runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_FOREGROUND) }
        val resultFile = File(filesDir, resultName)
        val logFile = File(filesDir, logName)
        val backend = runCatching { DeviceKind.valueOf(backendName) }.getOrNull()
        try {
            Breadcrumbs.mark(this, "probe:$phase:$backendName:start")
            val log: (String) -> Unit = { line -> runCatching {
                FileOutputStream(logFile, true).use { out -> out.write("$line\n".toByteArray(Charsets.UTF_8)); out.flush(); out.fd.sync() }
            } }
            // Per-stage watchdog (v7): poll the breadcrumb stage clock; on
            // expiry write a timeout result (partial evidence included) and
            // kill this probe process so the main ladder continues.
            val overallDeadline = System.currentTimeMillis() + if (phase == "deep") 25L * 60_000 else 15L * 60_000
            val watchdog = Thread {
                try {
                    while (true) {
                        Thread.sleep(2_000)
                        val state = Breadcrumbs.readState(this)
                        val stage = state?.second ?: "unknown"
                        val stageStart = state?.third ?: System.currentTimeMillis()
                        val now = System.currentTimeMillis()
                        if (StageLimits.timedOut(stage, stageStart, now) || now > overallDeadline) {
                            val elapsed = now - stageStart
                            Breadcrumbs.mark(this, "probe:$phase:$backendName:stage-timeout:$stage")
                            val partial = runCatching { JSONObject(File(filesDir, "probe-partial-$backendName.json").readText()) }.getOrNull()
                            val timeoutEntry = JSONObject()
                                .put("requestedBackend", backendName).put("phase", phase)
                                .put("crashed", true).put("timedOut", true)
                                .put("crashStage", stage).put("stageElapsedMs", elapsed)
                                .put("stageLimitMs", StageLimits.limitMs(stage))
                                .put("sanity", "FAIL: $backendName stage $stage timed out after ${elapsed} ms (limit ${StageLimits.limitMs(stage)} ms); probe killed by watchdog, ladder continues, no fallback used for $backendName")
                                .put("breadcrumbs", org.json.JSONArray(Breadcrumbs.tail(this)))
                                .put("nativeLogTail", org.json.JSONArray(NativeLog.tail(this)))
                            if (partial != null) {
                                if (partial.has("sanityChecks")) timeoutEntry.put("sanityChecks", partial.get("sanityChecks"))
                                timeoutEntry.put("sanityPassed", partial.optBoolean("sanityPassed") || partial.optString("sanity") == "PASS")
                                if (partial.has("cpuDecodeTokPerSec")) timeoutEntry.put("cpuDecodeTokPerSec", partial.get("cpuDecodeTokPerSec"))
                            }
                            writeResult(resultFile, timeoutEntry)
                            Process.killProcess(Process.myPid())
                        }
                    }
                } catch (_: InterruptedException) { }
            }.apply { isDaemon = true; start() }
            val result = try {
                val spec = Models.ALL.first { it.id == specId }
                val kind = backend ?: throw IllegalArgumentException("Unknown backend $backendName")
                when (phase) {
                    "backend" -> Diagnostics.probeBackend(this, spec, kind, log, contextTokens)
                    "deep" -> Diagnostics.probeDeep(this, spec, kind, log, contextTokens)
                    "control-embedder" -> Diagnostics.probeEmbedder(this, log)
                    else -> throw IllegalArgumentException("Unknown phase $phase")
                }
            } finally { watchdog.interrupt() }
            writeResult(resultFile, result)
            Breadcrumbs.mark(this, "probe:$phase:$backendName:done")
        } catch (e: Exception) {
            writeResult(resultFile, JSONObject().put("requestedBackend", backendName).put("crashed", false)
                .put("sanity", "FAIL: ${e.javaClass.simpleName}: ${e.message}")
                .put("nativeLogTail", org.json.JSONArray(NativeLog.tail(this))))
        } finally { Process.killProcess(Process.myPid()) }
    }

    private fun writeResult(file: File, result: JSONObject) {
        val temp = File(file.parentFile, file.name + ".tmp")
        FileOutputStream(temp).use { out -> out.write(result.toString().toByteArray(Charsets.UTF_8)); out.flush(); out.fd.sync() }
        if (!temp.renameTo(file)) { file.delete(); temp.renameTo(file) }
    }
}
