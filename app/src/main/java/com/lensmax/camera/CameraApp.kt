package com.lensmax.camera

import android.app.Application
import com.lensmax.camera.core.ai.gemini.GeminiSettings
import com.lensmax.camera.core.pipeline.CapturePipeline
import com.lensmax.camera.core.pipeline.MediaStoreSaver
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

class CameraApp : Application() {
    lateinit var container: AppContainer
        private set

    override fun onCreate() {
        super.onCreate()
        container = AppContainer(this)
    }
}

/** DI manual simples. Troque por Hilt/Koin quando o projeto crescer. */
class AppContainer(app: Application) {
    /** Escopo da aplicação: o pós-processamento continua mesmo se a tela for fechada. */
    val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    val mediaStoreSaver = MediaStoreSaver(app)

    /** Chave/modelo do Gemini (cifrados no aparelho). */
    val geminiSettings = GeminiSettings(app)

    val pipeline = CapturePipeline(
        saver = mediaStoreSaver,
        scope = appScope,
        enhancer = null, // core/ai: plugar aqui o LiteRtEnhancer (próximo passo)
    )
}
