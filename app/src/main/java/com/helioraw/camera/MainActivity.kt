package com.helioraw.camera

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.net.Uri
import android.os.Bundle
import android.view.MotionEvent
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.WindowManager
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.helioraw.camera.camera.CameraCapabilities
import com.helioraw.camera.camera.CameraController
import com.helioraw.camera.camera.CameraEvents
import com.helioraw.camera.camera.HardwareDiagnostics
import com.helioraw.camera.camera.LogTonemapCurves
import com.helioraw.camera.camera.ManualSettings
import com.helioraw.camera.camera.PhotoOutputFormat
import com.helioraw.camera.gl.RenderFlags
import com.helioraw.camera.ui.ExposureProgressRing
import com.helioraw.camera.video.VideoCodecChoice
import com.helioraw.camera.video.VideoProfile

class MainActivity : Activity(), CameraEvents {

    enum class ShootMode { HDR_PLUS, NIGHT, RAW, VIDEO, LONG_EXP }

    private lateinit var camManager: CameraManager
    private var controller: CameraController? = null
    private lateinit var caps: CameraCapabilities
    private var currentFacing = CameraCharacteristics.LENS_FACING_BACK
    private var hasFrontCam = false
    private var currentMode = ShootMode.HDR_PLUS
    private var lastSavedUri: Uri? = null
    private var surfaceReady = false

    private var sharedManual = ManualSettings(
        autoExposure = true,
        iso = 100,
        hdrBurstCount = 7,
        longExpTargetSec = 30,
        longExpMode = 0
    )
    private var preferredVideoFps = 30

    private lateinit var viewfinder: SurfaceView
    private lateinit var statusText: TextView
    private lateinit var specBadge: TextView
    private lateinit var btnSwitchCam: TextView
    private lateinit var tabRaw: TextView
    private lateinit var longExpPreview: ImageView
    private lateinit var longExpBar: LinearLayout
    private lateinit var manualDrawer: LinearLayout
    private lateinit var lblIso: TextView
    private lateinit var seekIso: SeekBar
    private lateinit var lblExposure: TextView
    private lateinit var seekExposure: SeekBar
    private lateinit var lblFocus: TextView
    private lateinit var seekFocus: SeekBar
    private lateinit var shutterRing: ExposureProgressRing
    private lateinit var shutterCore: View
    private lateinit var thumbView: ImageView

    private lateinit var pillLog: TextView
    private lateinit var pillEdge: TextView
    private lateinit var pillNr: TextView
    private lateinit var pillPeak: TextView
    private lateinit var pillZebra: TextView
    private lateinit var pillLut: TextView
    private lateinit var pillFps: TextView
    private lateinit var pillMax: TextView
    private lateinit var pillFormat: TextView
    private lateinit var pillFace: TextView
    private lateinit var chipDarkFrame: TextView

    private var peaking = false
    private var zebra = false
    private var lut = true
    private var logEnabled = false
    private var gridEnabled = false
    private var videoAspectWide = true
    private var nrOff = false
    private var maxModeEnabled = true
    private var photoOutputFormat = PhotoOutputFormat.JPEG
    private var faceDetectionEnabled = true

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(R.layout.activity_main)
        hideSystemBars()

        camManager = getSystemService(CAMERA_SERVICE) as CameraManager
        hasFrontCam = CameraCapabilities.hasFrontCamera(camManager)
        caps = CameraCapabilities.probeCamera(camManager, currentFacing)

        bindViews()
        loadCameraPreferences()
        setupListeners()
        refreshCameraUiLabels()

