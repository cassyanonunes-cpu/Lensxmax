package com.lensmax.camera.feature.viewfinder

import android.app.Application
import android.net.Uri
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

data class CameraUiState(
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
            val caps = camera.bind(owner, surfaceProvider, s.lensFacing, s.format)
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
    fun onShutter() {
        val state = _ui.value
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

    fun toggleLens() = _ui.update {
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
        camera.release()
    }

    private companion object {
        val NAME_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss_SSS")
    }
}
