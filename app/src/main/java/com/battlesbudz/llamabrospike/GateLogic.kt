package com.battlesbudz.llamabrospike

/** Pure gate state and token parsing so the recovery flow can be tested on the JVM. */
enum class GateStep { NOT_STARTED, LICENSE, TOKEN, COMPLETE }

data class GateState(
    val started: Boolean = false,
    val licenseAccepted: Boolean = false,
    val step: GateStep = GateStep.NOT_STARTED,
    val awaitingToken: Boolean = false,
)

sealed class GateEvent {
    object LicensePageOpened : GateEvent()
    object ReturnedFromLicense : GateEvent()
    object LicenseConfirmedManually : GateEvent()
    object TokenPageOpened : GateEvent()
    object TokenCaptured : GateEvent()
    object TokenRefused : GateEvent()
    object RunTestPressed : GateEvent()
    object EarsInstalled : GateEvent()
}

sealed class TokenResult {
    data class Valid(val token: String) : TokenResult()
    data class Invalid(val reason: String) : TokenResult()
}

object GateLogic {
    private val tokenPattern = Regex("hf_[A-Za-z0-9_-]{10,}")

    fun restore(started: Boolean, licenseAccepted: Boolean, stepCode: Int, awaitingToken: Boolean): GateState =
        GateState(
            started = started,
            licenseAccepted = licenseAccepted,
            step = when (stepCode) {
                1 -> GateStep.LICENSE
                2 -> GateStep.TOKEN
                3 -> GateStep.COMPLETE
                else -> GateStep.NOT_STARTED
            },
            awaitingToken = awaitingToken,
        )

    fun stepCode(state: GateState): Int = when (state.step) {
        GateStep.NOT_STARTED -> 0
        GateStep.LICENSE -> 1
        GateStep.TOKEN -> 2
        GateStep.COMPLETE -> 3
    }

    fun tokenFromText(raw: String): TokenResult {
        val cleaned = raw.trim().trim('"', '\'', '`').trim()
        val token = tokenPattern.find(cleaned)?.value
        return if (token != null) TokenResult.Valid(token)
        else TokenResult.Invalid("That did not contain an hf_ token — copy it again or paste it below")
    }

    fun transition(current: GateState, event: GateEvent): GateState = when (event) {
        GateEvent.LicensePageOpened -> current.copy(started = true, step = GateStep.LICENSE, awaitingToken = false)
        GateEvent.ReturnedFromLicense, GateEvent.LicenseConfirmedManually ->
            current.copy(started = true, licenseAccepted = true, step = GateStep.TOKEN, awaitingToken = false)
        GateEvent.TokenPageOpened -> current.copy(started = true, step = GateStep.TOKEN, awaitingToken = true)
        GateEvent.TokenCaptured -> current.copy(started = true, step = GateStep.COMPLETE, awaitingToken = false)
        GateEvent.TokenRefused -> current.copy(started = true, step = GateStep.TOKEN, awaitingToken = false)
        GateEvent.RunTestPressed -> current.copy(
            started = true,
            step = if (current.licenseAccepted) GateStep.TOKEN else GateStep.LICENSE,
        )
        GateEvent.EarsInstalled -> current.copy(started = true, step = GateStep.COMPLETE, awaitingToken = false)
    }
}
