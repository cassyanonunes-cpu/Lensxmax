package com.lensmax.camera.feature.viewfinder

import android.app.Application
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.net.Uri
import android.os.ParcelFileDescriptor
import androidx.camera.video.FileDescriptorOutputOptions
import androidx.camera.video.VideoRecordEvent
import com.lensmax.camera.core.camera.CapturedFrame
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.max
import kotlin.math.roundToInt
import androidx.camera.core.CameraSelector
import androidx.camera.core.MeteringPointFactory
import androidx.camera.core.Preview
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.viewModelScope
import com.lensmax.camera.CameraApp
import com.lensmax.camera.core.camera.CameraManager
import com.lensmax.camera.core.camera.CaptureFormat
import com.lensmax.camera.core.pipeline.PipelineEvent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

enum class CamMode { PHOTO, VIDEO }

data class CameraUiState(
    val mode: CamMode = CamMode.PHOTO,
    val recording: Boolean = false,
    val recordSeconds: Long = 0,
    /** Pedido de outro app (foto/vídeo para devolver). */
    val external: ExternalRequest = ExternalRequest.None,
    /** Foto aguardando "Usar foto" / "Tirar de novo" (pedido externo). */
    val confirmPreview: Bitmap? = null,
    val delivering: Boolean = false,
    val lensFacing: Int = CameraSelector.LENS_FACING_BACK,
    val format: CaptureFormat = CaptureFormat.JPEG,
    val aiEnabled: Boolean = true,
    val showProPanel: Boolean = false,
    val inFlightCaptures: Int = 0,
    val lastSavedUri: Uri? = null,
    val lastEnhancedUri: Uri? = null,
    /** Foto recém-salva para a qual oferecemos "Aprimorar" por alguns segundos. */
    val offerRetouchUri: Uri? = null,
    val evIndex: Int = 0,
    val message: String? = null,
)

class CameraViewModel(app: Application) : AndroidViewModel(app) {

    private val container = (app as CameraApp).container
    private val pipeline = container.pipeline
    private val camera = CameraManager(app)

    private val _ui = MutableStateFlow(CameraUiState())
    val ui: StateFlow<CameraUiState> = _ui.asStateFlow()

    val capabilities = camera.capabilities
    val telemetry = camera.telemetry
    val histogram = camera.histogram
    val manual = camera.manual
    val zoom = camera.zoom
    val pendingProcessing = pipeline.pending
    val aiAvailable: Boolean get() = pipeline.hasEnhancer

    private var lastOriginalId = -1L

    /** Feedback instantâneo do obturador (flash na tela), emitido no toque — antes da captura terminar. */
    private val _shutter = MutableSharedFlow<Unit>(extraBufferCapacity = 4)
    val shutterEvents: SharedFlow<Unit> = _shutter.asSharedFlow()

    /** Resposta para o app que pediu a foto/vídeo; a Activity finaliza ao receber. */
    private val _externalResult = MutableSharedFlow<ExternalResult>(extraBufferCapacity = 1)
    val externalResult: SharedFlow<ExternalResult> = _externalResult.asSharedFlow()

    private var pendingFrame: CapturedFrame? = null
    private var externalPfd: ParcelFileDescriptor? = null
    private var externalHandled = false

    /** Chamado uma vez pela Activity com a intent que abriu o app. */
    fun setLaunchIntent(intent: Intent?) {
        if (externalHandled) return
        externalHandled = true
        val req = ExternalRequest.from(intent)
        val mode = when {
            req is ExternalRequest.Video || ExternalRequest.wantsVideoMode(intent) -> CamMode.VIDEO
            else -> CamMode.PHOTO
        }
        _ui.update { it.copy(external = req, mode = mode, format = CaptureFormat.JPEG) }
    }

    init {
        viewModelScope.launch {
            pipeline.events.collect { e ->
                when (e) {
                    is PipelineEvent.OriginalSaved -> {
                        lastOriginalId = e.id
                        _ui.update { it.copy(lastSavedUri = e.uri, lastEnhancedUri = null, offerRetouchUri = e.uri) }
                    }
                    is PipelineEvent.EnhancedSaved ->
                        if (e.id == lastOriginalId) _ui.update { it.copy(lastEnhancedUri = e.uri) }
                    is PipelineEvent.Failed -> _ui.update { it.copy(message = "Falha ao salvar: ${e.error.message}") }
                }
            }
        }
    }

