package com.battlesbudz.llamabrospike

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GateLogicTest {
    @Test fun extractsCleanToken() {
        assertEquals(TokenResult.Valid("hf_abcdefghij"), GateLogic.tokenFromText("hf_abcdefghij"))
    }

    @Test fun trimsWhitespaceAndNewlines() {
        assertEquals(TokenResult.Valid("hf_abcdefghij"), GateLogic.tokenFromText(" \n hf_abcdefghij \r\n"))
    }

    @Test fun extractsTokenEmbeddedInText() {
        assertEquals(TokenResult.Valid("hf_abcdefghij_123"), GateLogic.tokenFromText("Token: hf_abcdefghij_123 copied"))
    }

    @Test fun trimsQuotes() {
        assertEquals(TokenResult.Valid("hf_abcdefghij"), GateLogic.tokenFromText("\"hf_abcdefghij\""))
    }

    @Test fun rejectsTooShortTokenWithReason() {
        val result = GateLogic.tokenFromText("hf_abc")
        assertTrue(result is TokenResult.Invalid)
        assertTrue((result as TokenResult.Invalid).reason.contains("That did not contain an hf_ token"))
    }

    @Test fun rejectsTextWithoutPrefixWithReason() {
        val result = GateLogic.tokenFromText("abcdefghij123")
        assertTrue(result is TokenResult.Invalid)
        assertTrue((result as TokenResult.Invalid).reason.contains("paste it below"))
    }

    @Test fun licenseReturnAdvancesAndRunDoesNotRegress() {
        val license = GateLogic.transition(GateState(), GateEvent.LicensePageOpened)
        val returned = GateLogic.transition(license, GateEvent.ReturnedFromLicense)
        assertEquals(GateStep.TOKEN, returned.step)
        assertTrue(returned.licenseAccepted)
        assertEquals(returned, GateLogic.transition(returned, GateEvent.RunTestPressed))
    }

    @Test fun runFromCompleteWithAcceptedLicenseReturnsToTokenStep() {
        val complete = GateState(started = true, licenseAccepted = true, step = GateStep.COMPLETE)
        assertEquals(GateStep.TOKEN, GateLogic.transition(complete, GateEvent.RunTestPressed).step)
    }

    @Test fun tokenCaptureCompletesAndClearsAwaiting() {
        val tokenStep = GateLogic.transition(GateState(true, true, GateStep.TOKEN, true), GateEvent.TokenCaptured)
        assertEquals(GateStep.COMPLETE, tokenStep.step)
        assertFalse(tokenStep.awaitingToken)
    }

    @Test fun tokenRefusalKeepsLicenseAndReturnsToTokenStep() {
        val refused = GateLogic.transition(GateState(true, true, GateStep.COMPLETE, false), GateEvent.TokenRefused)
        assertEquals(GateStep.TOKEN, refused.step)
        assertTrue(refused.licenseAccepted)
        assertFalse(refused.awaitingToken)
    }

    @Test fun persistedMidFlowStateRestoresTokenStep() {
        val stored = GateState(started = true, licenseAccepted = true, step = GateStep.TOKEN, awaitingToken = true)
        val restored = GateLogic.restore(stored.started, stored.licenseAccepted, GateLogic.stepCode(stored), stored.awaitingToken)
        assertEquals(stored, restored)
        val afterRun = GateLogic.transition(restored, GateEvent.RunTestPressed)
        assertEquals(GateStep.TOKEN, afterRun.step)
        assertTrue(afterRun.awaitingToken)
    }
}
