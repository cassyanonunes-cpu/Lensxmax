package com.lensmax.camera.core.ai.body

import android.graphics.Bitmap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Parâmetros do ajuste.
 * bodyK < 1 afina, > 1 encorpa (fator de largura do tronco/membros).
 * faceA > 0 afina bochechas/mandíbula, < 0 arredonda.
 */
data class SilhouetteParams(
    val bodyK: Float,
    val faceA: Float,
    val includeBody: Boolean,
    val includeFace: Boolean,
) {
    val isIdentity: Boolean
        get() = (!includeBody || abs(bodyK - 1f) < 0.003f) && (!includeFace || abs(faceA) < 0.003f)

    companion object {
        /**
         * Peso → deformação. Com a altura fixa, a largura do corpo acompanha ~√(massa).
         * Limitado para preservar a identidade (nada de deformação drástica).
         */
        fun fromWeights(currentKg: Float, targetKg: Float, includeBody: Boolean, includeFace: Boolean): SilhouetteParams {
            val f = sqrt(targetKg / currentKg)
            return SilhouetteParams(
                bodyK = f.coerceIn(0.82f, 1.08f),
                faceA = ((1f - f) * 0.9f).coerceIn(-0.08f, 0.15f),
                includeBody = includeBody,
                includeFace = includeFace,
            )
        }
    }
}

/**
 * Deformação "liquify" só na horizontal, linha a linha:
 *  - Corpo: comprime cada linha em torno do eixo do corpo; a faixa de fundo ao lado é esticada
 *    só numa margem curta (o resto do cenário não mexe). A cabeça fica fora (rampa a partir do pescoço).
 *  - Rosto: puxa bochechas/mandíbula para o eixo do rosto; peso zero da linha dos olhos para cima,
 *    então olhos, testa e cabelo ficam intactos; perto do eixo (nariz/boca) o deslocamento é mínimo.
 *
 * Por ser 1D por linha, funciona IN-PLACE (lê a linha, escreve a linha) e em paralelo, sem cópia da foto.
 */
object SilhouetteWarper {

    /** Faixa de linhas [first, last] alterada pelos parâmetros (para salvar o "desfazer"). */
    fun affectedRows(a: BodyAnalysis, p: SilhouetteParams, height: Int): IntRange? {
        var top = Float.MAX_VALUE
        var bottom = -1f
        if (p.includeBody && a.hasPerson) {
            top = min(top, bodyStart(a))
            bottom = max(bottom, a.personBottom)
        }
        val f = a.face
        if (p.includeFace && f != null) {
            top = min(top, f.eyeY)
            bottom = max(bottom, f.chinY + f.height * 0.35f)
        }
        if (bottom < 0f) return null
        val y0 = (top * height).toInt().coerceIn(0, height - 1)
        val y1 = (bottom * height).toInt().coerceIn(0, height - 1)
        return if (y1 >= y0) y0..y1 else null
    }

    /** Renderiza [src] → [dst] (mesmo tamanho; podem ser o MESMO bitmap). */
    suspend fun render(src: Bitmap, dst: Bitmap, a: BodyAnalysis, p: SilhouetteParams, rows: IntRange? = null) =
        withContext(Dispatchers.Default) {
            require(dst.isMutable && src.width == dst.width && src.height == dst.height)
            val w = src.width
            val h = src.height
            val range = rows ?: 0 until h
            val chunks = Runtime.getRuntime().availableProcessors().coerceIn(2, 8)
            val step = ((range.last - range.first + 1) + chunks - 1) / chunks
            coroutineScope {
                (0 until chunks).map { c ->
                    async {
                        val inRow = IntArray(w)
                        val outRow = IntArray(w)
                        val map = FloatArray(w)
                        val start = range.first + c * step
                        val end = min(range.last, start + step - 1)
                        for (y in start..end) {
                            if (y % 64 == 0) ensureActive()
                            src.getPixels(inRow, 0, w, 0, y, w, 1)
                            if (buildRowMap(map, y, w, h, a, p)) {
                                sampleRow(inRow, outRow, map, w)
                                dst.setPixels(outRow, 0, w, 0, y, w, 1)
                            } else if (src !== dst) {
                                dst.setPixels(inRow, 0, w, 0, y, w, 1)
                            }
                        }
                    }
                }.awaitAll()
            }
        }

    // ------------------------------------------------------------------ mapa por linha

