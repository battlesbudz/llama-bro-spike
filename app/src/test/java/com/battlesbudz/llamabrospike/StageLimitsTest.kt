package com.battlesbudz.llamabrospike
import org.junit.Assert.*
import org.junit.Test
class StageLimitsTest {
    @Test fun decodeStageTimesOut() {
        assertTrue(StageLimits.timedOut("backend:Cpu:cpu-decode", 0, 180_001))
        assertEquals(90_000L, StageLimits.limitMs("backend:Gpu:sanity:0"))
        assertFalse(StageLimits.timedOut("backend:Cpu:cpu-decode", 0, 60_000))
    }
    @Test fun downloadsNeverTimeOut() {
        assertFalse(StageLimits.timedOut("download:qwen", 0, Long.MAX_VALUE / 2))
    }
    @Test fun everyStageHasLimit() {
        for (s in listOf("backend:Gpu:load","backend:Npu:sanity:1","deep:Cpu:sustained","deep:Cpu:ttft","deep:Cpu:tool:3","ears-asr","control:embedder-load"))
            assertTrue(s, StageLimits.limitMs(s) in 1..600_000)
    }
}
