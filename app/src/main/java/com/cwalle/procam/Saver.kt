package com.cwalle.procam

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.net.Uri
import android.provider.MediaStore
import androidx.exifinterface.media.ExifInterface
import java.io.ByteArrayInputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Writes photos to DCIM/ProCam via MediaStore (shows up in Gallery). */
object Saver {
    private fun insert(ctx: Context): Uri? {
        val name = "PRO_" + SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date()) + ".jpg"
        val cv = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, name)
            put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
            put(MediaStore.Images.Media.RELATIVE_PATH, "DCIM/ProCam")
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        return ctx.contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, cv)
    }

    private fun publish(ctx: Context, uri: Uri) {
        val cv = ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }
        ctx.contentResolver.update(uri, cv, null, null)
    }

    fun saveJpeg(ctx: Context, bytes: ByteArray): Uri? {
        val uri = insert(ctx) ?: return null
        ctx.contentResolver.openOutputStream(uri)?.use { it.write(bytes) }
        publish(ctx, uri)
        return uri
    }

    fun saveBitmap(ctx: Context, bmp: Bitmap): Uri? {
        val uri = insert(ctx) ?: return null
        ctx.contentResolver.openOutputStream(uri)?.use { bmp.compress(Bitmap.CompressFormat.JPEG, 96, it) }
        publish(ctx, uri)
        return uri
    }

    fun exifRotation(bytes: ByteArray): Int =
        try { ExifInterface(ByteArrayInputStream(bytes)).rotationDegrees } catch (e: Exception) { 0 }

    fun rotate(b: Bitmap, deg: Int): Bitmap {
        if (deg == 0) return b
        val m = Matrix().apply { postRotate(deg.toFloat()) }
        val r = Bitmap.createBitmap(b, 0, 0, b.width, b.height, m, true)
        if (r !== b) b.recycle()
        return r
    }

    fun thumb(bytes: ByteArray): Bitmap? {
        val o = BitmapFactory.Options().apply { inSampleSize = 16 }
        val b = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, o) ?: return null
        return rotate(b, exifRotation(bytes))
    }
}
