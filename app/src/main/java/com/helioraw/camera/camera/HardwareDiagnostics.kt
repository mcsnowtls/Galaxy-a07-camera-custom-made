package com.helioraw.camera.camera

import android.os.Build
import com.helioraw.camera.video.VideoEncoder

object HardwareDiagnostics {
    fun buildReport(caps: CameraCapabilities): String {
        val sb = StringBuilder()
        sb.appendLine("== CAMERA2 HAL (ID ${caps.cameraId} • ${caps.facingLabel}) ==")
        sb.appendLine("Hardware Level : ${caps.hardwareLevelName}")
        sb.appendLine("Pipeline       : ${if (caps.supportsRaw) "RAW_SENSOR (DNG + HDR+ NEON)" else "YUV_420_888 (PNG + HDR+ Float)"}")
        sb.appendLine("Aperture       : ${caps.aperture?.let { "f/$it" } ?: "N/A"}")
        sb.appendLine("Sensor Orient  : ${caps.sensorOrientation}°")
        sb.appendLine("RAW_SENSOR     : ${caps.supportsRaw} (${caps.rawSize?.width ?: 0}x${caps.rawSize?.height ?: 0} ${caps.cfaName})")
        sb.appendLine("MAX YUV_420    : ${caps.maxYuvSize?.let { "${it.width}x${it.height}" } ?: "N/A"}")
        sb.appendLine("MANUAL_SENSOR  : ${caps.supportsManualSensor}")
        sb.appendLine("ISO Range      : ${caps.isoRange.lower} - ${caps.isoRange.upper}")
        sb.appendLine("Exposure Range : ${caps.exposureRangeNs.lower / 1000}us - ${String.format("%.2f", caps.exposureRangeNs.upper / 1e9)}s")
        sb.appendLine("AE Comp / Lock : ${caps.aeCompensationRange} (step ${caps.aeCompensationStep}) | lock=${caps.supportsAeLock}")
        sb.appendLine("Focus          : ${if (caps.supportsFixedFocus) "FIXED" else "${caps.minFocusDistance} diopters"}")
        sb.appendLine("EDGE_MODE_OFF  : ${caps.supportsEdgeOff}")
        sb.appendLine("NR_MODE_OFF    : ${caps.supportsNrOff} (MINIMAL=${caps.supportsNrMinimal})")
        sb.appendLine("EFFECT_OFF     : ${caps.supportsEffectOff} | FACE_DET_OFF=${caps.supportsFaceDetectOff}")
        sb.appendLine("ABERR / DIST   : ${caps.supportsAberrationOff} / ${caps.supportsDistortionOff} | HOTPX_OFF=${caps.supportsHotPixelOff}")
        sb.appendLine("TONEMAP_CURVE  : ${caps.supportsTonemapCurve} (max ${caps.maxTonemapPoints} pts)")
        sb.appendLine("HLG10 10-bit   : ${caps.supportsHlg10} (API ${Build.VERSION.SDK_INT})")
        sb.appendLine("Hardware OIS   : ${caps.hasOis}")
        sb.appendLine("White / Black  : ${caps.whiteLevel.toInt()} / ${caps.blackLevel.joinToString(",") { it.toInt().toString() }}")
        sb.appendLine("Best Video     : ${caps.pickBestVideoSize().let { "${it.width}x${it.height}" }} (max ${caps.maxFpsSupported} fps)")
        sb.appendLine("FPS Ranges     : ${caps.fpsRanges.joinToString(" ") { "[${it.lower}-${it.upper}]" }}")
        sb.appendLine()
        sb.appendLine("== VIDEO ENCODERS (MediaCodec) ==")
        for (enc in VideoEncoder.queryHardwareEncoders()) {
            sb.appendLine("${enc.encoderName} (${enc.mime})")
            sb.appendLine("  max=${enc.maxWidth}x${enc.maxHeight} | ${enc.maxBitrateMbps}Mbps | Main10=${enc.supportsMain10}")
        }
        return sb.toString()
    }
}
