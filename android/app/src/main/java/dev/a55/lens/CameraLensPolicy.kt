package dev.a55.lens

import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min

/**
 * Device-independent camera topology, main-relative zoom mapping and automatic
 * close-focus (macro) policy.
 *
 * This file deliberately has no Android imports so the same logic can be
 * compiled and exercised by host tests. [LensInventory] is the Android adapter
 * that reads Camera2 characteristics into [CameraDescriptor] values.
 *
 * Zoom is expressed relative to the selected main camera: 1x is always the
 * main camera's native framing. The ratio of a module is
 *
 *     horizontalPower(module) / horizontalPower(main)
 *
 * where horizontalPower = focalLength / sensorWidth (inverse field of view).
 * A module with ratio r covers an application zoom z by cropping its sensor
 * to max(1, z / r), so switching between modules at the same z preserves the
 * apparent framing without ever upscaling a source stream.
 */
internal const val POLICY_MAX_ZOOM = 100f
internal const val POLICY_BACK_FACING = 1
internal const val POLICY_MIN_MACRO_DIOPTERS = 2.0f
/** Target magnification applied by the software close-focus assist when no
 * dedicated macro module is exposed to third-party apps. */
internal const val SOFTWARE_MACRO_BOOST = 2.0f
/** Keep at least this many effective pixels after software-macro cropping so a
 * boosted frame never degrades into an upscaled thumbnail. */
internal const val MIN_MACRO_EFFECTIVE_PIXELS = 2_000_000L
private const val EPS = 1e-4f
private const val TOL = 1e-3f

/**
 * Clamp the requested software-macro magnification so the cropped frame keeps a
 * usable resolution. Devices whose main sensor is already small get little or no
 * boost instead of an upscaled preview, which keeps behaviour runtime-derived
 * rather than model-specific.
 */
internal fun softwareMacroMagnification(
    jpegPixels: Long,
    currentCrop: Float,
    desiredBoost: Float = SOFTWARE_MACRO_BOOST,
): Float {
    if (!desiredBoost.isFinite() || desiredBoost <= 1f) return 1f
    val base = if (currentCrop.isFinite() && currentCrop > EPS) currentCrop else 1f
    val headroom = if (jpegPixels > MIN_MACRO_EFFECTIVE_PIXELS) {
        kotlin.math.sqrt(jpegPixels.toDouble() / MIN_MACRO_EFFECTIVE_PIXELS).toFloat()
    } else {
        1f
    }
    return min(desiredBoost, max(1f, headroom / base))
}

/**
 * Apply software-macro magnification to a [PolicySelection] without altering
 * optical routing. Seamless selections grow their HAL zoom toward advertised cap;
 * anything the cap refuses folds back into crop so total framing stays honest.
 * Pure function for host testing — LensInventory wraps this with policy limits.
 */
internal fun magnify(
    selection: PolicySelection,
    gain: Float,
    halFloor: Float? = null,
    halCeiling: Float? = null,
): PolicySelection {
    if (!gain.isFinite() || gain <= 1f + EPS) return selection
    val hal = selection.halZoom
    var effective = gain
    var outHal = hal
    if (hal != null && hal > 0f) {
        val ceiling = halCeiling ?: Float.POSITIVE_INFINITY
        val floor = halFloor ?: 0f
        val target = (hal * gain).coerceIn(floor, ceiling)
        outHal = target
        val delivered = if (target / hal > EPS) target / hal else gain
        effective = gain / delivered.coerceAtLeast(EPS)
    }
    val scale = effective.coerceAtLeast(1f)
    return selection.copy(halZoom = outHal, crop = selection.crop * scale, previewCrop = selection.previewCrop * scale)
}
internal enum class LensRole(val label: String) {
    MAIN("Main"),
    ULTRAWIDE("Ultrawide"),
    TELEPHOTO("Telephoto"),
    MACRO("Macro"),
    OTHER("Camera"),
}

/**
 * Everything the policy needs to know about one Camera2 camera. For a logical
 * camera [physicalIds] lists its members; those member IDs are also supplied as
 * descriptors with their physical focal length, sensor size and focus range.
 */
