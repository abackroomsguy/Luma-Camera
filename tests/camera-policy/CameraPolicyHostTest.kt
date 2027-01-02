import dev.a55.lens.CameraDescriptor
import dev.a55.lens.FocusPhase
import dev.a55.lens.LensPolicy
import dev.a55.lens.LensRole
import dev.a55.lens.MacroController
import dev.a55.lens.SOFTWARE_MACRO_BOOST
import dev.a55.lens.softwareMacroMagnification
import dev.a55.lens.POLICY_BACK_FACING
import dev.a55.lens.POLICY_MAX_ZOOM
import kotlin.math.abs

private var checks = 0

private fun check(condition: Boolean, message: String) {
    checks++
    if (!condition) throw AssertionError("FAIL: $message")
}

private fun near(actual: Float, expected: Float, eps: Float = 0.002f, message: String) {
    check(abs(actual - expected) <= eps, "$message (expected $expected, got $actual)")
}

private fun core(
    id: String,
    power: Float,
    jpeg: Long = 12_000_000L,
    af: Boolean = false,
    minFocus: Float = 0f,
    physicalIds: List<String> = emptyList(),
    zoomMin: Float? = null,
    zoomMax: Float? = null,
    logical: Boolean = false,
) = CameraDescriptor(
    id = id,
    facing = POLICY_BACK_FACING,
    physicalIds = physicalIds,
    power = power,
    equivalentFocal = power * 50f,
    jpegPixels = jpeg,
    hasAf = af,
    minFocusDiopters = minFocus,
    zoomMin = zoomMin,
    zoomMax = zoomMax,
    logicalMultiCamera = logical,
)

/** A55-like: independent public main and ultrawide, no logical camera. */
private fun directMainAndUltra(): LensPolicy {
    val main = core("main-id", 0.679f, 12_500_000L, af = true, minFocus = 10f)
    val ultra = core("ultra-id", 0.388f, 12_000_000L)
    return LensPolicy(listOf(ultra, main))
}

/** Telephoto phone: independent main, ultrawide and 3x tele, mixed public order. */
private fun directWithTele(): LensPolicy {
    val main = core("m", 0.600f, 12_500_000L, af = true, minFocus = 8f)
    val ultra = core("w", 0.300f, 8_000_000L)
    val tele = core("t", 1.800f, 10_000_000L, af = true, minFocus = 6f)
    return LensPolicy(listOf(tele, ultra, main))
}

/** Logical multi-camera with a HAL zoom range covering ultrawide to 10x. */
private fun logicalSeamless(): LensPolicy {
    val parent = core(
        "logical", 0.600f, 12_000_000L, af = true, minFocus = 10f,
        physicalIds = listOf("uw", "wide", "tele"),
        zoomMin = 0.5f, zoomMax = 10f, logical = true,
    )
    val uw = core("uw", 0.300f)
    val wide = core("wide", 0.600f, af = true, minFocus = 10f)
    val tele = core("tele", 1.800f, af = true, minFocus = 7f)
    return LensPolicy(listOf(parent, uw, wide, tele))
}

/**
 * Logical parent whose physical members are restricted while standalone
 * cameras with the same optics remain openable (for example third-party
 * access on some vendor builds).
 */
private fun logicalWithStandaloneBackups(): LensPolicy {
    val parent = core(
        "logical", 0.679f, 12_480_000L, af = true, minFocus = 10f,
        physicalIds = listOf("member-main", "member-uw"),
        zoomMin = 1f, zoomMax = 8f, logical = true,
    )
    val memberMain = core("member-main", 0.679f, 12_480_000L, af = true, minFocus = 10f)
    val memberUw = core("member-uw", 0.388f, 12_000_000L)
    val directMain = core("0", 0.679f, 12_480_000L, af = true, minFocus = 10f)
    val directUw = core("2", 0.388f, 12_000_000L)
    return LensPolicy(listOf(parent, memberMain, memberUw, directMain, directUw))
}

