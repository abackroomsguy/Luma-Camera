package dev.a55.lens

/** Host-only interlock regressions. Simulated time; no Android/camera APIs. */
private class FlashFixture {
    var now = 0L
    val interlock = FlashSafetyInterlock({ now })

    fun enableManual() {
        interlock.setAutomatedTest(false)
        check(interlock.request(true, true, true) == TorchDecision.ALLOWED)
        check(interlock.isOn)
    }
}

private fun rejectedRequestsRevokeExistingPermission() {
    for (noFlash in listOf(false, true)) {
        val f = FlashFixture()
        f.enableManual()
        f.now = 200L
        val denied = f.interlock.request(true, userInitiated = noFlash, flashAvailable = !noFlash)
        check(denied == if (noFlash) TorchDecision.DENIED_NO_FLASH else TorchDecision.DENIED_NOT_USER_INITIATED)
        check(!f.interlock.isOn) { "Denied request retained a previous torch permit" }
        check(f.interlock.request(true, true, true) == TorchDecision.ALLOWED) {
            "A denied request must not impose a cooldown"
        }
    }
}

private fun manualTorchStaysOnUntilTurnedOff() {
    val f = FlashFixture()
    f.enableManual()
    for (time in listOf(100L, 500L, 999L, 1_000_000L)) {
        f.now = time
        check(f.interlock.request(true, true, true) == TorchDecision.ALLOWED)
        check(f.interlock.isOn) { "Torch was disabled without a user or safety action" }
    }
    check(f.interlock.request(false, true, true) == TorchDecision.ALLOWED)
    check(!f.interlock.isOn)
    check(f.interlock.request(true, true, true) == TorchDecision.ALLOWED)
    check(f.interlock.isOn)
}

private fun policyChangesNeverRestoreTorchAutomatically() {
    for (mode in 0..2) {
        val f = FlashFixture()
        f.enableManual()
        f.now = 100L
        when (mode) {
            0 -> f.interlock.setAutomatedTest(true)
            1 -> f.interlock.setThermalStatus(FlashSafetyInterlock.THERMAL_SEVERE)
            else -> f.interlock.setEnabled(false)
        }
        check(!f.interlock.isOn)
        check(f.interlock.request(true, true, true) != TorchDecision.ALLOWED)
        when (mode) {
            0 -> f.interlock.setAutomatedTest(false)
            1 -> f.interlock.setThermalStatus(0)
            else -> f.interlock.setEnabled(true)
        }
        check(!f.interlock.isOn) { "Clearing a restriction restored torch without a new request" }
        check(f.interlock.request(true, true, true) == TorchDecision.ALLOWED) {
            "Clearing a restriction must allow an explicit new request immediately"
        }
        check(f.interlock.isOn)
        f.interlock.forceOff("test teardown")
    }
}

private fun offAndForceOffAreImmediateAndFailClosed() {
    val f = FlashFixture()
    check(f.interlock.request(false, false, false) == TorchDecision.ALLOWED)
    check(f.interlock.request(true, true, true) == TorchDecision.DENIED_AUTOMATED_TEST)
    f.enableManual()
    f.now = 100L
    f.interlock.forceOff("test cancellation")
    check(f.interlock.request(true, true, true) == TorchDecision.ALLOWED) {
        "A forced-off torch must be immediately re-enableable without a cooldown"
    }
    f.interlock.forceOff("test teardown")
    check(!f.interlock.isOn)
    check(!f.interlock.allowCaptureFlash)
}

fun main() {
    rejectedRequestsRevokeExistingPermission()
    manualTorchStaysOnUntilTurnedOff()
    policyChangesNeverRestoreTorchAutomatically()
    offAndForceOffAreImmediateAndFailClosed()
    println("PASS flash interlock: denied requests revoke permits; manual torch has no cooldown or timer; policy changes fail closed; unconditional off")
}
