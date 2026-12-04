package dev.a55.lens

import android.graphics.ImageFormat
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCharacteristics as C
import android.hardware.camera2.CameraManager
import android.util.Size
import kotlin.math.abs
import kotlin.math.hypot

internal class Lens(val id: String, val c: C) {
    val zoomRange = c.get(C.CONTROL_ZOOM_RATIO_RANGE)
    val caps = c.get(C.REQUEST_AVAILABLE_CAPABILITIES)?.toSet().orEmpty()
    val streams = requireNotNull(c.get(C.SCALER_STREAM_CONFIGURATION_MAP))
    val focal = c.get(C.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull() ?: Float.NaN
    val sensor = c.get(C.SENSOR_INFO_PHYSICAL_SIZE)
    val horizontalPower = sensor?.let { focal / it.width } ?: Float.NaN
    val equivalent = sensor?.let { focal * hypot(36f, 24f) / hypot(it.width, it.height) } ?: Float.NaN
    val orientation = c.get(C.SENSOR_ORIENTATION) ?: 0
    val jpegSizes = (streams.getOutputSizes(ImageFormat.JPEG)?.toList().orEmpty() +
        streams.getHighResolutionOutputSizes(ImageFormat.JPEG)?.toList().orEmpty()).distinct()
    val jpeg = jpegSizes.maxByOrNull { area(it) }
    val raw = if (C.REQUEST_AVAILABLE_CAPABILITIES_RAW in caps)
        streams.getOutputSizes(ImageFormat.RAW_SENSOR)?.maxByOrNull { area(it) } else null
    val manual = C.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR in caps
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
        appendLine("AE steps ${c.get(C.CONTROL_AE_COMPENSATION_RANGE)} × ${c.get(C.CONTROL_AE_COMPENSATION_STEP)} EV · hardware digital zoom limit ${c.get(C.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM)}")
    }
}

internal class LensInventory(private val manager: CameraManager) {
    val devices = manager.cameraIdList.mapNotNull { id ->
        runCatching { Lens(id, manager.getCameraCharacteristics(id)) }.getOrNull()
    }
    private val rear = devices.filter { it.c.get(C.LENS_FACING) == C.LENS_FACING_BACK &&
        it.horizontalPower.isFinite() && it.jpeg != null && it.preview != null }
    private val direct = rear.filter { it.c.physicalCameraIds.isEmpty() }
    private val samsungA55 = android.os.Build.MODEL.startsWith("SM-A556",ignoreCase=true)
    val logical = rear.filter { !samsungA55 && it.c.physicalCameraIds.size > 1 && (it.zoomRange?.lower ?: 1f) < 1f }
        .maxByOrNull { it.c.physicalCameraIds.size }
    private val members = devices.flatMap { it.c.physicalCameraIds }.distinct().mapNotNull { id ->
        runCatching { Lens(id,manager.getCameraCharacteristics(id)) }.getOrNull()
    }.associateBy { it.id }
    private val physical = logical?.c?.physicalCameraIds.orEmpty().mapNotNull { members[it] }.filter {
        it.horizontalPower.isFinite() && it.jpeg!=null && it.preview!=null
    }.sortedBy { it.horizontalPower }
    val main = logical?.let { parent ->
        physical.minByOrNull { abs(it.horizontalPower/parent.horizontalPower-1f) }
    } ?: direct.maxByOrNull { it.jpeg!!.width.toLong() * it.jpeg.height }
    val ultra = (if (logical!=null) physical.firstOrNull() else direct.minByOrNull { it.horizontalPower })
        ?.takeIf { main != null && it.horizontalPower < main.horizontalPower * 0.8f }
    val tele = if (logical!=null) physical.lastOrNull()?.takeIf {
        main!=null && it.horizontalPower > main.horizontalPower*1.2f &&
            it.horizontalPower/main.horizontalPower <= TELE_HANDOFF
    } else null
    private val concurrent = runCatching { manager.concurrentCameraIds }.getOrDefault(emptySet())

