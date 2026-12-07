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
    val halZsl = android.hardware.camera2.CaptureRequest.CONTROL_ENABLE_ZSL in c.availableCaptureRequestKeys &&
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

internal class LensInventory(private val manager: CameraManager) {
    val devices = manager.cameraIdList.mapNotNull { id ->
        runCatching { Lens(id, manager.getCameraCharacteristics(id)) }.getOrNull()
    }
    private val rear = devices.filter { it.c.get(C.LENS_FACING) == C.LENS_FACING_BACK &&
        it.horizontalPower.isFinite() && it.jpeg != null && it.preview != null }
    private val direct = rear.filter { it.c.physicalCameraIds.isEmpty() }
    private val samsungA55 = android.os.Build.MODEL.startsWith("SM-A556",ignoreCase=true)
    private val realme8FiveG = android.os.Build.MODEL.startsWith("RMX3241",ignoreCase=true) ||
        android.os.Build.MODEL.equals("realme 8 5G",ignoreCase=true)
    private val samsungS20Fe = android.os.Build.MODEL.uppercase(java.util.Locale.ROOT).let {
        it.startsWith("SM-G780") || it.startsWith("SM-G781")
    }
    private val pixel10 = android.os.Build.MANUFACTURER.equals("Google",true) && android.os.Build.MODEL=="Pixel 10"
    private val simulated=samsungA55 || pixel10
    val logical = rear.filter { !samsungA55 && !realme8FiveG && it.c.physicalCameraIds.size > 1 }
        .maxByOrNull { it.c.physicalCameraIds.size }
    private val members = devices.flatMap { it.c.physicalCameraIds }.distinct().mapNotNull { id ->
        runCatching { Lens(id,manager.getCameraCharacteristics(id)) }.getOrNull()
    }.associateBy { it.id }
    private val physical = logical?.c?.physicalCameraIds.orEmpty().mapNotNull { members[it] }.filter {
        it.horizontalPower.isFinite() && it.jpeg!=null && it.preview!=null
    }.sortedBy { it.horizontalPower }
    val main = if (realme8FiveG) rear.maxByOrNull { it.jpeg!!.width.toLong() * it.jpeg.height }
        else logical?.let { parent ->
        physical.minByOrNull { abs(it.horizontalPower/parent.horizontalPower-1f) }
    } ?: direct.maxByOrNull { it.jpeg!!.width.toLong() * it.jpeg.height } ?: logical ?: rear.firstOrNull()
    val ultra = (if (logical!=null) physical.firstOrNull() else direct.minByOrNull { it.horizontalPower })
        ?.takeIf { main != null && it.horizontalPower < main.horizontalPower * 0.8f }
    val tele = if (logical!=null) physical.lastOrNull()?.takeIf {
        main!=null && it.horizontalPower > main.horizontalPower*1.2f &&
            it.horizontalPower/main.horizontalPower <= TELE_HANDOFF
    } else null
    // Distinct continuous-zoom routes, including intermediate and long telephoto modules.
    // Exclude macro/depth-only and other auxiliary cameras that cannot supply these public streams.
    private val candidates=(physical+direct).distinctBy { it.id }.filter {
        C.REQUEST_AVAILABLE_CAPABILITIES_BACKWARD_COMPATIBLE in it.caps || it in physical
    }.sortedBy { it.horizontalPower }
    private val opticalRoutes=buildList<Lens> {
        for(l in candidates) {
            val previous=lastOrNull()
            if(previous==null || l.horizontalPower/previous.horizontalPower>=1.08f) add(l)
            else if(l.id==main?.id || (previous.id!=main?.id && l.jpeg!!.width>previous.jpeg!!.width)) {
                removeAt(lastIndex);add(l)
            }
        }
        if(isEmpty()) main?.let(::add)
    }
    private fun nativeRatio(l:Lens)=l.horizontalPower/(main?.horizontalPower ?: l.horizontalPower)
    private val s20FeTeleRoutes = if(samsungS20Fe) opticalRoutes.filter { nativeRatio(it)>1.2f } else emptyList()
    private val concurrent = runCatching { manager.concurrentCameraIds }.getOrDefault(emptySet())

    fun isPinned(lens: Lens?) = lens != null && physical.any { it.id==lens.id }
    fun cameraId(lens: Lens) = if (isPinned(lens)) logical!!.id else lens.id
    fun minimumZoom(): Float = if (realme8FiveG) 1f
        else if (samsungS20Fe && ultra!=null) .5f
        else if (!simulated) opticalRoutes.firstOrNull()?.let(::nativeRatio) ?: 1f
        else if (logical!=null && ultra!=null && main!=null) {
        (ultra.horizontalPower/main.horizontalPower).coerceIn(.1f,1f)
    } else if (ultra!=null) .6f else 1f
    private fun s20FeHandoff(lens: Lens) = if (lens==s20FeTeleRoutes.firstOrNull()) 3f else nativeRatio(lens).coerceAtLeast(3f)

    fun transitionZooms(): List<Float> = if (realme8FiveG) emptyList()
        else if (samsungS20Fe) s20FeTeleRoutes.map(::s20FeHandoff)
        else if (!simulated) opticalRoutes.drop(1).map(::nativeRatio) else buildList {
        if (ultra!=null) add(MAIN_HANDOFF)
        if (tele!=null) add(TELE_HANDOFF)
    }

    fun route(z: Float): Lens? = if(realme8FiveG) main
        else if(samsungS20Fe) {
        if(z<1f) ultra ?: main else s20FeTeleRoutes.lastOrNull { s20FeHandoff(it)<=z } ?: main
    }
        else if(!simulated) opticalRoutes.lastOrNull { nativeRatio(it)<=z }
        ?: opticalRoutes.firstOrNull() else when {
        usesUltrawide(z) -> ultra ?: main
        z >= TELE_HANDOFF && tele != null -> tele
        else -> main
    }
    fun crop(z: Float, l: Lens): Float {
        // Physical streams remain at 1×. Apply the same sensor-relative center crop
        // in preview, recorded video and the developed JPEG.
        val power = if (!samsungA55) main?.horizontalPower ?: l.horizontalPower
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
        return if (samsungS20Fe) lens.equivalent * crop(z,lens)
        else if (!samsungA55 && reference != null) reference * z.coerceAtLeast(minimumZoom())
        else lens.equivalent * crop(z,lens)
    }

    fun label(camera: Lens?): String = when {
        camera == null -> ""
        realme8FiveG -> "Main"
        !simulated && nativeRatio(camera)<.93f -> "Ultrawide"
        !simulated && nativeRatio(camera)>1.08f -> "Telephoto"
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
        if (realme8FiveG) appendLine("Realme 8 5G route · main ${main?.id ?: "unavailable"} · digital zoom above 1×")
        else if (samsungS20Fe) appendLine("S20 FE routes · ultrawide ${ultra?.id ?: "unavailable"} · main ${main?.id ?: "unavailable"} · telephoto ${s20FeTeleRoutes.joinToString { "${it.id} at ${s20FeHandoff(it)}× (native ${nativeRatio(it)}×)" }.ifEmpty { "unavailable" }}")
        else if (!simulated) appendLine("Measured FOV routes from widest to longest: ${opticalRoutes.joinToString { "${it.id} at ${nativeRatio(it)}×" }}")
        else if (logical != null) appendLine("Logical rear: ${logical.id} · pinned physical UW ${ultra?.id}; main ${main?.id}; tele ${tele?.id} · application zoom ${minimumZoom()}–100 · transfer points ${transitionZooms()} · HAL zoom range ${logical.zoomRange}")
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
