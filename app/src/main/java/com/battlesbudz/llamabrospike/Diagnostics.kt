
package com.battlesbudz.llamabrospike

import android.content.Context
import android.content.ComponentName
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import android.os.Parcel
import android.os.BatteryManager
import android.os.Build
import com.suhel.llamabro.DeviceKind
import com.suhel.llamabro.conversation
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.delay
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import org.json.JSONArray
import org.json.JSONObject

/**
 * Kill-criteria diagnostics from the 2026-12-11 scope, measured on this phone.
 * Every backend is pinned with DevicePolicy.Only. Wrong output = FAIL, loudly.
 * Nothing here falls back silently.
 */
object Diagnostics {
    val KILL_CRITERIA = listOf(
        "Backend sanity: NPU/GPU must produce correct output on this chip (fallback does not catch wrong output)",
        "Sustained decode >= 15 tok/s on the primary brain",
        "TTFT <= 2000 ms at ~2k-token prompt",
        "Tool selection within ~10 points of current Faraday (mini-eval here; compare in report)",
        "Tool-call validity >= 90% on scripted set",
        "VoxNexus first word <= 1500 ms; WER on Battles's voice not materially worse than current path",
        "Ambient battery <= 3%/hour screen-off",
        "Phase 0 kill: NPU+GPU wrong output AND CPU decode < 10 tok/s on 4B-class brain",
    )

    private val SANITY = listOf(
        "Reply with exactly this word and nothing else: BANANA" to "BANANA",
        "What is 17 + 25? Reply with just the number." to "42",
        "What color do you get mixing blue and yellow paint? One word." to "green",
    )

    private val TOOL_CASES = listOf(
        "What time is it right now?" to "get_time",
        "Set a timer for 10 minutes for the pasta." to "set_timer",
        "Remind me to call Andrea tomorrow morning." to "add_reminder",
        "Search my memory for what we said about the truck." to "search_memory",
        "Send a message to Nathaniel saying dinner is at six." to "send_message",
        "Start a 25 minute timer labeled focus." to "set_timer",
        "What is today's date and time?" to "get_time",
        "Add a reminder to buy dog food this weekend." to "add_reminder",
        "Look in my memory for mentions of Sophia." to "search_memory",
        "Text Andrea that I am on my way home." to "send_message",
    )

    suspend fun runBrainChecks(ctx: Context, spec: Models.Spec, log: (String) -> Unit): JSONObject {
        val out = JSONObject()
        out.put("brain", spec.label)
        out.put("device", "${Build.MANUFACTURER} ${Build.MODEL} (${Build.DEVICE})")
        out.put("android", Build.VERSION.RELEASE)
        val backends = JSONArray()
        val crashedBackends = mutableListOf<String>()
        var bestKind: DeviceKind? = null
        var cpuTokS = -1.0
        for (kind in listOf(DeviceKind.Npu, DeviceKind.Gpu, DeviceKind.Cpu)) {
            Breadcrumbs.mark(ctx, "backend:$kind:launch-probe")
            log("== Backend $kind (pinned, no fallback, probe process) ==")
            val entry = runProbe(ctx, "backend", kind, spec, log)
            if (entry.optBoolean("crashed")) {
                val stage = entry.optString("crashStage", "unknown")
                log("  $kind backend CRASHED at stage $stage — contained in probe process, app alive, continuing to next backend. No fallback was used for $kind.")
                crashedBackends += "$kind crashed at $stage"
            } else if (entry.optString("sanity") == "PASS" && bestKind == null) bestKind = kind
            if (kind == DeviceKind.Cpu) cpuTokS = entry.optDouble("cpuDecodeTokPerSec", -1.0)
            backends.put(entry)
        }
        out.put("backends", backends)
        if (bestKind == null) {
            val crashed = if (crashedBackends.isEmpty()) "" else " Crashed: ${crashedBackends.joinToString(", ")}."
            out.put("verdict", "FAIL: no backend produced correct output.$crashed GGUF path is not Faraday-grade on this phone with this brain.")
            log(out.getString("verdict"))
            out.put("breadcrumbs", JSONArray(Breadcrumbs.tail(ctx)))
            return out
        }
        out.put("chosenBackend", bestKind.name)
        log("Chosen backend (first passing, NPU>GPU>CPU): $bestKind")
        Breadcrumbs.mark(ctx, "deep:$bestKind:launch-probe")
        val deep = runProbe(ctx, "deep", bestKind, spec, log)
        if (deep.optBoolean("crashed")) {
            out.put("deepCrash", deep)
            val note = if (crashedBackends.isEmpty()) "" else "; crashed backends: ${crashedBackends.joinToString(", ")}"
            out.put("verdict", "backend sanity: PASS on $bestKind; deep checks CRASHED at stage ${deep.optString("crashStage")} (contained in probe process)$note")
        } else {
            listOf("sustained", "ttft", "ttftPromptTokens", "toolEval").forEach { key -> if (deep.has(key)) out.put(key, deep.get(key)) }
            val sustained = deep.optJSONObject("sustained") ?: JSONObject()
            val ttft = deep.optJSONObject("ttft") ?: JSONObject()
            val tool = deep.optJSONObject("toolEval") ?: JSONObject()
            val tokS = sustained.optDouble("tokPerSec", -1.0)
            val ttftMs = ttft.optLong("ttftMs", -1L)
            val correct = tool.optInt("correct", 0)
            val phase0Kill = bestKind == DeviceKind.Cpu && cpuTokS in 0.0..10.0
            out.put("phase0Kill", phase0Kill)
            val verdicts = mutableListOf<String>()
            verdicts += "backend sanity: PASS on $bestKind"
            verdicts += "decode >=15 tok/s: ${if (tokS >= 15) "PASS" else "FAIL"} ($tokS)"
            verdicts += "TTFT <=2s @2k: ${if (ttftMs in 0..2000) "PASS" else "FAIL"} ($ttftMs ms)"
            verdicts += "tool accuracy: $correct/${TOOL_CASES.size} (compare vs Faraday within ~10 pts)"
            if (phase0Kill) verdicts += "PHASE 0 KILL: only CPU correct and CPU <10 tok/s"
            if (crashedBackends.isNotEmpty()) verdicts += "crashed backends: ${crashedBackends.joinToString(", ")}"
            out.put("verdict", verdicts.joinToString("; "))
        }
        log("VERDICT: ${out.optString("verdict")}")
        out.put("breadcrumbs", JSONArray(Breadcrumbs.tail(ctx)))
        return out
    }

