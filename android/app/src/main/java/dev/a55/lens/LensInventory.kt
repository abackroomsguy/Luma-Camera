package dev.a55.lens

import android.graphics.ImageFormat
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCharacteristics as C
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest as R
import android.util.Size
import kotlin.math.abs
import kotlin.math.hypot

private const val SOFTWARE_MAGNIFICATION_EPS = 1e-4f

internal class Lens(val id: String, val c: C) {
    val zoomRange = c.get(C.CONTROL_ZOOM_RATIO_RANGE)
    val caps = c.get(C.REQUEST_AVAILABLE_CAPABILITIES)?.toSet().orEmpty()
    val streams = requireNotNull(c.get(C.SCALER_STREAM_CONFIGURATION_MAP))
    val focal = c.get(C.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull() ?: Float.NaN
    val sensor = c.get(C.SENSOR_INFO_PHYSICAL_SIZE)
    val horizontalPower = sensor?.let { focal / it.width } ?: Float.NaN
    val equivalent = sensor?.let { focal * hypot(36f, 24f) / hypot(it.width, it.height) } ?: Float.NaN
    val orientation = c.get(C.SENSOR_ORIENTATION) ?: 0
    val minFocusDiopters = c.get(C.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f
    val afModes = c.get(C.CONTROL_AF_AVAILABLE_MODES) ?: intArrayOf()
    val jpegSizes = (streams.getOutputSizes(ImageFormat.JPEG)?.toList().orEmpty() +
        streams.getHighResolutionOutputSizes(ImageFormat.JPEG)?.toList().orEmpty()).distinct()
    val jpeg = jpegSizes.maxByOrNull { area(it) }
    val raw = if (C.REQUEST_AVAILABLE_CAPABILITIES_RAW in caps)
        streams.getOutputSizes(ImageFormat.RAW_SENSOR)?.maxByOrNull { area(it) } else null
    val manual = C.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR in caps
    val halZsl = R.CONTROL_ENABLE_ZSL in c.availableCaptureRequestKeys &&
        (C.REQUEST_AVAILABLE_CAPABILITIES_PRIVATE_REPROCESSING in caps || C.REQUEST_AVAILABLE_CAPABILITIES_YUV_REPROCESSING in caps)
    val preview: Size? = jpeg?.let { best ->
        val available = streams.getOutputSizes(SurfaceTexture::class.java)?.toList().orEmpty()
        val preview = available.filter { it.width <= 1920 && it.height <= 1440 }.ifEmpty { available }
        val ratio = best.width.toDouble() / best.height
        preview.filter { abs(it.width.toDouble() / it.height - ratio) < 0.02 }
            .ifEmpty { preview }.maxByOrNull { area(it) }
    }
    val previewWidthFraction = if (sensor != null && preview != null)
        (preview.width.toFloat() / preview.height * sensor.height / sensor.width).coerceAtMost(1f) else 1f
    val previewHeightFraction = if (sensor != null && preview != null)
        (preview.height.toFloat() / preview.width * sensor.width / sensor.height).coerceAtMost(1f) else 1f
    val computationalSizes: List<Size> = jpeg?.let { full ->
        val ratio=full.width.toDouble()/full.height
        val compatible=streams.getOutputSizes(ImageFormat.YUV_420_888).orEmpty().filter {
            it.width>=480 && it.width%2==0 && it.height%2==0 && abs(it.width.toDouble()/it.height/ratio-1.0)<.025
        }
        val fast=android.os.Build.VERSION.MEDIA_PERFORMANCE_CLASS>=34 &&
            c.get(C.INFO_SUPPORTED_HARDWARE_LEVEL) in listOf(C.INFO_SUPPORTED_HARDWARE_LEVEL_FULL,C.INFO_SUPPORTED_HARDWARE_LEVEL_3) &&
            Runtime.getRuntime().maxMemory()>=256L*1024*1024
        val larger=if(fast) compatible.filter {
            area(it)<=4_194_304L && streams.getOutputMinFrameDuration(ImageFormat.YUV_420_888,it) in 1..33_400_000L
        }.maxByOrNull(::area) else null
        val bounded=compatible.filter { it.width<=1920 && it.height<=1440 }.maxByOrNull(::area)
        val smaller=compatible.filter { it.width<=1280 && it.height<=960 }.maxByOrNull(::area)
        listOfNotNull(larger,bounded,smaller).distinct()
    }.orEmpty()
    val previewFps = preview?.let { size ->
        val duration = streams.getOutputMinFrameDuration(SurfaceTexture::class.java, size)
        val limit = if (duration > 0) (1e9 / duration).toInt() else 30
        c.get(C.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)?.filter { it.upper <= maxOf(30, limit+1) }
            ?.maxWithOrNull(compareBy({ it.upper }, { it.lower <= 15 }, { it.lower }))
    }
    private fun area(s: Size) = s.width.toLong() * s.height

    fun describe(): String = buildString {
        appendLine("ID $id · facing ${c.get(C.LENS_FACING)} · hardware level ${c.get(C.INFO_SUPPORTED_HARDWARE_LEVEL)}")
        appendLine("Physical member IDs ${c.physicalCameraIds.sorted()} · capabilities ${caps.sorted()}")
        appendLine("Sensor $sensor mm · focal ${c.get(C.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.contentToString()} mm · active ${c.get(C.SENSOR_INFO_ACTIVE_ARRAY_SIZE)}")
        appendLine("Pixel array ${c.get(C.SENSOR_INFO_PIXEL_ARRAY_SIZE)} · max-resolution pixel array ${c.get(C.SENSOR_INFO_PIXEL_ARRAY_SIZE_MAXIMUM_RESOLUTION)}")
        appendLine("JPEG ${jpegSizes.joinToString()} · selected ${jpeg ?: "unavailable"} · preview $preview · requested AE FPS $previewFps")
        appendLine("AE FPS ranges ${c.get(C.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)?.joinToString()} · distortion modes ${c.get(C.DISTORTION_CORRECTION_AVAILABLE_MODES)?.contentToString()}")
        appendLine("RAW ${raw ?: "unavailable"} · manual sensor $manual · ISO ${c.get(C.SENSOR_INFO_SENSITIVITY_RANGE)} · sensor exposure ns ${c.get(C.SENSOR_INFO_EXPOSURE_TIME_RANGE)}")
        appendLine("AF modes ${c.get(C.CONTROL_AF_AVAILABLE_MODES)?.contentToString()} · minimum focus distance ${c.get(C.LENS_INFO_MINIMUM_FOCUS_DISTANCE)} dpt")
        appendLine("Optical stabilization ${c.get(C.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION)?.contentToString()} · video stabilization ${c.get(C.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES)?.contentToString()}")
        appendLine("Apertures ${c.get(C.LENS_INFO_AVAILABLE_APERTURES)?.contentToString()} · native 35 mm equivalent $equivalent mm")
        appendLine("Camera2 zoom ratio $zoomRange · YUV ${streams.getOutputSizes(ImageFormat.YUV_420_888)?.joinToString()}")
        val maxMap = c.get(C.SCALER_STREAM_CONFIGURATION_MAP_MAXIMUM_RESOLUTION)
        appendLine("Maximum-resolution JPEG ${maxMap?.getOutputSizes(ImageFormat.JPEG)?.joinToString()} · RAW ${maxMap?.getOutputSizes(ImageFormat.RAW_SENSOR)?.joinToString()}")
        val dynamicRange = if (android.os.Build.VERSION.SDK_INT>=33) c.get(C.REQUEST_AVAILABLE_DYNAMIC_RANGE_PROFILES)?.supportedProfiles?.sorted() else null
        appendLine("Dynamic range profiles $dynamicRange · high-speed video ${streams.highSpeedVideoSizes.joinToString { size ->
            "$size ${streams.getHighSpeedVideoFpsRangesFor(size).joinToString()}"
        }}")
        appendLine("Computational YUV candidates in retry order $computationalSizes · JPEG dimensions remain $jpeg")
        appendLine("Maximum exposure frame duration ns ${c.get(C.SENSOR_INFO_MAX_FRAME_DURATION)} · maximum analog ISO ${c.get(C.SENSOR_MAX_ANALOG_SENSITIVITY)}")
        for ((tag,fmt) in listOf("RAW_SENSOR" to ImageFormat.RAW_SENSOR,"RAW10" to ImageFormat.RAW10,"RAW12" to ImageFormat.RAW12,
            "YUV" to ImageFormat.YUV_420_888,"JPEG" to ImageFormat.JPEG)) {
            val sizes=if (fmt in streams.outputFormats) (streams.getOutputSizes(fmt).orEmpty().asList() +
                streams.getHighResolutionOutputSizes(fmt).orEmpty().asList()).distinct() else emptyList()
            appendLine("$tag sizes with min frame/stall time ns: ${sizes.joinToString { size ->
                "${size}=${streams.getOutputMinFrameDuration(fmt,size)}/${streams.getOutputStallDuration(fmt,size)}"
            }.ifEmpty { "unavailable" }}")
        }
        appendLine("Burst capture capability ${C.REQUEST_AVAILABLE_CAPABILITIES_BURST_CAPTURE in caps} · pipeline max depth ${c.get(C.REQUEST_PIPELINE_MAX_DEPTH)} · hardware sync latency ${c.get(C.SYNC_MAX_LATENCY)}")
        appendLine("Reprocessing inputs ${streams.inputFormats.contentToString()} · YUV reprocessing ${C.REQUEST_AVAILABLE_CAPABILITIES_YUV_REPROCESSING in caps} · private reprocessing ${C.REQUEST_AVAILABLE_CAPABILITIES_PRIVATE_REPROCESSING in caps} · eligible for still ZSL hint $halZsl")
        appendLine("ISP noise reduction ${c.get(C.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES)?.contentToString()} · edge ${c.get(C.EDGE_AVAILABLE_EDGE_MODES)?.contentToString()} · hot-pixel ${c.get(C.HOT_PIXEL_AVAILABLE_HOT_PIXEL_MODES)?.contentToString()}")
        appendLine("ISP tonemap modes ${c.get(C.TONEMAP_AVAILABLE_TONE_MAP_MODES)?.contentToString()} · shading ${c.get(C.SHADING_AVAILABLE_MODES)?.contentToString()} · shading map modes ${c.get(C.STATISTICS_INFO_AVAILABLE_LENS_SHADING_MAP_MODES)?.contentToString()}")
        appendLine("Lens intrinsics ${c.get(C.LENS_INTRINSIC_CALIBRATION)?.contentToString()} · distortion coefficients ${c.get(C.LENS_DISTORTION)?.contentToString()}")
        appendLine("CFA ${c.get(C.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT)} · black pattern ${c.get(C.SENSOR_BLACK_LEVEL_PATTERN)} · white level ${c.get(C.SENSOR_INFO_WHITE_LEVEL)}")
        appendLine("Color transforms ${c.get(C.SENSOR_COLOR_TRANSFORM1)} / ${c.get(C.SENSOR_COLOR_TRANSFORM2)} · forward matrices ${c.get(C.SENSOR_FORWARD_MATRIX1)} / ${c.get(C.SENSOR_FORWARD_MATRIX2)}")
        appendLine("Sensor calibration ${c.get(C.SENSOR_CALIBRATION_TRANSFORM1)} / ${c.get(C.SENSOR_CALIBRATION_TRANSFORM2)} · illuminants ${c.get(C.SENSOR_REFERENCE_ILLUMINANT1)} / ${c.get(C.SENSOR_REFERENCE_ILLUMINANT2)}")
        appendLine("AE steps ${c.get(C.CONTROL_AE_COMPENSATION_RANGE)} × ${c.get(C.CONTROL_AE_COMPENSATION_STEP)} EV · hardware digital zoom limit ${c.get(C.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM)}")
    }
}

