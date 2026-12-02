package com.lensmax.camera.feature.preview_review

import android.app.Application
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.net.Uri
import android.os.Build
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.lensmax.camera.CameraApp
import com.lensmax.camera.core.ai.body.BodyAnalysis
import com.lensmax.camera.core.ai.body.BodyAnalyzer
import com.lensmax.camera.core.ai.body.PixelSource
import com.lensmax.camera.core.ai.body.SilhouetteParams
import com.lensmax.camera.core.ai.body.SilhouetteWarper
import com.lensmax.camera.core.ai.gemini.BodyPrompt
import com.lensmax.camera.core.ai.gemini.GeminiException
import com.lensmax.camera.core.ai.gemini.GeminiImageClient
import android.graphics.BitmapFactory
import com.lensmax.camera.core.ai.retouch.HealPatch
import com.lensmax.camera.core.ai.retouch.SpotHealer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

enum class RetouchTool { HEAL, SILHOUETTE }
enum class SilhouetteStatus { IDLE, ANALYZING, READY, NO_PERSON, FAILED }
enum class SilEngine { GEMINI, LOCAL }

data class ReviewState(
    val uri: Uri? = null,
    val enhancedUri: Uri? = null,
    val loading: Boolean = false,
    val showEnhanced: Boolean = false,
    val retouchMode: Boolean = false,
    val preparingRetouch: Boolean = false,
    val undoCount: Int = 0,
    val saving: Boolean = false,
    val savedUri: Uri? = null,
    val message: String? = null,
    /** Incrementa a cada alteração de pixels: força o redesenho do bitmap editado. */
    val version: Int = 0,
    // ---- silhueta
    val tool: RetouchTool = RetouchTool.HEAL,
    val silStatus: SilhouetteStatus = SilhouetteStatus.IDLE,
    val hasFace: Boolean = false,
    val faceOnly: Boolean = false,
    val currentKg: Float = 75f,
    val targetKg: Float = 75f,
    val applying: Boolean = false,
    // ---- Gemini
    val engine: SilEngine = SilEngine.GEMINI,
    val geminiConfigured: Boolean = false,
    val geminiModel: String? = null,
    val geminiModels: List<String> = emptyList(),
    val showKeyDialog: Boolean = false,
    val keyTesting: Boolean = false,
    val keyError: String? = null,
    val geminiBusy: Boolean = false,
    val geminiHasResult: Boolean = false,
    /** A foto editável foi substituída pelo resultado da IA (habilita salvar mesmo sem "desfazer"). */
    val aiApplied: Boolean = false,
)

/**
 * Segura no máximo 3 bitmaps (original, versão IA, cópia editável), todos limitados a [MAX_DIM].
 * `clear()` libera tudo ao sair da tela.
 */
class ReviewViewModel(app: Application) : AndroidViewModel(app) {

    private val resolver = app.contentResolver
    private val saver = (app as CameraApp).container.mediaStoreSaver
    private val gemini = (app as CameraApp).container.geminiSettings

    /** Resultado do Gemini aguardando "Aceitar"/"Descartar". */
    var geminiResult: Bitmap? = null
        private set
    private var geminiJob: Job? = null

    private val _state = MutableStateFlow(ReviewState())
    val state: StateFlow<ReviewState> = _state.asStateFlow()

    var original: Bitmap? = null
        private set
    var enhanced: Bitmap? = null
        private set
    var edit: Bitmap? = null
        private set

    /** Prévia da silhueta em baixa resolução (rápida para arrastar a barra). */
    var previewBase: Bitmap? = null
        private set
    var previewOut: Bitmap? = null
        private set
    private var previewSource: PixelSource? = null
    private var analysis: BodyAnalysis? = null
    private var previewJob: Job? = null

    private val undoStack = ArrayDeque<HealPatch>()
    private var undoInts = 0L
    private val editLock = Mutex()
    private var loadJob: Job? = null

    fun open(uri: Uri, enhancedUri: Uri?, startRetouch: Boolean) {
        if (_state.value.uri == uri && original != null) {
            if (startRetouch) enterRetouch()
            return
        }
        clear()
        _state.value = withGemini(ReviewState(uri = uri, enhancedUri = enhancedUri, loading = true))
        loadJob = viewModelScope.launch {
            try {
                original = withContext(Dispatchers.IO) { decode(uri, mutable = false) }
                enhanced = enhancedUri?.let { e ->
                    withContext(Dispatchers.IO) { runCatching { decode(e, mutable = false) }.getOrNull() }
                }
                _state.update { it.copy(loading = false, version = it.version + 1) }
                if (startRetouch) enterRetouch()
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                Log.e(TAG, "Falha ao abrir $uri", e)
                _state.update { it.copy(loading = false, message = "Não foi possível abrir a foto") }
            }
        }
    }

