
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
import com.suhel.llamabro.ModelSource
import com.suhel.llamabro.conversation
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.delay
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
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

    suspend fun runBrainChecks(ctx: Context, spec: Models.Spec, log: (String) -> Unit, onPartial: (JSONObject) -> Unit = {}): JSONObject {
        val out = JSONObject()
        out.put("brain", spec.label)
        out.put("device", "${Build.MANUFACTURER} ${Build.MODEL} (${Build.DEVICE})")
        out.put("android", Build.VERSION.RELEASE)
        out.put("memAvailableAtStart", memAvailable())
        out.put("activityManagerMemory", activityManagerMemory(ctx))
        out.put("memAvailableNote", "Faraday/other resident apps reduce MemAvailable; closing them before Run test gives the brain more RAM (user choice)")
        val backends = JSONArray()
        val crashedBackends = mutableListOf<String>()
        val passingKinds = mutableSetOf<DeviceKind>()
        val passingContexts = mutableMapOf<DeviceKind, Int>()
        var cpuTokS = -1.0
        val control = runProbe(ctx, "control-embedder", DeviceKind.Cpu, Models.EMBED, log)
        out.put("embedderControl", control); onPartial(out)
        if (control.optBoolean("crashed")) log("Embedder CPU control crashed; results indicate an engine/file-system level possibility, not a Qwen-only architecture conclusion.")

        // v8 ladder: GPU -> NPU -> CPU-last. CPU verdict settled in v7
        // (correct but ~100x too slow); it is probed only if GPU and NPU
        // both fail, so the GPU/NPU verdict arrives fast.
        for (kindName in LadderLogic.ORDER) {
            val kind = DeviceKind.valueOf(kindName)
            // v9: CPU always probed — it is the decisive measurement.
            Breadcrumbs.mark(ctx, "backend:$kind:launch-probe")
            log("== Backend $kind (pinned, no fallback, probe process) ==")
            val (entry, contextTokens) = runBackendWithLadder(ctx, spec, kind, log)
            if (entry.optBoolean("crashed")) {
                val stage = entry.optString("crashStage", "unknown")
                log("  $kind backend CRASHED at stage $stage — contained in probe process, app alive, continuing to next backend. No fallback was used for $kind.")
                crashedBackends += "$kind crashed at $stage"
            } else if (entry.optString("sanity") == "PASS") { passingKinds += kind; passingContexts[kind] = contextTokens }
            if (kind == DeviceKind.Cpu) cpuTokS = entry.optDouble("cpuDecodeTokPerSec", -1.0)
            backends.put(entry); out.put("backends", backends); onPartial(out)
        }
        out.put("backends", backends)
        val bestKind = listOf(DeviceKind.Npu, DeviceKind.Gpu, DeviceKind.Cpu).firstOrNull { it in passingKinds }
        if (bestKind == null) {
            val allCrashed = backends.length() > 0 && crashedBackends.size == backends.length()
            val crashed = if (crashedBackends.isEmpty()) "" else " Crashed: ${crashedBackends.joinToString(", ")}."
            val controlText = if (control.optBoolean("crashed")) " Embedder control also crashed, pointing to an engine/file-system-level issue rather than Qwen architecture alone." else ""
            val cpuSanityOnly = (0 until backends.length()).map { backends.optJSONObject(it) }
                .any { it?.optString("requestedBackend") == "Cpu" && it.optBoolean("sanityPassed") }
            val cpuNote = if (cpuSanityOnly) " CPU sanity passed but decode timed out/too slow (kill criteria fail; phase-0 kill territory)." else ""
            out.put("verdict", if (allCrashed) "FAIL: GPU, NPU, and CPU probes all crashed or timed out.$crashed$cpuNote Verified model bytes and the pre-load memory evidence are recorded; this result does not declare GGUF dead.$controlText"
                else "FAIL: no backend produced correct output at usable speed.$crashed$cpuNote Verified model bytes and the pre-load memory evidence are recorded; this result does not declare GGUF dead.$controlText")
            log(out.getString("verdict"))
            if (spec == Models.QWEN) out.put("comparisonArm", runGemmaComparison(ctx, log))
            out.put("nativeLogTail", JSONArray(NativeLog.tail(ctx)))
            out.put("breadcrumbs", JSONArray(Breadcrumbs.tail(ctx)))
            return out
        }
        out.put("chosenBackend", bestKind.name)
        log("Chosen backend (preferred passing backend, NPU>GPU>CPU): $bestKind")
        Breadcrumbs.mark(ctx, "deep:$bestKind:launch-probe")
        val deep = runProbe(ctx, "deep", bestKind, spec, log, passingContexts[bestKind] ?: 4096)
        out.put("deepRaw", deep); onPartial(out)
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
        out.put("nativeLogTail", JSONArray(NativeLog.tail(ctx)))
        out.put("breadcrumbs", JSONArray(Breadcrumbs.tail(ctx)))
        return out
    }

    private suspend fun runBackendWithLadder(ctx: Context, spec: Models.Spec, kind: DeviceKind, log: (String) -> Unit): Pair<JSONObject, Int> {
        val first = runProbe(ctx, "backend", kind, spec, log, 4096)
        val sanityDone = first.has("sanityChecks") || first.optBoolean("sanityPassed") || first.optString("sanity") == "PASS"
        val loadFailure = first.optString("sanity").startsWith("FAIL:") && !sanityDone
        // v8: single attempt once sanity has run — no context retry and no
        // sanity re-run (v7 CPU decode timeout after PASS wasted ~5 min).
        if (!LadderLogic.shouldRetry(first.optBoolean("crashed"), loadFailure, sanityDone)) return first to 4096
        log("retrying $kind at context 2048 (memory ladder; sanity had not run)")
        val second = runProbe(ctx, "backend", kind, spec, log, 2048)
        second.put("attempt4096", first)
        return second to 2048
    }

    private suspend fun runGemmaComparison(ctx: Context, log: (String) -> Unit): JSONObject {
        val gemmaFile = Models.file(ctx, Models.GEMMA)
        if (!gemmaFile.isFile) return JSONObject().put("status", "not-downloaded; skipped to keep the test bounded")
        if (!Models.cacheVerified(ctx, Models.GEMMA, gemmaFile)) {
            val checked = withContext(Dispatchers.IO) {
                ModelIntegrity.verify(gemmaFile, Models.GEMMA.expectedBytes, Models.GEMMA.sha256) { done, total ->
                    log("Verifying existing Gemma: ${done / 1_000_000}/${total / 1_000_000} MB")
                }
            }
            if (!checked.verified) {
                log("Existing Gemma integrity mismatch: expected ${Models.GEMMA.expectedBytes} bytes / ${Models.GEMMA.sha256}; actual ${checked.bytes} bytes / ${checked.sha256}. Deleting it and its partial file; comparison skipped.")
                gemmaFile.delete(); File(gemmaFile.parentFile, gemmaFile.name + ".part").delete()
                Models.clearVerified(ctx, Models.GEMMA)
                return JSONObject().put("status", "existing file failed integrity; deleted, comparison skipped")
            }
            Models.rememberVerified(ctx, Models.GEMMA, gemmaFile)
        }
        log("Gemma comparison arm is already installed and verified; running GPU, NPU, CPU ladder.")
        val entries = JSONArray()
        for (kind in LadderLogic.ORDER.map { DeviceKind.valueOf(it) }) {
            Breadcrumbs.mark(ctx, "comparison:gemma:backend:$kind:launch-probe")
            entries.put(runBackendWithLadder(ctx, Models.GEMMA, kind, log).first)
        }
        return JSONObject().put("status", "ran (already installed)").put("backends", entries)
    }


    fun activityManagerMemory(ctx: Context): JSONObject {
        val am = ctx.getSystemService(android.app.ActivityManager::class.java)
        val info = android.app.ActivityManager.MemoryInfo()
        runCatching { am?.getMemoryInfo(info) }
        return JSONObject()
            .put("availMem", info.availMem).put("totalMem", info.totalMem)
            .put("threshold", info.threshold).put("lowMemory", info.lowMemory)
            .put("memoryClassMb", am?.memoryClass ?: -1)
            .put("largeMemoryClassMb", am?.largeMemoryClass ?: -1)
            .put("isLowRamDevice", am?.isLowRamDevice ?: false)
    }

    suspend fun probeBackend(ctx: Context, spec: Models.Spec, kind: DeviceKind, log: (String) -> Unit, contextTokens: Int = 4096): JSONObject {
        val entry = JSONObject().put("requestedBackend", kind.name).put("requestedContextTokens", contextTokens).put("crashed", false)
        try {
            entry.put("preLoadEvidence", preLoadEvidence(ctx, spec, kind, log, contextTokens))
            Breadcrumbs.mark(ctx, "backend:$kind:load")
            val t0 = System.currentTimeMillis()
            val m = Engine.loadBrain(ctx, spec, kind, contextTokens)
            entry.put("loadMs", System.currentTimeMillis() - t0).put("loadReportDevice", m.loadReport.device.name)
                .put("loadReportBackend", m.loadReport.backend).put("loadReportDeviceName", m.loadReport.deviceName)
                .put("contextSize", m.loadReport.contextSize)
                .put("contextReason", m.loadReport.contextReason ?: JSONObject.NULL)
                .put("memoryWarning", m.loadReport.memoryWarning ?: JSONObject.NULL)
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
                val s0 = System.currentTimeMillis()
                val r = Engine.streamSend(chat, prompt, maxTokens = 32, temperature = 0f)
                log("  sanity $i wall ${System.currentTimeMillis() - s0} ms finish=${r.finishReason} ttft=${r.ttftMs} ms")
                val ok = r.text.contains(expect, ignoreCase = true); if (ok) passed++
                checks.put(JSONObject().put("prompt", prompt).put("expect", expect).put("got", r.text.trim().take(200))
                    .put("pass", ok).put("tokPerSec", r.timings?.predictedPerSecond ?: JSONObject.NULL)
                    .put("promptTokens", r.timings?.promptTokens ?: JSONObject.NULL)
                    .put("promptPerSecond", r.timings?.promptPerSecond ?: JSONObject.NULL)
                    .put("predictedTokens", r.timings?.predictedTokens ?: JSONObject.NULL)
                    .put("cachedTokens", r.timings?.cachedTokens ?: JSONObject.NULL)
                    .put("finishReason", r.finishReason).put("wallMs", r.totalMs).put("ttftMs", r.ttftMs))
                log("  sanity [$expect] ${if (ok) "PASS" else "FAIL"}: ${r.text.trim().take(80)}")
            }
            entry.put("sanityChecks", checks).put("sanityPassed", passed == SANITY.size).put("sanity", if (passed == SANITY.size) "PASS" else "FAIL ($passed/${SANITY.size}) — wrong output on this backend")
            savePartial(ctx, kind, entry)
            run {
                Breadcrumbs.mark(ctx, "backend:$kind:cpu-decode")
                // v7 cap: 64 tokens (was 400). v6 sanity runs took ~60 s per
                // 32 tokens on CPU, so 400 tokens could not finish; the
                // special_eos warning also means maxTokens may be the only
                // stop. Progress is logged so a slow decode is visible.
                val chat = m.conversation { defaults { sampling { temperature = 0f }; reasoning { enableThinking = false } } }
                var chars = 0; var lastLog = System.currentTimeMillis(); val d0 = lastLog
                val r = Engine.streamSend(chat, "Write a detailed story about a lighthouse keeper and a storm.", maxTokens = 32, temperature = 0f) { delta ->
                    chars += delta.length
                    val now = System.currentTimeMillis()
                    if (now - lastLog >= 10_000) { lastLog = now; log("  cpu-decode progress: $chars chars in ${now - d0} ms") }
                }
                entry.put("decodeTokPerSec", r.timings?.predictedPerSecond ?: -1.0)
                    .put("decodePromptTokens", r.timings?.promptTokens ?: JSONObject.NULL)
                    .put("decodePromptPerSecond", r.timings?.promptPerSecond ?: JSONObject.NULL)
                    .put("cpuDecodeTokPerSec", r.timings?.predictedPerSecond ?: -1.0)
                    .put("cpuDecodeTokens", r.timings?.predictedTokens ?: JSONObject.NULL)
                    .put("cpuDecodeWallMs", r.totalMs).put("cpuDecodeFinishReason", r.finishReason)
                    .put("cpuDecodeTextSample", r.text.trim().take(200))
                log("  cpu-decode done: ${r.timings?.predictedTokens} tokens, ${r.timings?.predictedPerSecond} tok/s, wall ${r.totalMs} ms, finish=${r.finishReason}")
                savePartial(ctx, kind, entry)
            }
        } catch (e: Exception) {
            entry.put("sanity", "FAIL: ${e.javaClass.simpleName}: ${e.message}")
            log("  FAIL $kind: ${e.message}")
        } finally { Engine.closeBrain() }
        return entry
    }

    suspend fun probeEmbedder(ctx: Context, log: (String) -> Unit): JSONObject {
        val spec = Models.EMBED
        val out = JSONObject().put("control", "embedder-cpu").put("crashed", false)
        try {
            Breadcrumbs.mark(ctx, "control:embedder-load")
            out.put("preLoadEvidence", preLoadEvidence(ctx, spec, DeviceKind.Cpu, log))
            val m = Engine.llama(ctx).loadModel(ModelSource.file(Models.file(ctx, spec).absolutePath)) {
                task = com.suhel.llamabro.ModelTask.Embedding(com.suhel.llamabro.Pooling.Mean)
                devicePolicy = com.suhel.llamabro.DevicePolicy.Only(DeviceKind.Cpu)
                contextSize = com.suhel.llamabro.ContextSize.UpTo(512)
                ramCacheMib = 0
                checkpointsPerSlot = 0
                memoryReserveMib = 128
                kvCacheType = com.suhel.llamabro.KvCacheType.Q8_0
            }
            out.put("status", "PASS").put("loadReportDevice", m.loadReport.device.name)
                .put("contextSize", m.loadReport.contextSize).put("contextReason", m.loadReport.contextReason ?: JSONObject.NULL)
                .put("memoryWarning", m.loadReport.memoryWarning ?: JSONObject.NULL)
            runCatching { m.closeAndJoin() }
        } catch (e: Exception) {
            out.put("status", "FAIL: ${e.javaClass.simpleName}: ${e.message}")
            log("Embedder CPU control failed: ${e.javaClass.simpleName}: ${e.message}")
        } finally { Engine.closeBrain() }
        return out
    }

    private suspend fun preLoadEvidence(ctx: Context, spec: Models.Spec, kind: DeviceKind, log: (String) -> Unit, contextTokens: Int = 4096): JSONObject {
        val f = Models.file(ctx, spec)
        val p = JSONObject().put("modelFile", f.name).put("modelBytes", f.length())
            .put("expectedBytes", spec.expectedBytes).put("sha256Expected", spec.sha256)
            .put("sha256Verified", Models.cacheVerified(ctx, spec, f))
        if (p.getBoolean("sha256Verified")) p.put("sha256Actual", spec.sha256)
        val mem = runCatching { File("/proc/meminfo").readLines().firstOrNull { it.startsWith("MemAvailable:") }?.trim() }
            .getOrNull()
        p.put("memAvailable", mem ?: JSONObject.NULL)
        p.put("activityManagerMemory", activityManagerMemory(ctx))
        log("Pre-load $kind evidence: file=${f.length()} expected=${spec.expectedBytes}, sha256=${if (p.getBoolean("sha256Verified")) spec.sha256 else "unverified"}, sha256Verified=${p.getBoolean("sha256Verified")}, MemAvailable=${mem ?: "unavailable"}")
        fun persistEvidence() {
            runCatching {
                val sidecar = File(ctx.filesDir, "probe-evidence-${kind.name}-${spec.id}.json")
                val temp = File(sidecar.parentFile, sidecar.name + ".tmp")
                temp.writeText(p.toString())
                if (!temp.renameTo(sidecar)) { sidecar.delete(); temp.renameTo(sidecar) }
            }
        }
        persistEvidence()
        Breadcrumbs.mark(ctx, "backend:$kind:estimate")
        val fit = runCatching { Engine.llama(ctx).estimateFit(ModelSource.file(f.absolutePath)) {
            devicePolicy = com.suhel.llamabro.DevicePolicy.Only(kind)
            contextSize = com.suhel.llamabro.ContextSize.UpTo(contextTokens)
            ramCacheMib = 0
            checkpointsPerSlot = 0
            memoryReserveMib = 128
            memoryCheck = com.suhel.llamabro.MemoryCheck.Warn
            batchSize = 512
            microBatchSize = 512
            parallelSlots = 1
            threads = 6
            speculative = com.suhel.llamabro.Speculative.Off
        } }
        fit.onSuccess { estimate ->
            p.put("estimateFit", JSONObject().put("fits", estimate.fits).put("contextTokens", estimate.contextTokens)
                .put("bytesAtMinimum", estimate.bytesAtMinimum).put("bytesAtCeiling", estimate.bytesAtCeiling))
            log("estimateFit $kind: fits=${estimate.fits}, context=${estimate.contextTokens}, minimum=${estimate.bytesAtMinimum}, ceiling=${estimate.bytesAtCeiling}")
        }.onFailure {
            p.put("estimateFitError", "${it.javaClass.simpleName}: ${it.message}")
            log("estimateFit $kind unavailable: ${it.javaClass.simpleName}: ${it.message}")
        }
        val budget = runCatching { Engine.llama(ctx).memoryBudgetBytes {
            devicePolicy = com.suhel.llamabro.DevicePolicy.Only(kind)
            contextSize = com.suhel.llamabro.ContextSize.UpTo(contextTokens)
            ramCacheMib = 0
            checkpointsPerSlot = 0
            memoryReserveMib = 128
            memoryCheck = com.suhel.llamabro.MemoryCheck.Warn
            batchSize = 512
            microBatchSize = 512
            parallelSlots = 1
            threads = 6
            speculative = com.suhel.llamabro.Speculative.Off
        } }
        budget.onSuccess {
            p.put("memoryBudgetBytes", it)
            log("memoryBudget $kind: $it bytes")
        }.onFailure {
            p.put("memoryBudgetError", "${it.javaClass.simpleName}: ${it.message}")
            log("memoryBudget $kind unavailable: ${it.javaClass.simpleName}: ${it.message}")
        }
        persistEvidence()
        return p
    }

    suspend fun probeDeep(ctx: Context, spec: Models.Spec, kind: DeviceKind, log: (String) -> Unit, contextTokens: Int = 4096): JSONObject {
        val out = JSONObject().put("crashed", false).put("requestedContextTokens", contextTokens)
        try {
            out.put("preLoadEvidence", preLoadEvidence(ctx, spec, kind, log, contextTokens))
            Breadcrumbs.mark(ctx, "deep:$kind:load")
            val m = Engine.loadBrain(ctx, spec, kind, contextTokens)
            Breadcrumbs.mark(ctx, "deep:$kind:sustained")
            log("== Sustained decode (256 tokens, v7 cap) ==")
            val chat1 = m.conversation { defaults { reasoning { enableThinking = false } } }
            val sustained = Engine.streamSend(chat1, "Write a long, detailed story about a lighthouse keeper, a storm, and a dog. Keep going with rich detail for many paragraphs.", maxTokens = 256, temperature = 0f)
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
                val r = Engine.streamSend(chat, promptText, maxTokens = 128, temperature = 0f)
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

    private fun savePartial(ctx: Context, kind: DeviceKind, entry: JSONObject) {
        runCatching {
            val f = File(ctx.filesDir, "probe-partial-${kind.name}.json")
            val temp = File(f.parentFile, f.name + ".tmp")
            temp.writeText(entry.toString()); if (!temp.renameTo(f)) { f.delete(); temp.renameTo(f) }
        }
    }

    private suspend fun runProbe(ctx: Context, phase: String, kind: DeviceKind, spec: Models.Spec, log: (String) -> Unit, contextTokens: Int = 4096): JSONObject {
        val stamp = System.currentTimeMillis()
        val resultName = "probe-$phase-${kind.name}-$stamp.json"
        val logName = "probe-$phase-${kind.name}-$stamp.log"
        val resultFile = File(ctx.filesDir, resultName); val logFile = File(ctx.filesDir, logName)
        resultFile.delete(); logFile.delete()
        File(ctx.filesDir, "probe-evidence-${kind.name}-${spec.id}.json").delete()
        File(ctx.filesDir, "probe-partial-${kind.name}.json").delete()
        val appCtx = ctx.applicationContext
        val died = AtomicBoolean(false)
        val conn = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
                runCatching { service?.linkToDeath({ died.set(true) }, 0) }
                val data = Parcel.obtain()
                try {
                    data.writeString(phase); data.writeString(kind.name); data.writeString(spec.id)
                    data.writeString(resultName); data.writeString(logName)
                    data.writeInt(contextTokens)
                    service?.transact(1, data, null, IBinder.FLAG_ONEWAY)
                } catch (_: Exception) { died.set(true) } finally { data.recycle() }
            }
            override fun onServiceDisconnected(name: ComponentName?) { died.set(true) }
            override fun onBindingDied(name: ComponentName?) { died.set(true) }
        }
        runCatching { appCtx.startService(Intent(appCtx, ProbeService::class.java)) }
        val bound = runCatching { appCtx.bindService(Intent(appCtx, ProbeService::class.java), conn, Context.BIND_AUTO_CREATE) }.getOrDefault(false)
        fun crash(stage: String): JSONObject {
            val tail = Breadcrumbs.tail(ctx)
            ctx.getSharedPreferences("spike", Context.MODE_PRIVATE).edit().putString("lastCrashStage", stage)
                .putString("lastCrashBreadcrumbs", tail.joinToString("\n")).commit()
            val sanity = if (phase == "control-embedder")
                "FAIL: embedder CPU control crashed at stage $stage (contained in probe process)"
            else BreadcrumbLogic.crashSanityText(kind.name, stage)
            log(sanity)
            val partial = runCatching { JSONObject(File(ctx.filesDir, "probe-partial-${kind.name}.json").readText()) }.getOrNull()
            val entry = JSONObject().put("requestedBackend", kind.name).put("requestedContextTokens", contextTokens).put("control", if (phase == "control-embedder") "embedder-cpu" else JSONObject.NULL).put("crashed", true)
                .put("crashStage", stage).put("sanity", sanity).put("breadcrumbs", JSONArray(tail))
                .put("preLoadEvidence", runCatching { JSONObject(File(ctx.filesDir, "probe-evidence-${kind.name}-${spec.id}.json").readText()) }.getOrNull() ?: JSONObject())
                .put("nativeLogTail", JSONArray(NativeLog.tail(ctx)))
            // v8: sanity evidence from the probe partial survives a later
            // stage timeout (e.g. cpu-decode), so no retry/re-run follows.
            if (partial != null) {
                if (partial.has("sanityChecks")) entry.put("sanityChecks", partial.get("sanityChecks"))
                entry.put("sanityPassed", partial.optBoolean("sanityPassed") || partial.optString("sanity") == "PASS")
                if (partial.has("cpuDecodeTokPerSec")) entry.put("decodeTokPerSec", r.timings?.predictedPerSecond ?: -1.0)
                    .put("decodePromptTokens", r.timings?.promptTokens ?: JSONObject.NULL)
                    .put("decodePromptPerSecond", r.timings?.promptPerSecond ?: JSONObject.NULL)
                    .put("cpuDecodeTokPerSec", partial.get("cpuDecodeTokPerSec"))
            }
            return entry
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
            // Main-side stage watchdog backstop (v7): if the probe's own
            // watchdog failed, enforce the stage limit here, kill the probe
            // process, record stage + elapsed, and continue the ladder.
            val state = Breadcrumbs.readState(ctx)
            if (state != null && StageLimits.timedOut(state.second, state.third, System.currentTimeMillis() - 45_000)) {
                val stage = state.second; val elapsed = System.currentTimeMillis() - state.third
                log("Stage watchdog: $phase/$kind stage $stage exceeded limit ${StageLimits.limitMs(stage)} ms (elapsed $elapsed ms); killing probe, continuing ladder.")
                cleanup()
                runCatching { appCtx.stopService(Intent(appCtx, ProbeService::class.java)) }
                runCatching { ctx.getSystemService(android.app.ActivityManager::class.java)?.killBackgroundProcesses(ctx.packageName) }
                val entry = crash(stage)
                entry.put("timedOut", true).put("stageElapsedMs", elapsed).put("stageLimitMs", StageLimits.limitMs(stage))
                    .put("sanity", "FAIL: $kind stage $stage timed out after $elapsed ms (limit ${StageLimits.limitMs(stage)} ms); probe killed by main watchdog, ladder continues, no fallback used for $kind")
                return entry
            }
            if (resultFile.exists()) {
                val parsed = runCatching { JSONObject(resultFile.readText()) }.getOrNull()
                if (parsed != null) { forwardLogs(); cleanup(); parsed.put("nativeLogTail", JSONArray(NativeLog.tail(ctx))); logFile.delete(); resultFile.delete(); return parsed }
            }
            if (died.get()) {
                repeat(5) {
                    delay(200)
                    if (resultFile.exists()) {
                        val parsed = runCatching { JSONObject(resultFile.readText()) }.getOrNull()
                        if (parsed != null) { forwardLogs(); cleanup(); parsed.put("nativeLogTail", JSONArray(NativeLog.tail(ctx))); logFile.delete(); resultFile.delete(); return parsed }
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

    private fun memAvailable(): String? = runCatching {
        File("/proc/meminfo").readLines().firstOrNull { it.startsWith("MemAvailable:") }?.trim()
    }.getOrNull()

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