/** One selected camera binding plus the lens characteristics it runs on. */
internal data class LensRoute(
    val selection: PolicySelection,
    /** Lens whose characteristics, streams and controls describe the active binding. */
    val lens: Lens,
    /** Optical module that provides the current field of view (may be null when unmapped). */
    val module: Lens?,
)

/**
 * Android adapter around the pure-Kotlin [LensPolicy]. Discovery reads every
 * public camera and every physical member from Camera2, then classifies
 * modules from their runtime focal length, sensor size, stream support and
 * focus range. No device model or camera ID is special-cased.
 */
internal class LensInventory(private val manager: CameraManager) {
    val devices: List<Lens> = manager.cameraIdList.mapNotNull { id ->
        runCatching { Lens(id, manager.getCameraCharacteristics(id)) }.getOrNull()
    }
    private val memberIds = devices.flatMap { it.c.physicalCameraIds.toList() }.distinct()
    private val memberLenses: List<Lens> = memberIds.mapNotNull { id ->
        devices.firstOrNull { it.id == id } ?: runCatching { Lens(id, manager.getCameraCharacteristics(id)) }.getOrNull()
    }
    private val lensById: Map<String, Lens> = (devices + memberLenses).associateBy { it.id }
    private val policy = LensPolicy(lensById.values.map(::descriptor))
    private val pinnedIds: Set<String> = policy.modules.filter { it.pinned }.map { it.id }.toSet()