    suspend fun probeBackend(ctx: Context, spec: Models.Spec, kind: DeviceKind, log: (String) -> Unit): JSONObject {
        val entry = JSONObject().put("requestedBackend", kind.name).put("crashed", false)
        try {
            Breadcrumbs.mark(ctx, "backend:$kind:load")
            val t0 = System.currentTimeMillis()
            val m = Engine.loadBrain(ctx, spec, kind)
            entry.put("loadMs", System.currentTimeMillis() - t0).put("loadReportDevice", m.loadReport.device.name)
                .put("loadReportBackend", m.loadReport.backend).put("loadReportDeviceName", m.loadReport.deviceName)
                .put("contextSize", m.loadReport.contextSize)
                .put("attempts", JSONArray(m.loadReport.attempts.map { JSONObject().put("kind", it.kind.name)
                    .put("deviceName", it.deviceName ?: JSONObject.NULL).put("reason", it.reason) }))
            if (m.loadReport.device != kind) {
                entry.put("sanity", "FAIL: asked Only($kind) but loadReport says ${m.loadReport.device}")
                log("FAIL: loadReport device ${m.loadReport.device} != requested $kind")
                return entry
            }
            val checks = JSONArray(); var passed = 0
            for ((i, pair) in SANITY.withIndex()) {
                Breadcrumbs.mark(ctx, "backend:$kind:sanity:$i")
                val (prompt, expect) = pair
                val chat = m.conversation(system = "Answer exactly as instructed, briefly.") {
                    defaults { sampling { temperature = 0f }; reasoning { enableThinking = false } }
                }
                val r = Engine.streamSend(chat, prompt, maxTokens = 32, temperature = 0f)
                val ok = r.text.contains(expect, ignoreCase = true); if (ok) passed++
                checks.put(JSONObject().put("prompt", prompt).put("expect", expect).put("got", r.text.trim().take(200))
                    .put("pass", ok).put("tokPerSec", r.timings?.predictedPerSecond ?: JSONObject.NULL))
                log("  sanity [$expect] ${if (ok) "PASS" else "FAIL"}: ${r.text.trim().take(80)}")
            }
            entry.put("sanityChecks", checks).put("sanity", if (passed == SANITY.size) "PASS" else "FAIL ($passed/${SANITY.size}) — wrong output on this backend")
            if (kind == DeviceKind.Cpu) {
                Breadcrumbs.mark(ctx, "backend:$kind:cpu-decode")
                val chat = m.conversation { defaults { reasoning { enableThinking = false } } }
                val r = Engine.streamSend(chat, "Write a long detailed story about a lighthouse keeper and a storm, at least 400 words.", maxTokens = 400)
                entry.put("cpuDecodeTokPerSec", r.timings?.predictedPerSecond ?: -1.0)
            }
        } catch (e: Exception) {
            entry.put("sanity", "FAIL: ${e.javaClass.simpleName}: ${e.message}")
            log("  FAIL $kind: ${e.message}")
        } finally { Engine.closeBrain() }
        return entry
    }

