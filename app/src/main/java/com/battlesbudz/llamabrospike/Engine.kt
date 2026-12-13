
package com.battlesbudz.llamabrospike

import android.content.Context
import com.suhel.llamabro.*
import com.suhel.llamabro.chat.ChatEvent
import com.suhel.llamabro.chat.Timings
import com.suhel.llamabro.conversation.Conversation
import com.suhel.llamabro.typed.tool
import kotlinx.coroutines.flow.collect
import kotlinx.serialization.Serializable
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.sqrt

@Serializable data class NoArgs(val unused: String = "")
@Serializable data class ReminderArgs(val text: String, val whenText: String = "")
@Serializable data class TimerArgs(val minutes: Int, val label: String = "")
@Serializable data class SearchArgs(val query: String)
@Serializable data class MessageArgs(val to: String, val text: String)
@Serializable data class ToolAck(val ok: Boolean, val detail: String)

/**
 * One brain at a time, pinned to an explicit backend with DevicePolicy.Only.
 * No Auto, no Prefer: a backend that cannot load or answers wrong fails loudly.
 */
object Engine {
    private var llama: LlamaBro? = null
    var model: Model? = null; private set
    var modelLabel: String = ""; private set
    var backendLabel: String = ""; private set
    val toolLog = mutableListOf<String>()

    fun llama(ctx: Context): LlamaBro = llama ?: LlamaBro.create(
        ctx.applicationContext,
        LlamaBroConfig {
            logLevel = LogLevel.Debug
            logger = Logger { level, message -> NativeLog.append(ctx.applicationContext, level, message) }
        },
    ).also { llama = it }

    suspend fun loadBrain(ctx: Context, spec: Models.Spec, kind: DeviceKind, contextTokens: Int = 4096): Model {
        closeBrain()
        val f = Models.file(ctx, spec)
        check(f.exists()) { "${spec.label} not downloaded yet" }
        val m = llama(ctx).loadModel(ModelSource.file(f.absolutePath)) {
            devicePolicy = DevicePolicy.Only(kind)
            contextSize = ContextSize.UpTo(contextTokens)
            ramCacheMib = 0
            checkpointsPerSlot = 0
            memoryReserveMib = 128
            memoryCheck = MemoryCheck.Warn
            // v9 plain-llama.cpp config: SDK defaults batch/microBatch 512,
            // KV F16 by omission. v6-v8 set kvCacheType=Q4_0, which forces
            // Flash Attention on (quantized KV requires it), bypassing
            // llama.cpp's backend-support probe on untested v75/Adreno 750.
            batchSize = 512
            microBatchSize = 512
            parallelSlots = 1
            threads = 6
            speculative = Speculative.Off
        }
        model = m; modelLabel = spec.label
        backendLabel = "${m.loadReport.device} (${m.loadReport.backend}/${m.loadReport.deviceName})"
        return m
    }

    suspend fun closeBrain() {
        model?.let { runCatching { it.closeAndJoin() } }
        model = null; modelLabel = ""; backendLabel = ""
    }

    /** Conversation with the spike's typed tools. Approval tools pause for the UI. */
    fun conversation(ctx: Context, m: Model, onTool: (String) -> Unit = {}): Conversation =
        m.conversation(system = "You are a concise on-device assistant. Use tools when they fit. Answer briefly.") {
            defaults {
                sampling { temperature = 0.2f }
                reasoning { enableThinking = false }
            }
            maxTurns = 6
            tool<NoArgs, ToolAck>("get_time", "Get the current local date and time") {
                onTool("get_time"); toolLog += "get_time"
                ToolAck(true, SimpleDateFormat("EEEE yyyy-MM-dd HH:mm", Locale.US).format(Date()))
            }
            tool<TimerArgs, ToolAck>("set_timer", "Set a countdown timer for some minutes") { a ->
                onTool("set_timer(${a.minutes},${a.label})"); toolLog += "set_timer"
                ToolAck(true, "Timer set for ${a.minutes} minutes ${a.label}")
            }
            tool<SearchArgs, ToolAck>("search_memory", "Search the user's saved transcript memory for a topic") { a ->
                onTool("search_memory(${a.query})"); toolLog += "search_memory"
                val hits = Store.all(ctx).filter { it.text.contains(a.query, ignoreCase = true) }.takeLast(5)
                ToolAck(hits.isNotEmpty(), if (hits.isEmpty()) "No memory matches" else hits.joinToString(" | ") { it.text })
            }
            tool<ReminderArgs, ToolAck>("add_reminder", "Add a reminder for the user", requiresApproval = true) { a ->
                onTool("add_reminder(${a.text})"); toolLog += "add_reminder"
                Store.add(ctx, "Reminder: ${a.text} ${a.whenText}", "reminder")
                ToolAck(true, "Reminder saved: ${a.text}")
            }
            tool<MessageArgs, ToolAck>("send_message", "Send a message to a person (demo: records only, sends nothing)", requiresApproval = true) { a ->
                onTool("send_message(${a.to})"); toolLog += "send_message"
                ToolAck(true, "Demo only: message to ${a.to} recorded, not sent")
            }
        }