    fun toggleEnhanced() = _state.update { it.copy(showEnhanced = !it.showEnhanced && enhanced != null) }

    // ------------------------------------------------------------------ retoque

    fun enterRetouch() {
        val uri = _state.value.uri ?: return
        if (edit != null) {
            _state.update { it.copy(retouchMode = true, showEnhanced = false) }
            return
        }
        _state.update { it.copy(preparingRetouch = true, showEnhanced = false) }
        viewModelScope.launch {
            try {
                edit = withContext(Dispatchers.IO) { decode(uri, mutable = true) }
                _state.update { it.copy(retouchMode = true, preparingRetouch = false, version = it.version + 1) }
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: OutOfMemoryError) {
                _state.update { it.copy(preparingRetouch = false, message = "Memória insuficiente para editar") }
            } catch (e: Exception) {
                _state.update { it.copy(preparingRetouch = false, message = "Falha ao preparar edição") }
            }
        }
    }

    /** Coordenadas e raio já em pixels da imagem. */
    fun healAt(ix: Float, iy: Float, radiusPx: Float) {
        val bmp = edit ?: return
        viewModelScope.launch {
            val patch = editLock.withLock {
                withContext(Dispatchers.Default) {
                    SpotHealer.heal(bmp, ix.roundToInt(), iy.roundToInt(), radiusPx.roundToInt())
                }
            }
            if (patch == null) {
                _state.update { it.copy(message = "Muito perto da borda da foto") }
                return@launch
            }
            pushUndo(patch)
            _state.update { it.copy(undoCount = undoStack.size, version = it.version + 1, savedUri = null) }
        }
    }

    fun undo() {
        val bmp = edit ?: return
        viewModelScope.launch {
            editLock.withLock {
                val patch = undoStack.removeLastOrNull() ?: return@withLock
                undoInts -= patch.pixels.size
                withContext(Dispatchers.Default) { patch.restore(bmp) }
            }
            if (_state.value.tool == RetouchTool.SILHOUETTE) rebuildPreview()
            _state.update { it.copy(undoCount = undoStack.size, version = it.version + 1) }
        }
    }

    fun cancelRetouch() {
        geminiJob?.cancel()
        geminiResult = null
        if (_state.value.aiApplied) {
            // a foto editável virou o resultado da IA: descarta e volta ao original na próxima edição
            edit = null
            undoStack.clear(); undoInts = 0
            freePreview()
            analysis = null
            _state.update {
                it.copy(retouchMode = false, undoCount = 0, aiApplied = false, geminiHasResult = false,
                    geminiBusy = false, tool = RetouchTool.HEAL, version = it.version + 1)
            }
            return
        }
        val bmp = edit
        viewModelScope.launch {
            editLock.withLock {
                if (bmp != null) withContext(Dispatchers.Default) {
                    while (undoStack.isNotEmpty()) undoStack.removeLast().restore(bmp)
                }
                undoInts = 0
            }
            freePreview()
            _state.update {
                it.copy(retouchMode = false, undoCount = 0, tool = RetouchTool.HEAL, version = it.version + 1)
            }
        }
    }

    /** Salva como NOVA foto (_RET): o original nunca é sobrescrito. */
    fun saveRetouch() {
        val bmp = edit ?: return
        if (undoStack.isEmpty() && !_state.value.aiApplied) {
            _state.update { it.copy(message = "Nenhuma alteração para salvar") }
            return
        }
        _state.update { it.copy(saving = true) }
        viewModelScope.launch {
            try {
                val bytes = editLock.withLock {
                    withContext(Dispatchers.Default) {
                        ByteArrayOutputStream(bmp.byteCount / 6).use { out ->
                            bmp.compress(Bitmap.CompressFormat.JPEG, 100, out)
                            out.toByteArray()
                        }
                    }
                }
                val name = "LMX_" + LocalDateTime.now().format(NAME_FORMAT) + "_RET.jpg"
                // O bitmap já está na orientação correta (ImageDecoder aplica o EXIF): rotação 0.
                val uri = saver.saveJpeg(bytes, name, 0, null)
                _state.update { it.copy(saving = false, savedUri = uri, message = "Foto retocada salva na galeria") }
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                Log.e(TAG, "Falha ao salvar retoque", e)
                _state.update { it.copy(saving = false, message = "Falha ao salvar: ${e.message}") }
            }
        }
    }