/** Logical camera that only advertises 1x..10x zoom must not break ultrawide routing. */
private fun logicalZoomFromOne(): LensPolicy {
    val parent = core(
        "logical", 0.600f, 12_000_000L, af = true, minFocus = 10f,
        physicalIds = listOf("uw", "wide", "tele"),
        zoomMin = 1f, zoomMax = 10f, logical = true,
    )
    val uw = core("uw", 0.300f)
    val wide = core("wide", 0.600f, af = true, minFocus = 10f)
    val tele = core("tele", 1.800f, af = true, minFocus = 7f)
    return LensPolicy(listOf(parent, uw, wide, tele))
}

private fun testDirectZoomAndFraming() {
    val p = directMainAndUltra()
    check(p.main?.id == "main-id", "main camera chosen by AF and resolution")
    check(p.main?.role == LensRole.MAIN, "main role")
    check(p.modules.first { it.id == "ultra-id" }.role == LensRole.ULTRAWIDE, "ultra role by runtime ratio")
    near(p.minimumZoom, 0.571f, 0.003f, "minimum zoom equals ultra/main focal-power ratio")
    check(p.transitionZooms() == listOf(1f), "baseline 1x main transition")
    check(!p.logicalSeamlessSupported, "no logical camera")

    val low = p.select(0.60f)!!
    check(low.moduleId == "ultra-id", "below 1x uses ultrawide")
    check(low.openId == "ultra-id" && low.pinPhysicalId == null, "standalone direct camera")
    near(low.crop, 0.60f / 0.571f, 0.004f, "ultra crop maintains framing")
    check(!low.seamless && low.halZoom == null, "no HAL zoom on direct camera")

    val one = p.select(1f)!!
    check(one.moduleId == "main-id", "1x is main")
    near(one.crop, 1f, 0.001f, "main 1x is native crop")

    val two = p.select(2f)!!
    check(two.moduleId == "main-id", "digital zoom on main without tele")
    near(two.crop, 2f, 0.001f, "main 2x digital crop")
    near(p.equivalentFocal(2f), p.main!!.equivalentFocal * 2f, 0.01f, "equivalent framing relative to main")
    check(p.select(POLICY_MAX_ZOOM)!!.requestedZoom == POLICY_MAX_ZOOM, "zoom capped at 100x")

    // At the handoff both sides should describe the same apparent framing.
    val ultraAtOne = p.select(1f, settled = true, currentModuleId = "ultra-id")!!
    check(ultraAtOne.moduleId == "main-id", "settled 1x yields main")
}

private fun testTeleRoutingAndHysteresis() {
    val p = directWithTele()
    check(p.main?.id == "m", "main selected")
    near(p.minimumZoom, 0.5f, 0.001f, "min zoom ratio")
    check(p.teleModules.map { it.id } == listOf("t"), "tele module discovered from ratio")
    check(p.transitionZooms().let { it.size == 2 && abs(it[0] - 1f) < .001f && abs(it[1] - 3f) < .01f }, "transitions 1x and 3x")

    check(p.select(2.99f)!!.moduleId == "m", "main below tele ratio")
    val tele = p.select(3f)!!
    check(tele.moduleId == "t" && tele.nativeRatio > 2.99f, "tele at its native ratio")
    near(tele.crop, 1f, 0.001f, "tele native crop at handoff")
    near(p.select(3f)!!.crop, 1f, 0.001f, "no upscaling")

    // While zooming down, the tele stays engaged inside the hysteresis band.
    check(p.select(2.85f, settled = false, currentModuleId = "t")!!.moduleId == "t", "hysteresis keeps tele while moving")
    check(p.select(2.85f, settled = true, currentModuleId = "t")!!.moduleId == "m", "settling at 2.85 returns to main")
    check(p.select(2.69f, settled = false, currentModuleId = "t")!!.moduleId == "m", "leaves tele below hysteresis band")

    // Reverse direction: ultra stays below 1x, but keeps main through a small jitter band while moving.
    check(p.select(0.95f, settled = false, currentModuleId = "m")!!.moduleId == "m", "moving main hysteresis near 1x")
    check(p.select(0.95f, settled = true, currentModuleId = "m")!!.moduleId == "w", "settled below 1x goes ultrawide")
    check(p.select(0.50f, settled = false, currentModuleId = "m")!!.moduleId == "w", "far below 1x switches to ultrawide")
    check(p.select(0.95f, settled = false, currentModuleId = "w")!!.moduleId == "w", "ultra below 1x")
    check(p.select(1f, settled = false, currentModuleId = "w")!!.moduleId == "m", "1x baseline switches to main")

    // Missing modules are skipped without crashes.
    check(p.select(3f, unavailable = setOf("t"))!!.moduleId == "m", "unavailable tele falls back to main")
    check(p.select(0.5f, unavailable = setOf("w"))!!.moduleId == "m", "unavailable ultrawide falls back to main")
    val noMain = p.select(1.3f, unavailable = setOf("m"))!!
    check(noMain.moduleId == "w", "unavailable main falls back to widest close-framing module")
}