    data class StreamResult(
        val text: String,
        val ttftMs: Long,
        val totalMs: Long,
        val timings: Timings?,
        val toolCalls: List<String>,
        val finishReason: String,
    )

    /** Stream one send, timing first content token. Approval pauses surface via pendingApproval. */
    suspend fun streamSend(
        chat: Conversation, prompt: String,
        maxTokens: Int? = null, temperature: Float? = null,
        onDelta: (String) -> Unit = {},
    ): StreamResult {
        val t0 = System.nanoTime()
        var ttft = -1L
        val sb = StringBuilder()
        var timings: Timings? = null
        var reason = ""
        val calls = mutableListOf<String>()
        chat.send(prompt) {
            sampling {
                if (maxTokens != null) this.maxTokens = maxTokens
                if (temperature != null) this.temperature = temperature
            }
            reasoning { enableThinking = false }
        }.collect { ev ->
            when (ev) {
                is ChatEvent.ContentDelta -> {
                    if (ttft < 0 && ev.delta.isNotBlank()) ttft = (System.nanoTime() - t0) / 1_000_000
                    sb.append(ev.delta); onDelta(ev.delta)
                }
                is ChatEvent.ToolCallReceived -> calls += ev.call.name
                is ChatEvent.Done -> { timings = ev.timings; reason = ev.reason.name }
                else -> {}
            }
        }
        return StreamResult(sb.toString(), ttft, (System.nanoTime() - t0) / 1_000_000, timings, calls, reason)
    }

    /** Embed any transcript segments missing vectors, in batches. Embedder pinned to CPU, labeled. */
    suspend fun embedMissing(ctx: Context, onProgress: (String) -> Unit): Int {
        val spec = Models.EMBED
        check(Models.installed(ctx, spec)) { "embedder not downloaded yet" }
        val segs = Store.all(ctx).toMutableList()
        val missing = segs.filter { it.vector == null }
        if (missing.isEmpty()) { onProgress("All ${segs.size} segments already embedded"); return 0 }
        val embedder = llama(ctx).loadModel(ModelSource.file(Models.file(ctx, spec).absolutePath)) {
            task = ModelTask.Embedding(Pooling.Mean)
            devicePolicy = DevicePolicy.Only(DeviceKind.Cpu)
            contextSize = ContextSize.Fixed(512)
            memoryReserveMib = 128
        }
        try {
            var done = 0
            for (chunk in missing.chunked(16)) {
                val vecs = embedder.embed(chunk.map { it.text.take(1500) })
                chunk.forEachIndexed { i, seg -> seg.vector = vecs[i] }
                done += chunk.size
                onProgress("Embedded $done/${missing.size} (embedder backend: ${embedder.loadReport.device})")
            }
            Store.saveAll(ctx, segs)
            return done
        } finally { runCatching { embedder.closeAndJoin() } }
    }

    /** Semantic search over embedded segments; keyword fallback is labeled, never silent. */
    suspend fun searchMemory(ctx: Context, query: String): Pair<String, List<Store.Segment>> {
        val segs = Store.all(ctx)
        val embedded = segs.filter { it.vector != null }
        if (embedded.isEmpty() || !Models.installed(ctx, Models.EMBED)) {
            val hits = segs.filter { it.text.contains(query, ignoreCase = true) }.takeLast(8).reversed()
            return "keyword (no embeddings yet)" to hits
        }
        val embedder = llama(ctx).loadModel(ModelSource.file(Models.file(ctx, Models.EMBED).absolutePath)) {
            task = ModelTask.Embedding(Pooling.Mean)
            devicePolicy = DevicePolicy.Only(DeviceKind.Cpu)
            contextSize = ContextSize.Fixed(512)
            memoryReserveMib = 128
        }
        try {
            val q = embedder.embed(query)
            fun cosine(a: FloatArray, b: FloatArray): Float {
                var dot = 0f; var na = 0f; var nb = 0f
                for (i in a.indices) { dot += a[i] * b[i]; na += a[i] * a[i]; nb += b[i] * b[i] }
                return if (na == 0f || nb == 0f) 0f else dot / (sqrt(na) * sqrt(nb))
            }
            val hits = embedded.sortedByDescending { cosine(q, it.vector!!) }.take(8)
            return "semantic (bge-small, CPU)" to hits
        } finally { runCatching { embedder.closeAndJoin() } }
    }
}
