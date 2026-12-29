package com.helioraw.camera.imaging

import android.content.Context
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.DngCreator
import android.media.Image
import android.net.Uri
import android.util.Size
import java.nio.ByteBuffer

object DngWriter {

    fun writeRawImage(
        context: Context,
        characteristics: CameraCharacteristics,
        result: CaptureResult,
        image: Image,
        orientationExif: Int,
        description: String = "HelioRaw Single RAW",
        prefix: String = "HR_RAW"
    ): Uri? {
        val (uri, os) = MediaSaver.createDngOutput(context, prefix) ?: return null
        os.use { out ->
            DngCreator(characteristics, result).use { creator ->
                creator.setOrientation(orientationExif)
                creator.setDescription(description)
                creator.writeImage(out, image)
            }
        }
        return uri
    }

    fun writeMergedBayerBuffer(
        context: Context,
        characteristics: CameraCharacteristics,
        referenceResult: CaptureResult,
        bayerSize: Size,
        bayerDirectBuffer: ByteBuffer,
        orientationExif: Int,
        description: String,
        prefix: String
    ): Uri? {
        val (uri, os) = MediaSaver.createDngOutput(context, prefix) ?: return null
        bayerDirectBuffer.rewind()
        os.use { out ->
            DngCreator(characteristics, referenceResult).use { creator ->
                creator.setOrientation(orientationExif)
                creator.setDescription(description)
                creator.writeByteBuffer(out, bayerSize, bayerDirectBuffer, 0L)
            }
        }
        return uri
    }
}