private fun testMultipleTeleAndDedupe() {
    val main = core("main", 0.5f, 12_000_000L, af = true)
    val ultra = core("uw", 0.25f, 8_000_000L)
    val t3 = core("t3", 1.5f, 12_000_000L)
    val t3dupe = core("t3-lowres", 1.55f, 3_000_000L)
    val t10 = core("t10", 5.0f, 8_000_000L)
    val macro = core("macro", 0.5f, 2_000_000L, af = true, minFocus = 25f)
    val p = LensPolicy(listOf(main, ultra, t3, t3dupe, t10, macro))
    check(p.teleModules.map { it.id } == listOf("t3", "t10"), "near-duplicate tele modules deduped by resolution")
    check(p.select(3f)!!.moduleId == "t3", "3x tele at 3x")
    check(p.select(5f)!!.moduleId == "t3", "main 3x tele crops to 5x before 10x tele")
    near(p.select(5f)!!.crop, 5f / 3f, 0.005f, "3x tele framing at 5x")
    check(p.select(10f)!!.moduleId == "t10", "10x tele at 10x")
    check(p.select(50f)!!.moduleId == "t10", "digital zoom on longest tele")
    check(p.macroCandidates().map { it.id } == listOf("macro"), "close-focus aux discovered, never assumed")
    val backupTele = p.select(5f, unavailable = setOf("t3"))!!
    check(backupTele.moduleId == "t3-lowres" && backupTele.label == "Telephoto",
        "unavailable primary tele falls back to its near-duplicate")
}

private fun testLogicalSeamless() {
    val p = logicalSeamless()
    check(p.main?.id == "wide", "logical main member chosen nearest parent power")
    check(p.logicalSeamlessSupported, "logical HAL zoom supported when range covers all optics")
    near(p.minimumZoom, 0.5f, 0.001f, "ratio from physical members")
    check(p.transitionZooms().let { it.size == 2 && abs(it[0] - 1f) < .001f && abs(it[1] - 3f) < .001f }, "transitions")

    val low = p.select(0.5f)!!
    check(low.seamless && low.openId == "logical" && low.pinPhysicalId == null, "seamless logical selection")
    near(low.halZoom!!, 0.5f, 0.001f, "HAL zoom equals main-relative zoom")
    near(low.crop, 1f, 0.001f, "no double crop when HAL zooms")
    check(low.label == "Ultrawide", "seamless label reflects optical role")
    val mid = p.select(2f)!!
    check(mid.seamless && mid.label == "Main", "logical digital/optical zoom at 2x")
    near(mid.halZoom!!, 2f, 0.001f, "HAL zoom 2x")
    val tele = p.select(4f)!!
    check(tele.seamless && tele.label == "Telephoto", "seamless tele label")

    // Above the advertised HAL range, fall back to physical tele + digital crop.
    val over = p.select(12f)!!
    check(!over.seamless && over.moduleId == "tele", "physical route beyond HAL zoom range")
    near(over.crop, 12f / 3f, 0.01f, "digital fallback framing")

    val blocked = p.select(1f, unavailable = setOf("logical"))!!
    check(!blocked.seamless && blocked.pinPhysicalId == "wide", "logical failure falls back to pinned physical")
}

