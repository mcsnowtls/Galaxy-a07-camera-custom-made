package com.helioraw.camera.camera

import android.graphics.ImageFormat
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.params.DynamicRangeProfiles
import android.media.MediaCodec
import android.os.Build
import android.util.Range
import android.util.Rational
import android.util.Size

data class CameraCapabilities(
    val cameraId: String,
    val lensFacing: Int,
    val hardwareLevel: Int,
    val hardwareLevelName: String,
    val sensorOrientation: Int,
    val aperture: Float?,
    val supportsRaw: Boolean,
    val rawSize: Size?,
    val maxYuvSize: Size?,
    val cfaPattern: Int,
    val cfaName: String,
    val supportsManualSensor: Boolean,
    val isoRange: Range<Int>,
    val exposureRangeNs: Range<Long>,
    val aeCompensationRange: Range<Int>,
    val aeCompensationStep: Rational,
    val supportsAeLock: Boolean,
    val minFocusDistance: Float,
    val availableEdgeModes: Set<Int>,
    val availableNrModes: Set<Int>,
    val availableAberrationModes: Set<Int>,
    val availableHotPixelModes: Set<Int>,
    val availableDistortionModes: Set<Int>,
    val availableEffectModes: Set<Int>,
    val availableFaceDetectModes: Set<Int>,
    val availableTonemapModes: Set<Int>,
    val maxTonemapPoints: Int,
    val videoSizes: List<Size>,
    val previewSizes: List<Size>,
    val fpsRanges: List<Range<Int>>,
    val supportsHlg10: Boolean,
    val hasOis: Boolean,
    val blackLevel: FloatArray,
    val whiteLevel: Float,
    val characteristics: CameraCharacteristics
) {
    val isFrontCamera: Boolean get() = lensFacing == CameraCharacteristics.LENS_FACING_FRONT
    val facingLabel: String get() = if (isFrontCamera) "SELFIE" else "REAR"
    val supportsFixedFocus: Boolean get() = minFocusDistance <= 0f
    val supportsEdgeOff: Boolean get() = CameraMetadata.EDGE_MODE_OFF in availableEdgeModes
    val supportsNrOff: Boolean get() = CameraMetadata.NOISE_REDUCTION_MODE_OFF in availableNrModes
    val supportsNrMinimal: Boolean get() = CameraMetadata.NOISE_REDUCTION_MODE_MINIMAL in availableNrModes
    val supportsAberrationOff: Boolean get() = CameraMetadata.COLOR_CORRECTION_ABERRATION_MODE_OFF in availableAberrationModes
    val supportsHotPixelOff: Boolean get() = CameraMetadata.HOT_PIXEL_MODE_OFF in availableHotPixelModes
    val supportsDistortionOff: Boolean get() = CameraMetadata.DISTORTION_CORRECTION_MODE_OFF in availableDistortionModes
    val supportsEffectOff: Boolean get() = CameraMetadata.CONTROL_EFFECT_MODE_OFF in availableEffectModes
    val supportsFaceDetectOff: Boolean get() = CameraMetadata.STATISTICS_FACE_DETECT_MODE_OFF in availableFaceDetectModes
    val supportsTonemapCurve: Boolean get() = CameraMetadata.TONEMAP_MODE_CONTRAST_CURVE in availableTonemapModes
    val bestStillSize: Size? get() = if (supportsRaw) rawSize else maxYuvSize
    val maxFpsSupported: Int get() = fpsRanges.maxOfOrNull { it.upper } ?: 30

    fun pickBestVideoSize(preferredWidth: Int = 1920, preferredHeight: Int = 1080): Size {
        val exact = videoSizes.firstOrNull { it.width == preferredWidth && it.height == preferredHeight }
        if (exact != null) return exact
        val capped = videoSizes.firstOrNull { it.width <= preferredWidth && it.height <= preferredHeight }
        return capped ?: videoSizes.firstOrNull() ?: Size(1920, 1080)
    }

    fun pickBestFpsRange(targetFps: Int): Range<Int> {
        val clamped = targetFps.coerceAtMost(maxFpsSupported)
        val exactFixed = fpsRanges.firstOrNull { it.lower == clamped && it.upper == clamped }
        if (exactFixed != null) return exactFixed
        val exactUpper = fpsRanges.filter { it.upper == clamped }.maxByOrNull { it.lower }
        if (exactUpper != null) return exactUpper
        val bestBelow = fpsRanges.filter { it.upper <= targetFps }.maxWithOrNull(compareBy({ it.upper }, { it.lower }))
        return bestBelow ?: fpsRanges.maxWithOrNull(compareBy({ it.upper }, { it.lower })) ?: Range(30, 30)
    }

    fun evToCompensationStep(targetEv: Double): Int {
        val step = aeCompensationStep.toDouble()
        if (step <= 0.0 || aeCompensationRange.lower >= aeCompensationRange.upper) return 0
        return Math.round(targetEv / step).toInt()
            .coerceIn(aeCompensationRange.lower, aeCompensationRange.upper)
    }

    companion object {
        fun hasFrontCamera(manager: CameraManager): Boolean =
            manager.cameraIdList.any { id ->
                manager.getCameraCharacteristics(id)
                    .get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_FRONT
            }

        fun probeBackCamera(manager: CameraManager): CameraCapabilities =
            probeCamera(manager, CameraCharacteristics.LENS_FACING_BACK)

        fun probeFrontCamera(manager: CameraManager): CameraCapabilities =
            probeCamera(manager, CameraCharacteristics.LENS_FACING_FRONT)

        fun probeCamera(manager: CameraManager, lensFacing: Int): CameraCapabilities {
            val matching = manager.cameraIdList.filter { id ->
                manager.getCameraCharacteristics(id)
                    .get(CameraCharacteristics.LENS_FACING) == lensFacing
            }
            val selectedId = if (matching.isNotEmpty()) {
                matching.maxWithOrNull(compareBy(
                    { id ->
                        val ch = manager.getCameraCharacteristics(id)
                        val capsArr = ch.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: IntArray(0)
                        if (capsArr.contains(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_RAW)) 1 else 0
                    },
                    { id ->
                        val hw = manager.getCameraCharacteristics(id)
                            .get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL) ?: 0
                        when (hw) {
                            CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_3 -> 4
                            CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_FULL -> 3
                            CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_LIMITED -> 2
                            CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_LEGACY -> 1
                            else -> 0
                        }
                    },
                    { id ->
                        val map = manager.getCameraCharacteristics(id)
                            .get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                        val rawPx = map?.getOutputSizes(ImageFormat.RAW_SENSOR)
                            ?.maxOfOrNull { it.width.toLong() * it.height.toLong() } ?: 0L
                        val yuvPx = map?.getOutputSizes(ImageFormat.YUV_420_888)
                            ?.maxOfOrNull { it.width.toLong() * it.height.toLong() } ?: 0L
                        maxOf(rawPx, yuvPx)
                    }
                )) ?: matching.first()
            } else {
                manager.cameraIdList.first()
            }

            val c = manager.getCameraCharacteristics(selectedId)
            val actualFacing = c.get(CameraCharacteristics.LENS_FACING) ?: lensFacing
            val hwLevel = c.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL) ?: 0
            val hwName = when (hwLevel) {
                CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_3 -> "LEVEL_3"
                CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_FULL -> "FULL"
                CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_LIMITED -> "LIMITED"
                CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_LEGACY -> "LEGACY"
                CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_EXTERNAL -> "EXTERNAL"
                else -> "LVL_$hwLevel"
            }

            val orient = c.get(CameraCharacteristics.SENSOR_ORIENTATION)
                ?: if (actualFacing == CameraCharacteristics.LENS_FACING_FRONT) 270 else 90
            val aperture = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_APERTURES)?.firstOrNull()
            val caps = c.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: IntArray(0)
            val supportsRawCap = caps.contains(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_RAW)
            val supportsManualSensor = caps.contains(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR)

            val map = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            val rawSize = map?.getOutputSizes(ImageFormat.RAW_SENSOR)
                ?.maxByOrNull { it.width.toLong() * it.height.toLong() }
            val maxYuvSize = map?.getOutputSizes(ImageFormat.YUV_420_888)
                ?.maxByOrNull { it.width.toLong() * it.height.toLong() }

            val cfa = c.get(CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT) ?: 0
            val cfaName = when (cfa) {
                CameraMetadata.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_RGGB -> "RGGB"
                CameraMetadata.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_GRBG -> "GRBG"
                CameraMetadata.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_GBRG -> "GBRG"
                CameraMetadata.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_BGGR -> "BGGR"
                else -> "MONO"
            }

            val isoRange = c.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE) ?: Range(25, 6400)
            val expRange = c.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)
                ?: Range(100_000L, 1_000_000_000L)
            val aeCompRange = c.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE) ?: Range(0, 0)
            val aeCompStep = c.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP) ?: Rational(1, 3)
            val supportsAeLock = c.get(CameraCharacteristics.CONTROL_AE_LOCK_AVAILABLE) ?: false
            val minFocus = c.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f

            val edgeModes = (c.get(CameraCharacteristics.EDGE_AVAILABLE_EDGE_MODES) ?: IntArray(0)).toSet()
            val nrModes = (c.get(CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES) ?: IntArray(0)).toSet()
            val abModes = (c.get(CameraCharacteristics.COLOR_CORRECTION_AVAILABLE_ABERRATION_MODES) ?: IntArray(0)).toSet()
            val hpModes = (c.get(CameraCharacteristics.HOT_PIXEL_AVAILABLE_HOT_PIXEL_MODES) ?: IntArray(0)).toSet()
            val distModes = (c.get(CameraCharacteristics.DISTORTION_CORRECTION_AVAILABLE_MODES) ?: IntArray(0)).toSet()
            val effModes = (c.get(CameraCharacteristics.CONTROL_AVAILABLE_EFFECTS) ?: IntArray(0)).toSet()
            val fdModes = (c.get(CameraCharacteristics.STATISTICS_INFO_AVAILABLE_FACE_DETECT_MODES) ?: IntArray(0)).toSet()
            val tmModes = (c.get(CameraCharacteristics.TONEMAP_AVAILABLE_TONE_MAP_MODES) ?: IntArray(0)).toSet()
            val maxTmPts = c.get(CameraCharacteristics.TONEMAP_MAX_CURVE_POINTS) ?: 64

            val videoSizes = map?.getOutputSizes(MediaCodec::class.java)?.toList().orEmpty()
                .sortedByDescending { it.width.toLong() * it.height.toLong() }
            val previewSizes = map?.getOutputSizes(SurfaceTexture::class.java)?.toList().orEmpty()
                .sortedByDescending { it.width.toLong() * it.height.toLong() }
            val fpsRanges = (c.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES) ?: emptyArray()).toList()

            val supportsHlg10 = if (Build.VERSION.SDK_INT >= 33) {
                val tenBit = caps.contains(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_DYNAMIC_RANGE_TEN_BIT)
                val profiles = c.get(CameraCharacteristics.REQUEST_AVAILABLE_DYNAMIC_RANGE_PROFILES)?.supportedProfiles
                tenBit && (profiles?.contains(DynamicRangeProfiles.HLG10) == true)
            } else false

            val oisModes = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION) ?: IntArray(0)
            val hasOis = oisModes.any { it == CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON }

            val blPattern = c.get(CameraCharacteristics.SENSOR_BLACK_LEVEL_PATTERN)
            val blackLevel = FloatArray(4) { i -> blPattern?.getOffsetForIndex(i % 2, i / 2)?.toFloat() ?: 64f }
            val whiteLevel = (c.get(CameraCharacteristics.SENSOR_INFO_WHITE_LEVEL) ?: 1023).toFloat()

            return CameraCapabilities(
                cameraId = selectedId,
                lensFacing = actualFacing,
                hardwareLevel = hwLevel,
                hardwareLevelName = hwName,
                sensorOrientation = orient,
                aperture = aperture,
                supportsRaw = supportsRawCap && rawSize != null,
                rawSize = rawSize,
                maxYuvSize = maxYuvSize,
                cfaPattern = cfa,
                cfaName = cfaName,
                supportsManualSensor = supportsManualSensor,
                isoRange = isoRange,
                exposureRangeNs = expRange,
                aeCompensationRange = aeCompRange,
                aeCompensationStep = aeCompStep,
                supportsAeLock = supportsAeLock,
                minFocusDistance = minFocus,
                availableEdgeModes = edgeModes,
                availableNrModes = nrModes,
                availableAberrationModes = abModes,
                availableHotPixelModes = hpModes,
                availableDistortionModes = distModes,
                availableEffectModes = effModes,
                availableFaceDetectModes = fdModes,
                availableTonemapModes = tmModes,
                maxTonemapPoints = maxTmPts,
                videoSizes = videoSizes,
                previewSizes = previewSizes,
                fpsRanges = fpsRanges,
                supportsHlg10 = supportsHlg10,
                hasOis = hasOis,
                blackLevel = blackLevel,
                whiteLevel = whiteLevel,
                characteristics = c
            )
        }
    }
}