internal data class CameraDescriptor(
    val id: String,
    val facing: Int,
    val physicalIds: List<String> = emptyList(),
    val power: Float = Float.NaN,
    val equivalentFocal: Float = Float.NaN,
    val jpegPixels: Long = 0L,
    val sensorArea: Float = 0f,
    val hasAf: Boolean = false,
    val minFocusDiopters: Float = 0f,
    val hasPreview: Boolean = true,
    val hasJpeg: Boolean = true,
    val zoomMin: Float? = null,
    val zoomMax: Float? = null,
    val logicalMultiCamera: Boolean = false,
    val capabilities: Set<Int> = emptySet(),
)

internal data class PolicyModule(
    val id: String,
    val parentId: String?,
    val facing: Int,
    val power: Float,
    val equivalentFocal: Float,
    val jpegPixels: Long,
    val sensorArea: Float,
    val hasAf: Boolean,
    val minFocusDiopters: Float,
    val role: LensRole,
    val nativeRatio: Float,
) {
    val openId: String get() = parentId ?: id
    val pinned: Boolean get() = parentId != null
}

internal data class PolicySelection(
    /** Module whose optics best describe this zoom. Logical parent ID when seamless. */
    val moduleId: String,
    /** Camera ID passed to CameraManager.openCamera. */
    val openId: String,
    /** Physical member ID for OutputConfiguration/CaptureRequest, or null. */
    val pinPhysicalId: String?,
    /** Lens characteristics ID used for stream sizes and controls. */
    val characteristicsId: String,
    /** True when the logical camera's HAL zoom replaces per-physical routing. */
    val seamless: Boolean,
    val halZoom: Float?,
    val nativeRatio: Float,
    val crop: Float,
    val previewCrop: Float,
    val label: String,
    val requestedZoom: Float,
)

internal data class MacroModule(
    val id: String,
    val minFocusDiopters: Float,
    val nativeRatio: Float,
    val hasAf: Boolean,
)

internal enum class FocusPhase { UNKNOWN, INACTIVE, SCANNING, FOCUSED, FAILED }

internal data class MacroDecision(
    val moduleId: String?,
    val changed: Boolean,
    val reason: String,
    /** True when this decision concerns the software close-focus assist rather
     * than a hardware module switch. */
    val software: Boolean = false,
)

internal class LensPolicy(input: List<CameraDescriptor>) {
    private val byId = input.associateBy { it.id }

    private data class Group(
        val parent: CameraDescriptor,
        val modules: List<PolicyModule>,
    )

    private val groups: List<Group>
    private val directModules: List<PolicyModule>
    val main: PolicyModule?
    val modules: List<PolicyModule>
    val widest: PolicyModule?
    val teleModules: List<PolicyModule>
    val routes: List<PolicyModule>
    private val routeBackups: Map<String, List<PolicyModule>>
    val minimumZoom: Float
    private val seamlessParent: CameraDescriptor?
    private val seamlessScale: Float
    val seamlessMinZoom: Float?
    val seamlessMaxZoom: Float?

