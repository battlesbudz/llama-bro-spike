package com.battlesbudz.llamabrospike

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BreadcrumbLogicTest {
    @Test fun previousRunDiedOnlyForRunning() {
        assertTrue(BreadcrumbLogic.previousRunDied("running"))
        listOf("done", "idle", "crashed-reported", null).forEach { assertFalse(BreadcrumbLogic.previousRunDied(it)) }
    }

    @Test fun crashTextNamesBackendStageAndContainment() {
        val text = BreadcrumbLogic.crashSanityText("Npu", "backend:Npu:load")
        assertTrue(text.contains("Npu")); assertTrue(text.contains("backend:Npu:load")); assertTrue(text.contains("contained"))
    }

    @Test fun diedMessageIncludesStage() {
        assertTrue(BreadcrumbLogic.formatDiedMessage("backend:Npu:load").contains("backend:Npu:load"))
    }

    @Test fun parsesStateAndRejectsMalformedText() {
        assertEquals(Triple("running", "backend:Npu:load", 123L), BreadcrumbLogic.parseState("running|backend:Npu:load|123"))
        assertNull(BreadcrumbLogic.parseState("bad")); assertNull(BreadcrumbLogic.parseState(null))
    }
}
