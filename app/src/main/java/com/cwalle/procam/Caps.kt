package com.cwalle.procam

import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureRequest
import android.util.Range
import android.util.Size
import java.util.Locale
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.roundToInt

/** Everything the app learned about one camera from a capability scan. */
class CamInfo(val id: String, private val ch: CameraCharacteristics) {
    val front = ch.get(CameraCharacteristics.LENS_FACING) == CameraMetadata.LENS_FACING_FRONT
    val hwLevel = ch.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL) ?: -1
    private val caps = ch.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)?.toSet() ?: emptySet()
    val manualSensor = CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR in caps
    val manualPost = CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_POST_PROCESSING in caps
    val raw = CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_RAW in caps
    val burst = CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_BURST_CAPTURE in caps
    val logicalMulti = CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_LOGICAL_MULTI_CAMERA in caps

    val isoRange: Range<Int> = ch.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE) ?: Range(100, 1600)
    val expRange: Range<Long> = ch.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE) ?: Range(100_000L, 100_000_000L)
    val minFocus = ch.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f
    val manualFocus = minFocus > 0f && manualSensor
    val focal = ch.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull() ?: 0f
    val apertures = ch.get(CameraCharacteristics.LENS_INFO_AVAILABLE_APERTURES) ?: FloatArray(0)
    private val physical = ch.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
    val eq35: Int = if (physical != null && physical.width > 0f && focal > 0f)
        (focal * 43.27f / hypot(physical.width, physical.height)).roundToInt() else 0
    val sensorOrientation = ch.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
    val active: Rect = ch.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE) ?: Rect(0, 0, 4000, 3000)
    val compRange: Range<Int> = ch.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE) ?: Range(0, 0)
    val compStep: Double = ch.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP)?.toDouble() ?: (1.0 / 3)
    val awbModes: List<Int> = ch.get(CameraCharacteristics.CONTROL_AWB_AVAILABLE_MODES)?.toList()
        ?: listOf(CameraMetadata.CONTROL_AWB_MODE_AUTO)
    private val afModes = ch.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES)?.toList() ?: emptyList()
    val afMode = when {
        CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE in afModes -> CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE
        CameraMetadata.CONTROL_AF_MODE_AUTO in afModes -> CameraMetadata.CONTROL_AF_MODE_AUTO
        else -> CameraMetadata.CONTROL_AF_MODE_OFF
    }
    val maxAfRegions = ch.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AF) ?: 0
    val maxAeRegions = ch.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AE) ?: 0
    val ois = ch.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION)
        ?.contains(CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON) == true
    private val faceModes = ch.get(CameraCharacteristics.STATISTICS_INFO_AVAILABLE_FACE_DETECT_MODES)?.toList() ?: emptyList()
    val faceMode = when {
        CameraMetadata.STATISTICS_FACE_DETECT_MODE_SIMPLE in faceModes -> CameraMetadata.STATISTICS_FACE_DETECT_MODE_SIMPLE
        CameraMetadata.STATISTICS_FACE_DETECT_MODE_FULL in faceModes -> CameraMetadata.STATISTICS_FACE_DETECT_MODE_FULL
        else -> 0
    }
    val maxFaces = ch.get(CameraCharacteristics.STATISTICS_INFO_MAX_FACE_COUNT) ?: 0

    private val nrModes = ch.get(CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES)?.toList() ?: emptyList()
    private val edgeModes = ch.get(CameraCharacteristics.EDGE_AVAILABLE_EDGE_MODES)?.toList() ?: emptyList()
    private val abModes = ch.get(CameraCharacteristics.COLOR_CORRECTION_AVAILABLE_ABERRATION_MODES)?.toList() ?: emptyList()
    private val toneModes = ch.get(CameraCharacteristics.TONEMAP_AVAILABLE_TONE_MAP_MODES)?.toList() ?: emptyList()
    private val hotModes = ch.get(CameraCharacteristics.HOT_PIXEL_AVAILABLE_HOT_PIXEL_MODES)?.toList() ?: emptyList()
    private val shadeModes = ch.get(CameraCharacteristics.SHADING_AVAILABLE_MODES)?.toList() ?: emptyList()

    private val map = ch.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
    private val pSize = pick(map?.getOutputSizes(SurfaceTexture::class.java), 1920)
    private val aSize = pick(map?.getOutputSizes(ImageFormat.YUV_420_888), 800)
    private val jSize = pick(map?.getOutputSizes(ImageFormat.JPEG), Int.MAX_VALUE)
    val valid = pSize != null && aSize != null && jSize != null
    val previewSize: Size get() = pSize!!
    val analysisSize: Size get() = aSize!!
    val jpegSize: Size get() = jSize!!

    val label: String get() = when {
        front -> "FRONT"
        eq35 > 0 -> "${eq35}mm"
        else -> "CAM $id"
    }

    /** Highest-quality ISP processing for stills, only where the camera says it supports it. */
    fun applyQuality(b: CaptureRequest.Builder) {
        if (CameraMetadata.NOISE_REDUCTION_MODE_HIGH_QUALITY in nrModes)
            b.set(CaptureRequest.NOISE_REDUCTION_MODE, CameraMetadata.NOISE_REDUCTION_MODE_HIGH_QUALITY)
        if (CameraMetadata.EDGE_MODE_HIGH_QUALITY in edgeModes)
            b.set(CaptureRequest.EDGE_MODE, CameraMetadata.EDGE_MODE_HIGH_QUALITY)
        if (CameraMetadata.COLOR_CORRECTION_ABERRATION_MODE_HIGH_QUALITY in abModes)
            b.set(CaptureRequest.COLOR_CORRECTION_ABERRATION_MODE, CameraMetadata.COLOR_CORRECTION_ABERRATION_MODE_HIGH_QUALITY)
        if (CameraMetadata.TONEMAP_MODE_HIGH_QUALITY in toneModes)
            b.set(CaptureRequest.TONEMAP_MODE, CameraMetadata.TONEMAP_MODE_HIGH_QUALITY)
        if (CameraMetadata.HOT_PIXEL_MODE_HIGH_QUALITY in hotModes)
            b.set(CaptureRequest.HOT_PIXEL_MODE, CameraMetadata.HOT_PIXEL_MODE_HIGH_QUALITY)
        if (CameraMetadata.SHADING_MODE_HIGH_QUALITY in shadeModes)
            b.set(CaptureRequest.SHADING_MODE, CameraMetadata.SHADING_MODE_HIGH_QUALITY)
    }

    fun report(): String {
        fun ok(v: Boolean) = if (v) "✓" else "✗"
        val mp = if (jSize != null) jSize.width * jSize.height / 1e6 else 0.0
        val sb = StringBuilder()
        sb.append("CAM $id · ${if (front) "FRONT" else "BACK"} · $label")
        if (apertures.isNotEmpty()) sb.append(" · f/").append(Caps.f1(apertures[0].toDouble()))
        sb.append('\n')
        sb.append("Hardware level: ${Caps.levelName(hwLevel)}\n")
        if (jSize != null) sb.append("Photo: ${jSize.width}×${jSize.height} (${Caps.f1(mp)} MP JPEG)\n")
        if (pSize != null) sb.append("Viewfinder: ${pSize.width}×${pSize.height}\n")
        sb.append("ISO ${isoRange.lower}–${isoRange.upper}\n")
        sb.append("Shutter ${Caps.fmtExp(expRange.lower)} – ${Caps.fmtExp(expRange.upper)}\n")
        sb.append("Focus: ${if (minFocus > 0f) "closest ${Caps.fmtFocus(minFocus)}" else "fixed"}\n")
        sb.append("Manual sensor ${ok(manualSensor)}  Manual focus ${ok(manualFocus)}\n")
        sb.append("RAW ${ok(raw)}  Burst ${ok(burst)}  OIS ${ok(ois)}\n")
        sb.append("Manual post-proc ${ok(manualPost)}  Multi-cam ${ok(logicalMulti)}\n")
        sb.append("EV comp ${Caps.f1(compRange.lower * compStep)} … +${Caps.f1(compRange.upper * compStep)}\n")
        sb.append("Faces: up to $maxFaces  AF regions $maxAfRegions\n")
        sb.append("HQ noise reduction ${ok(CameraMetadata.NOISE_REDUCTION_MODE_HIGH_QUALITY in nrModes)}  HQ sharpening ${ok(CameraMetadata.EDGE_MODE_HIGH_QUALITY in edgeModes)}\n")
        sb.append("WB: ${awbModes.joinToString(", ") { Caps.awbName(it) }}")
        return sb.toString()
    }

    private fun pick(sizes: Array<Size>?, maxW: Int): Size? {
        if (sizes == null || sizes.isEmpty()) return null
        val small = sizes.filter { it.width <= maxW }
        val four3 = small.filter { it.width * 3 == it.height * 4 }
        return four3.ifEmpty { small }.ifEmpty { sizes.toList() }.maxByOrNull { it.width.toLong() * it.height }
    }
}