        if (!hasPermissions()) {
            requestPermissions(arrayOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO), 101)
        } else {
            attachSurfaceCallback()
        }
    }

    private fun hideSystemBars() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
    }

    private fun hasPermissions(): Boolean =
        checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED &&
            checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        if (requestCode == 101 && grantResults.all { it == PackageManager.PERMISSION_GRANTED }) {
            attachSurfaceCallback()
        } else {
            statusText.text = "Camera & Audio permissions required"
        }
    }

    private fun bindViews() {
        viewfinder = findViewById(R.id.viewfinder)
        statusText = findViewById(R.id.statusText)
        specBadge = findViewById(R.id.specBadge)
        btnSwitchCam = findViewById(R.id.btnSwitchCam)
        tabRaw = findViewById(R.id.tabRaw)
        longExpPreview = findViewById(R.id.longExpPreview)
        longExpBar = findViewById(R.id.longExpBar)
        manualDrawer = findViewById(R.id.manualDrawer)
        lblIso = findViewById(R.id.lblIso)
        seekIso = findViewById(R.id.seekIso)
        lblExposure = findViewById(R.id.lblExposure)
        seekExposure = findViewById(R.id.seekExposure)
        lblFocus = findViewById(R.id.lblFocus)
        seekFocus = findViewById(R.id.seekFocus)
        shutterRing = findViewById(R.id.shutterRing)
        shutterCore = findViewById(R.id.shutterCore)
        thumbView = findViewById(R.id.thumbView)

        pillLog = findViewById(R.id.pillLog)
        pillEdge = findViewById(R.id.pillEdge)
        pillNr = findViewById(R.id.pillNr)
        pillPeak = findViewById(R.id.pillPeak)
        pillZebra = findViewById(R.id.pillZebra)
        pillLut = findViewById(R.id.pillLut)
        pillFps = findViewById(R.id.pillFps)
        pillMax = findViewById(R.id.pillMax)
        pillFormat = findViewById(R.id.pillFormat)
        pillFace = findViewById(R.id.pillFace)
        chipDarkFrame = findViewById(R.id.chipDarkFrame)

        btnSwitchCam.visibility = if (hasFrontCam) View.VISIBLE else View.GONE
    }

    private fun attachSurfaceCallback() {
        viewfinder.setOnTouchListener { _, event ->
            if (event.action == MotionEvent.ACTION_UP) {
                val w = viewfinder.width.toFloat().coerceAtLeast(1f)
                val h = viewfinder.height.toFloat().coerceAtLeast(1f)
                controller?.focusAt(event.x / w, event.y / h)
                true
            } else true
        }
        viewfinder.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) {
                surfaceReady = true
                openActiveCamera(holder)
            }
            override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
                controller?.updatePreviewSize(width, height)
            }
            override fun surfaceDestroyed(holder: SurfaceHolder) {
                surfaceReady = false
                controller?.close()
                controller = null
            }
        })
    }

    private fun openActiveCamera(holder: SurfaceHolder) {
        controller?.close()
        val displayRotationDegrees = (windowManager.defaultDisplay.rotation * 90) % 360
        val c = CameraController(
            this@MainActivity, caps, this@MainActivity, sharedManual,
            displayRotationDegrees = displayRotationDegrees
        )
        controller = c
        c.faceDetectionEnabled = faceDetectionEnabled
        refreshCameraUiLabels()
        updatePhotoControls()
        syncPipelineFlags()
        val surfaceFrame = holder.surfaceFrame
        val previewWidth = viewfinder.width.takeIf { it > 0 } ?: surfaceFrame.width().coerceAtLeast(1)
        val previewHeight = viewfinder.height.takeIf { it > 0 } ?: surfaceFrame.height().coerceAtLeast(1)
        c.open(holder.surface, previewWidth, previewHeight)
    }

    private fun switchCamera() {
        if (!hasFrontCam) return
        currentFacing = if (currentFacing == CameraCharacteristics.LENS_FACING_BACK) {
            CameraCharacteristics.LENS_FACING_FRONT
        } else {
            CameraCharacteristics.LENS_FACING_BACK
        }
        caps = CameraCapabilities.probeCamera(camManager, currentFacing)
        shutterRing.progress = 0f
        longExpPreview.visibility = View.GONE
        if (surfaceReady) {
            openActiveCamera(viewfinder.holder)
        } else {
            refreshCameraUiLabels()
        }
    }

    private fun refreshCameraUiLabels() {
        val sizeText = caps.bestStillSize?.let { "${it.width}x${it.height}" } ?: "N/A"
        val formatTag = if (caps.supportsRaw) caps.cfaName else "YUV"
        specBadge.text = "${caps.facingLabel} • ${caps.hardwareLevelName} • $formatTag $sizeText"

        btnSwitchCam.text = if (caps.isFrontCamera) "REAR" else "SELFIE"
        chipDarkFrame.visibility = if (caps.supportsRaw) View.VISIBLE else View.GONE
        btnSwitchCam.setBackgroundResource(if (caps.isFrontCamera) R.drawable.bg_pill_active else R.drawable.bg_pill)
        tabRaw.text = "PHOTO"

        val activeVid = selectedVideoSize()
        val activeFps = preferredVideoFps.coerceAtMost(caps.maxFpsSupported)
        pillFps.text = "${activeVid.height}p$activeFps"

        seekIso.isEnabled = caps.supportsManualSensor
        seekExposure.isEnabled = sharedManual.autoExposure
        val evStep = caps.characteristics.get(android.hardware.camera2.CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP) ?: android.util.Rational(1, 3)
        val ev = sharedManual.evCompSteps * evStep.toFloat()
        lblExposure.text = String.format(java.util.Locale.US, "EXPOSURE %+.1f EV", ev)
        seekExposure.progress = (12 + (ev * 4f).toInt()).coerceIn(0, 24)
        if (!caps.supportsManualSensor) {
            lblIso.text = "AE ONLY"
        } else if (sharedManual.autoExposure) {
            lblIso.text = "ISO AUTO"
            seekIso.progress = 0
        } else {
            val iso = sharedManual.iso.coerceIn(caps.isoRange.lower, caps.isoRange.upper)
            lblIso.text = "ISO $iso"
        }

        seekFocus.isEnabled = !caps.supportsFixedFocus
        if (caps.supportsFixedFocus) {
            lblFocus.text = "FIXED FOCUS"
            seekFocus.progress = 0
        } else if (!sharedManual.manualFocus) {
            lblFocus.text = "AF"
            seekFocus.progress = 0
        } else {
            val dist = sharedManual.focusDistance.coerceIn(0f, caps.minFocusDistance)
            lblFocus.text = if (dist == 0f) "MF INF" else "MF ${"%.1f".format(dist)}D"
        }
        updateModeStatusText()
    }

    private fun updateModeStatusText() {
        val fmt = if (caps.supportsRaw) "RAW DNG" else "YUV PNG"
        val stackName = if (sharedManual.longExpMode == 0) "MEAN" else "TRAILS"
        statusText.text = when (currentMode) {
            ShootMode.HDR_PLUS -> "${caps.facingLabel} HDR+ (${sharedManual.hdrBurstCount}f ${if (caps.supportsRaw) "RAW" else "YUV"} NEON)"
            ShootMode.NIGHT -> "${caps.facingLabel} NIGHT • Pixel-inspired RAW/YUV multi-frame fusion"
            ShootMode.RAW -> "${caps.facingLabel} ${caps.bestStillSize?.let { String.format("%.1fMP", (it.width.toLong() * it.height.toLong()) / 1e6) } ?: ""} $fmt"
            ShootMode.VIDEO -> "${caps.facingLabel} ${pillFps.text} Unsharpened ${if (logEnabled) "H-LOG" else "NATURAL"}"
            ShootMode.LONG_EXP -> "${caps.facingLabel} ${sharedManual.longExpTargetSec}s $stackName ($fmt) • Tripod"
        }
    }

    private fun setupListeners() {
        btnSwitchCam.setOnClickListener { switchCamera() }

        findViewById<TextView>(R.id.btnInfo).setOnClickListener {
            AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle("Hardware HAL Diagnostics")
                .setMessage(HardwareDiagnostics.buildReport(caps))
                .setPositiveButton("Close", null)
                .show()
        }

        findViewById<TextView>(R.id.btnSettings).setOnClickListener { showCameraSettings() }

        findViewById<TextView>(R.id.btnManual).setOnClickListener {
            manualDrawer.visibility = if (manualDrawer.visibility == View.VISIBLE) View.GONE else View.VISIBLE
        }

        // Max Mode keeps H-LOG and temporal/spatial noise reduction enabled for video.
        pillLog.setOnClickListener {
            logEnabled = !logEnabled
            saveCameraPreferences()
            syncPipelineFlags()
            updateModeStatusText()
        }
        pillLog.isClickable = true
        pillNr.isClickable = false
        pillEdge.isClickable = false
        pillLog.alpha = 0.82f
        pillNr.alpha = 0.82f
        pillEdge.alpha = 0.62f
        pillMax.setOnClickListener {
            maxModeEnabled = !maxModeEnabled
            syncPipelineFlags()
            updateModeStatusText()
        }
        pillFormat.setOnClickListener {
            photoOutputFormat = when (photoOutputFormat) {
                PhotoOutputFormat.JPEG -> PhotoOutputFormat.PNG
                PhotoOutputFormat.PNG -> if (caps.supportsRaw) PhotoOutputFormat.RAW else PhotoOutputFormat.JPEG
                PhotoOutputFormat.RAW -> PhotoOutputFormat.JPEG
            }
            controller?.photoOutputFormat = photoOutputFormat
            updatePhotoControls()
        }
        pillFace.setOnClickListener {
            faceDetectionEnabled = !faceDetectionEnabled
            controller?.faceDetectionEnabled = faceDetectionEnabled
            controller?.applyPreviewSettings()
            updatePhotoControls()
        }
        pillPeak.setOnClickListener { peaking = !peaking; syncPipelineFlags() }
        pillZebra.setOnClickListener { zebra = !zebra; syncPipelineFlags() }
        pillLut.isClickable = false
        pillFps.setOnClickListener {
            preferredVideoFps = if (preferredVideoFps == 30 && caps.maxFpsSupported >= 60) 60 else 30
            val activeVid = selectedVideoSize()
            val actualFps = preferredVideoFps.coerceAtMost(caps.maxFpsSupported)
            controller?.videoProfile = controller?.videoProfile?.copy(fps = actualFps, size = activeVid)
                ?: VideoProfile(size = activeVid, fps = actualFps)
            pillFps.text = "${activeVid.height}p$actualFps"
            val bitrate = controller?.videoProfile?.bitrateMbps ?: if (maxModeEnabled) 300 else 60
            statusText.text = "${caps.facingLabel} Video: ${activeVid.height}p$actualFps • ${bitrate}Mbps"
        }

        val tabHdr = findViewById<TextView>(R.id.tabHdr)
        val tabVideo = findViewById<TextView>(R.id.tabVideo)
        val tabNight = findViewById<TextView>(R.id.tabNight)
        val tabLong = findViewById<TextView>(R.id.tabLong)

        fun selectMode(m: ShootMode) {
            currentMode = m
            listOf(tabHdr to ShootMode.HDR_PLUS, tabNight to ShootMode.NIGHT, tabRaw to ShootMode.RAW, tabVideo to ShootMode.VIDEO, tabLong to ShootMode.LONG_EXP)
                .forEach { (tv, mode) ->
                    val selected = mode == m
                    tv.setTextColor(if (selected) 0xFFFFFFFF.toInt() else 0xB8D0E2FF.toInt())
                    tv.setBackgroundResource(if (selected) R.drawable.bg_glass_pill_active else R.drawable.bg_glass_pill)
                    tv.alpha = if (selected) 1f else 0.82f
                }
            longExpBar.visibility = if (m == ShootMode.LONG_EXP) View.VISIBLE else View.GONE
            shutterCore.setBackgroundResource(if (m == ShootMode.VIDEO) R.drawable.bg_shutter_video else R.drawable.bg_shutter_photo)
            updateModeStatusText()
        }
        tabHdr.setOnClickListener { selectMode(ShootMode.HDR_PLUS) }
        tabNight.setOnClickListener { selectMode(ShootMode.NIGHT) }
        tabRaw.setOnClickListener { selectMode(ShootMode.RAW) }
        tabVideo.setOnClickListener { selectMode(ShootMode.VIDEO) }
        tabLong.setOnClickListener { selectMode(ShootMode.LONG_EXP) }
        selectMode(currentMode)

        val chip30 = findViewById<TextView>(R.id.chip30s)
        val chip60 = findViewById<TextView>(R.id.chip60s)
        val chip90 = findViewById<TextView>(R.id.chip90s)
        val chip240 = findViewById<TextView>(R.id.chip240s)
        val chipMode = findViewById<TextView>(R.id.chipStackMode)
        chipDarkFrame.text = if (sharedManual.longExpDarkFrame) "DARK ON" else "DARK OFF"
        chipDarkFrame.setBackgroundResource(if (sharedManual.longExpDarkFrame) R.drawable.bg_pill_active else R.drawable.bg_pill)
        chipDarkFrame.setOnClickListener {
            if (sharedManual.longExpDarkFrame) {
                sharedManual = sharedManual.copy(longExpDarkFrame = false)
                controller?.manual = sharedManual
                chipDarkFrame.text = "DARK OFF"
                chipDarkFrame.setBackgroundResource(R.drawable.bg_pill)
            } else {
                AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                    .setTitle("Dark-frame calibration")
                    .setMessage("Before starting an astrophotography capture, cover the rear camera lens completely. HelioRaw will capture one dark frame using the same exposure and ISO, then subtract its sensor-noise pattern from the light frames. Remove the lens cover before the actual sky capture.")
                    .setNegativeButton("Cancel", null)
                    .setPositiveButton("Enable") { _, _ ->
                        sharedManual = sharedManual.copy(longExpDarkFrame = true)
                        controller?.manual = sharedManual
                        chipDarkFrame.text = "DARK ON"
                        chipDarkFrame.setBackgroundResource(R.drawable.bg_pill_active)
                    }
                    .show()
            }
        }

        fun selectDur(sec: Int) {
            sharedManual = sharedManual.copy(longExpTargetSec = sec)
            controller?.manual = sharedManual
            chip30.setBackgroundResource(if (sec == 30) R.drawable.bg_pill_active else R.drawable.bg_pill)
            chip60.setBackgroundResource(if (sec == 60) R.drawable.bg_pill_active else R.drawable.bg_pill)
            chip90.setBackgroundResource(if (sec == 90) R.drawable.bg_pill_active else R.drawable.bg_pill)
            chip240.setBackgroundResource(if (sec == 240) R.drawable.bg_pill_active else R.drawable.bg_pill)
            updateModeStatusText()
        }
        chip30.setOnClickListener { selectDur(30) }
        chip60.setOnClickListener { selectDur(60) }
        chip90.setOnClickListener { selectDur(90) }
        chip240.setOnClickListener { selectDur(240) }
        chipMode.setOnClickListener {
            val next = if (sharedManual.longExpMode == 0) 1 else 0
            sharedManual = sharedManual.copy(longExpMode = next)
            controller?.manual = sharedManual
            chipMode.text = if (next == 0) "MEAN" else "TRAILS"
            updateModeStatusText()
        }

        seekIso.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                if (!caps.supportsManualSensor) return
                if (p == 0) {
                    sharedManual = sharedManual.copy(autoExposure = true)
                    lblIso.text = "ISO AUTO"
                } else {
                    val iso = caps.isoRange.lower + ((caps.isoRange.upper - caps.isoRange.lower) * (p / 100f)).toInt()
                    sharedManual = sharedManual.copy(autoExposure = false, iso = iso)
                    lblIso.text = "ISO $iso"
                }
                controller?.apply {
                    manual = sharedManual
                    applyPreviewSettings()
                }
            }
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {}
        })

        seekExposure.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                if (!fromUser || !sharedManual.autoExposure) return
                val ev = (p - 12) * 0.25f
                val steps = caps.evToCompensationStep(ev.toDouble())
                sharedManual = sharedManual.copy(evCompSteps = steps)
                val step = caps.characteristics.get(android.hardware.camera2.CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP) ?: android.util.Rational(1, 3)
                val actualEv = steps * step.toFloat()
                lblExposure.text = String.format(java.util.Locale.US, "EXPOSURE %+.1f EV", actualEv)
                controller?.apply {
                    manual = sharedManual
                    applyPreviewSettings()
                }
            }
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {}
        })

        seekFocus.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                if (caps.supportsFixedFocus) return
                if (p == 0) {
                    sharedManual = sharedManual.copy(manualFocus = false)
                    lblFocus.text = "AF"
                } else {
                    val dist = caps.minFocusDistance * ((p - 1) / 99f)
                    sharedManual = sharedManual.copy(manualFocus = true, focusDistance = dist)
                    lblFocus.text = if (dist == 0f) "MF INF" else "MF ${"%.1f".format(dist)}D"
                }
                controller?.apply {
                    manual = sharedManual
                    applyPreviewSettings()
                }
            }
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {}
        })

        findViewById<View>(R.id.shutterBtn).setOnClickListener {
            val c = controller ?: return@setOnClickListener
            c.manual = sharedManual
            when (currentMode) {
                ShootMode.HDR_PLUS -> { c.photoOutputFormat = photoOutputFormat; c.faceDetectionEnabled = faceDetectionEnabled; c.captureHdrPlusBurst() }
                ShootMode.NIGHT -> { c.photoOutputFormat = photoOutputFormat; c.faceDetectionEnabled = faceDetectionEnabled; c.captureNightMode() }
                ShootMode.RAW -> { c.photoOutputFormat = photoOutputFormat; c.faceDetectionEnabled = faceDetectionEnabled; c.capturePhoto() }
                ShootMode.VIDEO -> {
                    val rec = c.toggleVideoRecording()
                    shutterRing.progress = if (rec) 1f else 0f
                }
                ShootMode.LONG_EXP -> c.toggleLongExposure()
            }
        }

        thumbView.setOnClickListener {
            val uri = lastSavedUri ?: return@setOnClickListener
            startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri, contentResolver.getType(uri) ?: "image/*"))
        }
    }

    private fun updatePhotoControls() {
        pillFormat.text = photoOutputFormat.name
        pillFormat.setBackgroundResource(if (photoOutputFormat == PhotoOutputFormat.JPEG) R.drawable.bg_glass_pill_active else R.drawable.bg_glass_pill)
        pillFace.text = if (faceDetectionEnabled) "FACE ON" else "FACE OFF"
        pillFace.setBackgroundResource(if (faceDetectionEnabled) R.drawable.bg_glass_pill_active else R.drawable.bg_glass_pill)
        controller?.photoOutputFormat = photoOutputFormat
        controller?.faceDetectionEnabled = faceDetectionEnabled
    }


    private fun loadCameraPreferences() {
        val prefs = getSharedPreferences("helioraw_camera", MODE_PRIVATE)
        gridEnabled = prefs.getBoolean("grid_enabled", false)
        logEnabled = prefs.getBoolean("video_log", false)
        videoAspectWide = prefs.getBoolean("video_aspect_wide", true)
    }

    private fun saveCameraPreferences() {
        getSharedPreferences("helioraw_camera", MODE_PRIVATE).edit()
            .putBoolean("grid_enabled", gridEnabled)
            .putBoolean("video_log", logEnabled)
            .putBoolean("video_aspect_wide", videoAspectWide)
            .apply()
    }

    private fun selectedVideoSize(): android.util.Size {
        val targetW = if (videoAspectWide) 1920 else 1440
        val targetH = 1080
        val targetRatio = targetW.toFloat() / targetH.toFloat()
        val candidates = caps.videoSizes.filter {
            kotlin.math.abs(it.width.toFloat() / it.height.toFloat() - targetRatio) < 0.025f &&
                it.width <= targetW && it.height <= targetH
        }
        return candidates.maxByOrNull { it.width.toLong() * it.height.toLong() }
            ?: caps.pickBestVideoSize()
    }

    private fun showCameraSettings() {
        val labels = arrayOf(
            "Composition grid: " + if (gridEnabled) "Rule of thirds ON" else "OFF",
            "Video colour: " + if (logEnabled) "H-LOG" else "Natural / REC.709",
            "Video aspect ratio: " + if (videoAspectWide) "16:9" else "4:3"
        )
        AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("Camera settings")
            .setItems(labels) { _, which ->
                when (which) {
                    0 -> gridEnabled = !gridEnabled
                    1 -> logEnabled = !logEnabled
                    2 -> videoAspectWide = !videoAspectWide
                }
                saveCameraPreferences()
                syncPipelineFlags()
                refreshCameraUiLabels()
                statusText.text = "Settings updated • " +
                    (if (videoAspectWide) "16:9" else "4:3") + " • " +
                    (if (logEnabled) "H-LOG" else "Natural") + " • " +
                    (if (gridEnabled) "Grid ON" else "Grid OFF")
            }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun syncPipelineFlags() {
        val activeVid = selectedVideoSize()
        val actualFps = preferredVideoFps.coerceAtMost(caps.maxFpsSupported)
        val profile = VideoProfile(size = activeVid, fps = actualFps,
            bitrateMbps = if (maxModeEnabled) 300 else 60,
            codec = VideoCodecChoice.HEVC, edgeOff = true, noiseReductionOff = false,
            tonemapCurve = if (logEnabled) LogTonemapCurves.CurveType.HELIO_LOG else LogTonemapCurves.CurveType.STANDARD,
            applyDitherBeforeEncode = true)
        controller?.let { c ->
            c.videoProfile = profile
            c.renderFlags = RenderFlags(applyLogInShader = false, applyRec709Lut = logEnabled && lut,
                showZebra = zebra, showPeaking = peaking, showGrid = gridEnabled, applyDither = true)
            c.applyPreviewSettings()
        }
        updatePhotoControls()
        pillMax.text = if (maxModeEnabled) "MAX ON" else "MAX OFF"
        pillMax.setBackgroundResource(if (maxModeEnabled) R.drawable.bg_glass_pill_active else R.drawable.bg_glass_pill)
        pillLog.text = if (logEnabled) "COLOR H-LOG" else "COLOR NATURAL"
        pillLog.setBackgroundResource(if (logEnabled) R.drawable.bg_glass_pill_active else R.drawable.bg_glass_pill)
        pillEdge.text = "EDGE OFF"
        pillEdge.setBackgroundResource(R.drawable.bg_glass_pill)
        pillNr.text = "NR LOCK"
        pillNr.setBackgroundResource(R.drawable.bg_glass_pill)
        pillPeak.text = if (peaking) "PEAK ON" else "PEAK OFF"
        pillZebra.text = if (zebra) "ZEBRA ON" else "ZEBRA OFF"
        pillLut.text = if (logEnabled && lut) "LOG VIEW LUT" else "NATURAL VIEW"
        pillPeak.setBackgroundResource(if (peaking) R.drawable.bg_glass_pill_active else R.drawable.bg_glass_pill)
        pillZebra.setBackgroundResource(if (zebra) R.drawable.bg_glass_pill_active else R.drawable.bg_glass_pill)
        pillLut.setBackgroundResource(if (logEnabled && lut) R.drawable.bg_glass_pill_active else R.drawable.bg_glass_pill)
    }
    override fun onStatus(msg: String) = runOnUiThread { statusText.text = msg }

    override fun onMediaSaved(uri: Uri, summary: String) = runOnUiThread {
        lastSavedUri = uri
        statusText.text = summary
        if (contentResolver.getType(uri)?.startsWith("image") == true) {
            thumbView.setImageURI(uri)
        }
    }

    override fun onLongExpProgress(elapsedSec: Float, targetSec: Float, frames: Int, preview: Bitmap?) = runOnUiThread {
        if (frames == 0 && elapsedSec == 0f) {
            shutterRing.progress = 0f
            longExpPreview.visibility = View.GONE
            return@runOnUiThread
        }
        shutterRing.progress = elapsedSec / targetSec
        val remaining = (targetSec - elapsedSec).coerceAtLeast(0f).toInt()
        val timer = String.format(java.util.Locale.US, "%02d:%02d remaining", remaining / 60, remaining % 60)
        statusText.text = "${caps.facingLabel} ASTRO • $timer • ${frames} frames"
        if (preview != null) {
            longExpPreview.visibility = View.VISIBLE
            longExpPreview.setImageBitmap(preview)
        }
    }

    override fun onNightProgress(elapsedSec: Float, targetSec: Float, frames: Int) = runOnUiThread {
        if (frames <= 0 && elapsedSec <= 0f) {
            shutterRing.progress = 0f
            return@runOnUiThread
        }
        val remaining = (targetSec - elapsedSec).coerceAtLeast(0f).toInt()
        val timer = String.format(java.util.Locale.US, "%02d:%02d", remaining / 60, remaining % 60)
        shutterRing.progress = (elapsedSec / targetSec).coerceIn(0f, 1f)
        statusText.text = "NIGHT • $timer remaining • $frames frames • denoising"
    }

    override fun onError(err: String) = runOnUiThread { statusText.text = "ERR: $err" }

    override fun onDestroy() {
        controller?.close()
        super.onDestroy()
    }
}
