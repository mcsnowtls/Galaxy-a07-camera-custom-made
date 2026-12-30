package com.helioraw.camera.camera

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureFailure
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.MeteringRectangle
import android.hardware.camera2.params.SessionConfiguration
import android.media.ExifInterface
import android.media.Image
import android.media.ImageReader
import android.net.Uri
import android.os.Handler
import android.os.HandlerThread
import android.os.ParcelFileDescriptor
import android.view.Surface
import com.helioraw.camera.gl.GlVideoEngine
import com.helioraw.camera.gl.RenderFlags
import com.helioraw.camera.imaging.DngWriter
import com.helioraw.camera.imaging.MediaSaver
import com.helioraw.camera.imaging.NativeProcessor
import com.helioraw.camera.video.VideoEncoder
import com.helioraw.camera.video.VideoProfile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

enum class PhotoOutputFormat { JPEG, PNG, RAW }

data class ManualSettings(
    val autoExposure: Boolean = true,
    val iso: Int = 100,
    val shutterNs: Long = 16_666_666L,
    val evCompSteps: Int = 0,
    val manualFocus: Boolean = false,
    val focusDistance: Float = 0f,
    val hdrBurstCount: Int = 7,
    val longExpTargetSec: Int = 30,
    val longExpSubFrameSec: Float = 0f,
    val longExpMode: Int = 0,
    val longExpDarkFrame: Boolean = false
)

interface CameraEvents {
    fun onStatus(msg: String)
    fun onMediaSaved(uri: Uri, summary: String)
    fun onLongExpProgress(elapsedSec: Float, targetSec: Float, frames: Int, preview: Bitmap?)
    fun onNightProgress(elapsedSec: Float, targetSec: Float, frames: Int)
    fun onError(err: String)
}

private data class PackedYuvFrame(
    val y: ByteBuffer,
    val u: ByteBuffer,
    val v: ByteBuffer,
    val width: Int,
    val height: Int,
    val timestamp: Long
)