private fun testLogicalStandaloneBackups() {
    val p = logicalWithStandaloneBackups()
    check(p.main?.id == "member-main", "logical main member selected by optics")
    near(p.minimumZoom, 0.571f, 0.004f, "minimum zoom preserved from widest optics")

    val one = p.select(1f)!!
    check(one.moduleId == "member-main" && one.openId == "logical" && one.pinPhysicalId == "member-main",
        "healthy logical slot prefers pinned physical member")
    val low = p.select(0.6f)!!
    check(low.moduleId == "member-uw" && low.openId == "logical" && low.pinPhysicalId == "member-uw",
        "healthy logical ultrawide prefers pinned physical member")

    // Opening the logical parent is rejected: all of its physical bindings are
    // blocked by LensInventory, leaving only standalone cameras with same optics.
    val blockedGroup = setOf("logical", "member-main", "member-uw")
    val fallbackMain = p.select(1f, unavailable = blockedGroup)!!
    check(fallbackMain.moduleId == "0" && fallbackMain.openId == "0" && fallbackMain.pinPhysicalId == null,
        "blocked logical group falls back to standalone main")
    check(fallbackMain.label == "Main", "fallback main keeps main label")
    near(fallbackMain.crop, 1f, 0.001f, "fallback main has no crop at 1x")

    val fallbackLow = p.select(0.6f, unavailable = blockedGroup)!!
    check(fallbackLow.moduleId == "2" && fallbackLow.openId == "2" && fallbackLow.pinPhysicalId == null,
        "blocked logical group falls back to standalone ultrawide")
    check(fallbackLow.label == "Ultrawide", "fallback ultrawide keeps role label")
    near(fallbackLow.crop, 0.6f / 0.571f, 0.004f, "fallback ultrawide preserves framing")

    // A pinned physical failure only blocks that module; the standalone fallback
    // for the slot is used without touching the other member.
    val pinnedFailed = p.select(1f, unavailable = setOf("member-main"))!!
    check(pinnedFailed.moduleId == "0" && pinnedFailed.openId == "0" && pinnedFailed.label == "Main",
        "pinned physical failure falls back to standalone main")
    val uwStillPinned = p.select(0.6f, unavailable = setOf("member-main"))!!
    check(uwStillPinned.moduleId == "member-uw" && uwStillPinned.pinPhysicalId == "member-uw",
        "unrelated physical member remains on logical binding")

    // Hysteresis treats a standalone main fallback like the main slot.
    check(p.select(0.95f, settled = false, currentModuleId = "0", unavailable = blockedGroup)!!.moduleId == "0",
        "standalone fallback main participates in hysteresis")
    check(p.select(0.95f, settled = true, currentModuleId = "0", unavailable = blockedGroup)!!.moduleId == "2",
        "settling below 1x switches fallback main to ultrawide")
}

private fun testLogicalWithoutWideRange() {
    val p = logicalZoomFromOne()
    check(!p.logicalSeamlessSupported, "range starting at 1x does not steal ultrawide routing")
    val low = p.select(0.5f)!!
    check(!low.seamless && low.moduleId == "uw" && low.openId == "logical" && low.pinPhysicalId == "uw", "ultrawide uses logical pinned physical")
    val high = p.select(4f)!!
    check(!high.seamless && high.moduleId == "tele" && high.pinPhysicalId == "tele", "tele uses pinned physical")
    near(p.select(4f)!!.crop, 4f / 3f, 0.01f, "pinned tele crop")
}

private fun testMissingAndDegenerateTopology() {
    val empty = LensPolicy(emptyList())
    check(empty.main == null && empty.select(1f) == null, "no cameras yields no route")

    val front = CameraDescriptor(id = "front", facing = 0, power = 0.5f, jpegPixels = 10_000_000L)
    val noRear = LensPolicy(listOf(front))
    check(noRear.main == null, "front-only device has no rear route")

    val only = LensPolicy(listOf(core("solo", 0.6f, af = true)))
    check(only.minimumZoom == 1f && only.transitionZooms().isEmpty(), "single camera uses digital zoom only")
    check(only.select(3f)!!.moduleId == "solo" && abs(only.select(3f)!!.crop - 3f) < .001f, "single camera digital fallback")

    val noPower = LensPolicy(listOf(core("a", Float.NaN), core("b", Float.NaN)))
    check(noPower.hasOptics.not() && noPower.minimumZoom == 1f, "missing focal calibration degrades to main-only")
    check(noPower.select(2f)!!.crop == 2f, "digital zoom stays main-relative without focal calibration")
    check(noPower.equivalentFocal(2f).isNaN(), "equivalent focal is unavailable without optics")
    check(noPower.macroCandidates().isEmpty(), "no macro candidates without focus metadata")

    // Zero/negative and non-finite values must not produce invalid selection.
    val weird = LensPolicy(listOf(core("m", 0.6f, af = true), core("u", 0f), core("t", Float.POSITIVE_INFINITY)))
    check(weird.select(0.5f) != null, "degenerate modules do not crash selection")
    check(weird.select(Float.NaN)!!.requestedZoom == 1f, "NaN zoom coerced to 1x")
}

