package com.battlesbudz.llamabrospike

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LadderLogicTest {
    @Test fun orderIsGpuNpuCpuLast() {
        assertEquals(listOf("Gpu", "Npu", "Cpu"), LadderLogic.ORDER)
    }
    @Test fun cpuOnlyWhenGpuAndNpuFail() {
        assertTrue(LadderLogic.cpuNeeded(emptySet()))
        assertFalse(LadderLogic.cpuNeeded(setOf("Gpu")))
        assertFalse(LadderLogic.cpuNeeded(setOf("Npu")))
        assertFalse(LadderLogic.cpuNeeded(setOf("Gpu", "Npu")))
    }
    @Test fun noRetryOnceSanityRan() {
        // v7 case: sanity PASS, cpu-decode timed out (crashed=true).
        assertFalse(LadderLogic.shouldRetry(crashed = true, loadFailure = false, sanityDone = true))
        // Wrong-output sanity fail: context retry cannot fix it.
        assertFalse(LadderLogic.shouldRetry(crashed = false, loadFailure = false, sanityDone = true))
    }
    @Test fun retryOnlyPreSanityCrashOrLoadFailure() {
        assertTrue(LadderLogic.shouldRetry(crashed = true, loadFailure = false, sanityDone = false))
        assertTrue(LadderLogic.shouldRetry(crashed = false, loadFailure = true, sanityDone = false))
        assertFalse(LadderLogic.shouldRetry(crashed = false, loadFailure = false, sanityDone = false))
    }
}
