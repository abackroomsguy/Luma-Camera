package dev.a55.lens

/** Host-only interlock regressions. Simulated time; no Android/camera APIs. */
private class FlashFixture {
    var now = 0L
    val interlock = FlashSafetyInterlock({ now }, maxContinuousOnMs = 1_000L, cooldownMs = 500L)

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
        check(f.interlock.request(true, true, true) == TorchDecision.DENIED_COOLDOWN)
        f.now = 699L
        check(f.interlock.request(true, true, true) == TorchDecision.DENIED_COOLDOWN)
        f.now = 700L
        check(f.interlock.request(true, true, true) == TorchDecision.ALLOWED)
    }
}

private fun repeatedEnableCannotExtendContinuousLimit() {
    val f = FlashFixture()
    f.enableManual()
    for (time in listOf(100L, 500L, 999L)) {
        f.now = time
        check(f.interlock.request(true, true, true) == TorchDecision.ALLOWED)
        check(!f.interlock.tick())
    }
    f.now = 1_000L
    check(f.interlock.tick()) { "Repeated enable requests extended the original timeout" }
    check(!f.interlock.isOn)
    check(f.interlock.request(true, true, true) == TorchDecision.DENIED_COOLDOWN)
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
        check(f.interlock.request(true, true, true) == TorchDecision.DENIED_COOLDOWN)
        f.now = 600L
        check(!f.interlock.isOn)
        check(f.interlock.request(true, true, true) == TorchDecision.ALLOWED)
    }
}

private fun offAlwaysAllowedAndDoesNotProlongCooldown() {
    val f = FlashFixture()
    check(f.interlock.request(false, false, false) == TorchDecision.ALLOWED)
    check(f.interlock.request(true, true, true) == TorchDecision.DENIED_AUTOMATED_TEST)
    f.enableManual()
    f.now = 100L
    f.interlock.forceOff("test cancellation")
    f.now = 500L
    check(f.interlock.request(false, false, false) == TorchDecision.ALLOWED)
    f.interlock.forceOff("test teardown")
    f.now = 600L
    check(f.interlock.request(true, true, true) == TorchDecision.ALLOWED)
    check(!f.interlock.allowCaptureFlash)
}

fun main() {
    rejectedRequestsRevokeExistingPermission()
    repeatedEnableCannotExtendContinuousLimit()
    policyChangesNeverRestoreTorchAutomatically()
    offAlwaysAllowedAndDoesNotProlongCooldown()
    println("PASS flash interlock: denied requests revoke permits; repeated enable cannot extend timeout; policy changes/cooldown; unconditional off")
}