    private fun descriptor(lens: Lens): CameraDescriptor {
        val c = lens.c
        val zoom = lens.zoomRange
        return CameraDescriptor(
            id = lens.id,
            facing = c.get(C.LENS_FACING) ?: -1,
            physicalIds = c.physicalCameraIds.toList(),
            power = lens.horizontalPower,
            equivalentFocal = lens.equivalent,
            jpegPixels = lens.jpeg?.let { it.width.toLong() * it.height } ?: 0L,
            sensorArea = lens.sensor?.let { it.width * it.height } ?: 0f,
            hasAf = lens.afModes.any { it != R.CONTROL_AF_MODE_OFF },
            minFocusDiopters = lens.minFocusDiopters,
            hasPreview = lens.preview != null,
            hasJpeg = lens.jpeg != null,
            zoomMin = zoom?.takeIf { R.CONTROL_ZOOM_RATIO in lens.c.availableCaptureRequestKeys }?.lower,
            zoomMax = zoom?.takeIf { R.CONTROL_ZOOM_RATIO in lens.c.availableCaptureRequestKeys }?.upper,
            logicalMultiCamera = C.REQUEST_AVAILABLE_CAPABILITIES_LOGICAL_MULTI_CAMERA in lens.caps,
            capabilities = lens.caps,
        )
    }

