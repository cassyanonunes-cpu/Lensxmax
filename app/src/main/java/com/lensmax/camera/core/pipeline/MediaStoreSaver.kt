package com.lensmax.camera.core.pipeline

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.provider.MediaStore
import android.util.Log
import androidx.camera.core.ImageCapture
import androidx.camera.video.MediaStoreOutputOptions
import androidx.exifinterface.media.ExifInterface
import com.lensmax.camera.core.camera.ExposureTelemetry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.IOException
import java.util.Locale

/** Grava na galeria pública (Pictures/Lensmax) via MediaStore — sem permissão de armazenamento (API 29+). */
class MediaStoreSaver(context: Context) {

    private val resolver = context.applicationContext.contentResolver
    private val collection: Uri =
        MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)

    /**
     * Grava os bytes JPEG como vieram (sem recompressão) e ajusta só o EXIF.
     * IS_PENDING esconde o arquivo da galeria até estar completo.
     */
    suspend fun saveJpeg(
        bytes: ByteArray,
        displayName: String,
        rotationDegrees: Int,
        exposure: ExposureTelemetry?,
    ): Uri = withContext(Dispatchers.IO) {
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, displayName)
            put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
            put(MediaStore.Images.Media.RELATIVE_PATH, ALBUM)
            put(MediaStore.Images.Media.DATE_TAKEN, System.currentTimeMillis())
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        val uri = resolver.insert(collection, values) ?: throw IOException("MediaStore insert falhou")

        try {
            resolver.openOutputStream(uri)?.use { it.write(bytes) }
                ?: throw IOException("Não foi possível abrir $uri")

            // EXIF não pode derrubar o salvamento: se falhar, a foto fica com o EXIF do HAL.
            runCatching {
                resolver.openFileDescriptor(uri, "rw")?.use { pfd ->
                    ExifInterface(pfd.fileDescriptor).apply {
                        setAttribute(ExifInterface.TAG_ORIENTATION, exifOrientation(rotationDegrees).toString())
                        setAttribute(ExifInterface.TAG_SOFTWARE, "Lensmax")
                        if (getAttribute(ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY) == null) {
                            exposure?.iso?.let { setAttribute(ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY, it.toString()) }
                        }
                        if (getAttribute(ExifInterface.TAG_EXPOSURE_TIME) == null) {
                            exposure?.exposureNs?.let {
                                setAttribute(ExifInterface.TAG_EXPOSURE_TIME, String.format(Locale.US, "%.6f", it / 1e9))
                            }
                        }
                        saveAttributes()
                    }
                }
            }.onFailure { Log.w(TAG, "EXIF não gravado em $displayName", it) }

            resolver.update(uri, ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }, null, null)
            uri
        } catch (t: Throwable) {
            resolver.delete(uri, null, null)
            throw t
        }
    }

    /** Destino para o CameraX gravar RAW direto (DNG). */
    fun rawOutputOptions(displayName: String): ImageCapture.OutputFileOptions {
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, displayName)
            put(MediaStore.Images.Media.MIME_TYPE, "image/x-adobe-dng")
            put(MediaStore.Images.Media.RELATIVE_PATH, ALBUM)
        }
        return ImageCapture.OutputFileOptions.Builder(resolver, collection, values).build()
    }

    /** Destino de vídeo na galeria pública (Movies/Lensmax). */
    fun videoOutputOptions(displayName: String): MediaStoreOutputOptions {
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, displayName)
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            put(MediaStore.Video.Media.RELATIVE_PATH, VIDEO_ALBUM)
        }
        return MediaStoreOutputOptions.Builder(
            resolver,
            MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY),
        ).setContentValues(values).build()
    }

    private fun exifOrientation(degrees: Int): Int = when (degrees) {
        90 -> ExifInterface.ORIENTATION_ROTATE_90
        180 -> ExifInterface.ORIENTATION_ROTATE_180
        270 -> ExifInterface.ORIENTATION_ROTATE_270
        else -> ExifInterface.ORIENTATION_NORMAL
    }

    private companion object {
        const val TAG = "Lensmax/Saver"
        const val ALBUM = "Pictures/Lensmax"
        const val VIDEO_ALBUM = "Movies/Lensmax"
    }
}
