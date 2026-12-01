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
import com.lensmax.camera.core.ai.retouch.HealPatch
import com.lensmax.camera.core.ai.retouch.SpotHealer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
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
import kotlin.math.max
import kotlin.math.roundToInt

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
)

/**
 * Segura no máximo 3 bitmaps (original, versão IA, cópia editável), todos limitados a [MAX_DIM].
 * `clear()` libera tudo ao sair da tela.
 */
class ReviewViewModel(app: Application) : AndroidViewModel(app) {

    private val resolver = app.contentResolver
    private val saver = (app as CameraApp).container.mediaStoreSaver

    private val _state = MutableStateFlow(ReviewState())
    val state: StateFlow<ReviewState> = _state.asStateFlow()

    var original: Bitmap? = null
        private set
    var enhanced: Bitmap? = null
        private set
    var edit: Bitmap? = null
        private set

    private val undoStack = ArrayDeque<HealPatch>()
    private val editLock = Mutex()
    private var loadJob: Job? = null

    fun open(uri: Uri, enhancedUri: Uri?, startRetouch: Boolean) {
        if (_state.value.uri == uri && original != null) {
            if (startRetouch) enterRetouch()
            return
        }
        clear()
        _state.value = ReviewState(uri = uri, enhancedUri = enhancedUri, loading = true)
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
            undoStack.addLast(patch)
            if (undoStack.size > MAX_UNDO) undoStack.removeFirst()
            _state.update { it.copy(undoCount = undoStack.size, version = it.version + 1, savedUri = null) }
        }
    }

    fun undo() {
        val bmp = edit ?: return
        viewModelScope.launch {
            editLock.withLock {
                val patch = undoStack.removeLastOrNull() ?: return@withLock
                withContext(Dispatchers.Default) { patch.restore(bmp) }
            }
            _state.update { it.copy(undoCount = undoStack.size, version = it.version + 1) }
        }
    }

    fun cancelRetouch() {
        val bmp = edit
        viewModelScope.launch {
            editLock.withLock {
                if (bmp != null) withContext(Dispatchers.Default) {
                    while (undoStack.isNotEmpty()) undoStack.removeLast().restore(bmp)
                }
            }
            _state.update { it.copy(retouchMode = false, undoCount = 0, version = it.version + 1) }
        }
    }

    /** Salva como NOVA foto (_RET): o original nunca é sobrescrito. */
    fun saveRetouch() {
        val bmp = edit ?: return
        if (undoStack.isEmpty()) {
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

    // ------------------------------------------------------------------ memória

    fun clear() {
        loadJob?.cancel()
        undoStack.clear()
        original = null
        enhanced = null
        edit = null
        _state.value = ReviewState()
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
        val NAME_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss_SSS")
    }
}
