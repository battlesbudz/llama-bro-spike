
package com.battlesbudz.llamabrospike

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** Transcript-only memory store. Audio is never written anywhere. */
object Store {
    data class Segment(val ts: Long, val text: String, val source: String, var vector: FloatArray? = null)

    private fun file(ctx: Context) = File(ctx.filesDir, "transcripts.jsonl")
    fun modelsDir(ctx: Context): File = File(ctx.filesDir, "models").apply { mkdirs() }
    fun earsDir(ctx: Context): File = File(ctx.filesDir, "ears").apply { mkdirs() }

    @Synchronized
    fun add(ctx: Context, text: String, source: String) {
        val t = text.trim(); if (t.isEmpty()) return
        val o = JSONObject().put("ts", System.currentTimeMillis()).put("text", t).put("source", source)
        file(ctx).appendText(o.toString() + "\n")
        prune(ctx)
    }

    @Synchronized
    fun all(ctx: Context): List<Segment> {
        val f = file(ctx); if (!f.exists()) return emptyList()
        val out = mutableListOf<Segment>()
        f.forEachLine { line ->
            if (line.isBlank()) return@forEachLine
            runCatching {
                val o = JSONObject(line)
                val seg = Segment(o.getLong("ts"), o.getString("text"), o.optString("source", "ambient"))
                val v = o.optJSONArray("vec")
                if (v != null) seg.vector = FloatArray(v.length()) { v.getDouble(it).toFloat() }
                out += seg
            }
        }
        return out
    }

    @Synchronized
    fun saveAll(ctx: Context, segs: List<Segment>) {
        val sb = StringBuilder()
        for (s in segs) {
            val o = JSONObject().put("ts", s.ts).put("text", s.text).put("source", s.source)
            s.vector?.let { v -> o.put("vec", JSONArray(v.map { it.toDouble() })) }
            sb.append(o.toString()).append("\n")
        }
        file(ctx).writeText(sb.toString())
    }

    @Synchronized
    fun deleteAll(ctx: Context) { file(ctx).delete() }

    fun retentionDays(ctx: Context): Int =
        ctx.getSharedPreferences("spike", Context.MODE_PRIVATE).getInt("retentionDays", 30)

    fun setRetentionDays(ctx: Context, days: Int) {
        ctx.getSharedPreferences("spike", Context.MODE_PRIVATE).edit().putInt("retentionDays", days).apply()
        prune(ctx)
    }

    @Synchronized
    fun prune(ctx: Context) {
        val days = retentionDays(ctx); if (days <= 0) return
        val cutoff = System.currentTimeMillis() - days * 86_400_000L
        val segs = all(ctx)
        val kept = segs.filter { it.ts >= cutoff }
        if (kept.size != segs.size) saveAll(ctx, kept)
    }
}

object Models {
    data class Spec(val id: String, val label: String, val fileName: String, val url: String, val approxGb: String,
                    val expectedBytes: Long, val sha256: String)
    val QWEN2B = Spec("qwen2b", "Qwen3.5-2B Q4_K_M (fallback brain)", "Qwen3.5-2B-Q4_K_M.gguf",
        "https://huggingface.co/unsloth/Qwen3.5-2B-GGUF/resolve/main/Qwen3.5-2B-Q4_K_M.gguf", "1.28 GB",
        1280835840L, "aaf42c8b7c3cab2bf3d69c355048d4a0ee9973d48f16c731c0520ee914699223")
    val QWEN = Spec("qwen", "Qwen3.5-4B Q4_K_M (primary brain)", "Qwen3.5-4B-Q4_K_M.gguf",
        "https://huggingface.co/unsloth/Qwen3.5-4B-GGUF/resolve/main/Qwen3.5-4B-Q4_K_M.gguf", "2.7 GB",
        2740937888L, "00fe7986ff5f6b463e62455821146049db6f9313603938a70800d1fb69ef11a4")
    val GEMMA = Spec("gemma", "Gemma 3n E2B Q4_K_M (comparison arm)", "gemma-3n-E2B-it-Q4_K_M.gguf",
        "https://huggingface.co/unsloth/gemma-3n-E2B-it-GGUF/resolve/main/gemma-3n-E2B-it-Q4_K_M.gguf", "3.0 GB",
        3026881888L, "189d42b4303cb1078ea8d00963f437cd6d884069b7ba2ba80b38cd09585dc415")
    val EMBED = Spec("embed", "bge-small-en-v1.5 q8_0 (memory embeddings)", "bge-small-en-v1.5-q8_0.gguf",
        "https://huggingface.co/CompendiumLabs/bge-small-en-v1.5-gguf/resolve/main/bge-small-en-v1.5-q8_0.gguf", "37 MB",
        36806944L, "ec38e8da142596baa913124ae50550de284b6916bf59577ef2f0cb9660c2f514")
    // v9 known-good control: conventional transformer arch (no Gated
    // DeltaNet/SSM recurrence), same Q4_K_M quant family, 3B class.
    // Separates model-arch failure from harness/config failure.
    val CONTROL = Spec("control25", "Qwen2.5-3B-Instruct Q4_K_M (known-good control)", "Qwen2.5-3B-Instruct-Q4_K_M.gguf",
        "https://huggingface.co/bartowski/Qwen2.5-3B-Instruct-GGUF/resolve/main/Qwen2.5-3B-Instruct-Q4_K_M.gguf", "1.93 GB",
        1929903264L, "9c9f56a391a3abbd5b89d0245bf6106081bcc3173119d4229235dd9d23253f94")
    val ALL = listOf(QWEN2B, QWEN, GEMMA, EMBED, CONTROL)
    fun file(ctx: Context, spec: Spec) = File(Store.modelsDir(ctx), spec.fileName)
    private fun verifiedKey(spec: Spec, field: String) = "verified_${spec.id}_$field"
    fun cacheVerified(ctx: Context, spec: Spec, f: File = file(ctx, spec)): Boolean {
        val p = ctx.getSharedPreferences("spike", Context.MODE_PRIVATE)
        return f.isFile && ModelIntegrity.cacheMatches(spec.expectedBytes, spec.sha256, f.length(), f.lastModified(),
            p.getLong(verifiedKey(spec, "size"), -1), p.getLong(verifiedKey(spec, "mtime"), -1),
            p.getString(verifiedKey(spec, "sha256"), null))
    }
    fun rememberVerified(ctx: Context, spec: Spec, f: File = file(ctx, spec)) {
        ctx.getSharedPreferences("spike", Context.MODE_PRIVATE).edit()
            .putLong(verifiedKey(spec, "size"), f.length()).putLong(verifiedKey(spec, "mtime"), f.lastModified())
            .putString(verifiedKey(spec, "sha256"), spec.sha256).commit()
    }
    fun clearVerified(ctx: Context, spec: Spec) {
        ctx.getSharedPreferences("spike", Context.MODE_PRIVATE).edit()
            .remove(verifiedKey(spec, "size")).remove(verifiedKey(spec, "mtime")).remove(verifiedKey(spec, "sha256")).commit()
    }
    fun installed(ctx: Context, spec: Spec): Boolean = cacheVerified(ctx, spec)
}
