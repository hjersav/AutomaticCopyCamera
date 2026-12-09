package io.github.automaticcopycamera

import android.content.ContentResolver
import android.content.ContentValues
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.os.Environment
import android.provider.MediaStore
import java.io.File
import java.io.IOException
import java.util.UUID
import kotlin.math.roundToInt

private const val MAX_EDGE = 2560
private const val MAX_BYTES = 10L * 1024L * 1024L

fun prepareShot(original: File, output: File, id: UUID): Shot {
    val bitmap = ImageDecoder.decodeBitmap(ImageDecoder.createSource(original)) { decoder, info, _ ->
        val width = info.size.width
        val height = info.size.height
        val scale = MAX_EDGE.toDouble() / maxOf(width, height)
        decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
        if (scale < 1) {
            decoder.setTargetSize(
                (width * scale).roundToInt().coerceAtLeast(1),
                (height * scale).roundToInt().coerceAtLeast(1)
            )
        }
    }
    try {
        for (quality in listOf(90, 78, 65)) {
            val compressed = output.outputStream().use {
                bitmap.compress(Bitmap.CompressFormat.JPEG, quality, it)
            }
            if (compressed && output.length() in 1..MAX_BYTES) return Shot(id, output)
        }
        throw IOException("Could not prepare the photo for transfer")
    } catch (error: Exception) {
        output.delete()
        throw error
    } finally {
        bitmap.recycle()
    }
}

fun saveOriginal(resolver: ContentResolver, original: File, id: UUID) {
    val values = ContentValues().apply {
        put(MediaStore.Images.Media.DISPLAY_NAME, "ACC-$id.jpg")
        put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
        put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_PICTURES}/Automatic Copy Camera")
        put(MediaStore.Images.Media.IS_PENDING, 1)
    }
    val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
        ?: throw IOException("Could not create the gallery image")
    try {
        val stream = resolver.openOutputStream(uri) ?: throw IOException("Gallery is unavailable")
        stream.use { output -> original.inputStream().use { it.copyTo(output) } }
        val ready = ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }
        if (resolver.update(uri, ready, null, null) != 1) throw IOException("Could not finish gallery save")
    } catch (error: Exception) {
        runCatching { resolver.delete(uri, null, null) }
        throw error
    }
}