private fun testMacroController() {
    val mainFocus = 10f
    val macro = dev.a55.lens.MacroModule("macro", minFocusDiopters = 25f, nativeRatio = 1f, hasAf = true)
    val ultrawide = dev.a55.lens.MacroModule("uw", minFocusDiopters = 15f, nativeRatio = 0.5f, hasAf = false)
    val controller = MacroController(listOf(macro, ultrawide), mainFocus)

    // Far focus never triggers.
    check(!controller.update(0, 1f, 1f, FocusPhase.FOCUSED).changed, "far focus no macro")
    check(!controller.update(1000, 1f, 1f, FocusPhase.FOCUSED).changed, "far focus no macro")
    check(controller.activeModuleId == null, "remains main")

    // Close focus must persist for the dwell, with hysteresis threshold.
    var d = controller.update(2000, 1f, 8f, FocusPhase.FOCUSED)
    check(!d.changed && controller.activeModuleId == null, "close focus starts dwell")
    d = controller.update(2300, 1f, 8f, FocusPhase.FOCUSED)
    check(!d.changed, "still in dwell")
    d = controller.update(2450, 1f, 8f, FocusPhase.FOCUSED)
    check(d.changed && d.moduleId == "macro" && controller.activeModuleId == "macro", "enter macro after dwell")

    // Still close: stay active.
    d = controller.update(3000, 1f, 6f, FocusPhase.FOCUSED)
    check(!d.changed && controller.activeModuleId == "macro", "stays active above release threshold")
    d = controller.update(3500, 1f, 5.0f, FocusPhase.FOCUSED)
    check(!d.changed, "release starts dwell")
    d = controller.update(3700, 1f, 5.0f, FocusPhase.FOCUSED)
    check(!d.changed && controller.activeModuleId == "macro", "release hysteresis delay")
    d = controller.update(4200, 1f, 5.0f, FocusPhase.FOCUSED)
    check(d.changed && d.moduleId == null && controller.activeModuleId == null, "exit after dwell")

    // Cooldown prevents immediate re-entry.
    d = controller.update(4300, 1f, 9f, FocusPhase.FOCUSED)
    check(!d.changed, "cooldown")
    d = controller.update(5800, 1f, 9f, FocusPhase.FOCUSED)
    check(!d.changed, "cooldown still active")
    d = controller.update(6000, 1f, 9f, FocusPhase.FOCUSED)
    d = controller.update(6500, 1f, 9f, FocusPhase.FOCUSED)
    check(d.changed && d.moduleId == "macro", "re-enters after cooldown")

    // Zooming away exits immediately and suppresses re-entry.
    d = controller.onZoom(7000, 5f)
    check(d.changed && d.moduleId == null, "zoom leaves macro range")
    val far = controller.update(9000, 5f, 9f, FocusPhase.FOCUSED)
    check(!far.changed, "no macro when zoomed far")

    // No candidates means no automatic switching even with close focus.
    val none = MacroController(emptyList(), mainFocus)
    check(!none.hasCandidates, "no candidates")
    check(!none.update(0, 1f, 10f, FocusPhase.FOCUSED).changed, "no switch without close-focus module")

    // Phase failure, unknown focus and release distance semantics.
    val c2 = MacroController(listOf(macro), mainFocus, enterDwellMs = 100, exitDwellMs = 100)
    check(!c2.update(0, 1f, 8f, FocusPhase.FAILED).changed, "AF failure does not enter")
    check(!c2.update(100, 1f, null, FocusPhase.FOCUSED).changed, "unknown focus does not enter")
    check(!c2.update(200, 1f, 8f, FocusPhase.INACTIVE).changed, "inactive AF does not enter")
    val entered = c2.update(300, 1f, 8f, FocusPhase.SCANNING)
    check(!entered.changed, "enter dwell start")
    check(c2.update(400, 1f, 8f, FocusPhase.SCANNING).changed, "enters while scanning at close distance")
    check(c2.update(500, 1f, 2f, FocusPhase.FOCUSED).changed.not(), "starts release")
    check(c2.update(600, 1f, 2f, FocusPhase.FOCUSED).changed, "exits after release dwell")

    // Candidate fallback: the second candidate is used if the best fails.
    val better = dev.a55.lens.MacroModule("macro", 30f, 1f, true)
    val fallback = dev.a55.lens.MacroModule("uw", 18f, 0.5f, false)
    val c3 = MacroController(listOf(better, fallback), mainFocus, enterDwellMs = 0, exitDwellMs = 0)
    check(c3.update(0, 1f, 9f, FocusPhase.FOCUSED).moduleId == "macro", "best close focus chosen")
    val switched = c3.markUnavailable(100, 1f, "macro", setOf("macro"))
    check(switched.changed && switched.moduleId == "uw", "fallback to next close-focus module")
    val gone = c3.markUnavailable(200, 1f, "uw", setOf("macro", "uw"))
    check(gone.changed && gone.moduleId == null, "no candidate exits to main")
}

