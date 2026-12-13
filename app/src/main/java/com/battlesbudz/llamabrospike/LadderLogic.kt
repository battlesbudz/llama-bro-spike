package com.battlesbudz.llamabrospike

/**
 * Backend ladder policy (v8). v7 ran CPU first: sanity all PASS but TTFT
 * ~22 s and decode glacial (35 chars in 164 s), stage-timeout fired, then a
 * wasteful context-2048 CPU retry repeated sanity. CPU verdict is settled
 * (correct, ~100x too slow), so GPU/NPU go first and CPU runs last, only
 * if both fail. A context retry never happens once sanity has run: passed
 * sanity needs no re-proof, and wrong output is not a context problem.
 */
object LadderLogic {
    /** Probe order: GPU, then NPU, then CPU last. */
    val ORDER = listOf("Gpu", "Npu", "Cpu")

    /** CPU is probed only when neither GPU nor NPU passed sanity. */
    fun cpuNeeded(passingKinds: Set<String>): Boolean =
        passingKinds.none { it == "Gpu" || it == "Npu" }

    /**
     * Context-2048 retry only for a crash/load failure before sanity ran.
     * Sanity already done (pass or wrong-output fail) = single attempt.
     */
    fun shouldRetry(crashed: Boolean, loadFailure: Boolean, sanityDone: Boolean): Boolean =
        !sanityDone && (crashed || loadFailure)
}