class CameraController(
    private val context: Context,
    val caps: CameraCapabilities,
    private val events: CameraEvents,
    initialManual: ManualSettings = ManualSettings(),
    private val displayRotationDegrees: Int = 0
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val camManager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private val camThread = HandlerThread("HelioRaw-Cam2").apply { start() }
    private val camHandler = Handler(camThread.looper)
    private val sessionExecutor = Executors.newSingleThreadExecutor()

    // Rotation applied by the preview renderer, reversed from the sensor-to-display angle.
    private val previewRotationDegrees: Int = run {
        val sensorToDisplay = if (caps.isFrontCamera) {
            (caps.sensorOrientation + displayRotationDegrees) % 360
        } else {
            (caps.sensorOrientation - displayRotationDegrees + 360) % 360
        }
        (360 - sensorToDisplay) % 360
    }

    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var rawReader: ImageReader? = null
    private var yuvReader: ImageReader? = null
    private var glEngine: GlVideoEngine? = null
    private var encoder: VideoEncoder? = null
    private var videoPfd: ParcelFileDescriptor? = null

    private var lastCaptureResult: TotalCaptureResult? = null
    @Volatile private var lastFaceMeteringRect: android.graphics.Rect? = null
    @Volatile private var lastFaceMeteringUpdateMs: Long = 0L
    @Volatile private var tapFocusUntilMs: Long = 0L
    private var videoUri: Uri? = null

    @Volatile var manual = initialManual
    @Volatile var photoOutputFormat = PhotoOutputFormat.JPEG
    @Volatile var faceDetectionEnabled = false
    @Volatile var videoProfile = VideoProfile()
    @Volatile var renderFlags = RenderFlags()
        set(value) {
            field = value
            glEngine?.flags = value
        }

    private val isRecording = AtomicBoolean(false)
    private val isLongExposing = AtomicBoolean(false)
    private val isCapturing = AtomicBoolean(false)
    private val isClosed = AtomicBoolean(false)

    private var rawCallback: ((Image, TotalCaptureResult?) -> Unit)? = null
    private var yuvCallback: ((Image, TotalCaptureResult?) -> Unit)? = null
    private var activeFrameCancel: (() -> Unit)? = null
    private val pendingResults = HashMap<Long, TotalCaptureResult>()

    @SuppressLint("MissingPermission")
    fun open(previewSurface: Surface, pW: Int, pH: Int) {
        val vidSize = caps.pickBestVideoSize(videoProfile.size.width, videoProfile.size.height)
        val stillSize = if (caps.supportsRaw) caps.rawSize else caps.maxYuvSize
        val stillAspect = stillSize?.let { it.width.toFloat() / it.height.toFloat() }
        val previewSize = if (stillAspect != null && caps.previewSizes.isNotEmpty()) {
            caps.previewSizes
                .filter { it.width <= 1920 && it.height <= 1440 }
                .minByOrNull { kotlin.math.abs(it.width.toFloat() / it.height.toFloat() - stillAspect) }
                ?: caps.previewSizes.minByOrNull { kotlin.math.abs(it.width.toFloat() / it.height.toFloat() - stillAspect) }
                ?: vidSize
        } else vidSize
        val clampedFps = videoProfile.fps.coerceAtMost(caps.maxFpsSupported)
        videoProfile = videoProfile.copy(size = vidSize, fps = clampedFps)

        val engine = GlVideoEngine(
            cameraWidth = previewSize.width,
            cameraHeight = previewSize.height,
            mirrorPreview = caps.isFrontCamera,
            previewRotationDegrees = previewRotationDegrees
        )
        engine.flags = renderFlags
        engine.init(previewSurface, pW, pH)
        glEngine = engine

        if (caps.supportsRaw && caps.rawSize != null) {
            rawReader = ImageReader.newInstance(
                caps.rawSize.width, caps.rawSize.height, ImageFormat.RAW_SENSOR, 6
            ).apply {
                setOnImageAvailableListener({ reader ->
                    val img = reader.acquireNextImage() ?: return@setOnImageAvailableListener
                    val res = synchronized(pendingResults) { pendingResults.remove(img.timestamp) } ?: lastCaptureResult
                    val cb = rawCallback
                    if (cb != null && !isClosed.get()) {
                        cb(img, res)
                    } else {
                        img.close()
                    }
                }, camHandler)
            }
        } else if (caps.maxYuvSize != null) {
            yuvReader = ImageReader.newInstance(
                caps.maxYuvSize.width, caps.maxYuvSize.height, ImageFormat.YUV_420_888, 6
            ).apply {
                setOnImageAvailableListener({ reader ->
                    val img = reader.acquireNextImage() ?: return@setOnImageAvailableListener
                    val res = synchronized(pendingResults) { pendingResults.remove(img.timestamp) } ?: lastCaptureResult
                    val cb = yuvCallback
                    if (cb != null && !isClosed.get()) {
                        cb(img, res)
                    } else {
                        img.close()
                    }
                }, camHandler)
            }
        }

        camManager.openCamera(caps.cameraId, object : CameraDevice.StateCallback() {
            override fun onOpened(camera: CameraDevice) {
                if (isClosed.get()) {
                    camera.close()
                    return
                }
                cameraDevice = camera
                createSession()
                val pipeline = if (caps.supportsRaw) "RAW ${caps.cfaName}" else "YUV CLEAN"
                events.onStatus("Ready • ${caps.facingLabel} ${caps.hardwareLevelName} • $pipeline • preview ${previewSize.width}x${previewSize.height}")
            }
            override fun onDisconnected(camera: CameraDevice) {
                camera.close()
                cameraDevice = null
            }
            override fun onError(camera: CameraDevice, error: Int) {
                camera.close()
                cameraDevice = null
                if (!isClosed.get()) events.onError("Camera error $error")
            }
        }, camHandler)
    }

    fun updatePreviewSize(pW: Int, pH: Int) {
        glEngine?.updatePreviewSize(pW, pH)
    }

    private fun createSession() {
        val cam = cameraDevice ?: return
        val glSurf = glEngine?.cameraSurface ?: return
        val outputs = mutableListOf(OutputConfiguration(glSurf))
        rawReader?.surface?.let { outputs.add(OutputConfiguration(it)) }
        yuvReader?.surface?.let { outputs.add(OutputConfiguration(it)) }

        val cfg = SessionConfiguration(
            SessionConfiguration.SESSION_REGULAR,
            outputs,
            sessionExecutor,
            object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(session: CameraCaptureSession) {
                    if (isClosed.get()) {
                        session.close()
                        return
                    }
                    captureSession = session
                    startRepeatingPreview()
                }
                override fun onConfigureFailed(session: CameraCaptureSession) {
                    if (!isClosed.get()) events.onError("Camera2 session configure failed (${caps.facingLabel})")
                }
            }
        )
        try {
            cam.createCaptureSession(cfg)
        } catch (t: Throwable) {
            if (!isClosed.get()) events.onError("Session error: ${t.message}")
        }
    }

    fun applyPreviewSettings() {
        startRepeatingPreview()
    }

    /**
     * Focus and meter at a point in the displayed preview. Coordinates are normalized
     * view coordinates (0..1); the point is transformed back into sensor coordinates
     * using the exact preview rotation and front-camera mirror applied by the renderer.
     */
    fun focusAt(normalizedX: Float, normalizedY: Float) {
        val cam = cameraDevice ?: return
        val session = captureSession ?: return
        val surf = glEngine?.cameraSurface ?: return
        val active = caps.characteristics.get(android.hardware.camera2.CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE) ?: return
        val maxAf = caps.characteristics.get(android.hardware.camera2.CameraCharacteristics.CONTROL_MAX_REGIONS_AF) ?: 0
        val maxAe = caps.characteristics.get(android.hardware.camera2.CameraCharacteristics.CONTROL_MAX_REGIONS_AE) ?: 0
        if (maxAf <= 0 && maxAe <= 0) {
            events.onStatus("Tap focus unavailable on this camera")
            return
        }

        var x = normalizedX.coerceIn(0f, 1f)
        val y = normalizedY.coerceIn(0f, 1f)
        // Undo the front preview mirror first.
        if (caps.isFrontCamera) x = 1f - x
        // Undo the display rotation to map the tap into the unrotated sensor image.
        val sensorPoint = when (previewRotationDegrees) {
            90 -> Pair(y, 1f - x)
            180 -> Pair(1f - x, 1f - y)
            270 -> Pair(1f - y, x)
            else -> Pair(x, y)
        }
        val cx = active.left + (sensorPoint.first * active.width()).toInt()
        val cy = active.top + (sensorPoint.second * active.height()).toInt()
        val halfW = (active.width() * 0.055f).toInt().coerceAtLeast(1)
        val halfH = (active.height() * 0.055f).toInt().coerceAtLeast(1)
        val region = android.graphics.Rect(
            (cx - halfW).coerceAtLeast(active.left),
            (cy - halfH).coerceAtLeast(active.top),
            (cx + halfW).coerceAtMost(active.right),
            (cy + halfH).coerceAtMost(active.bottom)
        )
        if (region.isEmpty) return

        tapFocusUntilMs = android.os.SystemClock.elapsedRealtime() + 3000L
        lastFaceMeteringRect = android.graphics.Rect(region)
        lastFaceMeteringUpdateMs = tapFocusUntilMs
        camHandler.post {
            try {
                val base = cam.createCaptureRequest(if (isRecording.get()) CameraDevice.TEMPLATE_RECORD else CameraDevice.TEMPLATE_PREVIEW).apply {
                    addTarget(surf)
                    configureUnprocessedBase(this, forVideo = isRecording.get(), applyVideoToneCurve = true)
                    if (maxAf > 0 && !caps.supportsFixedFocus) {
                        set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_AUTO)
                        set(CaptureRequest.CONTROL_AF_REGIONS, arrayOf(MeteringRectangle(android.graphics.Rect(region), MeteringRectangle.METERING_WEIGHT_MAX)))
                        set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_START)
                    }
                    if (maxAe > 0) {
                        set(CaptureRequest.CONTROL_AE_REGIONS, arrayOf(MeteringRectangle(android.graphics.Rect(region), MeteringRectangle.METERING_WEIGHT_MAX)))
                    }
                }
                session.capture(base.build(), object : CameraCaptureSession.CaptureCallback() {
                    override fun onCaptureCompleted(s: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult) {
                        try {
                            val repeat = cam.createCaptureRequest(if (isRecording.get()) CameraDevice.TEMPLATE_RECORD else CameraDevice.TEMPLATE_PREVIEW).apply {
                                addTarget(surf)
                                configureUnprocessedBase(this, forVideo = isRecording.get(), applyVideoToneCurve = true)
                                if (maxAf > 0 && !caps.supportsFixedFocus) {
                                    set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_AUTO)
                                    set(CaptureRequest.CONTROL_AF_REGIONS, arrayOf(MeteringRectangle(android.graphics.Rect(region), MeteringRectangle.METERING_WEIGHT_MAX)))
                                    set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_IDLE)
                                }
                                if (maxAe > 0) set(CaptureRequest.CONTROL_AE_REGIONS, arrayOf(MeteringRectangle(android.graphics.Rect(region), MeteringRectangle.METERING_WEIGHT_MAX)))
                                if (isRecording.get()) {
                                    set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, caps.pickBestFpsRange(videoProfile.fps))
                                    set(CaptureRequest.CONTROL_AWB_LOCK, true)
                                }
                            }
                            session.setRepeatingRequest(repeat.build(), null, camHandler)
                            events.onStatus(if (caps.supportsFixedFocus) "Exposure metered at tap" else "Focusing at tap")
                        } catch (_: Throwable) { }
                    }
                }, camHandler)
            } catch (t: Throwable) {
                events.onError("Tap focus failed: ${t.message}")
            }
        }
    }


    private fun configureUnprocessedBase(b: CaptureRequest.Builder, forVideo: Boolean, applyVideoToneCurve: Boolean = forVideo) {
        // Zero artificial sharpening on both rear and front/selfie cameras
        if (caps.supportsEdgeOff) {
            b.set(CaptureRequest.EDGE_MODE, CameraMetadata.EDGE_MODE_OFF)
        }
        when {
            // Keep the video profile's explicit NR-off choice confined to video.
            // Still photos retain minimal ISP denoising; software burst processing handles
            // chroma noise while preserving luminance texture and avoiding waxy skin.
            forVideo && videoProfile.noiseReductionOff && caps.supportsNrOff ->
                b.set(CaptureRequest.NOISE_REDUCTION_MODE, CameraMetadata.NOISE_REDUCTION_MODE_OFF)
            caps.supportsNrMinimal ->
                b.set(CaptureRequest.NOISE_REDUCTION_MODE, CameraMetadata.NOISE_REDUCTION_MODE_MINIMAL)
            CameraMetadata.NOISE_REDUCTION_MODE_FAST in caps.availableNrModes ->
                b.set(CaptureRequest.NOISE_REDUCTION_MODE, CameraMetadata.NOISE_REDUCTION_MODE_FAST)
        }
        if (caps.supportsAberrationOff) {
            b.set(CaptureRequest.COLOR_CORRECTION_ABERRATION_MODE, CameraMetadata.COLOR_CORRECTION_ABERRATION_MODE_OFF)
        }
        if (caps.supportsHotPixelOff) {
            b.set(CaptureRequest.HOT_PIXEL_MODE, CameraMetadata.HOT_PIXEL_MODE_OFF)
        }
        if (caps.supportsDistortionOff) {
            b.set(CaptureRequest.DISTORTION_CORRECTION_MODE, CameraMetadata.DISTORTION_CORRECTION_MODE_OFF)
        }
        // Disable effects / beauty / face-retouch heuristics (critical for Samsung front cameras)
        if (caps.supportsEffectOff) {
            b.set(CaptureRequest.CONTROL_EFFECT_MODE, CameraMetadata.CONTROL_EFFECT_MODE_OFF)
        }
        val faceModes = caps.availableFaceDetectModes
        if (faceDetectionEnabled) {
            val faceMode = when {
                CameraMetadata.STATISTICS_FACE_DETECT_MODE_FULL in faceModes -> CameraMetadata.STATISTICS_FACE_DETECT_MODE_FULL
                CameraMetadata.STATISTICS_FACE_DETECT_MODE_SIMPLE in faceModes -> CameraMetadata.STATISTICS_FACE_DETECT_MODE_SIMPLE
                else -> CameraMetadata.STATISTICS_FACE_DETECT_MODE_OFF
            }
            b.set(CaptureRequest.STATISTICS_FACE_DETECT_MODE, faceMode)
        } else if (caps.supportsFaceDetectOff) {
            b.set(CaptureRequest.STATISTICS_FACE_DETECT_MODE, CameraMetadata.STATISTICS_FACE_DETECT_MODE_OFF)
            lastFaceMeteringRect = null
        }
        b.set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_AUTO)
        b.set(CaptureRequest.CONTROL_SCENE_MODE, CameraMetadata.CONTROL_SCENE_MODE_DISABLED)
        b.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_OFF)
        b.set(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_OFF)

        if (applyVideoToneCurve && caps.supportsTonemapCurve) {
            b.set(CaptureRequest.TONEMAP_MODE, CameraMetadata.TONEMAP_MODE_CONTRAST_CURVE)
            b.set(
                CaptureRequest.TONEMAP_CURVE,
                LogTonemapCurves.build(videoProfile.tonemapCurve, caps.maxTonemapPoints)
            )
        }

        if (caps.supportsRaw) {
            b.set(CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE, CameraMetadata.STATISTICS_LENS_SHADING_MAP_MODE_ON)
        }

        val m = manual
        if (m.autoExposure || !caps.supportsManualSensor) {
            b.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_ON)
            val clampedEv = m.evCompSteps.coerceIn(caps.aeCompensationRange.lower, caps.aeCompensationRange.upper)
            b.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, clampedEv)
        } else {
            b.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_OFF)
            b.set(CaptureRequest.SENSOR_SENSITIVITY, m.iso.coerceIn(caps.isoRange.lower, caps.isoRange.upper))
            b.set(CaptureRequest.SENSOR_EXPOSURE_TIME, m.shutterNs.coerceIn(caps.exposureRangeNs.lower, caps.exposureRangeNs.upper))
        }

        if (!caps.supportsFixedFocus) {
            if (m.manualFocus) {
                b.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_OFF)
                b.set(CaptureRequest.LENS_FOCUS_DISTANCE, m.focusDistance.coerceIn(0f, caps.minFocusDistance))
            } else {
                b.set(
                    CaptureRequest.CONTROL_AF_MODE,
                    if (forVideo) CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_VIDEO
                    else CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE
                )
            }
        }
        // Carry the latest detected face region into still-photo requests as well as preview.
        val faceRegion = lastFaceMeteringRect
        if (faceDetectionEnabled && faceRegion != null && !faceRegion.isEmpty) {
            val maxAf = caps.characteristics.get(android.hardware.camera2.CameraCharacteristics.CONTROL_MAX_REGIONS_AF) ?: 0
            val maxAe = caps.characteristics.get(android.hardware.camera2.CameraCharacteristics.CONTROL_MAX_REGIONS_AE) ?: 0
            if (maxAf > 0 && !caps.supportsFixedFocus && !m.manualFocus) {
                b.set(CaptureRequest.CONTROL_AF_REGIONS, arrayOf(MeteringRectangle(android.graphics.Rect(faceRegion), MeteringRectangle.METERING_WEIGHT_MAX)))
            }
            if (maxAe > 0 && m.autoExposure) {
                b.set(CaptureRequest.CONTROL_AE_REGIONS, arrayOf(MeteringRectangle(android.graphics.Rect(faceRegion), 850)))
            }
        }
    }

    private fun startRepeatingPreview() {
        if (isClosed.get()) return
        val cam = cameraDevice ?: return
        val session = captureSession ?: return
        val surf = glEngine?.cameraSurface ?: return

        try {
            val template = if (isRecording.get()) CameraDevice.TEMPLATE_RECORD else CameraDevice.TEMPLATE_PREVIEW
            val b = cam.createCaptureRequest(template).apply {
                addTarget(surf)
                configureUnprocessedBase(
                    this,
                    forVideo = isRecording.get(),
                    applyVideoToneCurve = true
                )
                if (isRecording.get()) {
                    set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, caps.pickBestFpsRange(videoProfile.fps))
                    set(CaptureRequest.CONTROL_AWB_LOCK, true)
                }
            }
            lateinit var previewCallback: CameraCaptureSession.CaptureCallback
            previewCallback = object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureCompleted(s: CameraCaptureSession, r: CaptureRequest, result: TotalCaptureResult) {
                    lastCaptureResult = result
                    val ts = result.get(CaptureResult.SENSOR_TIMESTAMP)
                    if (ts != null) {
                        synchronized(pendingResults) {
                            pendingResults[ts] = result
                            if (pendingResults.size > 24) {
                                pendingResults.keys.minOrNull()?.let { pendingResults.remove(it) }
                            }
                        }
                    }

                    // Use the detected face as the AF/AE metering target. This changes focus/metering only;
                    // no face retouching, smoothing, sharpening or synthetic detail is applied.
                    if (faceDetectionEnabled && android.os.SystemClock.elapsedRealtime() >= tapFocusUntilMs) {
                        val faces = result.get(CaptureResult.STATISTICS_FACES)
                        val face = faces?.filter { it.score >= 50 }
                            ?.maxByOrNull { it.bounds.width().toLong() * it.bounds.height().toLong() }
                        val bounds = face?.bounds
                        val maxAf = caps.characteristics.get(android.hardware.camera2.CameraCharacteristics.CONTROL_MAX_REGIONS_AF) ?: 0
                        val maxAe = caps.characteristics.get(android.hardware.camera2.CameraCharacteristics.CONTROL_MAX_REGIONS_AE) ?: 0
                        val nowMs = android.os.SystemClock.elapsedRealtime()
                        if (bounds != null && (maxAe > 0 || (maxAf > 0 && !caps.supportsFixedFocus))) {
                            val active = caps.characteristics.get(android.hardware.camera2.CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
                            val padX = (bounds.width() * 0.18f).toInt()
                            val padY = (bounds.height() * 0.22f).toInt()
                            val padded = android.graphics.Rect(
                                bounds.left - padX, bounds.top - padY,
                                bounds.right + padX, bounds.bottom + padY
                            )
                            if (active != null) padded.intersect(active)
                            val previous = lastFaceMeteringRect
                            val changedEnough = previous == null ||
                                kotlin.math.abs(previous.centerX() - padded.centerX()) > padded.width() * 0.12f ||
                                kotlin.math.abs(previous.centerY() - padded.centerY()) > padded.height() * 0.12f ||
                                kotlin.math.abs(previous.width() - padded.width()) > padded.width() * 0.18f
                            if (!padded.isEmpty && changedEnough && nowMs - lastFaceMeteringUpdateMs >= 250L) {
                                lastFaceMeteringRect = android.graphics.Rect(padded)
                                lastFaceMeteringUpdateMs = nowMs
                                try {
                                    val updated = cam.createCaptureRequest(template).apply {
                                        addTarget(surf)
                                        configureUnprocessedBase(this, forVideo = isRecording.get(), applyVideoToneCurve = true)
                                        if (isRecording.get()) {
                                            set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, caps.pickBestFpsRange(videoProfile.fps))
                                            set(CaptureRequest.CONTROL_AWB_LOCK, true)
                                        }
                                        if (maxAf > 0 && !caps.supportsFixedFocus) {
                                            set(CaptureRequest.CONTROL_AF_REGIONS, arrayOf(MeteringRectangle(android.graphics.Rect(padded), MeteringRectangle.METERING_WEIGHT_MAX)))
                                        }
                                        if (maxAe > 0) {
                                            set(CaptureRequest.CONTROL_AE_REGIONS, arrayOf(MeteringRectangle(android.graphics.Rect(padded), MeteringRectangle.METERING_WEIGHT_MAX)))
                                        }
                                    }
                                    session.setRepeatingRequest(updated.build(), previewCallback, camHandler)
                                } catch (_: Throwable) {
                                    // Ignore a metering update if the camera session is transitioning.
                                }
                            }
                        } else if (bounds == null) {
                            lastFaceMeteringRect = null
                        }
                    } else {
                        lastFaceMeteringRect = null
                    }
                }
            }
            session.setRepeatingRequest(b.build(), previewCallback, camHandler)
        } catch (_: Throwable) {
            // Session/device closed during mode or lens transition
        }
    }

    private fun packYuv420Image(img: Image): PackedYuvFrame {
        val w = img.width
        val h = img.height
        val cw = (w + 1) / 2
        val ch = (h + 1) / 2

        val yPlane = img.planes[0]
        val uPlane = img.planes[1]
        val vPlane = img.planes[2]

        val yOut = ByteBuffer.allocateDirect(w * h).order(ByteOrder.nativeOrder())
        val uOut = ByteBuffer.allocateDirect(cw * ch).order(ByteOrder.nativeOrder())
        val vOut = ByteBuffer.allocateDirect(cw * ch).order(ByteOrder.nativeOrder())

        copyPlaneTight(yPlane.buffer, w, h, yPlane.rowStride, yPlane.pixelStride, yOut)
        copyPlaneTight(uPlane.buffer, cw, ch, uPlane.rowStride, uPlane.pixelStride, uOut)
        copyPlaneTight(vPlane.buffer, cw, ch, vPlane.rowStride, vPlane.pixelStride, vOut)

        yOut.flip(); uOut.flip(); vOut.flip()
        return PackedYuvFrame(yOut, uOut, vOut, w, h, img.timestamp)
    }

    private fun copyPlaneTight(
        src: ByteBuffer,
        width: Int,
        height: Int,
        rowStride: Int,
        pixelStride: Int,
        dst: ByteBuffer
    ) {
        val dup = src.duplicate()
        val rowBytes = ByteArray(width)
        for (row in 0 until height) {
            val rowStart = row * rowStride
            if (pixelStride == 1) {
                dup.position(rowStart)
                dup.get(rowBytes, 0, width)
            } else {
                for (col in 0 until width) {
                    rowBytes[col] = dup.get(rowStart + col * pixelStride)
                }
            }
            dst.put(rowBytes, 0, width)
        }
    }

    private fun rgbBufferToBitmap(rgbBuf: ByteBuffer, w: Int, h: Int): Bitmap {
        rgbBuf.rewind()
        val pixels = IntArray(w * h)
        for (i in pixels.indices) {
            val r = rgbBuf.get().toInt() and 0xFF
            val g = rgbBuf.get().toInt() and 0xFF
            val b = rgbBuf.get().toInt() and 0xFF
            pixels[i] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
        }
        return Bitmap.createBitmap(pixels, w, h, Bitmap.Config.ARGB_8888)
    }

    fun capturePhoto() {
        if (photoOutputFormat == PhotoOutputFormat.RAW) captureSingleRaw()
        else captureHdrPlusBurst()
    }

    fun captureSingleRaw() {
        if (caps.supportsRaw && rawReader != null) {
            captureSingleRawDng()
        } else if (yuvReader != null) {
            captureSingleCleanYuvPng()
        } else {
            events.onError("No still capture output available for ${caps.facingLabel}")
        }
    }

    private fun captureSingleRawDng() {
        if (isCapturing.getAndSet(true)) return
        val cam = cameraDevice ?: run { isCapturing.set(false); return }
        val session = captureSession ?: run { isCapturing.set(false); return }
        val rawSurf = rawReader?.surface ?: run { isCapturing.set(false); return }

        val mp = caps.rawSize?.let { String.format("%.1fMP", (it.width.toLong() * it.height.toLong()) / 1e6) } ?: ""
        events.onStatus("Capturing $mp ${caps.facingLabel} RAW...")
        val deferred = CompletableDeferred<Pair<Image, TotalCaptureResult?>>()
        activeFrameCancel = { deferred.cancel() }
        rawCallback = { img, res ->
            rawCallback = null
            activeFrameCancel = null
            if (!deferred.complete(img to res)) img.close()
        }

        val req = cam.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
            addTarget(rawSurf)
            configureUnprocessedBase(this, forVideo = false)
        }
        session.capture(req.build(), object : CameraCaptureSession.CaptureCallback() {
            override fun onCaptureCompleted(s: CameraCaptureSession, r: CaptureRequest, res: TotalCaptureResult) {
                lastCaptureResult = res
            }
            override fun onCaptureFailed(s: CameraCaptureSession, r: CaptureRequest, f: CaptureFailure) {
                rawCallback = null
                activeFrameCancel = null
                deferred.completeExceptionally(RuntimeException("RAW capture failed: ${f.reason}"))
            }
        }, camHandler)

        scope.launch {
            try {
                val (img, res) = deferred.await()
                val finalRes = res ?: lastCaptureResult
                val desc = "HelioRaw Single RAW (${caps.facingLabel} ${caps.cfaName})"
                val uri = img.use { rawImg ->
                    finalRes?.let {
                        DngWriter.writeRawImage(
                            context, caps.characteristics, it, rawImg, exifOrientation(), desc,
                            if (caps.isFrontCamera) "HR_SF_RAW" else "HR_RAW"
                        )
                    }
                }
                withContext(Dispatchers.Main) {
                    if (uri != null) events.onMediaSaved(uri, "${caps.facingLabel} RAW DNG saved")
                    else events.onError("DNG write failed")
                }
            } catch (_: CancellationException) {
            } catch (t: Throwable) {
                withContext(Dispatchers.Main) { events.onError(t.message ?: "RAW error") }
            } finally {
                isCapturing.set(false)
            }
        }
    }

    private fun captureSingleCleanYuvPng() {
        if (isCapturing.getAndSet(true)) return
        val cam = cameraDevice ?: run { isCapturing.set(false); return }
        val session = captureSession ?: run { isCapturing.set(false); return }
        val yuvSurf = yuvReader?.surface ?: run { isCapturing.set(false); return }
        val size = caps.maxYuvSize ?: run { isCapturing.set(false); return }

        val mp = String.format("%.1fMP", (size.width.toLong() * size.height.toLong()) / 1e6)
        events.onStatus("Capturing $mp ${caps.facingLabel} CLEAN (SHARP OFF)...")
        val deferred = CompletableDeferred<PackedYuvFrame>()
        activeFrameCancel = { deferred.cancel() }
        yuvCallback = { img, _ ->
            yuvCallback = null
            activeFrameCancel = null
            try {
                deferred.complete(packYuv420Image(img))
            } finally {
                img.close()
            }
        }

        val req = cam.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
            addTarget(yuvSurf)
            configureUnprocessedBase(this, forVideo = false)
        }
        session.capture(req.build(), object : CameraCaptureSession.CaptureCallback() {
            override fun onCaptureCompleted(s: CameraCaptureSession, r: CaptureRequest, res: TotalCaptureResult) {
                lastCaptureResult = res
            }
            override fun onCaptureFailed(s: CameraCaptureSession, r: CaptureRequest, f: CaptureFailure) {
                yuvCallback = null
                activeFrameCancel = null
                deferred.completeExceptionally(RuntimeException("Capture failed: ${f.reason}"))
            }
        }, camHandler)

        scope.launch {
            try {
                val packed = deferred.await()
                val outRgb = ByteBuffer.allocateDirect(packed.width * packed.height * 3).order(ByteOrder.nativeOrder())
                NativeProcessor.nativeConvertYuvToRgb(
                    packed.y, packed.u, packed.v, packed.width, packed.height, outRgb
                )
                val bmp = rgbBufferToBitmap(outRgb, packed.width, packed.height)
                val uri = MediaSaver.savePngBitmap(
                    context, bmp,
                    if (caps.isFrontCamera) "HR_SF_CLEAN" else "HR_CLEAN",
                    exifOrientation()
                )
                bmp.recycle()
                withContext(Dispatchers.Main) {
                    if (uri != null) events.onMediaSaved(uri, "${caps.facingLabel} Clean PNG saved ($mp)")
                    else events.onError("Clean PNG save failed")
                }
            } catch (_: CancellationException) {
            } catch (t: Throwable) {
                withContext(Dispatchers.Main) { events.onError(t.message ?: "Clean capture error") }
            } finally {
                isCapturing.set(false)
            }
        }
    }

    fun captureNightMode() = captureHdrPlusBurst(nightMode = true)

    fun captureHdrPlusBurst(nightMode: Boolean = false) {
        if (caps.supportsRaw && rawReader != null && caps.rawSize != null) {
            captureHdrPlusRawBurst(nightMode)
        } else if (yuvReader != null && caps.maxYuvSize != null) {
            captureHdrPlusYuvBurst(nightMode)
        } else {
            events.onError("No HDR+ capture output available for ${caps.facingLabel}")
        }
    }

    private fun captureHdrPlusRawBurst(nightMode: Boolean = false) {
        if (isCapturing.getAndSet(true)) return
        val cam = cameraDevice ?: run { isCapturing.set(false); return }
        val session = captureSession ?: run { isCapturing.set(false); return }
        val rawSurf = rawReader?.surface ?: run { isCapturing.set(false); return }
        val rawSize = caps.rawSize ?: run { isCapturing.set(false); return }

        val nFrames = if (nightMode) 9 else manual.hdrBurstCount.coerceIn(3, 9)
        val captureStartMs = System.currentTimeMillis()
        if (nightMode) events.onNightProgress(0f, 5f, 0)
        events.onStatus(if (nightMode) "${caps.facingLabel} NIGHT gathering light • $nFrames aligned RAW frames..." else "${caps.facingLabel} HDR+ capturing $nFrames underexposed RAW frames...")

        val frames = mutableListOf<ByteBuffer>()
        val strides = mutableListOf<Int>()
        val results = mutableListOf<TotalCaptureResult>()
        val framesDone = CompletableDeferred<Unit>()
        val metaDone = CompletableDeferred<Unit>()
        activeFrameCancel = { framesDone.cancel(); metaDone.cancel() }

        val baseExp = lastCaptureResult?.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: 8_000_000L
        val baseIso = lastCaptureResult?.get(CaptureResult.SENSOR_SENSITIVITY) ?: 100
        val nightFloorNs = minOf(caps.exposureRangeNs.upper, 500_000_000L)
        val hdrExp = if (nightMode) minOf(maxOf(baseExp, nightFloorNs), 500_000_000L).coerceIn(caps.exposureRangeNs.lower, caps.exposureRangeNs.upper) else (baseExp * 0.35).toLong().coerceIn(caps.exposureRangeNs.lower, caps.exposureRangeNs.upper)
        val hdrIso = if (nightMode) baseIso.coerceIn(caps.isoRange.lower, minOf(caps.isoRange.upper, 1600)) else baseIso.coerceIn(caps.isoRange.lower, caps.isoRange.upper)

        rawCallback = { img, _ ->
            try {
                val p = img.planes[0]
                val bufCopy = ByteBuffer.allocateDirect(p.buffer.remaining()).order(ByteOrder.nativeOrder())
                bufCopy.put(p.buffer)
                bufCopy.flip()
                synchronized(frames) {
                    frames.add(bufCopy)
                    strides.add(p.rowStride)
                    if (nightMode) events.onNightProgress((System.currentTimeMillis() - captureStartMs) / 1000f, 5f, frames.size)
                    if (frames.size >= nFrames) {
                        rawCallback = null
                        framesDone.complete(Unit)
                    }
                }
            } finally {
                img.close()
            }
        }

        val reqs = List(nFrames) {
            cam.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                addTarget(rawSurf)
                configureUnprocessedBase(this, forVideo = false)
                if (caps.supportsManualSensor) {
                    set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_OFF)
                    set(CaptureRequest.SENSOR_EXPOSURE_TIME, if (manual.autoExposure) hdrExp else manual.shutterNs.coerceIn(caps.exposureRangeNs.lower, caps.exposureRangeNs.upper))
                    set(CaptureRequest.SENSOR_SENSITIVITY, if (manual.autoExposure) hdrIso else manual.iso.coerceIn(caps.isoRange.lower, caps.isoRange.upper))
                } else {
                    set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_ON)
                    set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, caps.evToCompensationStep(if (nightMode) 0.7 else -1.5))
                }
            }.build()
        }

        session.captureBurst(reqs, object : CameraCaptureSession.CaptureCallback() {
            override fun onCaptureCompleted(s: CameraCaptureSession, r: CaptureRequest, res: TotalCaptureResult) {
                synchronized(results) {
                    results.add(res)
                    if (results.size >= nFrames) metaDone.complete(Unit)
                }
            }
            override fun onCaptureFailed(s: CameraCaptureSession, r: CaptureRequest, f: CaptureFailure) {
                metaDone.complete(Unit)
            }
        }, camHandler)

        scope.launch {
            try {
                framesDone.await()
                if (!metaDone.isCompleted && results.isEmpty()) {
                    lastCaptureResult?.let { synchronized(results) { results.add(it) } }
                }
                val refMeta = synchronized(results) { results.firstOrNull() } ?: lastCaptureResult ?: error("Missing metadata")
                events.onStatus(if (nightMode) "${caps.facingLabel} NIGHT processing • alignment + chroma NR (est. 1–3s)..." else "${caps.facingLabel} HDR+ merging $nFrames RAW frames (NEON)...")

                val w = rawSize.width
                val h = rawSize.height
                val outRaw = ByteBuffer.allocateDirect(w * h * 2).order(ByteOrder.nativeOrder())
                val outRgb = ByteBuffer.allocateDirect(w * h * 3).order(ByteOrder.nativeOrder())

                val wbVec = refMeta.get(CaptureResult.COLOR_CORRECTION_GAINS)
                val wbGains = if (wbVec != null) {
                    floatArrayOf(wbVec.red, wbVec.greenEven, wbVec.greenOdd, wbVec.blue)
                } else floatArrayOf(1.8f, 1.0f, 1.0f, 1.6f)

                val ccmArr = FloatArray(9)
                val ccmObj = refMeta.get(CaptureResult.COLOR_CORRECTION_TRANSFORM)
                if (ccmObj != null) {
                    for (r in 0..2) for (c in 0..2) {
                        ccmArr[r * 3 + c] = ccmObj.getElement(c, r).toFloat()
                    }
                } else {
                    ccmArr[0] = 1f; ccmArr[4] = 1f; ccmArr[8] = 1f
                }

                val orient = exifOrientation()
                val stats = NativeProcessor.nativeMergeHdrPlus(
                    frameBuffers = frames.toTypedArray(),
                    rowStridesBytes = strides.toIntArray(),
                    width = w,
                    height = h,
                    cfaPattern = caps.cfaPattern,
                    blackLevel = caps.blackLevel,
                    whiteLevel = caps.whiteLevel,
                    wbGains = wbGains,
                    ccm = ccmArr,
                    iso = (refMeta.get(CaptureResult.SENSOR_SENSITIVITY) ?: 100).toFloat(),
                    exposureNs = refMeta.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: hdrExp,
                    outRawBuffer = outRaw,
                    outRgbBuffer = outRgb,
                    shadowLift = if (nightMode) 0.25f else 0.65f,
                    highlightCompress = if (nightMode) 1.1f else 0.9f,
                    chromaNoiseScale = if (caps.isFrontCamera) 0.88f else 1.0f
                )
                frames.clear()

                val prefix = if (nightMode) { if (caps.isFrontCamera) "HR_SF_NIGHT" else "HR_NIGHT" } else if (caps.isFrontCamera) "HR_SF_HDRP" else "HR_HDRP"
                val bmp = rgbBufferToBitmap(outRgb, w, h)
                val uri = when (photoOutputFormat) {
                    PhotoOutputFormat.RAW -> DngWriter.writeMergedBayerBuffer(
                        context, caps.characteristics, refMeta, rawSize, outRaw, orient,
                        "HelioRaw ${caps.facingLabel} HDR+ Merged (${stats[1]} frames, ref=${stats[0]})",
                        prefix
                    )
                    PhotoOutputFormat.PNG -> MediaSaver.savePngBitmap(context, bmp, prefix, orient)
                    PhotoOutputFormat.JPEG -> MediaSaver.saveJpegBitmap(context, bmp, prefix, 100, orient)
                }
                bmp.recycle()
                withContext(Dispatchers.Main) {
                    if (uri != null) events.onMediaSaved(uri, if (nightMode) "${caps.facingLabel} NIGHT ${stats[1]} frames • chroma NR • ${photoOutputFormat.name}" else "${caps.facingLabel} HDR+ ${stats[1]}f ${photoOutputFormat.name} • disp ${"%.1f".format(stats[2] / 100f)}px")
                    else events.onError("HDR+ save failed")
                }
            } catch (_: CancellationException) {
            } catch (t: Throwable) {
                withContext(Dispatchers.Main) { events.onError("HDR+ error: ${t.message}") }
            } finally {
                activeFrameCancel = null
                if (nightMode) withContext(Dispatchers.Main) { events.onNightProgress(0f, 5f, 0) }
                isCapturing.set(false)
            }
        }
    }

    private fun captureHdrPlusYuvBurst(nightMode: Boolean = false) {
        if (isCapturing.getAndSet(true)) return
        val cam = cameraDevice ?: run { isCapturing.set(false); return }
        val session = captureSession ?: run { isCapturing.set(false); return }
        val yuvSurf = yuvReader?.surface ?: run { isCapturing.set(false); return }
        val yuvSize = caps.maxYuvSize ?: run { isCapturing.set(false); return }

        val nFrames = if (nightMode) 9 else manual.hdrBurstCount.coerceIn(3, 9)
        val captureStartMs = System.currentTimeMillis()
        if (nightMode) events.onNightProgress(0f, 5f, 0)
        events.onStatus(if (nightMode) "${caps.facingLabel} NIGHT gathering light • $nFrames YUV frames..." else "${caps.facingLabel} HDR+ capturing $nFrames clean YUV frames...")

        val packedFrames = mutableListOf<PackedYuvFrame>()
        val results = mutableListOf<TotalCaptureResult>()
        val framesDone = CompletableDeferred<Unit>()
        activeFrameCancel = { framesDone.cancel() }

        val baseExp = lastCaptureResult?.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: 8_000_000L
        val baseIso = lastCaptureResult?.get(CaptureResult.SENSOR_SENSITIVITY) ?: 100
        val nightFloorNs = minOf(caps.exposureRangeNs.upper, 500_000_000L)
        val hdrExp = if (nightMode) maxOf(baseExp, nightFloorNs).coerceIn(caps.exposureRangeNs.lower, caps.exposureRangeNs.upper) else (baseExp * 0.35).toLong().coerceIn(caps.exposureRangeNs.lower, caps.exposureRangeNs.upper)
        val hdrIso = if (nightMode) baseIso.coerceIn(caps.isoRange.lower, minOf(caps.isoRange.upper, 1600)) else baseIso.coerceIn(caps.isoRange.lower, caps.isoRange.upper)

        yuvCallback = { img, _ ->
            try {
                val packed = packYuv420Image(img)
                synchronized(packedFrames) {
                    packedFrames.add(packed)
                    if (nightMode) events.onNightProgress((System.currentTimeMillis() - captureStartMs) / 1000f, 5f, packedFrames.size)
                    if (packedFrames.size >= nFrames) {
                        yuvCallback = null
                        framesDone.complete(Unit)
                    }
                }
            } finally {
                img.close()
            }
        }

        val reqs = List(nFrames) {
            cam.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                addTarget(yuvSurf)
                configureUnprocessedBase(this, forVideo = false)
                if (caps.supportsManualSensor) {
                    set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_OFF)
                    set(CaptureRequest.SENSOR_EXPOSURE_TIME, if (manual.autoExposure) hdrExp else manual.shutterNs.coerceIn(caps.exposureRangeNs.lower, caps.exposureRangeNs.upper))
                    set(CaptureRequest.SENSOR_SENSITIVITY, if (manual.autoExposure) hdrIso else manual.iso.coerceIn(caps.isoRange.lower, caps.isoRange.upper))
                } else {
                    set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_ON)
                    set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, caps.evToCompensationStep(if (nightMode) 0.7 else -1.5))
                }
            }.build()
        }

        session.captureBurst(reqs, object : CameraCaptureSession.CaptureCallback() {
            override fun onCaptureCompleted(s: CameraCaptureSession, r: CaptureRequest, res: TotalCaptureResult) {
                synchronized(results) { results.add(res) }
            }
        }, camHandler)

        scope.launch {
            try {
                framesDone.await()
                val refMeta = synchronized(results) { results.firstOrNull() } ?: lastCaptureResult
                val w = yuvSize.width
                val h = yuvSize.height
                events.onStatus(if (nightMode) "${caps.facingLabel} NIGHT processing • YUV alignment + chroma NR (est. 1–3s)..." else "${caps.facingLabel} HDR+ merging $nFrames YUV frames (NEON)...")

                val outRgb = ByteBuffer.allocateDirect(w * h * 3).order(ByteOrder.nativeOrder())
                val stats = NativeProcessor.nativeMergeHdrPlusYuv(
                    yBuffers = packedFrames.map { it.y }.toTypedArray(),
                    uBuffers = packedFrames.map { it.u }.toTypedArray(),
                    vBuffers = packedFrames.map { it.v }.toTypedArray(),
                    width = w,
                    height = h,
                    iso = (refMeta?.get(CaptureResult.SENSOR_SENSITIVITY) ?: hdrIso).toFloat(),
                    outRgbBuffer = outRgb,
                    shadowLift = if (nightMode) 0.25f else 0.65f,
                    highlightCompress = if (nightMode) 1.1f else 0.9f,
                    chromaNoiseScale = if (caps.isFrontCamera) 0.88f else 1.0f
                )
                packedFrames.clear()

                val bmp = rgbBufferToBitmap(outRgb, w, h)
                val prefix = if (nightMode) { if (caps.isFrontCamera) "HR_SF_NIGHT" else "HR_NIGHT" } else if (caps.isFrontCamera) "HR_SF_HDRP" else "HR_HDRP"
                val uri = when (photoOutputFormat) {
                    PhotoOutputFormat.RAW -> null
                    PhotoOutputFormat.PNG -> MediaSaver.savePngBitmap(context, bmp, prefix, exifOrientation())
                    PhotoOutputFormat.JPEG -> MediaSaver.saveJpegBitmap(context, bmp, prefix, 100, exifOrientation())
                }
                bmp.recycle()
                withContext(Dispatchers.Main) {
                    if (uri != null) events.onMediaSaved(uri, if (nightMode) "${caps.facingLabel} NIGHT ${stats[1]} YUV frames • chroma NR • ${photoOutputFormat.name}" else "${caps.facingLabel} HDR+ ${stats[1]}f YUV ${photoOutputFormat.name}")
                    else events.onError("RAW output requires a camera with RAW sensor support")
                }
            } catch (_: CancellationException) {
            } catch (t: Throwable) {
                withContext(Dispatchers.Main) { events.onError("HDR+ YUV error: ${t.message}") }
            } finally {
                activeFrameCancel = null
                if (nightMode) withContext(Dispatchers.Main) { events.onNightProgress(0f, 5f, 0) }
                isCapturing.set(false)
            }
        }
    }

    fun toggleLongExposure() {
        if (isLongExposing.get()) {
            isLongExposing.set(false)
            activeFrameCancel?.invoke()
            return
        }
        if (caps.supportsRaw && rawReader != null && caps.rawSize != null) {
            startLongExposureRaw()
        } else if (yuvReader != null && caps.maxYuvSize != null) {
            startLongExposureYuv()
        } else {
            events.onError("No capture output available for ${caps.facingLabel} Long Exp")
        }
    }

    private fun startLongExposureRaw() {
        val cam = cameraDevice ?: return
        val session = captureSession ?: return
        val rawSurf = rawReader?.surface ?: return
        val rawSize = caps.rawSize ?: return

        isLongExposing.set(true)
        val targetSec = manual.longExpTargetSec.toFloat()
        val maxHwNs = caps.exposureRangeNs.upper
        val subExpNs = if (manual.longExpSubFrameSec > 0f) {
            (manual.longExpSubFrameSec * 1e9).toLong().coerceIn(caps.exposureRangeNs.lower, maxHwNs)
        } else {
            minOf(maxHwNs, 2_000_000_000L)
        }
        val subIso = manual.iso.coerceIn(caps.isoRange.lower, 200)
        val handle = NativeProcessor.nativeCreateLongExpStacker(
            rawSize.width, rawSize.height, manual.longExpMode, caps.whiteLevel
        )

        val w = rawSize.width
        val h = rawSize.height
        val prevW = 160
        val prevH = 120
        val prevBuf = ByteBuffer.allocateDirect(prevW * prevH * 4).order(ByteOrder.nativeOrder())

        scope.launch {
            var startWall = System.currentTimeMillis()
            var refMeta: TotalCaptureResult? = null
            var framesStacked = 0
            try {
                if (manual.longExpDarkFrame) {
                    events.onStatus("ASTRO: cover the lens • capturing dark frame...")
                    val darkDone = CompletableDeferred<Pair<ByteBuffer, Int>>()
                    activeFrameCancel = { darkDone.cancel() }
                    rawCallback = { img, _ ->
                        try {
                            val plane = img.planes[0]
                            val copy = ByteBuffer.allocateDirect(plane.buffer.remaining()).order(ByteOrder.nativeOrder())
                            copy.put(plane.buffer)
                            copy.flip()
                            darkDone.complete(copy to plane.rowStride)
                        } finally { img.close() }
                    }
                    val darkRequest = cam.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                        addTarget(rawSurf)
                        configureUnprocessedBase(this, forVideo = false)
                        if (caps.supportsManualSensor) {
                            set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_OFF)
                            set(CaptureRequest.SENSOR_EXPOSURE_TIME, subExpNs)
                            set(CaptureRequest.SENSOR_SENSITIVITY, subIso)
                        }
                        if (!caps.supportsFixedFocus) {
                            set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_OFF)
                            set(CaptureRequest.LENS_FOCUS_DISTANCE, manual.focusDistance.coerceIn(0f, caps.minFocusDistance))
                        }
                    }
                    session.capture(darkRequest.build(), object : CameraCaptureSession.CaptureCallback() {
                        override fun onCaptureCompleted(s: CameraCaptureSession, r: CaptureRequest, result: TotalCaptureResult) { refMeta = result }
                        override fun onCaptureFailed(s: CameraCaptureSession, r: CaptureRequest, failure: CaptureFailure) {
                            darkDone.completeExceptionally(RuntimeException("Dark-frame capture failed: " + failure.reason))
                        }
                    }, camHandler)
                    val (darkBuffer, darkStride) = darkDone.await()
                    rawCallback = null
                    activeFrameCancel = null
                    NativeProcessor.nativeSetDarkFrame(handle, darkBuffer, darkStride, caps.blackLevel)
                    for (countdown in 5 downTo 1) {
                        events.onStatus("ASTRO: remove lens cover • capture starts in ${countdown}s")
                        delay(1_000)
                    }
                    startWall = System.currentTimeMillis()
                }
                while (isLongExposing.get()) {
                    val elapsedSec = (System.currentTimeMillis() - startWall) / 1000f
                    if (elapsedSec >= targetSec) break

                    val frameDone = CompletableDeferred<Pair<ByteBuffer, Int>>()
                    activeFrameCancel = { frameDone.cancel() }
                    rawCallback = { img, _ ->
                        try {
                            val p = img.planes[0]
                            val copy = ByteBuffer.allocateDirect(p.buffer.remaining()).order(ByteOrder.nativeOrder())
                            copy.put(p.buffer)
                            copy.flip()
                            frameDone.complete(copy to p.rowStride)
                        } finally {
                            img.close()
                        }
                    }

                    val req = cam.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                        addTarget(rawSurf)
                        configureUnprocessedBase(this, forVideo = false)
                        if (caps.supportsManualSensor) {
                            set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_OFF)
                            set(CaptureRequest.SENSOR_EXPOSURE_TIME, subExpNs)
                            set(CaptureRequest.SENSOR_SENSITIVITY, subIso)
                        } else if (framesStacked > 0 && caps.supportsAeLock) {
                            set(CaptureRequest.CONTROL_AE_LOCK, true)
                        }
                        if (!caps.supportsFixedFocus) {
                            set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_OFF)
                            set(CaptureRequest.LENS_FOCUS_DISTANCE, manual.focusDistance.coerceIn(0f, caps.minFocusDistance))
                        }
                    }
                    session.capture(req.build(), object : CameraCaptureSession.CaptureCallback() {
                        override fun onCaptureCompleted(s: CameraCaptureSession, r: CaptureRequest, res: TotalCaptureResult) {
                            refMeta = res
                        }
                    }, camHandler)

                    val (buf, stride) = frameDone.await()
                    activeFrameCancel = null
                    framesStacked = NativeProcessor.nativeAccumulateLongExpFrame(
                        handle, buf, stride, caps.blackLevel
                    )
                    NativeProcessor.nativeBuildLongExpPreview(handle, prevBuf, prevW, prevH, caps.blackLevel)
                    prevBuf.rewind()
                    val prevBmp = Bitmap.createBitmap(prevW, prevH, Bitmap.Config.ARGB_8888)
                    prevBmp.copyPixelsFromBuffer(prevBuf)

                    val nowElapsed = (System.currentTimeMillis() - startWall) / 1000f
                    withContext(Dispatchers.Main) {
                        events.onLongExpProgress(nowElapsed, targetSec, framesStacked, prevBmp)
                    }
                }
            } catch (_: CancellationException) {
            } catch (t: Throwable) {
                withContext(Dispatchers.Main) { events.onError("LongExp error: ${t.message}") }
            } finally {
                rawCallback = null
                activeFrameCancel = null
                if (framesStacked > 0) {
                    try {
                        val outBayer = ByteBuffer.allocateDirect(w * h * 2).order(ByteOrder.nativeOrder())
                        NativeProcessor.nativeFinalizeLongExp(handle, outBayer, caps.blackLevel, suppressHotPixels = true)
                        val meta = refMeta ?: lastCaptureResult ?: error("No capture metadata")
                        val prefix = if (caps.isFrontCamera) "HR_SF_LEXP_${targetSec.toInt()}S" else "HR_LEXP_${targetSec.toInt()}S"
                        val uri = DngWriter.writeMergedBayerBuffer(
                            context, caps.characteristics, meta, rawSize, outBayer, exifOrientation(),
                            "HelioRaw ${caps.facingLabel} LongExp ${targetSec.toInt()}s ($framesStacked frames x ${"%.2f".format(subExpNs / 1e9)}s)",
                            prefix
                        )
                        withContext(Dispatchers.Main) {
                            if (uri != null) events.onMediaSaved(uri, "${caps.facingLabel} LongExp ${targetSec.toInt()}s (${framesStacked}f) DNG")
                            else events.onError("LongExp DNG write failed")
                        }
                    } catch (t: Throwable) {
                        withContext(Dispatchers.Main) { events.onError("LongExp finalize: ${t.message}") }
                    }
                }
                isLongExposing.set(false)
                NativeProcessor.nativeDestroyLongExpStacker(handle)
                withContext(Dispatchers.Main) { events.onLongExpProgress(0f, targetSec, 0, null) }
            }
        }
    }

    private fun startLongExposureYuv() {
        val cam = cameraDevice ?: return
        val session = captureSession ?: return
        val yuvSurf = yuvReader?.surface ?: return
        val yuvSize = caps.maxYuvSize ?: return

        isLongExposing.set(true)
        val targetSec = manual.longExpTargetSec.toFloat()
        val maxHwNs = caps.exposureRangeNs.upper
        val subExpNs = if (manual.longExpSubFrameSec > 0f) {
            (manual.longExpSubFrameSec * 1e9).toLong().coerceIn(caps.exposureRangeNs.lower, maxHwNs)
        } else {
            minOf(maxHwNs, 2_000_000_000L)
        }
        val subIso = manual.iso.coerceIn(caps.isoRange.lower, 200)
        val w = yuvSize.width
        val h = yuvSize.height
        val handle = NativeProcessor.nativeCreateLongExpYuvStacker(w, h, manual.longExpMode)

        val prevW = 160
        val prevH = 120
        val prevBuf = ByteBuffer.allocateDirect(prevW * prevH * 4).order(ByteOrder.nativeOrder())

        scope.launch {
            val startWall = System.currentTimeMillis()
            var framesStacked = 0
            try {
                while (isLongExposing.get()) {
                    val elapsedSec = (System.currentTimeMillis() - startWall) / 1000f
                    if (elapsedSec >= targetSec) break

                    val frameDone = CompletableDeferred<PackedYuvFrame>()
                    activeFrameCancel = { frameDone.cancel() }
                    yuvCallback = { img, _ ->
                        try {
                            frameDone.complete(packYuv420Image(img))
                        } finally {
                            img.close()
                        }
                    }

                    val req = cam.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                        addTarget(yuvSurf)
                        configureUnprocessedBase(this, forVideo = false)
                        if (caps.supportsManualSensor) {
                            set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_OFF)
                            set(CaptureRequest.SENSOR_EXPOSURE_TIME, subExpNs)
                            set(CaptureRequest.SENSOR_SENSITIVITY, subIso)
                        } else if (framesStacked > 0 && caps.supportsAeLock) {
                            set(CaptureRequest.CONTROL_AE_LOCK, true)
                        }
                        if (!caps.supportsFixedFocus) {
                            set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_OFF)
                            set(CaptureRequest.LENS_FOCUS_DISTANCE, manual.focusDistance.coerceIn(0f, caps.minFocusDistance))
                        }
                    }
                    session.capture(req.build(), null, camHandler)

                    val packed = frameDone.await()
                    activeFrameCancel = null
                    framesStacked = NativeProcessor.nativeAccumulateLongExpYuvFrame(
                        handle, packed.y, packed.u, packed.v
                    )
                    NativeProcessor.nativeBuildLongExpYuvPreview(handle, prevBuf, prevW, prevH)
                    prevBuf.rewind()
                    val prevBmp = Bitmap.createBitmap(prevW, prevH, Bitmap.Config.ARGB_8888)
                    prevBmp.copyPixelsFromBuffer(prevBuf)

                    val nowElapsed = (System.currentTimeMillis() - startWall) / 1000f
                    withContext(Dispatchers.Main) {
                        events.onLongExpProgress(nowElapsed, targetSec, framesStacked, prevBmp)
                    }
                }
            } catch (_: CancellationException) {
            } catch (t: Throwable) {
                withContext(Dispatchers.Main) { events.onError("LongExp YUV error: ${t.message}") }
            } finally {
                yuvCallback = null
                activeFrameCancel = null
                if (framesStacked > 0) {
                    try {
                        val outRgb = ByteBuffer.allocateDirect(w * h * 3).order(ByteOrder.nativeOrder())
                        NativeProcessor.nativeFinalizeLongExpYuv(handle, outRgb, suppressHotPixels = true)
                        val bmp = rgbBufferToBitmap(outRgb, w, h)
                        val prefix = if (caps.isFrontCamera) "HR_SF_LEXP_${targetSec.toInt()}S" else "HR_LEXP_${targetSec.toInt()}S"
                        val uri = MediaSaver.savePngBitmap(context, bmp, prefix, exifOrientation())
                        bmp.recycle()
                        withContext(Dispatchers.Main) {
                            if (uri != null) events.onMediaSaved(uri, "${caps.facingLabel} LongExp ${targetSec.toInt()}s (${framesStacked}f) PNG")
                            else events.onError("LongExp PNG write failed")
                        }
                    } catch (t: Throwable) {
                        withContext(Dispatchers.Main) { events.onError("LongExp finalize: ${t.message}") }
                    }
                }
                isLongExposing.set(false)
                NativeProcessor.nativeDestroyLongExpYuvStacker(handle)
                withContext(Dispatchers.Main) { events.onLongExpProgress(0f, targetSec, 0, null) }
            }
        }
    }

    fun toggleVideoRecording(): Boolean {
        if (isRecording.get()) {
            stopVideoRecording()
            return false
        }
        val prefix = buildString {
            append(if (caps.isFrontCamera) "HR_SF_" else "HR_")
            append(if (videoProfile.tonemapCurve == LogTonemapCurves.CurveType.HELIO_LOG || renderFlags.applyLogInShader) "LOG" else "RAWVID")
        }
        val (uri, pfd) = MediaSaver.createVideoPfd(context, prefix)
            ?: run { events.onError("Cannot create MP4 file"); return false }
        videoUri = uri
        videoPfd = pfd

        val bestSize = caps.pickBestVideoSize(videoProfile.size.width, videoProfile.size.height)
        val bestFps = videoProfile.fps.coerceAtMost(caps.maxFpsSupported)
        videoProfile = videoProfile.copy(size = bestSize, fps = bestFps)

        val hlg = caps.supportsHlg10 && videoProfile.prefer10BitIfAvailable
        val enc = VideoEncoder(videoProfile, hlg, pfd.fileDescriptor, caps.sensorOrientation)
        try {
            enc.start()
        } catch (t: Throwable) {
            events.onError("Encoder init failed: ${t.message}")
            try { pfd.close() } catch (_: Throwable) {}
            videoPfd = null
            return false
        }
        encoder = enc
        glEngine?.attachEncoderSurface(enc.inputSurface, videoProfile.size.width, videoProfile.size.height)
        isRecording.set(true)
        startRepeatingPreview()
        events.onStatus("REC ${caps.facingLabel} • ${videoProfile.label} • EDGE=OFF")
        return true
    }

    private fun stopVideoRecording() {
        isRecording.set(false)
        glEngine?.attachEncoderSurface(null, 0, 0)
        startRepeatingPreview()
        val enc = encoder
        encoder = null
        val pfd = videoPfd
        videoPfd = null
        val saved = videoUri
        val label = videoProfile.label
        scope.launch {
            try { enc?.stop() } catch (_: Throwable) {}
            try { pfd?.close() } catch (_: Throwable) {}
            withContext(Dispatchers.Main) {
                if (saved != null) events.onMediaSaved(saved, "${caps.facingLabel} video saved • $label")
            }
        }
    }

    private fun exifOrientation(): Int = when (caps.sensorOrientation) {
        90 -> ExifInterface.ORIENTATION_ROTATE_90
        180 -> ExifInterface.ORIENTATION_ROTATE_180
        270 -> ExifInterface.ORIENTATION_ROTATE_270
        else -> ExifInterface.ORIENTATION_NORMAL
    }

    fun close() {
        if (isClosed.getAndSet(true)) return
        isLongExposing.set(false)
        activeFrameCancel?.invoke()
        rawCallback = null
        yuvCallback = null

        if (isRecording.getAndSet(false)) {
            glEngine?.attachEncoderSurface(null, 0, 0)
            val enc = encoder
            encoder = null
            val pfd = videoPfd
            videoPfd = null
            try { enc?.stop() } catch (_: Throwable) {}
            try { pfd?.close() } catch (_: Throwable) {}
        }

        try { captureSession?.close() } catch (_: Throwable) {}
        captureSession = null
        try { cameraDevice?.close() } catch (_: Throwable) {}
        cameraDevice = null
        try { rawReader?.close() } catch (_: Throwable) {}
        rawReader = null
        try { yuvReader?.close() } catch (_: Throwable) {}
        yuvReader = null
        try { glEngine?.release() } catch (_: Throwable) {}
        glEngine = null
        scope.cancel()
        camThread.quitSafely()
        sessionExecutor.shutdown()
    }
}
