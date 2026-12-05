package dev.a55.lens

/**
 * Fail-closed torch/flash interlock.
 *
 * The previous automated camera run left the torch active and measured 83 °C at
 * the flash module. This class is intentionally conservative:
 *
 *  - still capture never requests FLASH_MODE_TORCH or an automatic flash mode;
 *  - automated test launches cannot enable the torch at all;
 *  - severe thermal status, lifecycle stop, cancellation and exceptions force it off;
 *  - manual torch use is bounded by a continuous-on limit and a cooldown;
 *  - any denied or uncertain state resolves to off.
 *
 * It does not replace or bypass the camera HAL's own thermal/electrical limits.
 */
internal enum class TorchDecision(val code: String, val message: String) {
    ALLOWED("allowed", "Torch enabled for a bounded manual interval"),
    DENIED_AUTOMATED_TEST("automated-test", "Torch disabled during automated tests"),
    DENIED_DISABLED("disabled", "Torch is disabled"),
    DENIED_NO_FLASH("no-flash", "This camera reports no flash unit"),
    DENIED_NOT_USER_INITIATED("not-user", "Torch requires an explicit user action"),
    DENIED_THERMAL("thermal", "Torch disabled at severe thermal status"),
    DENIED_COOLDOWN("cooldown", "Torch cooldown is still active"),
}

internal class FlashSafetyInterlock(
    private val clockMs: () -> Long = { System.nanoTime() / 1_000_000L },
    private val maxContinuousOnMs: Long = 15_000L,
    private val cooldownMs: Long = 10_000L,
) {
    // Fail closed: direct CameraEngine harnesses never receive an explicit
    // "not automated" signal, so their torch requests are denied by default.
    // CameraActivity opts out only for a normal user launch.
    @Volatile private var automated = true
    @Volatile private var thermal = 0
    @Volatile private var enabled = true
    private var onSince: Long? = null
    private var lastOffAt = Long.MIN_VALUE / 4
    private val events = ArrayDeque<String>()

    val automatedTest: Boolean get() = automated
    val thermalStatus: Int get() = thermal
    val isOn: Boolean get() = onSince != null
    val allowCaptureFlash: Boolean get() = false

    @Synchronized
    fun setAutomatedTest(value: Boolean): TorchDecision {
        automated = value
        if (value) forceOffLocked("automated test mode")
        record(if (value) "automated test enabled · torch forced off" else "automated test disabled")
        return if (value) TorchDecision.DENIED_AUTOMATED_TEST else TorchDecision.ALLOWED
    }

    @Synchronized
    fun setThermalStatus(status: Int): TorchDecision {
        thermal = status
        if (status >= THERMAL_SEVERE) {
            forceOffLocked("thermal status $status")
            return TorchDecision.DENIED_THERMAL
        }
        return TorchDecision.ALLOWED
    }

    @Synchronized
    fun setEnabled(value: Boolean): TorchDecision {
        enabled = value
        if (!value) forceOffLocked("interlock disabled")
        return if (value) TorchDecision.ALLOWED else TorchDecision.DENIED_DISABLED
    }

    @Synchronized
    fun request(
        on: Boolean,
        userInitiated: Boolean,
        flashAvailable: Boolean,
    ): TorchDecision {
        if (!on) {
            forceOffLocked("requested off")
            return TorchDecision.ALLOWED
        }
        if (automated) return deny(TorchDecision.DENIED_AUTOMATED_TEST)
        if (!enabled) return deny(TorchDecision.DENIED_DISABLED)
        if (!flashAvailable) return deny(TorchDecision.DENIED_NO_FLASH)
        if (!userInitiated) return deny(TorchDecision.DENIED_NOT_USER_INITIATED)
        if (thermal >= THERMAL_SEVERE) {
            forceOffLocked("thermal status $thermal")
            return deny(TorchDecision.DENIED_THERMAL)
        }
        if (onSince != null) return TorchDecision.ALLOWED
        val now = clockMs()
        if (now - lastOffAt < cooldownMs) return deny(TorchDecision.DENIED_COOLDOWN)
        onSince = now
        record("torch on · bounded to ${maxContinuousOnMs / 1000}s")
        return TorchDecision.ALLOWED
    }

    /** Returns true when the interlock forced the torch off. */
    @Synchronized
    fun tick(): Boolean {
        val started = onSince ?: return false
        if (clockMs() - started >= maxContinuousOnMs) {
            forceOffLocked("continuous-on limit")
            return true
        }
        return false
    }

    @Synchronized
    fun forceOff(reason: String) {
        forceOffLocked(reason)
    }

    @Synchronized
    fun diagnostics(): String {
        val state = when {
            automated -> "automated test · torch locked off"
            thermal >= THERMAL_SEVERE -> "thermal $thermal · torch locked off"
            onSince != null -> "manual torch on (${(clockMs() - onSince!!) / 1000}s)"
            else -> "torch off · capture flash off"
        }
        return buildString {
            append("Flash safety: ").append(state)
            if (events.isNotEmpty()) append(" · ").append(events.last())
        }
    }

    @Synchronized
    fun recentEvents(): List<String> = events.toList()

    private fun deny(decision: TorchDecision): TorchDecision {
        // A denial also revokes an earlier permit. Leaving onSince set here
        // would let a rejected request retain authorization for later frames.
        forceOffLocked("denied: ${decision.code}")
        record(decision.message)
        return decision
    }

    private fun forceOffLocked(reason: String) {
        if (onSince != null) {
            onSince = null
            lastOffAt = clockMs()
            record("torch forced off · $reason")
        }
    }

    private fun record(message: String) {
        events.addLast(message)
        while (events.size > 24) events.removeFirst()
    }

    companion object {
        const val THERMAL_SEVERE = 3 // PowerManager.THERMAL_STATUS_SEVERE
    }
}
