package com.helioraw.camera.imaging

import java.nio.ByteBuffer

object NativeProcessor {
    init {
        System.loadLibrary("helioraw_native")
    }

    external fun nativeCreateLongExpStacker(
        width: Int,
        height: Int,
        mode: Int,
        whiteLevel: Float
    ): Long

    external fun nativeDestroyLongExpStacker(handle: Long)

    external fun nativeSetDarkFrame(
        handle: Long,
        buffer: ByteBuffer,
        rowStrideBytes: Int,
        blackLevel: FloatArray
    )

    external fun nativeAccumulateLongExpFrame(
        handle: Long,
        buffer: ByteBuffer,
        rowStrideBytes: Int,
        blackLevel: FloatArray
    ): Int

    external fun nativeFinalizeLongExp(
        handle: Long,
        outDirectBuffer: ByteBuffer,
        blackLevel: FloatArray,
        suppressHotPixels: Boolean
    )

    external fun nativeBuildLongExpPreview(
        handle: Long,
        rgbaOutBuffer: ByteBuffer,
        previewW: Int,
        previewH: Int,
        blackLevel: FloatArray
    )

    external fun nativeMergeHdrPlus(
        frameBuffers: Array<ByteBuffer>,
        rowStridesBytes: IntArray,
        width: Int,
        height: Int,
        cfaPattern: Int,
        blackLevel: FloatArray,
        whiteLevel: Float,
        wbGains: FloatArray,
        ccm: FloatArray,
        iso: Float,
        exposureNs: Long,
        outRawBuffer: ByteBuffer,
        outRgbBuffer: ByteBuffer?,
        shadowLift: Float,
        highlightCompress: Float,
        chromaNoiseScale: Float
    ): IntArray

    external fun nativeConvertYuvToRgb(
        yBuffer: ByteBuffer,
        uBuffer: ByteBuffer,
        vBuffer: ByteBuffer,
        width: Int,
        height: Int,
        outRgbBuffer: ByteBuffer
    )

    external fun nativeMergeHdrPlusYuv(
        yBuffers: Array<ByteBuffer>,
        uBuffers: Array<ByteBuffer>,
        vBuffers: Array<ByteBuffer>,
        width: Int,
        height: Int,
        iso: Float,
        outRgbBuffer: ByteBuffer,
        shadowLift: Float,
        highlightCompress: Float,
        chromaNoiseScale: Float
    ): IntArray

    external fun nativeCreateLongExpYuvStacker(
        width: Int,
        height: Int,
        mode: Int
    ): Long

    external fun nativeDestroyLongExpYuvStacker(handle: Long)

    external fun nativeAccumulateLongExpYuvFrame(
        handle: Long,
        yBuffer: ByteBuffer,
        uBuffer: ByteBuffer,
        vBuffer: ByteBuffer
    ): Int

    external fun nativeFinalizeLongExpYuv(
        handle: Long,
        outRgbBuffer: ByteBuffer,
        suppressHotPixels: Boolean
    )

    external fun nativeBuildLongExpYuvPreview(
        handle: Long,
        rgbaOutBuffer: ByteBuffer,
        previewW: Int,
        previewH: Int
    )
}