    /** Preenche map[x] = coordenada x de origem. Retorna false se a linha não muda. */
    private fun buildRowMap(map: FloatArray, y: Int, w: Int, h: Int, a: BodyAnalysis, p: SilhouetteParams): Boolean {
        val ny = (y + 0.5f) / h
        var changed = false
        for (x in 0 until w) map[x] = x.toFloat()

        // ---- corpo
        if (p.includeBody && a.hasPerson) {
            val wBody = bodyWeight(a, ny)
            val r = (ny * a.rows).toInt().coerceIn(0, a.rows - 1)
            val lN = a.left[r]
            val rN = a.right[r]
            val cN = a.center[r]
            if (wBody > 0f && !lN.isNaN() && !rN.isNaN() && !cN.isNaN()) {
                val k = 1f + (p.bodyK - 1f) * wBody
                val l = lN * w
                val rr = rN * w
                val c = cN.coerceIn(lN, rN) * w
                val shiftL = (c - l) * (1f - k)       // quanto a borda esquerda entra (+) ou sai (−)
                val shiftR = (rr - c) * (1f - k)
                val band = max(0.35f * (rr - l), 3f * max(abs(shiftL), abs(shiftR))) + 0.02f * w
                // pontos (destino → origem), monotônicos
                val d = floatArrayOf(0f, l - band, l + shiftL, c, rr - shiftR, rr + band, w.toFloat())
                val s = floatArrayOf(0f, l - band, l, c, rr, rr + band, w.toFloat())
                for (i in 1..5) { d[i] = d[i].coerceIn(0f, w.toFloat()); s[i] = s[i].coerceIn(0f, w.toFloat()) }
                var mono = true
                for (i in 1 until d.size) if (d[i] < d[i - 1] || s[i] < s[i - 1]) mono = false
                if (mono) {
                    var seg = 0
                    for (x in 0 until w) {
                        val xf = x + 0.5f
                        while (seg < d.size - 2 && xf > d[seg + 1]) seg++
                        val span = d[seg + 1] - d[seg]
                        val t = if (span > 1e-3f) (xf - d[seg]) / span else 0f
                        map[x] = s[seg] + t * (s[seg + 1] - s[seg]) - 0.5f
                    }
                    changed = true
                }
            }
        }

        // ---- rosto
        val f = a.face
        if (p.includeFace && f != null && abs(p.faceA) > 1e-4f) {
            val vy = faceVerticalWeight(f, ny)
            if (vy > 0f) {
                val cx = f.centerX * w
                val reach = f.halfWidth * 1.35f * w
                for (x in 0 until w) {
                    val xs = map[x]
                    val u = abs(xs - cx) / reach
                    if (u >= 1f) continue
                    val hx = if (u < 0.72f) 1f else 1f - smooth((u - 0.72f) / 0.28f)
                    map[x] = xs + (xs - cx) * p.faceA * vy * hx
                    changed = true
                }
            }
        }
        return changed
    }

    /** Corpo começa abaixo do queixo (pescoço) — a cabeça nunca é comprimida pelo ajuste de corpo. */
    private fun bodyStart(a: BodyAnalysis): Float {
        val f = a.face
        return if (f != null) f.chinY + f.height * 0.12f
        else a.personTop + (a.personBottom - a.personTop) * 0.12f
    }

    private fun bodyWeight(a: BodyAnalysis, ny: Float): Float {
        val start = bodyStart(a)
        val f = a.face
        val full = if (f != null) start + f.height * 0.45f else start + (a.personBottom - a.personTop) * 0.08f
        if (ny <= start || ny > a.personBottom) return 0f
        return smooth((ny - start) / (full - start))
    }

    /** 0 acima dos olhos → 1 entre nariz e queixo → 0 no pescoço. */
    private fun faceVerticalWeight(f: FaceGeometry, ny: Float): Float {
        val neckEnd = f.chinY + f.height * 0.35f
        return when {
            ny <= f.eyeY || ny >= neckEnd -> 0f
            ny < f.noseY -> smooth((ny - f.eyeY) / (f.noseY - f.eyeY))
            ny <= f.chinY -> 1f
            else -> 1f - smooth((ny - f.chinY) / (neckEnd - f.chinY))
        }
    }

    private fun sampleRow(src: IntArray, out: IntArray, map: FloatArray, w: Int) {
        for (x in 0 until w) {
            val sx = map[x].coerceIn(0f, (w - 1).toFloat())
            val x0 = sx.toInt()
            val x1 = min(x0 + 1, w - 1)
            val t = sx - x0
            val p0 = src[x0]
            val p1 = src[x1]
            if (t < 1e-3f || p0 == p1) { out[x] = p0; continue }
            val it = 1f - t
            val a = (((p0 ushr 24) and 0xFF) * it + ((p1 ushr 24) and 0xFF) * t).roundToInt()
            val r = (((p0 shr 16) and 0xFF) * it + ((p1 shr 16) and 0xFF) * t).roundToInt()
            val g = (((p0 shr 8) and 0xFF) * it + ((p1 shr 8) and 0xFF) * t).roundToInt()
            val b = ((p0 and 0xFF) * it + (p1 and 0xFF) * t).roundToInt()
            out[x] = (a shl 24) or (r shl 16) or (g shl 8) or b
        }
    }

    private fun smooth(x: Float): Float {
        val t = x.coerceIn(0f, 1f)
        return t * t * (3 - 2 * t)
    }
}
