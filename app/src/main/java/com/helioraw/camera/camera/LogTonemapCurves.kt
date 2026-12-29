package com.helioraw.camera.camera

import android.hardware.camera2.params.TonemapCurve
import kotlin.math.ln
import kotlin.math.pow

object LogTonemapCurves {

    enum class CurveType(val label: String) {
        STANDARD("REC.709"),
        HELIO_LOG("H-LOG"),
        NEUTRAL_FLAT("FLAT"),
        LINEAR("LIN")
    }

    fun build(type: CurveType, maxPoints: Int): TonemapCurve {
        val n = maxPoints.coerceIn(16, 64)
        val pts = FloatArray(n * 2)

        for (i in 0 until n) {
            val x = i.toFloat() / (n - 1).toFloat()
            val y = when (type) {
                CurveType.STANDARD -> srgbOetf(x)
                CurveType.LINEAR -> x
                CurveType.HELIO_LOG -> helioLog(x)
                CurveType.NEUTRAL_FLAT -> neutralFlat(x)
            }.coerceIn(0f, 1f)
            pts[i * 2] = x
            pts[i * 2 + 1] = y
        }
        pts[0] = 0f
        pts[(n - 1) * 2] = 1f
        return TonemapCurve(pts, pts, pts)
    }

    private fun helioLog(x: Float): Float {
        return if (x < 0.01f) {
            0.07f + x * 4.5f
        } else {
            (0.072f + 0.24719f * ln(5.555556f * x + 0.052f)).coerceIn(0f, 1f)
        }
    }

    private fun neutralFlat(x: Float): Float {
        val lifted = x.pow(1f / 2.6f)
        return 0.03f + 0.92f * (lifted / (0.85f + 0.15f * lifted))
    }

    private fun srgbOetf(x: Float): Float {
        return if (x <= 0.0031308f) 12.92f * x
        else (1.055f * x.pow(1f / 2.4f) - 0.055f)
    }
}
