package dev.a55.lens

import android.graphics.ImageFormat
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCharacteristics as C
import android.hardware.camera2.CameraManager
import android.util.Size
import kotlin.math.abs
import kotlin.math.hypot

internal class Lens(val id: String, val c: C) {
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
        appendLine("AE steps ${c.get(C.CONTROL_AE_COMPENSATION_RANGE)} × ${c.get(C.CONTROL_AE_COMPENSATION_STEP)} EV · hardware digital zoom limit ${c.get(C.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM)}")
    }
}

internal class LensInventory(manager: CameraManager) {
    val devices = manager.cameraIdList.mapNotNull { id ->
        runCatching { Lens(id, manager.getCameraCharacteristics(id)) }.getOrNull()
    }
    // A logical camera may choose a different sensor internally at the same requested zoom.
    // Only independently openable physical rear cameras are used for this routing policy.
    private val rear = devices.filter { it.c.get(C.LENS_FACING) == C.LENS_FACING_BACK &&
        it.c.physicalCameraIds.isEmpty() && it.horizontalPower.isFinite() && it.jpeg != null && it.preview != null }
    val main = rear.maxByOrNull { it.jpeg!!.width.toLong() * it.jpeg.height }
    val ultra = rear.minByOrNull { it.horizontalPower }?.takeIf { main != null && it.horizontalPower < main.horizontalPower * 0.8f }
    private val concurrent = runCatching { manager.concurrentCameraIds }.getOrDefault(emptySet())
    fun route(z: Float): Lens? = if (usesUltrawide(z)) ultra else main
    fun crop(z: Float, l: Lens): Float {
        // Anchor the wide end of the user scale to the full ultrawide FOV.
        val power = ultra?.let { it.horizontalPower / 0.6f } ?: main?.horizontalPower ?: l.horizontalPower
        return (z * power / l.horizontalPower).coerceAtLeast(1f)
    }
    fun report() = buildString {
        appendLine("${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL} · Android ${android.os.Build.VERSION.RELEASE} (API ${android.os.Build.VERSION.SDK_INT})")
        appendLine("Camera2 public IDs: ${devices.joinToString { it.id }}")
        appendLine("Concurrent camera sets: $concurrent")
        appendLine("Ultrawide: ${ultra?.id}; main: ${main?.id}. Threshold: ${MAIN_HANDOFF}×")
        appendLine("Lens facing 0 = front, 1 = back. Stabilization 0 = off, 1 = on. AF 0 = off, 1 = auto, 4 = continuous picture.")
        for (lens in devices) { appendLine(); append(lens.describe()) }
    }
}