    val main: Lens? get() = policy.main?.let { lensById[it.id] }
    val ultra: Lens? get() = policy.widest?.let { lensById[it.id] }
    val tele: Lens? get() = policy.teleModules.lastOrNull()?.let { lensById[it.id] }
    val logical: Lens? get() = policy.main?.parentId?.let { lensById[it] }
    val seamlessSupported: Boolean get() = policy.logicalSeamlessSupported

    fun isPinned(lens: Lens?): Boolean = lens != null && lens.id in pinnedIds
    fun minimumZoom(): Float = policy.minimumZoom
    fun transitionZooms(): List<Float> = policy.transitionZooms()
    fun equivalentFocal(zoom: Float): Float = policy.equivalentFocal(zoom)
    fun macroCandidates(): List<MacroModule> = policy.macroCandidates()
    fun mainMinFocusDiopters(): Float = policy.mainMinFocusDiopters()
    fun supportsSoftwareMacro(): Boolean = policy.supportsSoftwareMacro()
    fun createMacroController(): MacroController =
        MacroController(macroCandidates(), mainMinFocusDiopters(), softwareCapable = supportsSoftwareMacro())

    /** Largest JPEG pixel count advertised by [moduleId], or 0 when unknown. */
    fun jpegPixelsOf(moduleId: String?): Long =
        policy.modules.firstOrNull { it.id == moduleId }?.jpegPixels ?: 0L