    fun consumeMessage() = _state.update { it.copy(message = null) }

    // ------------------------------------------------------------------ Gemini

    private fun withGemini(s: ReviewState): ReviewState = s.copy(
        geminiConfigured = gemini.hasKey,
        geminiModel = gemini.model,
        geminiModels = gemini.models,
    )

    fun setEngine(engine: SilEngine) {
        _state.update { it.copy(engine = engine, version = it.version + 1) }
        if (engine == SilEngine.LOCAL) schedulePreview()
    }

    fun openKeyDialog() = _state.update { it.copy(showKeyDialog = true, keyError = null) }
    fun closeKeyDialog() = _state.update { it.copy(showKeyDialog = false, keyError = null) }

    /** Testa a chave listando os modelos de imagem disponíveis; só salva se funcionar. */
    fun saveGeminiKey(rawKey: String) {
        val key = rawKey.trim()
        if (key.length < 20) {
            _state.update { it.copy(keyError = "Cole a chave completa (começa com \"AIza\" ou \"AQ.\").") }
            return
        }
        _state.update { it.copy(keyTesting = true, keyError = null) }
        viewModelScope.launch {
            try {
                val models = GeminiImageClient.listImageModels(key)
                if (models.isEmpty()) {
                    _state.update { it.copy(keyTesting = false, keyError = "A chave funciona, mas nenhum modelo de edição de imagem está disponível para ela.") }
                    return@launch
                }
                gemini.saveKey(key)
                gemini.models = models
                if (gemini.model !in models) gemini.model = models.first()
                _state.update {
                    withGemini(it).copy(keyTesting = false, showKeyDialog = false, message = "Gemini conectado: ${gemini.model}")
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: GeminiException) {
                _state.update { it.copy(keyTesting = false, keyError = e.message) }
            } catch (e: Exception) {
                _state.update { it.copy(keyTesting = false, keyError = "Falha: ${e.message}") }
            }
        }
    }

    fun selectGeminiModel(model: String) {
        gemini.model = model
        _state.update { it.copy(geminiModel = model) }
    }

    fun removeGeminiKey() {
        gemini.clear()
        _state.update { withGemini(it).copy(showKeyDialog = false) }
    }

    /** Envia a foto atual (com retoques já feitos) + instrução anatômica para o Gemini. */
    fun generateWithGemini() {
        val bmp = edit ?: return
        val s = _state.value
        if (s.targetKg == s.currentKg) {
            _state.update { it.copy(message = "Arraste \"Desejado\" para escolher o peso") }
            return
        }
        val key = gemini.loadKey()
        val model = gemini.model
        if (key == null || model == null) {
            openKeyDialog()
            return
        }
        geminiJob?.cancel()
        _state.update { it.copy(geminiBusy = true, geminiHasResult = false) }
        geminiResult = null
        geminiJob = viewModelScope.launch {
            try {
                val jpeg = editLock.withLock {
                    withContext(Dispatchers.Default) {
                        val sc = min(1f, UPLOAD_DIM.toFloat() / max(bmp.width, bmp.height))
                        val small = if (sc < 1f) Bitmap.createScaledBitmap(bmp, (bmp.width * sc).roundToInt(), (bmp.height * sc).roundToInt(), true) else bmp
                        ByteArrayOutputStream().use { out ->
                            small.compress(Bitmap.CompressFormat.JPEG, 92, out)
                            if (small !== bmp) small.recycle()
                            out.toByteArray()
                        }
                    }
                }
                val prompt = BodyPrompt.build(s.currentKg, s.targetKg, s.faceOnly)
                val bytes = GeminiImageClient.editImage(key, model, jpeg, prompt, BodyPrompt.closestAspect(bmp.width, bmp.height))
                val result = withContext(Dispatchers.Default) { BitmapFactory.decodeByteArray(bytes, 0, bytes.size) }
                    ?: throw GeminiException("Imagem do Gemini em formato inválido.")
                geminiResult = result
                _state.update { it.copy(geminiBusy = false, geminiHasResult = true, version = it.version + 1) }
            } catch (ce: CancellationException) {
                _state.update { it.copy(geminiBusy = false) }
                throw ce
            } catch (e: GeminiException) {
                _state.update { it.copy(geminiBusy = false, message = e.message) }
            } catch (e: Exception) {
                Log.e(TAG, "Gemini falhou", e)
                _state.update { it.copy(geminiBusy = false, message = "Falha no Gemini: ${e.message}") }
            }
        }
    }

    fun cancelGemini() {
        geminiJob?.cancel()
        _state.update { it.copy(geminiBusy = false) }
    }

    fun discardGemini() {
        geminiResult = null
        _state.update { it.copy(geminiHasResult = false, version = it.version + 1) }
    }

    /** O resultado vira a nova foto editável (dá para continuar retocando e depois salvar). */
    fun acceptGemini() {
        val r = geminiResult ?: return
        val cur = edit ?: return
        viewModelScope.launch {
            val next = editLock.withLock {
                withContext(Dispatchers.Default) {
                    val sameAspect = abs(r.width.toFloat() / r.height - cur.width.toFloat() / cur.height) < 0.03f
                    if (sameAspect) Bitmap.createScaledBitmap(r, cur.width, cur.height, true).let {
                        if (it.isMutable && it.config == Bitmap.Config.ARGB_8888) it else it.copy(Bitmap.Config.ARGB_8888, true)
                    } else r.copy(Bitmap.Config.ARGB_8888, true)
                }
            }
            edit = next
            geminiResult = null
            undoStack.clear(); undoInts = 0
            analysis = null
            _state.update {
                it.copy(geminiHasResult = false, aiApplied = true, undoCount = 0, savedUri = null,
                    targetKg = it.targetKg, currentKg = it.targetKg, version = it.version + 1,
                    message = "Aplicado. Toque em \"Salvar cópia\" para guardar.")
            }
            rebuildPreview()
        }
    }

    private fun pushUndo(patch: HealPatch) {
        undoStack.addLast(patch)
        undoInts += patch.pixels.size
        // Limite por quantidade E por memória (patches de silhueta cobrem boa parte da foto).
        while (undoStack.size > 1 && (undoStack.size > MAX_UNDO || undoInts > MAX_UNDO_INTS)) {
            undoInts -= undoStack.removeFirst().pixels.size
        }
    }

    // ------------------------------------------------------------------ silhueta

    fun selectTool(tool: RetouchTool) {
        if (tool == _state.value.tool) return
        _state.update { it.copy(tool = tool) }
        if (tool == RetouchTool.SILHOUETTE) {
            viewModelScope.launch {
                rebuildPreview()
                if (analysis == null) analyze()
            }
        } else {
            previewJob?.cancel()
            freePreview()
            _state.update { it.copy(version = it.version + 1) }
        }
    }

    private suspend fun analyze() {
        val bmp = edit ?: return
        _state.update { it.copy(silStatus = SilhouetteStatus.ANALYZING) }
        try {
            val a = BodyAnalyzer.analyze(bmp)
            analysis = a
            val status = if (a.hasPerson || a.face != null) SilhouetteStatus.READY else SilhouetteStatus.NO_PERSON
            _state.update {
                it.copy(
                    silStatus = status,
                    hasFace = a.face != null,
                    // sem corpo detectado mas com rosto (ex.: selfie bem de perto) → modo rosto
                    faceOnly = it.faceOnly || (!a.hasPerson && a.face != null),
                )
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            Log.e(TAG, "Análise corporal falhou", e)
            _state.update { it.copy(silStatus = SilhouetteStatus.FAILED, message = "Falha na análise: ${e.message}") }
        }
    }

    fun setWeights(currentKg: Float, targetKg: Float) {
        _state.update { it.copy(currentKg = currentKg, targetKg = targetKg.coerceIn(currentKg * MIN_RATIO, currentKg * MAX_RATIO)) }
        schedulePreview()
    }

    fun setFaceOnly(faceOnly: Boolean) {
        _state.update { it.copy(faceOnly = faceOnly) }
        schedulePreview()
    }

    private fun currentParams(): SilhouetteParams {
        val s = _state.value
        return SilhouetteParams.fromWeights(s.currentKg, s.targetKg, includeBody = !s.faceOnly, includeFace = true)
    }

    private fun schedulePreview() {
        val a = analysis ?: return
        val src = previewSource ?: return
        val out = previewOut ?: return
        previewJob?.cancel()
        previewJob = viewModelScope.launch {
            delay(30) // agrupa eventos da barra
            SilhouetteWarper.render(src, out, a, currentParams(), 0 until out.height)
            _state.update { it.copy(version = it.version + 1) }
        }
    }

    private suspend fun rebuildPreview() {
        val bmp = edit ?: return
        val (base, out) = editLock.withLock {
            withContext(Dispatchers.Default) {
                val s = min(1f, PREVIEW_DIM.toFloat() / max(bmp.width, bmp.height))
                val b = Bitmap.createScaledBitmap(bmp, (bmp.width * s).roundToInt(), (bmp.height * s).roundToInt(), true)
                b to b.copy(Bitmap.Config.ARGB_8888, true)
            }
        }
        previewSource = withContext(Dispatchers.Default) { SilhouetteWarper.fullSource(base) }
        previewBase = base
        previewOut = out
        _state.update { it.copy(version = it.version + 1) }
        schedulePreview()
    }

    private fun freePreview() {
        previewBase = null
        previewOut = null
        previewSource = null
    }

    /** Aplica na foto em resolução cheia, in-place, guardando as linhas alteradas para desfazer. */
    fun applySilhouette() {
        val bmp = edit ?: return
        val a = analysis ?: return
        val params = currentParams()
        if (params.isIdentity) {
            _state.update { it.copy(message = "Ajuste a barra de peso desejado") }
            return
        }
        val rows = SilhouetteWarper.affectedRows(a, params, bmp.width, bmp.height) ?: return
        _state.update { it.copy(applying = true) }
        viewModelScope.launch {
            try {
                editLock.withLock {
                    // Cópia das linhas originais (com margem): é a fonte da deformação E o "desfazer".
                    val m = SilhouetteWarper.sourceMargin(bmp.width, bmp.height)
                    val y0 = (rows.first - m).coerceAtLeast(0)
                    val y1 = (rows.last + m).coerceAtMost(bmp.height - 1)
                    val hh = y1 - y0 + 1
                    val backup = IntArray(bmp.width * hh)
                    withContext(Dispatchers.Default) { bmp.getPixels(backup, 0, bmp.width, 0, y0, bmp.width, hh) }
                    SilhouetteWarper.render(PixelSource(backup, bmp.width, y0, hh), bmp, a, params, rows)
                    pushUndo(HealPatch(0, y0, bmp.width, hh, backup))
                }
                _state.update {
                    it.copy(
                        applying = false,
                        undoCount = undoStack.size,
                        savedUri = null,
                        targetKg = it.currentKg,
                        message = "Ajuste aplicado",
                    )
                }
                // A geometria mudou: nova análise sobre a foto já ajustada.
                analysis = null
                rebuildPreview()
                analyze()
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: OutOfMemoryError) {
                _state.update { it.copy(applying = false, message = "Memória insuficiente para aplicar") }
            }
        }
    }

    // ------------------------------------------------------------------ memória

    fun clear() {
        loadJob?.cancel()
        undoStack.clear()
        undoInts = 0
        previewJob?.cancel()
        geminiJob?.cancel()
        geminiResult = null
        freePreview()
        analysis = null
        original = null
        enhanced = null
        edit = null
        _state.value = withGemini(ReviewState())
    }

    override fun onCleared() = clear()

    /**
     * Decodifica limitado a [MAX_DIM] no maior lado (12 MP 4:3 passa inteiro).
     * Leitura: bitmap de hardware (fora do heap Java). Edição: software, mutável, ARGB_8888.
     */
    private fun decode(uri: Uri, mutable: Boolean): Bitmap {
        val source = ImageDecoder.createSource(resolver, uri)
        val bmp = ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
            val w = info.size.width
            val h = info.size.height
            val longest = max(w, h)
            if (longest > MAX_DIM) {
                val s = MAX_DIM.toFloat() / longest
                decoder.setTargetSize((w * s).roundToInt(), (h * s).roundToInt())
            }
            if (mutable) {
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                decoder.isMutableRequired = true
            }
        }
        if (!mutable) return bmp
        val editable = if (bmp.config == Bitmap.Config.ARGB_8888) bmp
        else bmp.copy(Bitmap.Config.ARGB_8888, true).also { bmp.recycle() }
        // Ultra HDR: o gainmap não acompanharia o retoque (a espinha "voltaria" na tela HDR).
        if (Build.VERSION.SDK_INT >= 34 && editable.hasGainmap()) editable.gainmap = null
        return editable
    }

    private companion object {
        const val TAG = "Lensmax/Review"
        const val MAX_DIM = 4096
        const val MAX_UNDO = 40
        const val MAX_UNDO_INTS = 20_000_000L // ~80 MB
        const val PREVIEW_DIM = 1280
        const val UPLOAD_DIM = 2048
        const val MIN_RATIO = 0.70f  // até −30% do peso
        const val MAX_RATIO = 1.15f  // até +15%
        val NAME_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss_SSS")
    }
}
