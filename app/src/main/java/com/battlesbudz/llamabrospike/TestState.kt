package com.battlesbudz.llamabrospike

import android.content.Context
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream

/**
 * v10: the whole test run lives in TestService (foreground service), not in
 * the activity. This is the persisted state both sides share, so leaving the
 * app, activity recreation, or process death never loses where the run is:
 * returning to the app shows live progress or the finished result, and the
 * partial export is built from what is on disk, not activity memory.
 */
data class TestRunState(
    val running: Boolean = false,
    val awaitingEars: Boolean = false,
    val stage: String = "idle",
    val detail: String = "",
    val pct: Int = 0,
    val startedMs: Long = 0,
    val updatedMs: Long = 0,
    val finishedMs: Long = 0,
    val outcome: String = "", // "", "done", "stopped", "failed", "interrupted"
)

object TestStateLogic {
    /** A running state whose heartbeat stopped is a dead service/process. */
    fun isStale(state: TestRunState, nowMs: Long, staleAfterMs: Long = 20_000): Boolean =
        state.running && state.updatedMs > 0 && nowMs - state.updatedMs > staleAfterMs

    fun downloadPct(done: Long, total: Long): Int =
        if (total <= 0) 0 else ((done * 100) / total).toInt().coerceIn(0, 100)

    fun overallPct(from: Int, to: Int, done: Long, total: Long): Int =
        if (total <= 0) from else (from + (to - from) * done / total).toInt().coerceIn(0, 100)
}

object TestState {
    private const val PREFS = "spike"
    private val lock = Any()

    fun read(ctx: Context): TestRunState {
        val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return TestRunState(
            running = p.getBoolean("testRunning", false),
            awaitingEars = p.getBoolean("testAwaitingEars", false),
            stage = p.getString("testStage", "idle") ?: "idle",
            detail = p.getString("testDetail", "") ?: "",
            pct = p.getInt("testPct", 0),
            startedMs = p.getLong("testStartedMs", 0),
            updatedMs = p.getLong("testUpdatedMs", 0),
            finishedMs = p.getLong("testFinishedMs", 0),
            outcome = p.getString("testOutcome", "") ?: "",
        )
    }

    fun write(ctx: Context, state: TestRunState) = synchronized(lock) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putBoolean("testRunning", state.running)
            .putBoolean("testAwaitingEars", state.awaitingEars)
            .putString("testStage", state.stage)
            .putString("testDetail", state.detail)
            .putInt("testPct", state.pct.coerceIn(0, 100))
            .putLong("testStartedMs", state.startedMs)
            .putLong("testUpdatedMs", state.updatedMs)
            .putLong("testFinishedMs", state.finishedMs)
            .putString("testOutcome", state.outcome)
            .commit()
        Unit
    }

    /** Update progress + heartbeat in one committed write. */
    fun progress(ctx: Context, stage: String, detail: String, pct: Int, awaitingEars: Boolean = false) {
        val cur = read(ctx)
        write(ctx, cur.copy(
            running = true, awaitingEars = awaitingEars, stage = stage,
            detail = detail, pct = pct, updatedMs = System.currentTimeMillis(),
        ))
    }

    fun heartbeat(ctx: Context) {
        val cur = read(ctx)
        if (cur.running) write(ctx, cur.copy(updatedMs = System.currentTimeMillis()))
    }
}

/** Append-only test log on disk; the activity renders its tail, the service writes it. */
object TestLog {
    private val lock = Any()
    private fun file(ctx: Context) = File(ctx.filesDir, "test-log.txt")

    fun clear(ctx: Context) = synchronized(lock) { runCatching { file(ctx).writeText("") }; Unit }

    fun append(ctx: Context, line: String) = synchronized(lock) {
        runCatching {
            FileOutputStream(file(ctx), true).use { out ->
                out.write("$line\n".toByteArray(Charsets.UTF_8)); out.flush(); out.fd.sync()
            }
        }
        Unit
    }

    fun tail(ctx: Context, maxChars: Int = 12_000): String = runCatching {
        file(ctx).takeIf { it.exists() }?.readText()?.takeLast(maxChars) ?: ""
    }.getOrDefault("")

    fun length(ctx: Context): Long = runCatching { file(ctx).length() }.getOrDefault(0)
}

/**
 * Result export built entirely from persisted state (v10), so Send result
 * works mid-run, after leaving and returning, and after process death.
 */
object ResultExport {
    private const val PREFS = "spike"

    // v12 root-cause fix: main diagnostics lived ONLY in SharedPreferences
    // (multi-MB JSON; commit can silently fail / be cleared), and the export
    // never included last-result.json or probe-*.json result files, so a
    // completed run exported as "not run" + partials. Diagnostics now also
    // persist as files, clearing archives instead of destroying, and the
    // export dumps EVERY saved file + prefs verbatim.
    private fun writeFile(ctx: Context, name: String, text: String) {
        runCatching {
            val f = File(ctx.filesDir, name); val temp = File(ctx.filesDir, "$name.tmp")
            FileOutputStream(temp).use { out ->
                out.write(text.toByteArray(Charsets.UTF_8)); out.flush(); out.fd.sync()
            }
            if (!temp.renameTo(f)) { f.delete(); temp.renameTo(f) }
        }
    }