    init {
        val memberIds = input.asSequence().filter { it.physicalIds.size > 1 }
            .flatMap { it.physicalIds.asSequence() }.toSet()

        val builtGroups = mutableListOf<Group>()
        val consumed = mutableSetOf<String>()
        for (parent in input) {
            if (parent.facing != POLICY_BACK_FACING) continue
            if (parent.physicalIds.size <= 1) continue
            val members = parent.physicalIds.mapNotNull { id -> byId[id] }
                .filter { it.hasPreview && it.hasJpeg }
            if (members.isEmpty()) continue
            val modules = members.distinctBy { it.id }.map { m ->
                PolicyModule(
                    id = m.id,
                    parentId = parent.id,
                    facing = parent.facing,
                    power = m.power,
                    equivalentFocal = m.equivalentFocal,
                    jpegPixels = m.jpegPixels,
                    sensorArea = m.sensorArea,
                    hasAf = m.hasAf,
                    minFocusDiopters = m.minFocusDiopters,
                    role = LensRole.OTHER,
                    nativeRatio = Float.NaN,
                )
            }
            builtGroups += Group(parent, modules)
            consumed += parent.id
            consumed += members.map { it.id }
        }
        groups = builtGroups

        val direct = input.filter { d ->
            d.facing == POLICY_BACK_FACING &&
                d.id !in consumed &&
                d.id !in memberIds &&
                d.hasPreview && d.hasJpeg
        }.map { d ->
            PolicyModule(
                id = d.id,
                parentId = null,
                facing = d.facing,
                power = d.power,
                equivalentFocal = d.equivalentFocal,
                jpegPixels = d.jpegPixels,
                sensorArea = d.sensorArea,
                hasAf = d.hasAf,
                minFocusDiopters = d.minFocusDiopters,
                role = LensRole.OTHER,
                nativeRatio = Float.NaN,
            )
        }
        directModules = direct

        val allRear = (builtGroups.flatMap { it.modules } + direct).distinctBy { it.id }
        val chosenGroup = builtGroups.maxWithOrNull(
            compareBy<Group>({ it.parent.physicalIds.size }, { it.parent.jpegPixels }, { it.parent.zoomMax ?: 0f })
        )
        val chosenMain = when {
            chosenGroup != null -> {
                val p = chosenGroup.parent
                val parentPower = p.power
                if (parentPower.isFinite() && parentPower > 0f) {
                    chosenGroup.modules.filter { it.power.isFinite() && it.power > 0f }
                        .minByOrNull { abs(ln(it.power / parentPower)) }
                        ?: primary(chosenGroup.modules)
                } else {
                    primary(chosenGroup.modules)
                }
            }
            else -> primary(direct)
        } ?: allRear.firstOrNull()

        val mainPower = chosenMain?.power ?: Float.NaN
        val optics = mainPower.isFinite() && mainPower > 0f
        val finalized = allRear.map { m ->
            val ratio = when {
                chosenMain == null -> m.nativeRatio
                m.id == chosenMain.id -> 1f
                optics && m.power.isFinite() && m.power > 0f -> m.power / mainPower
                else -> Float.NaN
            }
            val role = when {
                chosenMain != null && m.id == chosenMain.id -> LensRole.MAIN
                ratio.isFinite() && ratio <= 0.92f -> LensRole.ULTRAWIDE
                ratio.isFinite() && ratio >= 1.12f -> LensRole.TELEPHOTO
                else -> LensRole.OTHER
            }
            m.copy(role = role, nativeRatio = ratio)
        }
        val finalMain = finalized.firstOrNull { it.id == chosenMain?.id }
        this.main = finalMain
        this.modules = finalized

        if (finalMain == null || !optics) {
            widest = null
            teleModules = emptyList()
            routes = listOfNotNull(finalMain)
            routeBackups = emptyMap()
            minimumZoom = 1f
            seamlessParent = null
            seamlessScale = 1f
            seamlessMinZoom = null
            seamlessMaxZoom = null
        } else {
            val all = modules
            val w = all.filter { it.id != finalMain.id && it.nativeRatio.isFinite() && it.nativeRatio <= 0.92f }
                .minWithOrNull(compareBy<PolicyModule> { it.nativeRatio }.thenByDescending { it.jpegPixels })
            widest = w
            val teles = all.filter { it.id != finalMain.id && it.nativeRatio.isFinite() && it.nativeRatio >= 1.12f }
                .sortedBy { it.nativeRatio }
            val deduped = mutableListOf<PolicyModule>()
            for (m in teles) {
                val previous = deduped.lastOrNull()
                if (previous == null || m.nativeRatio / previous.nativeRatio >= 1.08f) {
                    deduped += m
                } else if (m.jpegPixels > previous.jpegPixels) {
                    deduped[deduped.lastIndex] = m
                }
            }
            teleModules = deduped
            routes = buildList {
                if (w != null) add(w)
                add(finalMain)
                addAll(deduped)
            }
            // Cameras sharing the same optics can be exposed under both a
            // logical parent and a standalone ID. Keep the standalone camera
            // as a fallback for that optical slot if the preferred binding
            // fails to open (for example when a vendor restricts logical or
            // physical IDs to privileged clients).
            val primaryIds = routes.map { it.id }.toSet()
            val matched = mutableMapOf<String, MutableList<Pair<Float, PolicyModule>>>()
            for (m in modules) {
                if (m.id in primaryIds) continue
                if (!m.nativeRatio.isFinite() || m.nativeRatio <= 0f) continue
                val match = routes.filter { it.nativeRatio.isFinite() && it.nativeRatio > 0f }
                    .map { slot -> slot to abs(ln(m.nativeRatio / slot.nativeRatio)) }
                    .filter { (_, distance) -> distance <= 0.12f }
                    .minByOrNull { it.second } ?: continue
                matched.getOrPut(match.first.id) { mutableListOf() } += match.second to m
            }
            routeBackups = matched.mapValues { (_, candidates) ->
                candidates.sortedWith(compareBy<Pair<Float, PolicyModule>>({ it.first }, { -it.second.jpegPixels }, { it.second.id }))
                    .map { it.second }
            }
            minimumZoom = if (w != null) w.nativeRatio.coerceIn(0.1f, 1f) else 1f

            val parent = groups.firstOrNull { g -> g.modules.any { it.id == finalMain.id } }?.parent
            val canSeamless = parent != null &&
                parent.logicalMultiCamera &&
                parent.physicalIds.size > 1 &&
                parent.zoomMin != null && parent.zoomMax != null &&
                parent.zoomMin.isFinite() && parent.zoomMax.isFinite() &&
                parent.zoomMin > 0f && parent.zoomMax > parent.zoomMin
            if (canSeamless) {
                val scale = if (parent!!.power.isFinite() && parent.power > 0f)
                    mainPower / parent.power else 1f
                val minZ = parent.zoomMin!! / scale
                val maxZ = parent.zoomMax!! / scale
                // Only use HAL zoom when the logical range covers the widest
                // optical framing. Devices that only zoom digitally from 1x keep
                // using explicit physical routes for their ultrawide.
                if (minZ <= minimumZoom + 0.02f && maxZ >= 1f + EPS) {
                    seamlessParent = parent
                    seamlessScale = scale
                    seamlessMinZoom = minZ.coerceAtMost(minimumZoom)
                    seamlessMaxZoom = maxZ.coerceAtMost(POLICY_MAX_ZOOM)
                } else {
                    seamlessParent = null; seamlessScale = 1f
                    seamlessMinZoom = null; seamlessMaxZoom = null
                }
            } else {
                seamlessParent = null; seamlessScale = 1f
                seamlessMinZoom = null; seamlessMaxZoom = null
            }
        }
    }

