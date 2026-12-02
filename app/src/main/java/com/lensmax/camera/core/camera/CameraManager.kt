package com.lensmax.camera.core.camera

import android.content.Context
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.net.Uri
import android.os.SystemClock
import android.util.Log
import android.util.Size
import androidx.annotation.MainThread
import androidx.annotation.OptIn
import androidx.camera.camera2.interop.Camera2CameraControl
import androidx.camera.camera2.interop.Camera2Interop
import androidx.camera.camera2.interop.CaptureRequestOptions
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageProxy
import androidx.camera.core.MeteringPointFactory
import androidx.camera.core.Preview
import androidx.camera.core.ZoomState
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.video.FallbackStrategy
import androidx.camera.video.FileDescriptorOutputOptions
import androidx.camera.video.MediaStoreOutputOptions
import androidx.camera.video.OutputOptions
import androidx.camera.video.Quality
import androidx.camera.video.QualitySelector
import androidx.camera.video.Recorder
import androidx.camera.video.Recording
import androidx.camera.video.VideoCapture
import androidx.camera.video.VideoRecordEvent
import androidx.core.content.ContextCompat
import androidx.core.util.Consumer
import android.annotation.SuppressLint
import androidx.camera.lifecycle.awaitInstance
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LiveData
import androidx.lifecycle.Observer
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Dono da sessão de câmera: Preview + ImageCapture + ImageAnalysis (histograma),
 * com interop Camera2 para controles manuais e telemetria de exposição.
 *
 * Regras:
 *  - Nada pesado roda na thread de UI nem no frame do preview.
 *  - O ImageProxy é sempre fechado imediatamente (`use {}`).
 *  - Toda feature manual é condicionada a [CameraCapabilities].
 *  - Não guarda LifecycleOwner (evita vazar a Activity): o owner é passado a cada bind.
 */
@OptIn(ExperimentalCamera2Interop::class)
class CameraManager(context: Context) {

    private val appContext = context.applicationContext

    private val analysisExecutor: ExecutorService =
        Executors.newSingleThreadExecutor { r -> Thread(r, "lensmax-analysis") }
    private val captureExecutor: ExecutorService =
        Executors.newSingleThreadExecutor { r -> Thread(r, "lensmax-capture") }

    private var provider: ProcessCameraProvider? = null
    private var camera: Camera? = null
    private var imageCapture: ImageCapture? = null
    private var imageAnalysis: ImageAnalysis? = null
    private var boundFormat: CaptureFormat = CaptureFormat.JPEG
    private var videoCapture: VideoCapture<Recorder>? = null
    private var recording: Recording? = null
    val isRecording: Boolean get() = recording != null
    private var lastRotation: Int = -1

    private val _capabilities = MutableStateFlow<CameraCapabilities?>(null)
    val capabilities: StateFlow<CameraCapabilities?> = _capabilities.asStateFlow()

    private val _telemetry = MutableStateFlow(ExposureTelemetry())
    val telemetry: StateFlow<ExposureTelemetry> = _telemetry.asStateFlow()

    private val _histogram = MutableStateFlow(Histogram.EMPTY)
    val histogram: StateFlow<Histogram> = _histogram.asStateFlow()

    private val _manual = MutableStateFlow(ManualSettings())
    val manual: StateFlow<ManualSettings> = _manual.asStateFlow()

    private val _zoom = MutableStateFlow(ZoomInfo())
    val zoom: StateFlow<ZoomInfo> = _zoom.asStateFlow()

    // Alvo local do zoom: o LiveData chega com atraso, e a pinça precisa somar sobre o último pedido.
    private var targetZoom = 1f
    private var zoomLiveData: LiveData<ZoomState>? = null
    private val zoomObserver = Observer<ZoomState> { z ->
        _zoom.value = ZoomInfo(z.zoomRatio, z.minZoomRatio, z.maxZoomRatio)
    }