    fun saveDiag(ctx: Context, diag: JSONObject) {
        writeFile(ctx, "diag-latest.json", diag.toString())
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString("lastDiagJson", diag.toString()).commit()
    }

    fun saveAsr(ctx: Context, asr: JSONObject) {
        writeFile(ctx, "asr-latest.json", asr.toString())
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString("lastAsrJson", asr.toString()).commit()
    }

    fun clearRunResults(ctx: Context) {
        // Archive, never destroy: a new run must not erase the last result
        // before Battles has exported it.
        val stamp = System.currentTimeMillis()
        listOf("diag-latest.json", "asr-latest.json", "last-result.json").forEach { name ->
            runCatching {
                val f = File(ctx.filesDir, name)
                if (f.exists()) f.copyTo(File(ctx.filesDir, "archive-$stamp-$name"), overwrite = true)
            }
        }
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .remove("lastDiagJson").remove("lastAsrJson").commit()
    }

    fun build(ctx: Context): JSONObject {
        val prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val state = TestState.read(ctx)
        val diag = prefs.getString("lastDiagJson", null)
            ?.let { runCatching { JSONObject(it) }.getOrNull() }
            ?: runCatching { JSONObject(File(ctx.filesDir, "diag-latest.json").readText()) }.getOrNull()
        val asr = prefs.getString("lastAsrJson", null)
            ?.let { runCatching { JSONObject(it) }.getOrNull() }
            ?: runCatching { JSONObject(File(ctx.filesDir, "asr-latest.json").readText()) }.getOrNull()
        val root = JSONObject()
        root.put("spike", "llama-bro-spike v12 one-button")
        root.put("exportedAtMs", System.currentTimeMillis())
        root.put("killCriteria", org.json.JSONArray(Diagnostics.KILL_CRITERIA))
        root.put("brainDiagnostics", diag ?: JSONObject().put("status", "not run"))
        root.put("asrCheck", asr ?: JSONObject().put("status", "not run"))
        root.put("earsModel", Ears.LABEL)
        root.put("voxnexusTested", asr != null)
        root.put("battery", Diagnostics.batteryReport(ctx))
        root.put("nativeLogTail", org.json.JSONArray(NativeLog.tail(ctx)))
        root.put("transcriptCount", Store.all(ctx).size)
        root.put("breadcrumbs", org.json.JSONArray(Breadcrumbs.tail(ctx)))
        root.put("partial", state.running || diag == null)
        root.put("testRunning", state.running)
        root.put("testState", JSONObject()
            .put("running", state.running).put("awaitingEars", state.awaitingEars)
            .put("stage", state.stage).put("detail", state.detail).put("pct", state.pct)
            .put("startedMs", state.startedMs).put("updatedMs", state.updatedMs)
            .put("finishedMs", state.finishedMs).put("outcome", state.outcome)
            .put("serviceAliveInProcess", TestService.isRunningInProcess))
        Breadcrumbs.readState(ctx)?.let {
            root.put("runState", JSONObject().put("state", it.first).put("stage", it.second).put("stageStartMs", it.third))
        }
        root.put("logTail", TestLog.tail(ctx, 8_000))
        val partials = JSONObject()
        ctx.filesDir.listFiles()?.filter { it.name.startsWith("probe-partial-") || it.name.startsWith("probe-evidence-") }
            ?.forEach { f -> runCatching { partials.put(f.name, JSONObject(f.readText())) } }
        root.put("partialProbeFiles", partials)
        prefs.getString("lastCrashStage", null)?.let { root.put("lastCrashStage", it) }
        prefs.getString("lastCrashBreadcrumbs", null)?.let { root.put("lastCrashBreadcrumbs", it) }
        // v12: EVERYTHING saved, verbatim — all JSON/log/txt files in
        // filesDir (probe results, partials, evidence, last-result,
        // diag/asr, archives, breadcrumbs, native log, test log) and all
        // prefs. Nothing on disk is left out of the export again.
        val allFiles = JSONObject()
        ctx.filesDir.listFiles()
            ?.filter { it.isFile && it.length() in 1..20_000_000 &&
                (it.name.endsWith(".json") || it.name.endsWith(".log") || it.name.endsWith(".txt")) }
            ?.sortedBy { it.name }
            ?.forEach { f ->
                runCatching {
                    val text = f.readText()
                    allFiles.put(f.name, runCatching { JSONObject(text) }.getOrElse { text })
                }
            }
        root.put("allSavedFiles", allFiles)
        val allPrefs = JSONObject()
        prefs.all.forEach { (k, v) ->
            if (k != "hfToken") allPrefs.put(k, when (v) {
                is String -> runCatching { JSONObject(v) }.getOrElse { v }
                else -> v.toString()
            })
        }
        root.put("allPrefs", allPrefs)
        root.put("testLogFull", TestLog.tail(ctx, 200_000))
        return root
    }

    fun autosave(ctx: Context) {
        runCatching {
            val json = build(ctx)
            ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putString("lastResultJson", json.toString()).commit()
            val f = File(ctx.filesDir, "last-result.json")
            val temp = File(ctx.filesDir, "last-result.json.tmp")
            FileOutputStream(temp).use { out ->
                out.write(json.toString(2).toByteArray(Charsets.UTF_8)); out.flush(); out.fd.sync()
            }
            if (!temp.renameTo(f)) { f.delete(); temp.renameTo(f) }
        }
    }
}