private fun testPrimaryIdAndMacroMetadata() {
    // Numeric Camera2 IDs: primary rear is "0" even when an auxiliary module
    // has more pixels and autofocus.
    val main = core("0", 0.60f, 12_000_000L, af = true, minFocus = 9f)
    val ultra = core("2", 0.30f, 50_000_000L, af = true, minFocus = 12f)
    val tele = core("3", 1.80f, 48_000_000L, af = true, minFocus = 9f)
    val p = LensPolicy(listOf(ultra, main, tele))
    check(p.main?.id == "0", "lowest numeric rear ID is the main camera")
    near(p.minimumZoom, 0.5f, 0.001f, "runtime ultrawide ratio")
    check(p.transitionZooms().let { it.size == 2 && abs(it[1] - 3f) < .01f }, "numeric topology transitions")

    // Physical member IDs of one logical group also use the primary member.
    val parent = core("0", 0.60f, 12_000_000L, af = true, minFocus = 9f,
        physicalIds = listOf("0", "2", "3"), zoomMin = 0.5f, zoomMax = 10f, logical = true)
    val memberMain = core("0", 0.60f, 12_000_000L, af = true, minFocus = 9f)
    val memberUltra = core("2", 0.30f, 50_000_000L, af = true, minFocus = 12f)
    val memberTele = core("3", 1.80f, 48_000_000L, af = true, minFocus = 9f)
    val grouped = LensPolicy(listOf(parent, memberUltra, memberTele, memberMain))
    check(grouped.main?.id == "0", "primary member selected inside logical group")
    check(grouped.logicalSeamlessSupported, "logical camera exposes seamless range")
    near(grouped.select(1f)!!.halZoom!!, 1f, 0.001f, "logical 1x maps to main HAL zoom")

    // A module without a truly closer focus capability must not be treated as macro.
    val fixed = core("fixed", 0.6f, 12_000_000L, af = false, minFocus = 0f)
    val marginal = core("marginal", 0.3f, 8_000_000L, minFocus = 3f)
    val weak = LensPolicy(listOf(fixed, marginal))
    check(weak.macroCandidates().isEmpty(), "no main focus metadata requires unambiguous close focus")
    val closer = LensPolicy(listOf(
        core("fixed", 0.6f, 12_000_000L, minFocus = 0f),
        core("macro", 0.6f, 2_000_000L, minFocus = 25f),
    ))
    check(closer.macroCandidates().map { it.id } == listOf("macro"), "unambiguous close-focus module found")

    // A failed main AF state together with a near focus distance is still
    // evidence for a close subject; far failure and missing metadata are not.
    val controller = MacroController(
        listOf(dev.a55.lens.MacroModule("macro", 25f, 1f, true)), 10f,
        enterDwellMs = 100, exitDwellMs = 100,
    )
    check(!controller.update(1000, 1f, 1f, FocusPhase.FAILED).changed, "far AF failure stays main")
    val started = controller.update(2000, 1f, 8f, FocusPhase.FAILED)
    check(!started.changed, "near AF failure starts dwell")
    val entered = controller.update(2100, 1f, 8f, FocusPhase.FAILED)
    check(entered.changed && entered.moduleId == "macro", "sustained near AF failure enters macro")
}

