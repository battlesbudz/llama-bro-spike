package com.battlesbudz.llamabrospike

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TestStateLogicTest {
    @Test fun staleOnlyWhenRunningAndHeartbeatOld() {
        val running = TestRunState(running = true, updatedMs = 1_000)
        assertFalse(TestStateLogic.isStale(running, nowMs = 10_000))
        assertTrue(TestStateLogic.isStale(running, nowMs = 30_000))
        assertFalse(TestStateLogic.isStale(running.copy(running = false), nowMs = 999_000))
        assertFalse(TestStateLogic.isStale(TestRunState(running = true, updatedMs = 0), nowMs = 999_000))
    }

    @Test fun downloadPct() {
        assertEquals(0, TestStateLogic.downloadPct(0, 100))
        assertEquals(42, TestStateLogic.downloadPct(42, 100))
        assertEquals(100, TestStateLogic.downloadPct(150, 100))
        assertEquals(0, TestStateLogic.downloadPct(10, -1))
    }

    @Test fun overallPctMapsIntoStageBand() {
        assertEquals(30, TestStateLogic.overallPct(30, 55, 0, 100))
        assertEquals(42, TestStateLogic.overallPct(30, 55, 50, 100))
        assertEquals(55, TestStateLogic.overallPct(30, 55, 100, 100))
        assertEquals(30, TestStateLogic.overallPct(30, 55, 10, -1))
    }
}

class DownloadLogicTest {
    @Test fun partActions() {
        assertEquals(DownloadLogic.PartAction.FRESH, DownloadLogic.partAction(0, 100))
        assertEquals(DownloadLogic.PartAction.RESUME, DownloadLogic.partAction(40, 100))
        assertEquals(DownloadLogic.PartAction.VERIFY_COMPLETE, DownloadLogic.partAction(100, 100))
        assertEquals(DownloadLogic.PartAction.DISCARD_OVERSIZE, DownloadLogic.partAction(101, 100))
        assertEquals(DownloadLogic.PartAction.RESUME, DownloadLogic.partAction(40, null))
    }

    @Test fun parseContentRange() {
        assertEquals(40L to 100L, DownloadLogic.parseContentRange("bytes 40-99/100"))
        assertEquals(40L to null, DownloadLogic.parseContentRange("bytes 40-99/*"))
        assertNull(DownloadLogic.parseContentRange(null))
        assertNull(DownloadLogic.parseContentRange("garbage"))
    }
}