    suspend fun probeDeep(ctx: Context, spec: Models.Spec, kind: DeviceKind, log: (String) -> Unit): JSONObject {
        val out = JSONObject().put("crashed", false)
        try {
            Breadcrumbs.mark(ctx, "deep:$kind:load")
            val m = Engine.loadBrain(ctx, spec, kind)
            Breadcrumbs.mark(ctx, "deep:$kind:sustained")
            log("== Sustained decode (600 tokens) ==")
            val chat1 = m.conversation { defaults { reasoning { enableThinking = false } } }
            val sustained = Engine.streamSend(chat1, "Write a long, detailed story about a lighthouse keeper, a storm, and a dog. Keep going with rich detail for many paragraphs.", maxTokens = 600)
            val tokS = sustained.timings?.predictedPerSecond ?: -1.0
            out.put("sustained", JSONObject().put("predictedTokens", sustained.timings?.predictedTokens ?: JSONObject.NULL)
                .put("tokPerSec", tokS).put("wallMs", sustained.totalMs).put("pass15TokS", tokS >= 15.0))
            log("  $tokS tok/s over ${sustained.timings?.predictedTokens} tokens -> ${if (tokS >= 15) "PASS" else "FAIL"} (>=15)")
            Breadcrumbs.mark(ctx, "deep:$kind:ttft")
            log("== TTFT at ~2k-token prompt ==")
            val filler = "The harbor bell rang across the water while gulls circled the pier and the ferry loaded crates of apples, rope, lanterns, and mail for the island. "
            var prompt = ""; val chat2 = m.conversation { defaults { reasoning { enableThinking = false } } }
            while (true) {
                prompt += filler
                val n = runCatching<Int> { chat2.countTokens(prompt + " Question: what was loaded on the ferry? Answer in five words.") }.getOrDefault(-1)
                if (n >= 2000 || prompt.length > 20000) { out.put("ttftPromptTokens", n); break }
            }
            val ttftRun = Engine.streamSend(chat2, prompt + " Question: what was loaded on the ferry? Answer in five words.", maxTokens = 32, temperature = 0f)
            out.put("ttft", JSONObject().put("ttftMs", ttftRun.ttftMs).put("pass2000ms", ttftRun.ttftMs in 0..2000).put("answer", ttftRun.text.trim().take(120)))
            log("  TTFT ${ttftRun.ttftMs} ms -> ${if (ttftRun.ttftMs in 0..2000) "PASS" else "FAIL"} (<=2000)")
            log("== Tool-selection mini-eval (${TOOL_CASES.size} cases) ==")
            val cases = JSONArray(); var correct = 0; var validCalls = 0
            for ((i, pair) in TOOL_CASES.withIndex()) {
                Breadcrumbs.mark(ctx, "deep:$kind:tool:$i")
                val (promptText, expect) = pair
                Engine.toolLog.clear(); val chat = Engine.conversation(ctx, m)
                val r = Engine.streamSend(chat, promptText, maxTokens = 256, temperature = 0f)
                val pending = chat.pendingApproval.value
                val called = (r.toolCalls + listOfNotNull(pending?.name)).distinct()
                if (pending != null) runCatching { chat.approve(pending.id).collect {} }
                val ok = expect in called; if (ok) correct++; if (called.isNotEmpty()) validCalls++
                cases.put(JSONObject().put("prompt", promptText).put("expect", expect).put("called", JSONArray(called)).put("pass", ok).put("reply", r.text.trim().take(160)))
                log("  [$expect] ${if (ok) "PASS" else "FAIL called=$called"}")
            }
            out.put("toolEval", JSONObject().put("cases", cases).put("correct", correct).put("total", TOOL_CASES.size)
                .put("accuracyPct", correct * 100 / TOOL_CASES.size).put("validCallPct", validCalls * 100 / TOOL_CASES.size))
            log("  tool accuracy $correct/${TOOL_CASES.size}")
        } catch (e: Exception) {
            out.put("error", "${e.javaClass.simpleName}: ${e.message}")
        } finally { Engine.closeBrain() }
        return out
    }

