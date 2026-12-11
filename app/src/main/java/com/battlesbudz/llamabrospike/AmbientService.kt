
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
import android.os.BatteryManager
import android.os.Build
import android.os.IBinder
import kotlin.concurrent.thread

/**
 * Always-listening: mic -> Silero VAD gate -> VoxNexus ASR -> transcript text only.
 * Audio lives in a short in-memory buffer and is discarded; nothing leaves the phone.
 */
class AmbientService : Service() {
    @Volatile private var running = false
    @Volatile private var paused = false
    private var worker: Thread? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_PAUSE -> { paused = true; prefs().edit().putBoolean("ambientPaused", true).apply(); notify("Paused — not listening") }
            ACTION_RESUME -> { paused = false; prefs().edit().putBoolean("ambientPaused", false).apply(); notify("Listening — transcript only") }
            ACTION_STOP -> { stopSelf(); return START_NOT_STICKY }
            else -> {
                startForegroundCompat("Listening — transcript only")
                if (!running) startWorker()
            }
        }
        return START_STICKY
    }

    private fun prefs() = getSharedPreferences("spike", Context.MODE_PRIVATE)

    private fun startWorker() {
        running = true
        prefs().edit()
            .putLong("ambientStartMs", System.currentTimeMillis())
            .putInt("ambientStartPct", batteryPct())
            .putInt("ambientStartUah", batteryUah())
            .putBoolean("ambientOn", true)
            .apply()
        Store.prune(this)
        worker = thread(name = "ambient") {
            var rec: com.k2fsa.sherpa.onnx.OnlineRecognizer? = null
            var vad: com.k2fsa.sherpa.onnx.Vad? = null
            var audio: AudioRecord? = null
            try {
                rec = Ears.recognizer(this)
                vad = Ears.vad(this)
                val minBuf = AudioRecord.getMinBufferSize(16000, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
                audio = AudioRecord(
                    MediaRecorder.AudioSource.VOICE_RECOGNITION, 16000,
                    AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
                    maxOf(minBuf, 16000 * 2),
                )
                check(audio.state == AudioRecord.STATE_INITIALIZED) { "microphone failed to initialize" }
                audio.startRecording()
                val buf = ShortArray(512) // 32 ms at 16 kHz = Silero window
                while (running) {
                    val n = audio.read(buf, 0, buf.size)
                    if (n <= 0) continue
                    if (paused) continue // discard audio while paused; VAD/ASR idle
                    val floats = FloatArray(n) { buf[it] / 32768f }
                    vad.acceptWaveform(floats)
                    while (!vad.empty()) {
                        val seg = vad.front(); vad.pop()
                        if (seg.samples.size >= 4000) {
                            val text = Ears.decodeSegment(rec, seg.samples)
                            if (text.isNotBlank()) Store.add(this, text, "ambient")
                        }
                    }
                }
            } catch (e: Exception) {
                prefs().edit().putString("ambientError", e.message ?: e.toString()).apply()
                notify("Ambient stopped: ${e.message}")
            } finally {
                runCatching { audio?.stop() }; runCatching { audio?.release() }
                runCatching { rec?.release() }; runCatching { vad?.release() }
                running = false
                prefs().edit().putBoolean("ambientOn", false)
                    .putLong("ambientStopMs", System.currentTimeMillis())
                    .putInt("ambientStopPct", batteryPct())
                    .putInt("ambientStopUah", batteryUah())
                    .apply()
            }
        }
    }

    private fun batteryPct(): Int {
        val bm = getSystemService(BatteryManager::class.java)
        return bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: -1
    }
    private fun batteryUah(): Int {
        val bm = getSystemService(BatteryManager::class.java)
        return bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CHARGE_COUNTER) ?: -1
    }

    private fun startForegroundCompat(text: String) {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CH, "Ambient listening", NotificationManager.IMPORTANCE_LOW))
        val n = buildNotification(text)
        if (Build.VERSION.SDK_INT >= 34)
            startForeground(7, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
        else startForeground(7, n)
    }

    private fun notify(text: String) {
        runCatching { getSystemService(NotificationManager::class.java).notify(7, buildNotification(text)) }
    }

    private fun buildNotification(text: String): Notification {
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val pausePi = PendingIntent.getService(
            this, 1, Intent(this, AmbientService::class.java).setAction(if (paused) ACTION_RESUME else ACTION_PAUSE),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val stopPi = PendingIntent.getService(
            this, 2, Intent(this, AmbientService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return Notification.Builder(this, CH)
            .setContentTitle("Llama Bro Spike ambient")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentIntent(open)
            .setOngoing(true)
            .addAction(Notification.Action.Builder(null, if (paused) "Resume" else "Pause", pausePi).build())
            .addAction(Notification.Action.Builder(null, "Stop", stopPi).build())
            .build()
    }

    override fun onDestroy() {
        running = false
        worker?.join(2000)
        super.onDestroy()
    }

    companion object {
        const val CH = "ambient"
        const val ACTION_PAUSE = "pause"
        const val ACTION_RESUME = "resume"
        const val ACTION_STOP = "stop"
    }
}