private fun testMacroFramingPreserved() {
    val main = core("main", 0.6f, 12_000_000L, af = true, minFocus = 10f)
    val ultra = core("ultra", 0.3f, 8_000_000L, minFocus = 20f)
    val p = LensPolicy(listOf(main, ultra))
    check(p.macroCandidates().map { it.id } == listOf("ultra"), "ultra with better close focus is candidate")
    val selected = p.select(1f, macroModuleId = "ultra")!!
    check(selected.moduleId == "ultra" && selected.label == "Macro", "macro override route")
    near(selected.crop, 2f, 0.001f, "macro crop preserves main-relative framing")
    check(p.select(1f, macroModuleId = "main")!!.moduleId == "main", "main override is ignored")
    check(p.select(1f, macroModuleId = "ultra", unavailable = setOf("ultra"))!!.moduleId == "main", "unavailable macro falls back to main")
}

private fun testSoftwareMacroFallback() {
    // A55-like topology: autofocus main with a calibrated near limit plus a
    // fixed-focus ultrawide leaves no hardware macro candidate at all.
    val p = directMainAndUltra()
    check(p.macroCandidates().isEmpty(), "A55-like exposes no hardware macro candidates")
    check(p.supportsSoftwareMacro(), "autofocus main enables the software assist")
    val report = p.describe()
    check(report.contains("close-focus assist"), "diagnostics advertise the fallback when available")

    // Hardware candidates always take priority over the fallback.
    val withHardware = LensPolicy(listOf(
        core("m", 0.6f, af = true, minFocus = 10f),
        core("macro-cam", 0.55f, 2_000_000L, af = true, minFocus = 25f),
    ))
    check(!withHardware.supportsSoftwareMacro(), "hardware candidates disable software eligibility")
    val hardwareReport = withHardware.describe()
    check(hardwareReport.contains("macro-cam"), "diagnostics list real candidates first")

    // Fixed-focus devices provide no usable focus signal for either path.
    val fixedOnly = LensPolicy(listOf(core("solo", 0.6f)))
    check(!fixedOnly.supportsSoftwareMacro(), "no AF means no assist")

    // Entry, hold and release use the same evidence thresholds as hardware mode.
    val sw = MacroController(emptyList(), mainMinFocusDiopters = 10f,
        enterDwellMs = 100, exitDwellMs = 100, cooldownMs = 200, softwareCapable = true)
    check(sw.supportsSoftwareFallback && !sw.hasCandidates, "fallback advertised only without candidates")
    check(!sw.update(0, 1f, 1f, FocusPhase.FOCUSED).changed, "far focus never engages assist")
    var d = sw.update(1000, 1f, 8f, FocusPhase.SCANNING)
    check(!d.changed && !sw.softwareEngaged, "close focus starts dwell")
    d = sw.update(1100, 1f, 8f, FocusPhase.FOCUSED)
    check(d.changed && d.software && d.moduleId == null && sw.softwareEngaged, "engages software assist after dwell")
    d = sw.update(1500, 1f, 9f, FocusPhase.SCANNING)
    check(!d.changed && sw.softwareEngaged, "stays engaged near the limit without churn")
    check(!sw.update(2000, 1f, 4f, FocusPhase.FOCUSED).changed, "release starts dwell")
    d = sw.update(2150, 1f, 4f, FocusPhase.SCANNING)
    check(d.changed && d.software && !sw.softwareEngaged, "releases after sustained far evidence")

    // Cooldown suppresses an immediate re-entry, then normal dwell resumes.
    check(!sw.update(2200, 1f, 9f, FocusPhase.FOCUSED).changed, "cooldown blocks instant re-entry")
    sw.update(2400, 1f, 9f, FocusPhase.SCANNING)
    d = sw.update(2500, 1f, 9f, FocusPhase.FOCUSED)
    check(d.changed && sw.softwareEngaged, "re-engages once cooldown expires")

    // Leaving the macro zoom band disengages immediately through both entry points.
    val viaZoom = sw.onZoom(3000, 5f)
    check(viaZoom.changed && viaZoom.software && !sw.softwareEngaged, "onZoom releases outside macro range")
    sw.update(4000, 1f, 9f, FocusPhase.SCANNING)
    d = sw.update(4100, 1f, 9f, FocusPhase.FOCUSED)
    check(d.changed && sw.softwareEngaged, "re-engage before zoom test")
    d = sw.update(5000, 0.2f, 9f, FocusPhase.UNKNOWN)
    check(d.changed && !sw.softwareEngaged, "update releases when zoom leaves range without metadata")

    // A device WITH candidates must keep pure hardware semantics even if the flag is set.
    val macroModule = dev.a55.lens.MacroModule("macro", minFocusDiopters = 25f, nativeRatio = 1f, hasAf = true)
    val hwFirst = MacroController(listOf(macroModule), 10f, enterDwellMs = 100, exitDwellMs = 100, softwareCapable = true)
    check(!hwFirst.supportsSoftwareFallback, "candidates suppress the fallback path entirely")
    // Timestamps stay strictly positive here because the dwell tracker treats 0 as unset.
    hwFirst.update(500, 1f, 8f, FocusPhase.SCANNING)
    val enteredHardware = hwFirst.update(600, 1f, 8f, FocusPhase.FOCUSED)
    check(enteredHardware.changed && !enteredHardware.software && enteredHardware.moduleId == "macro",
        "hardware switching wins whenever a candidate exists")
}