    fun isPinned(lens: Lens?) = lens != null && physical.any { it.id==lens.id }
    fun cameraId(lens: Lens) = if (isPinned(lens)) logical!!.id else lens.id
    fun minimumZoom(): Float = if (logical!=null && ultra!=null && main!=null) {
        (ultra.horizontalPower/main.horizontalPower).coerceIn(.1f,1f)
    } else if (ultra!=null) .6f else 1f
    fun transitionZooms(): List<Float> = buildList {
        if (ultra!=null) add(MAIN_HANDOFF)
        if (tele!=null) add(TELE_HANDOFF)
    }

    fun route(z: Float): Lens? = when {
        usesUltrawide(z) -> ultra ?: main
        z >= TELE_HANDOFF && tele != null -> tele
        else -> main
    }
    fun crop(z: Float, l: Lens): Float {
        // Physical streams remain at 1×. Apply the same sensor-relative center crop
        // in preview, recorded video and the developed JPEG.
        val power = if (logical!=null) main?.horizontalPower ?: l.horizontalPower
            else ultra?.let { it.horizontalPower / .6f } ?: main?.horizontalPower ?: l.horizontalPower
        return (z * power / l.horizontalPower).coerceAtLeast(1f)
    }
    fun previewCrop(z: Float, l: Lens): Float {
        val crop = crop(z, l)
        // Camera2 can center-crop a physical sensor to produce the configured preview aspect.
        // The Pixel telephoto's 4:3 stream already magnifies its wider native still horizontally.
        return if (isPinned(l)) (crop * l.previewWidthFraction).coerceAtLeast(1f) else crop
    }

    fun equivalent(z: Float,lens: Lens): Float {
        // Report the horizontal field of view on a common main-sensor reference across modules.
        val reference = main?.equivalent
        return if (isPinned(lens) && reference != null) reference * z.coerceAtLeast(minimumZoom())
        else lens.equivalent * crop(z,lens)
    }

    fun label(camera: Lens?): String = when {
        camera == null -> ""
        camera.id == ultra?.id -> "Ultrawide"
        camera.id == tele?.id -> "Telephoto"
        else -> "Main"
    }

    private fun extensions(id: String): String = runCatching {
        val c = manager.getCameraExtensionCharacteristics(id)
        c.supportedExtensions.joinToString { extension ->
            "$extension JPEG ${c.getExtensionSupportedSizes(extension,ImageFormat.JPEG).joinToString()}"
        }.ifEmpty { "none" }
    }.getOrDefault("unavailable")

    fun report() = buildString {
        appendLine("${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL} · Android ${android.os.Build.VERSION.RELEASE} (API ${android.os.Build.VERSION.SDK_INT})")
        appendLine("Camera2 public IDs: ${devices.joinToString { it.id }}")
        appendLine("Concurrent camera sets: $concurrent")
        if (logical != null) appendLine("Logical rear: ${logical.id} · pinned physical UW ${ultra?.id}; main ${main?.id}; tele ${tele?.id} · application zoom ${minimumZoom()}–100 · transfer points ${transitionZooms()} · HAL zoom range ${logical.zoomRange}")
        else appendLine("Ultrawide: ${ultra?.id}; main: ${main?.id}. Threshold: ${MAIN_HANDOFF}×")
        appendLine("Lens facing 0 = front, 1 = back. Stabilization 0 = off, 1 = on. AF 0 = off, 1 = auto, 4 = continuous picture.")
        for (lens in devices) {
            appendLine()
            append(lens.describe())
            appendLine("Camera extensions ${extensions(lens.id)}")
            for (id in lens.c.physicalCameraIds.sorted()) {
                appendLine("Physical member $id of logical ${lens.id}")
                members[id]?.let { append(it.describe()) }
            }
        }
    }
}
