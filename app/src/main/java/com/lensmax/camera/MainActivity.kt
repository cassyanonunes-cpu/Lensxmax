package com.lensmax.camera

import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import android.net.Uri
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import com.lensmax.camera.feature.preview_review.ReviewScreen
import com.lensmax.camera.ui.theme.LensmaxTheme
import com.lensmax.camera.feature.viewfinder.CameraScreen
import com.lensmax.camera.feature.viewfinder.CameraViewModel
import androidx.activity.viewModels

class MainActivity : ComponentActivity() {

    /** Mesma instância que o CameraScreen usa (escopo da Activity). */
    private val cameraVm: CameraViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Pedido de outro app ("tirar foto"/"gravar vídeo") ou atalho de câmera de vídeo
        cameraVm.setLaunchIntent(intent)
        enableEdgeToEdge()
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContent {
            LensmaxTheme {
                // Navegação mínima: visor ⇄ revisão. A câmera fica pausada enquanto a revisão está aberta.
                var review by rememberSaveable(stateSaver = ReviewTarget.Saver) { mutableStateOf<ReviewTarget?>(null) }
                val target = review
                if (target == null) {
                    CameraScreen(onOpenReview = { uri, enhanced, retouch ->
                        review = ReviewTarget(uri, enhanced, retouch)
                    })
                } else {
                    ReviewScreen(
                        uri = target.uri,
                        enhancedUri = target.enhancedUri,
                        startRetouch = target.startRetouch,
                        onClose = { review = null },
                    )
                }
            }
        }
    }
}

private data class ReviewTarget(val uri: Uri, val enhancedUri: Uri?, val startRetouch: Boolean) {
    companion object {
        val Saver = androidx.compose.runtime.saveable.Saver<ReviewTarget?, List<String>>(
            save = { t -> t?.let { listOf(it.uri.toString(), it.enhancedUri?.toString().orEmpty(), it.startRetouch.toString()) } ?: emptyList() },
            restore = { l ->
                if (l.size < 3) null
                else ReviewTarget(Uri.parse(l[0]), l[1].takeIf { it.isNotEmpty() }?.let(Uri::parse), l[2].toBoolean())
            },
        )
    }
}