    /** Lê ISO/shutter/foco reais do preview, limitado a ~5 Hz para não inundar a UI. */
    private val exposureCallback = object : CameraCaptureSession.CaptureCallback() {
        private var lastMs = 0L
        override fun onCaptureCompleted(
            session: CameraCaptureSession,
            request: CaptureRequest,
            result: TotalCaptureResult,
        ) {
            val now = SystemClock.elapsedRealtime()
            if (now - lastMs < TELEMETRY_INTERVAL_MS) return
            lastMs = now
            _telemetry.value = ExposureTelemetry(
                iso = result.get(CaptureResult.SENSOR_SENSITIVITY),
                exposureNs = result.get(CaptureResult.SENSOR_EXPOSURE_TIME),
                focusDiopters = result.get(CaptureResult.LENS_FOCUS_DISTANCE),
                aeLocked = result.get(CaptureResult.CONTROL_AE_STATE) ==
                    CaptureResult.CONTROL_AE_STATE_LOCKED,
            )
        }
    }

    // ------------------------------------------------------------------ sessão

    @MainThread
    suspend fun bind(
        owner: LifecycleOwner,
        surfaceProvider: Preview.SurfaceProvider,
        lensFacing: Int,
        format: CaptureFormat,
        video: Boolean = false,
        targetFps: Int = 30,
    ): CameraCapabilities {
        check(recording == null) { "Gravação em andamento" }
        val cameraProvider = provider
            ?: ProcessCameraProvider.awaitInstance(appContext).also { provider = it }

        val selector = CameraSelector.Builder().requireLensFacing(lensFacing).build()
        val info = selector.filter(cameraProvider.availableCameraInfos).firstOrNull()
            ?: throw IllegalStateException("Nenhuma câmera disponível para lensFacing=$lensFacing")
        val caps = CameraCapabilities.from(info, targetFps)

        // --- Preview: 4:3 (sensor nativo), FPS fixo quando o HAL oferece, telemetria via interop
        val previewBuilder = Preview.Builder().setResolutionSelector(
            ResolutionSelector.Builder()
                .setAspectRatioStrategy(
                    // vídeo é 16:9; foto usa o 4:3 nativo do sensor
                    if (video) AspectRatioStrategy.RATIO_16_9_FALLBACK_AUTO_STRATEGY
                    else AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY
                )
                .build()
        )
        Camera2Interop.Extender(previewBuilder).apply {
            setSessionCaptureCallback(exposureCallback)
            caps.previewFpsRange?.let {
                setCaptureRequestOption(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, it)
            }
        }
        val preview = previewBuilder.build().also { it.setSurfaceProvider(surfaceProvider) }

        // --- Captura: máxima qualidade, JPEG 100, maior resolução 4:3; RAW (DNG) se suportado
        val useRaw = format == CaptureFormat.RAW_DNG && caps.supportsRawCapture
        val capture = ImageCapture.Builder()
            .setCaptureMode(ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY)
            .setJpegQuality(100)
            .setResolutionSelector(
                ResolutionSelector.Builder()
                    .setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY)
                    .setResolutionStrategy(ResolutionStrategy.HIGHEST_AVAILABLE_STRATEGY)
                    .build()
            )
            .apply { if (useRaw) setOutputFormat(ImageCapture.OUTPUT_FORMAT_RAW) }
            .build()

