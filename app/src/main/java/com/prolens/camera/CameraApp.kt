package com.prolens.camera

import android.app.Application
import com.prolens.camera.core.pipeline.CapturePipeline
import com.prolens.camera.core.pipeline.MediaStoreSaver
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

    val pipeline = CapturePipeline(
        saver = mediaStoreSaver,
        scope = appScope,
        enhancer = null, // core/ai: plugar aqui o LiteRtEnhancer (próximo passo)
    )
}