    /**
     * Camera2 convention puts the primary rear camera at the lowest numeric
     * ID (normally "0"). Use that when IDs are numeric, and fall back to
     * capability heuristics for devices that expose non-numeric IDs.
     */
    private fun primary(candidates: List<PolicyModule>): PolicyModule? {
        if (candidates.isEmpty()) return null
        val numeric = candidates.filter { it.id.toIntOrNull() != null }
        if (numeric.isNotEmpty()) return numeric.minByOrNull { it.id.toInt() }
        return bestMain(candidates)
    }

    private fun bestMain(candidates: List<PolicyModule>): PolicyModule? {
        if (candidates.isEmpty()) return null
        val af = candidates.filter { it.hasAf }
        val pool = if (af.isNotEmpty()) af else candidates
        return pool.maxWithOrNull(
            compareBy<PolicyModule> { it.jpegPixels }
                .thenBy { it.sensorArea }
                .thenBy { if (it.power.isFinite() && it.power > 0f) it.power else 0f }
        )
    }

    val hasOptics: Boolean = main?.power?.let { it.isFinite() && it > 0f } == true
    val logicalSeamlessSupported: Boolean = seamlessParent != null

    fun transitionZooms(): List<Float> = buildList {
        if (widest != null) add(1f)
        for (m in teleModules) if (m.nativeRatio > 1f + EPS) add(m.nativeRatio)
    }.distinct().sorted()

    fun equivalentFocal(zoom: Float): Float {
        val m = main ?: return 0f
        val z = zoom.coerceIn(minimumZoom, POLICY_MAX_ZOOM)
        return if (m.equivalentFocal.isFinite() && m.equivalentFocal > 0f) m.equivalentFocal * z
        else Float.NaN
    }

    fun labelFor(moduleId: String?): String {
        val m = modules.firstOrNull { it.id == moduleId } ?: return ""
        return m.role.label
    }

