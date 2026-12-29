package com.helioraw.camera.imaging

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Matrix
import android.media.ExifInterface
import android.net.Uri
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import java.io.OutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object MediaSaver {
    private fun timestamp(): String =
        SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date())

    fun createDngOutput(context: Context, prefix: String = "HR_RAW"): Pair<Uri, OutputStream>? {
        val name = "${prefix}_${timestamp()}.dng"
        val cv = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, name)
            put(MediaStore.Images.Media.MIME_TYPE, "image/x-adobe-dng")
            put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_DCIM}/HelioRaw")
        }
        val uri = context.contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, cv) ?: return null
        val os = context.contentResolver.openOutputStream(uri) ?: return null
        return uri to os
    }

    fun saveJpegBitmap(
        context: Context,
        bitmap: Bitmap,
        prefix: String = "HR_HDR",
        quality: Int = 97,
        orientationExif: Int = ExifInterface.ORIENTATION_NORMAL
    ): Uri? {
        val name = "${prefix}_${timestamp()}.jpg"
        val cv = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, name)
            put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
            put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_DCIM}/HelioRaw")
        }
        val uri = context.contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, cv) ?: return null
        context.contentResolver.openOutputStream(uri)?.use { os ->
            bitmap.compress(Bitmap.CompressFormat.JPEG, quality, os)
        }
        if (orientationExif != ExifInterface.ORIENTATION_NORMAL) {
            writeExifOrientation(context, uri, orientationExif)
        }
        return uri
    }

    fun savePngBitmap(
        context: Context,
        bitmap: Bitmap,
        prefix: String = "HR_CLEAN",
        orientationExif: Int = ExifInterface.ORIENTATION_NORMAL
    ): Uri? {
        val name = "${prefix}_${timestamp()}.png"
        val cv = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, name)
            put(MediaStore.Images.Media.MIME_TYPE, "image/png")
            put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_DCIM}/HelioRaw")
        }
        val uri = context.contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, cv) ?: return null
        val deg = exifToDegrees(orientationExif)
        var rotated: Bitmap? = null
        val target = if (deg != 0f) {
            try {
                val m = Matrix().apply { postRotate(deg) }
                rotated = Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, m, false)
                rotated
            } catch (_: OutOfMemoryError) {
                bitmap
            }
        } else {
            bitmap
        }
        try {
            context.contentResolver.openOutputStream(uri)?.use { os ->
                target.compress(Bitmap.CompressFormat.PNG, 100, os)
            }
            if (target === bitmap && orientationExif != ExifInterface.ORIENTATION_NORMAL) {
                writeExifOrientation(context, uri, orientationExif)
            }
        } finally {
            if (rotated != null && !rotated.isRecycled) rotated.recycle()
        }
        return uri
    }

    private fun exifToDegrees(orientationExif: Int): Float = when (orientationExif) {
        ExifInterface.ORIENTATION_ROTATE_90 -> 90f
        ExifInterface.ORIENTATION_ROTATE_180 -> 180f
        ExifInterface.ORIENTATION_ROTATE_270 -> 270f
        else -> 0f
    }

    private fun writeExifOrientation(context: Context, uri: Uri, orientationExif: Int) {
        try {
            context.contentResolver.openFileDescriptor(uri, "rw")?.use { pfd ->
                ExifInterface(pfd.fileDescriptor).apply {
                    setAttribute(ExifInterface.TAG_ORIENTATION, orientationExif.toString())
                    saveAttributes()
                }
            }
        } catch (_: Throwable) {
            // Keep saved image even if OEM MediaStore denies fd Exif rewrite
        }
    }

    fun createVideoPfd(context: Context, prefix: String = "HR_LOG"): Pair<Uri, ParcelFileDescriptor>? {
        val name = "${prefix}_${timestamp()}.mp4"
        val cv = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, name)
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            put(MediaStore.Video.Media.RELATIVE_PATH, "${Environment.DIRECTORY_MOVIES}/HelioRaw")
        }
        val uri = context.contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, cv) ?: return null
        val pfd = context.contentResolver.openFileDescriptor(uri, "rw") ?: return null
        return uri to pfd
    }
}