    suspend fun bindCamera(owner: LifecycleOwner, surfaceProvider: Preview.SurfaceProvider) {
        val s = _ui.value
        try {
            val caps = camera.bind(owner, surfaceProvider, s.lensFacing, s.format, video = s.mode == CamMode.VIDEO)
            _ui.update { it.copy(evIndex = 0) }
            if (s.format == CaptureFormat.RAW_DNG && !caps.supportsRawCapture) {
                _ui.update { it.copy(format = CaptureFormat.JPEG, message = "RAW não suportado nesta lente") }
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            _ui.update { it.copy(message = "Falha ao abrir a câmera: ${e.message}") }
        }
    }

    /** Disparo: retorna na hora. Captura + pipeline rodam em background. */
    fun onShutter(audioAllowed: Boolean = false) {
        val state = _ui.value
        if (state.mode == CamMode.VIDEO) {
            toggleRecording(audioAllowed)
            return
        }
        if (state.external is ExternalRequest.Photo) {
            captureForExternal()
            return
        }
        _shutter.tryEmit(Unit)
        _ui.update { it.copy(inFlightCaptures = it.inFlightCaptures + 1) }

        viewModelScope.launch {
            try {
                when (state.format) {
                    CaptureFormat.JPEG -> {
                        val frame = camera.captureJpeg()
                        pipeline.submit(frame, state.aiEnabled)
                    }
                    CaptureFormat.RAW_DNG -> {
                        val name = "LMX_" + LocalDateTime.now().format(NAME_FORMAT) + ".dng"
                        val uri = camera.captureToFile(container.mediaStoreSaver.rawOutputOptions(name))
                        _ui.update { it.copy(lastSavedUri = uri, lastEnhancedUri = null, offerRetouchUri = uri) }
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                _ui.update { it.copy(message = "Falha na captura: ${e.message}") }
            } finally {
                _ui.update { it.copy(inFlightCaptures = (it.inFlightCaptures - 1).coerceAtLeast(0)) }
            }
        }
    }

    fun setMode(mode: CamMode) {
        val s = _ui.value
        if (s.recording || s.mode == mode || s.external != ExternalRequest.None) return
        _ui.update { it.copy(mode = mode, showProPanel = false, format = CaptureFormat.JPEG) }
    }

    // ------------------------------------------------------------------ vídeo

    private fun toggleRecording(audioAllowed: Boolean) {
        if (camera.isRecording) {
            camera.stopRecording()
            return
        }
        val ext = _ui.value.external as? ExternalRequest.Video
        try {
            val output = if (ext?.output != null) {
                val pfd = resolver().openFileDescriptor(ext.output, "rw")
                    ?: resolver().openFileDescriptor(ext.output, "w")
                    ?: throw IllegalStateException("Destino do vídeo indisponível")
                externalPfd = pfd
                FileDescriptorOutputOptions.Builder(pfd).build()
            } else {
                container.mediaStoreSaver.videoOutputOptions("LMX_" + LocalDateTime.now().format(NAME_FORMAT) + ".mp4")
            }
            camera.startRecording(output, audioAllowed) { e -> onVideoEvent(e) }
            _ui.update { it.copy(recording = true, recordSeconds = 0) }
        } catch (e: Exception) {
            closeExternalPfd()
            _ui.update { it.copy(message = "Não foi possível gravar: ${e.message}") }
        }
    }

    private fun onVideoEvent(e: VideoRecordEvent) {
        when (e) {
            is VideoRecordEvent.Status -> {
                val sec = e.recordingStats.recordedDurationNanos / 1_000_000_000L
                if (sec != _ui.value.recordSeconds) _ui.update { it.copy(recordSeconds = sec) }
            }
            is VideoRecordEvent.Finalize -> {
                closeExternalPfd()
                _ui.update { it.copy(recording = false, recordSeconds = 0) }
                val ok = !e.hasError() || e.error == VideoRecordEvent.Finalize.ERROR_SOURCE_INACTIVE
                val uri = e.outputResults.outputUri.takeIf { it != Uri.EMPTY }
                val ext = _ui.value.external
                if (ext is ExternalRequest.Video) {
                    val target = ext.output ?: uri
                    _externalResult.tryEmit(
                        if (ok && target != null) ExternalResult(true, Intent().setData(target).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
                        else ExternalResult(false)
                    )
                } else if (ok && uri != null) {
                    _ui.update { it.copy(lastSavedUri = uri, lastEnhancedUri = null) }
                } else {
                    _ui.update { it.copy(message = "Falha ao salvar o vídeo (erro ${e.error})") }
                }
            }
            else -> Unit
        }
    }

    private fun closeExternalPfd() {
        runCatching { externalPfd?.close() }
        externalPfd = null
    }

    // ------------------------------------------------------------------ pedido de foto de outro app

    private fun captureForExternal() {
        if (_ui.value.confirmPreview != null || _ui.value.inFlightCaptures > 0) return
        _shutter.tryEmit(Unit)
        _ui.update { it.copy(inFlightCaptures = 1) }
        viewModelScope.launch {
            try {
                val frame = camera.captureJpeg()
                pendingFrame = frame
                val preview = withContext(Dispatchers.Default) { decodeRotated(frame, maxDim = 1600) }
                _ui.update { it.copy(confirmPreview = preview) }
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                _ui.update { it.copy(message = "Falha na captura: ${e.message}") }
            } finally {
                _ui.update { it.copy(inFlightCaptures = 0) }
            }
        }
    }

    fun retakeExternal() {
        pendingFrame = null
        _ui.update { it.copy(confirmPreview = null) }
    }

    /** "Usar foto": grava no arquivo pedido (ou devolve a miniatura) e encerra. */
    fun useExternalPhoto() {
        val frame = pendingFrame ?: return
        val out = (_ui.value.external as? ExternalRequest.Photo)?.output
        _ui.update { it.copy(delivering = true) }
        viewModelScope.launch {
            try {
                val data = withContext(Dispatchers.IO) {
                    if (out != null) {
                        resolver().openOutputStream(out, "w")?.use { os ->
                            if (frame.rotationDegrees == 0) {
                                os.write(frame.jpeg) // sem rotação: bytes originais, qualidade máxima
                            } else {
                                val bmp = decodeRotated(frame, maxDim = Int.MAX_VALUE)
                                bmp.compress(Bitmap.CompressFormat.JPEG, 95, os)
                                bmp.recycle()
                            }
                        } ?: throw IllegalStateException("Destino da foto indisponível")
                        Intent()
                    } else {
                        // Sem destino: o padrão do Android é devolver uma miniatura em "data".
                        Intent().putExtra("data", decodeRotated(frame, maxDim = 320))
                    }
                }
                _externalResult.tryEmit(ExternalResult(true, data))
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                _ui.update { it.copy(delivering = false, message = "Falha ao entregar a foto: ${e.message}") }
            }
        }
    }

    fun cancelExternal() {
        if (camera.isRecording) camera.stopRecording()
        _externalResult.tryEmit(ExternalResult(false))
    }

    private fun decodeRotated(frame: CapturedFrame, maxDim: Int): Bitmap {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(frame.jpeg, 0, frame.jpeg.size, bounds)
        var sample = 1
        while (max(bounds.outWidth, bounds.outHeight) / (sample * 2) >= maxDim) sample *= 2
        val raw = BitmapFactory.decodeByteArray(frame.jpeg, 0, frame.jpeg.size, BitmapFactory.Options().apply { inSampleSize = sample })
            ?: throw IllegalStateException("Foto inválida")
        val longest = max(raw.width, raw.height)
        val scale = if (longest > maxDim) maxDim.toFloat() / longest else 1f
        if (frame.rotationDegrees == 0 && scale == 1f) return raw
        val m = Matrix().apply {
            postScale(scale, scale)
            postRotate(frame.rotationDegrees.toFloat())
        }
        return Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, m, true).also { if (it !== raw) raw.recycle() }
    }

    private fun resolver() = getApplication<Application>().contentResolver

    fun toggleLens() = _ui.update {
        if (it.recording) return@update it
        it.copy(
            lensFacing = if (it.lensFacing == CameraSelector.LENS_FACING_BACK)
                CameraSelector.LENS_FACING_FRONT else CameraSelector.LENS_FACING_BACK
        )
    }

    fun toggleFormat() {
        val caps = capabilities.value
        _ui.update {
            when {
                it.format == CaptureFormat.RAW_DNG -> it.copy(format = CaptureFormat.JPEG)
                caps?.supportsRawCapture == true -> it.copy(format = CaptureFormat.RAW_DNG)
                else -> it.copy(message = "Este sensor não expõe RAW")
            }
        }
    }

    fun toggleAi() = _ui.update { it.copy(aiEnabled = !it.aiEnabled) }
    fun toggleProPanel() = _ui.update { it.copy(showProPanel = !it.showProPanel) }
    fun consumeMessage() = _ui.update { it.copy(message = null) }
    fun dismissRetouchOffer() = _ui.update { it.copy(offerRetouchUri = null) }

    fun unbindCamera() = camera.unbind()

    fun setZoom(ratio: Float) = camera.setZoomRatio(ratio)
    fun zoomBy(factor: Float) = camera.zoomBy(factor)

    fun onTap(factory: MeteringPointFactory, x: Float, y: Float): Boolean = camera.tapToFocus(factory, x, y)
    fun setTargetRotation(rotation: Int) = camera.setTargetRotation(rotation)

    fun setManualExposure(iso: Int, exposureNs: Long) = camera.setManualExposure(iso, exposureNs)
    fun setAutoExposure() = camera.setAutoExposure()
    fun setAeLock(locked: Boolean) = camera.setAeLock(locked)
    fun setFocusDistance(diopters: Float?) = camera.setFocusDistance(diopters)
    fun setWhiteBalance(mode: Int?) = camera.setWhiteBalance(mode)
    fun setEv(index: Int) {
        camera.setExposureCompensation(index)
        _ui.update { it.copy(evIndex = index) }
    }

    override fun onCleared() {
        closeExternalPfd()
        camera.release()
    }

    private companion object {
        val NAME_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss_SSS")
    }
}