    fun macroCandidates(): List<MacroModule> {
        val m = main ?: return emptyList()
        val mainFocus = m.minFocusDiopters
        return modules.filter { module ->
            if (module.id == m.id) return@filter false
            val focus = module.minFocusDiopters
            if (!focus.isFinite() || focus <= 0f) return@filter false
            val ratio = module.nativeRatio
            if (ratio.isFinite() && ratio <= 0f) return@filter false
            val better = if (mainFocus.isFinite() && mainFocus > 0f)
                focus >= mainFocus * 1.15f && focus >= POLICY_MIN_MACRO_DIOPTERS
            else
                focus >= 4f // no main focus calibration: only unambiguous close-focus modules
            better
        }.map { MacroModule(it.id, it.minFocusDiopters, it.nativeRatio, it.hasAf) }
    }

    fun mainMinFocusDiopters(): Float = main?.minFocusDiopters ?: 0f

    /**
     * True when no dedicated close-focus camera is exposed but the main camera
     * autofocuses, which makes a software close-focus assist (near-limit AF
     * tracking plus bounded magnification) possible. Hardware candidates always
     * take priority; this only describes devices where switching lenses cannot
     * deliver macro framing at all.
     */
    fun supportsSoftwareMacro(): Boolean = main?.hasAf == true && macroCandidates().isEmpty()
    /**
     * Select the camera module and framing for an application zoom. [settled]
     * is false during an active pinch/drag and enables the optical handoff
     * hysteresis band. [macroModuleId] overrides the optical route while the
     * close-focus controller is active.
     */
    fun select(
        zoom: Float,
        settled: Boolean = true,
        currentModuleId: String? = null,
        macroModuleId: String? = null,
        unavailable: Set<String> = emptySet(),
    ): PolicySelection? {
        val m = main ?: return null
        val requested = (if (zoom.isFinite()) zoom else 1f).coerceIn(minimumZoom, POLICY_MAX_ZOOM)

        if (macroModuleId != null && macroModuleId != m.id && macroModuleId !in unavailable) {
            val macro = modules.firstOrNull { it.id == macroModuleId }
            if (macro != null) return physicalSelection(macro, requested).copy(label = LensRole.MACRO.label)
        }

        if (seamlessParent != null && seamlessParent.id !in unavailable &&
            requested >= (seamlessMinZoom ?: minimumZoom) - EPS &&
            requested <= (seamlessMaxZoom ?: 0f) + EPS) {
            val ratioModule = routeFor(requested, unavailable, settled = true, currentModuleId = null)
            val label = when {
                ratioModule != null && ratioModule.id != m.id -> ratioModule.role.label
                requested < 1f - TOL && widest != null -> LensRole.ULTRAWIDE.label
                teleModules.lastOrNull { it.nativeRatio <= requested + TOL } != null -> LensRole.TELEPHOTO.label
                else -> LensRole.MAIN.label
            }
            return PolicySelection(
                moduleId = ratioModule?.id ?: m.id,
                openId = seamlessParent.id,
                pinPhysicalId = null,
                characteristicsId = seamlessParent.id,
                seamless = true,
                halZoom = requested * seamlessScale,
                nativeRatio = ratioModule?.nativeRatio ?: 1f,
                crop = 1f,
                previewCrop = 1f,
                label = label,
                requestedZoom = requested,
            )
        }

        val target = routeFor(requested, unavailable, settled, currentModuleId) ?: m
        return physicalSelection(target, requested)
    }

    private fun physicalSelection(module: PolicyModule, zoom: Float): PolicySelection {
        val ratio = module.nativeRatio.takeIf { it.isFinite() && it > 0f } ?: 1f
        val crop = max(1f, zoom / ratio)
        return PolicySelection(
            moduleId = module.id,
            openId = module.openId,
            pinPhysicalId = if (module.pinned) module.id else null,
            characteristicsId = module.id,
            seamless = false,
            halZoom = null,
            nativeRatio = ratio,
            crop = crop,
            previewCrop = crop,
            label = module.role.label,
            requestedZoom = zoom,
        )
    }

    private fun resolvedRoutes(unavailable: Set<String>): List<PolicyModule> = buildList {
        for (slot in routes) {
            if (slot.id !in unavailable) {
                add(slot)
                continue
            }
            val backup = routeBackups[slot.id].orEmpty().firstOrNull { it.id !in unavailable }
            if (backup != null) add(backup.copy(role = slot.role))
        }
    }