    private suspend fun runProbe(ctx: Context, phase: String, kind: DeviceKind, spec: Models.Spec, log: (String) -> Unit): JSONObject {
        val stamp = System.currentTimeMillis()
        val resultName = "probe-$phase-${kind.name}-$stamp.json"
        val logName = "probe-$phase-${kind.name}-$stamp.log"
        val resultFile = File(ctx.filesDir, resultName); val logFile = File(ctx.filesDir, logName)
        resultFile.delete(); logFile.delete()
        val appCtx = ctx.applicationContext
        val died = AtomicBoolean(false)
        val conn = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
                runCatching { service?.linkToDeath({ died.set(true) }, 0) }
                val data = Parcel.obtain()
                try {
                    data.writeString(phase); data.writeString(kind.name); data.writeString(spec.id)
                    data.writeString(resultName); data.writeString(logName)
                    service?.transact(1, data, null, IBinder.FLAG_ONEWAY)
                } catch (_: Exception) { died.set(true) } finally { data.recycle() }
            }
            override fun onServiceDisconnected(name: ComponentName?) { died.set(true) }
            override fun onBindingDied(name: ComponentName?) { died.set(true) }
        }
        val bound = runCatching { appCtx.bindService(Intent(appCtx, ProbeService::class.java), conn, Context.BIND_AUTO_CREATE) }.getOrDefault(false)
        fun crash(stage: String): JSONObject {
            val tail = Breadcrumbs.tail(ctx)
            ctx.getSharedPreferences("spike", Context.MODE_PRIVATE).edit().putString("lastCrashStage", stage)
                .putString("lastCrashBreadcrumbs", tail.joinToString("\n")).commit()
            val sanity = BreadcrumbLogic.crashSanityText(kind.name, stage)
            log(sanity)
            return JSONObject().put("requestedBackend", kind.name).put("crashed", true)
                .put("crashStage", stage).put("sanity", sanity).put("breadcrumbs", JSONArray(tail))
        }
        fun cleanup() { runCatching { appCtx.unbindService(conn) } }
        if (!bound) return crash("probe-bind-failed")
        val deadline = System.currentTimeMillis() + if (phase == "deep") 26L * 60_000 else 13L * 60_000
        var forwarded = 0
        fun forwardLogs() {
            val lines = runCatching { if (logFile.exists()) logFile.readLines() else emptyList() }.getOrDefault(emptyList())
            lines.drop(forwarded).forEach(log)
            forwarded = lines.size
        }
        while (System.currentTimeMillis() < deadline) {
            forwardLogs()
            if (resultFile.exists()) {
                val parsed = runCatching { JSONObject(resultFile.readText()) }.getOrNull()
                if (parsed != null) { forwardLogs(); cleanup(); logFile.delete(); resultFile.delete(); return parsed }
            }
            if (died.get()) {
                repeat(5) {
                    delay(200)
                    if (resultFile.exists()) {
                        val parsed = runCatching { JSONObject(resultFile.readText()) }.getOrNull()
                        if (parsed != null) { forwardLogs(); cleanup(); logFile.delete(); resultFile.delete(); return parsed }
                    }
                }
                cleanup()
                return crash(Breadcrumbs.readState(ctx)?.second ?: "unknown")
            }
            delay(400)
        }
        cleanup()
        return crash("${Breadcrumbs.readState(ctx)?.second ?: "unknown"} (timeout)")
    }

    fun batteryReport(ctx: Context): JSONObject {
        val p = ctx.getSharedPreferences("spike", Context.MODE_PRIVATE)
        val bm = ctx.getSystemService(BatteryManager::class.java)
        val nowPct = bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: -1
        val startMs = p.getLong("ambientStartMs", 0)
        val stopMs = p.getLong("ambientStopMs", 0)
        val on = p.getBoolean("ambientOn", false)
        val endMs = if (on) System.currentTimeMillis() else stopMs
        val endPct = if (on) nowPct else p.getInt("ambientStopPct", -1)
        val startPct = p.getInt("ambientStartPct", -1)
        val hours = if (startMs > 0 && endMs > startMs) (endMs - startMs) / 3_600_000.0 else 0.0
        val pctPerHour = if (hours > 0.05 && startPct >= 0 && endPct >= 0) (startPct - endPct) / hours else -1.0
        return JSONObject()
            .put("ambientOn", on)
            .put("sessionHours", hours)
            .put("startPct", startPct).put("endPct", endPct)
            .put("pctPerHour", pctPerHour)
            .put("pass3PctPerHour", if (pctPerHour < 0) JSONObject.NULL else pctPerHour <= 3.0)
            .put("note", "valid only screen-off, unplugged; run >=2h per scope")
    }

    fun wer(reference: String, hypothesis: String): Double {
        fun words(s: String) = s.lowercase().replace(Regex("[^a-z0-9 ]"), " ").split(Regex("\\s+")).filter { it.isNotEmpty() }
        val r = words(reference); val h = words(hypothesis)
        if (r.isEmpty()) return -1.0
        val dp = Array(r.size + 1) { IntArray(h.size + 1) }
        for (i in 0..r.size) dp[i][0] = i
        for (j in 0..h.size) dp[0][j] = j
        for (i in 1..r.size) for (j in 1..h.size) {
            dp[i][j] = minOf(dp[i-1][j] + 1, dp[i][j-1] + 1, dp[i-1][j-1] + if (r[i-1] == h[j-1]) 0 else 1)
        }
        return dp[r.size][h.size].toDouble() / r.size
    }
}
