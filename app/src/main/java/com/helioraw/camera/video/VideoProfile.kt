package com.helioraw.camera.video

import android.util.Size
import com.helioraw.camera.camera.LogTonemapCurves

enum class VideoCodecChoice(val mime: String, val label: String) {
    HEVC("video/hevc", "H.265"),
    AVC("video/avc", "H.264")
}

data class VideoProfile(
    val size: Size = Size(1920, 1080),
    val fps: Int = 30,
    val bitrateMbps: Int = 80,
    val codec: VideoCodecChoice = VideoCodecChoice.HEVC,
    val prefer10BitIfAvailable: Boolean = true,
    val useCbr: Boolean = false,
    val iFrameIntervalSec: Float = 0.5f,
    val edgeOff: Boolean = true,
    val noiseReductionOff: Boolean = true,
    val tonemapCurve: LogTonemapCurves.CurveType = LogTonemapCurves.CurveType.HELIO_LOG,
    val useShaderPipeline: Boolean = true,
    val applyDitherBeforeEncode: Boolean = true
) {
    val label: String
        get() = "${size.height}p$fps ${codec.label} ${bitrateMbps}M"
}