object Caps {
    fun list(m: CameraManager): List<CamInfo> {
        val all = m.cameraIdList.mapNotNull { id ->
            try { CamInfo(id, m.getCameraCharacteristics(id)) } catch (e: Exception) { null }
        }.filter { it.valid }
        val back = all.filter { !it.front }.sortedBy { it.id.toIntOrNull() ?: 99 }
        return back + all.filter { it.front }.take(1)
    }

    fun f1(v: Double) = String.format(Locale.US, "%.1f", v)

    fun fmtExp(ns: Long): String =
        if (ns >= 400_000_000L) "${f1(ns / 1e9)}s" else "1/${max(1, (1e9 / ns).roundToInt())}"

    fun fmtFocus(diopters: Float): String = when {
        diopters <= 0.05f -> "∞"
        diopters < 1f -> "${f1(1.0 / diopters)}m"
        else -> "${(100f / diopters).roundToInt()}cm"
    }

    fun levelName(l: Int) = when (l) {
        CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_LEGACY -> "LEGACY"
        CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_LIMITED -> "LIMITED"
        CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_FULL -> "FULL"
        CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_3 -> "LEVEL 3 (best)"
        CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_EXTERNAL -> "EXTERNAL"
        else -> "?"
    }

    fun awbName(m: Int) = when (m) {
        CameraMetadata.CONTROL_AWB_MODE_OFF -> "OFF"
        CameraMetadata.CONTROL_AWB_MODE_AUTO -> "AUTO"
        CameraMetadata.CONTROL_AWB_MODE_INCANDESCENT -> "TUNGSTEN"
        CameraMetadata.CONTROL_AWB_MODE_FLUORESCENT -> "FLUOR"
        CameraMetadata.CONTROL_AWB_MODE_WARM_FLUORESCENT -> "WARM FL"
        CameraMetadata.CONTROL_AWB_MODE_DAYLIGHT -> "DAYLIGHT"
        CameraMetadata.CONTROL_AWB_MODE_CLOUDY_DAYLIGHT -> "CLOUDY"
        CameraMetadata.CONTROL_AWB_MODE_TWILIGHT -> "TWILIGHT"
        CameraMetadata.CONTROL_AWB_MODE_SHADE -> "SHADE"
        else -> "WB$m"
    }
}
