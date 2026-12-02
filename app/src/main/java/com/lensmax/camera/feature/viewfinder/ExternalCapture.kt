package com.lensmax.camera.feature.viewfinder

import android.content.Intent
import android.net.Uri
import android.provider.MediaStore
import androidx.core.content.IntentCompat

/**
 * Pedido de outro app ("tirar foto"/"gravar vídeo") — é o que faz o Lensmax poder substituir a câmera padrão.
 * [output] é o arquivo onde o app que pediu quer receber o resultado (MediaStore.EXTRA_OUTPUT), quando informado.
 */
sealed interface ExternalRequest {
    data object None : ExternalRequest
    data class Photo(val output: Uri?) : ExternalRequest
    data class Video(val output: Uri?) : ExternalRequest

    companion object {
        fun from(intent: Intent?): ExternalRequest {
            intent ?: return None
            val out = IntentCompat.getParcelableExtra(intent, MediaStore.EXTRA_OUTPUT, Uri::class.java)
                ?: intent.clipData?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.uri
            return when (intent.action) {
                MediaStore.ACTION_IMAGE_CAPTURE, MediaStore.ACTION_IMAGE_CAPTURE_SECURE -> Photo(out)
                MediaStore.ACTION_VIDEO_CAPTURE -> Video(out)
                else -> None
            }
        }

        /** Atalhos "abrir câmera de vídeo" do sistema abrem já no modo vídeo (sem devolver resultado). */
        fun wantsVideoMode(intent: Intent?): Boolean = intent?.action == MediaStore.INTENT_ACTION_VIDEO_CAMERA
    }
}

/** Resposta para o app que pediu: RESULT_OK + dados, ou cancelado. */
data class ExternalResult(val ok: Boolean, val data: Intent? = null)