        // --- Análise: baixa resolução, só o mais recente (nunca enfileira frames)
        val analysis = ImageAnalysis.Builder()
            .setResolutionSelector(
                ResolutionSelector.Builder()
                    .setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY)
                    .setResolutionStrategy(
                        ResolutionStrategy(
                            Size(640, 480),
                            ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER,
                        )
                    )
                    .build()
            )
            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
            .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_YUV_420_888)
            .build()
            .also { it.setAnalyzer(analysisExecutor, LumaHistogramAnalyzer { h -> _histogram.value = h }) }

        imageAnalysis?.clearAnalyzer()
        cameraProvider.unbindAll()

        if (video) {
            // --- Vídeo: 4K → Full HD → HD conforme o aparelho; a foto fica de fora nesta sessão.
            val recorder = Recorder.Builder()
                .setQualitySelector(
                    QualitySelector.fromOrderedList(
                        listOf(Quality.UHD, Quality.FHD, Quality.HD),
                        FallbackStrategy.lowerQualityOrHigherThan(Quality.SD),
                    )
                )
                .build()
            val vc = VideoCapture.withOutput(recorder)
            val boundVideo = try {
                cameraProvider.bindToLifecycle(owner, selector, preview, vc, analysis).also { imageAnalysis = analysis }
            } catch (e: IllegalArgumentException) {
                Log.w(TAG, "Preview+Vídeo+Analysis não suportado; seguindo sem análise", e)
                analysis.clearAnalyzer()
                imageAnalysis = null
                _histogram.value = Histogram.EMPTY
                cameraProvider.bindToLifecycle(owner, selector, preview, vc)
            }
            camera = boundVideo
            imageCapture = null
            videoCapture = vc
            attachZoom(boundVideo)
            lastRotation = -1
            _capabilities.value = caps
            _manual.value = ManualSettings()
            return caps
        }
        videoCapture = null

        val bound = try {
            cameraProvider.bindToLifecycle(owner, selector, preview, capture, analysis)
                .also { imageAnalysis = analysis }
        } catch (e: IllegalArgumentException) {
            // Combinação de streams não suportada (comum em LEGACY ou com RAW):
            // degrada sem travar — perde só o histograma.
            Log.w(TAG, "Preview+Capture+Analysis não suportado; seguindo sem análise", e)
            analysis.clearAnalyzer()
            imageAnalysis = null
            _histogram.value = Histogram.EMPTY
            cameraProvider.bindToLifecycle(owner, selector, preview, capture)
        }

        camera = bound
        imageCapture = capture
        attachZoom(bound)
        boundFormat = if (useRaw) CaptureFormat.RAW_DNG else CaptureFormat.JPEG
        lastRotation = -1
        _capabilities.value = caps
        _manual.value = ManualSettings() // nova lente = volta ao automático
        return caps
    }

    /** Chamado pelo OrientationEventListener: a UI fica em retrato, a foto sai na orientação certa. */
    fun setTargetRotation(rotation: Int) {
        if (rotation == lastRotation) return
        lastRotation = rotation
        imageCapture?.targetRotation = rotation
        imageAnalysis?.targetRotation = rotation
        if (recording == null) videoCapture?.targetRotation = rotation
    }

    // ------------------------------------------------------------------ vídeo

    /**
     * Começa a gravar. [output]: MediaStore (galeria) ou um descritor de arquivo (pedido de outro app).
     * O áudio só é ligado se a permissão já foi concedida (checado por quem chama).
     */
    @SuppressLint("MissingPermission")
    fun startRecording(output: OutputOptions, withAudio: Boolean, onEvent: (VideoRecordEvent) -> Unit) {
        val vc = videoCapture ?: throw IllegalStateException("Sessão não está em modo vídeo")
        check(recording == null) { "Já está gravando" }
        val recorder = vc.output
        val pending = when (output) {
            is MediaStoreOutputOptions -> recorder.prepareRecording(appContext, output)
            is FileDescriptorOutputOptions -> recorder.prepareRecording(appContext, output)
            else -> throw IllegalArgumentException("Saída de vídeo não suportada")
        }
        if (withAudio) pending.withAudioEnabled()
        recording = pending.start(ContextCompat.getMainExecutor(appContext), Consumer { e ->
            if (e is VideoRecordEvent.Finalize) recording = null
            onEvent(e)
        })
    }

    fun stopRecording() {
        recording?.stop()
    }

    // ------------------------------------------------------------------ zoom

    @MainThread
    private fun attachZoom(cam: Camera) {
        zoomLiveData?.removeObserver(zoomObserver)
        val live = cam.cameraInfo.zoomState
        live.value?.let { targetZoom = it.zoomRatio }
        live.observeForever(zoomObserver)
        zoomLiveData = live
    }

    fun setZoomRatio(ratio: Float) {
        val z = _zoom.value
        targetZoom = ratio.coerceIn(z.min, z.max)
        camera?.cameraControl?.setZoomRatio(targetZoom)
    }

    /** Pinça: multiplica sobre o último alvo (não sobre o valor atrasado do LiveData). */
    fun zoomBy(factor: Float) = setZoomRatio(targetZoom * factor)

    // ------------------------------------------------------------------ captura

    /**
     * Captura em memória (JPEG). Copia os bytes e fecha o ImageProxy na hora,
     * liberando o buffer do HAL para o próximo disparo. A IA roda depois, no pipeline.
     */
    suspend fun captureJpeg(): CapturedFrame {
        val ic = imageCapture ?: throw IllegalStateException("Câmera não vinculada")
        check(boundFormat == CaptureFormat.JPEG) { "Sessão está em modo RAW" }
        val exposureAtShutter = _telemetry.value

        return suspendCancellableCoroutine { cont ->
            ic.takePicture(captureExecutor, object : ImageCapture.OnImageCapturedCallback() {
                override fun onCaptureSuccess(image: ImageProxy) {
                    val frame = image.use { proxy ->
                        val buffer = proxy.planes[0].buffer.apply { rewind() }
                        val bytes = ByteArray(buffer.remaining()).also { buffer.get(it) }
                        CapturedFrame(
                            jpeg = bytes,
                            width = proxy.width,
                            height = proxy.height,
                            rotationDegrees = proxy.imageInfo.rotationDegrees,
                            sensorTimestampNs = proxy.imageInfo.timestamp,
                            exposure = exposureAtShutter,
                        )
                    }
                    if (cont.isActive) cont.resume(frame)
                }

                override fun onError(exception: ImageCaptureException) {
                    if (cont.isActive) cont.resumeWithException(exception)
                }
            })
        }
    }

    /** Captura direto para arquivo/MediaStore — usado no modo RAW (DNG). */
    suspend fun captureToFile(options: ImageCapture.OutputFileOptions): Uri? {
        val ic = imageCapture ?: throw IllegalStateException("Câmera não vinculada")
        return suspendCancellableCoroutine { cont ->
            ic.takePicture(options, captureExecutor, object : ImageCapture.OnImageSavedCallback {
                override fun onImageSaved(output: ImageCapture.OutputFileResults) {
                    if (cont.isActive) cont.resume(output.savedUri)
                }

                override fun onError(exception: ImageCaptureException) {
                    if (cont.isActive) cont.resumeWithException(exception)
                }
            })
        }
    }

    // ------------------------------------------------------------------ foco / exposição

    /** Tap-to-focus/expose. Retorna false se o hardware não suporta metering por região. */
    fun tapToFocus(factory: MeteringPointFactory, x: Float, y: Float): Boolean {
        val cam = camera ?: return false
        if (_manual.value.focusDiopters != null) updateManual { it.copy(focusDiopters = null) }

        val flags = if (_manual.value.isManualExposure) {
            FocusMeteringAction.FLAG_AF
        } else {
            FocusMeteringAction.FLAG_AF or FocusMeteringAction.FLAG_AE or FocusMeteringAction.FLAG_AWB
        }
        val action = FocusMeteringAction.Builder(factory.createPoint(x, y), flags)
            .setAutoCancelDuration(3, TimeUnit.SECONDS)
            .build()
        if (!cam.cameraInfo.isFocusMeteringSupported(action)) return false
        cam.cameraControl.startFocusAndMetering(action)
        return true
    }

    fun setManualExposure(iso: Int, exposureNs: Long) {
        val caps = _capabilities.value ?: return
        if (!caps.canManualExposure) return
        val isoR = caps.isoRange ?: return
        val expR = caps.exposureTimeRangeNs ?: return
        updateManual {
            it.copy(
                iso = iso.coerceIn(isoR.lower, isoR.upper),
                exposureNs = exposureNs.coerceIn(expR.lower, expR.upper),
                aeLock = false,
            )
        }
    }

    fun setAutoExposure() = updateManual { it.copy(iso = null, exposureNs = null) }

    fun setAeLock(locked: Boolean) = updateManual { it.copy(aeLock = locked) }

    /** `null` volta ao autofoco. */
    fun setFocusDistance(diopters: Float?) {
        val caps = _capabilities.value ?: return
        if (diopters != null && !caps.canManualFocus) return
        updateManual { it.copy(focusDiopters = diopters?.coerceIn(0f, caps.minFocusDistance)) }
    }

    /** `null` = AWB automático. */
    fun setWhiteBalance(mode: Int?) {
        val caps = _capabilities.value ?: return
        if (mode != null && mode !in caps.awbModes) return
        updateManual { it.copy(awbMode = mode) }
    }

    /** Fallback universal (funciona até em LEGACY): compensação de exposição. */
    fun setExposureCompensation(index: Int) {
        val caps = _capabilities.value ?: return
        val r = caps.exposureCompensationRange
        camera?.cameraControl?.setExposureCompensationIndex(index.coerceIn(r.lower, r.upper))
    }

    private inline fun updateManual(transform: (ManualSettings) -> ManualSettings) {
        val next = transform(_manual.value)
        _manual.value = next
        applyManual(next)
    }

    /** Reconstrói o conjunto de opções Camera2 a partir do estado (setCaptureRequestOptions substitui tudo). */
    private fun applyManual(s: ManualSettings) {
        val cam = camera ?: return
        val b = CaptureRequestOptions.Builder()

        val iso = s.iso
        val exp = s.exposureNs
        if (iso != null && exp != null) {
            b.setCaptureRequestOption(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
            b.setCaptureRequestOption(CaptureRequest.SENSOR_SENSITIVITY, iso)
            b.setCaptureRequestOption(CaptureRequest.SENSOR_EXPOSURE_TIME, exp)
            // Com AE desligado, a duração do quadro manda no FPS: nunca menor que a exposição.
            b.setCaptureRequestOption(
                CaptureRequest.SENSOR_FRAME_DURATION,
                maxOf(exp, MIN_FRAME_DURATION_NS),
            )
        } else if (s.aeLock) {
            b.setCaptureRequestOption(CaptureRequest.CONTROL_AE_LOCK, true)
        }

        s.focusDiopters?.let {
            b.setCaptureRequestOption(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
            b.setCaptureRequestOption(CaptureRequest.LENS_FOCUS_DISTANCE, it)
        }
        s.awbMode?.let { b.setCaptureRequestOption(CaptureRequest.CONTROL_AWB_MODE, it) }

        Camera2CameraControl.from(cam.cameraControl).setCaptureRequestOptions(b.build())
    }

    // ------------------------------------------------------------------ ciclo de vida

    /** Solta a câmera sem destruir o gerenciador (ex.: tela de revisão aberta). */
    @MainThread
    fun unbind() {
        recording?.stop()
        recording = null
        videoCapture = null
        zoomLiveData?.removeObserver(zoomObserver)
        zoomLiveData = null
        imageAnalysis?.clearAnalyzer()
        imageAnalysis = null
        provider?.unbindAll()
        camera = null
        imageCapture = null
    }

    @MainThread
    fun release() {
        zoomLiveData?.removeObserver(zoomObserver)
        zoomLiveData = null
        imageAnalysis?.clearAnalyzer()
        provider?.unbindAll()
        camera = null
        imageCapture = null
        imageAnalysis = null
        analysisExecutor.shutdown()
        captureExecutor.shutdown()
    }

    private companion object {
        const val TAG = "Lensmax/Camera"
        const val TELEMETRY_INTERVAL_MS = 200L
        const val MIN_FRAME_DURATION_NS = 33_333_333L // 30 fps
    }
}

/**
 * Histograma de luminância direto do plano Y (sem Bitmap, sem conversão de cor).
 * Amostra 1 a cada 4 px em cada eixo e emite no máximo ~6x/s. Buffer de trabalho reutilizado.
 */
internal class LumaHistogramAnalyzer(
    private val onResult: (Histogram) -> Unit,
) : ImageAnalysis.Analyzer {

    private val work = IntArray(Histogram.BINS)
    private var lastEmitMs = 0L

    override fun analyze(image: ImageProxy) {
        image.use { proxy ->
            val now = SystemClock.elapsedRealtime()
            if (now - lastEmitMs < MIN_INTERVAL_MS) return
            lastEmitMs = now

            val plane = proxy.planes[0]
            val buf = plane.buffer
            val rowStride = plane.rowStride
            val pixelStride = plane.pixelStride
            val w = proxy.width
            val h = proxy.height

            work.fill(0)
            var y = 0
            while (y < h) {
                val row = y * rowStride
                var x = 0
                while (x < w) {
                    val luma = buf.get(row + x * pixelStride).toInt() and 0xFF
                    work[luma ushr 2]++ // 256 → 64 bins
                    x += STEP
                }
                y += STEP
            }
            var max = 1
            for (v in work) if (v > max) max = v
            onResult(Histogram(work.copyOf(), max))
        }
    }

    private companion object {
        const val STEP = 4
        const val MIN_INTERVAL_MS = 160L
    }
}
