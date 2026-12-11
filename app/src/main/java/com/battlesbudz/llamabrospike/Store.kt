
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
    data class Spec(val id: String, val label: String, val fileName: String, val url: String, val approxGb: String)
    val QWEN = Spec("qwen", "Qwen3.5-4B Q4_K_M (primary brain)", "Qwen3.5-4B-Q4_K_M.gguf",
        "https://huggingface.co/unsloth/Qwen3.5-4B-GGUF/resolve/main/Qwen3.5-4B-Q4_K_M.gguf", "2.7 GB")
    val GEMMA = Spec("gemma", "Gemma 3n E2B Q4_K_M (comparison arm)", "gemma-3n-E2B-it-Q4_K_M.gguf",
        "https://huggingface.co/unsloth/gemma-3n-E2B-it-GGUF/resolve/main/gemma-3n-E2B-it-Q4_K_M.gguf", "3.0 GB")
    val EMBED = Spec("embed", "bge-small-en-v1.5 q8_0 (memory embeddings)", "bge-small-en-v1.5-q8_0.gguf",
        "https://huggingface.co/CompendiumLabs/bge-small-en-v1.5-gguf/resolve/main/bge-small-en-v1.5-q8_0.gguf", "37 MB")
    val ALL = listOf(QWEN, GEMMA, EMBED)
    fun file(ctx: Context, spec: Spec) = File(Store.modelsDir(ctx), spec.fileName)
    fun installed(ctx: Context, spec: Spec): Boolean = file(ctx, spec).let { it.exists() && it.length() > 1_000_000 }
}