    /**
     * Resolve the active camera binding for [zoom].
     *
     * [unavailable] contains failed optical module IDs (or a logical camera ID
     * after a seamless HAL zoom rejection, which disables only seamless routing).
     * [unavailableOpen] contains Camera2 device IDs that could not be opened at
     * all, which also disables their pinned physical members.
     * [softwareMagnification] scales framing beyond the optical route while the
     * software close-focus assist is engaged; it never changes module choice.
     */
    fun select(
        zoom: Float,
        settled: Boolean = true,
        currentModuleId: String? = null,
        macroModuleId: String? = null,
        unavailable: Set<String> = emptySet(),
        unavailableOpen: Set<String> = emptySet(),
        softwareMagnification: Float = 1f,
    ): LensRoute? {
        val blocked = if (unavailableOpen.isEmpty()) unavailable else {
            unavailable + unavailableOpen +
                policy.modules.filter { m -> (m.parentId ?: m.id) in unavailableOpen }.map { it.id }
        }
        val baseSelection = policy.select(zoom, settled, currentModuleId, macroModuleId, blocked) ?: return null
        val rawSelection = magnify(baseSelection, softwareMagnification)
        if (!rawSelection.seamless && rawSelection.moduleId in blocked) return null
        val lens = lensById[rawSelection.characteristicsId]
            ?: lensById[rawSelection.moduleId]
            ?: lensById[rawSelection.openId]
            ?: return null
        // Pinned physical streams can have a narrower native aspect than the
        // preview; account for that only in preview/gesture coordinates.
        val selection = if (rawSelection.pinPhysicalId != null)
            rawSelection.copy(previewCrop = (rawSelection.crop * lens.previewWidthFraction).coerceAtLeast(1f))
        else rawSelection
        return LensRoute(selection, lens, lensById[selection.moduleId])
    }

    /** Key to mark unavailable when binding [route] fails. */
    fun failureKey(route: LensRoute): String =
        if (route.selection.seamless) route.selection.openId else route.selection.moduleId

    /**
     * Apply software-macro magnification to a selection without altering optical
     * routing. Seamless selections grow their HAL zoom toward the advertised cap;
     * anything the cap refuses folds back into crop so total framing stays honest.
     */
    private fun magnify(selection: PolicySelection, gain: Float): PolicySelection {
        if (!gain.isFinite() || gain <= 1f + SOFTWARE_MAGNIFICATION_EPS) return selection
        val hal = selection.halZoom
        var effective = gain
        var outHal = hal
        if (hal != null && hal > 0f) {
            val ceiling = policy.seamlessMaxZoom ?: Float.POSITIVE_INFINITY
            val floor = policy.seamlessMinZoom ?: 0f
            val target = (hal * gain).coerceIn(floor, ceiling)
            outHal = target
            val delivered = if (target / hal > SOFTWARE_MAGNIFICATION_EPS) target / hal else gain
            effective = gain / delivered.coerceAtLeast(SOFTWARE_MAGNIFICATION_EPS)
        }
        val scale = effective.coerceAtLeast(1f)
        return selection.copy(halZoom = outHal, crop = selection.crop * scale, previewCrop = selection.previewCrop * scale)
    }

    private fun extensions(id: String): String = runCatching {
        val c = manager.getCameraExtensionCharacteristics(id)
        c.supportedExtensions.joinToString { extension ->
            "$extension JPEG ${c.getExtensionSupportedSizes(extension,ImageFormat.JPEG).joinToString()}"
        }.ifEmpty { "none" }
    }.getOrDefault("unavailable")

    fun report(): String = buildString {
        appendLine("${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL} · Android ${android.os.Build.VERSION.RELEASE} (API ${android.os.Build.VERSION.SDK_INT})")
        appendLine("Camera2 public IDs: ${devices.joinToString { it.id }}")
        appendLine("Concurrent camera sets: ${runCatching { manager.concurrentCameraIds }.getOrDefault(emptySet())}")
        append(policy.describe())
        appendLine("Lens facing 0 = front, 1 = back. Stabilization 0 = off, 1 = on. AF 0 = off, 1 = auto, 4 = continuous picture.")
        for (lens in devices) {
            appendLine()
            append(lens.describe())
            appendLine("Camera extensions ${extensions(lens.id)}")
            for (id in lens.c.physicalCameraIds.sorted()) {
                appendLine("Physical member $id of logical ${lens.id}")
                lensById[id]?.let { append(it.describe()) }
            }
        }
    }
}