    private fun routeFor(
        zoom: Float,
        unavailable: Set<String>,
        settled: Boolean,
        currentModuleId: String?,
    ): PolicyModule? {
        val m = main ?: return null
        val usable = resolvedRoutes(unavailable)
        if (usable.isEmpty()) return m
        val base = baseRoute(zoom, usable) ?: m
        if (!settled && currentModuleId != null) {
            val current = usable.firstOrNull { it.id == currentModuleId }
            if (current != null) {
                if (current.role == LensRole.MAIN && base.role != LensRole.MAIN && zoom >= 0.92f) return current
                if (current.role == LensRole.TELEPHOTO && zoom < current.nativeRatio &&
                    zoom >= current.nativeRatio * 0.90f && base.nativeRatio < current.nativeRatio) return current
            }
        }
        return base
    }

    private fun baseRoute(zoom: Float, available: List<PolicyModule>): PolicyModule? {
        val activeMain = available.firstOrNull { it.role == LensRole.MAIN }
        if (activeMain == null) {
            // Main slot unavailable: fall back to the available module with the least
            // necessary framing offset at the requested zoom.
            return available.minByOrNull { m ->
                val r = m.nativeRatio.takeIf { it.isFinite() && it > 0f } ?: 1f
                abs(ln(max(r, zoom) / max(zoom, 1e-3f))) + abs(ln(r / zoom)) * 0.1f
            }
        }
        if (zoom < 1f - TOL) {
            val w = available.filter { it.id != activeMain.id && it.role == LensRole.ULTRAWIDE }
                .minByOrNull { it.nativeRatio }
            return w ?: activeMain
        }
        val tele = available.filter { it.id != activeMain.id && it.role == LensRole.TELEPHOTO &&
            it.nativeRatio.isFinite() && it.nativeRatio <= zoom + TOL }
            .maxByOrNull { it.nativeRatio }
        return tele ?: activeMain
    }

    fun describe(): String = buildString {
        val m = main
        appendLine("Policy modules: ${modules.joinToString { "${it.id}:${it.role.name}@${fmtRatio(it.nativeRatio)}${if (it.hasAf) " AF" else ""} focus=${fmtRatio(it.minFocusDiopters)}dpt" }.ifEmpty { "none" }}")
        appendLine("Main ${m?.id ?: "none"} · zoom ${fmtRatio(minimumZoom)}–${POLICY_MAX_ZOOM.toInt()}× · optical transitions ${transitionZooms()} · seamless ${if (seamlessParent != null) "${seamlessParent.id} ${fmtRatio(seamlessMinZoom ?: 0f)}–${fmtRatio(seamlessMaxZoom ?: 0f)}×" else "unavailable"}")
        val macro = macroCandidates()
        val macroText = if (macro.isNotEmpty())
            macro.joinToString { "${it.id} (${fmtRatio(it.minFocusDiopters)} dpt, ${fmtRatio(it.nativeRatio)}×)" }
        else if (supportsSoftwareMacro())
            "no better close-focus module · main-camera close-focus assist available"
        else
            "no better close-focus module"
        appendLine("Automatic macro: $macroText")
    }

    private fun fmtRatio(v: Float): String =
        if (v.isFinite()) String.format(java.util.Locale.US, "%.3f", v) else "—"
}

/**
 * Hysteretic automatic close-focus camera switch. The controller only requests a
 * switch when the current module reports a focus distance near its close limit
 * for a sustained interval and another discovered module advertises a genuinely
 * closer focus capability. It never assumes an auxiliary camera is a macro.
 */
