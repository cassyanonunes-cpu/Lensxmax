package com.lensmax.camera.core.pipeline

import android.net.Uri
import android.util.Log
import com.lensmax.camera.core.ai.EnhancementLevel
import com.lensmax.camera.core.ai.ImageEnhancer
import com.lensmax.camera.core.camera.CapturedFrame
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.atomic.AtomicLong

sealed interface PipelineEvent {
    val id: Long
    data class OriginalSaved(override val id: Long, val uri: Uri) : PipelineEvent
    data class EnhancedSaved(override val id: Long, val uri: Uri) : PipelineEvent
    data class Failed(override val id: Long, val error: Throwable) : PipelineEvent
}

/**
 * Fila pós-captura. Vive no escopo da aplicação (sobrevive à tela).
 *
 *  1. Salva o ORIGINAL imediatamente (a foto nunca se perde, mesmo se a IA falhar).
 *  2. Se a IA estiver ligada e houver [ImageEnhancer], gera e salva a versão aprimorada.
 *
 * Um consumidor só → no máximo uma inferência pesada por vez (controle de memória/temperatura).
 * Fila limitada: se encher, `submit` suspende a coroutine de quem chamou, nunca a UI.
 */
class CapturePipeline(
    private val saver: MediaStoreSaver,
    scope: CoroutineScope,
    private val enhancer: ImageEnhancer? = null,
    private val levelProvider: () -> EnhancementLevel = { EnhancementLevel.FULL },
) {
    private class Job(val id: Long, val frame: CapturedFrame, val aiEnabled: Boolean)

    private val queue = Channel<Job>(capacity = QUEUE_CAPACITY)
    private val nextId = AtomicLong()

    private val _pending = MutableStateFlow(0)
    /** Fotos ainda em processamento — alimenta o indicador discreto da UI. */
    val pending: StateFlow<Int> = _pending.asStateFlow()

    private val _events = MutableSharedFlow<PipelineEvent>(extraBufferCapacity = 16)
    val events: SharedFlow<PipelineEvent> = _events.asSharedFlow()

    val hasEnhancer: Boolean get() = enhancer != null

    init {
        scope.launch { for (job in queue) process(job) }
    }

    suspend fun submit(frame: CapturedFrame, aiEnabled: Boolean): Long {
        val id = nextId.incrementAndGet()
        _pending.update { it + 1 }
        queue.send(Job(id, frame, aiEnabled))
        return id
    }

    private suspend fun process(job: Job) {
        val baseName = "LMX_" + LocalDateTime.now().format(NAME_FORMAT)
        try {
            val original = saver.saveJpeg(
                job.frame.jpeg, "$baseName.jpg", job.frame.rotationDegrees, job.frame.exposure,
            )
            _events.emit(PipelineEvent.OriginalSaved(job.id, original))

            val level = levelProvider()
            val ai = enhancer
            if (job.aiEnabled && ai != null && level != EnhancementLevel.OFF) {
                val enhanced = withContext(Dispatchers.Default) { ai.enhance(job.frame, level) }
                if (enhanced != null) {
                    val uri = saver.saveJpeg(
                        enhanced, "${baseName}_AI.jpg", job.frame.rotationDegrees, job.frame.exposure,
                    )
                    _events.emit(PipelineEvent.EnhancedSaved(job.id, uri))
                }
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            Log.e(TAG, "Falha no job ${job.id}", t)
            _events.emit(PipelineEvent.Failed(job.id, t))
        } finally {
            _pending.update { it - 1 }
        }
    }

    private companion object {
        const val TAG = "Lensmax/Pipeline"
        const val QUEUE_CAPACITY = 4
        val NAME_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss_SSS")
    }
}
