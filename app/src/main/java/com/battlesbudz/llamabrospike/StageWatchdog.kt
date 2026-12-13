package com.battlesbudz.llamabrospike

/**
 * Per-stage hard limits (v7). v6 froze at backend:Cpu:cpu-decode: CPU load
 * took ~51 s and each 32-token sanity ~60 s on Battles's Fold 6, so the
 * 400-token CPU decode could not finish inside the old whole-probe watchdog,
 * and there was no partial-result path. Every stage now has its own limit;
 * on expiry the probe writes a timeout result and kills itself so the ladder
 * continues, and the main process enforces the same limit as a backstop.
 */
object StageLimits {
    fun limitMs(stage: String): Long = when {
        stage.startsWith("download:") -> Long.MAX_VALUE // network-bound, progress-logged
        stage.contains(":estimate") -> 90_000
        stage.contains("embedder") -> 180_000
        stage.contains(":sanity:") -> 180_000
        stage.contains(":cpu-decode") -> 180_000
        stage.contains(":sustained") -> 300_000
        stage.contains(":ttft") -> 240_000
        stage.contains(":tool:") -> 180_000
        stage.contains(":load") -> 240_000
        stage.contains("ears") -> 60_000
        else -> 240_000
    }

    fun timedOut(stage: String, stageStartMs: Long, nowMs: Long): Boolean {
        val limit = limitMs(stage)
        return limit != Long.MAX_VALUE && nowMs - stageStartMs > limit
    }
}