private fun testSoftwareMacroMagnification() {
    // Full boost fits within a 12.5 MP main sensor budget (~2.5x headroom).
    near(softwareMacroMagnification(12_484_800L, 1f), SOFTWARE_MACRO_BOOST, 0.001f, "large sensor keeps requested boost")
    // A mid-size sensor scales the boost proportionally to its headroom.
    near(softwareMacroMagnification(4_000_000L, 1f), kotlin.math.sqrt(2.0).toFloat(), 0.01f, "mid sensor clamps to pixel budget")
    // Framings already past the resolution budget floor at unity instead of upscaling.
    near(softwareMacroMagnification(12_484_800L, 3f), 1f, EPS_TEST, "existing crop beyond budget floors to unity")
    // Tiny sensors get no misleading enlargement.
    near(softwareMacroMagnification(2_000_000L, 1f), 1f, 0.001f, "resolution floor blocks boost")
    // Degenerate inputs degrade safely rather than producing invalid crops.
    for (pixels in listOf(-5L, 0L, 999_999L)) {
        val g = softwareMacroMagnification(pixels, Float.NaN)
        check(g.isFinite() && g >= 1f && g <= SOFTWARE_MACRO_BOOST + EPS_TEST, "degenerate pixels yield safe gain ($pixels)")
    }
    near(softwareMacroMagnification(12_484_800L, -2f), SOFTWARE_MACRO_BOOST, 0.001f, "invalid base crop falls back to unity")
    near(softwareMacroMagnification(Float.NaN.toDouble().toLong(), Float.POSITIVE_INFINITY), 1f, EPS_TEST, "non-finite inputs yield no boost")
}
private const val EPS_TEST = 0.01f
fun main() {
    testDirectZoomAndFraming()
    testTeleRoutingAndHysteresis()
    testMultipleTeleAndDedupe()
    testLogicalSeamless()
    testLogicalStandaloneBackups()
    testLogicalWithoutWideRange()
    testMissingAndDegenerateTopology()
    testMacroController()
    testPrimaryIdAndMacroMetadata()
    testMacroFramingPreserved()
    testSoftwareMacroFallback()
    testSoftwareMacroMagnification()
    println("PASS camera lens policy host tests ($checks assertions)")
}