internal class MacroController(
    private val candidates: List<MacroModule>,
    private val mainMinFocusDiopters: Float,
    private val enterDwellMs: Long = 450L,
    private val exitDwellMs: Long = 600L,
    private val cooldownMs: Long = 1500L,
    private val zoomMin: Float = 0.78f,
    private val zoomMax: Float = 2.25f,
    /** Allows the software close-focus fallback when no hardware candidate exists. */
    private val softwareCapable: Boolean = false,
) {
    var activeModuleId: String? = null
        private set

    /** True while the software close-focus assist is engaged on the main camera. */
    var softwareEngaged: Boolean = false
        private set

    /** Hardware candidates exist for lens switching; otherwise the fallback may apply. */
    val supportsSoftwareFallback: Boolean get() = softwareCapable && candidates.isEmpty()

    private var enterSince = 0L
    private var exitSince = 0L
    private var cooldownUntil = 0L
    private var lastReason = ""

    val hasCandidates: Boolean get() = candidates.isNotEmpty()

    fun candidateFor(zoom: Float, unavailable: Set<String>): MacroModule? {
        val available = candidates.filter { it.id !in unavailable }
        if (available.isEmpty()) return null
        val z = if (zoom.isFinite() && zoom > 0f) zoom else 1f
        return available.sortedWith(
            compareBy<MacroModule> { if (it.nativeRatio <= z * 1.25f) 0 else 1 }
                .thenByDescending { it.minFocusDiopters }
                .thenBy { if (it.nativeRatio.isFinite() && it.nativeRatio > 0f) abs(ln(it.nativeRatio / z)) else 10f }
                .thenByDescending { it.hasAf }
        ).firstOrNull()
    }

    private fun threshold(): Float =
        if (mainMinFocusDiopters.isFinite() && mainMinFocusDiopters > 0f)
            mainMinFocusDiopters * 0.72f
        else 2.5f

    private fun releaseThreshold(): Float =
        if (mainMinFocusDiopters.isFinite() && mainMinFocusDiopters > 0f)
            mainMinFocusDiopters * 0.55f
        else {
            val active = candidates.firstOrNull { it.id == activeModuleId }
            active?.minFocusDiopters?.let { it * 0.30f } ?: 2f
        }

    fun update(
        nowMs: Long,
        zoom: Float,
        focusDiopters: Float?,
        phase: FocusPhase,
        unavailable: Set<String> = emptySet(),
    ): MacroDecision {
        val active = activeModuleId
        if (active != null) {
            if (active in unavailable) return failActive(nowMs, zoom, active, unavailable)
            val outOfRange = zoom < zoomMin * 0.90f || zoom > zoomMax * 1.10f
            if (outOfRange) {
                activeModuleId = null
                exitSince = 0L
                cooldownUntil = nowMs + cooldownMs
                return MacroDecision(null, true, "Zoom left macro range").also { lastReason = it.reason }
            }
            val focus = focusDiopters
            val finiteFocus = focus != null && focus.isFinite() && focus > 0f
            val tooFar = finiteFocus && focus!! <= releaseThreshold()
            val lost = phase == FocusPhase.FAILED
            if (!tooFar && !lost) {
                exitSince = 0L
                return MacroDecision(active, false, lastReason)
            }
            if (exitSince == 0L) exitSince = nowMs
            if (nowMs - exitSince >= exitDwellMs) {
                activeModuleId = null
                exitSince = 0L
                cooldownUntil = nowMs + cooldownMs
                return MacroDecision(null, true, "Close-focus subject left").also { lastReason = it.reason }
            }
            return MacroDecision(active, false, lastReason)
        }

        // Devices without a dedicated macro camera use the software assist instead
        // of waiting forever for a module that does not exist. This must run before
        // the exit-dwell reset below so release timing accumulates across frames.
        if (supportsSoftwareFallback) return updateSoftware(nowMs, zoom, focusDiopters, phase)

        exitSince = 0L
        val inRange = zoom >= zoomMin && zoom <= zoomMax
        val focus = focusDiopters
        val near = focus != null && focus.isFinite() && focus > 0f && focus >= threshold() &&
            (phase == FocusPhase.FOCUSED || phase == FocusPhase.SCANNING || phase == FocusPhase.FAILED)
        if (!inRange || !near || nowMs < cooldownUntil) {
            enterSince = 0L
            return MacroDecision(null, false, "")
        }
        val choice = candidateFor(zoom, unavailable)
        if (choice == null) {
            enterSince = 0L
            return MacroDecision(null, false, "No close-focus camera available")
        }
        if (enterSince == 0L) enterSince = nowMs
        if (nowMs - enterSince >= enterDwellMs) {
            activeModuleId = choice.id
            enterSince = 0L
            exitSince = 0L
            lastReason = "Close-focus subject"
            return MacroDecision(choice.id, true, lastReason)
        }
        return MacroDecision(null, false, "")
    }

    fun onZoom(nowMs: Long, zoom: Float, unavailable: Set<String> = emptySet()): MacroDecision {
        val active = activeModuleId ?: run {
            if (softwareEngaged && (zoom < zoomMin * 0.85f || zoom > zoomMax * 1.15f)) {
                releaseSoftware(nowMs, "Zoom left macro range")
                return MacroDecision(null, true, lastReason, software = true)
            }
            if (zoom < zoomMin * 0.90f || zoom > zoomMax * 1.10f) enterSince = 0L
            return MacroDecision(null, false, lastReason)
        }
        if (zoom < zoomMin * 0.85f || zoom > zoomMax * 1.15f) {
            activeModuleId = null
            enterSince = 0L
            exitSince = 0L
            cooldownUntil = nowMs + cooldownMs
            lastReason = "Zoom left macro range"
            return MacroDecision(null, true, lastReason)
        }
        if (active in unavailable) return failActive(nowMs, zoom, active, unavailable)
        return MacroDecision(active, false, lastReason)
    }

    fun markUnavailable(nowMs: Long, zoom: Float, moduleId: String, unavailable: Set<String>): MacroDecision {
        if (activeModuleId != moduleId) return MacroDecision(activeModuleId, false, lastReason)
        return failActive(nowMs, zoom, moduleId, unavailable)
    }

    private fun failActive(nowMs: Long, zoom: Float, moduleId: String, unavailable: Set<String>): MacroDecision {
        val blocked = unavailable + moduleId
        val next = candidateFor(zoom, blocked)
        enterSince = 0L
        exitSince = 0L
        return if (next != null) {
            activeModuleId = next.id
            lastReason = "Macro fallback"
            MacroDecision(next.id, true, lastReason)
        } else {
            activeModuleId = null
            cooldownUntil = nowMs + cooldownMs
            lastReason = "Macro camera unavailable"
            MacroDecision(null, true, lastReason)
        }
    }

    fun reset(nowMs: Long = 0L) {
        activeModuleId = null
        softwareEngaged = false
        enterSince = 0L
        exitSince = 0L
        cooldownUntil = nowMs
        lastReason = ""
    }

    /**
     * Software close-focus assist: shares the entry evidence, dwell timers and
     * release hysteresis with the hardware path but keeps operating on whichever
     * module is already bound. The engine applies bounded magnification while it
     * is engaged; nothing here assumes a particular camera ID or model.
     */
    private fun updateSoftware(
        nowMs: Long,
        zoom: Float,
        focusDiopters: Float?,
        phase: FocusPhase,
    ): MacroDecision {
        if (softwareEngaged) {
            val outOfRange = zoom < zoomMin * 0.90f || zoom > zoomMax * 1.10f
            if (outOfRange) {
                releaseSoftware(nowMs, "Zoom left macro range")
                return MacroDecision(null, true, lastReason, software = true)
            }
            val focus = focusDiopters
            val finiteFocus = focus != null && focus.isFinite() && focus > 0f
            val tooFar = finiteFocus && focus!! <= releaseThreshold()
            val lost = phase == FocusPhase.FAILED
            if (!tooFar && !lost) {
                exitSince = 0L
                return MacroDecision(null, false, lastReason)
            }
            if (exitSince == 0L) exitSince = nowMs
            if (nowMs - exitSince >= exitDwellMs) {
                releaseSoftware(nowMs, "Close-focus subject left")
                return MacroDecision(null, true, lastReason, software = true)
            }
            return MacroDecision(null, false, lastReason)
        }

        val inRange = zoom >= zoomMin && zoom <= zoomMax
        val focus = focusDiopters
        val near = focus != null && focus.isFinite() && focus > 0f && focus >= threshold() &&
            (phase == FocusPhase.FOCUSED || phase == FocusPhase.SCANNING || phase == FocusPhase.FAILED)
        if (!inRange || !near || nowMs < cooldownUntil) {
            enterSince = 0L
            return MacroDecision(null, false, "")
        }
        if (enterSince == 0L) enterSince = nowMs
        if (nowMs - enterSince >= enterDwellMs) {
            softwareEngaged = true
            enterSince = 0L
            exitSince = 0L
            lastReason = "Close-focus subject"
            return MacroDecision(null, true, lastReason, software = true)
        }
        return MacroDecision(null, false, "")
    }

    private fun releaseSoftware(nowMs: Long, reason: String) {
        softwareEngaged = false
        exitSince = 0L
        cooldownUntil = nowMs + cooldownMs
        lastReason = reason
    }
}
